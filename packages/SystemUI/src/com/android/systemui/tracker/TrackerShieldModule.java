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

package com.android.systemui.tracker;

import com.android.systemui.qs.QsEventLogger;
import com.android.systemui.qs.pipeline.shared.TileSpec;
import com.android.systemui.qs.shared.model.TileCategory;
import com.android.systemui.qs.tileimpl.QSTileImpl;
import com.android.systemui.qs.tiles.TrackerShieldTile;
import com.android.systemui.qs.tiles.base.shared.model.QSTileConfig;
import com.android.systemui.qs.tiles.base.shared.model.QSTileUIConfig;
import com.android.systemui.res.R;

import dagger.Binds;
import dagger.Module;
import dagger.Provides;
import dagger.multibindings.IntoMap;
import dagger.multibindings.StringKey;

/** Registers the tracker shield master switch as a quick settings tile. */
@Module
public abstract class TrackerShieldModule {

    @Binds
    @IntoMap
    @StringKey(TrackerShieldTile.TILE_SPEC)
    public abstract QSTileImpl<?> bindTrackerShieldTile(TrackerShieldTile tile);

    @Provides
    @IntoMap
    @StringKey(TrackerShieldTile.TILE_SPEC)
    public static QSTileConfig provideTrackerShieldTileConfig(QsEventLogger uiEventLogger) {
        return new QSTileConfig(
                TileSpec.create(TrackerShieldTile.TILE_SPEC),
                new QSTileUIConfig.Resource(
                        R.drawable.ic_qs_tracker_shield,
                        R.string.quick_settings_tracker_shield_label),
                uiEventLogger.getNewInstanceId(),
                TileCategory.PRIVACY);
    }
}
