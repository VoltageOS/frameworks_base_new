package com.android.systemui.volume.dialog.sliders.dagger

import com.android.systemui.volume.dialog.dagger.scope.VolumeDialogScope
import com.android.systemui.volume.dialog.sliders.domain.model.VolumeDialogSliderType
import javax.inject.Inject

@VolumeDialogScope
class VolumeDialogSliderComponentCache
@Inject
constructor(private val factory: VolumeDialogSliderComponent.Factory) {

    private val components = mutableMapOf<VolumeDialogSliderType, VolumeDialogSliderComponent>()

    fun get(type: VolumeDialogSliderType): VolumeDialogSliderComponent =
        components.getOrPut(type) { factory.create(type) }
}
