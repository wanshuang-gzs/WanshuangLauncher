package com.wanshuang.runtime

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.DashPathEffect
import android.graphics.Paint
import android.graphics.Path
import android.util.AttributeSet
import android.view.MotionEvent
import android.view.View

/**
 * 游戏内按键/光标绘制层（不处理触摸，触摸由 GameContainerView 统一分发，
 * 这样多根手指可以同时按按键和转动视角）。
 *
 * 按键位置支持用户在游戏内拖动调整，调整结果按比例保存，下次启动自动恢复。
 */
class VirtualControlsView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null
) : View(context, attrs) {

    data class Button(
        val label: String,
        val xRatio: Float,
        val yRatio: Float,
        val radiusRatio: Float,
        val glfwKey: Int = -1,
        val mouseButton: Int = -1
    )

    val buttons = listOf(
        Button("W", 0.135f, 0.58f, 0.045f, glfwKey = 87),
        Button("A", 0.078f, 0.71f, 0.045f, glfwKey = 65),
        Button("S", 0.135f, 0.84f, 0.045f, glfwKey = 83),
        Button("D", 0.192f, 0.71f, 0.045f, glfwKey = 68),
        Button("跳", 0.878f, 0.79f, 0.055f, glfwKey = 32),
        Button("潜", 0.782f, 0.885f, 0.045f, glfwKey = 340),
        Button("攻", 0.706f, 0.775f, 0.052f, mouseButton = 0),
        Button("用", 0.618f, 0.675f, 0.052f, mouseButton = 1),
        Button("E", 0.915f, 0.60f, 0.040f, glfwKey = 69),
        Button("Q", 0.838f, 0.655f, 0.040f, glfwKey = 81),
        Button("Esc", 0.275f, 0.105f, 0.038f, glfwKey = 256),
        Button("T", 0.945f, 0.115f, 0.038f, glfwKey = 84)
    )

    private val prefs = context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)

    /** 移动方式：buttons（W/A/S/D 按键）或 joystick（虚拟摇杆）。 */
    var movementMode: String = prefs.getString("movement_mode", "buttons") ?: "buttons"
        set(value) {
            if (field == value) return
            field = value
            prefs.edit().putString("movement_mode", value).apply()
            invalidate()
        }

    val isJoystickMode: Boolean get() = movementMode == "joystick"

    /** 摇杆中心与控件半径（按屏幕比例，位置固定左下角）。 */
    var joyCenterX = 0f
        private set
    var joyCenterY = 0f
        private set
    var joyRadius = 0f
        private set
    private var joyKnobX = 0f
    private var joyKnobY = 0f

    /** label -> (xRatio, yRatio)，默认值取自 buttons 的预设位置。 */
    private val positions = HashMap<String, Pair<Float, Float>>()

    private val pressed = BooleanArray(buttons.size)
    private val centers = FloatArray(buttons.size * 2)
    private val radii = FloatArray(buttons.size)

    /** 编辑模式：禁止按键输入，只允许拖动按键。 */
    var editMode = false
        set(value) {
            if (field == value) return
            field = value
            selectedIndex = -1
            invalidate()
        }

    private var selectedIndex = -1

    /** 菜单模式下绘制光标。 */
    var cursorVisible = false
        set(value) {
            if (field != value) { field = value; invalidate() }
        }
    var cursorX = 0f
    var cursorY = 0f

    private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 3f
        color = Color.argb(150, 255, 255, 255)
    }
    private val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(235, 255, 255, 255)
        textAlign = Paint.Align.CENTER
        isFakeBoldText = true
    }
    private val editPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 4f
        pathEffect = DashPathEffect(floatArrayOf(14f, 10f), 0f)
    }
    private val cursorFill = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = Color.WHITE
    }
    private val cursorStroke = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 2f
        color = Color.BLACK
    }
    private val cursorPath = Path()

    init {
        setWillNotDraw(false)
        isClickable = false
        isFocusable = false
        loadPositions()
    }

    private fun loadPositions() {
        positions.clear()
        buttons.forEach { b ->
            positions[b.label] = parsePosition(prefs.getString(keyOf(b.label), null))
                ?: (b.xRatio to b.yRatio)
        }
    }

    private fun parsePosition(raw: String?): Pair<Float, Float>? {
        if (raw.isNullOrBlank()) return null
        val parts = raw.split(',')
        if (parts.size != 2) return null
        val x = parts[0].toFloatOrNull() ?: return null
        val y = parts[1].toFloatOrNull() ?: return null
        if (x.isNaN() || y.isNaN() || x.isInfinite() || y.isInfinite()) return null
        return x.coerceIn(0f, 1f) to y.coerceIn(0f, 1f)
    }

    private fun keyOf(label: String) = "pos_$label"

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        if (w <= 0 || h <= 0) return
        val minSide = minOf(w, h).toFloat()
        buttons.forEachIndexed { i, b ->
            val (xRatio, yRatio) = positions[b.label] ?: (b.xRatio to b.yRatio)
            radii[i] = minSide * b.radiusRatio
            centers[i * 2] = w * xRatio
            centers[i * 2 + 1] = h * yRatio
        }
        textPaint.textSize = radii.minOrNull()!! * 0.85f
        joyRadius = minSide * 0.10f
        joyCenterX = w * 0.16f
        joyCenterY = h * 0.72f
    }

    private val arrowSize get() = minOf(width, height) * 0.032f

    override fun onDraw(canvas: Canvas) {
        if (editMode) canvas.drawColor(Color.argb(80, 0, 0, 0))
        val joystick = isJoystickMode
        for (i in buttons.indices) {
            if (joystick && i < 4) continue // WASD 由摇杆取代
            val cx = centers[i * 2]
            val cy = centers[i * 2 + 1]
            val r = radii[i]
            fillPaint.color = Color.argb(if (pressed[i] || i == selectedIndex) 150 else 60, 255, 255, 255)
            canvas.drawCircle(cx, cy, r, fillPaint)
            canvas.drawCircle(cx, cy, r, strokePaint)
            canvas.drawText(buttons[i].label, cx, cy + textPaint.textSize * 0.35f, textPaint)
            if (editMode) {
                editPaint.color = if (i == selectedIndex) {
                    Color.argb(240, 255, 213, 79)
                } else {
                    Color.argb(170, 255, 213, 79)
                }
                canvas.drawCircle(cx, cy, r + 8f, editPaint)
            }
        }
        if (joystick) drawJoystick(canvas)
        if (cursorVisible && !editMode) drawCursor(canvas)
    }

    private fun drawJoystick(canvas: Canvas) {
        if (joyRadius <= 0f) return
        fillPaint.color = Color.argb(50, 255, 255, 255)
        canvas.drawCircle(joyCenterX, joyCenterY, joyRadius, fillPaint)
        canvas.drawCircle(joyCenterX, joyCenterY, joyRadius, strokePaint)
        fillPaint.color = Color.argb(140, 255, 255, 255)
        val kx = joyCenterX + joyKnobX
        val ky = joyCenterY + joyKnobY
        canvas.drawCircle(kx, ky, joyRadius * 0.42f, fillPaint)
        canvas.drawCircle(kx, ky, joyRadius * 0.42f, strokePaint)
    }

    /** 摇杆触摸命中判定。 */
    fun joystickHit(x: Float, y: Float): Boolean {
        if (!isJoystickMode || joyRadius <= 0f) return false
        val dx = x - joyCenterX
        val dy = y - joyCenterY
        val r = joyRadius * 1.6f
        return dx * dx + dy * dy <= r * r
    }

    /** 更新摇杆摇杆头位置（传入相对中心的位移，内部按半径截断）。 */
    fun setJoystickKnob(dx: Float, dy: Float) {
        val len = kotlin.math.hypot(dx.toDouble(), dy.toDouble()).toFloat()
        val clamped = if (len > joyRadius) joyRadius / len else 1f
        joyKnobX = dx * clamped
        joyKnobY = dy * clamped
        invalidate()
    }

    fun resetJoystickKnob() {
        joyKnobX = 0f
        joyKnobY = 0f
        invalidate()
    }

    private fun drawCursor(canvas: Canvas) {
        val s = arrowSize
        cursorPath.reset()
        cursorPath.moveTo(cursorX, cursorY)
        cursorPath.lineTo(cursorX, cursorY + s)
        cursorPath.lineTo(cursorX + s * 0.26f, cursorY + s * 0.76f)
        cursorPath.lineTo(cursorX + s * 0.44f, cursorY + s * 1.12f)
        cursorPath.lineTo(cursorX + s * 0.6f, cursorY + s * 1.04f)
        cursorPath.lineTo(cursorX + s * 0.42f, cursorY + s * 0.7f)
        cursorPath.lineTo(cursorX + s * 0.78f, cursorY + s * 0.68f)
        cursorPath.close()
        canvas.drawPath(cursorPath, cursorFill)
        canvas.drawPath(cursorPath, cursorStroke)
    }

    fun moveCursor(x: Float, y: Float) {
        cursorX = x
        cursorY = y
        if (cursorVisible) invalidate()
    }

    fun hitTest(x: Float, y: Float): Int {
        for (i in buttons.indices) {
            if (isJoystickMode && i < 4) continue
            val dx = x - centers[i * 2]
            val dy = y - centers[i * 2 + 1]
            val hitRadius = radii[i] * 1.25f
            if (dx * dx + dy * dy <= hitRadius * hitRadius) return i
        }
        return -1
    }

    fun setPressed(index: Int, down: Boolean) {
        if (index !in buttons.indices || pressed[index] == down) return
        pressed[index] = down
        val b = buttons[index]
        if (b.mouseButton >= 0) InputSender.sendMouseButton(b.mouseButton, down)
        else if (b.glfwKey >= 0) InputSender.sendGlfwKey(b.glfwKey, down)
        invalidate()
    }

    fun centerOf(index: Int): Pair<Float, Float> =
        centers[index * 2] to centers[index * 2 + 1]

    fun setSelected(index: Int) {
        selectedIndex = index
        invalidate()
    }

    /** 编辑模式下移动指定按键，位置会被限制在屏幕内并记录为比例。 */
    fun moveButtonTo(index: Int, x: Float, y: Float) {
        if (index !in buttons.indices || width <= 0 || height <= 0) return
        val r = radii[index]
        val cx = x.coerceIn(minOf(r, width / 2f), maxOf(width - r, width / 2f))
        val cy = y.coerceIn(minOf(r, height / 2f), maxOf(height - r, height / 2f))
        centers[index * 2] = cx
        centers[index * 2 + 1] = cy
        positions[buttons[index].label] = (cx / width) to (cy / height)
        invalidate()
    }

    /** 保存当前所有按键位置。 */
    fun savePositions() {
        val editor = prefs.edit()
        positions.forEach { (label, p) -> editor.putString(keyOf(label), "${p.first},${p.second}") }
        editor.apply()
    }

    /** 恢复默认布局并立即保存。 */
    fun resetPositions() {
        positions.clear()
        buttons.forEach { b -> positions[b.label] = b.xRatio to b.yRatio }
        if (width > 0 && height > 0) {
            val minSide = minOf(width, height).toFloat()
            buttons.forEachIndexed { i, b ->
                radii[i] = minSide * b.radiusRatio
                centers[i * 2] = width * b.xRatio
                centers[i * 2 + 1] = height * b.yRatio
            }
        }
        savePositions()
        invalidate()
    }

    override fun onTouchEvent(event: MotionEvent?): Boolean = false

    /** 设置移动方式并保存（GameActivity 中控中心调用）。 */
    fun applyMovementMode(mode: String) {
        movementMode = if (mode == "joystick") "joystick" else "buttons"
    }

    companion object {
        const val PREF_NAME = "virtual_controls"
    }
}
