package com.skipad.revive.daemon

import android.graphics.Rect

/**
 * 屏幕四角落几何区域定义。
 * 现代开屏广告的跳过按钮可能出现在左上、右上、左下、右下任意角落，
 * 因此所有位置启发式与局部截屏 OCR 均统一覆盖四个角，同时避开系统状态栏最顶沿与手势导航条。
 */
enum class ScreenCorner(val label: String) {
    TOP_LEFT("左上"),
    TOP_RIGHT("右上"),
    BOTTOM_LEFT("左下"),
    BOTTOM_RIGHT("右下")
}

object FourCornerGeometry {

    // 水平方向：左右各覆盖屏幕宽度的 40%
    private const val HORIZONTAL_BAND_RATIO = 0.40f

    // 垂直方向：
    // - 顶部覆盖 [2%, 25%]：覆盖常规顶角（小红书/高德/知乎/携程/12306）以及偏下的圆形跳过（酷安约 16%~20%）
    // - 底部覆盖 [66%, 98.5%]：同时覆盖贴底按钮（B站/中羽在线约 94%~97%）以及“底白条上方彩色区底角跳过”（约 68%~84%）
    private const val TOP_START_RATIO = 0.02f
    private const val TOP_END_RATIO = 0.25f
    private const val BOTTOM_START_RATIO = 0.66f
    private const val BOTTOM_END_RATIO = 0.985f

    /**
     * 判断一个控件矩形是否落在屏幕四个角落之一，且尺寸符合典型跳过按钮/倒计时徽章范围。
     * 条件：按钮宽高均大于最小可点击尺寸且不超过屏幕比例上限，中心点位于四个角落 ROI 内。
     */
    fun detectCorner(rect: Rect, screenW: Int, screenH: Int): ScreenCorner? {
        if (screenW <= 0 || screenH <= 0) return null
        val w = rect.width()
        val h = rect.height()
        if (w < 24 || h < 20) return null
        // 排除整行横幅或大面积广告图本身
        if (w > screenW * 0.42f || h > screenH * 0.12f) return null
        if (rect.left < -10 || rect.top < -10 || rect.right > screenW + 10 || rect.bottom > screenH + 10) {
            return null
        }

        val cx = rect.centerX().toFloat()
        val cy = rect.centerY().toFloat()

        val inLeft = cx <= screenW * HORIZONTAL_BAND_RATIO
        val inRight = cx >= screenW * (1f - HORIZONTAL_BAND_RATIO)
        val inTop = cy >= screenH * TOP_START_RATIO && cy <= screenH * TOP_END_RATIO
        val inBottom = cy >= screenH * BOTTOM_START_RATIO && cy <= screenH * BOTTOM_END_RATIO

        return when {
            inTop && inRight -> ScreenCorner.TOP_RIGHT
            inTop && inLeft -> ScreenCorner.TOP_LEFT
            inBottom && inRight -> ScreenCorner.BOTTOM_RIGHT
            inBottom && inLeft -> ScreenCorner.BOTTOM_LEFT
            else -> null
        }
    }

    /**
     * 计算用于局部截屏 OCR 兜底的四个角落裁剪矩形（均限制在屏幕边界内）。
     * 返回顺序按现实中开屏跳过按钮的出现概率从高到低排列：右上 -> 右下 -> 左上 -> 左下。
     */
    fun cornerCropRects(screenW: Int, screenH: Int): List<Pair<ScreenCorner, Rect>> {
        val leftEnd = (screenW * HORIZONTAL_BAND_RATIO).toInt().coerceIn(1, screenW)
        val rightStart = (screenW * (1f - HORIZONTAL_BAND_RATIO)).toInt().coerceIn(0, screenW - 1)
        val topStart = (screenH * TOP_START_RATIO).toInt().coerceIn(0, screenH - 1)
        val topEnd = (screenH * TOP_END_RATIO).toInt().coerceIn(topStart + 1, screenH)
        val bottomStart = (screenH * BOTTOM_START_RATIO).toInt().coerceIn(0, screenH - 1)
        val bottomEnd = (screenH * BOTTOM_END_RATIO).toInt().coerceIn(bottomStart + 1, screenH)

        return listOf(
            ScreenCorner.TOP_RIGHT to Rect(rightStart, topStart, screenW, topEnd),
            ScreenCorner.BOTTOM_RIGHT to Rect(rightStart, bottomStart, screenW, bottomEnd),
            ScreenCorner.TOP_LEFT to Rect(0, topStart, leftEnd, topEnd),
            ScreenCorner.BOTTOM_LEFT to Rect(0, bottomStart, leftEnd, bottomEnd)
        )
    }
}
