/*
 * SPDX-FileCopyrightText: 2026 HanaSkys
 * SPDX-License-Identifier: Apache-2.0
 */

package com.xiaomi.settings.gamespace

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.DashPathEffect
import android.graphics.Paint
import android.graphics.Path
import android.util.AttributeSet
import android.view.View
import android.view.animation.LinearInterpolator

/** The lobby's centerpiece: a sakura inside slowly turning rings. */
class SakuraEmblemView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
) : View(context, attrs) {

    private val pink = 0xFFFF5C93.toInt()
    private val light = 0xFFFFB3C9.toInt()
    private val outer = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE; color = pink; alpha = 46
    }
    private val segments = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE; color = pink; alpha = 90
    }
    private val inner = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE; color = light; alpha = 64
    }
    private val petal = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = pink; alpha = 217 }
    private val heart = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xFFFFE3EC.toInt() }
    private val petalPath = Path()
    private var angle = 0f

    private val spin = ValueAnimator.ofFloat(0f, 360f).apply {
        duration = 60_000L
        repeatCount = ValueAnimator.INFINITE
        interpolator = LinearInterpolator()
        addUpdateListener { angle = it.animatedValue as Float; invalidate() }
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        val r = minOf(w, h) / 2f
        val u = r / 150f   // the design is drawn on a 300 × 300 box
        outer.strokeWidth = 2 * u
        outer.pathEffect = DashPathEffect(floatArrayOf(4 * u, 10 * u), 0f)
        segments.strokeWidth = 10 * u
        segments.pathEffect = DashPathEffect(floatArrayOf(70 * u, 18 * u), 0f)
        inner.strokeWidth = 1.5f * u
        petalPath.reset()
        petalPath.moveTo(0f, -14 * u)
        petalPath.cubicTo(-18 * u, -34 * u, -16 * u, -58 * u, 0f, -66 * u)
        petalPath.cubicTo(16 * u, -58 * u, 18 * u, -34 * u, 0f, -14 * u)
        petalPath.close()
    }

    override fun onDraw(canvas: Canvas) {
        val cx = width / 2f
        val cy = height / 2f
        val u = minOf(width, height) / 300f
        canvas.save()
        canvas.rotate(angle, cx, cy)
        canvas.drawCircle(cx, cy, 138 * u, outer)
        canvas.restore()
        canvas.save()
        canvas.rotate(-angle * 0.6f, cx, cy)
        canvas.drawCircle(cx, cy, 112 * u, segments)
        canvas.restore()
        canvas.drawCircle(cx, cy, 86 * u, inner)
        canvas.save()
        canvas.translate(cx, cy)
        repeat(5) {
            canvas.drawPath(petalPath, petal)
            canvas.rotate(72f)
        }
        canvas.drawCircle(0f, 0f, 9 * u, heart)
        canvas.restore()
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        spin.start()
    }

    override fun onDetachedFromWindow() {
        spin.cancel()
        super.onDetachedFromWindow()
    }

    override fun onWindowVisibilityChanged(visibility: Int) {
        super.onWindowVisibilityChanged(visibility)
        if (visibility == VISIBLE) spin.resume() else spin.pause()
    }
}
