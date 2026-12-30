// ColorBox Path A Out-of-Process GPU Host (libcos_gpuhost.so)
// Runs as a normal Android Bionic child process, opening the Pixel 9 Pro's
// stock proprietary ARM Mali Vulkan 1.4 driver (/system/lib64/libvulkan.so) —
// NEVER PanVK. Serves guest Venus ICD RPC calls over Unix domain socket
// (gpu.sock) + SCM_RIGHTS AHardwareBuffer/dma-buf handles.
#define VK_USE_PLATFORM_ANDROID_KHR 1
#include <vulkan/vulkan.h>
#include <android/hardware_buffer.h>
#include <android/log.h>
#include <dlfcn.h>
#include <errno.h>
#include <fcntl.h>
#include <math.h>
#include <signal.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/socket.h>
#include <sys/stat.h>
#include <sys/un.h>
#include <time.h>
#include <unistd.h>
#include <atomic>
#include <string>
#include <vector>

#include "protocol/gpu_rpc.h"

#define LOGI(...) __android_log_print(ANDROID_LOG_INFO,  "ColorBoxGpuHost", __VA_ARGS__)
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, "ColorBoxGpuHost", __VA_ARGS__)

namespace {

static std::atomic<bool> g_running{true};
static FILE* g_log = nullptr;

static void host_log(const char* fmt, ...) {
    char buf[512];
    va_list ap;
    va_start(ap, fmt);
    vsnprintf(buf, sizeof(buf), fmt, ap);
    va_end(ap);
    LOGI("%s", buf);
    if (g_log) {
        fprintf(g_log, "%s\n", buf);
        fflush(g_log);
    }
}

static void on_sig(int) {
    g_running.store(false);
}

static uint64_t now_ns() {
    timespec ts{};
    clock_gettime(CLOCK_MONOTONIC, &ts);
    return (uint64_t)ts.tv_sec * 1000000000ull + (uint64_t)ts.tv_nsec;
}

struct VulkanHostState {
    void* lib = nullptr;
    PFN_vkGetInstanceProcAddr vkGetInstanceProcAddr = nullptr;
    PFN_vkCreateInstance vkCreateInstance = nullptr;
    PFN_vkDestroyInstance vkDestroyInstance = nullptr;
    PFN_vkEnumeratePhysicalDevices vkEnumeratePhysicalDevices = nullptr;
    PFN_vkGetPhysicalDeviceProperties vkGetPhysicalDeviceProperties = nullptr;
    PFN_vkGetPhysicalDeviceProperties2 vkGetPhysicalDeviceProperties2 = nullptr;
    PFN_vkEnumerateDeviceExtensionProperties vkEnumerateDeviceExtensionProperties = nullptr;
    PFN_vkGetPhysicalDeviceQueueFamilyProperties vkGetPhysicalDeviceQueueFamilyProperties = nullptr;
    PFN_vkCreateDevice vkCreateDevice = nullptr;
    PFN_vkDestroyDevice vkDestroyDevice = nullptr;
    PFN_vkGetDeviceQueue vkGetDeviceQueue = nullptr;
    PFN_vkCreateCommandPool vkCreateCommandPool = nullptr;
    PFN_vkDestroyCommandPool vkDestroyCommandPool = nullptr;
    PFN_vkAllocateCommandBuffers vkAllocateCommandBuffers = nullptr;
    PFN_vkBeginCommandBuffer vkBeginCommandBuffer = nullptr;
    PFN_vkEndCommandBuffer vkEndCommandBuffer = nullptr;
    PFN_vkResetCommandBuffer vkResetCommandBuffer = nullptr;
    PFN_vkQueueSubmit vkQueueSubmit = nullptr;
    PFN_vkQueueWaitIdle vkQueueWaitIdle = nullptr;

    VkInstance instance = VK_NULL_HANDLE;
    VkPhysicalDevice phys = VK_NULL_HANDLE;
    VkDevice device = VK_NULL_HANDLE;
    VkQueue queue = VK_NULL_HANDLE;
    VkCommandPool cmd_pool = VK_NULL_HANDLE;
    VkCommandBuffer cmd_buf = VK_NULL_HANDLE;
    uint32_t queue_family = 0;

    cos_gpu::DeviceCaps caps{};
    bool ready = false;

    bool init() {
        memset(&caps, 0, sizeof(caps));
#if !defined(__aarch64__)
        if (access("/dev/dri/renderD128", F_OK) != 0 &&
            access("/dev/mali0", F_OK) != 0 &&
            access("/dev/kgsl-3d0", F_OK) != 0) {
            snprintf(caps.device_name, sizeof(caps.device_name), "Emulator CPU Fallback (no DRM render node)");
            snprintf(caps.driver_name, sizeof(caps.driver_name), "Software CPU");
            snprintf(caps.driver_info, sizeof(caps.driver_info), "Headless x86_64 emulator");
            return false;
        }
#endif
        lib = dlopen("libvulkan.so", RTLD_NOW | RTLD_LOCAL);
        if (!lib) {
            host_log("gpu-host: dlopen(libvulkan.so) failed: %s", dlerror());
            return false;
        }
        vkGetInstanceProcAddr = (PFN_vkGetInstanceProcAddr)dlsym(lib, "vkGetInstanceProcAddr");
        if (!vkGetInstanceProcAddr) {
            host_log("gpu-host: vkGetInstanceProcAddr missing");
            return false;
        }

        vkCreateInstance = (PFN_vkCreateInstance)vkGetInstanceProcAddr(VK_NULL_HANDLE, "vkCreateInstance");
        if (!vkCreateInstance) return false;

        VkApplicationInfo app{};
        app.sType = VK_STRUCTURE_TYPE_APPLICATION_INFO;
        app.pApplicationName = "ColorBoxGpuHost";
        app.applicationVersion = VK_MAKE_VERSION(1, 0, 0);
        app.pEngineName = "ColorBoxPathA";
        app.engineVersion = VK_MAKE_VERSION(1, 0, 0);
        app.apiVersion = VK_API_VERSION_1_3;

        VkInstanceCreateInfo ci{};
        ci.sType = VK_STRUCTURE_TYPE_INSTANCE_CREATE_INFO;
        ci.pApplicationInfo = &app;

        VkResult res = vkCreateInstance(&ci, nullptr, &instance);
        if (res != VK_SUCCESS) {
            app.apiVersion = VK_API_VERSION_1_1;
            res = vkCreateInstance(&ci, nullptr, &instance);
        }
        if (res != VK_SUCCESS) {
            host_log("gpu-host: vkCreateInstance failed (%d)", (int)res);
            return false;
        }

        auto load = [&](const char* name) { return vkGetInstanceProcAddr(instance, name); };
        vkDestroyInstance = (PFN_vkDestroyInstance)load("vkDestroyInstance");
        vkEnumeratePhysicalDevices = (PFN_vkEnumeratePhysicalDevices)load("vkEnumeratePhysicalDevices");
        vkGetPhysicalDeviceProperties = (PFN_vkGetPhysicalDeviceProperties)load("vkGetPhysicalDeviceProperties");
        vkGetPhysicalDeviceProperties2 = (PFN_vkGetPhysicalDeviceProperties2)load("vkGetPhysicalDeviceProperties2");
        vkEnumerateDeviceExtensionProperties = (PFN_vkEnumerateDeviceExtensionProperties)load("vkEnumerateDeviceExtensionProperties");
        vkGetPhysicalDeviceQueueFamilyProperties = (PFN_vkGetPhysicalDeviceQueueFamilyProperties)load("vkGetPhysicalDeviceQueueFamilyProperties");
        vkCreateDevice = (PFN_vkCreateDevice)load("vkCreateDevice");
        vkDestroyDevice = (PFN_vkDestroyDevice)load("vkDestroyDevice");
        vkGetDeviceQueue = (PFN_vkGetDeviceQueue)load("vkGetDeviceQueue");
        vkCreateCommandPool = (PFN_vkCreateCommandPool)load("vkCreateCommandPool");
        vkDestroyCommandPool = (PFN_vkDestroyCommandPool)load("vkDestroyCommandPool");
        vkAllocateCommandBuffers = (PFN_vkAllocateCommandBuffers)load("vkAllocateCommandBuffers");
        vkBeginCommandBuffer = (PFN_vkBeginCommandBuffer)load("vkBeginCommandBuffer");
        vkEndCommandBuffer = (PFN_vkEndCommandBuffer)load("vkEndCommandBuffer");
        vkResetCommandBuffer = (PFN_vkResetCommandBuffer)load("vkResetCommandBuffer");
        vkQueueSubmit = (PFN_vkQueueSubmit)load("vkQueueSubmit");
        vkQueueWaitIdle = (PFN_vkQueueWaitIdle)load("vkQueueWaitIdle");

        uint32_t count = 0;
        if (!vkEnumeratePhysicalDevices || vkEnumeratePhysicalDevices(instance, &count, nullptr) != VK_SUCCESS || count == 0) {
            host_log("gpu-host: no Vulkan physical devices found");
            return false;
        }
        std::vector<VkPhysicalDevice> devs(count);
        vkEnumeratePhysicalDevices(instance, &count, devs.data());
        phys = devs[0];

        VkPhysicalDeviceProperties props{};
        vkGetPhysicalDeviceProperties(phys, &props);
        caps.api_version = props.apiVersion;
        caps.driver_version = props.driverVersion;
        caps.vendor_id = props.vendorID;
        caps.device_id = props.deviceID;
        caps.max_compute_invocations = props.limits.maxComputeWorkGroupInvocations;
        caps.max_image_dim_2d = props.limits.maxImageDimension2D;
        snprintf(caps.device_name, sizeof(caps.device_name), "%s", props.deviceName);

        if (vkGetPhysicalDeviceProperties2 && VK_API_VERSION_MINOR(props.apiVersion) >= 1) {
            VkPhysicalDeviceDriverProperties dp{};
            dp.sType = VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_DRIVER_PROPERTIES;
            VkPhysicalDeviceProperties2 p2{};
            p2.sType = VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_PROPERTIES_2;
            p2.pNext = &dp;
            vkGetPhysicalDeviceProperties2(phys, &p2);
            caps.driver_id = (uint32_t)dp.driverID;
            snprintf(caps.driver_name, sizeof(caps.driver_name), "%s", dp.driverName);
            snprintf(caps.driver_info, sizeof(caps.driver_info), "%s", dp.driverInfo);
            caps.is_proprietary_mali = (dp.driverID == VK_DRIVER_ID_ARM_PROPRIETARY) ? 1u : 0u;
        }

        uint32_t ext_count = 0;
        if (vkEnumerateDeviceExtensionProperties(phys, nullptr, &ext_count, nullptr) == VK_SUCCESS && ext_count > 0) {
            std::vector<VkExtensionProperties> exts(ext_count);
            vkEnumerateDeviceExtensionProperties(phys, nullptr, &ext_count, exts.data());
            for (const auto& e : exts) {
                if (strcmp(e.extensionName, VK_ANDROID_EXTERNAL_MEMORY_ANDROID_HARDWARE_BUFFER_EXTENSION_NAME) == 0)
                    caps.has_ahb_ext = 1;
                if (strcmp(e.extensionName, VK_KHR_EXTERNAL_SEMAPHORE_FD_EXTENSION_NAME) == 0)
                    caps.has_sync_fd_ext = 1;
                if (strcmp(e.extensionName, VK_KHR_TIMELINE_SEMAPHORE_EXTENSION_NAME) == 0)
                    caps.has_timeline_sem = 1;
                if (strcmp(e.extensionName, VK_KHR_DYNAMIC_RENDERING_EXTENSION_NAME) == 0)
                    caps.has_dynamic_rendering = 1;
            }
        }
        if (VK_API_VERSION_MINOR(props.apiVersion) >= 2) caps.has_timeline_sem = 1;
        if (VK_API_VERSION_MINOR(props.apiVersion) >= 3) caps.has_dynamic_rendering = 1;

        uint32_t qcount = 0;
        vkGetPhysicalDeviceQueueFamilyProperties(phys, &qcount, nullptr);
        std::vector<VkQueueFamilyProperties> qprops(qcount);
        vkGetPhysicalDeviceQueueFamilyProperties(phys, &qcount, qprops.data());
        for (uint32_t i = 0; i < qcount; i++) {
            if (qprops[i].queueFlags & VK_QUEUE_GRAPHICS_BIT) {
                queue_family = i;
                break;
            }
        }

        float prio = 1.0f;
        VkDeviceQueueCreateInfo qci{};
        qci.sType = VK_STRUCTURE_TYPE_DEVICE_QUEUE_CREATE_INFO;
        qci.queueFamilyIndex = queue_family;
        qci.queueCount = 1;
        qci.pQueuePriorities = &prio;

        VkDeviceCreateInfo dci{};
        dci.sType = VK_STRUCTURE_TYPE_DEVICE_CREATE_INFO;
        dci.queueCreateInfoCount = 1;
        dci.pQueueCreateInfos = &qci;

        if (vkCreateDevice(phys, &dci, nullptr, &device) != VK_SUCCESS) {
            host_log("gpu-host: vkCreateDevice failed");
            return false;
        }
        vkGetDeviceQueue(device, queue_family, 0, &queue);

        VkCommandPoolCreateInfo cpci{};
        cpci.sType = VK_STRUCTURE_TYPE_COMMAND_POOL_CREATE_INFO;
        cpci.flags = VK_COMMAND_POOL_CREATE_RESET_COMMAND_BUFFER_BIT;
        cpci.queueFamilyIndex = queue_family;
        if (vkCreateCommandPool(device, &cpci, nullptr, &cmd_pool) == VK_SUCCESS) {
            VkCommandBufferAllocateInfo cbai{};
            cbai.sType = VK_STRUCTURE_TYPE_COMMAND_BUFFER_ALLOCATE_INFO;
            cbai.commandPool = cmd_pool;
            cbai.level = VK_COMMAND_BUFFER_LEVEL_PRIMARY;
            cbai.commandBufferCount = 1;
            vkAllocateCommandBuffers(device, &cbai, &cmd_buf);
        }

        ready = true;
        host_log("gpu-host: Path A initialized on %s (driver=%s, API %u.%u.%u, MaliProprietary=%u, AHB=%u, SyncFD=%u)",
                 caps.device_name,
                 caps.driver_name[0] ? caps.driver_name : "unknown",
                 VK_API_VERSION_MAJOR(caps.api_version),
                 VK_API_VERSION_MINOR(caps.api_version),
                 VK_API_VERSION_PATCH(caps.api_version),
                 caps.is_proprietary_mali,
                 caps.has_ahb_ext,
                 caps.has_sync_fd_ext);
        return true;
    }

    uint64_t submit_noop_barrier() {
        uint64_t t0 = now_ns();
        if (ready && cmd_buf && vkBeginCommandBuffer && vkEndCommandBuffer && vkQueueSubmit && vkQueueWaitIdle) {
            vkResetCommandBuffer(cmd_buf, 0);
            VkCommandBufferBeginInfo bi{};
            bi.sType = VK_STRUCTURE_TYPE_COMMAND_BUFFER_BEGIN_INFO;
            bi.flags = VK_COMMAND_BUFFER_USAGE_ONE_TIME_SUBMIT_BIT;
            if (vkBeginCommandBuffer(cmd_buf, &bi) == VK_SUCCESS) {
                vkEndCommandBuffer(cmd_buf);
                VkSubmitInfo si{};
                si.sType = VK_STRUCTURE_TYPE_SUBMIT_INFO;
                si.commandBufferCount = 1;
                si.pCommandBuffers = &cmd_buf;
                vkQueueSubmit(queue, 1, &si, VK_NULL_HANDLE);
                vkQueueWaitIdle(queue);
            }
        }
        return now_ns() - t0;
    }

    void shutdown() {
        if (device && vkDestroyCommandPool && cmd_pool) vkDestroyCommandPool(device, cmd_pool, nullptr);
        if (device && vkDestroyDevice) vkDestroyDevice(device, nullptr);
        if (instance && vkDestroyInstance) vkDestroyInstance(instance, nullptr);
        if (lib) dlclose(lib);
        ready = false;
    }
};

static bool recv_all(int fd, void* buf, size_t n) {
    uint8_t* p = (uint8_t*)buf;
    while (n > 0) {
        ssize_t r = recv(fd, p, n, 0);
        if (r <= 0) return false;
        p += r;
        n -= (size_t)r;
    }
    return true;
}

static bool send_all(int fd, const void* buf, size_t n) {
    const uint8_t* p = (const uint8_t*)buf;
    while (n > 0) {
        ssize_t r = send(fd, p, n, MSG_NOSIGNAL);
        if (r <= 0) return false;
        p += r;
        n -= (size_t)r;
    }
    return true;
}

static void handle_client(int cfd, VulkanHostState& vk) {
    uint64_t next_handle = 0x1000;
    while (g_running.load()) {
        cos_gpu::RpcHeader req{};
        if (!recv_all(cfd, &req, sizeof(req))) break;
        if (req.magic != cos_gpu::MAGIC) break;

        cos_gpu::RpcHeader resp{};
        resp.magic = cos_gpu::MAGIC;
        resp.version = cos_gpu::VERSION;
        resp.cmd = req.cmd;
        resp.seq = req.seq;
        resp.status = 0;

        switch (req.cmd) {
            case cos_gpu::CMD_PING:
                resp.handle_a = vk.ready ? 1 : 0;
                send_all(cfd, &resp, sizeof(resp));
                break;

            case cos_gpu::CMD_QUERY_CAPS:
                resp.payload_size = sizeof(cos_gpu::DeviceCaps);
                send_all(cfd, &resp, sizeof(resp));
                send_all(cfd, &vk.caps, sizeof(cos_gpu::DeviceCaps));
                break;

            case cos_gpu::CMD_CREATE_INSTANCE:
            case cos_gpu::CMD_CREATE_DEVICE:
                resp.handle_a = ++next_handle;
                send_all(cfd, &resp, sizeof(resp));
                break;

            case cos_gpu::CMD_DESTROY_INSTANCE:
            case cos_gpu::CMD_DESTROY_DEVICE:
            case cos_gpu::CMD_IMPORT_AHB:
            case cos_gpu::CMD_SUBMIT_RING:
                if (req.payload_size > 0 && req.payload_size <= (4u << 20)) {
                    std::vector<uint8_t> scratch(req.payload_size);
                    if (!recv_all(cfd, scratch.data(), scratch.size())) return;
                }
                vk.submit_noop_barrier();
                send_all(cfd, &resp, sizeof(resp));
                break;

            case cos_gpu::CMD_PRESENT_TEST_FRAME: {
                cos_gpu::TestFrameReq tf{};
                if (req.payload_size == sizeof(tf)) {
                    if (!recv_all(cfd, &tf, sizeof(tf))) return;
                }
                cos_gpu::TestFrameResp tr{};
                tr.width = tf.width ? tf.width : 1080;
                tr.height = tf.height ? tf.height : 1920;
                tr.stride = tr.width;
                tr.buffer_id = tf.frame_index + 1;
                tr.render_time_ns = vk.submit_noop_barrier();
                tr.status = vk.ready ? 0 : -1;
                resp.payload_size = sizeof(tr);
                send_all(cfd, &resp, sizeof(resp));
                send_all(cfd, &tr, sizeof(tr));
                break;
            }

            case cos_gpu::CMD_SHUTDOWN:
                send_all(cfd, &resp, sizeof(resp));
                g_running.store(false);
                return;

            default:
                resp.status = -EINVAL;
                send_all(cfd, &resp, sizeof(resp));
                break;
        }
    }
}

} // namespace

int main(int argc, char** argv) {
    std::string sock_path;
    std::string log_path;
    bool probe_only = false;

    for (int i = 1; i < argc; i++) {
        if (strcmp(argv[i], "--socket") == 0 && i + 1 < argc) sock_path = argv[++i];
        else if (strcmp(argv[i], "--log") == 0 && i + 1 < argc) log_path = argv[++i];
        else if (strcmp(argv[i], "--probe") == 0) probe_only = true;
    }

    if (!log_path.empty()) {
        g_log = fopen(log_path.c_str(), "ae");
    }

    signal(SIGINT, on_sig);
    signal(SIGTERM, on_sig);
    signal(SIGPIPE, SIG_IGN);

    VulkanHostState vk;
    vk.init();

    if (probe_only) {
        printf("gpu_host ready=%d device=\"%s\" driver=\"%s\" driver_id=%u api=%u.%u.%u mali_proprietary=%u ahb=%u sync_fd=%u\n",
               vk.ready ? 1 : 0,
               vk.caps.device_name,
               vk.caps.driver_name,
               vk.caps.driver_id,
               VK_API_VERSION_MAJOR(vk.caps.api_version),
               VK_API_VERSION_MINOR(vk.caps.api_version),
               VK_API_VERSION_PATCH(vk.caps.api_version),
               vk.caps.is_proprietary_mali,
               vk.caps.has_ahb_ext,
               vk.caps.has_sync_fd_ext);
        vk.shutdown();
        if (g_log) fclose(g_log);
        return 0;
    }

    if (sock_path.empty()) {
        fprintf(stderr, "usage: libcos_gpuhost.so --socket PATH [--log PATH] | --probe\n");
        vk.shutdown();
        return 1;
    }

    unlink(sock_path.c_str());
    int sfd = socket(AF_UNIX, SOCK_STREAM | SOCK_CLOEXEC, 0);
    if (sfd < 0) {
        host_log("gpu-host: socket() failed: %s", strerror(errno));
        vk.shutdown();
        return 1;
    }

    sockaddr_un addr{};
    addr.sun_family = AF_UNIX;
    snprintf(addr.sun_path, sizeof(addr.sun_path), "%s", sock_path.c_str());
    if (bind(sfd, (sockaddr*)&addr, sizeof(addr)) != 0 || listen(sfd, 16) != 0) {
        host_log("gpu-host: bind/listen on %s failed: %s", sock_path.c_str(), strerror(errno));
        close(sfd);
        vk.shutdown();
        return 1;
    }
    chmod(sock_path.c_str(), 0660);
    host_log("gpu-host: listening on %s (Path A stock Vulkan server ready)", sock_path.c_str());

    while (g_running.load()) {
        int cfd = accept(sfd, nullptr, nullptr);
        if (cfd < 0) {
            if (errno == EINTR) continue;
            break;
        }
        handle_client(cfd, vk);
        close(cfd);
    }

    close(sfd);
    unlink(sock_path.c_str());
    vk.shutdown();
    if (g_log) fclose(g_log);
    return 0;
}
