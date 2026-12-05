package com.luminapro.cam.ui

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.util.AttributeSet
import android.view.View
import com.luminapro.cam.model.GridMode
import kotlin.math.abs

class CameraOverlayView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null
) : View(context, attrs) {

    var gridMode: GridMode = GridMode.RULE_OF_THIRDS
        set(value) { field = value; invalidate() }

    var showHorizon: Boolean = true
        set(value) { field = value; invalidate() }

    var showHistogram: Boolean = false
        set(value) { field = value; invalidate() }

    var accentColor: Int = Color.parseColor("#FFD60A")
        set(value) { field = value; invalidate() }

    var rollDegrees: Float = 0f
        set(value) { field = value; invalidate() }

    private var histR = IntArray(64)
    private var histG = IntArray(64)
    private var histB = IntArray(64)

    private val gridPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(90, 255, 255, 255)
        strokeWidth = 1.5f
    }

    private val horizonPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        strokeWidth = 3f
        strokeCap = Paint.Cap.ROUND
    }

    private val histBgPaint = Paint().apply {
        color = Color.argb(150, 14, 14, 18)
    }

    private val histRPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.argb(155, 255, 69, 58); style = Paint.Style.FILL }
    private val histGPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.argb(155, 48, 209, 88); style = Paint.Style.FILL }
    private val histBPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.argb(155, 10, 132, 255); style = Paint.Style.FILL }

    private val pathR = Path()
    private val pathG = Path()
    private val pathB = Path()

    fun updateHistogram(r: IntArray, g: IntArray, b: IntArray) {
        histR = r
        histG = g
        histB = b
        if (showHistogram) postInvalidate()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val w = width.toFloat()
        val h = height.toFloat()

        when (gridMode) {
            GridMode.RULE_OF_THIRDS -> {
                canvas.drawLine(w / 3f, 0f, w / 3f, h, gridPaint)
                canvas.drawLine(2f * w / 3f, 0f, 2f * w / 3f, h, gridPaint)
                canvas.drawLine(0f, h / 3f, w, h / 3f, gridPaint)
                canvas.drawLine(0f, 2f * h / 3f, w, 2f * h / 3f, gridPaint)
            }
            GridMode.GOLDEN_RATIO -> {
                val p1 = 0.382f
                val p2 = 0.618f
                canvas.drawLine(w * p1, 0f, w * p1, h, gridPaint)
                canvas.drawLine(w * p2, 0f, w * p2, h, gridPaint)
                canvas.drawLine(0f, h * p1, w, h * p1, gridPaint)
                canvas.drawLine(0f, h * p2, w, h * p2, gridPaint)
            }
            GridMode.OFF -> {}
        }

        if (showHorizon) {
            val isLevel = abs(rollDegrees) < 1.5f
            horizonPaint.color = if (isLevel) accentColor else Color.argb(180, 255, 255, 255)
            val cx = w / 2f
            val cy = h / 2f
            val lineLen = w * 0.14f

            canvas.save()
            canvas.rotate(-rollDegrees.coerceIn(-45f, 45f), cx, cy)
            canvas.drawLine(cx - lineLen, cy, cx - 14f, cy, horizonPaint)
            canvas.drawLine(cx + 14f, cy, cx + lineLen, cy, horizonPaint)
            if (isLevel) {
                canvas.drawLine(cx - 10f, cy, cx + 10f, cy, horizonPaint)
            }
            canvas.restore()
        }

        if (showHistogram) {
            val boxW = w * 0.34f
            val boxH = boxW * 0.48f
            val left = w - boxW - 20f
            val top = 20f
            canvas.drawRoundRect(left, top, left + boxW, top + boxH, 14f, 14f, histBgPaint)

            val maxVal = maxOf(
                histR.maxOrNull() ?: 1,
                histG.maxOrNull() ?: 1,
                histB.maxOrNull() ?: 1,
                1
            ).toFloat()

            drawChannel(canvas, histR, pathR, histRPaint, left, top, boxW, boxH, maxVal)
            drawChannel(canvas, histG, pathG, histGPaint, left, top, boxW, boxH, maxVal)
            drawChannel(canvas, histB, pathB, histBPaint, left, top, boxW, boxH, maxVal)
        }
    }

    private fun drawChannel(
        canvas: Canvas,
        bins: IntArray,
        path: Path,
        paint: Paint,
        left: Float,
        top: Float,
        boxW: Float,
        boxH: Float,
        maxVal: Float
    ) {
        path.reset()
        val bottom = top + boxH - 6f
        val usableH = boxH - 12f
        val step = (boxW - 12f) / (bins.size - 1)
        path.moveTo(left + 6f, bottom)
        for (i in bins.indices) {
            val x = left + 6f + i * step
            val y = bottom - (bins[i] / maxVal).coerceIn(0f, 1f) * usableH
            path.lineTo(x, y)
        }
        path.lineTo(left + boxW - 6f, bottom)
        path.close()
        canvas.drawPath(path, paint)
    }
}
