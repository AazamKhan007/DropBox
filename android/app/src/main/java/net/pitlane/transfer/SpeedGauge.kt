package net.pitlane.transfer

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Typeface
import android.view.View
import java.util.Locale
import kotlin.math.ceil
import kotlin.math.log2
import kotlin.math.pow

class SpeedGauge(context: Context) : View(context) {
    var speed = 0.0
        set(value) { field = value.coerceAtLeast(0.0); invalidate() }
    private val pen = Paint(Paint.ANTI_ALIAS_FLAG)
    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val scale = resources.displayMetrics.density
        val radius = (width / 2f - 25 * scale).coerceIn(1f, (height * .54f).coerceAtLeast(1f))
        val cx = width / 2f
        val cy = height * 0.54f
        val oval = RectF(cx - radius, cy - radius * .68f, cx + radius, cy + radius * .68f)
        pen.style = Paint.Style.STROKE
        pen.strokeWidth = 7 * scale
        pen.strokeCap = Paint.Cap.ROUND
        pen.color = Color.rgb(52, 54, 64)
        canvas.drawArc(oval, 150f, 240f, false, pen)
        val maximum = 250 * 2.0.pow(ceil(log2((speed / 250).coerceAtLeast(1.0))))
        pen.color = Color.rgb(255, 74, 54)
        if (speed > 0) canvas.drawArc(oval, 150f, (240 * speed / maximum).toFloat(), false, pen)
        pen.style = Paint.Style.FILL
        pen.textAlign = Paint.Align.CENTER
        pen.typeface = Typeface.create("sans-serif-condensed", Typeface.BOLD)
        pen.textSize = 64 * scale
        pen.color = Color.rgb(244, 243, 241)
        canvas.drawText(String.format(Locale.US, "%.1f", speed), cx, cy + 8 * scale, pen)
        pen.textSize = 13 * scale
        pen.typeface = Typeface.create("sans-serif", Typeface.NORMAL)
        pen.color = Color.rgb(166, 169, 176)
        canvas.drawText("MB/s", cx, cy + 35 * scale, pen)
        pen.textSize = 11 * scale
        canvas.drawText("0", oval.left + 12 * scale, oval.bottom + 10 * scale, pen)
        canvas.drawText(maximum.toInt().toString(), oval.right - 12 * scale, oval.bottom + 10 * scale, pen)
    }
}
