package com.fiesta.obd

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Typeface
import android.view.View
import java.util.Locale
import kotlin.math.min

class GaugeView(context: Context, private val metric: Metric) : View(context) {
    var value: Double? = null
        set(v) {
            field = v
            contentDescription = "${metric.title}: ${text()} ${metric.unit}"
            invalidate()
        }

    private val arc = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeCap = Paint.Cap.ROUND }
    private val label = Paint(Paint.ANTI_ALIAS_FLAG).apply { textAlign = Paint.Align.CENTER }
    private val box = RectF()

    init { value = null }

    private fun text(): String {
        val v = value ?: return "—"
        return String.format(Locale("tr"), if (metric == Metric.VOLTAGE) "%.1f" else "%.0f", v)
    }

    override fun onDraw(canvas: Canvas) {
        val size = min(width.toFloat(), height * 1.1f)
        val cx = width / 2f
        val r = size * 0.38f
        val cy = height / 2f + r * 0.08f
        val warn = value.let { v -> v != null && metric.warnAt != null && v >= metric.warnAt }
        box.set(cx - r, cy - r, cx + r, cy + r)
        arc.strokeWidth = size * 0.045f
        arc.color = Colors.LINE
        canvas.drawArc(box, 150f, 240f, false, arc)
        value?.let {
            val share = ((it - metric.min) / (metric.max - metric.min)).coerceIn(0.0, 1.0).toFloat()
            arc.color = if (warn) Colors.BAD else Colors.ACCENT
            canvas.drawArc(box, 150f, 240f * share, false, arc)
        }
        label.typeface = Typeface.DEFAULT_BOLD
        label.color = if (value == null) Colors.DIM else if (warn) Colors.BAD else Colors.TEXT
        label.textSize = size * 0.19f
        canvas.drawText(text(), cx, cy + size * 0.05f, label)
        label.typeface = Typeface.DEFAULT
        label.color = Colors.DIM
        label.textSize = size * 0.075f
        canvas.drawText(metric.unit, cx, cy + size * 0.16f, label)
        label.textSize = size * 0.082f
        canvas.drawText(metric.title, cx, cy + r * 0.98f, label)
    }
}
