package com.wanshuang.runtime

import android.util.Log
import org.lwjgl.glfw.CallbackBridge

/** 触摸/按键到 GLFW 输入的映射。 */
object InputSender {
    private const val TAG = "wanshuang"

    // Android KeyEvent.keyCode -> GLFW key
    private val keyMap = mapOf(
        19 to 265, // UP
        20 to 264, // DOWN
        21 to 263, // LEFT
        22 to 262, // RIGHT
        29 to 65,  // A
        30 to 66,  // B
        31 to 67,  // C
        32 to 68,  // D
        33 to 69,  // E
        34 to 70,  // F
        35 to 71,  // G
        36 to 72,  // H
        37 to 73,  // I
        38 to 74,  // J
        39 to 75,  // K
        40 to 76,  // L
        41 to 77,  // M
        42 to 78,  // N
        43 to 79,  // O
        44 to 80,  // P
        45 to 81,  // Q
        46 to 82,  // R
        47 to 83,  // S
        48 to 84,  // T
        49 to 85,  // U
        50 to 86,  // V
        51 to 87,  // W
        52 to 88,  // X
        53 to 89,  // Y
        54 to 90,  // Z
        62 to 32,  // SPACE
        59 to 340, // SHIFT_LEFT
        60 to 344, // SHIFT_RIGHT
        57 to 342, // ALT_LEFT
        58 to 343, // ALT_RIGHT
        113 to 341, // CTRL_LEFT
        114 to 345, // CTRL_RIGHT
        4 to 256,  // ESC/BACK
        66 to 257   // ENTER
    )

    @Volatile private var bridgeLoaded = false
    @Volatile private var screenW = 0
    @Volatile private var screenH = 0
    /** 画面（SurfaceView 视图）尺寸，触控坐标以它为单位。 */
    @Volatile private var surfaceW = 0
    @Volatile private var surfaceH = 0
    private var loadFailureLogged = false

    /**
     * 加载输入桥的 native 实现（libpojavexec.so）。
     *
     * CallbackBridge 的 native 方法全靠这个库注册：没加载时调用会抛 UnsatisfiedLinkError。
     * 以前它是在 JVM 服务启动时才加载的，而 onStart / surfaceChanged 更早就调用了
     * nativeSetWindowAttrib / nativeSendScreenSize，异常又被 try/catch 静默吞掉，
     * 结果游戏窗口尺寸一直停在默认值，鼠标坐标按错误的宽高换算，菜单按钮点不中。
     * 所以必须在任何输入调用之前先加载，并且尺寸要在游戏窗口建好后再补发。
     */
    @JvmStatic
    @Synchronized
    fun ensureBridgeLoaded(): Boolean {
        if (bridgeLoaded) return true
        return try {
            System.loadLibrary("pojavexec")
            bridgeLoaded = true
            true
        } catch (t: Throwable) {
            if (!loadFailureLogged) {
                loadFailureLogged = true
                Log.w(TAG, "加载 pojavexec 失败: $t")
            }
            false
        }
    }

    @JvmStatic
    fun sendCursor(x: Float, y: Float) {
        if (!ensureBridgeLoaded()) return
        runCatching { CallbackBridge.nativeSendCursorPos(mapX(x), mapY(y)) }
    }

    /**
     * 游戏窗口分辨率按百分比缩放后，游戏侧坐标空间（screenW×screenH）比 SurfaceView 视图小；
     * 触摸/光标位置要按比例折算到游戏坐标，否则点击会错位。
     */
    private fun mapX(x: Float): Float {
        val g = screenW
        val s = surfaceW
        return if (g > 0 && s > 0 && g != s) x * g / s else x
    }

    private fun mapY(y: Float): Float {
        val g = screenH
        val s = surfaceH
        return if (g > 0 && s > 0 && g != s) y * g / s else y
    }

    /** SurfaceView 视图尺寸（触控坐标基准）；分辨率缩放时游戏坐标按它折算。 */
    @JvmStatic
    fun setSurfaceSize(w: Int, h: Int) {
        if (w > 0 && h > 0) {
            surfaceW = w
            surfaceH = h
        }
    }

    /** 当前上报给游戏窗口的尺寸；没上报过时返回 0。 */
    @JvmStatic
    fun gameWidth(): Int = screenW

    @JvmStatic
    fun gameHeight(): Int = screenH

    @JvmStatic
    fun sendMouseButton(button: Int, pressed: Boolean) {
        if (!ensureBridgeLoaded()) return
        runCatching { CallbackBridge.nativeSendMouseButton(button, if (pressed) 1 else 0, 0) }
    }

    @JvmStatic
    fun sendScroll(dx: Double, dy: Double) {
        if (!ensureBridgeLoaded()) return
        runCatching { CallbackBridge.nativeSendScroll(dx, dy) }
    }

    @JvmStatic
    fun sendKey(androidKeyCode: Int, pressed: Boolean): Boolean {
        val glfwKey = keyMap[androidKeyCode] ?: return false
        sendGlfwKey(glfwKey, pressed)
        return true
    }

    /** 直接发送 GLFW 键码（虚拟按键用）。 */
    @JvmStatic
    fun sendGlfwKey(glfwKey: Int, pressed: Boolean) {
        if (!ensureBridgeLoaded()) return
        runCatching { CallbackBridge.nativeSendKey(glfwKey, 0, if (pressed) 1 else 0, 0) }
    }

    @JvmStatic
    fun sendChar(c: Char) {
        if (!ensureBridgeLoaded()) return
        runCatching { CallbackBridge.nativeSendChar(c) }
    }

    /** 上报屏幕尺寸。native 只记录尺寸并置标志，游戏在下一次 glfwPollEvents 时才会推给窗口。 */
    @JvmStatic
    fun sendScreenSize(w: Int, h: Int) {
        if (w <= 0 || h <= 0) return
        screenW = w
        screenH = h
        if (!ensureBridgeLoaded()) return
        try {
            CallbackBridge.nativeSendScreenSize(w, h)
        } catch (t: Throwable) {
            Log.w(TAG, "nativeSendScreenSize($w, $h) 失败: $t")
        }
    }

    /**
     * 补发最近一次的屏幕尺寸。
     * 游戏窗口是在 JVM 起来之后才创建的，早先那次上报很可能早于窗口创建，
     * 这里补发保证窗口建好后的第一次事件轮询就能拿到真实尺寸。
     */
    @JvmStatic
    fun resendScreenSize() {
        val w = screenW
        val h = screenH
        if (w > 0 && h > 0) sendScreenSize(w, h)
    }
}
