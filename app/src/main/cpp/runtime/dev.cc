// Virtual Android / ColorOS 17 device nodes:
// - /dev/binder, /dev/hwbinder, /dev/vndbinder (3-domain Binder)
// - /dev/ashmem (backed by memfd)
// - /sys/fs/selinux/* (permissive spoof for unrooted container)
// - /proc/oplus* / /dev/oplus* (ColorOS 17 vendor probe stubs)
#include "rt.h"

namespace {

static i64 memfd_with_text(const char* name, const char* text) {
    i64 fd = sc(N_memfd_create, (u64)name, 1 /* MFD_CLOEXEC */);
    if (fd < 0) return fd;
    u64 len = strlen(text);
    if (len > 0) {
        sc(N_write, (u64)fd, (u64)text, len);
        sc(N_lseek, (u64)fd, 0, 0);
    }
    return fd;
}

} // namespace

i64 dev_open(const char* g, int flags) {
    (void)flags;

    // 3-domain Android Binder (+ binderfs paths)
    if (eq(g, "/dev/binder") || eq(g, "/dev/binderfs/binder")) {
        int fd = -1;
        return binder_open(0, fd) ? fd : -EIO;
    }
    if (eq(g, "/dev/hwbinder") || eq(g, "/dev/binderfs/hwbinder")) {
        int fd = -1;
        return binder_open(1, fd) ? fd : -EIO;
    }
    if (eq(g, "/dev/vndbinder") || eq(g, "/dev/binderfs/vndbinder")) {
        int fd = -1;
        return binder_open(2, fd) ? fd : -EIO;
    }

    // /dev/kmsg -> mirror guest init kernel logs to <root>/../run/kmsg.log so
    // init's SetStddevToNull() cannot silence LOG(FATAL) boot diagnostics
    if (eq(g, "/dev/kmsg")) {
        if (rootlen > 0) {
            char p[320];
            memcpy(p, root, (u64)rootlen);
            const char* s = "/../run/kmsg.log";
            memcpy(p + rootlen, s, strlen(s) + 1);
            i64 fd = sc(N_openat, (u64)-100, (u64)p,
                        02102 | 02000000 /* O_RDWR|O_CREAT|O_APPEND|O_CLOEXEC */, 0600);
            if (fd >= 0) return fd;
        }
        i64 fd = sc(N_fcntl, 2 /* stderr */, 1030 /* F_DUPFD_CLOEXEC */, 3);
        if (fd >= 0) return fd;
    }

    // /dev/ashmem emulated on memfd
    if (eq(g, "/dev/ashmem")) {
        return sc(N_memfd_create, (u64)"ashmem", 1 /* MFD_CLOEXEC */);
    }

    // SELinux pseudo-fs: report enforcing to keep Android init/servicemanager happy
    if (eq(g, "/sys/fs/selinux/enforce")) {
        return memfd_with_text("selinux_enforce", "1");
    }
    if (eq(g, "/sys/fs/selinux/policyvers")) {
        return memfd_with_text("selinux_ver", "33");
    }
    if (eq(g, "/sys/fs/selinux/access") || eq(g, "/sys/fs/selinux/create") ||
        eq(g, "/sys/fs/selinux/context")) {
        return memfd_with_text("selinux_ok", "0 0 0 0 0 0");
    }

    // ColorOS 17 / OPLUS kernel procfs probes (avoid boot stalls on Pixel Tensor kernel)
    if (pre(g, "/proc/oplus") || pre(g, "/proc/oppo") || eq(g, "/proc/devinfo/prjName")) {
        return memfd_with_text("oplus_stub", "0\n");
    }

    return -ENOENT;
}

bool dev_ioctl(u64 fd, u32 cmd, u64 arg, i64& out_ret) {
    if (binder_ioctl(fd, cmd, arg, out_ret)) return true;

    // /dev/ashmem ioctls (magic 0x77)
    if (((cmd >> 8) & 0xffu) == 0x77u) {
        switch (cmd & 0xffu) {
            case 1: // ASHMEM_SET_NAME
            case 7: // ASHMEM_PIN
            case 8: // ASHMEM_UNPIN
                out_ret = 0;
                return true;
            case 3: // ASHMEM_SET_SIZE
                out_ret = sc(N_ftruncate, fd, arg);
                return true;
            case 4: { // ASHMEM_GET_SIZE
                u8 st[128];
                i64 r = sc(N_fstat, fd, (u64)st);
                out_ret = r ? r : *(i64*)(st + 48);
                return true;
            }
            case 5: // ASHMEM_SET_PROT_MASK
                out_ret = 0;
                return true;
            case 6: // ASHMEM_GET_PROT_MASK
                out_ret = 7; // PROT_READ|PROT_WRITE|PROT_EXEC
                return true;
        }
    }

    return false;
}
