package com.android.systemui.volume.dialog.thinbar.domain

import android.provider.Settings
import com.android.systemui.shared.settings.data.repository.SecureSettingsRepository
import com.android.systemui.volume.dialog.dagger.scope.VolumeDialogPlugin
import com.android.systemui.volume.dialog.dagger.scope.VolumeDialogPluginScope
import javax.inject.Inject
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn

@VolumeDialogPluginScope
class VolumeDialogThinBarInteractor
@Inject
constructor(
    @VolumeDialogPlugin coroutineScope: CoroutineScope,
    secureSettingsRepository: SecureSettingsRepository,
) {
    val isEnabled: StateFlow<Boolean> =
        secureSettingsRepository
            .intSetting(SETTING_KEY, 0)
            .map { it == 1 }
            .stateIn(coroutineScope, SharingStarted.Eagerly, false)

    val isOnLeft: StateFlow<Boolean> =
        secureSettingsRepository
            .intSetting(Settings.Secure.VOLUME_PANEL_ON_LEFT, 0)
            .map { it != 0 }
            .stateIn(coroutineScope, SharingStarted.Eagerly, false)

    private val mutableIsPill = MutableStateFlow(true)
    val isPill: StateFlow<Boolean> = mutableIsPill.asStateFlow()

    fun onDialogVisible() {
        mutableIsPill.value = !isEnabled.value
    }

    fun setPill(isPill: Boolean) {
        mutableIsPill.value = isPill
    }

    companion object {
        const val SETTING_KEY = "volume_panel_thin_bar"
    }
}
