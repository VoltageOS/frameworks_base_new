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

import android.app.trackershield.ITrackerDexScanner;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.ServiceConnection;
import android.os.IBinder;
import android.os.ParcelFileDescriptor;
import android.os.UserHandle;
import android.util.Slog;

import java.io.File;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/**
 * Asks the isolated scanner what an APK contains. system_server opens the descriptor - it is the
 * only side with the right to - and the scanner never learns a path.
 *
 * Every failure is empty: no scanner, no answer within the deadline, a malformed archive. A missing
 * answer must not read as "this app has nothing".
 */
final class TrackerShieldDexClient {
    private static final String TAG = "TrackerShieldDex";
    private static final ComponentName COMPONENT = new ComponentName("com.android.settings",
            "com.android.settings.tracker.TrackerDexScanService");
    private static final long TIMEOUT_MS = 15_000;
    private static final int MAX_BYTES = 24 * 1024 * 1024;

    static final class Result {
        final List<String> markers;
        final boolean truncated;

        Result(List<String> markers, boolean truncated) {
            this.markers = markers;
            this.truncated = truncated;
        }
    }

    private static final Result UNKNOWN = new Result(Collections.emptyList(), true);

    private final ExecutorService mScan = Executors.newCachedThreadPool(runnable -> {
        final Thread thread = new Thread(runnable, "tracker-shield-dex");
        thread.setDaemon(true);
        return thread;
    });

    Result findMarkers(Context context, String apkPath, String[] prefixes) {
        if (apkPath == null || prefixes == null || prefixes.length == 0) {
            return UNKNOWN;
        }
        final CountDownLatch connected = new CountDownLatch(1);
        final IBinder[] binder = new IBinder[1];
        final ServiceConnection connection = new ServiceConnection() {
            @Override
            public void onServiceConnected(ComponentName name, IBinder service) {
                binder[0] = service;
                connected.countDown();
            }

            @Override
            public void onServiceDisconnected(ComponentName name) {
            }
        };
        final Intent intent = new Intent().setComponent(COMPONENT);
        try {
            if (!context.bindServiceAsUser(intent, connection, Context.BIND_AUTO_CREATE,
                    UserHandle.SYSTEM)) {
                return UNKNOWN;
            }
            if (!connected.await(TIMEOUT_MS, TimeUnit.MILLISECONDS) || binder[0] == null) {
                Slog.w(TAG, "scanner did not connect");
                return UNKNOWN;
            }
            final ITrackerDexScanner scanner = ITrackerDexScanner.Stub.asInterface(binder[0]);
            final File apkFile = new File(apkPath);
            final Future<String[]> call = mScan.submit(() -> {
                try (ParcelFileDescriptor apk = ParcelFileDescriptor.open(apkFile,
                        ParcelFileDescriptor.MODE_READ_ONLY)) {
                    return scanner.findMarkers(apk, prefixes, MAX_BYTES);
                }
            });
            try {
                final String[] found = call.get(TIMEOUT_MS, TimeUnit.MILLISECONDS);
                final List<String> markers = new ArrayList<>();
                boolean truncated = false;
                if (found != null) {
                    for (String marker : found) {
                        if (marker == null) {
                            continue;
                        }
                        if (ITrackerDexScanner.INCOMPLETE_MARKER.equals(marker)) {
                            truncated = true;
                            continue;
                        }
                        markers.add(marker);
                    }
                }
                return new Result(markers, truncated);
            } catch (TimeoutException e) {
                call.cancel(true);
                Slog.w(TAG, "scan of " + apkPath + " did not answer");
                return UNKNOWN;
            } catch (java.util.concurrent.ExecutionException e) {
                Slog.w(TAG, "scan of " + apkPath + " failed", e.getCause());
                return UNKNOWN;
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return UNKNOWN;
        } catch (SecurityException e) {
            Slog.w(TAG, "scan of " + apkPath + " was refused", e);
            return UNKNOWN;
        } finally {
            try {
                context.unbindService(connection);
            } catch (IllegalArgumentException e) {
                // Already gone; nothing to undo.
            }
        }
    }
}
