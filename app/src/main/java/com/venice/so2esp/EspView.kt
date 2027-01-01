package com.venice.so2esp

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.view.View
import com.google.mediapipe.tasks.components.containers.NormalizedLandmark

class EspView(ctx: Context) : View(ctx) {

    @Volatile private var poses: List<List<NormalizedLandmark>> = emptyList()
    @Volatile private var info: String = "ждём данные"

    @Volatile var cropLeft = 0f
    @Volatile var cropWidth = 1f
    @Volatile var cropTop = 0f
    @Volatile var cropHeight = 1f

    private val d = resources.displayMetrics.density

    private val line = Paint().apply {
        color = Color.CYAN; style = Paint.Style.STROKE
        strokeWidth = 3f * d; isAntiAlias = true
    }
    private val box = Paint().apply {
        color = Color.GREEN; style = Paint.Style.STROKE
        strokeWidth = 2f * d; isAntiAlias = true
    }
    private val border = Paint().apply {
        color = Color.MAGENTA; style = Paint.Style.STROKE
        strokeWidth = 3f * d
    }
    private val txt = Paint().apply {
        color = Color.YELLOW; textSize = 13f * d; isAntiAlias = true
    }
    private val bg = Paint().apply { color = Color.argb(170, 0, 0, 0) }

    private val links = arrayOf(
        intArrayOf(11,12), intArrayOf(11,13), intArrayOf(13,15),
        intArrayOf(12,14), intArrayOf(14,16), intArrayOf(11,23),
        intArrayOf(12,24), intArrayOf(23,24), intArrayOf(23,25),
        intArrayOf(25,27), intArrayOf(24,26), intArrayOf(26,28)
    )

    fun setPoses(p: List<List<NormalizedLandmark>>) { poses = p; postInvalidate() }
    fun setInfo(s: String) { info = s; postInvalidate() }

    private fun mx(x: Float) = (cropLeft + x * cropWidth) * width
    private fun my(y: Float) = (cropTop + y * cropHeight) * height

    override fun onDraw(c: Canvas) {
        super.onDraw(c)
        val w = width.toFloat(); val h = height.toFloat()

        c.drawRect(1f, 1f, w - 1f, h - 1f, border)
        c.drawRect(8f * d, 8f * d, 8f * d + txt.measureText(info) + 16f * d,
            8f * d + txt.textSize + 12f * d, bg)
        c.drawText(info, 16f * d, 8f * d + txt.textSize + 2f * d, txt)

        for (p in poses) {
            if (p.size < 29) continue
            var minX = w; var minY = h; var maxX = 0f; var maxY = 0f
            for (lm in p) {
                if (lm.visibility().orElse(0f) < 0.4f) continue
                val x = mx(lm.x()); val y = my(lm.y())
                if (x < minX) minX = x; if (x > maxX) maxX = x
                if (y < minY) minY = y; if (y > maxY) maxY = y
            }
            if (maxX - minX < 10f) continue
            if (maxX - minX > w * 0.45f) continue
            c.drawRect(minX, minY, maxX, maxY, box)
            for (l in links) {
                val a = p[l[0]]; val b = p[l[1]]
                if (a.visibility().orElse(0f) < 0.4f || b.visibility().orElse(0f) < 0.4f) continue
                c.drawLine(mx(a.x()), my(a.y()), mx(b.x()), my(b.y()), line)
            }
        }
    }
}
