package com.wanshuang.runtime

import android.graphics.Color
import kotlin.math.roundToInt

/**
 * 游戏内悬浮层（虚拟按键 / 摇杆 / 中控中心 / 悬浮窗）的设计令牌。
 *
 * 配色跟随启动器 WebView 里设置的主题（localStorage 的 wsl_theme，由原生侧同步到
 * SharedPreferences "wsl" 的 uiTheme 键），启动器换什么颜色，游戏里就是什么颜色，
 * 不再固定成紫色。所有颜色都是 ARGB。
 */
object OverlayTheme {

    /** 当前主题名：default / steam / night / light / liquid / frosted。 */
    @JvmField var NAME: String = "default"
    /** 浅色面板（简约白）：文字、描边要换成深色。 */
    @JvmField var IS_LIGHT: Boolean = false

    @JvmField var ACCENT: Int = 0xFFA78BFA.toInt()
    @JvmField var ACCENT_HOVER: Int = 0xFFC4B5FD.toInt()
    /** 强调色上的文字/图标颜色（深色，保证对比度）。 */
    @JvmField var ACCENT_ON: Int = 0xFF0A0A12.toInt()
    /** 强调色的淡底（选中态、弱提示）。 */
    @JvmField var ACCENT_DIM: Int = 0x26A78BFA
    @JvmField var TEXT: Int = 0xFFF0F0F5.toInt()
    @JvmField var TEXT2: Int = 0xFFA0A0B0.toInt()
    @JvmField var TEXT3: Int = 0xFF606070.toInt()
    @JvmField var DANGER: Int = 0xFFF87171.toInt()
    @JvmField var WARNING: Int = 0xFFFBBF24.toInt()
    @JvmField var SUCCESS: Int = 0xFF34D399.toInt()

    /** 面板底色（中控卡片、编辑条、悬浮窗）。 */
    @JvmField var PANEL: Int = 0xF50E0E18.toInt()
    @JvmField var PANEL_BORDER: Int = 0x1FFFFFFF
    /** 面板里的次级块（统计条目、分段轨道）。 */
    @JvmField var TILE: Int = 0x0DFFFFFF
    @JvmField var TILE_BORDER: Int = 0x14FFFFFF
    /** 次要按钮。 */
    @JvmField var CONTROL: Int = 0x12FFFFFF
    @JvmField var CONTROL_BORDER: Int = 0x1FFFFFFF
    @JvmField var CONTROL_RIPPLE: Int = 0x26FFFFFF
    @JvmField var DIVIDER: Int = 0x14FFFFFF

    /** 虚拟按键的键帽底色：始终是深色玻璃，亮场景下也看得清。 */
    @JvmField var KEY_FACE: Int = 0xFF14161F.toInt()

    private data class Palette(
        val accent: Int,
        val accentHover: Int,
        val accentOn: Int,
        val text: Int,
        val text2: Int,
        val text3: Int,
        val danger: Int,
        val success: Int,
        val panel: Int,
        val panelBorder: Int,
        val tile: Int,
        val tileBorder: Int,
        val control: Int,
        val controlBorder: Int,
        val controlRipple: Int,
        val divider: Int,
        val light: Boolean
    )

    private val DARK = Palette(
        accent = 0xFFA78BFA.toInt(), accentHover = 0xFFC4B5FD.toInt(), accentOn = 0xFF0A0A12.toInt(),
        text = 0xFFF0F0F5.toInt(), text2 = 0xFFA0A0B0.toInt(), text3 = 0xFF606070.toInt(),
        danger = 0xFFF87171.toInt(), success = 0xFF34D399.toInt(),
        panel = 0xF50E0E18.toInt(), panelBorder = 0x1FFFFFFF,
        tile = 0x0DFFFFFF, tileBorder = 0x14FFFFFF,
        control = 0x12FFFFFF, controlBorder = 0x1FFFFFFF, controlRipple = 0x26FFFFFF,
        divider = 0x14FFFFFF, light = false
    )

    private val STEAM = DARK.copy(
        accent = 0xFF58A6FF.toInt(), accentHover = 0xFF79C0FF.toInt(),
        text = 0xFFF0F6FC.toInt(), text2 = 0xFF8B949E.toInt(), text3 = 0xFF484F58.toInt(),
        danger = 0xFFF85149.toInt(), success = 0xFF3FB950.toInt(),
        panel = 0xF5111920.toInt()
    )

    private val NIGHT = DARK.copy(
        accent = 0xFFC084FC.toInt(), accentHover = 0xFFD8B4FE.toInt(),
        panel = 0xF510101A.toInt()
    )

    private val LIGHT = Palette(
        accent = 0xFF2563EB.toInt(), accentHover = 0xFF3B82F6.toInt(), accentOn = 0xFFFFFFFF.toInt(),
        text = 0xFF0F172A.toInt(), text2 = 0xFF475569.toInt(), text3 = 0xFF94A3B8.toInt(),
        danger = 0xFFEF4444.toInt(), success = 0xFF22C55E.toInt(),
        // 浅色卡片用不透明底：游戏画面很花，半透明会透出按键轮廓，显得脏
        panel = 0xFFF5F5F7.toInt(), panelBorder = 0x14000000,
        tile = 0x08000000, tileBorder = 0x14000000,
        control = 0x0A000000, controlBorder = 0x1A000000, controlRipple = 0x1A000000,
        divider = 0x14000000, light = true
    )

    // 液态玻璃 / 毛玻璃：启动器里是透明底 + 白色强调，游戏里用半透明深色面板保证可读性
    private val LIQUID = DARK.copy(
        accent = 0xFFFFFFFF.toInt(), accentHover = 0xFFE0E0FF.toInt(),
        text = 0xFFFFFFFF.toInt(), text2 = 0xFFD0D0E0.toInt(), text3 = 0xFFA0A0B0.toInt(),
        danger = 0xFFFF7B7B.toInt(), success = 0xFF5BE8A0.toInt(),
        panel = 0xD90A0A12.toInt(), panelBorder = 0x1AFFFFFF
    )

    private val FROSTED = LIQUID.copy(panel = 0xE60C0C16.toInt())

    private fun paletteOf(name: String?): Palette = when (name?.lowercase()) {
        "steam" -> STEAM
        "night" -> NIGHT
        "light" -> LIGHT
        "liquid" -> LIQUID
        "frosted" -> FROSTED
        else -> DARK
    }

    /** 按启动器主题名切换整套令牌；未知主题回落到深空紫。 */
    @JvmStatic
    fun apply(name: String?) {
        val p = paletteOf(name)
        NAME = when (name?.lowercase()) {
            "steam", "night", "light", "liquid", "frosted" -> name.lowercase()
            else -> "default"
        }
        IS_LIGHT = p.light
        ACCENT = p.accent
        ACCENT_HOVER = p.accentHover
        ACCENT_ON = p.accentOn
        ACCENT_DIM = withAlpha(p.accent, 0.15f)
        TEXT = p.text
        TEXT2 = p.text2
        TEXT3 = p.text3
        DANGER = p.danger
        SUCCESS = p.success
        PANEL = p.panel
        PANEL_BORDER = p.panelBorder
        TILE = p.tile
        TILE_BORDER = p.tileBorder
        CONTROL = p.control
        CONTROL_BORDER = p.controlBorder
        CONTROL_RIPPLE = p.controlRipple
        DIVIDER = p.divider
    }

    /** 把颜色的透明度换成指定比例（0..1），其余通道不变。 */
    @JvmStatic
    fun withAlpha(color: Int, alpha: Float): Int {
        val a = (Color.alpha(color) * alpha.coerceIn(0f, 1f)).roundToInt()
        return (color and 0x00FFFFFF) or (a shl 24)
    }

    /** 两个颜色按 t（0..1）逐通道线性混合。 */
    @JvmStatic
    fun lerp(from: Int, to: Int, t: Float): Int {
        val k = t.coerceIn(0f, 1f)
        fun mix(a: Int, b: Int): Int = (a + (b - a) * k).roundToInt().coerceIn(0, 255)
        return Color.argb(
            mix(Color.alpha(from), Color.alpha(to)),
            mix(Color.red(from), Color.red(to)),
            mix(Color.green(from), Color.green(to)),
            mix(Color.blue(from), Color.blue(to))
        )
    }
}
