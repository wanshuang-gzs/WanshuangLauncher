package com.wanshuang.runtime

import android.content.Context
import android.view.Surface
import com.oracle.dalvik.VMLauncher
import net.kdt.pojavlaunch.Logger
import net.kdt.pojavlaunch.utils.JREUtils
import java.io.File

/** 一次游戏启动所需的全部信息，由 core 模块组装。 */
data class LaunchRequest(
    val versionName: String,
    val mainClass: String,
    val classpath: List<File>,
    val jvmArgs: List<String>,
    val gameArgs: List<String>,
    val gameDir: File,
    val assetsDir: File,
    val javaMajor: Int = 17,
    val memoryMb: Int = 1024,
    val width: Int,
    val height: Int,
    val renderer: String = "gl4es"
)

object GameLauncher {
    @Volatile
    var running: Boolean = false
        private set

    /**
     * Surface 被系统销毁后重建（例如切到启动器再切回游戏）时，把新的 Surface 重新绑定到 native 层。
     * 不重新绑定会导致画面与触摸输入失效。
     */
    @JvmStatic
    fun isRunning(): Boolean = running

    @JvmStatic
    fun rebindSurface(surface: Surface) {
        if (!running) return
        runCatching { JREUtils.setupBridgeWindow(surface) }
    }

    /**
     * 在独立线程中启动 JVM（阻塞直到游戏退出）。
     * @param surface 已就绪的渲染 Surface（必须先绑定）。
     */
    @JvmStatic
    fun start(
        context: Context,
        request: LaunchRequest,
        surface: Surface,
        onLog: java.util.function.Consumer<String>,
        onExit: java.util.function.IntConsumer
    ) {
        start(context, request, surface, { onLog.accept(it) }, { onExit.accept(it) })
    }

    @JvmStatic
    fun start(
        context: Context,
        request: LaunchRequest,
        surface: Surface,
        onLog: (String) -> Unit,
        onExit: (Int) -> Unit
    ) {
        if (running) {
            onLog("已有游戏在运行")
            return
        }
        running = true

        Thread({
            var exitCode = -1
            try {
                val jreHome = JreInstaller.ensure(context.applicationContext, request.javaMajor, onLog)
                val r = request.renderer.lowercase()
                val useLtw = r == "nggl4es" || r == "krypton" || r == "ltw"
                val useMg = r == "mobileglues" &&
                    File(context.applicationInfo.nativeLibraryDir, "libmobileglues.so").isFile
                val rendererId = when {
                    useLtw -> "opengles3_ltw"
                    useMg -> "opengles3_mobileglues"
                    else -> NativeEnv.RENDERER_GL4ES
                }
                val glLib = when {
                    useLtw -> "libltw.so"
                    useMg -> "libmobileglues.so"
                    else -> "libgl4es_114.so"
                }
                onLog("渲染器: " + request.renderer + " → " + glLib)
                onLog("配置 JVM 环境变量…")
                NativeEnv.setup(
                    context.applicationContext, jreHome, request.gameDir,
                    RuntimePaths.cacheDir(context), request.width, request.height,
                    rendererId
                )
                onLog("加载 JRE 动态库…")
                NativeEnv.loadJreLibraries(jreHome)

                val logFile = File(request.gameDir, "latestlog.txt")
                logFile.parentFile?.mkdirs()
                if (!logFile.exists()) logFile.createNewFile()
                Logger.setLogListener { text -> onLog(text) }
                Logger.begin(logFile.absolutePath)

                onLog("初始化退出钩子…")
                JREUtils.setupExitMethod(context.applicationContext)
                onLog("绑定渲染 Surface…")
                JREUtils.setupBridgeWindow(surface)
                JREUtils.chdir(request.gameDir.absolutePath)

                val classpath = (request.classpath + File(request.gameDir, "lwjgl3/lwjgl-glfw-classes.jar"))
                    .filter { it.isFile }
                    .joinToString(":") { it.absolutePath }

                val args = ArrayList<String>()
                args += "java"
                args += "-Xms${request.memoryMb}M"
                args += "-Xmx${request.memoryMb}M"
                args += "-XX:ActiveProcessorCount=${Runtime.getRuntime().availableProcessors()}"
                args += "-Djava.home=${jreHome.absolutePath}"
                args += "-Djava.io.tmpdir=${RuntimePaths.cacheDir(context).absolutePath}"
                args += "-Djava.library.path=${NativeEnv.nativeLibDir}"
                args += "-Duser.home=${request.gameDir.absolutePath}"
                args += "-Duser.timezone=${java.util.TimeZone.getDefault().id}"
                args += "-Dos.name=Linux"
                args += "-Dos.arch=${deviceArch()}"
                args += "-Dos.version=Android-${android.os.Build.VERSION.RELEASE}"
                args += "-Dorg.lwjgl.opengl.libname=$glLib"
                args += "-Dorg.lwjgl.freetype.libname=${NativeEnv.nativeLibDir}/libfreetype.so"
                args += "-Dwsl.fps.file=${File(request.gameDir, "wsl_stats.bin").absolutePath}"
                args += "-Dorg.lwjgl.vulkan.libname=libvulkan.so"
                args += "-Dglfwstub.windowWidth=${request.width}"
                args += "-Dglfwstub.windowHeight=${request.height}"
                args += "-Dglfwstub.initEgl=false"
                args += "-Dlog4j2.formatMsgNoLookups=true"
                args += "-Djdk.lang.Process.launchMechanism=FORK"
                args += "-Dminecraft.launcher.brand=wanshuang"
                args += "-Dminecraft.launcher.version=3.0.0"
                args += "-Dfml.earlyprogresswindow=false"
                args += "-Dloader.disable_forked_guis=true"
                args += "-Djna.boot.library.path=${NativeEnv.nativeLibDir}"
                args += request.jvmArgs
                args += "-cp"
                args += classpath
                args += request.mainClass
                args += request.gameArgs

                onLog("启动 JVM：${request.mainClass}")
                exitCode = VMLauncher.launchJVM(args.toTypedArray())
            } catch (t: Throwable) {
                onLog("启动失败：${android.util.Log.getStackTraceString(t)}")
            } finally {
                running = false
                onExit(exitCode)
            }
        }, "JVM-Main").start()
    }

    private fun deviceArch(): String {
        val abi = if (android.os.Build.SUPPORTED_64_BIT_ABIS.isNotEmpty())
            android.os.Build.SUPPORTED_64_BIT_ABIS[0] else android.os.Build.SUPPORTED_ABIS[0]
        return when (abi) {
            "arm64-v8a" -> "aarch64"
            "armeabi-v7a" -> "arm"
            "x86_64" -> "x86_64"
            else -> "x86"
        }
    }
}
