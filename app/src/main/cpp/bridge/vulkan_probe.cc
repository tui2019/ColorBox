// Host Vulkan / Mali-G715 & Linux Kernel Hardware Probe (compiled into libcos_bridge.so)
// Dynamically queries stock /system/lib64/libvulkan.so (NO PanVK) and host kernel/CPU
// properties so ColorBox verifies Pixel 9 Pro Path A readiness with real hardware data.
#define VK_USE_PLATFORM_ANDROID_KHR 1
#include <vulkan/vulkan.h>
#include <dlfcn.h>
#include <stdio.h>
#include <string.h>
#include <sys/utsname.h>
#include <unistd.h>
#include <string>
#include <vector>

#include "protocol/gpu_rpc.h"

namespace cos_bridge {

struct HostTelemetry {
    cos_gpu::DeviceCaps vk{};
    bool vulkan_available = false;
    long page_size = 4096;
    bool has_lse_atomics = false;
    bool is_arm64 = false;
    bool has_mali_kbase_dev = false;
    std::string kernel_release;
    std::string cpu_arch;
};

static bool detect_lse_from_cpuinfo() {
    FILE* f = fopen("/proc/cpuinfo", "re");
    if (!f) return false;
    char line[512];
    bool found = false;
    while (fgets(line, sizeof(line), f)) {
        if (strstr(line, "atomics")) {
            found = true;
            break;
        }
    }
    fclose(f);
    return found;
}

HostTelemetry probe_host_hardware() {
    HostTelemetry t{};
    t.page_size = sysconf(_SC_PAGESIZE);
    t.has_mali_kbase_dev = (access("/dev/mali0", F_OK) == 0);

    utsname u{};
    if (uname(&u) == 0) {
        t.kernel_release = u.release;
        t.cpu_arch = u.machine;
        t.is_arm64 = (strcmp(u.machine, "aarch64") == 0);
    }
    t.has_lse_atomics = t.is_arm64 && detect_lse_from_cpuinfo();

#if !defined(__aarch64__)
    // Headless x86_64 Android emulators without a DRM render node log
    // "E/platform: Failed to open rendernode" inside libvulkan.so when probed.
    // On ARM64 (e.g., Pixel 9 Pro Mali-G715), always probe stock libvulkan.so.
    if (access("/dev/dri/renderD128", F_OK) != 0 &&
        access("/dev/mali0", F_OK) != 0 &&
        access("/dev/kgsl-3d0", F_OK) != 0) {
        snprintf(t.vk.device_name, sizeof(t.vk.device_name), "Emulator CPU Fallback (no DRM render node)");
        snprintf(t.vk.driver_name, sizeof(t.vk.driver_name), "Software CPU");
        snprintf(t.vk.driver_info, sizeof(t.vk.driver_info), "Headless x86_64 emulator");
        return t;
    }
#endif

    void* lib = dlopen("libvulkan.so", RTLD_NOW | RTLD_LOCAL);
    if (!lib) return t;

    auto gipa = (PFN_vkGetInstanceProcAddr)dlsym(lib, "vkGetInstanceProcAddr");
    if (!gipa) { dlclose(lib); return t; }

    auto create_inst = (PFN_vkCreateInstance)gipa(VK_NULL_HANDLE, "vkCreateInstance");
    if (!create_inst) { dlclose(lib); return t; }

    VkApplicationInfo app{};
    app.sType = VK_STRUCTURE_TYPE_APPLICATION_INFO;
    app.pApplicationName = "ColorBoxProbe";
    app.apiVersion = VK_API_VERSION_1_3;

    VkInstanceCreateInfo ci{};
    ci.sType = VK_STRUCTURE_TYPE_INSTANCE_CREATE_INFO;
    ci.pApplicationInfo = &app;

    VkInstance inst = VK_NULL_HANDLE;
    if (create_inst(&ci, nullptr, &inst) != VK_SUCCESS) {
        app.apiVersion = VK_API_VERSION_1_1;
        if (create_inst(&ci, nullptr, &inst) != VK_SUCCESS) {
            dlclose(lib);
            return t;
        }
    }

    auto enum_devs = (PFN_vkEnumeratePhysicalDevices)gipa(inst, "vkEnumeratePhysicalDevices");
    auto get_props = (PFN_vkGetPhysicalDeviceProperties)gipa(inst, "vkGetPhysicalDeviceProperties");
    auto get_props2 = (PFN_vkGetPhysicalDeviceProperties2)gipa(inst, "vkGetPhysicalDeviceProperties2");
    auto enum_exts = (PFN_vkEnumerateDeviceExtensionProperties)gipa(inst, "vkEnumerateDeviceExtensionProperties");
    auto destroy_inst = (PFN_vkDestroyInstance)gipa(inst, "vkDestroyInstance");

    uint32_t count = 0;
    if (enum_devs && enum_devs(inst, &count, nullptr) == VK_SUCCESS && count > 0) {
        std::vector<VkPhysicalDevice> devs(count);
        enum_devs(inst, &count, devs.data());
        VkPhysicalDevice phys = devs[0];
        t.vulkan_available = true;

        VkPhysicalDeviceProperties p{};
        get_props(phys, &p);
        t.vk.api_version = p.apiVersion;
        t.vk.driver_version = p.driverVersion;
        t.vk.vendor_id = p.vendorID;
        t.vk.device_id = p.deviceID;
        t.vk.max_compute_invocations = p.limits.maxComputeWorkGroupInvocations;
        t.vk.max_image_dim_2d = p.limits.maxImageDimension2D;
        snprintf(t.vk.device_name, sizeof(t.vk.device_name), "%s", p.deviceName);

        if (get_props2 && VK_API_VERSION_MINOR(p.apiVersion) >= 1) {
            VkPhysicalDeviceDriverProperties dp{};
            dp.sType = VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_DRIVER_PROPERTIES;
            VkPhysicalDeviceProperties2 p2{};
            p2.sType = VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_PROPERTIES_2;
            p2.pNext = &dp;
            get_props2(phys, &p2);
            t.vk.driver_id = (uint32_t)dp.driverID;
            snprintf(t.vk.driver_name, sizeof(t.vk.driver_name), "%s", dp.driverName);
            snprintf(t.vk.driver_info, sizeof(t.vk.driver_info), "%s", dp.driverInfo);
            t.vk.is_proprietary_mali = (dp.driverID == VK_DRIVER_ID_ARM_PROPRIETARY) ? 1u : 0u;
        }

        uint32_t ec = 0;
        if (enum_exts && enum_exts(phys, nullptr, &ec, nullptr) == VK_SUCCESS && ec > 0) {
            std::vector<VkExtensionProperties> exts(ec);
            enum_exts(phys, nullptr, &ec, exts.data());
            for (const auto& e : exts) {
                if (strcmp(e.extensionName, VK_ANDROID_EXTERNAL_MEMORY_ANDROID_HARDWARE_BUFFER_EXTENSION_NAME) == 0)
                    t.vk.has_ahb_ext = 1;
                if (strcmp(e.extensionName, VK_KHR_EXTERNAL_SEMAPHORE_FD_EXTENSION_NAME) == 0)
                    t.vk.has_sync_fd_ext = 1;
                if (strcmp(e.extensionName, VK_KHR_TIMELINE_SEMAPHORE_EXTENSION_NAME) == 0)
                    t.vk.has_timeline_sem = 1;
                if (strcmp(e.extensionName, VK_KHR_DYNAMIC_RENDERING_EXTENSION_NAME) == 0)
                    t.vk.has_dynamic_rendering = 1;
            }
        }
        if (VK_API_VERSION_MINOR(p.apiVersion) >= 2) t.vk.has_timeline_sem = 1;
        if (VK_API_VERSION_MINOR(p.apiVersion) >= 3) t.vk.has_dynamic_rendering = 1;
    }

    if (destroy_inst) destroy_inst(inst, nullptr);
    dlclose(lib);
    return t;
}

} // namespace cos_bridge
