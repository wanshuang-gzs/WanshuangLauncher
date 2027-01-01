package com.wanshuang.runtime

import android.content.Context
import android.os.Build
import android.system.Os
import org.apache.commons.compress.archivers.tar.TarArchiveEntry
import org.apache.commons.compress.archivers.tar.TarArchiveInputStream
import org.apache.commons.compress.compressors.xz.XZCompressorInputStream
import java.io.File
import java.io.FileOutputStream
import java.io.InputStream

/** 从 assets 解包内置 JRE（Android 版 OpenJDK）。内部存储才有可执行权限。 */
object JreInstaller {
    private const val JRE17 = "jre17"
    private const val JRE21 = "jre21"
    private const val VERSION_MARKER = "wanshuang_version"

    /** 17 及以上游戏使用 JRE17，8 使用内置 JRE8。 */
    @JvmStatic
    @JvmOverloads
    fun ensure(context: Context, major: Int, onLog: (String) -> Unit = {}): File {
        return when {
            major >= 21 -> ensure21(context, onLog)
            major >= 17 -> ensure17(context, onLog)
            else -> ensure8(context, onLog)
        }
    }

    fun ensure17(context: Context, onLog: (String) -> Unit): File =
        ensureBundle(context, "components/jre-new", JRE17, onLog)

    fun ensure21(context: Context, onLog: (String) -> Unit): File =
        ensureBundle(context, "components/jre-21", JRE21, onLog)

    fun ensure8(context: Context, onLog: (String) -> Unit): File =
        ensureBundle(context, "components/jre", "jre8", onLog)

    private fun ensureBundle(
        context: Context,
        assetDir: String,
        name: String,
        onLog: (String) -> Unit
    ): File {
        val target = File(RuntimePaths.runtimesDir(context), name)
        val version = readAssetText(context, "$assetDir/version").trim()
        val marker = File(target, VERSION_MARKER)
        if (marker.isFile && marker.readText() == version && File(target, "lib/server/libjvm.so").isFile) {
            return target
        }

        onLog("解包 Java 运行环境（$name）…")
        target.deleteRecursively()
        target.mkdirs()

        context.assets.open("$assetDir/universal.tar.xz").use { extractTarXz(it, target) }
        context.assets.open("$assetDir/bin-${abiName()}.tar.xz").use { extractTarXz(it, target) }

        val libDir = File(target, "lib")
        File(libDir, "libfreetype.so.6").takeIf { it.isFile }?.renameTo(File(libDir, "libfreetype.so"))
        copyNative(context, "libawt_xawt.so", libDir)
        makeExecutable(File(target, "lib/jspawnhelper"))

        marker.writeText(version)
        onLog("Java 运行环境已就绪")
        return target
    }

    private fun abiName(): String {
        val abi = if (Build.SUPPORTED_64_BIT_ABIS.isNotEmpty())
            Build.SUPPORTED_64_BIT_ABIS[0] else Build.SUPPORTED_ABIS[0]
        return when (abi) {
            "arm64-v8a" -> "arm64"
            "armeabi-v7a", "armeabi" -> "arm"
            "x86_64" -> "x86_64"
            else -> "x86"
        }
    }

    private fun extractTarXz(input: InputStream, dest: File) {
        TarArchiveInputStream(XZCompressorInputStream(input)).use { tar ->
            var entry: TarArchiveEntry? = tar.nextEntry as? TarArchiveEntry
            while (entry != null) {
                val out = File(dest, entry.name.removePrefix("./"))
                if (entry.isDirectory) {
                    out.mkdirs()
                } else if (entry.isSymbolicLink) {
                    out.parentFile?.mkdirs()
                    try {
                        out.delete()
                        Os.symlink(entry.linkName, out.absolutePath)
                    } catch (_: Throwable) {
                        // 个别设备不允许符号链接时，退化为复制
                        if (out.exists()) out.delete()
                    }
                } else if (entry.isLink) {
                    val src = File(dest, entry.linkName.removePrefix("./"))
                    out.parentFile?.mkdirs()
                    copyFile(src, out)
                } else {
                    out.parentFile?.mkdirs()
                    FileOutputStream(out).use { fos -> tar.copyTo(fos) }
                }
                entry = tar.nextEntry as? TarArchiveEntry
            }
        }
    }

    private fun copyFile(src: File, dst: File) {
        if (!src.isFile) return
        src.inputStream().use { input ->
            FileOutputStream(dst).use { output -> input.copyTo(output) }
        }
    }

    private fun copyNative(context: Context, name: String, destDir: File) {
        val src = File(context.applicationInfo.nativeLibraryDir, name)
        if (!src.isFile) return
        copyFile(src, File(destDir, name))
    }

    private fun makeExecutable(file: File) {
        if (!file.isFile) return
        try {
            Os.chmod(file.absolutePath, 0b111_101_101)
        } catch (_: Throwable) {
        }
    }

    private fun readAssetText(context: Context, path: String): String =
        context.assets.open(path).use { String(it.readBytes()) }
}
