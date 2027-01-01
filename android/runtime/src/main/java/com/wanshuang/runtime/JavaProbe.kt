package com.wanshuang.runtime

import android.content.Context
import com.oracle.dalvik.VMLauncher
import net.kdt.pojavlaunch.Logger
import net.kdt.pojavlaunch.utils.JREUtils
import java.io.File

/** 最小 Java 探针：只启动 JVM 并打印版本，用于排查运行层问题。 */
object JavaProbe {
    fun run(context: Context, onLog: (String) -> Unit): Int {
        val app = context.applicationContext
        val jre = JreInstaller.ensure17(app, onLog)
        onLog("JRE: ${jre.absolutePath}")
        NativeEnv.setup(
            app, jre, RuntimePaths.gameDir(app), RuntimePaths.cacheDir(app),
            1280, 720
        )
        NativeEnv.loadJreLibraries(jre)

        val logFile = File(RuntimePaths.gameDir(app), "probe.log")
        if (!logFile.exists()) logFile.createNewFile()
        Logger.setLogListener { onLog("JVM: $it") }
        Logger.begin(logFile.absolutePath)
        JREUtils.chdir(RuntimePaths.gameDir(app).absolutePath)
        onLog("执行 java -version …")
        return VMLauncher.launchJVM(
            arrayOf("java", "-version", "-Djava.home=${jre.absolutePath}")
        )
    }
}
