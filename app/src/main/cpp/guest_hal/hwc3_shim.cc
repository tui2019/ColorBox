// Guest HWC3 Display Composer Shim (libcos_hwc.so)
// Commits SurfaceFlinger layer lists + acquire fences to the host Android app's
// ASurfaceTransaction zero-copy presenter over COS_DISP_SOCKET.
#include <stdlib.h>
#include <string.h>
#include <sys/socket.h>
#include <sys/un.h>
#include <unistd.h>

#include "protocol/disp.h"

extern "C" {

__attribute__((visibility("default")))
int cos_hwc_present(const cos_disp::Layer* layers, uint32_t count,
                    const int* acquire_fences, uint32_t fence_count,
                    uint64_t seq) {
    if (!layers || count == 0 || count > cos_disp::MAX_LAYERS) return -1;
    const char* path = getenv("COS_DISP_SOCKET");
    if (!path || !path[0]) path = "/run/disp.sock";

    int sfd = socket(AF_UNIX, SOCK_STREAM | SOCK_CLOEXEC, 0);
    if (sfd < 0) return -1;
    sockaddr_un addr{};
    addr.sun_family = AF_UNIX;
    snprintf(addr.sun_path, sizeof(addr.sun_path), "%s", path);
    if (connect(sfd, (sockaddr*)&addr, sizeof(addr)) != 0) {
        close(sfd);
        return -1;
    }

    cos_disp::Packet pkt{};
    pkt.magic = cos_disp::MAGIC;
    pkt.type = cos_disp::MSG_PRESENT;
    pkt.seq = seq;
    pkt.layer_count = count;
    memcpy(pkt.layers, layers, count * sizeof(cos_disp::Layer));

    iovec iov{&pkt, sizeof(pkt)};
    msghdr msg{};
    msg.msg_iov = &iov;
    msg.msg_iovlen = 1;

    char cbuf[CMSG_SPACE(sizeof(int) * cos_disp::MAX_LAYERS)] = {};
    if (acquire_fences && fence_count > 0 && fence_count <= cos_disp::MAX_LAYERS) {
        msg.msg_control = cbuf;
        msg.msg_controllen = CMSG_SPACE(sizeof(int) * fence_count);
        cmsghdr* c = CMSG_FIRSTHDR(&msg);
        c->cmsg_level = SOL_SOCKET;
        c->cmsg_type = SCM_RIGHTS;
        c->cmsg_len = CMSG_LEN(sizeof(int) * fence_count);
        memcpy(CMSG_DATA(c), acquire_fences, sizeof(int) * fence_count);
    }

    ssize_t sent = sendmsg(sfd, &msg, MSG_NOSIGNAL);
    cos_disp::Packet ack{};
    if (sent == (ssize_t)sizeof(pkt)) {
        recv(sfd, &ack, sizeof(ack), MSG_WAITALL);
    }
    close(sfd);
    return (sent == (ssize_t)sizeof(pkt) && ack.status == 0) ? 0 : -1;
}

} // extern "C"
