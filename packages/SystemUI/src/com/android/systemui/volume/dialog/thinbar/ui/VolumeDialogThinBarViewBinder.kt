package com.android.systemui.volume.dialog.thinbar.ui

import android.animation.ValueAnimator
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.WindowManager
import androidx.dynamicanimation.animation.FloatValueHolder
import androidx.dynamicanimation.animation.SpringAnimation
import androidx.dynamicanimation.animation.SpringForce
import com.android.app.tracing.coroutines.launchInTraced
import com.android.app.tracing.coroutines.launchTraced
import com.android.systemui.res.R
import com.android.systemui.volume.dialog.dagger.scope.VolumeDialogScope
import com.android.systemui.volume.dialog.domain.interactor.VolumeDialogVisibilityInteractor
import com.android.systemui.volume.dialog.sliders.dagger.VolumeDialogSliderComponentCache
import com.android.systemui.volume.dialog.sliders.domain.interactor.VolumeDialogSlidersInteractor
import com.android.systemui.volume.dialog.sliders.ui.viewmodel.VolumeDialogSliderStateModel
import com.android.systemui.volume.dialog.sliders.ui.viewmodel.VolumeDialogSliderViewModel
import com.android.systemui.volume.dialog.thinbar.domain.VolumeDialogThinBarInteractor
import com.android.systemui.volume.dialog.ui.binder.ViewBinder
import com.android.systemui.volume.dialog.ui.viewmodel.VolumeDialogViewModel
import javax.inject.Inject
import kotlin.math.abs
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.onEach

private const val MIN_VISIBLE_CHANGE = 0.002f
private const val FADE_STIFFNESS = 500f
private const val FADE_DAMPING = 1f
private const val VALUE_STIFFNESS = 500f
private const val VALUE_DAMPING = 1f

@OptIn(ExperimentalCoroutinesApi::class)
@VolumeDialogScope
class VolumeDialogThinBarViewBinder
@Inject
constructor(
    private val thinBarInteractor: VolumeDialogThinBarInteractor,
    private val slidersInteractor: VolumeDialogSlidersInteractor,
    private val visibilityInteractor: VolumeDialogVisibilityInteractor,
    private val dialogViewModel: VolumeDialogViewModel,
    private val sliderComponentCache: VolumeDialogSliderComponentCache,
) : ViewBinder {

    override fun CoroutineScope.bind(view: View) {
        val bar: VolumeDialogThinBarView = view.findViewById(R.id.volume_dialog_thin_bar) ?: return
        if (!thinBarInteractor.isEnabled.value) {
            bar.visibility = View.GONE
            return
        }

        val pillBackground: View = view.requireViewById(R.id.volume_dialog_background)
        val mainSlider: View = view.requireViewById(R.id.volume_dialog_main_slider_container)
        val topSection: View = view.requireViewById(R.id.volume_dialog_top_section_container)
        val bottomSection: View = view.requireViewById(R.id.volume_dialog_bottom_section_container)
        val floatingSliders: View =
            view.requireViewById(R.id.volume_dialog_floating_sliders_container)

        val parts: List<View> =
            listOf(pillBackground, mainSlider, topSection, bottomSection, floatingSliders)

        fun updateSide() {
            val gravity = (view.rootView.layoutParams as? WindowManager.LayoutParams)?.gravity
            bar.isOnLeft =
                if (gravity != null && gravity != Gravity.NO_GRAVITY) {
                    val absGravity = Gravity.getAbsoluteGravity(gravity, view.layoutDirection)
                    (absGravity and Gravity.HORIZONTAL_GRAVITY_MASK) == Gravity.LEFT
                } else {
                    thinBarInteractor.isOnLeft.value xor
                        (view.layoutDirection == View.LAYOUT_DIRECTION_RTL)
                }
        }
        updateSide()

        fun apply(fraction: Float) {
            val shown = fraction.coerceIn(0f, 1f)
            bar.alpha = 1f - ramp(shown, 0f, 0.35f)
            val panelAlpha = ramp(shown, 0.15f, 1f)
            parts.forEach { it.alpha = panelAlpha }
        }

        fun settle(fraction: Float) {
            val isPill = fraction >= 0.5f
            bar.alpha = if (isPill) 0f else 1f
            bar.visibility = if (isPill) View.INVISIBLE else View.VISIBLE
            parts.forEach {
                it.alpha = if (isPill) 1f else 0f
                it.visibility = if (isPill) View.VISIBLE else View.INVISIBLE
            }
        }

        val spring =
            SpringAnimation(FloatValueHolder(0f))
                .setSpring(
                    SpringForce()
                        .setStiffness(FADE_STIFFNESS)
                        .setDampingRatio(FADE_DAMPING)
                )
                .setMinimumVisibleChange(MIN_VISIBLE_CHANGE)
                .addUpdateListener { _, value, _ -> apply(value) }
                .addEndListener { _, canceled, value, _ -> if (!canceled) settle(value) }

        bar.setOnClickListener {
            visibilityInteractor.resetDismissTimeout()
            thinBarInteractor.setPill(true)
        }

        val levelSpring =
            SpringAnimation(FloatValueHolder(0f))
                .setSpring(
                    SpringForce()
                        .setStiffness(VALUE_STIFFNESS)
                        .setDampingRatio(VALUE_DAMPING)
                )
                .setMinimumVisibleChange(MIN_VISIBLE_CHANGE)
                .addUpdateListener { _, value, _ -> bar.level = value }

        var sliderViewModel: VolumeDialogSliderViewModel? = null
        var sliderState: VolumeDialogSliderStateModel? = null

        slidersInteractor.sliders
            .map { it.slider }
            .distinctUntilChanged()
            .flatMapLatest { type ->
                val viewModel = sliderComponentCache.get(type).sliderViewModel()
                sliderViewModel = viewModel
                viewModel.state
            }
            .onEach { state ->
                sliderState = state
                val range = state.valueRange
                val span = range.endInclusive - range.start
                val level = if (span > 0f) (state.value - range.start) / span else 0f
                if (view.alpha == 0f || !ValueAnimator.areAnimatorsEnabled()) {
                    levelSpring.cancel()
                    levelSpring.setStartValue(level)
                    bar.level = level
                } else {
                    levelSpring.animateToFinalPosition(level)
                }
            }
            .launchInTraced("VDTBVB#sliderState", this)

        val touchSlop = ViewConfiguration.get(view.context).scaledTouchSlop
        var downY = 0f
        var startY = 0f
        var startValue = 0f
        var isDragging = false

        bar.setOnTouchListener { touched, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    downY = event.rawY
                    isDragging = false
                    visibilityInteractor.resetDismissTimeout()
                }
                MotionEvent.ACTION_MOVE -> {
                    val state = sliderState
                    if (!isDragging && state != null && !state.isDisabled &&
                        abs(event.rawY - downY) > touchSlop
                    ) {
                        isDragging = true
                        startY = event.rawY
                        startValue = state.value
                        touched.parent?.requestDisallowInterceptTouchEvent(true)
                        thinBarInteractor.setPill(true)
                    }
                    if (isDragging && state != null) {
                        val range = state.valueRange
                        val track = mainSlider.height.toFloat().coerceAtLeast(1f)
                        val span = range.endInclusive - range.start
                        val value =
                            (startValue + (startY - event.rawY) / track * span)
                                .coerceIn(range.start, range.endInclusive)
                        sliderViewModel?.setStreamVolume(value, true)
                    }
                }
                MotionEvent.ACTION_UP -> {
                    if (!isDragging) touched.performClick()
                    isDragging = false
                }
                MotionEvent.ACTION_CANCEL -> isDragging = false
            }
            true
        }

        launchTraced("VDTBVB#addTouchableBounds") { dialogViewModel.addTouchableBounds(bar) }

        thinBarInteractor.isOnLeft
            .onEach { updateSide() }
            .launchInTraced("VDTBVB#isOnLeft", this)

        val layoutListener =
            View.OnLayoutChangeListener { _, _, _, _, _, _, _, _, _ -> updateSide() }
        bar.addOnLayoutChangeListener(layoutListener)

        thinBarInteractor.isPill
            .onEach { isPill ->
                updateSide()
                val target = if (isPill) 1f else 0f
                if (view.alpha == 0f || !ValueAnimator.areAnimatorsEnabled()) {
                    spring.cancel()
                    spring.setStartValue(target)
                    settle(target)
                } else {
                    bar.visibility = View.VISIBLE
                    parts.forEach { it.visibility = View.VISIBLE }
                    spring.animateToFinalPosition(target)
                }
            }
            .launchInTraced("VDTBVB#isPill", this)

        launchTraced("VDTBVB#spring") {
            try {
                awaitCancellation()
            } finally {
                bar.removeOnLayoutChangeListener(layoutListener)
                spring.cancel()
                levelSpring.cancel()
            }
        }
    }

    private fun ramp(x: Float, start: Float, end: Float): Float =
        ((x - start) / (end - start)).coerceIn(0f, 1f)
}
