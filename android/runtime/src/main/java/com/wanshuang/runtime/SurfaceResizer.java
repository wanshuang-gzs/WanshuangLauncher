package com.wanshuang.runtime;

import android.view.Surface;

/**
 * 修改 SurfaceView 底层缓冲区的渲染分辨率（宽高单位为像素）。
 * 实现在 libwslcore.so：ANativeWindow_fromSurface + ANativeWindow_setBuffersGeometry，
 * SurfaceFlinger 会把较小的缓冲区拉伸铺满整个 SurfaceView，从而按百分比降低渲染分辨率。
 */
public final class SurfaceResizer {
    static {
        try {
            System.loadLibrary("wslcore");
        } catch (Throwable ignored) {}
    }

    private SurfaceResizer() {}

    /** 成功返回 0；失败返回负数。 */
    public static native int setGeometry(Surface surface, int width, int height);
}
