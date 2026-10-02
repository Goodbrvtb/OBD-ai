package com.example.obdaiscanner

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.util.AttributeSet
import android.view.View

/**
 * Лёгкий самодостаточный график временного ряда без внешних зависимостей.
 */
class LineChartView @JvmOverloads constructor(
    context: Context, attrs: AttributeSet? = null
) : View(context, attrs) {

    private val history = ArrayDeque<Double>()
    var maxPoints = 120
    var unit: String = ""

    private val linePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#1E88E5"); strokeWidth = 3f
        style = Paint.Style.STROKE
    }
    private val gridPaint = Paint().apply {
        color = Color.parseColor("#EEEEEE"); strokeWidth = 1f
    }
    private val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.GRAY; textSize = 24f
    }

    fun add(value: Double) {
        history.addLast(value)
        while (history.size > maxPoints) history.removeFirst()
        postInvalidate()
    }

    // ИСПРАВЛЕНИЕ: Этот метод перехватит вызовы с типом Float
    fun add(value: Float) {
        add(value.toDouble())
    }

    // ИСПРАВЛЕНИЕ: Этот метод перехватит старые вызовы addEntry (если они остались в коде)
    fun addEntry(value: Float) {
        add(value.toDouble())
    }

    fun addEntry(value: Double) {
        add(value)
    }

    fun clear() { history.clear(); postInvalidate() }



    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val w = width.toFloat(); val h = height.toFloat()
        val padL = 70f; val padR = 16f; val padT = 16f; val padB = 30f
        val gw = w - padL - padR; val gh = h - padT - padB

        // Сетка
        for (i in 0..4) {
            val y = padT + gh * i / 4f
            canvas.drawLine(padL, y, w - padR, y, gridPaint)
        }

        if (history.size < 2) {
            canvas.drawText("Нет данных...", padL, h / 2f, textPaint)
            return
        }

        val min = history.min(); val max = history.max()
        val range = if (max - min < 1e-9) 1.0 else max - min
        val yMin = min - range * 0.1
        val yMax = max + range * 0.1

        // Подписи min/max
        canvas.drawText("%.1f %s".format(max, unit), 6f, padT + 20f, textPaint)
        canvas.drawText("%.1f %s".format(min, unit), 6f, padT + gh, textPaint)

        // Линия
        val path = Path()
        history.forEachIndexed { i, v ->
            val x = padL + gw * i / (maxPoints - 1).toFloat()
            val y = padT + gh * (1f - ((v - yMin) / (yMax - yMin)).toFloat())
            if (i == 0) path.moveTo(x, y) else path.lineTo(x, y)
        }
        canvas.drawPath(path, linePaint)
    }
}
