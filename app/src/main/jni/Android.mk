LOCAL_PATH := $(call my-dir)

include $(CLEAR_VARS)
LOCAL_MODULE := adb_shim
LOCAL_SRC_FILES := adb_shim.c
LOCAL_CFLAGS := -Wall -Wextra -O2
include $(BUILD_EXECUTABLE)
