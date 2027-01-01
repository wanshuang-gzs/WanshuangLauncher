package com.wanshuang.runtime

/** 针对 Android 14+ 带标签堆的兼容处理。 */
object NativeCompat {
    init {
        System.loadLibrary("wanshuang_compat")
    }

    /** 关闭进程的堆指针标签，避免旧版原生运行层因标签截断被 scudo 终止。 */
    @JvmStatic
    external fun disableHeapTagging()
}
