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

package com.android.server.tracker;

import android.content.Context;
import android.content.pm.ComponentInfo;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.os.Bundle;
import android.util.Slog;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/** Finds tracker SDKs an app declares in its manifest. Never opens an APK or a dex file. */
public final class TrackerShieldScanner {
    private static final String TAG = "TrackerShieldScan";

    static final int FLAGS = PackageManager.GET_META_DATA
            | PackageManager.GET_ACTIVITIES
            | PackageManager.GET_SERVICES
            | PackageManager.GET_RECEIVERS
            | PackageManager.GET_PROVIDERS;

    public static final class Finding {
        public final int trackerId;
        public final String trackerName;
        public final String marker;
        public final int categories;

        Finding(int trackerId, String trackerName, String marker, int categories) {
            this.trackerId = trackerId;
            this.trackerName = trackerName;
            this.marker = marker;
            this.categories = categories;
        }
    }

    private TrackerShieldScanner() {
    }

    public static List<Finding> scan(Context context, TrackerShieldDb db, String packageName, int userId) {
        final List<Finding> findings = new ArrayList<>();
        if (db == null) {
            return findings;
        }
        final PackageInfo info;
        try {
            info = context.getPackageManager().getPackageInfoAsUser(packageName, FLAGS, userId);
        } catch (PackageManager.NameNotFoundException | RuntimeException e) {
            return findings;
        }
        if (info.applicationInfo == null) {
            return findings;
        }
        final Set<String> keys = new LinkedHashSet<>();
        final Bundle metaData = info.applicationInfo.metaData;
        if (metaData != null) {
            for (String key : metaData.keySet()) {
                final TrackerShieldDb.Marker marker = db.metaDataMarker(key);
                if (marker != null) {
                    keys.add(marker.trackerId + "|" + key);
                    findings.add(new Finding(marker.trackerId, marker.trackerName, key,
                            marker.categories));
                }
            }
        }
        final Set<String> components = new LinkedHashSet<>();
        addComponents(components, info.activities);
        addComponents(components, info.services);
        addComponents(components, info.receivers);
        addComponents(components, info.providers);
        for (String className : components) {
            final TrackerShieldDb.Marker marker = db.componentMarker(className);
            if (marker != null && keys.add(marker.trackerId + "|" + marker.value)) {
                findings.add(new Finding(marker.trackerId, marker.trackerName, marker.value,
                        marker.categories));
            }
        }
        return findings;
    }

    private static void addComponents(Set<String> out, ComponentInfo[] components) {
        if (components == null) {
            return;
        }
        for (ComponentInfo component : components) {
            if (component != null && component.name != null) {
                out.add(component.name);
            }
        }
    }

    static long[] versionOf(Context context, String packageName, int userId) {
        try {
            final PackageInfo info = context.getPackageManager().getPackageInfoAsUser(
                    packageName, 0, userId);
            return new long[] {info.getLongVersionCode(), info.lastUpdateTime};
        } catch (PackageManager.NameNotFoundException | RuntimeException e) {
            Slog.w(TAG, "no package info for " + packageName, e);
            return null;
        }
    }
}
