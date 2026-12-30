// Binary-search seccomp-bpf safety net under Bionic's patched svc #0 calls.
// Any unpatched syscall in COS_CALLS() coming from outside [RT_BASE, RT_END)
// traps to SIGSYS and is answered in-process by rt_sys().
#include "rt.h"
#include "calls.h"

namespace {

struct SockFilter {
    u16 code;
    u8  jt;
    u8  jf;
    u32 k;
};

struct SockFprog {
    u16 len;
    SockFilter* filter;
};

static const u16 kIntercepted[] = {
#define X(n) n,
    COS_CALLS(X)
#undef X
};
static constexpr int kNumCalls = (int)(sizeof(kIntercepted) / sizeof(kIntercepted[0]));

struct SigInfo {
    int sig, err, code, pad;
    u64 addr;
    int nr;
    u32 arch;
};

struct UContext {
    u64 flags, link, ss_sp;
    int ss_flags, pad0;
    u64 ss_size;
    u64 sigmask;
    u8  pad1[120];
    u64 pad2;
    u64 fault_addr;
    u64 regs[31];
    u64 sp, pc, pstate;
};

static void on_sigsys(int, SigInfo* info, UContext* uc) {
    if (!info || info->code != 1 /* SYS_SECCOMP */) return;
    if (uc->pc >= RT_BASE && uc->pc < RT_END) {
        // Android's host app seccomp refused an internal runtime syscall
        uc->regs[0] = (u64)-ENOSYS;
        return;
    }
    if (uc->regs[8] == N_rt_sigprocmask) {
        u64 old = uc->sigmask;
        u64* set = (u64*)uc->regs[1];
        if (set) {
            u64 m = *set;
            uc->sigmask = (uc->regs[0] == 0) ? (old | m)
                        : (uc->regs[0] == 1) ? (old & ~m) : m;
            uc->sigmask &= ~(1ul << 30); // Never mask SIGSYS (31)
        }
        if (uc->regs[2]) *(u64*)uc->regs[2] = old;
        uc->regs[0] = 0;
        return;
    }
    uc->regs[0] = (u64)rt_sys(uc->regs);
}

struct KSigAction {
    void* handler;
    u64   flags;
    void* restorer;
    u64   mask;
};

static void emit_bsearch(SockFilter* f, int& n, u32* bounds, int lo, int hi) {
    if (lo == hi) {
        f[n++] = {0x06 /* BPF_RET|BPF_K */, 0, 0, (lo & 1) ? 1u : 0x7fff0000u};
        return;
    }
    int mid = (lo + hi) / 2;
    int at = n++;
    int l0 = n;
    emit_bsearch(f, n, bounds, lo, mid);
    int len = n - l0;
    if (len > 255) die("cos_runtime: seccomp filter jump overflow");
    f[at] = {0x35 /* BPF_JMP|BPF_JGE|BPF_K */, (u8)len, 0, bounds[mid]};
    emit_bsearch(f, n, bounds, mid + 1, hi);
}

} // namespace

int install_filter() {
    static SockFilter prog[640];
    int n = 0;
    auto op = [&](u16 c, u32 k, u8 jt = 0, u8 jf = 0) { prog[n++] = {c, jt, jf, k}; };

    // Load seccomp_data.nr (offset 0)
    op(0x20, 0);

    u32 bounds[2 * kNumCalls + 2];
    int nb = 0;
    for (int i = 0; i < kNumCalls; i++) {
        if (i == 0 || kIntercepted[i] != kIntercepted[i - 1] + 1) {
            bounds[nb++] = kIntercepted[i];
        }
        if (i == kNumCalls - 1 || kIntercepted[i + 1] != kIntercepted[i] + 1) {
            bounds[nb++] = (u32)kIntercepted[i] + 1;
        }
    }

    emit_bsearch(prog, n, bounds, 0, nb);

    int tail = n;
    for (int i = 1; i < tail; i++) {
        if (prog[i].code == 0x06 && prog[i].k == 1) {
            prog[i] = {0x05 /* BPF_JMP|BPF_JA */, 0, 0, (u32)(tail - i - 1)};
        }
    }

    // Allow syscalls originating inside [RT_BASE, RT_END)
    op(0x20, 12); // instruction_pointer high 32 bits
    op(0x15, (u32)(RT_BASE >> 32), 0, 2);
    op(0x20, 8);  // instruction_pointer low 32 bits
    op(0x35, (u32)(RT_END - RT_BASE), 0, 1);
    op(0x06, 0x00030000u); // SECCOMP_RET_TRAP (SIGSYS)
    op(0x06, 0x7fff0000u); // SECCOMP_RET_ALLOW

    SockFprog fprog = {(u16)n, prog};
    i64 r = sc(N_prctl, 38 /* PR_SET_NO_NEW_PRIVS */, 1, 0, 0, 0);
    if (r) return (int)r;
    return (int)sc(N_prctl, 22 /* PR_SET_SECCOMP */, 2 /* SECCOMP_MODE_FILTER */, (u64)&fprog);
}

void install_sigsys() {
    KSigAction sa = {
        (void*)on_sigsys,
        0x4ul | 0x04000000ul | 0x10000000ul | 0x40000000ul, // SA_SIGINFO|SA_RESTORER|SA_RESTART|SA_NODEFER
        (void*)rt_sigreturn,
        0
    };
    sc(N_rt_sigaction, 31 /* SIGSYS */, (u64)&sa, 0, 8);
    u64 unmask = 1ul << 30;
    sc(N_rt_sigprocmask, 1 /* SIG_UNBLOCK */, (u64)&unmask, 0, 8);
}
