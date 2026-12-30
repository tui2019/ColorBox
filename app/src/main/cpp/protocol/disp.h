// ColorBox zero-copy display protocol between guest HALs (Gralloc/HWC3),
// Path A GPU host, and Android host ASurfaceTransaction bridge.
#pragma once

#include <stdint.h>

namespace cos_disp {

static constexpr uint32_t MAGIC = 0x434F5344u; // "COSD"
static constexpr uint32_t VERSION = 1;
static constexpr uint32_t MAX_LAYERS = 16;

enum MsgType : uint32_t {
    MSG_HELLO      = 1, // Host -> Guest: panel geometry + refresh rate
    MSG_ALLOC_REQ  = 2, // Guest Gralloc -> Host: allocate AHardwareBuffer
    MSG_ALLOC_RESP = 3, // Host -> Guest Gralloc (+ SCM_RIGHTS dma-buf fd)
    MSG_FREE_REQ   = 4, // Guest Gralloc -> Host: release AHardwareBuffer
    MSG_PRESENT    = 5, // Guest HWC3 -> Host: commit layers (+ acquire fence fds)
    MSG_PRESENT_OK = 6, // Host -> Guest HWC3: frame latched / release fence
    MSG_VSYNC      = 7, // Host -> Guest HWC3: choreographer vsync timestamp
};

enum BufferFormat : uint32_t {
    FMT_RGBA_8888    = 1,
    FMT_RGBX_8888    = 2,
    FMT_RGB_565      = 4,
    FMT_RGBA_1010102 = 43,
    FMT_RGBA_FP16    = 22,
    FMT_NV12         = 35,
};

struct Layer {
    uint64_t buffer_id;      // Handle returned by MSG_ALLOC_RESP
    int32_t  src_crop[4];    // left, top, right, bottom
    int32_t  dst_rect[4];    // left, top, right, bottom
    float    alpha;          // 0.0 .. 1.0
    uint32_t color_rgba;     // Used when flags & LAYER_SOLID_COLOR
    uint32_t transform;      // 0..3 rotation / flip bits
    uint32_t flags;          // bit 0: solid color, bit 1: opaque
    int32_t  fence_index;    // Index into SCM_RIGHTS fd array, or -1
    uint32_t reserved;
};

static constexpr uint32_t LAYER_SOLID_COLOR = 1u << 0;
static constexpr uint32_t LAYER_OPAQUE      = 1u << 1;

struct Packet {
    uint32_t magic;
    uint32_t type;
    uint64_t seq;
    uint32_t width;
    uint32_t height;
    uint32_t format;
    uint32_t stride;
    uint64_t usage;
    uint64_t buffer_id;
    uint64_t timestamp_ns;
    uint32_t refresh_hz;
    uint32_t layer_count;
    int32_t  status;
    uint32_t flags;
    Layer    layers[MAX_LAYERS];
};

} // namespace cos_disp
