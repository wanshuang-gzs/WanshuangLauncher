package com.wanshuang.runtime

import android.content.Context
import android.graphics.Canvas
import android.graphics.DashPathEffect
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.Typeface
import android.util.AttributeSet
import android.view.MotionEvent
import android.view.View
import kotlin.math.hypot
import kotlin.math.max

/**
 * 游戏内虚拟按键 / 摇杆 / 光标的绘制层（不处理触摸，触摸由 GameContainerView 统一分发，
 * 这样多根手指可以同时按按键和转动视角）。
 *
 * 按键位置支持用户在游戏内拖动调整，调整结果按比例（相对安全区）保存，下次启动自动恢复。
 */
class VirtualControlsView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null
) : View(context, attrs) {

    enum class Glyph { LETTER, JUMP, SNEAK, MOUSE_LEFT, MOUSE_RIGHT }

    data class Button(
        val label: String,
        val radiusDp: Float,
        val glfwKey: Int = -1,
        val mouseButton: Int = -1,
        val glyph: Glyph = Glyph.LETTER
    )

    /** 默认位置：距安全区边缘的 dp 偏移（x 向右、y 向上；yFromTop 时 y 向下）。 */
    private data class Anchor(val xFromRight: Boolean, val yFromTop: Boolean, val dx: Float, val dy: Float)

    val buttons = listOf(
        Button("W", 26f, glfwKey = 87),
        Button("A", 26f, glfwKey = 65),
        Button("S", 26f, glfwKey = 83),
        Button("D", 26f, glfwKey = 68),
        Button("跳", 30f, glfwKey = 32, glyph = Glyph.JUMP),
        Button("潜", 25f, glfwKey = 340, glyph = Glyph.SNEAK),
        Button("攻", 30f, mouseButton = 0, glyph = Glyph.MOUSE_LEFT),
        Button("用", 26f, mouseButton = 1, glyph = Glyph.MOUSE_RIGHT),
        Button("E", 23f, glfwKey = 69),
        Button("Q", 23f, glfwKey = 81),
        Button("Esc", 22f, glfwKey = 256),
        Button("T", 22f, glfwKey = 84)
    )

    // 左侧：WASD 十字（簇心距左 112、距底 118，键距 66）
    // 右侧：攻/用 一列、跳/E 一列，潜 在跳下方、Q 在两列上方
    private val anchors = listOf(
        Anchor(false, false, 112f, 184f), // W
        Anchor(false, false, 46f, 118f),  // A
        Anchor(false, false, 112f, 52f),  // S
        Anchor(false, false, 178f, 118f), // D
        Anchor(true, false, 76f, 120f),   // 跳
        Anchor(true, false, 100f, 36f),   // 潜
        Anchor(true, false, 176f, 104f),  // 攻
        Anchor(true, false, 176f, 196f),  // 用
        Anchor(true, false, 76f, 214f),   // E
        Anchor(true, false, 128f, 268f),  // Q
        Anchor(false, true, 40f, 44f),    // Esc
        Anchor(false, true, 108f, 44f)    // T
    )

    private val prefs = context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
    private val density = context.resources.displayMetrics.density

    /** 移动方式：buttons（W/A/S/D 按键）或 joystick（虚拟摇杆）。 */
    var movementMode: String = prefs.getString("movement_mode", "buttons") ?: "buttons"
        set(value) {
            if (field == value) return
            field = value
            prefs.edit().putString("movement_mode", value).apply()
            invalidate()
        }

    val isJoystickMode: Boolean get() = movementMode == "joystick"

    /** 摇杆中心与底座半径（摇杆固定在左下角）。 */
    var joyCenterX = 0f
        private set
    var joyCenterY = 0f
        private set
    var joyRadius = 0f
        private set
    private var joyKnobX = 0f
    private var joyKnobY = 0f
    private var joystickActive = false

    /** 当前摇杆方向，顺序：上(W) 右(D) 下(S) 左(A)。 */
    private val joyDirs = BooleanArray(4)

    /** label -> 用户保存的位置比例（相对安全区）。没有保存过时用默认锚点。 */
    private val saved = HashMap<String, Pair<Float, Float>>()

    private val pressed = BooleanArray(buttons.size)
    private val pressAnim = FloatArray(buttons.size)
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
            if (field != value) {
                field = value
                invalidate()
            }
        }
    var cursorX = 0f
    var cursorY = 0f

    /** 安全区内缩（挖孔 / 系统栏），按键与摇杆都避开它。 */
    private var safeLeft = 0
    private var safeTop = 0
    private var safeRight = 0
    private var safeBottom = 0

    private var lastFrameNanos = 0L

    private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }
    private val letterPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textAlign = Paint.Align.CENTER
        typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
        color = GLYPH_COLOR
    }
    private val letterShadowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textAlign = Paint.Align.CENTER
        typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
        color = GLYPH_SHADOW
    }
    private val editPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
    }
    private val dashEffect = DashPathEffect(floatArrayOf(dp(7f), dp(5f)), 0f)
    private val guidePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = dp(1f)
        color = 0x24FFFFFF
    }
    private val glyphPath = Path()
    private val glyphFillPath = Path()
    private val scratchPath = Path()
    private val cursorPath = Path()

    init {
        setWillNotDraw(false)
        isClickable = false
        isFocusable = false
        loadPositions()
    }

    private fun dp(v: Float): Float = v * density

    private fun loadPositions() {
        saved.clear()
        buttons.forEach { b ->
            parsePosition(prefs.getString(keyOf(b.label), null))?.let { saved[b.label] = it }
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
        layoutControls()
    }

    /** 设置安全区内缩并重新摆放按键与摇杆。 */
    fun setSafeInsets(left: Int, top: Int, right: Int, bottom: Int) {
        safeLeft = left
        safeTop = top
        safeRight = right
        safeBottom = bottom
        layoutControls()
        invalidate()
    }

    private fun safeWidth(): Float = max(1f, (width - safeLeft - safeRight).toFloat())
    private fun safeHeight(): Float = max(1f, (height - safeTop - safeBottom).toFloat())

    private fun layoutControls() {
        val w = width
        val h = height
        if (w <= 0 || h <= 0) return
        val sl = safeLeft.toFloat()
        val st = safeTop.toFloat()
        val sw = safeWidth()
        val sh = safeHeight()
        buttons.forEachIndexed { i, b ->
            val a = anchors[i]
            val p = saved[b.label]
            val defaultX = if (a.xFromRight) w - safeRight - dp(a.dx) else sl + dp(a.dx)
            val defaultY = if (a.yFromTop) st + dp(a.dy) else h - safeBottom - dp(a.dy)
            centers[i * 2] = if (p != null) sl + p.first * sw else defaultX
            centers[i * 2 + 1] = if (p != null) st + p.second * sh else defaultY
            radii[i] = dp(b.radiusDp)
        }
        joyRadius = dp(JOY_RADIUS_DP)
        joyCenterX = sl + dp(JOY_X_DP)
        joyCenterY = h - safeBottom - dp(JOY_Y_DP)
    }

    override fun onDraw(canvas: Canvas) {
        val w = width
        val h = height
        if (w <= 0 || h <= 0) return

        val now = System.nanoTime()
        val dt = if (lastFrameNanos == 0L) 0f else ((now - lastFrameNanos) / 1_000_000_000f).coerceAtMost(0.05f)
        lastFrameNanos = now

        if (editMode) {
            canvas.drawColor(EDIT_DIM)
            drawGuides(canvas)
        }

        var animating = false
        val joystick = isJoystickMode
        for (i in buttons.indices) {
            if (joystick && i < 4) continue // WASD 由摇杆取代
            val target = if (pressed[i] || i == selectedIndex) 1f else 0f
            val cur = pressAnim[i]
            if (cur != target) {
                val step = dt / PRESS_ANIM_SECONDS
                pressAnim[i] = if (cur < target) minOf(target, cur + step) else maxOf(target, cur - step)
                animating = true
            }
            drawButton(canvas, i, pressAnim[i])
        }
        if (joystick) drawJoystick(canvas)
        if (cursorVisible && !editMode) drawCursor(canvas)

        if (animating) {
            postInvalidateOnAnimation()
        } else {
            lastFrameNanos = 0L
        }
    }

    /** 编辑模式下给选中按键画十字参考线，方便对齐。 */
    private fun drawGuides(canvas: Canvas) {
        if (selectedIndex !in buttons.indices) return
        val cx = centers[selectedIndex * 2]
        val cy = centers[selectedIndex * 2 + 1]
        canvas.drawLine(cx, 0f, cx, height.toFloat(), guidePaint)
        canvas.drawLine(0f, cy, width.toFloat(), cy, guidePaint)
    }

    private fun drawButton(canvas: Canvas, index: Int, press: Float) {
        val cx = centers[index * 2]
        val cy = centers[index * 2 + 1]
        val r = radii[index]
        val rr = r * (1f - PRESS_SHRINK * press)

        if (press > 0.01f) {
            fillPaint.color = OverlayTheme.withAlpha(OverlayTheme.ACCENT, GLOW_ALPHA * press)
            canvas.drawCircle(cx, cy, rr + dp(6f) * press, fillPaint)
        }
        fillPaint.color = OverlayTheme.lerp(FACE_IDLE, FACE_PRESSED, press)
        canvas.drawCircle(cx, cy, rr, fillPaint)
        strokePaint.strokeWidth = dp(1.5f) + dp(0.5f) * press
        strokePaint.color = OverlayTheme.lerp(BORDER_IDLE, BORDER_PRESSED, press)
        canvas.drawCircle(cx, cy, rr - strokePaint.strokeWidth / 2f, strokePaint)

        canvas.save()
        canvas.translate(cx, cy)
        canvas.scale(rr / r, rr / r)
        drawGlyph(canvas, buttons[index], r)
        canvas.restore()

        if (editMode) {
            val selected = index == selectedIndex
            editPaint.strokeWidth = dp(if (selected) 2f else 1.5f)
            editPaint.color = if (selected) OverlayTheme.ACCENT
            else OverlayTheme.withAlpha(OverlayTheme.ACCENT, 0.65f)
            editPaint.pathEffect = if (selected) null else dashEffect
            canvas.drawCircle(cx, cy, r + dp(7f), editPaint)
        }
    }

    private fun drawGlyph(canvas: Canvas, b: Button, r: Float) {
        if (b.glyph == Glyph.LETTER) {
            val size = if (b.label.length > 1) r * 0.52f else r * 0.80f
            letterPaint.textSize = size
            letterShadowPaint.textSize = size
            val fm = letterPaint.fontMetrics
            val baseline = -(fm.ascent + fm.descent) / 2f
            canvas.drawText(b.label, 0f, baseline + dp(1f), letterShadowPaint)
            canvas.drawText(b.label, 0f, baseline, letterPaint)
            return
        }
        buildGlyphPath(b.glyph, r)
        // 底部压一层深色描边，亮场景下图标仍然清楚
        strokePaint.strokeWidth = r * 0.13f + dp(1.5f)
        strokePaint.color = GLYPH_SHADOW
        canvas.save()
        canvas.translate(0f, dp(1f))
        canvas.drawPath(glyphPath, strokePaint)
        if (b.glyph == Glyph.MOUSE_LEFT || b.glyph == Glyph.MOUSE_RIGHT) {
            fillPaint.color = GLYPH_SHADOW
            canvas.drawPath(glyphFillPath, fillPaint)
        }
        canvas.restore()

        val isMouse = b.glyph == Glyph.MOUSE_LEFT || b.glyph == Glyph.MOUSE_RIGHT
        strokePaint.strokeWidth = if (isMouse) r * 0.10f else r * 0.13f
        strokePaint.color = GLYPH_COLOR
        canvas.drawPath(glyphPath, strokePaint)
        if (isMouse) {
            fillPaint.color = GLYPH_COLOR
            canvas.drawPath(glyphFillPath, fillPaint)
        }
    }

    /** 图标以按键半径 r 为单位：跳=双上箭头，潜=下箭头+地面，攻/用=鼠标左/右键帽填实。 */
    private fun buildGlyphPath(glyph: Glyph, r: Float) {
        glyphPath.reset()
        glyphFillPath.reset()
        when (glyph) {
            Glyph.JUMP -> {
                glyphPath.moveTo(-0.34f * r, -0.01f * r)
                glyphPath.lineTo(0f, -0.35f * r)
                glyphPath.lineTo(0.34f * r, -0.01f * r)
                glyphPath.moveTo(-0.34f * r, 0.35f * r)
                glyphPath.lineTo(0f, 0.01f * r)
                glyphPath.lineTo(0.34f * r, 0.35f * r)
            }
            Glyph.SNEAK -> {
                glyphPath.moveTo(-0.34f * r, -0.33f * r)
                glyphPath.lineTo(0f, 0.01f * r)
                glyphPath.lineTo(0.34f * r, -0.33f * r)
                glyphPath.moveTo(-0.34f * r, 0.34f * r)
                glyphPath.lineTo(0.34f * r, 0.34f * r)
            }
            Glyph.MOUSE_LEFT, Glyph.MOUSE_RIGHT -> {
                val half = 0.34f * r
                val top = -0.52f * r
                val bottom = 0.52f * r
                val mid = -0.06f * r
                val left = glyph == Glyph.MOUSE_LEFT
                glyphPath.addRoundRect(RectF(-half, top, half, bottom), half, half, Path.Direction.CW)
                glyphPath.moveTo(-half, mid)
                glyphPath.lineTo(half, mid)
                glyphPath.moveTo(0f, top)
                glyphPath.lineTo(0f, mid)
                // 被按下的那一侧键帽填实（270°=正上方，向左/右扫 90°）
                glyphFillPath.moveTo(0f, top)
                glyphFillPath.arcTo(RectF(-half, top, half, top + 2f * half), 270f, if (left) -90f else 90f, false)
                glyphFillPath.lineTo(if (left) -half else half, mid)
                glyphFillPath.lineTo(0f, mid)
                glyphFillPath.close()
            }
            Glyph.LETTER -> Unit
        }
    }

    private fun drawJoystick(canvas: Canvas) {
        val r = joyRadius
        if (r <= 0f) return
        val active = joystickActive

        fillPaint.color = OverlayTheme.withAlpha(OverlayTheme.KEY_FACE, if (active) 0.50f else 0.36f)
        canvas.drawCircle(joyCenterX, joyCenterY, r, fillPaint)
        strokePaint.strokeWidth = dp(1.5f)
        strokePaint.color = if (active) 0x8CFFFFFF.toInt() else 0x40FFFFFF
        canvas.drawCircle(joyCenterX, joyCenterY, r - dp(0.75f), strokePaint)

        // 四个方向的小箭头，按下的方向用强调色点亮
        strokePaint.strokeWidth = dp(2f)
        for (d in 0..3) {
            val on = active && joyDirs[d]
            strokePaint.color = if (on) OverlayTheme.ACCENT else 0x59FFFFFF
            canvas.save()
            canvas.translate(joyCenterX, joyCenterY)
            canvas.rotate(d * 90f)
            scratchPath.reset()
            scratchPath.moveTo(-0.11f * r, -0.62f * r)
            scratchPath.lineTo(0f, -0.73f * r)
            scratchPath.lineTo(0.11f * r, -0.62f * r)
            canvas.drawPath(scratchPath, strokePaint)
            canvas.restore()
        }

        val kx = joyCenterX + joyKnobX
        val ky = joyCenterY + joyKnobY
        val kr = r * 0.42f
        fillPaint.color = 0x40000000
        canvas.drawCircle(kx, ky + dp(2f), kr, fillPaint)
        fillPaint.color = if (active) OverlayTheme.withAlpha(OverlayTheme.ACCENT, 0.88f) else 0x33FFFFFF
        canvas.drawCircle(kx, ky, kr, fillPaint)
        strokePaint.strokeWidth = dp(1.5f)
        strokePaint.color = if (active) 0xF2FFFFFF.toInt() else 0x8CFFFFFF.toInt()
        canvas.drawCircle(kx, ky, kr, strokePaint)
    }

    private fun drawCursor(canvas: Canvas) {
        val s = dp(CURSOR_SIZE_DP)
        cursorPath.reset()
        cursorPath.moveTo(cursorX, cursorY)
        cursorPath.lineTo(cursorX, cursorY + s)
        cursorPath.lineTo(cursorX + s * 0.26f, cursorY + s * 0.76f)
        cursorPath.lineTo(cursorX + s * 0.44f, cursorY + s * 1.12f)
        cursorPath.lineTo(cursorX + s * 0.6f, cursorY + s * 1.04f)
        cursorPath.lineTo(cursorX + s * 0.42f, cursorY + s * 0.7f)
        cursorPath.lineTo(cursorX + s * 0.78f, cursorY + s * 0.68f)
        cursorPath.close()
        fillPaint.color = 0x59000000
        canvas.save()
        canvas.translate(dp(1f), dp(2f))
        canvas.drawPath(cursorPath, fillPaint)
        canvas.restore()
        fillPaint.color = 0xFFFFFFFF.toInt()
        canvas.drawPath(cursorPath, fillPaint)
        strokePaint.strokeWidth = dp(1.5f)
        strokePaint.color = 0xE6000000.toInt()
        canvas.drawPath(cursorPath, strokePaint)
    }

    /** 摇杆触摸命中判定。 */
    fun joystickHit(x: Float, y: Float): Boolean {
        if (!isJoystickMode || joyRadius <= 0f) return false
        val dx = x - joyCenterX
        val dy = y - joyCenterY
        val r = joyRadius * 1.6f
        return dx * dx + dy * dy <= r * r
    }

    /** 更新摇杆头位置（传入相对中心的位移，内部按半径截断）。 */
    fun setJoystickKnob(dx: Float, dy: Float) {
        val len = hypot(dx.toDouble(), dy.toDouble()).toFloat()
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

    /** 摇杆是否被按住，以及当前触发的方向（用于点亮方向箭头）。 */
    fun setJoystickState(active: Boolean, up: Boolean, right: Boolean, down: Boolean, left: Boolean) {
        joystickActive = active
        joyDirs[0] = up
        joyDirs[1] = right
        joyDirs[2] = down
        joyDirs[3] = left
        invalidate()
    }

    fun moveCursor(x: Float, y: Float) {
        cursorX = x
        cursorY = y
        if (cursorVisible) invalidate()
    }

    /** 命中判定：返回离触点最近（按半径归一化）的按键下标，没有命中返回 -1。 */
    fun hitTest(x: Float, y: Float): Int {
        var best = -1
        var bestScore = Float.MAX_VALUE
        for (i in buttons.indices) {
            if (isJoystickMode && i < 4) continue
            val dx = x - centers[i * 2]
            val dy = y - centers[i * 2 + 1]
            val hitRadius = radii[i] * HIT_SLOP
            val d2 = dx * dx + dy * dy
            if (d2 <= hitRadius * hitRadius) {
                val score = d2 / (radii[i] * radii[i])
                if (score < bestScore) {
                    bestScore = score
                    best = i
                }
            }
        }
        return best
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

    /** 编辑模式下移动指定按键，位置会被限制在安全区内并记录为比例。 */
    fun moveButtonTo(index: Int, x: Float, y: Float) {
        if (index !in buttons.indices || width <= 0 || height <= 0) return
        val r = radii[index]
        val sl = safeLeft.toFloat()
        val st = safeTop.toFloat()
        val sw = safeWidth()
        val sh = safeHeight()
        val cx = x.coerceIn(sl + r, max(sl + r, sl + sw - r))
        val cy = y.coerceIn(st + r, max(st + r, st + sh - r))
        centers[index * 2] = cx
        centers[index * 2 + 1] = cy
        saved[buttons[index].label] = ((cx - sl) / sw) to ((cy - st) / sh)
        invalidate()
    }

    /** 保存当前所有按键位置；仍是默认位置的按键会清除已保存的记录。 */
    fun savePositions() {
        val editor = prefs.edit()
        buttons.forEach { b ->
            val p = saved[b.label]
            if (p == null) editor.remove(keyOf(b.label))
            else editor.putString(keyOf(b.label), "${p.first},${p.second}")
        }
        editor.apply()
    }

    /** 恢复默认布局并立即保存。 */
    fun resetPositions() {
        saved.clear()
        val editor = prefs.edit()
        buttons.forEach { editor.remove(keyOf(it.label)) }
        editor.apply()
        layoutControls()
        invalidate()
    }

    override fun onTouchEvent(event: MotionEvent?): Boolean = false

    /** 设置移动方式并保存（GameActivity 中控中心调用）。 */
    fun applyMovementMode(mode: String) {
        movementMode = if (mode == "joystick") "joystick" else "buttons"
    }

    companion object {
        const val PREF_NAME = "virtual_controls"

        private const val JOY_RADIUS_DP = 58f
        private const val JOY_X_DP = 118f
        private const val JOY_Y_DP = 118f
        private const val CURSOR_SIZE_DP = 22f

        /** 命中半径相对键帽半径的放大倍数（手指比键帽粗）。 */
        private const val HIT_SLOP = 1.25f
        private const val PRESS_ANIM_SECONDS = 0.09f
        private const val PRESS_SHRINK = 0.06f

        private const val EDIT_DIM = 0x66000000
        private const val GLOW_ALPHA = 0.28f
        private val GLYPH_COLOR = 0xEBFFFFFF.toInt()
        private val GLYPH_SHADOW = 0x59000000
        private val FACE_IDLE = OverlayTheme.withAlpha(OverlayTheme.KEY_FACE, 0.42f)
        private val FACE_PRESSED = OverlayTheme.withAlpha(OverlayTheme.ACCENT, 0.82f)
        private const val BORDER_IDLE = 0x4DFFFFFF
        private const val BORDER_PRESSED = 0xF2FFFFFF.toInt()
    }
}
