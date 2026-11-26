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

import android.annotation.Nullable;
import android.os.RemoteException;
import android.os.ServiceManager;
import android.util.Slog;

/** @hide */
public final class TrackerShieldManager {
    private static final String TAG = "TrackerShieldManager";
    public static final String SERVICE_NAME = "tracker_shield";

    public static final int MODE_OFF = 0;
    public static final int MODE_OBSERVE = 1;
    public static final int MODE_BLOCK = 2;

    private static TrackerShieldManager sInstance;

    private final ITrackerShield mService;

    private TrackerShieldManager(ITrackerShield service) {
        mService = service;
    }

    @Nullable
    public static synchronized TrackerShieldManager getInstance() {
        if (sInstance != null) {
            return sInstance;
        }
        final ITrackerShield service = ITrackerShield.Stub.asInterface(
                ServiceManager.getService(SERVICE_NAME));
        if (service == null) {
            Slog.w(TAG, "tracker shield service unavailable");
            return null;
        }
        sInstance = new TrackerShieldManager(service);
        return sInstance;
    }

    public boolean isEnabled() {
        try {
            return mService.isEnabled();
        } catch (RemoteException e) {
            return false;
        }
    }

    public int getDefaultProfile() {
        try {
            return mService.getDefaultProfile();
        } catch (RemoteException e) {
            return 0;
        }
    }

    public TrackerActivity[] getActivity(String packageName) {
        try {
            final TrackerActivity[] activity = mService.getActivity(packageName);
            return activity == null ? new TrackerActivity[0] : activity;
        } catch (RemoteException e) {
            return new TrackerActivity[0];
        }
    }

    public TrackerBlocked[] getBlocked(String packageName, int days) {
        try {
            final TrackerBlocked[] blocked = mService.getBlocked(packageName, days);
            return blocked == null ? new TrackerBlocked[0] : blocked;
        } catch (RemoteException e) {
            return new TrackerBlocked[0];
        }
    }

    public TrackerTotals getTotals(int days) {
        try {
            final TrackerTotals totals = mService.getTotals(days);
            return totals == null ? new TrackerTotals() : totals;
        } catch (RemoteException e) {
            return new TrackerTotals();
        }
    }

    public TrackerDayTotal[] getDailySeries(int days) {
        try {
            final TrackerDayTotal[] series = mService.getDailySeries(days);
            return series == null ? new TrackerDayTotal[0] : series;
        } catch (RemoteException e) {
            return new TrackerDayTotal[0];
        }
    }

    public TrackerAppTotal[] getTopApps(int days, int limit) {
        try {
            final TrackerAppTotal[] apps = mService.getTopApps(days, limit);
            return apps == null ? new TrackerAppTotal[0] : apps;
        } catch (RemoteException e) {
            return new TrackerAppTotal[0];
        }
    }

    public TrackerEffectiveState getEffectiveState() {
        try {
            final TrackerEffectiveState state = mService.getEffectiveState();
            return state == null ? new TrackerEffectiveState() : state;
        } catch (RemoteException e) {
            return new TrackerEffectiveState();
        }
    }

    public TrackerMarker[] getStaticFindings(String packageName) {
        try {
            final TrackerMarker[] findings = mService.getStaticFindings(packageName);
            return findings == null ? new TrackerMarker[0] : findings;
        } catch (RemoteException e) {
            return new TrackerMarker[0];
        }
    }

    public String[] getActivePackages() {
        try {
            final String[] packages = mService.getActivePackages();
            return packages == null ? new String[0] : packages;
        } catch (RemoteException e) {
            return new String[0];
        }
    }

    public boolean isStaticScanPartial(String packageName) {
        try {
            return mService.isStaticScanPartial(packageName);
        } catch (RemoteException e) {
            return false;
        }
    }

    public int getProfile(String packageName) {
        try {
            return mService.getProfile(packageName);
        } catch (RemoteException e) {
            return 0;
        }
    }

    public String[] getStaticPackages() {
        try {
            final String[] packages = mService.getStaticPackages();
            return packages == null ? new String[0] : packages;
        } catch (RemoteException e) {
            return new String[0];
        }
    }

    public long getPauseUntil(String packageName) {
        try {
            return mService.getPauseUntil(packageName);
        } catch (RemoteException e) {
            return 0;
        }
    }

    public TrackerPermissionUse[] getPermissionUsage(int days) {
        try {
            final TrackerPermissionUse[] usage = mService.getPermissionUsage(days);
            return usage == null ? new TrackerPermissionUse[0] : usage;
        } catch (RemoteException e) {
            return new TrackerPermissionUse[0];
        }
    }

    public void setProfile(String packageName, int mode, int dnsMask) {
        try {
            mService.setProfile(packageName, mode, dnsMask);
        } catch (RemoteException e) {
            Slog.w(TAG, "setProfile failed", e);
        }
    }

    public void setMode(int mode) {
        try {
            mService.setMode(mode);
        } catch (RemoteException e) {
            Slog.w(TAG, "setMode failed", e);
        }
    }

    public void setPauseUntil(String packageName, long pauseUntil) {
        try {
            mService.setPauseUntil(packageName, pauseUntil);
        } catch (RemoteException e) {
            Slog.w(TAG, "setPauseUntil failed", e);
        }
    }

    public void setTrackerAllowed(String packageName, int trackerId, boolean allowed) {
        try {
            mService.setTrackerAllowed(packageName, trackerId, allowed);
        } catch (RemoteException e) {
            Slog.w(TAG, "setTrackerAllowed failed", e);
        }
    }

    public int[] getAllowedTrackers(String packageName) {
        try {
            final int[] ids = mService.getAllowedTrackers(packageName);
            return ids == null ? new int[0] : ids;
        } catch (RemoteException e) {
            Slog.w(TAG, "getAllowedTrackers failed", e);
            return new int[0];
        }
    }

    public void clearHistory(String packageName) {
        try {
            mService.clearHistory(packageName);
        } catch (RemoteException e) {
            Slog.w(TAG, "clearHistory failed", e);
        }
    }
}
