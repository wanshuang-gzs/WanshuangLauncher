package com.wanshuang.runtime

import android.content.Context
import android.util.AttributeSet
import android.view.KeyEvent
import android.view.Surface
import android.view.SurfaceHolder
import android.view.SurfaceView

/** 游戏渲染 Surface（触摸由 GameContainerView 统一处理，这里只负责渲染与物理键盘）。 */
class GameSurfaceView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null
) : SurfaceView(context, attrs), SurfaceHolder.Callback {

    var onSurfaceReady: ((Surface) -> Unit)? = null
    var onLog: ((String) -> Unit)? = null
    /** Surface 尺寸变化（已包含百分比分辨率缩放前的视图尺寸），由 GameActivity 负责下发游戏尺寸。 */
    var onSurfaceSizeChanged: ((Int, Int) -> Unit)? = null
    /** 物理键盘按下（非重复），用于按 T 时自动拉起软键盘。 */
    var onKeyDown: ((Int) -> Unit)? = null

    private val resendSize = Runnable { InputSender.resendScreenSize() }

    init {
        holder.addCallback(this)
        isFocusable = true
        isFocusableInTouchMode = true
        setOnKeyListener { _, keyCode, event ->
            when (event.action) {
                KeyEvent.ACTION_DOWN -> {
                    if (event.repeatCount == 0) onKeyDown?.invoke(keyCode)
                    InputSender.sendKey(keyCode, true)
                }
                KeyEvent.ACTION_UP -> InputSender.sendKey(keyCode, false)
                else -> false
            }
        }
    }

    override fun surfaceCreated(h: SurfaceHolder) {
        onLog?.invoke("Surface 已创建，绑定运行层")
        onSurfaceReady?.invoke(h.surface)
    }

    override fun surfaceChanged(h: SurfaceHolder, format: Int, width: Int, height: Int) {
        val cb = onSurfaceSizeChanged
        if (cb != null) cb(width, height) else InputSender.sendScreenSize(width, height)
        // 游戏窗口要等 JVM 起来才创建，而 native 里的尺寸标志只在窗口存在后才会被消费。
        // 多补发几次，保证窗口建好后的第一次事件轮询就能拿到真实尺寸（否则菜单按钮点不中）。
        removeCallbacks(resendSize)
        for (delay in RESEND_DELAYS) postDelayed(resendSize, delay)
    }

    override fun surfaceDestroyed(h: SurfaceHolder) {
        removeCallbacks(resendSize)
        onLog?.invoke("Surface 已销毁")
    }

    private companion object {
        val RESEND_DELAYS = longArrayOf(1500L, 4000L, 8000L, 15000L)
    }
}
