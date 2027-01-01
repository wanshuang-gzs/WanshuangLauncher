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

    init {
        holder.addCallback(this)
        isFocusable = true
        isFocusableInTouchMode = true
        setOnKeyListener { _, keyCode, event ->
            when (event.action) {
                KeyEvent.ACTION_DOWN -> InputSender.sendKey(keyCode, true)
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
        InputSender.sendScreenSize(width, height)
    }

    override fun surfaceDestroyed(h: SurfaceHolder) {
        onLog?.invoke("Surface 已销毁")
    }
}
