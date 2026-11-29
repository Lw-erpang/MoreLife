package app.morelife.ui

import android.view.MotionEvent
import app.morelife.carlife.CarLifeClient
import app.morelife.video.VideoEngine
import kotlin.math.min

/**
 * 把预览区上的触摸换算成源画面坐标，转发给 CarLife 发送端。
 *
 * 主界面和全屏页共用：两边预览尺寸不同，但换算规则必须完全一致，
 * 否则同一个触摸在两种视图里会落到不同位置。
 */
object PreviewTouch {

    fun forward(
        engine: VideoEngine?,
        client: CarLifeClient?,
        viewWidth: Int,
        viewHeight: Int,
        event: MotionEvent,
    ): Boolean {
        if (engine == null || client == null) return false
        val srcW = engine.sourceWidth
        val srcH = engine.sourceHeight
        if (srcW <= 0 || srcH <= 0 || viewWidth <= 0 || viewHeight <= 0) return false

        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN, MotionEvent.ACTION_UP, MotionEvent.ACTION_MOVE,
            MotionEvent.ACTION_POINTER_DOWN, MotionEvent.ACTION_POINTER_UP,
            -> Unit

            else -> return false
        }

        // 预览是等比 FIT 居中，先还原成画面内的坐标
        val scale = min(viewWidth.toFloat() / srcW, viewHeight.toFloat() / srcH)
        val drawW = srcW * scale
        val drawH = srcH * scale
        val offsetX = (viewWidth - drawW) / 2f
        val offsetY = (viewHeight - drawH) / 2f

        val pointerIndex = event.actionIndex.coerceAtLeast(0)
        val videoX = ((event.getX(pointerIndex) - offsetX) / scale).toInt().coerceIn(0, srcW - 1)
        val videoY = ((event.getY(pointerIndex) - offsetY) / scale).toInt().coerceIn(0, srcH - 1)

        val action = when (event.actionMasked) {
            MotionEvent.ACTION_DOWN, MotionEvent.ACTION_POINTER_DOWN -> 0
            MotionEvent.ACTION_UP, MotionEvent.ACTION_POINTER_UP -> 1
            else -> 2
        }
        client.sendTouch((pointerIndex shl 8) or action, videoX, videoY)
        return true
    }
}
