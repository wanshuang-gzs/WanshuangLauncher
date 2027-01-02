package com.wanshuang.runtime

import android.content.Context
import android.os.Build
import android.system.Os
import net.kdt.pojavlaunch.utils.JREUtils
import java.io.File

/**
 * 为 JVM 准备 native 环境变量与库搜索路径。
 * 取值参考开源运行层（PojavLauncher）的 Android 适配约定。
 */
object NativeEnv {
    const val RENDERER_GL4ES = "opengles3"

    var nativeLibDir: String = ""
        private set

    var jvmLibraryPath: String = ""
        private set

    @JvmStatic
    @JvmOverloads
    fun setup(
        context: Context,
        jreHome: File,
        gameDir: File,
        cacheDir: File,
        width: Int,
        height: Int,
        renderer: String = RENDERER_GL4ES
    ) {
        nativeLibDir = context.applicationInfo.nativeLibraryDir
        val lib64 = Build.SUPPORTED_64_BIT_ABIS.isNotEmpty()
        val libName = if (lib64) "lib64" else "lib"
        val libPath = "$jreHome/lib"

        val ldLibraryPath = buildString {
            append("$libPath/jli:$libPath:")
            append("/system/$libName:/vendor/$libName:/vendor/$libName/hw:")
            append(nativeLibDir)
        }

        setenv("POJAV_NATIVEDIR", nativeLibDir)
        setenv("JAVA_HOME", jreHome.absolutePath)
        setenv("HOME", gameDir.absolutePath)
        setenv("TMPDIR", cacheDir.absolutePath)
        setenv("PATH", "${jreHome.absolutePath}/bin:" + (Os.getenv("PATH") ?: "/system/bin"))

        // GL4ES 适配参数
        setenv("LIBGL_MIPMAP", "3")
        setenv("LIBGL_NOERROR", "1")
        setenv("LIBGL_NOINTOVLHACK", "1")
        setenv("LIBGL_NORMALIZE", "1")
        setenv("LIBGL_ES", "3")
        setenv("FORCE_VSYNC", "false")
        setenv("POJAV_RENDERER", renderer)
        when (renderer) {
            "opengles3_ltw" -> {
                // LTW 包装系统 EGL，由 pojavexec 按 POJAVEXEC_EGL 选择 EGL 提供者
                setenv("POJAVEXEC_EGL", "libltw.so")
                setenv("LIBGL_ES", "3")
            }
            "opengles3_mobileglues" -> {
                // MobileGlues 自带 EGL + GL 入口（导出 egl*/gl*），同样由 pojavexec 按 POJAVEXEC_EGL 加载
                setenv("POJAVEXEC_EGL", "libmobileglues.so")
            }
        }
        setenv("MESA_GLSL_CACHE_DIR", cacheDir.absolutePath)
        setenv("force_glsl_extensions_warn", "true")
        setenv("allow_higher_compat_version", "true")
        setenv("allow_glsl_extension_directive_midshader", "true")
        setenv("MESA_LOADER_DRIVER_OVERRIDE", "zink")
        setenv("VTEST_SOCKET_NAME", File(cacheDir, ".virgl_test").absolutePath)

        setenv("AWTSTUB_WIDTH", width.toString())
        setenv("AWTSTUB_HEIGHT", height.toString())
        setenv("LD_LIBRARY_PATH", ldLibraryPath)

        jvmLibraryPath = "$libPath/server"
        JREUtils.setLdLibraryPath("$jvmLibraryPath:$ldLibraryPath")
    }

    /** 预加载 JRE 内的关键库，避免 JVM 启动时找不到依赖。 */
    fun loadJreLibraries(jreHome: File) {
        val libPath = "$jreHome/lib"
        JREUtils.dlopen("$libPath/libjli.so")
        if (!JREUtils.dlopen("$libPath/server/libjvm.so")) {
            JREUtils.dlopen("$libPath/client/libjvm.so")
        }
        // 调试：排查 scudo 指针标签截断，先只加载最少的库
        for (name in listOf("libjava.so", "libnet.so", "libnio.so", "libzip.so")) {
            JREUtils.dlopen("$libPath/$name")
        }
        JREUtils.dlopen("$nativeLibDir/libopenal.so")
    }

    private fun setenv(key: String, value: String) {
        try {
            Os.setenv(key, value, true)
        } catch (_: Throwable) {
        }
    }
}
