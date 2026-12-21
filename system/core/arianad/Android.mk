# Copyright (C) 2024 Ariana OS Project
#
# Android.mk for arianad — privileged native daemon.
# Target: AOSP 6.0 (Marshmallow) build system.

LOCAL_PATH := $(call my-dir)

include $(CLEAR_VARS)

LOCAL_MODULE        := arianad
LOCAL_MODULE_CLASS  := EXECUTABLES
LOCAL_MODULE_TAGS   := optional
LOCAL_MODULE_PATH   := $(TARGET_OUT)/bin

LOCAL_SRC_FILES     := arianad.cpp

LOCAL_C_INCLUDES    := $(LOCAL_PATH)/include

LOCAL_CPPFLAGS      := \
    -std=c++11 \
    -Wall \
    -Wextra \
    -Werror \
    -fno-exceptions \
    -fno-rtti \
    -DANDROID

LOCAL_SHARED_LIBRARIES := \
    liblog \
    libcutils \
    libutils

# Required for struct input_event
LOCAL_C_INCLUDES += \
    bionic/libc/kernel/uapi \
    bionic/libc/kernel/uapi/asm-arm

LOCAL_INIT_RC := arianad.rc

include $(BUILD_EXECUTABLE)
