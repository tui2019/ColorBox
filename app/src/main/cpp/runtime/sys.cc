// Syscall virtualization for ColorOS 17 / Android 17 guest processes:
// - Virtual chroot mapping guest "/" -> container rootfs (including unpacked /apex)
// - Fake UID/GID/PID & capabilities (always succeeds inside unprivileged app UID)
// - SELinux xattr mapping (security.selinux -> user.cos.selinux)
// - execve re-entry through libcos_runtime.so
// - Guest seccomp/bpf/cgroup acceptance without breaking runtime's own filter
#include "arena.h"

namespace {

struct CredState {
    u32 ruid = 0, euid = 0, suid = 0;
    u32 rgid = 0, egid = 0, sgid = 0;
    u32 groups[64];
    int ngroups = 0;
};

static CredState cred;
static char self_exe[320];

struct PathBuf {
    char p[512];
};

} // namespace

// Resolves a guest path strictly inside `root`, following symlinks (especially
// absolute symlinks like /system/bin/linker64 -> /apex/com.android.runtime/bin/linker64
// or /etc -> /system/etc) within the container rootfs so they never escape to the host.
int resolve_guest_path(const char* guest, char* out, u64 out_cap, bool follow_final,
                       char* out_guest_rel, u64 rel_cap) {
    if (!guest) return -EFAULT;
    if (guest[0] != '/') {
        u64 n = strlen(guest);
        if (n + 1 > out_cap) return -ENAMETOOLONG;
        memcpy(out, guest, n + 1);
        if (out_guest_rel && n + 1 <= rel_cap) memcpy(out_guest_rel, guest, n + 1);
        return 0;
    }

    // Virtualize /proc/self/exe for stat/openat inside guest linker64
    if (eq(guest, "/proc/self/exe") && prog_path && prog_path[0] == '/') {
        guest = prog_path;
    }

    // Allow host real proc/dev/sys passthrough for specific safe nodes
    if (eq(guest, "/dev/null") || eq(guest, "/dev/zero") ||
        eq(guest, "/dev/urandom") || eq(guest, "/dev/random") ||
        pre(guest, "/proc/self/fd/")) {
        u64 n = strlen(guest);
        if (n + 1 > out_cap) return -ENAMETOOLONG;
        memcpy(out, guest, n + 1);
        if (out_guest_rel && n + 1 <= rel_cap) memcpy(out_guest_rel, guest, n + 1);
        return 0;
    }

    char cur[512];
    char work[512];
    char linkbuf[256];
    char host[512];

    u64 glen = strlen(guest);
    if (glen + 1 > sizeof(cur)) return -ENAMETOOLONG;
    memcpy(cur, guest, glen + 1);

    for (int hops = 0; hops < 8; hops++) {
        // Walk path components in `cur` to expand any symlinks inside `root`
        char acc[512];
        u64 acc_len = 0;
        acc[0] = 0;

        const char* s = cur;
        bool restarted = false;
        while (*s) {
            while (*s == '/') s++;
            if (!*s) break;
            const char* start = s;
            while (*s && *s != '/') s++;
            u64 clen = (u64)(s - start);
            const char* rest = s;
            while (*rest == '/') rest++;
            bool is_final = (*rest == 0);

            if (clen == 1 && start[0] == '.') continue;
            if (clen == 2 && start[0] == '.' && start[1] == '.') {
                while (acc_len > 0 && acc[acc_len - 1] != '/') acc_len--;
                if (acc_len > 0) acc_len--; // remove trailing '/'
                acc[acc_len] = 0;
                continue;
            }

            if (acc_len + 1 + clen + 1 > sizeof(acc)) return -ENAMETOOLONG;
            acc[acc_len++] = '/';
            memcpy(acc + acc_len, start, clen);
            acc_len += clen;
            acc[acc_len] = 0;

            if (!is_final || follow_final) {
                if ((u64)rootlen + acc_len + 1 > sizeof(host)) return -ENAMETOOLONG;
                memcpy(host, root, (u64)rootlen);
                memcpy(host + rootlen, acc, acc_len + 1);
                i64 lr = sc(N_readlinkat, (u64)-100, (u64)host, (u64)linkbuf, sizeof(linkbuf) - 1);
                if (lr > 0) {
                    linkbuf[lr] = 0;
                    u64 wlen = 0;
                    if (linkbuf[0] == '/') {
                        if ((u64)lr + 1 > sizeof(work)) return -ENAMETOOLONG;
                        memcpy(work, linkbuf, (u64)lr);
                        wlen = (u64)lr;
                    } else {
                        // Relative symlink: replace last component of acc
                        u64 base = acc_len;
                        while (base > 0 && acc[base - 1] != '/') base--;
                        if (base + (u64)lr + 1 > sizeof(work)) return -ENAMETOOLONG;
                        memcpy(work, acc, base);
                        memcpy(work + base, linkbuf, (u64)lr);
                        wlen = base + (u64)lr;
                    }
                    if (!is_final) {
                        u64 rlen = strlen(rest);
                        if (wlen + 1 + rlen + 1 > sizeof(work)) return -ENAMETOOLONG;
                        work[wlen++] = '/';
                        memcpy(work + wlen, rest, rlen);
                        wlen += rlen;
                    }
                    work[wlen] = 0;
                    memcpy(cur, work, wlen + 1);
                    restarted = true;
                    break;
                }
            }
        }
        if (!restarted) {
            if (acc_len == 0) { acc[0] = '/'; acc[1] = 0; acc_len = 1; }
            if ((u64)rootlen + acc_len + 1 > out_cap) return -ENAMETOOLONG;
            memcpy(out, root, (u64)rootlen);
            memcpy(out + rootlen, acc, acc_len + 1);
            if (out_guest_rel && acc_len + 1 <= rel_cap) {
                memcpy(out_guest_rel, acc, acc_len + 1);
            }
            return 0;
        }
    }

    // Too many symlink levels — fall back to direct prefix
    u64 flen = strlen(cur);
    if ((u64)rootlen + flen + 1 > out_cap) return -ENAMETOOLONG;
    memcpy(out, root, (u64)rootlen);
    memcpy(out + rootlen, cur, flen + 1);
    if (out_guest_rel && flen + 1 <= rel_cap) memcpy(out_guest_rel, cur, flen + 1);
    return 0;
}

namespace {

static int translate_path(const char* guest, PathBuf& out, bool follow_final = true) {
    return resolve_guest_path(guest, out.p, sizeof(out.p), follow_final);
}

static i64 do_execve(const char* path, char** argv, char** envp) {
    if (!path || !path[0]) return -ENOENT;

    // Resolve target inside container rootfs and verify it exists before replacing
    // this process with libcos_runtime.so (so execvp() PATH search gets -ENOENT cleanly).
    char host_target[512];
    char guest_target[320];
    int re = resolve_guest_path(path, host_target, sizeof(host_target), true,
                                guest_target, sizeof(guest_target));
    if (re < 0) return re;
    i64 tfd = sc(N_openat, (u64)-100, (u64)host_target, 02000000 /* O_CLOEXEC */);
    if (tfd < 0) return tfd;
    u8 hdr[4] = {0, 0, 0, 0};
    i64 hn = sc(N_pread, (u64)tfd, (u64)hdr, 4, 0);
    sc(N_close, (u64)tfd);
    if (hn < 4) return -ENOEXEC;
    // Only ELF64 binaries can be loaded by libcos_runtime.so; scripts return -ENOEXEC
    // so Bionic execvp() falls back to /system/bin/sh.
    if (!(hdr[0] == 0x7f && hdr[1] == 'E' && hdr[2] == 'L' && hdr[3] == 'F')) {
        return -ENOEXEC;
    }

    if (!self_exe[0]) {
        i64 n = sc(N_readlinkat, (u64)-100, (u64)"/proc/self/exe",
                   (u64)self_exe, sizeof(self_exe) - 1);
        if (n > 0) self_exe[n] = 0;
        else return -ENOENT;
    }

    // Build argv: [self_exe, "+ROOT", resolved_guest_path, argv0, argv1...]
    char root_arg[272];
    root_arg[0] = '+'; // Mark seccomp filter already inherited
    memcpy(root_arg + 1, root, (u64)rootlen + 1);

    const char* exec_guest = guest_target[0] ? guest_target : path;
    int ac = 0;
    while (argv && argv[ac] && ac < 240) ac++;
    char* nav[256];
    int k = 0;
    nav[k++] = self_exe;
    nav[k++] = root_arg;
    nav[k++] = (char*)exec_guest;
    if (ac == 0) {
        nav[k++] = (char*)exec_guest;
    } else {
        for (int i = 0; i < ac; i++) nav[k++] = argv[i];
    }
    nav[k] = nullptr;

    return sc(N_execve, (u64)self_exe, (u64)nav, (u64)envp);
}

static const char* remap_xattr(const char* name, char* buf, u64 cap) {
    if (!name) return name;
    if (pre(name, "security.")) {
        const char* pfx = "user.cos.";
        u64 pl = strlen(pfx), sl = strlen(name + 9);
        if (pl + sl + 1 <= cap) {
            memcpy(buf, pfx, pl);
            memcpy(buf + pl, name + 9, sl + 1);
            return buf;
        }
    }
    return name;
}

} // namespace

extern "C" i64 rt_sys(u64* x) {
    u64 nr = x[8];

    switch (nr) {
        case N_openat: {
            const char* g = (const char*)x[1];
            if (g && (pre(g, "/dev/") || pre(g, "/sys/fs/selinux/") || pre(g, "/proc/oplus") || pre(g, "/proc/oppo"))) {
                i64 r = dev_open(g, (int)x[2]);
                if (r != -ENOENT) return r;
            }
            PathBuf pb;
            bool follow = ((x[2] & 0x20000 /* O_NOFOLLOW */) == 0);
            int e = translate_path(g, pb, follow);
            if (e) return e;
            return sc(N_openat, x[0], (u64)pb.p, x[2], x[3]);
        }
        case N_openat2: {
            PathBuf pb;
            int e = translate_path((const char*)x[1], pb, true);
            if (e) return e;
            return sc(N_openat2, x[0], (u64)pb.p, x[2], x[3]);
        }
        case N_faccessat:
        case N_faccessat2:
        case N_fstatat:
        case N_mkdirat:
        case N_unlinkat:
        case N_fchmodat:
        case N_fchownat: {
            bool follow = true;
            if (nr == N_unlinkat || nr == N_mkdirat) follow = false;
            else if (nr == N_fstatat && (x[3] & 0x100 /* AT_SYMLINK_NOFOLLOW */)) follow = false;
            else if ((nr == N_fchownat || nr == N_fchmodat) && (x[4] & 0x100)) follow = false;
            PathBuf pb;
            int e = translate_path((const char*)x[1], pb, follow);
            if (e) return e;
            if (nr == N_fchownat) return 0; // Virtual ownership
            return sc((long)nr, x[0], (u64)pb.p, x[2], x[3], x[4]);
        }
        case N_statx: {
            bool follow = ((x[2] & 0x100 /* AT_SYMLINK_NOFOLLOW */) == 0);
            PathBuf pb;
            int e = translate_path((const char*)x[1], pb, follow);
            if (e) return e;
            return sc(N_statx, x[0], (u64)pb.p, x[2], x[3], x[4]);
        }
        case N_readlinkat: {
            const char* g = (const char*)x[1];
            if (g && eq(g, "/proc/self/exe") && prog_path) {
                u64 l = strlen(prog_path);
                if (l > x[3]) l = x[3];
                memcpy((void*)x[2], prog_path, l);
                return (i64)l;
            }
            PathBuf pb;
            int e = translate_path(g, pb, false);
            if (e) return e;
            return sc(N_readlinkat, x[0], (u64)pb.p, x[2], x[3]);
        }
        case N_renameat:
        case N_renameat2: {
            PathBuf p1, p2;
            int e1 = translate_path((const char*)x[1], p1, false);
            int e2 = translate_path((const char*)x[3], p2, false);
            if (e1) return e1;
            if (e2) return e2;
            return sc((long)nr, x[0], (u64)p1.p, x[2], (u64)p2.p, x[4]);
        }
        case N_chdir: {
            PathBuf pb;
            int e = translate_path((const char*)x[0], pb);
            if (e) return e;
            return sc(N_chdir, (u64)pb.p);
        }
        case N_getcwd: {
            i64 r = sc(N_getcwd, x[0], x[1]);
            if (r > 0 && pre((const char*)x[0], root)) {
                char* b = (char*)x[0];
                u64 rem = strlen(b + rootlen);
                if (rem == 0) { b[0] = '/'; b[1] = 0; return 2; }
                memcpy(b, b + rootlen, rem + 1);
                return (i64)rem + 1;
            }
            return r;
        }
        case N_ioctl: {
            i64 r = 0;
            if (dev_ioctl(x[0], (u32)x[1], x[2], r)) return r;
            return sc(N_ioctl, x[0], x[1], x[2]);
        }
        case N_mmap: {
            i64 r = 0;
            if (binder_mmap(x, r)) return r;
            return sc(N_mmap, x[0], x[1], x[2], x[3], x[4], x[5]);
        }
        case N_execve:
            return do_execve((const char*)x[0], (char**)x[1], (char**)x[2]);
        case N_execveat:
            // Android 16/17 Bionic execve() delegates to __execveat(AT_FDCWD, path, argv, envp, 0)
            return do_execve((const char*)x[1], (char**)x[2], (char**)x[3]);

        // Virtual xattrs (SELinux labels stored in user.cos.*)
        case N_setxattr:
        case N_lsetxattr:
        case N_getxattr:
        case N_lgetxattr:
        case N_removexattr:
        case N_lremovexattr: {
            PathBuf pb;
            char xbuf[128];
            bool follow = (nr == N_setxattr || nr == N_getxattr || nr == N_removexattr);
            int e = translate_path((const char*)x[0], pb, follow);
            if (e) return e;
            const char* xn = remap_xattr((const char*)x[1], xbuf, sizeof(xbuf));
            return sc((long)nr, (u64)pb.p, (u64)xn, x[2], x[3], x[4]);
        }
        case N_fsetxattr:
        case N_fgetxattr: {
            char xbuf[128];
            const char* xn = remap_xattr((const char*)x[1], xbuf, sizeof(xbuf));
            return sc((long)nr, x[0], (u64)xn, x[2], x[3], x[4]);
        }

        // Virtualized privileged ops (unrooted app cannot mount/chroot/capset/bpf)
        case N_mount:
        case N_umount2:
        case N_pivot_root:
        case N_chroot:
        case N_fchown:
        case N_capset:
        case N_sethostname:
        case N_setdomainname:
        case N_bpf:
            return 0;

        case N_statfs:
            if (x[0] && eq((const char*)x[0], "/sys/fs/selinux")) {
                memset((void*)x[1], 0, 120);
                *(u64*)x[1] = 0xf97cff8cul; // SELINUX_MAGIC
                ((u64*)x[1])[1] = host_pagesz;
                return 0;
            }
            {
                PathBuf pb;
                int e = translate_path((const char*)x[0], pb);
                if (e) return e;
                return sc(N_statfs, (u64)pb.p, x[1]);
            }

        case N_capget:
            if (x[1]) {
                u32* d = (u32*)x[1];
                u32 mask = (cred.euid == 0) ? ~0u : 0u;
                d[0] = d[1] = d[3] = d[4] = mask;
                d[2] = d[5] = 0;
            } else if (x[0]) {
                *(u32*)x[0] = 0x20080522u;
            }
            return 0;

        // Virtualized credentials
        case N_getuid:  return cred.ruid;
        case N_geteuid: return cred.euid;
        case N_getgid:  return cred.rgid;
        case N_getegid: return cred.egid;
        case N_setuid:  cred.ruid = cred.euid = cred.suid = (u32)x[0]; return 0;
        case N_setgid:  cred.rgid = cred.egid = cred.sgid = (u32)x[0]; return 0;
        case N_setreuid:
            if ((u32)x[0] != ~0u) cred.ruid = (u32)x[0];
            if ((u32)x[1] != ~0u) cred.euid = (u32)x[1];
            return 0;
        case N_setregid:
            if ((u32)x[0] != ~0u) cred.rgid = (u32)x[0];
            if ((u32)x[1] != ~0u) cred.egid = (u32)x[1];
            return 0;
        case N_setresuid:
            if ((u32)x[0] != ~0u) cred.ruid = (u32)x[0];
            if ((u32)x[1] != ~0u) cred.euid = (u32)x[1];
            if ((u32)x[2] != ~0u) cred.suid = (u32)x[2];
            return 0;
        case N_setresgid:
            if ((u32)x[0] != ~0u) cred.rgid = (u32)x[0];
            if ((u32)x[1] != ~0u) cred.egid = (u32)x[1];
            if ((u32)x[2] != ~0u) cred.sgid = (u32)x[2];
            return 0;
        case N_getresuid:
            if (x[0]) *(u32*)x[0] = cred.ruid;
            if (x[1]) *(u32*)x[1] = cred.euid;
            if (x[2]) *(u32*)x[2] = cred.suid;
            return 0;
        case N_getresgid:
            if (x[0]) *(u32*)x[0] = cred.rgid;
            if (x[1]) *(u32*)x[1] = cred.egid;
            if (x[2]) *(u32*)x[2] = cred.sgid;
            return 0;
        case N_setfsuid: { u32 o = cred.euid; if ((u32)x[0] != ~0u) cred.euid = (u32)x[0]; return o; }
        case N_setfsgid: { u32 o = cred.egid; if ((u32)x[0] != ~0u) cred.egid = (u32)x[0]; return o; }
        case N_getgroups:
            if ((int)x[0] == 0) return cred.ngroups;
            if ((int)x[0] < cred.ngroups) return -EINVAL;
            memcpy((void*)x[1], cred.groups, (u64)cred.ngroups * 4);
            return cred.ngroups;
        case N_setgroups:
            if (x[0] > 64) return -EINVAL;
            cred.ngroups = (int)x[0];
            memcpy(cred.groups, (const void*)x[1], x[0] * 4);
            return 0;

        // Accept guest seccomp/prctl requests without overriding our runtime filter
        case N_seccomp:
            return (x[0] == 1 && !x[2]) ? -EFAULT : 0;
        case N_prctl:
            if (x[0] == 22 /* PR_SET_SECCOMP */) return (x[1] == 2 && !x[2]) ? -EFAULT : 0;
            if (x[0] == 38 /* PR_SET_NO_NEW_PRIVS */) return 0;
            return sc(N_prctl, x[0], x[1], x[2], x[3], x[4]);

        // Prevent guest reboot from doing anything outside container
        case N_reboot:
            say("cos_runtime: guest requested reboot (cmd=0x%x)\n", x[2]);
            sc(N_exit_group, 42);
            return 0;

        case N_setpriority: {
            i64 r = sc(N_setpriority, x[0], x[1], x[2]);
            return (r == -EPERM || r == -EACCES) ? 0 : r;
        }
        case N_rt_sigaction:
            if (x[0] == 31) return 0; // Protect runtime's SIGSYS handler
            if (x[1]) {
                // Strip SIGSYS (bit 30) from sa_mask so guest signal handlers
                // (e.g. init's sigfillset reboot/crash handlers) never mask SIGSYS.
                struct { void* h; u64 flags; void* rest; u64 mask; } sa;
                memcpy(&sa, (const void*)x[1], sizeof(sa));
                sa.mask &= ~(1ul << 30);
                return sc(N_rt_sigaction, x[0], (u64)&sa, x[2], x[3]);
            }
            return sc(N_rt_sigaction, x[0], 0, x[2], x[3]);
        case N_rt_sigprocmask: {
            if (!x[1]) return sc(N_rt_sigprocmask, x[0], 0, x[2], x[3]);
            u64 m = *(u64*)x[1];
            if (x[0] != 1) m &= ~(1ul << 30);
            return sc(N_rt_sigprocmask, x[0], (u64)&m, x[2], x[3]);
        }

        default:
            return sc((long)nr, x[0], x[1], x[2], x[3], x[4], x[5]);
    }
}
