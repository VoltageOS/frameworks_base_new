/*
 * Copyright (C) 2026 VoltageOS
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *      http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package com.android.systemui.qs.tiles;

import android.app.trackershield.TrackerEffectiveState;
import android.app.trackershield.TrackerShieldManager;
import android.content.Intent;
import android.os.Handler;
import android.os.Looper;
import android.os.UserHandle;
import android.provider.Settings;
import android.service.quicksettings.Tile;
import android.widget.Switch;

import androidx.annotation.Nullable;

import com.android.internal.logging.MetricsLogger;
import com.android.internal.logging.nano.MetricsProto.MetricsEvent;
import com.android.systemui.animation.Expandable;
import com.android.systemui.dagger.qualifiers.Background;
import com.android.systemui.dagger.qualifiers.Main;
import com.android.systemui.plugins.ActivityStarter;
import com.android.systemui.plugins.FalsingManager;
import com.android.systemui.plugins.qs.QSTile.BooleanState;
import com.android.systemui.plugins.statusbar.StatusBarStateController;
import com.android.systemui.qs.QSHost;
import com.android.systemui.qs.QsEventLogger;
import com.android.systemui.qs.logging.QSLogger;
import com.android.systemui.qs.tileimpl.QSTileImpl;
import com.android.systemui.res.R;
import com.android.systemui.statusbar.policy.KeyguardStateController;
import com.android.systemui.util.settings.SecureSettings;
import com.android.systemui.util.settings.SettingObserver;

import javax.inject.Inject;

/**
 * Master switch for tracker blocking. One Click turns blocking on or off; the
 * "observe only" flag is not a second switch, because a tile that can be on while
 * nothing is enforced is a lie the user has no way to see through.
 */
public class TrackerShieldTile extends SecureQSTile<BooleanState> {

    public static final String TILE_SPEC = "tracker_shield";
    private static final long EFFECTIVE_REFRESH_DELAY_MS = 1500L;

    private final SettingObserver mEnabled;
    private final SettingObserver mObserveOnly;
    private boolean mListening;
    private boolean mEffectiveRequested;
    private TrackerEffectiveState mEffective;

    @Inject
    public TrackerShieldTile(
            QSHost host,
            QsEventLogger uiEventLogger,
            @Background Looper backgroundLooper,
            @Main Handler mainHandler,
            FalsingManager falsingManager,
            MetricsLogger metricsLogger,
            StatusBarStateController statusBarStateController,
            ActivityStarter activityStarter,
            QSLogger qsLogger,
            SecureSettings secureSettings,
            KeyguardStateController keyguardStateController
    ) {
        super(host, uiEventLogger, backgroundLooper, mainHandler, falsingManager, metricsLogger,
                statusBarStateController, activityStarter, qsLogger, keyguardStateController);
        mEnabled = new SettingObserver(secureSettings, mHandler,
                Settings.Secure.TRACKER_SHIELD_ENABLED, UserHandle.USER_SYSTEM) {
            @Override
            protected void handleValueChanged(int value, boolean observedChange) {
                refreshEffectiveState(0);
                handleRefreshState(value);
            }
        };
        mObserveOnly = new SettingObserver(secureSettings, mHandler,
                Settings.Secure.TRACKER_SHIELD_OBSERVE_ONLY, UserHandle.USER_SYSTEM) {
            @Override
            protected void handleValueChanged(int value, boolean observedChange) {
                refreshEffectiveState(0);
                handleRefreshState(value);
            }
        };
    }

    @Override
    public boolean isAvailable() {
        return TrackerShieldManager.getInstance() != null;
    }

    @Override
    public void handleSetListening(boolean listening) {
        super.handleSetListening(listening);
        if (mListening == listening) {
            return;
        }
        mListening = listening;
        if (listening) {
            mEffectiveRequested = false;
            refreshEffectiveState(0);
        }
        mEnabled.setListening(listening);
        mObserveOnly.setListening(listening);
    }

    @Override
    protected void handleDestroy() {
        super.handleDestroy();
        mEnabled.setListening(false);
        mObserveOnly.setListening(false);
    }

    @Override
    public Intent getLongClickIntent() {
        return new Intent(Intent.ACTION_MAIN)
                .setClassName("com.android.settings", "com.android.settings.SubSettings")
                .putExtra(":settings:show_fragment",
                        "com.android.settings.tracker.PrivacyHomeSettings")
                .putExtra(":settings:show_fragment_title",
                        mContext.getString(R.string.quick_settings_tracker_shield_label));
    }

    @Override
    public BooleanState newTileState() {
        BooleanState state = new BooleanState();
        state.handlesLongClick = true;
        return state;
    }

    @Override
    protected void handleClick(@Nullable Expandable expandable, boolean keyguardShowing) {
        if (checkKeyguard(expandable, keyguardShowing)) {
            return;
        }
        final TrackerShieldManager manager = TrackerShieldManager.getInstance();
        if (manager == null) {
            return;
        }
        // Ask the service what is true now: a cached copy that has not been refreshed yet would
        // pick the mode it was already in, and the tap would look like it did nothing.
        mHandler.post(() -> {
            final TrackerEffectiveState state = manager.getEffectiveState();
            final boolean blocking = state != null
                    && state.mode == TrackerShieldManager.MODE_BLOCK;
            manager.setMode(blocking
                    ? TrackerShieldManager.MODE_OBSERVE : TrackerShieldManager.MODE_BLOCK);
            mEffective = manager.getEffectiveState();
            mUiHandler.post(this::refreshState);
            refreshEffectiveState(EFFECTIVE_REFRESH_DELAY_MS);
        });
    }

    @Override
    public CharSequence getTileLabel() {
        return mContext.getString(R.string.quick_settings_tracker_shield_label);
    }

    @Override
    protected void handleUpdateState(BooleanState state, Object arg) {
        state.label = getTileLabel();
        state.icon = ResourceIcon.get(R.drawable.ic_qs_tracker_shield);
        state.expandedAccessibilityClassName = Switch.class.getName();
        state.contentDescription = state.label;

        if (mEffective == null && !mEffectiveRequested) {
            // Ask once per listening session; without this the refresh below would re-enter
            // handleUpdateState and post itself again while the manager is unavailable.
            mEffectiveRequested = true;
            refreshEffectiveState(0);
        }
        final int mode = mEffective == null
                ? TrackerShieldManager.MODE_OFF : mEffective.mode;
        final boolean blocking = mode == TrackerShieldManager.MODE_BLOCK;
        final boolean applied = mEffective != null && mEffective.applied;
        state.value = blocking;
        state.state = blocking ? Tile.STATE_ACTIVE : Tile.STATE_INACTIVE;
        state.secondaryLabel = mode == TrackerShieldManager.MODE_OFF
                ? null
                : mContext.getString(!applied
                        ? R.string.quick_settings_tracker_shield_not_applied
                        : blocking ? R.string.quick_settings_tracker_shield_blocking
                                : R.string.quick_settings_tracker_shield_observing);
        state.stateDescription = state.secondaryLabel;
    }

    private void refreshEffectiveState(long delayMs) {
        mHandler.removeCallbacks(mEffectiveRefresh);
        mHandler.postDelayed(mEffectiveRefresh, delayMs);
    }

    private final Runnable mEffectiveRefresh = () -> {
        final TrackerShieldManager manager = TrackerShieldManager.getInstance();
        mEffective = manager == null ? null : manager.getEffectiveState();
        mEffectiveRequested = false;
        refreshState();
    };

    @Override
    public int getMetricsCategory() {
        return MetricsEvent.VOLTAGE;
    }
}
