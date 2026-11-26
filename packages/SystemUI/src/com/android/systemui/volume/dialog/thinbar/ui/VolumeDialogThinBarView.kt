package com.android.systemui.volume.dialog.thinbar.ui

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.util.AttributeSet
import android.view.View
import android.widget.Button
import com.android.systemui.res.R

class VolumeDialogThinBarView
@JvmOverloads
constructor(context: Context, attrs: AttributeSet? = null) : View(context, attrs) {

    private val barWidth = resources.getDimension(R.dimen.volume_dialog_thin_bar_width)
    private val barHeight = resources.getDimension(R.dimen.volume_dialog_thin_bar_height)
    private val trackCorner = resources.getDimension(R.dimen.volume_dialog_thin_bar_track_corner)
    private val innerCorner = resources.getDimension(R.dimen.volume_dialog_thin_bar_inner_corner)
    private val handleWidth = resources.getDimension(R.dimen.volume_dialog_thin_bar_handle_width)
    private val handleHeight = resources.getDimension(R.dimen.volume_dialog_thin_bar_handle_height)
    private val handleGap = resources.getDimension(R.dimen.volume_dialog_thin_bar_handle_gap)

    private val activePaint =
        Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = context.getColor(com.android.internal.R.color.materialColorPrimary)
        }
    private val inactivePaint =
        Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color =
                context.getColor(com.android.internal.R.color.materialColorSurfaceContainerHighest)
        }

    private val thin = RectF()
    private val rect = RectF()
    private val part = RectF()
    private val trackTarget = RectF()
    private val path = Path()
    private val radii = FloatArray(8)

    var level: Float = 0f
        set(value) {
            val clamped = value.coerceIn(0f, 1f)
            if (field != clamped) {
                field = clamped
                invalidate()
            }
        }

    var progress: Float = 0f
        set(value) {
            if (field != value) {
                field = value
                invalidate()
            }
        }

    var isOnLeft: Boolean = false
        set(value) {
            if (field != value) {
                field = value
                invalidate()
            }
        }

    fun setTarget(track: RectF) {
        if (trackTarget != track) {
            trackTarget.set(track)
            invalidate()
        }
    }

    fun trackAt(out: RectF) {
        updateThin()
        if (trackTarget.isEmpty) out.set(thin) else lerpRect(thin, trackTarget, progress, out)
    }

    fun thinAt(out: RectF) {
        updateThin()
        out.set(thin)
    }

    fun morphAt(): Float {
        updateThin()
        val span = trackTarget.width() - thin.width()
        if (trackTarget.isEmpty || span <= 0f) return 0f
        return (lerp(thin.width(), trackTarget.width(), progress) - thin.width()) / span
    }

    override fun getAccessibilityClassName(): CharSequence = Button::class.java.name

    override fun onDraw(canvas: Canvas) {
        trackAt(rect)
        if (rect.width() <= 0f || rect.height() <= 0f) return
        val k = morphAt().coerceIn(0f, 1f)
        val outer = lerp(rect.width() / 2f, trackCorner, k).coerceIn(0f, rect.width() / 2f)
        if (k <= 0.05f) {
            val cut = rect.bottom - rect.height() * level
            path.reset()
            path.addRoundRect(rect, outer, outer, Path.Direction.CW)
            canvas.save()
            canvas.clipPath(path)
            canvas.drawRect(rect.left, rect.top, rect.right, cut, inactivePaint)
            canvas.drawRect(rect.left, cut, rect.right, rect.bottom, activePaint)
            canvas.restore()
            return
        }
        val h = rect.height()
        val thumb = handleHeight * k
        val gap = handleGap * k
        val inner = lerp(rect.width() / 2f, innerCorner, k)
        val center = thumb / 2f + level * (h - thumb)
        val activeSize = (center - thumb / 2f - gap).coerceAtLeast(0f)
        val inactiveSize = (h - center - thumb / 2f - gap).coerceAtLeast(0f)
        if (inactiveSize > 0f) {
            part.set(rect.left, rect.top, rect.right, rect.top + inactiveSize)
            drawPart(canvas, outer, if (activeSize > 0f) inner else outer, inactivePaint)
        }
        if (activeSize > 0f) {
            part.set(rect.left, rect.bottom - activeSize, rect.right, rect.bottom)
            drawPart(canvas, if (inactiveSize > 0f) inner else outer, outer, activePaint)
        }
        val handle = rect.width() + (handleWidth - trackTarget.width()) * k
        val handleTop = rect.bottom - center - thumb / 2f
        part.set(
            rect.centerX() - handle / 2f,
            handleTop,
            rect.centerX() + handle / 2f,
            handleTop + thumb,
        )
        canvas.drawRoundRect(part, thumb / 2f, thumb / 2f, activePaint)
    }

    private fun drawPart(canvas: Canvas, top: Float, bottom: Float, paint: Paint) {
        val limit = minOf(part.width(), part.height()) / 2f
        val t = top.coerceIn(0f, limit)
        val b = bottom.coerceIn(0f, limit)
        radii[0] = t
        radii[1] = t
        radii[2] = t
        radii[3] = t
        radii[4] = b
        radii[5] = b
        radii[6] = b
        radii[7] = b
        path.reset()
        path.addRoundRect(part, radii, Path.Direction.CW)
        canvas.drawPath(path, paint)
    }

    private fun updateThin() {
        val w = width.toFloat()
        val h = height.toFloat()
        val thinWidth = minOf(barWidth, w)
        val thinHeight = minOf(barHeight, h)
        val thinTop = (h - thinHeight) / 2f
        val thinLeft = if (isOnLeft) 0f else (w - thinWidth).coerceAtLeast(0f)
        thin.set(thinLeft, thinTop, thinLeft + thinWidth, thinTop + thinHeight)
    }

    private fun lerpRect(from: RectF, to: RectF, fraction: Float, out: RectF) {
        out.set(
            lerp(from.left, to.left, fraction),
            lerp(from.top, to.top, fraction),
            lerp(from.right, to.right, fraction),
            lerp(from.bottom, to.bottom, fraction),
        )
    }

    private fun lerp(start: Float, stop: Float, fraction: Float): Float =
        start + (stop - start) * fraction
}
