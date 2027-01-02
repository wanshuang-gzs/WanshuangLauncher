package com.wanshuang.runtime

import android.annotation.SuppressLint
import android.content.Context
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.AttributeSet
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.ViewConfiguration
import android.view.ViewGroup
import android.widget.FrameLayout
import org.lwjgl.glfw.CallbackBridge

/**
 * 游戏画面容器，统一处理所有触摸：
 * - 命中虚拟按键的手指 → 按键（可多指同时按）
 * - 其余手指 → 视角/光标（菜单模式：直接定位光标；游戏内：相对位移转视角）
 * 这样按着 W 的同时另一根手指也能转视角。
 * 同时支持外接手柄（左摇杆移动、右摇杆视角、按键映射）与三指轻点唤出中控。
 */
class GameContainerView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null
) : FrameLayout(context, attrs) {

    val surfaceView = GameSurfaceView(context)
    val controls = VirtualControlsView(context)

    private val handler = Handler(Looper.getMainLooper())
    private val runtimePrefs = context.getSharedPreferences("wsl_runtime_settings", Context.MODE_PRIVATE)
    private val buttonPointers = HashMap<Int, Int>()
    /** 手指移动超过这个距离才算拖动，否则抬起时仍按一次点击处理。 */
    private val touchSlop = ViewConfiguration.get(context).scaledTouchSlop.toFloat()

    /** 鼠标控制方式：relative（游戏内相对滑动转视角）或 absolute（手指位置直接定位光标）。 */
    var mouseMode: String = runtimePrefs.getString("mouse_mode", "relative") ?: "relative"
        private set

    /** 虚拟鼠标灵敏度倍数（相对滑动模式下生效）。 */
    var mouseSensitivity: Float = runtimePrefs.getFloat("mouse_sensitivity", 1f).coerceIn(0.2f, 3f)
        set(value) {
            val v = value.coerceIn(0.2f, 3f)
            if (field == v) return
            field = v
            runtimePrefs.edit().putFloat("mouse_sensitivity", v).apply()
        }

    fun applyMouseMode(mode: String) {
        mouseMode = if (mode == "absolute") "absolute" else "relative"
    }

    // ── 外接手柄 ──

    var gamepadEnabled: Boolean = runtimePrefs.getBoolean("gamepad_enabled", false)
        private set
    private var gamepadDeadzone: Float = runtimePrefs.getInt("gamepad_deadzone", 15) / 100f
    private var gamepadLookSens: Float = runtimePrefs.getInt("gamepad_sensitivity", 100) / 100f
    private val padPressed = HashSet<Int>()
    private val padAxisKeys = HashSet<Int>()
    private var padMouseLeft = false
    private var padMouseRight = false
    private var padTriggerLeft = false
    private var padTriggerRight = false
    private var padLastMoveTime = 0L

    /** 三指轻点唤出中控（中控按钮隐藏时使用）。 */
    var threeFingerTapEnabled: Boolean = false
    var onThreeFingerTap: (() -> Unit)? = null
    private var threeIds: IntArray? = null
    private var threeXs = FloatArray(3)
    private var threeYs = FloatArray(3)
    private var threeCandidate = false

    fun configureGamepad(enabled: Boolean, deadzonePercent: Int, lookSensitivityPercent: Int) {
        val was = gamepadEnabled
        gamepadEnabled = enabled
        gamepadDeadzone = deadzonePercent.coerceIn(5, 40) / 100f
        gamepadLookSens = lookSensitivityPercent.coerceIn(50, 300) / 100f
        if (was != enabled) releaseGamepad()
    }

    fun configureMouseSensitivity(percent: Int) {
        mouseSensitivity = percent.coerceIn(20, 300) / 100f
    }

    /** 手柄按键 → GLFW 键码（>0）或鼠标键（-1 左键 / -2 右键）。 */
    private fun padActionOf(keyCode: Int): Int = when (keyCode) {
        KeyEvent.KEYCODE_BUTTON_A -> 32          // 跳跃（空格）
        KeyEvent.KEYCODE_BUTTON_B -> 340         // 潜行（Shift）
        KeyEvent.KEYCODE_BUTTON_X -> ACTION_LMB // 攻击
        KeyEvent.KEYCODE_BUTTON_Y -> ACTION_RMB // 使用
        KeyEvent.KEYCODE_BUTTON_L1 -> 81         // Q 丢弃
        KeyEvent.KEYCODE_BUTTON_R1 -> 69         // E 背包
        KeyEvent.KEYCODE_BUTTON_L2 -> ACTION_RMB
        KeyEvent.KEYCODE_BUTTON_R2 -> ACTION_LMB
        KeyEvent.KEYCODE_BUTTON_START -> 256     // Esc 菜单
        KeyEvent.KEYCODE_BUTTON_SELECT -> 84     // T 聊天
        KeyEvent.KEYCODE_DPAD_UP -> 265
        KeyEvent.KEYCODE_DPAD_DOWN -> 264
        KeyEvent.KEYCODE_DPAD_LEFT -> 263
        KeyEvent.KEYCODE_DPAD_RIGHT -> 262
        else -> 0
    }

    private fun pressPadAction(action: Int, down: Boolean) {
        when {
            action == ACTION_LMB -> if (padMouseLeft != down) {
                padMouseLeft = down
                InputSender.sendMouseButton(0, down)
            }
            action == ACTION_RMB -> if (padMouseRight != down) {
                padMouseRight = down
                InputSender.sendMouseButton(1, down)
            }
            action > 0 -> {
                if (down) {
                    if (padPressed.add(action)) InputSender.sendGlfwKey(action, true)
                } else if (padPressed.remove(action)) {
                    InputSender.sendGlfwKey(action, false)
                }
            }
        }
    }

    /** 由 Activity 的 dispatchKeyEvent 转发；返回 true 表示已消费。 */
    fun handleGamepadKeyEvent(event: KeyEvent): Boolean {
        if (!gamepadEnabled || controls.editMode) return false
        val source = event.source
        val fromPad = (source and android.view.InputDevice.SOURCE_GAMEPAD) != 0 ||
                (source and android.view.InputDevice.SOURCE_JOYSTICK) != 0
        if (!fromPad) return false
        val action = padActionOf(event.keyCode)
        if (action == 0) return false
        when (event.action) {
            KeyEvent.ACTION_DOWN -> {
                if (event.repeatCount == 0) {
                    pressPadAction(action, true)
                    if (action == 84) controls.onGlfwKeyDown?.invoke(84)
                }
            }
            KeyEvent.ACTION_UP -> pressPadAction(action, false)
        }
        return true
    }

    private fun stickKeys(wanted: Set<Int>) {
        for (k in padAxisKeys) if (k !in wanted) InputSender.sendGlfwKey(k, false)
        for (k in wanted) if (k !in padAxisKeys) InputSender.sendGlfwKey(k, true)
        padAxisKeys.clear()
        padAxisKeys.addAll(wanted)
    }

    private fun setTrigger(left: Boolean, on: Boolean) {
        if (left) {
            if (padTriggerLeft == on) return
            padTriggerLeft = on
            pressPadAction(ACTION_RMB, on)
        } else {
            if (padTriggerRight == on) return
            padTriggerRight = on
            pressPadAction(ACTION_LMB, on)
        }
    }

    /** 由 Activity 的 dispatchGenericMotionEvent 转发；返回 true 表示已消费。 */
    fun handleGamepadMotionEvent(event: MotionEvent): Boolean {
        if (!gamepadEnabled || controls.editMode) return false
        if (event.actionMasked != MotionEvent.ACTION_MOVE) return false
        val source = event.source
        if ((source and android.view.InputDevice.SOURCE_JOYSTICK) == 0) return false

        val lx = event.getAxisValue(MotionEvent.AXIS_X)
        val ly = event.getAxisValue(MotionEvent.AXIS_Y)
        val rx = event.getAxisValue(MotionEvent.AXIS_Z)
        val ry = event.getAxisValue(MotionEvent.AXIS_RZ)
        val hx = event.getAxisValue(MotionEvent.AXIS_HAT_X)
        val hy = event.getAxisValue(MotionEvent.AXIS_HAT_Y)
        val lt = maxOf(event.getAxisValue(MotionEvent.AXIS_LTRIGGER),
                event.getAxisValue(MotionEvent.AXIS_BRAKE))
        val rt = maxOf(event.getAxisValue(MotionEvent.AXIS_RTRIGGER),
                event.getAxisValue(MotionEvent.AXIS_GAS))

        // 左摇杆 → W/A/S/D
        val wanted = HashSet<Int>()
        val len = kotlin.math.hypot(lx.toDouble(), ly.toDouble()).toFloat()
        if (len > gamepadDeadzone) {
            val ux = lx / len
            val uy = ly / len
            if (uy < -0.4f) wanted.add(87)
            if (uy > 0.4f) wanted.add(83)
            if (ux < -0.4f) wanted.add(65)
            if (ux > 0.4f) wanted.add(68)
        }
        // 十字键（以轴形式上报的手柄）
        if (hy < -0.5f) wanted.add(265)
        if (hy > 0.5f) wanted.add(264)
        if (hx < -0.5f) wanted.add(263)
        if (hx > 0.5f) wanted.add(262)
        stickKeys(wanted)

        // 扳机 → 攻击 / 使用
        setTrigger(true, lt > 0.5f)
        setTrigger(false, rt > 0.5f)

        // 右摇杆 → 移动虚拟鼠标（视角 / 菜单光标）
        val rlen = kotlin.math.hypot(rx.toDouble(), ry.toDouble()).toFloat()
        if (rlen > gamepadDeadzone && width > 0 && height > 0) {
            val now = SystemClock.uptimeMillis()
            if (padLastMoveTime == 0L) padLastMoveTime = now - 16
            val dt = ((now - padLastMoveTime).coerceIn(4L, 64L)) / 1000f
            padLastMoveTime = now
            val speed = width * 1.15f * gamepadLookSens * dt
            cursorX = (cursorX + rx * speed).coerceIn(0f, width.toFloat())
            cursorY = (cursorY + ry * speed).coerceIn(0f, height.toFloat())
            controls.moveCursor(cursorX, cursorY)
            InputSender.sendCursor(cursorX, cursorY)
        } else if (rlen <= gamepadDeadzone) {
            padLastMoveTime = 0L
        }
        return true
    }

    private fun releaseGamepad() {
        padPressed.toList().forEach { InputSender.sendGlfwKey(it, false) }
        padPressed.clear()
        padAxisKeys.toList().forEach { InputSender.sendGlfwKey(it, false) }
        padAxisKeys.clear()
        if (padMouseLeft) { padMouseLeft = false; InputSender.sendMouseButton(0, false) }
        if (padMouseRight) { padMouseRight = false; InputSender.sendMouseButton(1, false) }
        padTriggerLeft = false
        padTriggerRight = false
        padLastMoveTime = 0L
    }

    /** 安全区内缩（挖孔 / 系统栏）：虚拟按键与摇杆避开这些区域。 */
    fun setSafeInsets(left: Int, top: Int, right: Int, bottom: Int) {
        controls.setSafeInsets(left, top, right, bottom)
    }

    /** 正在拖动摇杆的手指。 */
    private var joystickPointer = -1
    private val joyKeys = HashSet<Int>()

    private var lookPointer = -1
    private var lastX = 0f
    private var lastY = 0f
    private var downX = 0f
    private var downY = 0f
    private var moved = false
    private var leftHeld = false
    private var cursorInitialized = false
    private var cursorX = 0f
    private var cursorY = 0f
    private var grabbing = false
    private var editPointer = -1
    private var editIndex = -1
    private var editOffsetX = 0f
    private var editOffsetY = 0f

    private val holdRunnable = Runnable {
        if (!moved) {
            leftHeld = true
            InputSender.sendMouseButton(0, true)
        }
    }

    init {
        addView(
            surfaceView,
            LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
        )
        addView(
            controls,
            LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
        )
        isClickable = true
        CallbackBridge.grabListener = object : CallbackBridge.GrabListener {
            override fun onGrabState(g: Boolean) {
                post {
                    grabbing = g
                    controls.cursorVisible = !g
                    if (g) {
                        // 进入游戏视角模式：光标回到中心作为基准
                        cursorX = width / 2f
                        cursorY = height / 2f
                        InputSender.sendCursor(cursorX, cursorY)
                    }
                }
            }
        }
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        if (!cursorInitialized) {
            cursorX = w / 2f
            cursorY = h / 2f
            cursorInitialized = true
            controls.moveCursor(cursorX, cursorY)
        }
    }

    private fun releaseButton(pointerId: Int) {
        buttonPointers.remove(pointerId)?.let { controls.setPressed(it, false) }
    }

    private fun releaseLook() {
        handler.removeCallbacks(holdRunnable)
        if (leftHeld) {
            leftHeld = false
            InputSender.sendMouseButton(0, false)
        }
        lookPointer = -1
    }

    /** 切到后台或 Surface 重建时释放全部输入，避免回到游戏后按键卡住。 */
    fun releaseInputs() {
        handler.removeCallbacks(holdRunnable)
        buttonPointers.keys.toList().forEach { releaseButton(it) }
        releaseLook()
        releaseJoystick()
        releaseGamepad()
        moved = true
    }

    private fun releaseJoystick() {
        joyKeys.toList().forEach { InputSender.sendGlfwKey(it, false) }
        joyKeys.clear()
        joystickPointer = -1
        controls.resetJoystickKnob()
        controls.setJoystickState(false, false, false, false, false)
    }

    /** 按摇杆偏移换算 W/A/S/D 按键状态（数字方向，兼容所有版本）。 */
    private fun updateJoystick(x: Float, y: Float) {
        val dx = x - controls.joyCenterX
        val dy = y - controls.joyCenterY
        controls.setJoystickKnob(dx, dy)
        val len = kotlin.math.hypot(dx.toDouble(), dy.toDouble()).toFloat()
        val dead = controls.joyRadius * 0.30f
        val pressed = HashSet<Int>()
        if (len > dead) {
            val ux = dx / len
            val uy = dy / len
            if (uy < -0.38f) pressed.add(87) // W
            if (uy > 0.38f) pressed.add(83)  // S
            if (ux < -0.38f) pressed.add(65) // A
            if (ux > 0.38f) pressed.add(68)  // D
        }
        for (k in joyKeys) if (k !in pressed) InputSender.sendGlfwKey(k, false)
        for (k in pressed) if (k !in joyKeys) InputSender.sendGlfwKey(k, true)
        joyKeys.clear()
        joyKeys.addAll(pressed)
        controls.setJoystickState(true, 87 in pressed, 68 in pressed, 83 in pressed, 65 in pressed)
    }

    /** 开启后只处理按键拖动，不再向游戏发送按键/视角。 */
    fun setEditMode(enabled: Boolean) {
        if (enabled) releaseInputs()
        controls.editMode = enabled
        editPointer = -1
        editIndex = -1
        controls.setSelected(-1)
    }

    // ── 三指轻点唤出中控 ──

    private fun trackThreeFinger(ev: MotionEvent) {
        if (!threeFingerTapEnabled) {
            threeCandidate = false
            return
        }
        when (ev.actionMasked) {
            MotionEvent.ACTION_POINTER_DOWN -> {
                if (ev.pointerCount == 3) {
                    val ids = IntArray(3)
                    for (i in 0 until 3) {
                        ids[i] = ev.getPointerId(i)
                        threeXs[i] = ev.getX(i)
                        threeYs[i] = ev.getY(i)
                    }
                    threeIds = ids
                    threeCandidate = true
                } else if (ev.pointerCount > 3) {
                    threeCandidate = false
                }
            }
            MotionEvent.ACTION_MOVE -> {
                val ids = threeIds ?: return
                if (!threeCandidate) return
                if (ev.pointerCount != 3) {
                    threeCandidate = false
                    return
                }
                for (i in 0 until 3) {
                    val idx = ev.findPointerIndex(ids[i])
                    if (idx < 0) {
                        threeCandidate = false
                        return
                    }
                    val dx = ev.getX(idx) - threeXs[i]
                    val dy = ev.getY(idx) - threeYs[i]
                    if (dx * dx + dy * dy > touchSlop * touchSlop * 4f) {
                        threeCandidate = false
                        return
                    }
                }
            }
            MotionEvent.ACTION_UP -> {
                if (threeCandidate && threeIds != null) {
                    releaseInputs()
                    onThreeFingerTap?.invoke()
                }
                threeCandidate = false
                threeIds = null
            }
            MotionEvent.ACTION_CANCEL -> {
                threeCandidate = false
                threeIds = null
            }
        }
    }

    /** 全部触摸由容器统一处理，避免按键层与画面层抢事件。 */
    override fun dispatchTouchEvent(ev: MotionEvent): Boolean {
        trackThreeFinger(ev)
        onTouchEvent(ev)
        return true
    }

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (controls.editMode) {
            handleEditTouch(event)
            return true
        }
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                handlePointerDown(event, event.actionIndex)
            }
            MotionEvent.ACTION_POINTER_DOWN -> {
                handler.removeCallbacks(holdRunnable)
                if (lookPointer >= 0) {
                    // 第二根手指落下：取消长按，避免误触挖掘
                    if (leftHeld) {
                        leftHeld = false
                        InputSender.sendMouseButton(0, false)
                    }
                }
                handlePointerDown(event, event.actionIndex)
            }
            MotionEvent.ACTION_MOVE -> {
                for (i in 0 until event.pointerCount) {
                    val id = event.getPointerId(i)
                    val x = event.getX(i)
                    val y = event.getY(i)
                    if (id == joystickPointer) {
                        updateJoystick(x, y)
                        continue
                    }
                    val bound = buttonPointers[id]
                    if (bound != null) {
                        // 手指滑出按键的粘滞范围才松开：小幅抖动不算离开
                        if (!controls.stickyContains(bound, x, y)) releaseButton(id)
                    } else if (id == lookPointer) {
                        val dx = x - lastX
                        val dy = y - lastY
                        lastX = x
                        lastY = y
                        if (!moved) {
                            // 超过系统触摸滑动阈值才算拖动；之前只移动光标/视角，抬起时仍然算一次点击
                            val total = Math.hypot((x - downX).toDouble(), (y - downY).toDouble())
                            if (total > touchSlop) {
                                moved = true
                                handler.removeCallbacks(holdRunnable)
                                if (leftHeld) {
                                    leftHeld = false
                                    InputSender.sendMouseButton(0, false)
                                }
                            }
                        }
                        if (grabbing && mouseMode != "absolute") {
                            cursorX += dx * mouseSensitivity
                            cursorY += dy * mouseSensitivity
                        } else {
                            cursorX = x
                            cursorY = y
                        }
                        controls.moveCursor(cursorX, cursorY)
                        InputSender.sendCursor(cursorX, cursorY)
                    }
                }
            }
            MotionEvent.ACTION_POINTER_UP -> {
                val id = event.getPointerId(event.actionIndex)
                releaseButton(id)
                if (id == joystickPointer) releaseJoystick()
                if (id == lookPointer) releaseLook()
            }
            MotionEvent.ACTION_UP -> {
                val id = event.getPointerId(event.actionIndex)
                releaseButton(id)
                if (id == joystickPointer) releaseJoystick()
                if (id == lookPointer) {
                    handler.removeCallbacks(holdRunnable)
                    if (leftHeld) {
                        leftHeld = false
                        InputSender.sendMouseButton(0, false)
                    } else if (!moved) {
                        InputSender.sendCursor(cursorX, cursorY)
                        InputSender.sendMouseButton(0, true)
                        InputSender.sendMouseButton(0, false)
                    }
                    lookPointer = -1
                }
            }
            MotionEvent.ACTION_CANCEL -> {
                handler.removeCallbacks(holdRunnable)
                buttonPointers.keys.toList().forEach { releaseButton(it) }
                releaseJoystick()
                releaseLook()
                moved = true
            }
        }
        return true
    }

    private fun handleEditTouch(event: MotionEvent) {
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN, MotionEvent.ACTION_POINTER_DOWN -> {
                if (editIndex >= 0) return
                val index = event.actionIndex
                val x = event.getX(index)
                val y = event.getY(index)
                val hit = controls.hitTest(x, y)
                if (hit < 0) return
                val (cx, cy) = controls.centerOf(hit)
                editPointer = event.getPointerId(index)
                editIndex = hit
                editOffsetX = cx - x
                editOffsetY = cy - y
                controls.setSelected(hit)
            }
            MotionEvent.ACTION_MOVE -> {
                if (editIndex < 0) return
                val pointerIndex = event.findPointerIndex(editPointer)
                if (pointerIndex < 0) return
                controls.moveButtonTo(
                    editIndex,
                    event.getX(pointerIndex) + editOffsetX,
                    event.getY(pointerIndex) + editOffsetY
                )
            }
            MotionEvent.ACTION_POINTER_UP, MotionEvent.ACTION_UP -> {
                if (event.getPointerId(event.actionIndex) == editPointer) finishEditDrag()
            }
            MotionEvent.ACTION_CANCEL -> finishEditDrag()
        }
    }

    private fun finishEditDrag() {
        if (editIndex >= 0) controls.savePositions()
        editIndex = -1
        editPointer = -1
        controls.setSelected(-1)
    }

    private fun handlePointerDown(event: MotionEvent, index: Int) {
        val id = event.getPointerId(index)
        val x = event.getX(index)
        val y = event.getY(index)

        if (controls.joystickHit(x, y)) {
            joystickPointer = id
            updateJoystick(x, y)
            return
        }

        val button = controls.hitTest(x, y)
        if (button >= 0) {
            buttonPointers[id] = button
            controls.setPressed(button, true)
            return
        }

        if (lookPointer < 0) {
            lookPointer = id
            lastX = x
            lastY = y
            downX = x
            downY = y
            moved = false
            leftHeld = false
            if (!grabbing) {
                // 菜单：点击位置直接就是光标位置（基岩版手感）
                cursorX = x
                cursorY = y
                controls.moveCursor(x, y)
            }
            InputSender.sendCursor(cursorX, cursorY)
            handler.postDelayed(holdRunnable, 220)
        }
    }

    private companion object {
        const val ACTION_LMB = -1
        const val ACTION_RMB = -2
    }
}
