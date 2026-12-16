/*
 * SPDX-FileCopyrightText: 2026 HanaSkys
 * SPDX-License-Identifier: Apache-2.0
 */

package com.xiaomi.settings.gamespace

import android.content.Context
import android.graphics.Canvas
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Shader
import android.util.AttributeSet
import android.view.View
import com.xiaomi.settings.R

/** Minutes played per day (or per week): one bar each, the value above, the label below. */
class PlayTimeChartView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
) : View(context, attrs) {

    private val density = resources.displayMetrics.density
    private val sp = resources.displayMetrics.scaledDensity
    private val bar = Paint(Paint.ANTI_ALIAS_FLAG)
    private val empty = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xFF2A1822.toInt() }
    private val valuePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xFFCDBBC4.toInt()
        textSize = 11 * sp
        textAlign = Paint.Align.CENTER
        typeface = resources.getFont(R.font.hanita_rajdhani)
    }
    private val labelPaint = Paint(valuePaint).apply { color = 0xFFB9A6B0.toInt(); textSize = 12 * sp }
    private val rect = RectF()

    private var minutes = IntArray(0)
    private var labels = emptyList<String>()

    fun set(minutes: IntArray, labels: List<String>) {
        this.minutes = minutes
        this.labels = labels
        val desc = minutes.indices.joinToString(", ") { "${labels.getOrElse(it) { "" }} ${format(minutes[it])}" }
        contentDescription = desc
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        val n = minutes.size
        if (n == 0) return
        val top = valuePaint.textSize + 4 * density
        val bottom = height - labelPaint.textSize - 6 * density
        val slot = width.toFloat() / n
        val barW = minOf(26 * density, slot * 0.6f)
        val max = (minutes.maxOrNull() ?: 0).coerceAtLeast(1)
        bar.shader = LinearGradient(0f, top, 0f, bottom, 0xFFFF8FB4.toInt(), 0xFFB8285A.toInt(), Shader.TileMode.CLAMP)
        for (i in 0 until n) {
            val cx = slot * i + slot / 2
            val h = if (minutes[i] > 0) maxOf(4 * density, (bottom - top) * minutes[i] / max) else 3 * density
            rect.set(cx - barW / 2, bottom - h, cx + barW / 2, bottom)
            canvas.drawRoundRect(rect, 6 * density, 6 * density, if (minutes[i] > 0) bar else empty)
            if (minutes[i] > 0) canvas.drawText(format(minutes[i]), cx, rect.top - 4 * density, valuePaint)
            canvas.drawText(labels.getOrElse(i) { "" }, cx, height - 2 * density, labelPaint)
        }
    }

    private fun format(min: Int) = if (min >= 60) "${min / 60} h" else "$min m"
}
