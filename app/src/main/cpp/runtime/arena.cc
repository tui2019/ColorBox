// Shared-memory arena implementation for cos_runtime (freestanding ARM64).
#include "arena.h"

namespace cos_rt {

Arena* A = nullptr;

bool arena_have() {
    return A != nullptr && A->magic == ARENA_MAGIC;
}

bool arena_attach(bool create_if_missing) {
    if (arena_have()) return true;
    if (rootlen <= 0) return false;

    char path[320];
    memcpy(path, root, (u64)rootlen);
    const char* suffix = "/../run/arena.shm";
    u64 slen = strlen(suffix);
    if ((u64)rootlen + slen + 1 >= sizeof(path)) return false;
    memcpy(path + rootlen, suffix, slen + 1);

    int flags = 02 /* O_RDWR */ | 02000000 /* O_CLOEXEC */;
    if (create_if_missing) flags |= 0100 /* O_CREAT */;

    i64 fd = sc(N_openat, (u64)-100, (u64)path, (u64)flags, 0600);
    if (fd < 0) return false;

    if (create_if_missing) {
        sc(N_ftruncate, (u64)fd, ARENA_SIZE);
    }

    i64 mapped = sc(N_mmap, 0, ARENA_SIZE, 3 /* PROT_READ|PROT_WRITE */,
                    1 /* MAP_SHARED */, (u64)fd, 0);
    sc(N_close, (u64)fd);
    if (mapped < 0 && mapped > -4096) return false;

    A = (Arena*)mapped;
    if (create_if_missing && A->magic != ARENA_MAGIC) {
        memset(A, 0, sizeof(Arena));
        A->version = 1;
        A->next_vpid = 1;
        for (int i = 0; i < BINDER_CTX_COUNT; i++) {
            A->context_mgr_node[i] = -1;
        }
        A->pool_offset = (sizeof(Arena) + 16383ul) & ~16383ul;
        A->pool_cursor = A->pool_offset;
        __atomic_store_n(&A->magic, ARENA_MAGIC, __ATOMIC_RELEASE);
    }
    return arena_have();
}

int arena_register_proc(int ctx, u32 rpid, const char* label) {
    if (!arena_have() || ctx < 0 || ctx >= BINDER_CTX_COUNT) return -1;
    lock_acquire(A->lock);
    int slot = -1;
    for (int i = 0; i < MAX_PROCS; i++) {
        if (A->procs[i].used && !A->procs[i].dead &&
            A->procs[i].real_pid == rpid && A->procs[i].ctx == (u8)ctx) {
            slot = i;
            break;
        }
    }
    if (slot < 0) {
        for (int i = 0; i < MAX_PROCS; i++) {
            if (!A->procs[i].used) {
                slot = i;
                BinderProc& p = A->procs[i];
                memset(&p, 0, sizeof(BinderProc));
                p.used = 1;
                p.ctx = (u8)ctx;
                p.real_pid = rpid;
                p.virtual_pid = A->next_vpid++;
                p.max_threads = 15;
                p.todo_head = -1;
                p.todo_tail = -1;
                const char* src = label ? label : "guest";
                u64 l = strlen(src);
                if (l > 63) l = 63;
                memcpy(p.label, src, l);
                p.label[l] = 0;
                const char* sctx = "u:r:system_server:s0";
                memcpy(p.selinux_ctx, sctx, strlen(sctx) + 1);
                break;
            }
        }
    }
    lock_release(A->lock);
    return slot;
}

} // namespace cos_rt
