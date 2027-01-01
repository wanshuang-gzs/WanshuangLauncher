package com.wanshuang.runtime

import org.lwjgl.glfw.CallbackBridge

/** 触摸/按键到 GLFW 输入的映射。 */
object InputSender {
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

    fun sendCursor(x: Float, y: Float) = runCatching { CallbackBridge.nativeSendCursorPos(x, y) }

    fun sendMouseButton(button: Int, pressed: Boolean) = runCatching {
        CallbackBridge.nativeSendMouseButton(button, if (pressed) 1 else 0, 0)
    }

    fun sendScroll(dx: Double, dy: Double) = runCatching {
        CallbackBridge.nativeSendScroll(dx, dy)
    }

    fun sendKey(androidKeyCode: Int, pressed: Boolean): Boolean {
        val glfwKey = keyMap[androidKeyCode] ?: return false
        sendGlfwKey(glfwKey, pressed)
        return true
    }

    /** 直接发送 GLFW 键码（虚拟按键用）。 */
    fun sendGlfwKey(glfwKey: Int, pressed: Boolean) = runCatching {
        CallbackBridge.nativeSendKey(glfwKey, 0, if (pressed) 1 else 0, 0)
    }

    fun sendChar(c: Char) = runCatching { CallbackBridge.nativeSendChar(c) }

    @JvmStatic
    fun sendScreenSize(w: Int, h: Int) {
        runCatching { CallbackBridge.nativeSendScreenSize(w, h) }
    }
}
