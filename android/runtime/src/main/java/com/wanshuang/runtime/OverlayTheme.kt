package com.wanshuang.runtime

import android.graphics.Color
import kotlin.math.roundToInt

/**
 * 游戏内悬浮层（虚拟按键 / 摇杆 / 中控中心）的设计令牌。
 *
 * 配色与启动器 WebView 界面的「深空紫」主题保持一致：深色玻璃 + 紫色强调，
 * 保证从启动器进游戏时观感连贯。所有颜色都是 ARGB。
 */
object OverlayTheme {
    @JvmField val ACCENT: Int = 0xFFA78BFA.toInt()
    @JvmField val ACCENT_HOVER: Int = 0xFFC4B5FD.toInt()
    /** 强调色上的文字/图标颜色（深色，保证对比度）。 */
    @JvmField val ACCENT_ON: Int = 0xFF0A0A12.toInt()
    @JvmField val TEXT: Int = 0xFFF0F0F5.toInt()
    @JvmField val TEXT2: Int = 0xFFA0A0B0.toInt()
    @JvmField val TEXT3: Int = 0xFF606070.toInt()
    @JvmField val DANGER: Int = 0xFFF87171.toInt()
    @JvmField val WARNING: Int = 0xFFFBBF24.toInt()
    /** 面板底色（近黑的深蓝紫）。 */
    @JvmField val PANEL: Int = 0xFF0E0E18.toInt()
    /** 虚拟按键的键帽底色。 */
    @JvmField val KEY_FACE: Int = 0xFF14161F.toInt()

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
