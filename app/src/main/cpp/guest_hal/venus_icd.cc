// Guest Paravirtualized Vulkan ICD (libcos_venus_icd.so)
// Installed into ColorOS 17 container at /vendor/lib64/hw/vulkan.cos.so.
// Connects over Unix socket (COS_GPU_SOCKET) to Path A libcos_gpuhost.so so
// ColorOS 17 Vulkan & ANGLE-over-Vulkan execute on Pixel 9 Pro's stock Mali
// Vulkan 1.4 driver without loading vendor blobs into the guest namespace.
#define VK_USE_PLATFORM_ANDROID_KHR 1
#include <vulkan/vulkan.h>
#include <stdlib.h>
#include <string.h>
#include <sys/socket.h>
#include <sys/un.h>
#include <unistd.h>
#include <mutex>

#include "protocol/gpu_rpc.h"

namespace {

static std::mutex g_lock;
static int g_sock = -1;
static uint64_t g_seq = 1;
static cos_gpu::DeviceCaps g_caps{};
static bool g_caps_loaded = false;

struct IcdInstance {
    uintptr_t loader_magic;
    uint64_t remote_handle;
};

struct IcdPhysicalDevice {
    uintptr_t loader_magic;
    IcdInstance* inst;
};

struct IcdDevice {
    uintptr_t loader_magic;
    uint64_t remote_handle;
};

struct IcdQueue {
    uintptr_t loader_magic;
    IcdDevice* dev;
};

static constexpr uintptr_t ICD_LOADER_MAGIC = 0x01CDC0DEu;

static bool connect_host() {
    if (g_sock >= 0) return true;
    const char* path = getenv("COS_GPU_SOCKET");
    if (!path || !path[0]) path = "/run/gpu.sock";

    int fd = socket(AF_UNIX, SOCK_STREAM | SOCK_CLOEXEC, 0);
    if (fd < 0) return false;
    sockaddr_un addr{};
    addr.sun_family = AF_UNIX;
    snprintf(addr.sun_path, sizeof(addr.sun_path), "%s", path);
    if (connect(fd, (sockaddr*)&addr, sizeof(addr)) != 0) {
        close(fd);
        return false;
    }
    g_sock = fd;
    return true;
}

static bool rpc_call(cos_gpu::Cmd cmd, uint64_t ha, uint64_t hb,
                     const void* tx, uint32_t tx_len,
                     cos_gpu::RpcHeader& resp, void* rx, uint32_t rx_cap) {
    std::lock_guard<std::mutex> lk(g_lock);
    if (!connect_host()) return false;

    cos_gpu::RpcHeader req{};
    req.magic = cos_gpu::MAGIC;
    req.version = cos_gpu::VERSION;
    req.cmd = (uint32_t)cmd;
    req.seq = g_seq++;
    req.handle_a = ha;
    req.handle_b = hb;
    req.payload_size = tx_len;

    if (send(g_sock, &req, sizeof(req), MSG_NOSIGNAL) != (ssize_t)sizeof(req)) return false;
    if (tx_len && send(g_sock, tx, tx_len, MSG_NOSIGNAL) != (ssize_t)tx_len) return false;
    if (recv(g_sock, &resp, sizeof(resp), MSG_WAITALL) != (ssize_t)sizeof(resp)) return false;
    if (resp.payload_size > 0 && rx && resp.payload_size <= rx_cap) {
        if (recv(g_sock, rx, resp.payload_size, MSG_WAITALL) != (ssize_t)resp.payload_size) return false;
    }
    return resp.status == 0;
}

static void ensure_caps() {
    if (g_caps_loaded) return;
    cos_gpu::RpcHeader resp{};
    if (rpc_call(cos_gpu::CMD_QUERY_CAPS, 0, 0, nullptr, 0, resp, &g_caps, sizeof(g_caps))) {
        g_caps_loaded = true;
    }
}

static VKAPI_ATTR VkResult VKAPI_CALL icd_CreateInstance(
    const VkInstanceCreateInfo*, const VkAllocationCallbacks*, VkInstance* pInstance) {
    cos_gpu::RpcHeader resp{};
    if (!rpc_call(cos_gpu::CMD_CREATE_INSTANCE, 0, 0, nullptr, 0, resp, nullptr, 0)) {
        return VK_ERROR_INITIALIZATION_FAILED;
    }
    auto* inst = new IcdInstance{ICD_LOADER_MAGIC, resp.handle_a};
    *pInstance = (VkInstance)inst;
    ensure_caps();
    return VK_SUCCESS;
}

static VKAPI_ATTR void VKAPI_CALL icd_DestroyInstance(VkInstance instance, const VkAllocationCallbacks*) {
    auto* inst = (IcdInstance*)instance;
    if (!inst) return;
    cos_gpu::RpcHeader resp{};
    rpc_call(cos_gpu::CMD_DESTROY_INSTANCE, inst->remote_handle, 0, nullptr, 0, resp, nullptr, 0);
    delete inst;
}

static VKAPI_ATTR VkResult VKAPI_CALL icd_EnumeratePhysicalDevices(
    VkInstance instance, uint32_t* pCount, VkPhysicalDevice* pDevices) {
    static IcdPhysicalDevice s_phys{ICD_LOADER_MAGIC, nullptr};
    s_phys.inst = (IcdInstance*)instance;
    if (!pDevices) {
        *pCount = 1;
        return VK_SUCCESS;
    }
    if (*pCount == 0) return VK_INCOMPLETE;
    *pCount = 1;
    pDevices[0] = (VkPhysicalDevice)&s_phys;
    return VK_SUCCESS;
}

static VKAPI_ATTR void VKAPI_CALL icd_GetPhysicalDeviceProperties(
    VkPhysicalDevice, VkPhysicalDeviceProperties* pProps) {
    ensure_caps();
    memset(pProps, 0, sizeof(*pProps));
    pProps->apiVersion = g_caps.api_version ? g_caps.api_version : VK_API_VERSION_1_3;
    pProps->driverVersion = g_caps.driver_version;
    pProps->vendorID = g_caps.vendor_id;
    pProps->deviceID = g_caps.device_id;
    pProps->deviceType = VK_PHYSICAL_DEVICE_TYPE_INTEGRATED_GPU;
    snprintf(pProps->deviceName, sizeof(pProps->deviceName), "ColorBox PathA (%s)",
             g_caps.device_name[0] ? g_caps.device_name : "Mali-G715");
    pProps->limits.maxImageDimension2D = g_caps.max_image_dim_2d ? g_caps.max_image_dim_2d : 16384;
    pProps->limits.maxComputeWorkGroupInvocations = g_caps.max_compute_invocations ? g_caps.max_compute_invocations : 1024;
}

static VKAPI_ATTR void VKAPI_CALL icd_GetPhysicalDeviceQueueFamilyProperties(
    VkPhysicalDevice, uint32_t* pCount, VkQueueFamilyProperties* pProps) {
    if (!pProps) { *pCount = 1; return; }
    if (*pCount > 0) {
        *pCount = 1;
        pProps[0] = {};
        pProps[0].queueFlags = VK_QUEUE_GRAPHICS_BIT | VK_QUEUE_COMPUTE_BIT | VK_QUEUE_TRANSFER_BIT;
        pProps[0].queueCount = 1;
        pProps[0].timestampValidBits = 64;
        pProps[0].minImageTransferGranularity = {1, 1, 1};
    }
}

static VKAPI_ATTR VkResult VKAPI_CALL icd_CreateDevice(
    VkPhysicalDevice, const VkDeviceCreateInfo*, const VkAllocationCallbacks*, VkDevice* pDevice) {
    cos_gpu::RpcHeader resp{};
    if (!rpc_call(cos_gpu::CMD_CREATE_DEVICE, 0, 0, nullptr, 0, resp, nullptr, 0)) {
        return VK_ERROR_DEVICE_LOST;
    }
    *pDevice = (VkDevice)(new IcdDevice{ICD_LOADER_MAGIC, resp.handle_a});
    return VK_SUCCESS;
}

static VKAPI_ATTR void VKAPI_CALL icd_DestroyDevice(VkDevice device, const VkAllocationCallbacks*) {
    auto* dev = (IcdDevice*)device;
    if (!dev) return;
    cos_gpu::RpcHeader resp{};
    rpc_call(cos_gpu::CMD_DESTROY_DEVICE, dev->remote_handle, 0, nullptr, 0, resp, nullptr, 0);
    delete dev;
}

static VKAPI_ATTR void VKAPI_CALL icd_GetDeviceQueue(
    VkDevice device, uint32_t, uint32_t, VkQueue* pQueue) {
    static IcdQueue s_q{ICD_LOADER_MAGIC, nullptr};
    s_q.dev = (IcdDevice*)device;
    *pQueue = (VkQueue)&s_q;
}

static VKAPI_ATTR VkResult VKAPI_CALL icd_QueueSubmit(
    VkQueue queue, uint32_t submitCount, const VkSubmitInfo*, VkFence) {
    auto* q = (IcdQueue*)queue;
    cos_gpu::RpcHeader resp{};
    rpc_call(cos_gpu::CMD_SUBMIT_RING, q && q->dev ? q->dev->remote_handle : 0, submitCount,
             nullptr, 0, resp, nullptr, 0);
    return VK_SUCCESS;
}

static VKAPI_ATTR VkResult VKAPI_CALL icd_QueueWaitIdle(VkQueue) {
    return VK_SUCCESS;
}

} // namespace

extern "C" {

__attribute__((visibility("default")))
VKAPI_ATTR VkResult VKAPI_CALL vk_icdNegotiateLoaderICDInterfaceVersion(uint32_t* pVersion) {
    if (*pVersion > 5) *pVersion = 5;
    return VK_SUCCESS;
}

__attribute__((visibility("default")))
VKAPI_ATTR PFN_vkVoidFunction VKAPI_CALL vk_icdGetInstanceProcAddr(VkInstance, const char* pName) {
    if (!pName) return nullptr;
    if (strcmp(pName, "vkCreateInstance") == 0) return (PFN_vkVoidFunction)icd_CreateInstance;
    if (strcmp(pName, "vkDestroyInstance") == 0) return (PFN_vkVoidFunction)icd_DestroyInstance;
    if (strcmp(pName, "vkEnumeratePhysicalDevices") == 0) return (PFN_vkVoidFunction)icd_EnumeratePhysicalDevices;
    if (strcmp(pName, "vkGetPhysicalDeviceProperties") == 0) return (PFN_vkVoidFunction)icd_GetPhysicalDeviceProperties;
    if (strcmp(pName, "vkGetPhysicalDeviceQueueFamilyProperties") == 0) return (PFN_vkVoidFunction)icd_GetPhysicalDeviceQueueFamilyProperties;
    if (strcmp(pName, "vkCreateDevice") == 0) return (PFN_vkVoidFunction)icd_CreateDevice;
    if (strcmp(pName, "vkDestroyDevice") == 0) return (PFN_vkVoidFunction)icd_DestroyDevice;
    if (strcmp(pName, "vkGetDeviceQueue") == 0) return (PFN_vkVoidFunction)icd_GetDeviceQueue;
    if (strcmp(pName, "vkQueueSubmit") == 0) return (PFN_vkVoidFunction)icd_QueueSubmit;
    if (strcmp(pName, "vkQueueWaitIdle") == 0) return (PFN_vkVoidFunction)icd_QueueWaitIdle;
    return nullptr;
}

} // extern "C"
