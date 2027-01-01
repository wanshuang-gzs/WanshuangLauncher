package com.wanshuang.runtime

import android.annotation.SuppressLint
import android.content.Context
import android.os.Handler
import android.os.Looper
import android.util.AttributeSet
import android.view.MotionEvent
import android.view.ViewGroup
import android.widget.FrameLayout
import org.lwjgl.glfw.CallbackBridge

/**
 * 游戏画面容器，统一处理所有触摸：
 * - 命中虚拟按键的手指 → 按键（可多指同时按）
 * - 其余手指 → 视角/光标（菜单模式：直接定位光标；游戏内：相对位移转视角）
 * 这样按着 W 的同时另一根手指也能转视角。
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

    /** 鼠标控制方式：relative（游戏内相对滑动转视角）或 absolute（手指位置直接定位光标）。 */
    var mouseMode: String = runtimePrefs.getString("mouse_mode", "relative") ?: "relative"
        private set

    fun applyMouseMode(mode: String) {
        mouseMode = if (mode == "absolute") "absolute" else "relative"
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

    /** 全部触摸由容器统一处理，避免按键层与画面层抢事件。 */
    override fun dispatchTouchEvent(ev: MotionEvent): Boolean {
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
                        // 手指滑出按键范围 → 松开
                        if (controls.hitTest(x, y) != bound) releaseButton(id)
                    } else if (id == lookPointer) {
                        val dx = x - lastX
                        val dy = y - lastY
                        lastX = x
                        lastY = y
                        if (!moved) {
                            val total = Math.hypot((x - downX).toDouble(), (y - downY).toDouble())
                            if (total < 6.0) continue
                            moved = true
                            handler.removeCallbacks(holdRunnable)
                            if (leftHeld) {
                                leftHeld = false
                                InputSender.sendMouseButton(0, false)
                            }
                        }
                        if (grabbing && mouseMode != "absolute") {
                            cursorX += dx
                            cursorY += dy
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
}
