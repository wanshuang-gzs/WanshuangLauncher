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
import org.json.JSONArray
import org.json.JSONObject
import kotlin.math.hypot
import kotlin.math.max

/**
 * 游戏内虚拟按键 / 摇杆 / 光标的绘制层（不处理触摸，触摸由 GameContainerView 统一分发，
 * 这样多根手指可以同时按按键和转动视角）。
 *
 * 按键列表是动态的：每个按键可以显示/隐藏、单独调大小、删除，也可以新建；
 * 位置支持在游戏内拖动调整。结果按比例（相对安全区）保存，下次启动自动恢复。
 */
class VirtualControlsView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null
) : View(context, attrs) {

    enum class Glyph { LETTER, JUMP, SNEAK, MOUSE_LEFT, MOUSE_RIGHT }

    class Button(
        val id: String,
        val label: String,
        val desc: String,
        val radiusDp: Float,
        val glfwKey: Int = -1,
        val mouseButton: Int = -1,
        val scroll: Int = 0,
        val glyph: Glyph = Glyph.LETTER
    ) {
        var visible: Boolean = true
        var scale: Float = 1f
        /** 位置比例（相对安全区）；小于 0 表示用内置默认锚点。 */
        var x: Float = -1f
        var y: Float = -1f
    }

    /** 默认位置：距安全区边缘的 dp 偏移（x 向右、y 向上；yFromTop 时 y 向下）。 */
    private data class Anchor(val xFromRight: Boolean, val yFromTop: Boolean, val dx: Float, val dy: Float)

    private val anchors = mapOf(
        "W" to Anchor(false, false, 112f, 184f),
        "A" to Anchor(false, false, 46f, 118f),
        "S" to Anchor(false, false, 112f, 52f),
        "D" to Anchor(false, false, 178f, 118f),
        "jump" to Anchor(true, false, 76f, 120f),
        "sneak" to Anchor(true, false, 100f, 36f),
        "lmb" to Anchor(true, false, 176f, 104f),
        "rmb" to Anchor(true, false, 176f, 196f),
        "E" to Anchor(true, false, 76f, 214f),
        "Q" to Anchor(true, false, 128f, 268f),
        "esc" to Anchor(false, true, 40f, 44f),
        "T" to Anchor(false, true, 108f, 44f)
    )

    private val prefs = context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
    private val density = context.resources.displayMetrics.density

    val buttons = ArrayList<Button>()
    private var pressed = BooleanArray(0)
    private var pressAnim = FloatArray(0)
    private var centers = FloatArray(0)
    private var radii = FloatArray(0)

    /** 移动方式：buttons（W/A/S/D 按键）或 joystick（虚拟摇杆）。 */
    var movementMode: String = prefs.getString("movement_mode", "buttons") ?: "buttons"
        set(value) {
            if (field == value) return
            field = value
            prefs.edit().putString("movement_mode", value).apply()
            invalidate()
        }

    val isJoystickMode: Boolean get() = movementMode == "joystick"

    /** 虚拟按键总开关：关掉后不绘制、不响应触摸。 */
    var keysEnabled: Boolean = prefs.getBoolean("keys_enabled", true)
        set(value) {
            if (field == value) return
            field = value
            prefs.edit().putBoolean("keys_enabled", value).apply()
            invalidate()
        }

    /** 映射层透明度（0.15 ~ 1）：只影响虚拟按键和摇杆，不影响虚拟鼠标。 */
    var overlayAlpha: Float = prefs.getFloat("overlay_alpha", 1f).coerceIn(MIN_ALPHA, 1f)
        set(value) {
            val v = value.coerceIn(MIN_ALPHA, 1f)
            if (field == v) return
            field = v
            prefs.edit().putFloat("overlay_alpha", v).apply()
            invalidate()
        }

    /** 虚拟鼠标（光标）大小倍数。 */
    var cursorScale: Float = prefs.getFloat("cursor_scale", 1f).coerceIn(MIN_CURSOR_SCALE, MAX_CURSOR_SCALE)
        set(value) {
            val v = value.coerceIn(MIN_CURSOR_SCALE, MAX_CURSOR_SCALE)
            if (field == v) return
            field = v
            prefs.edit().putFloat("cursor_scale", v).apply()
            invalidate()
        }

    /** 是否隐藏虚拟鼠标（隐藏后菜单点击仍按触点定位，只是不画光标）。 */
    var cursorHidden: Boolean = prefs.getBoolean("cursor_hidden", false)
        set(value) {
            if (field == value) return
            field = value
            prefs.edit().putBoolean("cursor_hidden", value).apply()
            invalidate()
        }

    /** 虚拟按键按下（GLFW 键码），用于按 T 自动拉起软键盘等联动。 */
    var onGlfwKeyDown: ((Int) -> Unit)? = null

    private fun fade(color: Int): Int = OverlayTheme.withAlpha(color, overlayAlpha)

    /** 全部按键的统一缩放（0.6 ~ 1.8）。 */
    var globalScale: Float = prefs.getFloat("key_scale", 1f).coerceIn(MIN_SCALE, MAX_SCALE)
        set(value) {
            val v = value.coerceIn(MIN_SCALE, MAX_SCALE)
            if (field == v) return
            field = v
            prefs.edit().putFloat("key_scale", v).apply()
            layoutControls()
            invalidate()
        }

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

    /** 编辑模式：禁止按键输入，只允许拖动按键。 */
    var editMode = false
        set(value) {
            if (field == value) return
            field = value
            selectedIndex = -1
            invalidate()
        }

    private var selectedIndex = -1

    /** 菜单模式下绘制光标。游戏启动时处于菜单态，所以默认可见。 */
    var cursorVisible = true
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
    private val scratchRect = RectF()

    init {
        setWillNotDraw(false)
        isClickable = false
        isFocusable = false
        loadLayout()
    }

    private fun dp(v: Float): Float = v * density

    /** 摇杆模式下由摇杆接管的移动键。 */
    private fun isMoveKey(b: Button): Boolean =
        b.id == "W" || b.id == "A" || b.id == "S" || b.id == "D"

    // ── 布局读写 ──

    private fun defaults(): List<Button> = listOf(
        Button("W", "W", "前进", 26f, glfwKey = 87),
        Button("A", "A", "左移", 26f, glfwKey = 65),
        Button("S", "S", "后退", 26f, glfwKey = 83),
        Button("D", "D", "右移", 26f, glfwKey = 68),
        Button("jump", "跳", "空格 · 跳跃", 30f, glfwKey = 32, glyph = Glyph.JUMP),
        Button("sneak", "潜", "Shift · 潜行", 25f, glfwKey = 340, glyph = Glyph.SNEAK),
        Button("lmb", "攻", "鼠标左键", 30f, mouseButton = 0, glyph = Glyph.MOUSE_LEFT),
        Button("rmb", "用", "鼠标右键", 26f, mouseButton = 1, glyph = Glyph.MOUSE_RIGHT),
        Button("E", "E", "E · 背包", 23f, glfwKey = 69),
        Button("Q", "Q", "Q · 丢弃", 23f, glfwKey = 81),
        Button("esc", "Esc", "Esc · 菜单", 22f, glfwKey = 256),
        Button("T", "T", "T · 聊天", 22f, glfwKey = 84)
    )

    private fun rebuildArrays() {
        val n = buttons.size
        pressed = BooleanArray(n)
        pressAnim = FloatArray(n)
        centers = FloatArray(n * 2)
        radii = FloatArray(n)
        if (selectedIndex >= n) selectedIndex = -1
        layoutControls()
    }

    private fun loadLayout() {
        buttons.clear()
        val raw = prefs.getString(KEY_LAYOUT, null)
        var parsed = false
        if (!raw.isNullOrBlank()) {
            parsed = try {
                val arr = JSONArray(raw)
                for (i in 0 until arr.length()) {
                    val o = arr.optJSONObject(i) ?: continue
                    val glyph = try {
                        Glyph.valueOf(o.optString("glyph", "LETTER"))
                    } catch (_: Throwable) {
                        Glyph.LETTER
                    }
                    val b = Button(
                        o.optString("id", "c$i"),
                        o.optString("label", "?"),
                        o.optString("desc", ""),
                        o.optDouble("r", 26.0).toFloat(),
                        o.optInt("key", -1),
                        o.optInt("mouse", -1),
                        o.optInt("scroll", 0),
                        glyph
                    )
                    b.visible = o.optBoolean("vis", true)
                    b.scale = o.optDouble("scale", 1.0).toFloat().coerceIn(MIN_SCALE, MAX_SCALE)
                    b.x = o.optDouble("x", -1.0).toFloat()
                    b.y = o.optDouble("y", -1.0).toFloat()
                    buttons.add(b)
                }
                buttons.isNotEmpty()
            } catch (_: Throwable) {
                buttons.clear()
                false
            }
        }
        if (parsed && !prefs.getBoolean(KEY_ANCHORS, false)) {
            // 旧版默认把 Esc 放在屏幕中部、T 放在右上角（压住帧率悬浮窗），一次性迁到新的默认锚点；
            // 只是回到默认位置，仍然可以拖动
            var moved = false
            buttons.forEach { b ->
                if ((b.id == "esc" || b.id == "T") && (b.x >= 0f || b.y >= 0f)) {
                    b.x = -1f
                    b.y = -1f
                    moved = true
                }
            }
            prefs.edit().putBoolean(KEY_ANCHORS, true).apply()
            if (moved) saveLayout()
        }
        if (!parsed) {
            // 旧版只按标签保存了位置，这里迁移过来
            defaults().forEach { b ->
                val legacy = prefs.getString("pos_${b.label}", null)
                if (!legacy.isNullOrBlank()) {
                    val parts = legacy.split(',')
                    if (parts.size == 2) {
                        val px = parts[0].toFloatOrNull()
                        val py = parts[1].toFloatOrNull()
                        if (px != null && py != null && px.isFinite() && py.isFinite()) {
                            b.x = px.coerceIn(0f, 1f)
                            b.y = py.coerceIn(0f, 1f)
                        }
                    }
                }
                buttons.add(b)
            }
        }
        rebuildArrays()
    }

    private fun saveLayout() {
        val arr = JSONArray()
        buttons.forEach { b ->
            val o = JSONObject()
            o.put("id", b.id)
            o.put("label", b.label)
            o.put("desc", b.desc)
            o.put("r", b.radiusDp.toDouble())
            o.put("key", b.glfwKey)
            o.put("mouse", b.mouseButton)
            o.put("scroll", b.scroll)
            o.put("glyph", b.glyph.name)
            o.put("vis", b.visible)
            o.put("scale", b.scale.toDouble())
            o.put("x", b.x.toDouble())
            o.put("y", b.y.toDouble())
            arr.put(o)
        }
        prefs.edit().putString(KEY_LAYOUT, arr.toString()).apply()
    }

    /** 恢复默认按键并立即保存。 */
    fun resetDefaults() {
        buttons.clear()
        buttons.addAll(defaults())
        globalScale = 1f
        rebuildArrays()
        saveLayout()
        invalidate()
    }

    fun setButtonVisible(index: Int, visible: Boolean) {
        if (index !in buttons.indices) return
        buttons[index].visible = visible
        saveLayout()
        invalidate()
    }

    fun setButtonScale(index: Int, scale: Float) {
        if (index !in buttons.indices) return
        buttons[index].scale = scale.coerceIn(MIN_SCALE, MAX_SCALE)
        layoutControls()
        saveLayout()
        invalidate()
    }

    fun removeButton(index: Int) {
        if (index !in buttons.indices) return
        buttons.removeAt(index)
        rebuildArrays()
        saveLayout()
        invalidate()
    }

    /** 新建按键：放在画面中部偏上，避免和已有按键完全重叠。返回新按键下标。 */
    fun addButton(button: Button): Int {
        val custom = buttons.count { it.id.startsWith("c") }
        if (button.x < 0f || button.y < 0f) {
            button.x = 0.5f
            button.y = 0.34f + 0.08f * (custom % 4)
        }
        buttons.add(button)
        rebuildArrays()
        saveLayout()
        invalidate()
        return buttons.size - 1
    }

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
        if (w <= 0 || h <= 0 || buttons.isEmpty()) return
        val sl = safeLeft.toFloat()
        val st = safeTop.toFloat()
        val sw = safeWidth()
        val sh = safeHeight()
        buttons.forEachIndexed { i, b ->
            val a = anchors[b.id]
            val hasPos = b.x >= 0f && b.y >= 0f
            centers[i * 2] = when {
                hasPos -> sl + b.x * sw
                a != null && a.xFromRight -> w - safeRight - dp(a.dx)
                a != null -> sl + dp(a.dx)
                else -> sl + sw * 0.5f
            }
            centers[i * 2 + 1] = when {
                hasPos -> st + b.y * sh
                a != null && a.yFromTop -> st + dp(a.dy)
                a != null -> h - safeBottom - dp(a.dy)
                else -> st + sh * 0.4f
            }
            radii[i] = dp(b.radiusDp * b.scale * globalScale)
        }
        joyRadius = dp(JOY_RADIUS_DP * globalScale)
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
        if (keysEnabled || editMode) {
            for (i in buttons.indices) {
                if (joystick && isMoveKey(buttons[i])) continue // WASD 由摇杆取代
                val target = if (pressed[i] || i == selectedIndex) 1f else 0f
                val cur = pressAnim[i]
                if (cur != target) {
                    val step = dt / PRESS_ANIM_SECONDS
                    pressAnim[i] = if (cur < target) minOf(target, cur + step) else maxOf(target, cur - step)
                    animating = true
                }
                if (!buttons[i].visible) {
                    // 隐藏的按键只在编辑模式里半透明显示，方便找回来
                    if (!editMode) continue
                    scratchRect.set(
                        centers[i * 2] - radii[i] - dp(10f),
                        centers[i * 2 + 1] - radii[i] - dp(10f),
                        centers[i * 2] + radii[i] + dp(10f),
                        centers[i * 2 + 1] + radii[i] + dp(10f)
                    )
                    canvas.saveLayerAlpha(scratchRect, 90)
                    drawButton(canvas, i, pressAnim[i])
                    canvas.restore()
                } else {
                    drawButton(canvas, i, pressAnim[i])
                }
            }
            if (joystick) drawJoystick(canvas)
        }
        if (cursorVisible && !cursorHidden && !editMode) drawCursor(canvas)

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
            fillPaint.color = fade(OverlayTheme.withAlpha(OverlayTheme.ACCENT, GLOW_ALPHA * press))
            canvas.drawCircle(cx, cy, rr + dp(6f) * press, fillPaint)
        }
        fillPaint.color = fade(OverlayTheme.lerp(FACE_IDLE, OverlayTheme.withAlpha(OverlayTheme.ACCENT, 0.82f), press))
        canvas.drawCircle(cx, cy, rr, fillPaint)
        strokePaint.strokeWidth = dp(1.5f) + dp(0.5f) * press
        strokePaint.color = fade(OverlayTheme.lerp(BORDER_IDLE, BORDER_PRESSED, press))
        canvas.drawCircle(cx, cy, rr - strokePaint.strokeWidth / 2f, strokePaint)

        canvas.save()
        canvas.translate(cx, cy)
        canvas.scale(rr / r, rr / r)
        drawGlyph(canvas, buttons[index], r, press)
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

    private fun drawGlyph(canvas: Canvas, b: Button, r: Float, press: Float) {
        val glyphColor = fade(OverlayTheme.lerp(GLYPH_COLOR, OverlayTheme.ACCENT_ON, press))
        if (b.glyph == Glyph.LETTER) {
            val size = if (b.label.length > 1) r * 0.52f else r * 0.80f
            letterPaint.textSize = size
            letterShadowPaint.textSize = size
            letterPaint.color = glyphColor
            val fm = letterPaint.fontMetrics
            val baseline = -(fm.ascent + fm.descent) / 2f
            canvas.drawText(b.label, 0f, baseline + dp(1f), letterShadowPaint)
            canvas.drawText(b.label, 0f, baseline, letterPaint)
            return
        }
        buildGlyphPath(b.glyph, r)
        // 底部压一层深色描边，亮场景下图标仍然清楚
        strokePaint.strokeWidth = r * 0.13f + dp(1.5f)
        strokePaint.color = fade(GLYPH_SHADOW)
        canvas.save()
        canvas.translate(0f, dp(1f))
        canvas.drawPath(glyphPath, strokePaint)
        if (b.glyph == Glyph.MOUSE_LEFT || b.glyph == Glyph.MOUSE_RIGHT) {
            fillPaint.color = fade(GLYPH_SHADOW)
            canvas.drawPath(glyphFillPath, fillPaint)
        }
        canvas.restore()

        val isMouse = b.glyph == Glyph.MOUSE_LEFT || b.glyph == Glyph.MOUSE_RIGHT
        strokePaint.strokeWidth = if (isMouse) r * 0.10f else r * 0.13f
        strokePaint.color = glyphColor
        canvas.drawPath(glyphPath, strokePaint)
        if (isMouse) {
            fillPaint.color = glyphColor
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

        fillPaint.color = fade(OverlayTheme.withAlpha(OverlayTheme.KEY_FACE, if (active) 0.50f else 0.36f))
        canvas.drawCircle(joyCenterX, joyCenterY, r, fillPaint)
        strokePaint.strokeWidth = dp(1.5f)
        strokePaint.color = fade(if (active) 0x8CFFFFFF.toInt() else 0x40FFFFFF)
        canvas.drawCircle(joyCenterX, joyCenterY, r - dp(0.75f), strokePaint)

        // 四个方向的小箭头，按下的方向用强调色点亮
        strokePaint.strokeWidth = dp(2f)
        for (d in 0..3) {
            val on = active && joyDirs[d]
            strokePaint.color = fade(if (on) OverlayTheme.ACCENT else 0x59FFFFFF)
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
        fillPaint.color = fade(0x40000000)
        canvas.drawCircle(kx, ky + dp(2f), kr, fillPaint)
        fillPaint.color = fade(if (active) OverlayTheme.withAlpha(OverlayTheme.ACCENT, 0.88f) else 0x33FFFFFF)
        canvas.drawCircle(kx, ky, kr, fillPaint)
        strokePaint.strokeWidth = dp(1.5f)
        strokePaint.color = fade(if (active) 0xF2FFFFFF.toInt() else 0x8CFFFFFF.toInt())
        canvas.drawCircle(kx, ky, kr, strokePaint)
    }

    private fun drawCursor(canvas: Canvas) {
        val s = dp(CURSOR_SIZE_DP) * cursorScale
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
        if (!keysEnabled || !isJoystickMode || joyRadius <= 0f) return false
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
        if (!keysEnabled && !editMode) return -1
        var best = -1
        var bestScore = Float.MAX_VALUE
        for (i in buttons.indices) {
            if (isJoystickMode && isMoveKey(buttons[i])) continue
            if (!buttons[i].visible && !editMode) continue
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

    /**
     * 按住之后的“粘滞”判定：手指在按键周围小范围滑动不算离开，
     * 否则按住 W 走路时手指稍微一偏按键就松开了。
     */
    fun stickyContains(index: Int, x: Float, y: Float): Boolean {
        if (index !in buttons.indices) return false
        val dx = x - centers[index * 2]
        val dy = y - centers[index * 2 + 1]
        val r = radii[index] * STICKY_SLOP
        return dx * dx + dy * dy <= r * r
    }

    fun setPressed(index: Int, down: Boolean) {
        if (index !in buttons.indices || pressed[index] == down) return
        pressed[index] = down
        val b = buttons[index]
        when {
            b.scroll != 0 -> if (down) InputSender.sendScroll(0.0, b.scroll.toDouble())
            b.mouseButton >= 0 -> InputSender.sendMouseButton(b.mouseButton, down)
            b.glfwKey >= 0 -> {
                InputSender.sendGlfwKey(b.glfwKey, down)
                if (down) onGlfwKeyDown?.invoke(b.glfwKey)
            }
        }
        invalidate()
    }

    /** 修改按键发送的键值（保留 id、显隐、大小与位置）。 */
    fun updateButton(index: Int, label: String, desc: String, glfwKey: Int,
                     mouseButton: Int, scroll: Int, glyph: Glyph) {
        if (index !in buttons.indices) return
        val old = buttons[index]
        val nb = Button(old.id, label, desc, old.radiusDp, glfwKey, mouseButton, scroll, glyph)
        nb.visible = old.visible
        nb.scale = old.scale
        nb.x = old.x
        nb.y = old.y
        pressed[index] = false
        buttons[index] = nb
        rebuildArrays()
        saveLayout()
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
        buttons[index].x = (cx - sl) / sw
        buttons[index].y = (cy - st) / sh
        invalidate()
    }

    /** 编辑栏的「重置」：只恢复默认位置和大小，不动按键列表。 */
    fun resetPositions() {
        buttons.forEach { b ->
            b.x = -1f
            b.y = -1f
            b.scale = 1f
        }
        globalScale = 1f
        layoutControls()
        saveLayout()
        invalidate()
    }

    /** 保存当前布局。 */
    fun savePositions() {
        saveLayout()
    }

    override fun onTouchEvent(event: MotionEvent?): Boolean = false

    /** 设置移动方式并保存（GameActivity 中控中心调用）。 */
    fun applyMovementMode(mode: String) {
        movementMode = if (mode == "joystick") "joystick" else "buttons"
    }

    companion object {
        const val PREF_NAME = "virtual_controls"
        private const val KEY_LAYOUT = "layout_v2"
        private const val KEY_ANCHORS = "anchors_v3"

        const val MIN_SCALE = 0.6f
        const val MAX_SCALE = 1.8f
        const val MIN_ALPHA = 0.15f
        const val MIN_CURSOR_SCALE = 0.5f
        const val MAX_CURSOR_SCALE = 2.0f
        const val DEFAULT_CURSOR_SIZE_DP = 22f

        private const val JOY_RADIUS_DP = 58f
        private const val JOY_X_DP = 118f
        private const val JOY_Y_DP = 118f
        private const val CURSOR_SIZE_DP = 22f

        /** 命中半径相对键帽半径的放大倍数（手指比键帽粗）。 */
        private const val HIT_SLOP = 1.25f
        /** 按住之后的粘滞半径倍数。 */
        private const val STICKY_SLOP = 1.9f
        private const val PRESS_ANIM_SECONDS = 0.09f
        private const val PRESS_SHRINK = 0.06f

        private const val EDIT_DIM = 0x66000000
        private const val GLOW_ALPHA = 0.28f
        private val GLYPH_COLOR = 0xEBFFFFFF.toInt()
        private val GLYPH_SHADOW = 0x59000000
        private val FACE_IDLE = OverlayTheme.withAlpha(OverlayTheme.KEY_FACE, 0.42f)
        private const val BORDER_IDLE = 0x4DFFFFFF
        private const val BORDER_PRESSED = 0xF2FFFFFF.toInt()
    }
}
