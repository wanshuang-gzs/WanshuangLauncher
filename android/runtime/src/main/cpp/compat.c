#include <jni.h>
#include <malloc.h>
#include <stddef.h>
#include <android/log.h>

#define LOG_TAG "WanshuangCompat"
#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, LOG_TAG, __VA_ARGS__)

// bionic 的 mallopt 选项：设置堆指针标签等级（0 = 关闭）。
// 老版本原生库（JLI/JVM 等）在 Android 14+ 的带标签堆上可能截断指针标签并触发 scudo 终止。
#ifndef M_BIONIC_SET_HEAP_TAGGING_LEVEL
#define M_BIONIC_SET_HEAP_TAGGING_LEVEL -8
#endif

JNIEXPORT void JNICALL
Java_com_wanshuang_runtime_NativeCompat_disableHeapTagging(JNIEnv* env, jclass clazz) {
    int result = mallopt(M_BIONIC_SET_HEAP_TAGGING_LEVEL, 0);
    LOGI("disableHeapTagging mallopt result=%d", result);
}
