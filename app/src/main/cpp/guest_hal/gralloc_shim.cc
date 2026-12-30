// Guest Display Allocator (Gralloc) Shim (libcos_gralloc.so)
// Requests real zero-copy AHardwareBuffer dma-buf fds from the host Android
// app's display bridge over COS_DISP_SOCKET using SCM_RIGHTS.
#include <errno.h>
#include <stdlib.h>
#include <string.h>
#include <sys/socket.h>
#include <sys/un.h>
#include <unistd.h>

#include "protocol/disp.h"

namespace {

static int connect_disp() {
    const char* path = getenv("COS_DISP_SOCKET");
    if (!path || !path[0]) path = "/run/disp.sock";
    int fd = socket(AF_UNIX, SOCK_STREAM | SOCK_CLOEXEC, 0);
    if (fd < 0) return -1;
    sockaddr_un addr{};
    addr.sun_family = AF_UNIX;
    snprintf(addr.sun_path, sizeof(addr.sun_path), "%s", path);
    if (connect(fd, (sockaddr*)&addr, sizeof(addr)) != 0) {
        close(fd);
        return -1;
    }
    return fd;
}

} // namespace

extern "C" {

__attribute__((visibility("default")))
int cos_gralloc_alloc(uint32_t width, uint32_t height, uint32_t format,
                      uint64_t usage, uint64_t* out_id, uint32_t* out_stride) {
    int sfd = connect_disp();
    if (sfd < 0) return -1;

    cos_disp::Packet req{};
    req.magic = cos_disp::MAGIC;
    req.type = cos_disp::MSG_ALLOC_REQ;
    req.width = width;
    req.height = height;
    req.format = format;
    req.usage = usage;

    if (send(sfd, &req, sizeof(req), MSG_NOSIGNAL) != (ssize_t)sizeof(req)) {
        close(sfd);
        return -1;
    }

    cos_disp::Packet resp{};
    char cbuf[CMSG_SPACE(sizeof(int))] = {};
    iovec iov{&resp, sizeof(resp)};
    msghdr msg{};
    msg.msg_iov = &iov;
    msg.msg_iovlen = 1;
    msg.msg_control = cbuf;
    msg.msg_controllen = sizeof(cbuf);

    ssize_t n = recvmsg(sfd, &msg, MSG_WAITALL);
    close(sfd);
    if (n != (ssize_t)sizeof(resp) || resp.status != 0) return -1;

    int dmabuf_fd = -1;
    for (cmsghdr* c = CMSG_FIRSTHDR(&msg); c; c = CMSG_NXTHDR(&msg, c)) {
        if (c->cmsg_level == SOL_SOCKET && c->cmsg_type == SCM_RIGHTS) {
            memcpy(&dmabuf_fd, CMSG_DATA(c), sizeof(int));
        }
    }
    if (out_id) *out_id = resp.buffer_id;
    if (out_stride) *out_stride = resp.stride;
    return dmabuf_fd;
}

__attribute__((visibility("default")))
void cos_gralloc_free(uint64_t buffer_id) {
    int sfd = connect_disp();
    if (sfd < 0) return;
    cos_disp::Packet req{};
    req.magic = cos_disp::MAGIC;
    req.type = cos_disp::MSG_FREE_REQ;
    req.buffer_id = buffer_id;
    send(sfd, &req, sizeof(req), MSG_NOSIGNAL);
    close(sfd);
}

} // extern "C"
