// ColorBox 3-Domain Userspace Android Binder Driver (/dev/binder, /dev/hwbinder,
// /dev/vndbinder) with Scatter-Gather (BC_TRANSACTION_SG, BINDER_TYPE_PTR,
// BINDER_TYPE_FDA) support for Android 17 / ColorOS 17 HIDL & AIDL services.
#include "arena.h"

using namespace cos_rt;

namespace {

// Linux uapi/linux/android/binder.h command & return codes (64-bit ABI)
enum {
    BC_TRANSACTION          = 0x40406300u,
    BC_REPLY                = 0x40406301u,
    BC_FREE_BUFFER          = 0x40086303u,
    BC_INCREFS              = 0x40046304u,
    BC_ACQUIRE              = 0x40046305u,
    BC_RELEASE              = 0x40046306u,
    BC_DECREFS              = 0x40046307u,
    BC_ENTER_LOOPER         = 0x0000630cu,
    BC_REGISTER_LOOPER      = 0x0000630du,
    BC_EXIT_LOOPER          = 0x0000630eu,
    BC_TRANSACTION_SG       = 0x40486311u, // Scatter-gather transaction (AIDL/HIDL)
    BC_REPLY_SG             = 0x40486312u,

    BR_ERROR                = 0x80047200u,
    BR_OK                   = 0x00007201u,
    BR_TRANSACTION          = 0x80407202u,
    BR_REPLY                = 0x80407203u,
    BR_DEAD_REPLY           = 0x00007205u,
    BR_TRANSACTION_COMPLETE = 0x00007206u,
    BR_NOOP                 = 0x0000720cu,
    BR_SPAWN_LOOPER         = 0x0000720du,
    BR_FAILED_REPLY         = 0x00007211u,
};

enum {
    BINDER_TYPE_BINDER = 0x73622a85u, // "sb*\x85"
    BINDER_TYPE_HANDLE = 0x73682a85u, // "sh*\x85"
    BINDER_TYPE_FD     = 0x66642a85u, // "fd*\x85"
    BINDER_TYPE_FDA    = 0x66646185u, // "fda\x85" (scatter-gather fd array)
    BINDER_TYPE_PTR    = 0x70742a85u, // "pt*\x85" (scatter-gather buffer object)
};

struct BinderWriteRead {
    u64 write_size;
    u64 write_consumed;
    u64 write_buffer;
    u64 read_size;
    u64 read_consumed;
    u64 read_buffer;
};

struct BinderTxnData {
    union {
        u32 handle;
        u64 ptr;
    } target;
    u64 cookie;
    u32 code;
    u32 flags;
    i32 sender_pid;
    u32 sender_euid;
    u64 data_size;
    u64 offsets_size;
    u64 data_ptr;
    u64 offsets_ptr;
};

struct BinderTxnDataSg {
    BinderTxnData txn;
    u64 buffers_size;
};

struct BinderBufferObject {
    u32 type;
    u32 flags;
    u64 buffer;
    u64 length;
    u64 parent;
    u64 parent_offset;
};

struct LocalBinderFd {
    int fd;
    int ctx;
    int proc_idx;
};

static LocalBinderFd local_fds[16];
static int local_fd_count = 0;

static LocalBinderFd* find_local_fd(int fd) {
    for (int i = 0; i < local_fd_count; i++) {
        if (local_fds[i].fd == fd) return &local_fds[i];
    }
    return nullptr;
}

static u8* arena_pool_ptr(u64 off) {
    return ((u8*)A) + off;
}

static u64 alloc_target_buf(BinderProc& dst, u64 bytes) {
    u64 aligned = (bytes + 15ul) & ~15ul;
    if (aligned == 0) aligned = 16;
    if (dst.mmap_size == 0 || aligned > dst.mmap_size) return 0;
    if (dst.ring_cursor + aligned > dst.mmap_size) {
        dst.ring_cursor = 0;
    }
    u64 off = dst.ring_cursor;
    dst.ring_cursor += aligned;
    return off;
}

static int alloc_txn_slot() {
    for (int i = 0; i < MAX_TXNS; i++) {
        if (!A->txns[i].used) {
            memset(&A->txns[i], 0, sizeof(BinderTxn));
            A->txns[i].used = 1;
            A->txns[i].next_in_queue = -1;
            return i;
        }
    }
    return -1;
}

static void enqueue_txn(BinderProc& dst, int tidx) {
    A->txns[tidx].next_in_queue = -1;
    if (dst.todo_tail < 0) {
        dst.todo_head = dst.todo_tail = tidx;
    } else {
        A->txns[dst.todo_tail].next_in_queue = tidx;
        dst.todo_tail = tidx;
    }
    __atomic_fetch_add(&dst.wake_seq, 1, __ATOMIC_RELEASE);
    sc(N_futex, (u64)&dst.wake_seq, 1 /* FUTEX_WAKE */, 1, 0);
}

static int resolve_target_proc(int ctx, u32 handle, u64& out_ptr, u64& out_cookie) {
    if (handle == 0) {
        int nidx = A->context_mgr_node[ctx];
        if (nidx < 0 || !A->nodes[nidx].used) return -1;
        out_ptr = A->nodes[nidx].ptr;
        out_cookie = A->nodes[nidx].cookie;
        return A->nodes[nidx].owner_proc;
    }
    for (int i = 0; i < MAX_REFS; i++) {
        if (A->refs[i].used && A->refs[i].ctx == (u8)ctx && A->refs[i].handle == handle) {
            int nidx = (int)A->refs[i].node_idx;
            if (nidx >= 0 && nidx < MAX_NODES && A->nodes[nidx].used) {
                out_ptr = A->nodes[nidx].ptr;
                out_cookie = A->nodes[nidx].cookie;
                return A->nodes[nidx].owner_proc;
            }
        }
    }
    return -1;
}

static i64 handle_transaction(LocalBinderFd* lf, const BinderTxnData& tr,
                              bool is_reply, bool has_sg, u64 sg_bytes) {
    lock_acquire(A->lock);
    BinderProc& src = A->procs[lf->proc_idx];
    u64 tptr = 0, tcookie = 0;
    int dst_idx = is_reply ? lf->proc_idx
                           : resolve_target_proc(lf->ctx, tr.target.handle, tptr, tcookie);
    if (dst_idx < 0 || !A->procs[dst_idx].used || A->procs[dst_idx].dead) {
        lock_release(A->lock);
        return -EIO;
    }

    BinderProc& dst = A->procs[dst_idx];
    u64 total_copy = ((tr.data_size + 7ul) & ~7ul) + tr.offsets_size + (has_sg ? sg_bytes : 0);
    u64 dst_off = alloc_target_buf(dst, total_copy);
    int tidx = alloc_txn_slot();
    if (tidx < 0) {
        lock_release(A->lock);
        return -ENOMEM;
    }

    // Copy payload + offsets into shared arena backing dst's binder mmap
    u64 pool_base = A->pool_offset + ((u64)dst_idx * RING_PER_PROC);
    if (pool_base + dst_off + total_copy <= ARENA_SIZE) {
        u8* dst_mem = arena_pool_ptr(pool_base + dst_off);
        if (tr.data_size && tr.data_ptr) {
            memcpy(dst_mem, (const void*)tr.data_ptr, tr.data_size);
        }
        u64 off_pos = (tr.data_size + 7ul) & ~7ul;
        if (tr.offsets_size && tr.offsets_ptr) {
            memcpy(dst_mem + off_pos, (const void*)tr.offsets_ptr, tr.offsets_size);
        }
        // Scatter-gather: copy BINDER_TYPE_PTR child buffers and fixup parent pointers
        if (has_sg && tr.offsets_size >= 8 && sg_bytes > 0) {
            u64 sg_cursor = off_pos + tr.offsets_size;
            u64* offs = (u64*)(dst_mem + off_pos);
            u64 nobj = tr.offsets_size / 8;
            for (u64 i = 0; i < nobj; i++) {
                if (offs[i] + sizeof(BinderBufferObject) > tr.data_size) continue;
                auto* obj = (BinderBufferObject*)(dst_mem + offs[i]);
                if (obj->type == BINDER_TYPE_PTR && obj->buffer && obj->length) {
                    u64 copy_len = obj->length;
                    if (sg_cursor + copy_len <= total_copy) {
                        memcpy(dst_mem + sg_cursor, (const void*)obj->buffer, copy_len);
                        u64 target_va = dst.mmap_user_base + dst_off + sg_cursor;
                        obj->buffer = target_va;
                        if ((obj->flags & 1u) && obj->parent < nobj) {
                            auto* parent_obj = (BinderBufferObject*)(dst_mem + offs[obj->parent]);
                            if (parent_obj->type == BINDER_TYPE_PTR &&
                                obj->parent_offset + 8 <= parent_obj->length) {
                                u64 parent_rel = parent_obj->buffer - (dst.mmap_user_base + dst_off);
                                if (parent_rel + obj->parent_offset + 8 <= total_copy) {
                                    *(u64*)(dst_mem + parent_rel + obj->parent_offset) = target_va;
                                }
                            }
                        }
                        sg_cursor = (sg_cursor + copy_len + 7ul) & ~7ul;
                    }
                }
            }
        }
    }

    BinderTxn& t = A->txns[tidx];
    t.is_reply = is_reply ? 1 : 0;
    t.ctx = (u8)lf->ctx;
    t.has_sg = has_sg ? 1 : 0;
    t.code = tr.code;
    t.flags = tr.flags;
    t.sender_pid = src.virtual_pid;
    t.sender_euid = src.uid;
    t.from_proc = (u16)lf->proc_idx;
    t.to_proc = (u16)dst_idx;
    t.target_ptr = tptr;
    t.target_cookie = tcookie;
    t.data_offset = dst_off;
    t.data_size = tr.data_size;
    t.offsets_size = tr.offsets_size;
    t.sg_buffers_size = sg_bytes;

    A->total_txns[lf->ctx]++;
    dst.txns_served++;
    if (has_sg) {
        A->total_sg_txns[lf->ctx]++;
        dst.sg_txns_served++;
    }
    enqueue_txn(dst, tidx);
    lock_release(A->lock);
    return 0;
}

} // namespace

bool binder_open(int ctx, int& out_fd) {
    if (!arena_attach(false)) return false;
    if (local_fd_count >= 16) return false;

    const char* name = (ctx == 1) ? "cos_hwbinder" : (ctx == 2) ? "cos_vndbinder" : "cos_binder";
    i64 fd = sc(N_memfd_create, (u64)name, 1 /* MFD_CLOEXEC */);
    if (fd < 0) return false;

    u32 pid = (u32)sc(N_getpid);
    int pidx = arena_register_proc(ctx, pid, prog_path);
    if (pidx < 0) {
        sc(N_close, (u64)fd);
        return false;
    }

    local_fds[local_fd_count++] = {(int)fd, ctx, pidx};
    out_fd = (int)fd;
    return true;
}

bool binder_mmap(u64* x, i64& out_ret) {
    int fd = (int)x[4];
    LocalBinderFd* lf = find_local_fd(fd);
    if (!lf || !arena_have()) return false;

    u64 len = x[1];
    if (len > RING_PER_PROC) len = RING_PER_PROC;

    // Map the target process's dedicated slice of arena.shm directly into guest VA
    char path[320];
    memcpy(path, root, (u64)rootlen);
    const char* suffix = "/../run/arena.shm";
    memcpy(path + rootlen, suffix, strlen(suffix) + 1);
    i64 afd = sc(N_openat, (u64)-100, (u64)path, 02 | 02000000, 0600);
    if (afd < 0) {
        out_ret = afd;
        return true;
    }
    u64 off = A->pool_offset + ((u64)lf->proc_idx * RING_PER_PROC);
    i64 addr = sc(N_mmap, x[0], len, 1 /* PROT_READ */, 1 /* MAP_SHARED */, (u64)afd, off);
    sc(N_close, (u64)afd);
    if (addr >= 0 || addr < -4096) {
        lock_acquire(A->lock);
        A->procs[lf->proc_idx].mmap_user_base = (u64)addr;
        A->procs[lf->proc_idx].mmap_size = len;
        lock_release(A->lock);
    }
    out_ret = addr;
    return true;
}

bool binder_ioctl(u64 fd, u32 cmd, u64 arg, i64& out_ret) {
    u32 magic = (cmd >> 8) & 0xffu;
    if (magic != 'b') return false;
    LocalBinderFd* lf = find_local_fd((int)fd);
    if (!lf || !arena_have()) return false;

    u32 nr = cmd & 0xffu;
    out_ret = 0;

    switch (nr) {
        case 9: // BINDER_VERSION
            if (arg) *(i32*)arg = 8; // 64-bit Binder protocol v8
            return true;
        case 5: // BINDER_SET_MAX_THREADS
            if (arg) A->procs[lf->proc_idx].max_threads = *(u32*)arg;
            return true;
        case 7:  // BINDER_SET_CONTEXT_MGR
        case 13: // BINDER_SET_CONTEXT_MGR_EXT
            lock_acquire(A->lock);
            if (A->context_mgr_node[lf->ctx] >= 0) {
                out_ret = -EBUSY;
            } else {
                for (int i = 0; i < MAX_NODES; i++) {
                    if (!A->nodes[i].used) {
                        A->nodes[i].used = 1;
                        A->nodes[i].ctx = (u8)lf->ctx;
                        A->nodes[i].owner_proc = (u16)lf->proc_idx;
                        A->nodes[i].strong_refs = 1;
                        A->context_mgr_node[lf->ctx] = i;
                        break;
                    }
                }
            }
            lock_release(A->lock);
            return true;
        case 1: { // BINDER_WRITE_READ
            auto* bwr = (BinderWriteRead*)arg;
            if (!bwr) { out_ret = -EFAULT; return true; }

            // 1) Process write commands
            u8* wp = (u8*)bwr->write_buffer + bwr->write_consumed;
            u8* wend = (u8*)bwr->write_buffer + bwr->write_size;
            while (wp + 4 <= wend) {
                u32 code = *(u32*)wp;
                wp += 4;
                if (code == BC_TRANSACTION || code == BC_REPLY) {
                    if (wp + sizeof(BinderTxnData) > wend) break;
                    auto* tr = (BinderTxnData*)wp;
                    wp += sizeof(BinderTxnData);
                    handle_transaction(lf, *tr, code == BC_REPLY, false, 0);
                } else if (code == BC_TRANSACTION_SG || code == BC_REPLY_SG) {
                    if (wp + sizeof(BinderTxnDataSg) > wend) break;
                    auto* sg = (BinderTxnDataSg*)wp;
                    wp += sizeof(BinderTxnDataSg);
                    handle_transaction(lf, sg->txn, code == BC_REPLY_SG, true, sg->buffers_size);
                } else if (code == BC_FREE_BUFFER) {
                    wp += 8;
                } else if (code == BC_INCREFS || code == BC_ACQUIRE ||
                           code == BC_RELEASE || code == BC_DECREFS) {
                    wp += 4;
                } else if (code == BC_ENTER_LOOPER || code == BC_REGISTER_LOOPER ||
                           code == BC_EXIT_LOOPER) {
                    // Tracked implicitly
                } else {
                    break;
                }
            }
            bwr->write_consumed = (u64)(wp - (u8*)bwr->write_buffer);

            // 2) Deliver pending read commands
            if (bwr->read_size > bwr->read_consumed) {
                u8* rp = (u8*)bwr->read_buffer + bwr->read_consumed;
                u8* rend = (u8*)bwr->read_buffer + bwr->read_size;
                lock_acquire(A->lock);
                BinderProc& me = A->procs[lf->proc_idx];
                if (me.todo_head >= 0 && rp + 4 + sizeof(BinderTxnData) <= rend) {
                    int tidx = me.todo_head;
                    BinderTxn& t = A->txns[tidx];
                    me.todo_head = t.next_in_queue;
                    if (me.todo_head < 0) me.todo_tail = -1;

                    *(u32*)rp = t.is_reply ? BR_REPLY : BR_TRANSACTION;
                    rp += 4;
                    auto* out_tr = (BinderTxnData*)rp;
                    memset(out_tr, 0, sizeof(BinderTxnData));
                    out_tr->target.ptr = t.target_ptr;
                    out_tr->cookie = t.target_cookie;
                    out_tr->code = t.code;
                    out_tr->flags = t.flags;
                    out_tr->sender_pid = (i32)t.sender_pid;
                    out_tr->sender_euid = t.sender_euid;
                    out_tr->data_size = t.data_size;
                    out_tr->offsets_size = t.offsets_size;
                    out_tr->data_ptr = me.mmap_user_base + t.data_offset;
                    out_tr->offsets_ptr = out_tr->data_ptr + ((t.data_size + 7ul) & ~7ul);
                    rp += sizeof(BinderTxnData);
                    t.used = 0;
                } else if (rp + 4 <= rend) {
                    *(u32*)rp = BR_NOOP;
                    rp += 4;
                }
                lock_release(A->lock);
                bwr->read_consumed = (u64)(rp - (u8*)bwr->read_buffer);
            }
            return true;
        }
        case 8:  // BINDER_THREAD_EXIT
        case 3:  // BINDER_SET_IDLE_TIMEOUT
        case 6:  // BINDER_SET_IDLE_PRIORITY
        case 14: // BINDER_FREEZE
        case 15: // BINDER_GET_FROZEN_INFO
        case 16: // BINDER_ENABLE_ONEWAY_SPAM_DETECTION
            return true;
        default:
            out_ret = -EINVAL;
            return true;
    }
}

void binder_died(u32 pid) {
    if (!arena_have()) return;
    lock_acquire(A->lock);
    for (int i = 0; i < MAX_PROCS; i++) {
        if (A->procs[i].used && A->procs[i].real_pid == pid) {
            A->procs[i].dead = 1;
            for (int c = 0; c < BINDER_CTX_COUNT; c++) {
                int n = A->context_mgr_node[c];
                if (n >= 0 && A->nodes[n].owner_proc == (u16)i) {
                    A->nodes[n].used = 0;
                    A->context_mgr_node[c] = -1;
                }
            }
        }
    }
    lock_release(A->lock);
}

void binder_show() {
    if (!arena_have()) {
        say("ColorBox Binder: arena not active\n");
        return;
    }
    const char* names[3] = {"/dev/binder", "/dev/hwbinder", "/dev/vndbinder"};
    say("ColorBox 3-Domain Binder Inspector (scatter-gather enabled)\n");
    for (int c = 0; c < BINDER_CTX_COUNT; c++) {
        say("  domain[%d] %s: ctx_mgr=%d txns=%d sg_txns=%d\n",
            (u64)c, names[c], (u64)(i64)A->context_mgr_node[c],
            (u64)A->total_txns[c], (u64)A->total_sg_txns[c]);
    }
    int active = 0;
    for (int i = 0; i < MAX_PROCS; i++) {
        if (!A->procs[i].used) continue;
        active++;
        say("  proc vpid=%d rpid=%d ctx=%d %s%s served=%d sg=%d\n",
            (u64)A->procs[i].virtual_pid, (u64)A->procs[i].real_pid,
            (u64)A->procs[i].ctx, A->procs[i].label,
            A->procs[i].dead ? " [DEAD]" : "",
            (u64)A->procs[i].txns_served, (u64)A->procs[i].sg_txns_served);
    }
    if (active == 0) {
        say("  (no active guest binder processes registered)\n");
    }
}

void daemon_main() {
    if (!arena_attach(true)) {
        die("cos_runtime: failed to create shared arena");
    }
    A->daemon_pid = (u32)sc(N_getpid);
    say("cos_runtime: watchdog daemon started (pid=%d, 3-domain binder ready)\n",
        (u64)A->daemon_pid);

    // Watchdog loop: reap dead guest binder processes periodically
    for (;;) {
        struct { i64 sec; i64 nsec; } ts = { 0, 250000000 }; // 250ms
        sc(101 /* nanosleep */, (u64)&ts, 0);
        for (int i = 0; i < MAX_PROCS; i++) {
            if (A->procs[i].used && !A->procs[i].dead) {
                u32 rpid = A->procs[i].real_pid;
                if (sc(N_kill, rpid, 0) == -ESRCH) {
                    binder_died(rpid);
                }
            }
        }
    }
}
