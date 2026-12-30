// JNI Bridge connecting ColorBox Kotlin app to native Vulkan/Mali probe
// and Path A GPU host + zero-copy display bridge.
#include <jni.h>
#include <android/native_window_jni.h>
#include <vulkan/vulkan.h>
#include <stdio.h>
#include <string>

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

HostTelemetry probe_host_hardware();
bool has_zero_copy_surface_control();
uint64_t render_path_a_frame(ANativeWindow* win, int width, int height,
                             int frame_idx, const char* gpu_sock_path,
                             bool& out_gpu_host_ack);

} // namespace cos_bridge

static std::string json_escape(const char* s) {
    if (!s) return "";
    std::string out;
    for (; *s; s++) {
        if (*s == '"' || *s == '\\') out.push_back('\\');
        if ((unsigned char)*s >= 0x20) out.push_back(*s);
    }
    return out;
}

extern "C" {

JNIEXPORT jstring JNICALL
Java_com_example_core_NativeBridge_nativeProbeHardwareJson(JNIEnv* env, jclass) {
    auto t = cos_bridge::probe_host_hardware();
    bool has_sc = cos_bridge::has_zero_copy_surface_control();

    char api_str[32];
    snprintf(api_str, sizeof(api_str), "%u.%u.%u",
             VK_API_VERSION_MAJOR(t.vk.api_version),
             VK_API_VERSION_MINOR(t.vk.api_version),
             VK_API_VERSION_PATCH(t.vk.api_version));

    char buf[2048];
    snprintf(buf, sizeof(buf),
             "{"
             "\"vulkanAvailable\":%s,"
             "\"deviceName\":\"%s\","
             "\"driverName\":\"%s\","
             "\"driverInfo\":\"%s\","
             "\"apiVersion\":\"%s\","
             "\"vendorId\":%u,"
             "\"deviceId\":%u,"
             "\"driverId\":%u,"
             "\"isProprietaryMali\":%s,"
             "\"hasAhbExt\":%s,"
             "\"hasSyncFdExt\":%s,"
             "\"hasTimelineSem\":%s,"
             "\"hasDynamicRendering\":%s,"
             "\"maxImageDim2D\":%u,"
             "\"maxComputeInvocations\":%u,"
             "\"pageSize\":%ld,"
             "\"isArm64\":%s,"
             "\"hasLseAtomics\":%s,"
             "\"hasMaliKbaseDev\":%s,"
             "\"hasZeroCopySurfaceControl\":%s,"
             "\"kernelRelease\":\"%s\","
             "\"cpuArch\":\"%s\""
             "}",
             t.vulkan_available ? "true" : "false",
             json_escape(t.vk.device_name).c_str(),
             json_escape(t.vk.driver_name).c_str(),
             json_escape(t.vk.driver_info).c_str(),
             api_str,
             t.vk.vendor_id,
             t.vk.device_id,
             t.vk.driver_id,
             t.vk.is_proprietary_mali ? "true" : "false",
             t.vk.has_ahb_ext ? "true" : "false",
             t.vk.has_sync_fd_ext ? "true" : "false",
             t.vk.has_timeline_sem ? "true" : "false",
             t.vk.has_dynamic_rendering ? "true" : "false",
             t.vk.max_image_dim_2d,
             t.vk.max_compute_invocations,
             t.page_size,
             t.is_arm64 ? "true" : "false",
             t.has_lse_atomics ? "true" : "false",
             t.has_mali_kbase_dev ? "true" : "false",
             has_sc ? "true" : "false",
             json_escape(t.kernel_release.c_str()).c_str(),
             json_escape(t.cpu_arch.c_str()).c_str());

    return env->NewStringUTF(buf);
}

JNIEXPORT jlong JNICALL
Java_com_example_core_NativeBridge_nativeRenderPathAFrame(
    JNIEnv* env, jclass, jobject surface, jint width, jint height,
    jint frameIndex, jstring gpuSockPath, jbooleanArray outAck) {
    ANativeWindow* win = surface ? ANativeWindow_fromSurface(env, surface) : nullptr;
    const char* sock = gpuSockPath ? env->GetStringUTFChars(gpuSockPath, nullptr) : nullptr;

    bool ack = false;
    uint64_t ns = cos_bridge::render_path_a_frame(win, width, height, frameIndex, sock, ack);

    if (sock) env->ReleaseStringUTFChars(gpuSockPath, sock);
    if (win) ANativeWindow_release(win);
    if (outAck && env->GetArrayLength(outAck) > 0) {
        jboolean val = ack ? JNI_TRUE : JNI_FALSE;
        env->SetBooleanArrayRegion(outAck, 0, 1, &val);
    }
    return (jlong)ns;
}

} // extern "C"
