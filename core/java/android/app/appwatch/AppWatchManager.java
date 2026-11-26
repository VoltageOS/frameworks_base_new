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

package android.app.appwatch;

import android.annotation.NonNull;
import android.annotation.Nullable;
import android.os.RemoteException;
import android.os.ServiceManager;
import android.util.Slog;

import java.util.Collections;
import java.util.List;

/**
 * Reads what applications declared over time and what changed between versions.
 *
 * @hide
 */
public final class AppWatchManager {
    private static final String TAG = "AppWatchManager";
    public static final String SERVICE_NAME = "app_watch";

    private static AppWatchManager sInstance;

    private final IAppWatch mService;

    private AppWatchManager(IAppWatch service) {
        mService = service;
    }

    @Nullable
    public static synchronized AppWatchManager getInstance() {
        if (sInstance != null) {
            return sInstance;
        }
        final IAppWatch service = IAppWatch.Stub.asInterface(
                ServiceManager.getService(SERVICE_NAME));
        if (service == null) {
            Slog.w(TAG, "app watch service unavailable");
            return null;
        }
        sInstance = new AppWatchManager(service);
        return sInstance;
    }

    @NonNull
    public List<AppWatchChange> getChanges(@NonNull String packageName, int limit) {
        try {
            return mService.getChanges(packageName, limit);
        } catch (RemoteException e) {
            return Collections.emptyList();
        }
    }

    @NonNull
    public List<AppWatchSnapshot> getSnapshots(@NonNull String packageName) {
        try {
            return mService.getSnapshots(packageName);
        } catch (RemoteException e) {
            return Collections.emptyList();
        }
    }

    @NonNull
    public List<AppWatchComponent> getComponents(@NonNull String packageName) {
        try {
            return mService.getComponents(packageName);
        } catch (RemoteException e) {
            return Collections.emptyList();
        }
    }

    @NonNull
    public List<String> getPackages() {
        try {
            return mService.getPackages();
        } catch (RemoteException e) {
            return Collections.emptyList();
        }
    }

    @NonNull
    public List<String> getChangedPackages(int days) {
        try {
            return mService.getChangedPackages(days);
        } catch (RemoteException e) {
            return Collections.emptyList();
        }
    }
}
