package com.example.csicollector

import android.graphics.Color
import android.graphics.Paint
import android.graphics.PorterDuff
import android.graphics.Typeface
import androidx.camera.effects.Frame
import java.util.concurrent.atomic.AtomicReference

internal class VideoClockOverlay(
    private val estimate: AtomicReference<ClockEstimate?>,
    private val realtimeCameraTimestamps: () -> Boolean,
    private val recordingEstimate: AtomicReference<ClockEstimate?>,
    private val collectorBootId: () -> Long?
) {
    private val background = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(190, 6, 20, 26)
    }
    private val label = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        typeface = Typeface.create(Typeface.MONOSPACE, Typeface.BOLD)
    }
    private val caption = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.rgb(143, 230, 219)
        typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
    }

    fun draw(frame: Frame): Boolean {
        val nowUs = ClockLabel.nowUs()
        val live = estimate.get()
        val held = recordingEstimate.get()
        val cameraFrameUs = frame.timestampNanos / 1000L
        val useCameraTime = realtimeCameraTimestamps() &&
            cameraFrameUs in (nowUs - 1_000_000L)..(nowUs + 100_000L)
        val framePhoneUs = if (useCameraTime) cameraFrameUs else nowUs
        val display = ClockLabel.recordingDisplay(live, held, collectorBootId(), nowUs, framePhoneUs, useCameraTime)
        if (display.fresh && live != null && held != null) recordingEstimate.set(live)
        val time = display.time
        val title = display.title

        val crop = frame.cropRect
        val rotated = frame.rotationDegrees % 180 != 0
        val outputWidth = (if (rotated) crop.height() else crop.width()).toFloat()
        val outputHeight = (if (rotated) crop.width() else crop.height()).toFloat()
        val unit = (outputWidth / 720f).coerceAtLeast(0.6f)
        val margin = 16f * unit
        val pad = 12f * unit
        label.textSize = 24f * unit
        caption.textSize = 13f * unit
        val badgeWidth = maxOf(label.measureText(time), caption.measureText(title)) + pad * 2f
        val badgeHeight = 64f * unit
        val x = -outputWidth / 2f + margin
        val y = -outputHeight / 2f + margin

        val canvas = frame.overlayCanvas
        canvas.drawColor(Color.TRANSPARENT, PorterDuff.Mode.CLEAR)
        canvas.save()
        canvas.translate(crop.exactCenterX(), crop.exactCenterY())
        canvas.rotate(-frame.rotationDegrees.toFloat())
        canvas.drawRoundRect(x, y, x + badgeWidth, y + badgeHeight,
            9f * unit, 9f * unit, background)
        canvas.drawText(title, x + pad, y + 23f * unit, caption)
        canvas.drawText(time, x + pad, y + 51f * unit, label)
        canvas.restore()
        return true
    }
}
