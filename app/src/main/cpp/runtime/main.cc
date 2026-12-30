// ColorBox freestanding ARM64 ELF64 loader & userspace runtime entry.
// Supports both 4 KB and 16 KB host page sizes (Pixel 9 Pro / Android 15-17),
// maps Bionic linker64 + patched .stubs fast-path pages, and runs:
//   libcos_runtime.so --info
//   libcos_runtime.so -d <ROOT>           (watchdog daemon + arena creator)
//   libcos_runtime.so -b <ROOT>           (3-domain Binder inspector)
//   libcos_runtime.so [+]ROOT PROG ARGS.. (launch ColorOS 17 / AOSP guest ELF)
#include "arena.h"
#include <stdarg.h>

char root[256];
int  rootlen = 0;
int  trace = 0;
u64  host_pagesz = 4096;
const char* prog_path = nullptr;

extern "C" {
void* memcpy(void* d, const void* s, u64 n) {
    u8* dst = (u8*)d;
    const u8* src = (const u8*)s;
    while (n--) *dst++ = *src++;
    return d;
}
void* memset(void* d, int v, u64 n) {
    u8* dst = (u8*)d;
    while (n--) *dst++ = (u8)v;
    return d;
}
int memcmp(const void* a, const void* b, u64 n) {
    const u8* x = (const u8*)a;
    const u8* y = (const u8*)b;
    while (n--) {
        if (*x != *y) return (int)*x - (int)*y;
        x++; y++;
    }
    return 0;
}
u64 strlen(const char* s) {
    u64 n = 0;
    while (s[n]) n++;
    return n;
}
} // extern "C"

static int vfmt(char* b, int cap, const char* f, va_list ap) {
    int n = 0;
    auto put = [&](char c) { if (n + 1 < cap) b[n++] = c; };
    for (; *f; f++) {
        if (*f != '%') { put(*f); continue; }
        f++;
        if (*f == 's') {
            const char* s = va_arg(ap, const char*);
            if (!s) s = "(null)";
            while (*s) put(*s++);
        } else if (*f == 'd' || *f == 'x') {
            u64 v = va_arg(ap, u64);
            int base = (*f == 'd') ? 10 : 16;
            if (base == 10 && (i64)v < 0) { put('-'); v = (u64)(-(i64)v); }
            char tmp[24];
            int k = 0;
            do { tmp[k++] = "0123456789abcdef"[v % (u64)base]; } while (v /= (u64)base);
            while (k) put(tmp[--k]);
        } else {
            put(*f);
        }
    }
    b[n] = 0;
    return n;
}

void say(const char* f, ...) {
    char buf[768];
    va_list ap;
    va_start(ap, f);
    int n = vfmt(buf, sizeof(buf), f, ap);
    va_end(ap);
    sc(N_write, 1, (u64)buf, (u64)n);
    if (rootlen > 0) {
        char p[320];
        memcpy(p, root, (u64)rootlen);
        const char* s = "/../run/rt.log";
        memcpy(p + rootlen, s, strlen(s) + 1);
        i64 fd = sc(N_openat, (u64)-100, (u64)p, 02101 | 02000000, 0600);
        if (fd >= 0) {
            sc(N_write, (u64)fd, (u64)buf, (u64)n);
            sc(N_close, (u64)fd);
        }
    }
}

[[noreturn]] void die(const char* f, ...) {
    char buf[768];
    va_list ap;
    va_start(ap, f);
    int n = vfmt(buf, sizeof(buf) - 1, f, ap);
    va_end(ap);
    buf[n++] = '\n';
    sc(N_write, 2, (u64)buf, (u64)n);
    for (;;) sc(N_exit_group, 127);
}

namespace {

struct Elf64Ehdr {
    u8  ident[16];
    u16 type, machine;
    u32 version;
    u64 entry, phoff, shoff;
    u32 flags;
    u16 ehsize, phentsize, phnum, shentsize, shnum, shstrndx;
};

struct Elf64Phdr {
    u32 type, flags;
    u64 offset, vaddr, paddr, filesz, memsz, align;
};

struct LoadedImg {
    u64  entry;
    u64  phdr;
    u64  base;
    int  phnum;
    char interp[256];
};

static i64 open_in_root(const char* guest_path, char* resolved_rel = nullptr, u64 rel_cap = 0) {
    char p[512];
    int e = resolve_guest_path(guest_path, p, sizeof(p), true, resolved_rel, rel_cap);
    if (e < 0) return e;
    return sc(N_openat, (u64)-100, (u64)p, 02000000 /* O_CLOEXEC */);
}

static int load_elf64(const char* path, LoadedImg& out, bool check_stubs) {
    char resolved_rel[320];
    resolved_rel[0] = 0;
    i64 fd = open_in_root(path, resolved_rel, sizeof(resolved_rel));
    if (fd < 0) return (int)fd;

    Elf64Ehdr eh;
    if (sc(N_pread, (u64)fd, (u64)&eh, sizeof(eh), 0) != (i64)sizeof(eh) ||
        *(u32*)eh.ident != 0x464c457fu || eh.machine != 183 /* EM_AARCH64 */ ||
        eh.phnum > 32) {
        sc(N_close, (u64)fd);
        return -EINVAL;
    }

    Elf64Phdr ph[32];
    sc(N_pread, (u64)fd, (u64)ph, (u64)eh.phnum * sizeof(Elf64Phdr), eh.phoff);

    u64 pmask = ~(host_pagesz - 1ul);
    u64 lo = ~0ul, hi = 0;
    out.interp[0] = 0;
    out.phdr = 0;

    for (int i = 0; i < eh.phnum; i++) {
        if (ph[i].type == 1 /* PT_LOAD */) {
            if (ph[i].vaddr < lo) lo = ph[i].vaddr;
            if (ph[i].vaddr + ph[i].memsz > hi) hi = ph[i].vaddr + ph[i].memsz;
        } else if (ph[i].type == 3 /* PT_INTERP */ && ph[i].filesz < sizeof(out.interp)) {
            sc(N_pread, (u64)fd, (u64)out.interp, ph[i].filesz, ph[i].offset);
            out.interp[ph[i].filesz] = 0;
        }
    }
    lo &= pmask;
    hi = (hi + host_pagesz - 1ul) & pmask;

    // Optional Bionic .stubs trampoline page mapped directly behind linker64
    // Check resolved symlink target (e.g. /apex/com.android.runtime/bin/linker64.stubs)
    u64 stub_len = 0;
    i64 stub_fd = -1;
    if (check_stubs) {
        const char* stub_base = resolved_rel[0] ? resolved_rel : path;
        char sp[336];
        u64 plen = strlen(stub_base);
        if (plen + 7 < sizeof(sp)) {
            memcpy(sp, stub_base, plen);
            memcpy(sp + plen, ".stubs", 7);
            stub_fd = open_in_root(sp);
            if (stub_fd >= 0) {
                i64 sz = sc(N_lseek, (u64)stub_fd, 0, 2 /* SEEK_END */);
                if (sz > 0) stub_len = ((u64)sz + host_pagesz - 1ul) & pmask;
            }
        }
    }

    u64 total = (hi - lo) + stub_len;
    u64 map_base = (u64)sc(N_mmap, eh.type == 2 ? lo : 0, total, 0,
                           0x22 /* MAP_PRIVATE|MAP_ANONYMOUS */, (u64)-1, 0);
    if (map_base > (u64)-4096l) {
        if (stub_fd >= 0) sc(N_close, (u64)stub_fd);
        sc(N_close, (u64)fd);
        return (int)(i64)map_base;
    }
    out.base = map_base - lo;

    for (int i = 0; i < eh.phnum; i++) {
        if (ph[i].type != 1) continue;
        int prot = ((ph[i].flags & 4) ? 1 : 0) | ((ph[i].flags & 2) ? 2 : 0) |
                   ((ph[i].flags & 1) ? 4 : 0);
        u64 seg_start = out.base + (ph[i].vaddr & pmask);
        u64 file_end  = out.base + ph[i].vaddr + ph[i].filesz;
        u64 mem_end   = out.base + ph[i].vaddr + ph[i].memsz;
        u64 fpage_end = (file_end + host_pagesz - 1ul) & pmask;

        if (ph[i].filesz) {
            i64 k = sc(N_mmap, seg_start, file_end - seg_start, (u64)prot,
                       0x12 /* MAP_PRIVATE|MAP_FIXED */, (u64)fd, ph[i].offset & pmask);
            if (k < 0 && k > -4096) return (int)k;
        } else {
            fpage_end = seg_start;
        }
        if (mem_end > file_end) {
            if ((prot & 2) && file_end < fpage_end) {
                memset((void*)file_end, 0, fpage_end - file_end);
            }
            u64 zend = (mem_end + host_pagesz - 1ul) & pmask;
            if (zend > fpage_end) {
                sc(N_mmap, fpage_end, zend - fpage_end, (u64)prot,
                   0x32 /* MAP_PRIVATE|MAP_ANONYMOUS|MAP_FIXED */, (u64)-1, 0);
            }
        }
        if (eh.phoff >= ph[i].offset && eh.phoff < ph[i].offset + ph[i].filesz) {
            out.phdr = out.base + ph[i].vaddr + (eh.phoff - ph[i].offset);
        }
    }

    if (stub_fd >= 0 && stub_len > 0) {
        sc(N_mmap, map_base + (hi - lo), stub_len, 5 /* PROT_READ|PROT_EXEC */,
           0x12, (u64)stub_fd, 0);
        sc(N_close, (u64)stub_fd);
    }

    out.entry = out.base + eh.entry;
    out.phnum = eh.phnum;
    sc(N_close, (u64)fd);
    return 0;
}

} // namespace

extern "C" void rt_main(u64* sp) {
    int argc = (int)sp[0];
    char** argv = (char**)(sp + 1);
    char** envp = argv + argc + 1;
    int ne = 0;
    while (envp[ne]) ne++;
    u64* auxv = (u64*)(envp + ne + 1);
    int na = 0;
    while (auxv[na * 2]) {
        if (auxv[na * 2] == 6 /* AT_PAGESZ */) host_pagesz = auxv[na * 2 + 1];
        na++;
    }
    na++; // include AT_NULL

    if (argc >= 2 && eq(argv[1], "--info")) {
        say("cos_runtime arch=arm64-v8a rt_base=0x%x rt_entry=0x%x pagesz=%d binder_domains=3 sg=1\n",
            (u64)RT_BASE, (u64)&rt_entry, host_pagesz);
        sc(N_exit_group, 0);
    }

    if (argc == 3 && eq(argv[1], "-d")) {
        rootlen = (int)strlen(argv[2]);
        if (rootlen <= 0 || rootlen >= 250) die("cos_runtime: invalid root");
        memcpy(root, argv[2], (u64)rootlen + 1);
        daemon_main();
    }

    if (argc == 3 && eq(argv[1], "-b")) {
        rootlen = (int)strlen(argv[2]);
        if (rootlen <= 0 || rootlen >= 250) die("cos_runtime: invalid root");
        memcpy(root, argv[2], (u64)rootlen + 1);
        cos_rt::arena_attach(false);
        rootlen = 0; // Print to stdout only
        binder_show();
        sc(N_exit_group, 0);
    }

    if (argc < 4) {
        die("usage: libcos_runtime.so [--info | -d ROOT | -b ROOT | [+]ROOT PROG ARGV0 ...]");
    }

    char* r = argv[1];
    bool inherited = (*r == '+');
    if (inherited) r++;
    if (*r == '!') { trace = 1; r++; }

    rootlen = (int)strlen(r);
    if (rootlen <= 0 || rootlen >= 250 || r[0] != '/') die("cos_runtime: bad root path");
    memcpy(root, r, (u64)rootlen + 1);

    // Restore full CPU core affinity (Android app startup often pins to big cores)
    if (!inherited) {
        u64 all_cpus = ~0ul;
        sc(N_sched_setaff, 0, 8, (u64)&all_cpus);
    }

    prog_path = argv[2];
    LoadedImg main_img{}, interp_img{};
    int err = load_elf64(prog_path, main_img, false);
    if (err) die("cos_runtime: failed to load %s (err=%d)", prog_path, (u64)(i64)-err);
    if (main_img.interp[0]) {
        err = load_elf64(main_img.interp, interp_img, true);
        if (err) die("cos_runtime: failed to load interp %s (err=%d)", main_img.interp, (u64)(i64)-err);
    }

    int guest_argc = argc - 3;
    u64 stack_words = (u64)(1 + guest_argc + 1 + ne + 1 + na * 2);
    u64* v = (u64*)(((u64)__builtin_alloca(stack_words * 8 + 32) + 15ul) & ~15ul);
    u64* w = v;
    *w++ = (u64)guest_argc;
    for (int i = 0; i < guest_argc; i++) *w++ = (u64)argv[3 + i];
    *w++ = 0;
    for (int i = 0; i < ne; i++) *w++ = (u64)envp[i];
    *w++ = 0;

    for (int i = 0; i < na; i++) {
        u64 k = auxv[i * 2], val = auxv[i * 2 + 1];
        if (k == 3 /* AT_PHDR */)  val = main_img.phdr;
        else if (k == 5 /* AT_PHNUM */) val = (u64)main_img.phnum;
        else if (k == 7 /* AT_BASE */)  val = interp_img.entry ? interp_img.base : 0;
        else if (k == 9 /* AT_ENTRY */) val = main_img.entry;
        else if (k == 31 /* AT_EXECFN */) val = (u64)prog_path;
        else if (k >= 11 && k <= 14) val = 0; // AT_UID..AT_EGID = root inside container
        *w++ = k;
        *w++ = val;
    }

    cos_rt::arena_attach(false);
    if (!inherited) sc(N_chdir, (u64)root);

    install_sigsys();
    if (!inherited) {
        int fe = install_filter();
        if (fe) die("cos_runtime: seccomp install failed (%d)", (u64)(i64)-fe);
    }

    rt_jump((u64)v, interp_img.entry ? interp_img.entry : main_img.entry);
}
