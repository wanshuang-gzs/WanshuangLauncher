package com.wanshuang.runtime

import android.content.Context
import java.io.File

/** 运行层目录约定：JRE 放内部存储（需要可执行权限），游戏数据放外部私有目录。 */
object RuntimePaths {
    fun root(context: Context): File =
        File(context.getExternalFilesDir(null) ?: context.filesDir, "wanshuang")

    fun runtimesDir(context: Context): File = File(context.filesDir, "runtimes")

    fun gameDir(context: Context): File = File(root(context), "minecraft").apply { mkdirs() }

    fun cacheDir(context: Context): File =
        File(context.cacheDir, "wsruntime").apply { mkdirs() }
}
