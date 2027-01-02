package com.wanshuang.runtime

import android.content.Context
import java.io.File

/** 把运行层自带的 LWJGL 类库复制到游戏目录（加入游戏 classpath）。 */
object RuntimeAssets {
    /** 资源里 lwjgl-glfw-classes.jar 的版本标记（带 FPS 统计钩子）；变了就覆盖游戏目录里的旧副本。 */
    private const val HOOK_VERSION = "fps-hook-3"

    @JvmStatic
    fun ensureLwjgl(context: Context, gameDir: File): File {
        val dir = File(gameDir, "lwjgl3").apply { mkdirs() }
        val dest = File(dir, "lwjgl-glfw-classes.jar")
        val marker = File(dir, ".wsl_hook_version")
        val markerOk = marker.isFile && marker.readText().trim() == HOOK_VERSION
        if (!dest.isFile || dest.length() == 0L || !markerOk) {
            context.assets.open("components/lwjgl3/lwjgl-glfw-classes.jar").use { input ->
                dest.outputStream().use { output -> input.copyTo(output) }
            }
            marker.writeText(HOOK_VERSION)
        }
        return dest
    }
}
