// Shared-memory kernel state arena for ColorBox's 3-domain Android Binder
// (/dev/binder, /dev/hwbinder, /dev/vndbinder) and virtual process table.
#pragma once

#include "rt.h"

namespace cos_rt {

static constexpr int BINDER_CTX_COUNT = 3; // 0=binder, 1=hwbinder, 2=vndbinder
static constexpr int MAX_PROCS        = 256;
static constexpr int MAX_NODES        = 2048;
static constexpr int MAX_TXNS         = 1024;
static constexpr int MAX_REFS         = 4096;
static constexpr u64 ARENA_SIZE       = 16ul << 20; // 16 MiB shared arena
static constexpr u64 RING_PER_PROC    = 256ul << 10; // 256 KiB per-proc binder mmap
static constexpr u32 ARENA_MAGIC      = 0x434F5341u; // "COSA"

struct FutexLock {
    volatile u32 state;
};

static inline void lock_acquire(FutexLock& l) {
    u32 expected = 0;
    if (__atomic_compare_exchange_n(&l.state, &expected, 1, false,
                                    __ATOMIC_ACQUIRE, __ATOMIC_RELAXED)) {
        return;
    }
    for (;;) {
        if (expected == 2 ||
            __atomic_compare_exchange_n(&l.state, &expected, 2, false,
                                        __ATOMIC_ACQUIRE, __ATOMIC_RELAXED)) {
            sc(N_futex, (u64)&l.state, 0 /* FUTEX_WAIT */, 2, 0);
        }
        expected = 0;
        if (__atomic_compare_exchange_n(&l.state, &expected, 2, false,
                                        __ATOMIC_ACQUIRE, __ATOMIC_RELAXED)) {
            return;
        }
    }
}

static inline void lock_release(FutexLock& l) {
    if (__atomic_fetch_sub(&l.state, 1, __ATOMIC_RELEASE) != 1) {
        l.state = 0;
        sc(N_futex, (u64)&l.state, 1 /* FUTEX_WAKE */, 1, 0);
    }
}

struct BinderNode {
    u8  used;
    u8  ctx;         // 0=binder, 1=hwbinder, 2=vndbinder
    u16 owner_proc;  // index in Arena::procs
    u32 strong_refs;
    u64 ptr;
    u64 cookie;
    u32 flags;
};

struct BinderRef {
    u8  used;
    u8  ctx;
    u16 proc_idx;
    u32 handle;
    u32 node_idx;
    u32 strong;
    u32 weak;
};

struct BinderTxn {
    u8  used;
    u8  is_reply;
    u8  ctx;
    u8  has_sg;       // Scatter-gather transaction (BC_TRANSACTION_SG)
    u32 code;
    u32 flags;
    u32 sender_pid;
    u32 sender_euid;
    u16 from_proc;
    u16 to_proc;
    u64 target_ptr;
    u64 target_cookie;
    u64 data_offset;  // Offset inside target proc's mmap ring
    u64 data_size;
    u64 offsets_size;
    u64 sg_buffers_size;
    i32 next_in_queue;
};

struct BinderProc {
    u8  used;
    u8  dead;
    u8  ctx;
    u8  pad;
    u32 real_pid;
    u32 virtual_pid;
    u32 uid;
    u32 gid;
    u32 max_threads;
    u32 waiting_threads;
    u32 txns_served;
    u32 sg_txns_served;
    u64 mmap_user_base;
    u64 mmap_size;
    u64 ring_cursor;
    i32 todo_head;
    i32 todo_tail;
    volatile u32 wake_seq;
    char label[64];
    char selinux_ctx[64];
};

struct Arena {
    u32       magic;
    u32       version;
    FutexLock lock;
    u32       init_pid;
    u32       daemon_pid;
    u32       next_vpid;
    u32       total_txns[BINDER_CTX_COUNT];
    u32       total_sg_txns[BINDER_CTX_COUNT];
    i32       context_mgr_node[BINDER_CTX_COUNT]; // -1 = none
    BinderProc procs[MAX_PROCS];
    BinderNode nodes[MAX_NODES];
    BinderRef  refs[MAX_REFS];
    BinderTxn  txns[MAX_TXNS];
    // Per-process binder buffer pool follows header (offset 8 MiB .. 16 MiB)
    u64       pool_offset;
    u64       pool_cursor;
};

extern Arena* A;
bool arena_attach(bool create_if_missing);
bool arena_have();
int  arena_register_proc(int ctx, u32 rpid, const char* label);

} // namespace cos_rt
