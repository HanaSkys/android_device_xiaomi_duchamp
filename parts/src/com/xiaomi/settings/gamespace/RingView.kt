/*
 * SPDX-FileCopyrightText: 2026 HanaSkys
 * SPDX-License-Identifier: Apache-2.0
 */

package com.xiaomi.settings.gamespace

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.SweepGradient
import android.util.AttributeSet
import android.view.View
import com.xiaomi.settings.R

/**
 * Load ring of the game panel: a 270° track with a sakura gradient arc. The value
 * and the unit are drawn in the middle; the label sits under the ring in the layout.
 */
class RingView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
) : View(context, attrs) {

    private val density = resources.displayMetrics.density
    private val stroke = 6f * density
    private val box = RectF()
    private val accent = context.getColor(R.color.hub_ov_accent)
    private val deep = context.getColor(R.color.hub_ov_deep)

    private val track = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = stroke
        strokeCap = Paint.Cap.ROUND
        color = context.getColor(R.color.hub_ov_tile)
    }
    private val arc = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = stroke
        strokeCap = Paint.Cap.ROUND
    }
    private val valuePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textAlign = Paint.Align.CENTER
        color = context.getColor(R.color.hub_ov_text)
        textSize = 17f * resources.displayMetrics.scaledDensity
        typeface = resources.getFont(R.font.hanita_orbitron)
        setShadowLayer(4f, 0f, 0f, context.getColor(R.color.hub_ov_shadow))
    }
    private val unitPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textAlign = Paint.Align.CENTER
        color = context.getColor(R.color.hub_ov_sub)
        textSize = 10f * resources.displayMetrics.scaledDensity
        typeface = resources.getFont(R.font.hanita_rajdhani)
    }

    private var fraction = 0f
    private var value = "—"
    private var unit = ""

    /** [percent] fills the ring (0–100, null = empty); [text] and [unitText] go in the middle. */
    fun set(percent: Int?, text: String, unitText: String) {
        fraction = (percent ?: 0).coerceIn(0, 100) / 100f
        value = text
        unit = unitText
        contentDescription = "$text $unitText"
        invalidate()
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        val size = minOf(w, h) - stroke
        box.set((w - size) / 2, (h - size) / 2, (w + size) / 2, (h + size) / 2)
        // Deep pink at the start of the arc (135°), light pink at its end (270° later).
        arc.shader = SweepGradient(w / 2f, h / 2f,
            intArrayOf(deep, accent, accent), floatArrayOf(0f, 0.75f, 1f)).also {
            val m = android.graphics.Matrix()
            m.setRotate(START, w / 2f, h / 2f)
            it.setLocalMatrix(m)
        }
    }

    override fun onDraw(canvas: Canvas) {
        canvas.drawArc(box, START, SWEEP, false, track)
        if (fraction > 0f) canvas.drawArc(box, START, SWEEP * fraction, false, arc)
        val cx = width / 2f
        val cy = height / 2f
        canvas.drawText(value, cx, cy + valuePaint.textSize * 0.30f, valuePaint)
        canvas.drawText(unit, cx, cy + valuePaint.textSize * 0.30f + unitPaint.textSize * 1.25f, unitPaint)
    }

    companion object {
        private const val START = 135f
        private const val SWEEP = 270f
    }
}
