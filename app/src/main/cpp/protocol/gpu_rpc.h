// ColorBox Path A GPU Host paravirtualized Vulkan/Venus RPC protocol.
// Guest processes (libcos_venus_icd.so) speak this protocol over a Unix domain
// socket (gpu.sock) + memfd shared rings + SCM_RIGHTS dma-buf/sync_file fds to
// libcos_gpuhost.so, which executes directly on the Pixel 9 Pro's stock
// proprietary Mali Vulkan 1.4 driver (NO PanVK).
#pragma once

#include <stdint.h>

namespace cos_gpu {

static constexpr uint32_t MAGIC = 0x434F5347u; // "COSG"
static constexpr uint32_t VERSION = 1;

enum Cmd : uint32_t {
    CMD_PING                 = 1,
    CMD_QUERY_CAPS           = 2, // Returns stock Mali physical device & extensions
    CMD_CREATE_INSTANCE      = 3,
    CMD_DESTROY_INSTANCE     = 4,
    CMD_CREATE_DEVICE        = 5,
    CMD_DESTROY_DEVICE       = 6,
    CMD_IMPORT_AHB           = 7, // Imports dma-buf/AHB via SCM_RIGHTS into Mali Vulkan
    CMD_SUBMIT_RING          = 8, // Submits encoded Venus command stream in shared memfd
    CMD_PRESENT_TEST_FRAME   = 9, // Renders a real Vulkan frame on stock Mali into AHB
    CMD_SHUTDOWN             = 10,
};

struct DeviceCaps {
    uint32_t api_version;
    uint32_t driver_version;
    uint32_t vendor_id;
    uint32_t device_id;
    uint32_t driver_id;              // VkDriverId (1 = ARM proprietary, 28 = PanVK)
    uint32_t max_compute_invocations;
    uint32_t max_image_dim_2d;
    uint32_t has_ahb_ext;            // VK_ANDROID_external_memory_android_hardware_buffer
    uint32_t has_sync_fd_ext;        // VK_KHR_external_semaphore_fd
    uint32_t has_timeline_sem;       // VK_KHR_timeline_semaphore
    uint32_t has_dynamic_rendering;  // VK_KHR_dynamic_rendering
    uint32_t is_proprietary_mali;    // 1 if ARM proprietary DDK (not PanVK)
    char     device_name[128];
    char     driver_name[64];
    char     driver_info[128];
};

struct RpcHeader {
    uint32_t magic;
    uint32_t version;
    uint32_t cmd;
    uint32_t flags;
    uint64_t seq;
    uint64_t handle_a;
    uint64_t handle_b;
    uint32_t payload_size;
    int32_t  status;
};

struct TestFrameReq {
    uint32_t width;
    uint32_t height;
    uint32_t frame_index;
    float    phase;
};

struct TestFrameResp {
    uint64_t buffer_id;
    uint64_t render_time_ns;
    uint32_t width;
    uint32_t height;
    uint32_t stride;
    int32_t  status;
};

} // namespace cos_gpu
