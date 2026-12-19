package org.videolan.vlc.gui.video

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.util.AttributeSet
import android.view.View
import org.videolan.vlc.gui.helpers.resolveVlcAccentColor
import org.videolan.vlc.gui.helpers.resolveVlcAccentSoftColor

/**
 * Lightweight studio waveform + progress track rendered inside the Home hero card.
 * Draws crisp accent waveform bars up to the elapsed segment, a solid accent line
 * to the thumb dot, and a subtle translucent unplayed track to the right edge.
 */
class HomeWaveformProgressView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : View(context, attrs, defStyleAttr) {

    var progress: Int = 0
        set(value) {
            val clamped = value.coerceIn(0, max)
            if (field != clamped) {
                field = clamped
                invalidate()
            }
        }

    var max: Int = 1000
        set(value) {
            field = value.coerceAtLeast(1)
            invalidate()
        }

    private val barPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        strokeCap = Paint.Cap.ROUND
    }
    private val linePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        strokeCap = Paint.Cap.ROUND
    }
    private val thumbPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val haloPaint = Paint(Paint.ANTI_ALIAS_FLAG)

    // Deterministic compact studio waveform envelope (normalized 0.15..1.0)
    private val waveHeights = floatArrayOf(
        0.22f, 0.30f, 0.25f, 0.45f, 0.62f, 0.40f, 0.78f, 0.56f, 0.90f, 0.68f,
        0.48f, 0.85f, 0.98f, 0.72f, 0.54f, 0.82f, 0.60f, 0.42f, 0.75f, 0.50f,
        0.38f, 0.64f, 0.46f, 0.32f, 0.52f, 0.28f, 0.22f
    )

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0f || h <= 0f) return

        val density = resources.displayMetrics.density
        val pad = 5f * density
        val usableW = (w - pad * 2f).coerceAtLeast(1f)
        val cy = h / 2f
        val fraction = (progress.toFloat() / max.toFloat()).coerceIn(0f, 1f)
        val thumbX = pad + usableW * fraction

        val accent = context.resolveVlcAccentColor()
        val accentSoft = context.resolveVlcAccentSoftColor()

        // Base unplayed track
        linePaint.color = 0x38FFFFFF
        linePaint.strokeWidth = 3f * density
        canvas.drawLine(pad, cy, w - pad, cy, linePaint)

        // Subtle waveform bars on the left half of the track
        val waveEndX = pad + usableW * 0.54f
        val step = (waveEndX - pad) / waveHeights.size
        barPaint.strokeWidth = (2.1f * density).coerceAtLeast(2f)
        val maxHalfH = (h * 0.44f).coerceAtLeast(4f * density)

        for (i in waveHeights.indices) {
            val x = pad + i * step + step * 0.5f
            val halfH = waveHeights[i] * maxHalfH
            barPaint.color = if (x <= thumbX) accent else 0x45FFFFFF
            canvas.drawLine(x, cy - halfH, x, cy + halfH, barPaint)
        }

        // Solid played accent track overlapping the line cleanly up to thumb dot
        if (thumbX > pad) {
            linePaint.color = accent
            linePaint.strokeWidth = 3.2f * density
            canvas.drawLine(pad, cy, thumbX, cy, linePaint)
        }

        // Soft glowing thumb halo + crisp accent thumb dot
        haloPaint.color = accentSoft
        canvas.drawCircle(thumbX, cy, 7.5f * density, haloPaint)
        thumbPaint.color = accent
        canvas.drawCircle(thumbX, cy, 4.2f * density, thumbPaint)
    }
}
