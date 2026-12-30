// ColorBox ARM64 freestanding userspace kernel runtime header.
// Compiled without libc (-ffreestanding -mgeneral-regs-only) so it coexists
// cleanly inside ColorOS 17 / Android 17 Bionic processes at fixed RT_BASE.
#pragma once

typedef unsigned long  u64;
typedef long           i64;
typedef unsigned int   u32;
typedef int            i32;
typedef unsigned short u16;
typedef unsigned char  u8;
typedef signed char    i8;

// Fixed load address for cos_runtime on arm64-v8a; seccomp allows direct
// syscalls originating inside [RT_BASE, RT_END) without trapping.
#define RT_BASE 0x2000000000ul
#define RT_END  0x2000400000ul

static inline i64 sc(long n, u64 a = 0, u64 b = 0, u64 c = 0,
                     u64 d = 0, u64 e = 0, u64 f = 0) {
    register u64 x8 asm("x8") = (u64)n;
    register u64 x0 asm("x0") = a;
    register u64 x1 asm("x1") = b;
    register u64 x2 asm("x2") = c;
    register u64 x3 asm("x3") = d;
    register u64 x4 asm("x4") = e;
    register u64 x5 asm("x5") = f;
    asm volatile("svc #0"
                 : "+r"(x0)
                 : "r"(x8), "r"(x1), "r"(x2), "r"(x3), "r"(x4), "r"(x5)
                 : "memory", "cc");
    return (i64)x0;
}

// ARM64 Linux syscall numbers (asm-generic/unistd.h)
enum {
    N_setxattr      = 5,
    N_lsetxattr     = 6,
    N_fsetxattr     = 7,
    N_getxattr      = 8,
    N_lgetxattr     = 9,
    N_fgetxattr     = 10,
    N_listxattr     = 11,
    N_llistxattr    = 12,
    N_removexattr   = 14,
    N_lremovexattr  = 15,
    N_getcwd        = 17,
    N_dup3          = 24,
    N_fcntl         = 25,
    N_ioctl         = 29,
    N_mkdirat       = 34,
    N_unlinkat      = 35,
    N_symlinkat     = 36,
    N_linkat        = 37,
    N_renameat      = 38,
    N_umount2       = 39,
    N_mount         = 40,
    N_pivot_root    = 41,
    N_statfs        = 43,
    N_truncate      = 45,
    N_ftruncate     = 46,
    N_faccessat     = 48,
    N_chdir         = 49,
    N_chroot        = 51,
    N_fchmod        = 52,
    N_fchmodat      = 53,
    N_fchownat      = 54,
    N_fchown        = 55,
    N_openat        = 56,
    N_close         = 57,
    N_lseek         = 62,
    N_read          = 63,
    N_write         = 64,
    N_pread         = 67,
    N_pwrite        = 68,
    N_ppoll         = 73,
    N_readlinkat    = 78,
    N_fstatat       = 79,
    N_fstat         = 80,
    N_capget        = 90,
    N_capset        = 91,
    N_exit          = 93,
    N_exit_group    = 94,
    N_futex         = 98,
    N_clock_gettime = 113,
    N_sched_setaff  = 122,
    N_kill          = 129,
    N_tkill         = 130,
    N_tgkill        = 131,
    N_sigaltstack   = 132,
    N_rt_sigaction  = 134,
    N_rt_sigprocmask = 135,
    N_setpriority   = 140,
    N_reboot        = 142,
    N_setregid      = 143,
    N_setgid        = 144,
    N_setreuid      = 145,
    N_setuid        = 146,
    N_setresuid     = 147,
    N_getresuid     = 148,
    N_setresgid     = 149,
    N_getresgid     = 150,
    N_setfsuid      = 151,
    N_setfsgid      = 152,
    N_getgroups     = 158,
    N_setgroups     = 159,
    N_uname         = 160,
    N_sethostname   = 161,
    N_setdomainname = 162,
    N_prctl         = 167,
    N_getpid        = 172,
    N_getppid       = 173,
    N_getuid        = 174,
    N_geteuid       = 175,
    N_getgid        = 176,
    N_getegid       = 177,
    N_gettid        = 178,
    N_socket        = 198,
    N_socketpair    = 199,
    N_bind          = 200,
    N_connect       = 203,
    N_getsockname   = 204,
    N_getpeername   = 205,
    N_sendto        = 206,
    N_recvfrom      = 207,
    N_setsockopt    = 208,
    N_getsockopt    = 209,
    N_sendmsg       = 211,
    N_recvmsg       = 212,
    N_munmap        = 215,
    N_execve        = 221,
    N_mmap          = 222,
    N_mprotect      = 226,
    N_accept4       = 242,
    N_renameat2     = 276,
    N_seccomp       = 277,
    N_memfd_create  = 279,
    N_bpf           = 280,
    N_execveat      = 281,
    N_statx         = 291,
    N_openat2       = 437,
    N_faccessat2    = 439,
};

enum {
    EPERM        = 1,
    ENOENT       = 2,
    ESRCH        = 3,
    EINTR        = 4,
    EIO          = 5,
    ENOEXEC      = 8,
    EBADF        = 9,
    EAGAIN       = 11,
    ENOMEM       = 12,
    EACCES       = 13,
    EFAULT       = 14,
    EBUSY        = 16,
    EEXIST       = 17,
    ENOTDIR      = 20,
    EINVAL       = 22,
    ENOTTY       = 25,
    ERANGE       = 34,
    ENAMETOOLONG = 36,
    ENOSYS       = 38,
    ENODATA      = 61,
    EOPNOTSUPP   = 95,
};

extern "C" {
void* memcpy(void* dst, const void* src, u64 n);
void* memset(void* dst, int v, u64 n);
int   memcmp(const void* a, const void* b, u64 n);
u64   strlen(const char* s);
}

static inline bool eq(const char* a, const char* b) {
    while (*a && *a == *b) { a++; b++; }
    return *a == *b;
}

static inline bool pre(const char* s, const char* p) {
    while (*p) if (*s++ != *p++) return false;
    return true;
}

extern char root[256];
extern int  rootlen;
extern int  trace;
extern u64  host_pagesz;
extern const char* prog_path;

void say(const char* fmt, ...);
[[noreturn]] void die(const char* fmt, ...);

extern "C" i64 rt_sys(u64* regs);
extern "C" void rt_entry();
extern "C" void rt_jump(u64 sp, u64 entry);
extern "C" void rt_sigreturn();

int  install_filter();
void install_sigsys();
int  resolve_guest_path(const char* guest, char* out, u64 out_cap, bool follow_final, char* out_guest_rel = nullptr, u64 rel_cap = 0);

// Device & Binder hooks
i64  dev_open(const char* guest_path, int flags);
bool dev_ioctl(u64 fd, u32 cmd, u64 arg, i64& out_ret);
bool binder_open(int ctx, int& out_fd);
bool binder_ioctl(u64 fd, u32 cmd, u64 arg, i64& out_ret);
bool binder_mmap(u64* x, i64& out_ret);
void binder_died(u32 pid);
void binder_show();
void daemon_main();
