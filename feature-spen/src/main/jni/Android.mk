LOCAL_PATH := $(call my-dir)

include $(CLEAR_VARS)
LOCAL_MODULE := airmouse
LOCAL_SRC_FILES := mouse.c
LOCAL_CFLAGS := -Wall -Wextra -Werror
LOCAL_LDFLAGS := -Wl,-z,max-page-size=16384
include $(BUILD_SHARED_LIBRARY)
