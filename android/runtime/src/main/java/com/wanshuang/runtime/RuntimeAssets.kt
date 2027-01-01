package com.wanshuang.runtime

import android.content.Context
import java.io.File

/** 把运行层自带的 LWJGL 类库复制到游戏目录（加入游戏 classpath）。 */
object RuntimeAssets {
    @JvmStatic
    fun ensureLwjgl(context: Context, gameDir: File): File {
        val dir = File(gameDir, "lwjgl3").apply { mkdirs() }
        val dest = File(dir, "lwjgl-glfw-classes.jar")
        if (!dest.isFile || dest.length() == 0L) {
            context.assets.open("components/lwjgl3/lwjgl-glfw-classes.jar").use { input ->
                dest.outputStream().use { output -> input.copyTo(output) }
            }
        }
        return dest
    }
}
