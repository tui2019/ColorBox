LOCAL_PATH := $(call my-dir)

COS_COMMON_CPPFLAGS := -std=c++20 -O2 -Wall -Wno-unused-function
COS_PAGE_ALIGN_LDFLAGS := -Wl,-z,max-page-size=16384

# ---------------------------------------------------------------------------
# 1. Host JNI Bridge + Stock Mali Vulkan Probe + Zero-Copy ASurfaceTransaction
# ---------------------------------------------------------------------------
include $(CLEAR_VARS)
LOCAL_MODULE := cos_bridge
LOCAL_SRC_FILES := \
    bridge/bridge_jni.cc \
    bridge/vulkan_probe.cc \
    bridge/display_bridge.cc \
    bridge/erofs_unpack.cc
LOCAL_C_INCLUDES := $(LOCAL_PATH)
LOCAL_CPPFLAGS := $(COS_COMMON_CPPFLAGS)
LOCAL_LDLIBS := -landroid -llog -ldl
LOCAL_LDFLAGS := $(COS_PAGE_ALIGN_LDFLAGS)
include $(BUILD_SHARED_LIBRARY)

# ---------------------------------------------------------------------------
# 2. Path A Out-of-Process GPU Host (Stock Mali Vulkan 1.4, NO PanVK!)
#    Packaged as libcos_gpuhost.so so Android extracts it to nativeLibraryDir
#    as an executable binary spawnable via ProcessBuilder / execve().
# ---------------------------------------------------------------------------
include $(CLEAR_VARS)
LOCAL_MODULE := cos_gpuhost
LOCAL_SRC_FILES := gpu_host/gpu_host.cc
LOCAL_C_INCLUDES := $(LOCAL_PATH)
LOCAL_CPPFLAGS := $(COS_COMMON_CPPFLAGS)
LOCAL_LDLIBS := -landroid -llog -ldl
LOCAL_LDFLAGS := $(COS_PAGE_ALIGN_LDFLAGS)
include $(LOCAL_PATH)/build-executable-as-so.mk

# ---------------------------------------------------------------------------
# 3. Guest Paravirtualized Vulkan ICD (Path A Venus-style RPC client)
# ---------------------------------------------------------------------------
include $(CLEAR_VARS)
LOCAL_MODULE := cos_venus_icd
LOCAL_SRC_FILES := guest_hal/venus_icd.cc
LOCAL_C_INCLUDES := $(LOCAL_PATH)
LOCAL_CPPFLAGS := $(COS_COMMON_CPPFLAGS)
LOCAL_LDLIBS := -llog
LOCAL_LDFLAGS := $(COS_PAGE_ALIGN_LDFLAGS)
include $(BUILD_SHARED_LIBRARY)

# ---------------------------------------------------------------------------
# 4. Guest Display Allocator (Gralloc) & HWC3 Composer HAL Shims
# ---------------------------------------------------------------------------
include $(CLEAR_VARS)
LOCAL_MODULE := cos_gralloc
LOCAL_SRC_FILES := guest_hal/gralloc_shim.cc
LOCAL_C_INCLUDES := $(LOCAL_PATH)
LOCAL_CPPFLAGS := $(COS_COMMON_CPPFLAGS)
LOCAL_LDLIBS := -llog
LOCAL_LDFLAGS := $(COS_PAGE_ALIGN_LDFLAGS)
include $(BUILD_SHARED_LIBRARY)

include $(CLEAR_VARS)
LOCAL_MODULE := cos_hwc
LOCAL_SRC_FILES := guest_hal/hwc3_shim.cc
LOCAL_C_INCLUDES := $(LOCAL_PATH)
LOCAL_CPPFLAGS := $(COS_COMMON_CPPFLAGS)
LOCAL_LDLIBS := -llog
LOCAL_LDFLAGS := $(COS_PAGE_ALIGN_LDFLAGS)
include $(BUILD_SHARED_LIBRARY)

# ---------------------------------------------------------------------------
# 5. Userspace Kernel Runtime + 3-Domain Scatter-Gather Binder (libcos_runtime.so)
#    On arm64-v8a: freestanding static binary at fixed RT_BASE (0x2000000000)
#    so patched Bionic svc #0 trampolines and BPF seccomp know its exact range.
#    On x86_64: clean preflight/diagnostic stub so emulator builds succeed.
# ---------------------------------------------------------------------------
include $(CLEAR_VARS)
LOCAL_MODULE := cos_runtime
LOCAL_C_INCLUDES := $(LOCAL_PATH)
ifeq ($(TARGET_ARCH_ABI),arm64-v8a)
    LOCAL_SRC_FILES := \
        runtime/entry.S \
        runtime/main.cc \
        runtime/arena.cc \
        runtime/binder.cc \
        runtime/filter.cc \
        runtime/dev.cc \
        runtime/sys.cc
    LOCAL_CPPFLAGS := \
        -std=c++20 \
        -ffreestanding \
        -fno-stack-protector \
        -fno-exceptions \
        -fno-rtti \
        -fno-threadsafe-statics \
        -fno-pic \
        -fno-pie \
        -fno-asynchronous-unwind-tables \
        -mgeneral-regs-only \
        -mno-outline-atomics \
        -O2 \
        -Wall \
        -Wno-unused-function \
        -Wno-unused-parameter
    LOCAL_LDFLAGS := \
        -nostdlib \
        -static \
        -no-pie \
        -Wl,-e,_start \
        -Wl,--image-base=0x2000000000 \
        -Wl,-z,separate-code \
        $(COS_PAGE_ALIGN_LDFLAGS)
else
    LOCAL_SRC_FILES := runtime/stub_x86_64.cc
    LOCAL_CPPFLAGS := $(COS_COMMON_CPPFLAGS)
    LOCAL_LDFLAGS := $(COS_PAGE_ALIGN_LDFLAGS)
endif
include $(LOCAL_PATH)/build-executable-as-so.mk
