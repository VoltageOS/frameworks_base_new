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

package android.app.trackershield;

import android.app.trackershield.TrackerActivity;
import android.app.trackershield.TrackerAppTotal;
import android.app.trackershield.TrackerBlocked;
import android.app.trackershield.TrackerDayTotal;
import android.app.trackershield.TrackerEffectiveState;
import android.app.trackershield.TrackerMarker;
import android.app.trackershield.TrackerPermissionUse;
import android.app.trackershield.TrackerTotals;

/** @hide */
interface ITrackerShield {
    boolean isEnabled();

    int getDefaultProfile();

    /** 0 off, 1 observe, 2 block. Writes every key that defines the mode. */
    void setMode(int mode);

    TrackerActivity[] getActivity(String packageName);

    /**
     * Blocked endpoints for an app, from the store. The rows are best-effort (the resolver
     * keeps a bounded queue), the exact count comes from getTotals(): blocked <= observed and
     * lookups = observed, because a blocked lookup is also an observed one.
     */
    TrackerBlocked[] getBlocked(String packageName, int days);

    TrackerTotals getTotals(int days);

    TrackerDayTotal[] getDailySeries(int days);

    TrackerAppTotal[] getTopApps(int days, int limit);

    TrackerEffectiveState getEffectiveState();

    TrackerMarker[] getStaticFindings(String packageName);

    String[] getActivePackages();

    String[] getStaticPackages();

    long getPauseUntil(String packageName);

    TrackerPermissionUse[] getPermissionUsage(int days);

    int getProfile(String packageName);

    void setProfile(String packageName, int mode, int dnsMask);

    void setPauseUntil(String packageName, long pauseUntil);

    void setTrackerAllowed(String packageName, int trackerId, boolean allowed);

    int[] getAllowedTrackers(String packageName);

    void clearHistory(String packageName);

    boolean isStaticScanPartial(String packageName);
}
