package com.ramnotes.ram_notes

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.Shader
import kotlin.math.PI
import kotlin.math.asin
import kotlin.math.roundToInt
import kotlin.math.sin

/**
 * Shared color-by-remaining-percentage palette and 2-minute-per-wave renderer
 * used across the notification (Concept B, draining right-to-left with Red at 0% on left),
 * the TimerSetterActivity editor header (Concept E2), and the compact 4x1 home widget (Concept W1).
 *
 * Every full up-down wave cycle (peak + trough) represents exactly 2 minutes.
 * Pure Android Canvas/Path — zero external dependencies.
 */
object TimerColorWave {

    const val MINUTES_PER_WAVE = 2f

    const val COLOR_RED = 0xFFEF4444.toInt()     // 0%   (0–10%)
    const val COLOR_ORANGE = 0xFFF97316.toInt()  // 10%  (10–25%)
    const val COLOR_AMBER = 0xFFFACC15.toInt()   // 28%  (25–45%)
    const val COLOR_GREEN = 0xFF22C55E.toInt()   // 52%  (45–70%)
    const val COLOR_TEAL = 0xFF14B8A6.toInt()    // 76%  (70–85%)
    const val COLOR_BLUE = 0xFF3B82F6.toInt()    // 100% (85–100%)

    private val PERCENT_STOPS: List<Pair<Float, Int>> = listOf(
        0.00f to COLOR_RED,
        0.10f to COLOR_ORANGE,
        0.28f to COLOR_AMBER,
        0.52f to COLOR_GREEN,
        0.76f to COLOR_TEAL,
        1.00f to COLOR_BLUE
    )

    /**
     * Number of full up-down waves for a given duration where 1 wave = 2 minutes.
     */
    fun waveCountForMinutes(totalMinutes: Float): Float =
        totalMinutes.coerceAtLeast(0.5f) / MINUTES_PER_WAVE

    /**
     * Smoothly maps remaining-time fraction [0f, 1f] to an ARGB color:
     * 0% Red -> 10% Orange -> 28% Amber -> 52% Green -> 76% Teal -> 100% Blue.
     */
    fun colorForRemainingFraction(remainingFraction: Float): Int {
        val f = remainingFraction.coerceIn(0f, 1f)
        if (f <= PERCENT_STOPS.first().first) return PERCENT_STOPS.first().second
        for (i in 1 until PERCENT_STOPS.size) {
            val (prevFrac, prevColor) = PERCENT_STOPS[i - 1]
            val (curFrac, curColor) = PERCENT_STOPS[i]
            if (f <= curFrac) {
                val t = (f - prevFrac) / (curFrac - prevFrac)
                return mixColor(prevColor, curColor, t)
            }
        }
        return PERCENT_STOPS.last().second
    }

    fun zoneIdForFraction(remainingFraction: Float): String = when {
        remainingFraction < 0.10f -> "red"
        remainingFraction < 0.25f -> "orange"
        remainingFraction < 0.45f -> "amber"
        remainingFraction < 0.70f -> "green"
        remainingFraction < 0.85f -> "teal"
        else -> "blue"
    }

    fun zoneNameForFraction(remainingFraction: Float): String = when {
        remainingFraction < 0.10f -> "Red"
        remainingFraction < 0.25f -> "Orange"
        remainingFraction < 0.45f -> "Amber"
        remainingFraction < 0.70f -> "Green"
        remainingFraction < 0.85f -> "Teal"
        else -> "Blue"
    }

    fun zoneLabelForFraction(remainingFraction: Float): String = when {
        remainingFraction < 0.10f -> "0–10%"
        remainingFraction < 0.25f -> "10–25%"
        remainingFraction < 0.45f -> "25–45%"
        remainingFraction < 0.70f -> "45–70%"
        remainingFraction < 0.85f -> "70–85%"
        else -> "85–100%"
    }

    /**
     * Normalized waveform sample in [-1f, 1f] where every full up-down cycle = 2 minutes.
     * Uses a subtle rounded-peak / crisp-trough blend matching the hand-drawn wave style.
     */
    fun waveNormalizedY(tNorm: Float, totalMinutes: Float): Float {
        val t = tNorm.coerceIn(0f, 1f)
        val cycles = waveCountForMinutes(totalMinutes) * t
        val phi = (2.0 * PI * cycles).toFloat()
        val s = sin(phi)
        val tri = ((2.0 / PI) * asin(s.coerceIn(-1f, 1f).toDouble())).toFloat()
        return 0.60f * s + 0.40f * tri
    }

    fun withAlpha(argb: Int, alpha: Float): Int {
        val a = (alpha.coerceIn(0f, 1f) * 255f).roundToInt().coerceIn(0, 255)
        return (a shl 24) or (argb and 0x00FFFFFF)
    }

    fun mixColor(fromArgb: Int, toArgb: Int, t: Float): Int {
        val c = t.coerceIn(0f, 1f)
        val a = lerpInt((fromArgb ushr 24) and 0xFF, (toArgb ushr 24) and 0xFF, c)
        val r = lerpInt((fromArgb ushr 16) and 0xFF, (toArgb ushr 16) and 0xFF, c)
        val g = lerpInt((fromArgb ushr 8) and 0xFF, (toArgb ushr 8) and 0xFF, c)
        val b = lerpInt(fromArgb and 0xFF, toArgb and 0xFF, c)
        return (a shl 24) or (r shl 16) or (g shl 8) or b
    }

    fun readableTextColor(baseColor: Int, isDark: Boolean): Int =
        if (isDark) mixColor(baseColor, Color.WHITE, 0.34f)
        else mixColor(baseColor, 0xFF0F172A.toInt(), 0.28f)

    private fun lerpInt(a: Int, b: Int, t: Float): Int =
        (a + (b - a) * t).roundToInt().coerceIn(0, 255)

    private fun sampleCountForWaves(waves: Float): Int =
        (waves * 18f).roundToInt().coerceIn(220, 1400)

    private fun adaptiveStrokeWidth(width: Float, waves: Float, baseWidth: Float): Float {
        val pxPerWave = width / waves.coerceAtLeast(1f)
        return minOf(baseWidth, (pxPerWave * 0.22f).coerceAtLeast(1.3f))
    }

    private data class WaveGeometryKey(
        val widthBits: Int,
        val heightBits: Int,
        val padYBits: Int,
        val minutesBits: Int
    )

    private class WaveGeometry(
        val strokePath: Path,
        val areaPath: Path
    )

    private data class GradientKey(
        val widthBits: Int,
        val alphaBits: Int
    )

    private data class PillBitmapKey(
        val width: Int,
        val height: Int,
        val radiusBits: Int,
        val fillColor: Int,
        val strokeColor: Int,
        val strokeWidthBits: Int
    )

    private data class RoundRectKey(
        val widthBits: Int,
        val heightBits: Int,
        val radiusBits: Int
    )

    private val geometryCache = object : LinkedHashMap<WaveGeometryKey, WaveGeometry>(8, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<WaveGeometryKey, WaveGeometry>?): Boolean =
            size > 8
    }
    private val gradientCache = object : LinkedHashMap<GradientKey, LinearGradient>(16, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<GradientKey, LinearGradient>?): Boolean =
            size > 16
    }
    private val pillCache = object : LinkedHashMap<PillBitmapKey, Bitmap>(16, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<PillBitmapKey, Bitmap>?): Boolean =
            size > 16
    }
    private val roundRectCache = object : LinkedHashMap<RoundRectKey, Path>(4, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<RoundRectKey, Path>?): Boolean =
            size > 4
    }

    /**
     * Right-to-left remaining-percentage gradient (cached by width + alpha):
     * x = 0 (left edge) = 0% remaining (Red)
     * x = width (right edge) = 100% remaining (Blue)
     * Draining right -> left removes cool colors first and finishes in Red on the left.
     */
    private fun buildRightToLeftPercentGradient(
        width: Float,
        alpha: Float,
        sampleCount: Int = 16
    ): LinearGradient {
        val safeW = width.coerceAtLeast(1f)
        val key = GradientKey(safeW.toBits(), alpha.toBits())
        synchronized(gradientCache) {
            gradientCache[key]?.let { return it }
            val colors = IntArray(sampleCount + 1)
            val positions = FloatArray(sampleCount + 1)
            for (i in 0..sampleCount) {
                val pos = i.toFloat() / sampleCount.toFloat()
                colors[i] = withAlpha(colorForRemainingFraction(pos), alpha)
                positions[i] = pos
            }
            val grad = LinearGradient(0f, 0f, safeW, 0f, colors, positions, Shader.TileMode.CLAMP)
            gradientCache[key] = grad
            return grad
        }
    }

    /**
     * Builds and caches both stroke & closed area paths in a single trig pass.
     */
    private fun getOrBuildWaveGeometry(
        width: Float,
        height: Float,
        padY: Float,
        totalMinutes: Float
    ): WaveGeometry {
        val key = WaveGeometryKey(width.toBits(), height.toBits(), padY.toBits(), totalMinutes.toBits())
        synchronized(geometryCache) {
            geometryCache[key]?.let { return it }
            val strokePath = Path()
            val areaPath = Path()
            val midY = height / 2f
            val maxAmp = (midY - padY).coerceAtLeast(4f)
            val samples = sampleCountForWaves(waveCountForMinutes(totalMinutes))
            areaPath.moveTo(0f, height)
            for (i in 0..samples) {
                val t = i.toFloat() / samples.toFloat()
                val x = t * width
                val y = midY - waveNormalizedY(t, totalMinutes) * maxAmp
                if (i == 0) strokePath.moveTo(x, y) else strokePath.lineTo(x, y)
                areaPath.lineTo(x, y)
            }
            areaPath.lineTo(width, height)
            areaPath.close()
            val geom = WaveGeometry(strokePath, areaPath)
            geometryCache[key] = geom
            return geom
        }
    }

    private fun getOrBuildRoundRectPath(width: Float, height: Float, cornerRadiusPx: Float): Path {
        val key = RoundRectKey(width.toBits(), height.toBits(), cornerRadiusPx.toBits())
        synchronized(roundRectCache) {
            roundRectCache[key]?.let { return it }
            val path = Path().apply {
                addRoundRect(RectF(0f, 0f, width, height), cornerRadiusPx, cornerRadiusPx, Path.Direction.CW)
            }
            roundRectCache[key] = path
            return path
        }
    }

    /**
     * Renders Concept B for the notification card:
     * Wavy area wash + glowing crest with 1 full wave per 2 minutes, draining right -> left
     * with Red (0%) anchored on the left and Blue (100%) on the right.
     */
    fun renderNotificationWaveWashBitmap(
        width: Int,
        height: Int,
        remainingFraction: Float,
        totalMinutes: Float,
        isDark: Boolean
    ): Bitmap {
        val w = width.coerceAtLeast(1)
        val h = height.coerceAtLeast(1)
        val wf = w.toFloat()
        val hf = h.toFloat()
        val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bmp)
        canvas.drawColor(Color.TRANSPARENT)

        val frac = remainingFraction.coerceIn(0f, 1f)
        val waves = waveCountForMinutes(totalMinutes)
        val padY = hf * 0.16f
        val geom = getOrBuildWaveGeometry(wf, hf, padY, totalMinutes)
        val strokePath = geom.strokePath
        val crestWidth = adaptiveStrokeWidth(wf, waves, (hf * 0.036f).coerceAtLeast(2.6f))

        // Subtle ghost track across the full card width
        val ghostPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = adaptiveStrokeWidth(wf, waves, (hf * 0.024f).coerceAtLeast(1.8f))
            strokeJoin = Paint.Join.ROUND
            strokeCap = Paint.Cap.ROUND
            color = if (isDark) 0x2694A3B8 else 0x2E64748B
        }
        canvas.drawPath(strokePath, ghostPaint)

        if (frac <= 0.002f) return bmp

        val fillRight = frac * wf
        val edgeColor = colorForRemainingFraction(frac)

        canvas.save()
        canvas.clipRect(0f, 0f, fillRight, hf)

        // Area fill beneath the wave curve using the right-to-left % spectrum
        val areaPath = geom.areaPath
        val areaPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.FILL
            shader = buildRightToLeftPercentGradient(wf, if (isDark) 0.34f else 0.25f)
        }
        canvas.drawPath(areaPath, areaPaint)

        // Soft outer glow under the wave crest (scales down cleanly when many waves are shown)
        val glowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = (crestWidth * 2.1f).coerceAtLeast(2.6f)
            strokeJoin = Paint.Join.ROUND
            strokeCap = Paint.Cap.ROUND
            shader = buildRightToLeftPercentGradient(wf, if (isDark) 0.22f else 0.14f)
        }
        canvas.drawPath(strokePath, glowPaint)

        // Crisp glowing wave crest stroke
        val crestPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = crestWidth
            strokeJoin = Paint.Join.ROUND
            strokeCap = Paint.Cap.ROUND
            shader = buildRightToLeftPercentGradient(wf, 0.96f)
        }
        canvas.drawPath(strokePath, crestPaint)

        canvas.restore()

        // Crisp vertical draining edge bar tinted to the exact live remaining-percentage color
        val edgeWidth = (wf * 0.006f).coerceIn(2.8f, 5.0f)
        val edgePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.FILL
            color = withAlpha(edgeColor, 0.96f)
        }
        canvas.drawRect((fillRight - edgeWidth).coerceAtLeast(0f), 0f, fillRight, hf, edgePaint)

        return bmp
    }

    /**
     * Renders Concept E2 header wave ribbon for TimerSetterActivity.
     * Shows the exact number of 2-minute waves for the selected duration
     * over the full right-to-left % spectrum (Red 0% left -> Blue 100% right).
     */
    fun renderEditorHeaderWaveBitmap(
        width: Int,
        height: Int,
        durationMinutes: Int,
        isDark: Boolean
    ): Bitmap {
        val w = width.coerceAtLeast(1)
        val h = height.coerceAtLeast(1)
        val wf = w.toFloat()
        val hf = h.toFloat()
        val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bmp)
        canvas.drawColor(Color.TRANSPARENT)

        // Gentle horizontal ambient wash echoing Red (0%) -> Blue (100%)
        val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.FILL
            shader = buildRightToLeftPercentGradient(wf, if (isDark) 0.14f else 0.09f)
        }
        canvas.drawRect(0f, 0f, wf, hf, bgPaint)

        val safeMinutes = durationMinutes.coerceAtLeast(1).toFloat()
        val waves = waveCountForMinutes(safeMinutes)
        val padY = hf * 0.14f
        val strokePath = getOrBuildWaveGeometry(wf, hf, padY, safeMinutes).strokePath

        val wavePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = adaptiveStrokeWidth(wf, waves, (hf * 0.042f).coerceAtLeast(2.4f))
            strokeJoin = Paint.Join.ROUND
            strokeCap = Paint.Cap.ROUND
            shader = buildRightToLeftPercentGradient(wf, if (isDark) 0.76f else 0.62f)
        }
        canvas.drawPath(strokePath, wavePaint)

        // Subtle bottom divider rule echoing the right-to-left % spectrum
        val rulePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.FILL
            shader = buildRightToLeftPercentGradient(wf, if (isDark) 0.50f else 0.38f)
        }
        canvas.drawRect(0f, hf - 2f, wf, hf, rulePaint)

        return bmp
    }

    /**
     * Renders Concept W1 background wave for the compact 4x1 home screen timer widget.
     * Rounded-rect clipped inside the bitmap so every launcher respects the widget's 20dp corners.
     */
    fun renderWidgetWaveBitmap(
        width: Int,
        height: Int,
        cornerRadiusPx: Float,
        remainingFraction: Float,
        totalMinutes: Float,
        hasActiveCountdown: Boolean,
        isDark: Boolean
    ): Bitmap {
        val w = width.coerceAtLeast(1)
        val h = height.coerceAtLeast(1)
        val wf = w.toFloat()
        val hf = h.toFloat()
        val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bmp)
        canvas.drawColor(Color.TRANSPARENT)

        val clipPath = getOrBuildRoundRectPath(wf, hf, cornerRadiusPx)
        canvas.save()
        canvas.clipPath(clipPath)

        val waves = waveCountForMinutes(totalMinutes)
        val padY = hf * 0.16f
        val geom = getOrBuildWaveGeometry(wf, hf, padY, totalMinutes)
        val strokePath = geom.strokePath
        val crestWidth = adaptiveStrokeWidth(wf, waves, (hf * 0.036f).coerceAtLeast(2.4f))

        if (!hasActiveCountdown) {
            val idlePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                style = Paint.Style.STROKE
                strokeWidth = adaptiveStrokeWidth(wf, waves, (hf * 0.028f).coerceAtLeast(2f))
                strokeJoin = Paint.Join.ROUND
                strokeCap = Paint.Cap.ROUND
                shader = buildRightToLeftPercentGradient(wf, if (isDark) 0.28f else 0.22f)
            }
            canvas.drawPath(strokePath, idlePaint)
            canvas.restore()
            return bmp
        }

        val frac = remainingFraction.coerceIn(0f, 1f)
        val fillRight = frac * wf
        val edgeColor = colorForRemainingFraction(frac)

        // Ghost wave for drained right-hand side
        val ghostPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = adaptiveStrokeWidth(wf, waves, (hf * 0.024f).coerceAtLeast(1.8f))
            strokeJoin = Paint.Join.ROUND
            strokeCap = Paint.Cap.ROUND
            color = if (isDark) 0x2494A3B8 else 0x2864748B
        }
        canvas.drawPath(strokePath, ghostPaint)

        if (frac > 0.002f) {
            canvas.save()
            canvas.clipRect(0f, 0f, fillRight, hf)

            val areaPath = geom.areaPath
            val areaPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                style = Paint.Style.FILL
                shader = buildRightToLeftPercentGradient(wf, if (isDark) 0.30f else 0.22f)
            }
            canvas.drawPath(areaPath, areaPaint)

            val crestPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                style = Paint.Style.STROKE
                strokeWidth = crestWidth
                strokeJoin = Paint.Join.ROUND
                strokeCap = Paint.Cap.ROUND
                shader = buildRightToLeftPercentGradient(wf, 0.92f)
            }
            canvas.drawPath(strokePath, crestPaint)

            canvas.restore()

            val edgeWidth = (wf * 0.006f).coerceIn(2.6f, 4.6f)
            val edgePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                style = Paint.Style.FILL
                color = withAlpha(edgeColor, 0.92f)
            }
            canvas.drawRect((fillRight - edgeWidth).coerceAtLeast(0f), 0f, fillRight, hf, edgePaint)
        }

        canvas.restore()
        return bmp
    }

    /**
     * Renders a compact rounded pill bitmap for RemoteViews widget buttons so each pill
     * has crisp rounded borders across all Android launchers.
     */
    fun renderRoundedPillBitmap(
        width: Int,
        height: Int,
        cornerRadiusPx: Float,
        fillColor: Int,
        strokeColor: Int,
        strokeWidthPx: Float
    ): Bitmap {
        val w = width.coerceAtLeast(2)
        val h = height.coerceAtLeast(2)
        val key = PillBitmapKey(w, h, cornerRadiusPx.toBits(), fillColor, strokeColor, strokeWidthPx.toBits())
        synchronized(pillCache) {
            pillCache[key]?.let { if (!it.isRecycled) return it }
            val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
            val canvas = Canvas(bmp)
            val half = strokeWidthPx / 2f
            val rect = RectF(half, half, w - half, h - half)

            val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                style = Paint.Style.FILL
                color = fillColor
            }
            canvas.drawRoundRect(rect, cornerRadiusPx, cornerRadiusPx, fillPaint)

            if (strokeWidthPx > 0f && Color.alpha(strokeColor) > 0) {
                val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                    style = Paint.Style.STROKE
                    strokeWidth = strokeWidthPx
                    color = strokeColor
                }
                canvas.drawRoundRect(rect, cornerRadiusPx, cornerRadiusPx, strokePaint)
            }
            pillCache[key] = bmp
            return bmp
        }
    }
}
