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

import android.os.IBinder;
import android.os.RemoteException;
import android.os.ServiceManager;
import android.util.Slog;

import org.voltageos.trackershield.ITrackerShieldPolicy;
import org.voltageos.trackershield.TrackerShieldPolicy;

/** Pushes the current blocking policy to the resolver and keeps it applied. */
final class TrackerShieldPolicyClient {
    private static final String TAG = "TrackerShieldPolicy";
    static final String SERVICE_NAME = "tracker_shield_policy";

    private ITrackerShieldPolicy mService;
    private IBinder mBinder;
    private TrackerShieldPolicy mPending;
    private int mPendingUidCount;
    private int[] mPushedUids = new int[0];
    private int[] mPushedMasks = new int[0];
    private int mGeneration;
    private int mAppliedGeneration = -1;
    private Runnable mOnLost;
    private final Object mPushLock = new Object();

    private final IBinder.DeathRecipient mDeath = () -> {
        final Runnable onLost;
        synchronized (this) {
            dropLocked();
            mAppliedGeneration = -1;
            onLost = mOnLost;
        }
        if (onLost != null) {
            onLost.run();
        } else {
            push();
        }
    };

    synchronized void setOnLost(Runnable onLost) {
        mOnLost = onLost;
    }

    private synchronized void dropLocked() {
        if (mBinder != null) {
            try {
                mBinder.unlinkToDeath(mDeath, 0);
            } catch (RuntimeException e) {
                Slog.w(TAG, "cannot unlink from the resolver policy service", e);
            }
        }
        mService = null;
        mBinder = null;
    }

    private synchronized ITrackerShieldPolicy connect() {
        if (mService != null) {
            return mService;
        }
        final IBinder binder = ServiceManager.getService(SERVICE_NAME);
        if (binder == null) {
            return null;
        }
        try {
            binder.linkToDeath(mDeath, 0);
        } catch (RemoteException e) {
            return null;
        }
        mBinder = binder;
        mService = ITrackerShieldPolicy.Stub.asInterface(binder);
        return mService;
    }

    synchronized void seedGeneration(int generation) {
        if (generation > mGeneration) {
            mGeneration = generation;
        }
    }

    synchronized int nextGeneration() {
        return ++mGeneration;
    }

    synchronized TrackerShieldPolicy pending() {
        return mPending;
    }

    void push(TrackerShieldPolicy policy) {
        synchronized (this) {
            mPending = policy;
            mPendingUidCount = policy.uids == null ? 0 : policy.uids.length;
            mPushedUids = policy.uids == null ? new int[0] : policy.uids.clone();
            mPushedMasks = policy.masks == null ? new int[0] : policy.masks.clone();
        }
        push();
    }

    void push() {
        final ITrackerShieldPolicy service;
        final TrackerShieldPolicy policy;
        synchronized (this) {
            service = connect();
            policy = mPending;
        }
        if (policy == null) {
            return;
        }
        if (service == null) {
            Slog.i(TAG, "resolver policy service not available, policy held");
            return;
        }
        try {
            synchronized (mPushLock) {
                synchronized (this) {
                    if (mPending != policy) {
                        return;
                    }
                }
                service.setPolicy(policy.generation, policy.enabled, policy.defaultMask,
                        policy.uids, policy.masks, policy.allowUids, policy.allowTrackerIds,
                        policy.exemptUids, policy.exemptHosts);
            }
            synchronized (this) {
                if (mPending == policy) {
                    mAppliedGeneration = policy.generation;
                }
            }
        } catch (RemoteException e) {
            Slog.w(TAG, "cannot push policy", e);
            synchronized (this) {
                dropLocked();
                if (mPending == policy) {
                    mAppliedGeneration = -1;
                }
            }
        }
    }

    String[] drainBlocked() {
        final ITrackerShieldPolicy service;
        synchronized (this) {
            service = connect();
        }
        if (service == null) {
            return null;
        }
        try {
            return service.drainBlocked();
        } catch (RemoteException e) {
            synchronized (this) {
                dropLocked();
            }
            return null;
        }
    }

    String explain(int uid, String host) {
        final ITrackerShieldPolicy service;
        synchronized (this) {
            service = connect();
        }
        if (service == null) {
            return null;
        }
        try {
            return service.explain(uid, host);
        } catch (RemoteException e) {
            synchronized (this) {
                dropLocked();
            }
            return null;
        }
    }

    int appliedGeneration() {
        final ITrackerShieldPolicy service;
        synchronized (this) {
            service = connect();
        }
        if (service == null) {
            return -1;
        }
        try {
            return service.getAppliedGeneration();
        } catch (RemoteException e) {
            synchronized (this) {
                dropLocked();
            }
            return -1;
        }
    }

    String[] drainBlockedCounts() {
        final ITrackerShieldPolicy service;
        synchronized (this) {
            service = connect();
        }
        if (service == null) {
            return null;
        }
        try {
            return service.drainBlockedCounts();
        } catch (RemoteException e) {
            synchronized (this) {
                dropLocked();
            }
            return null;
        }
    }

    boolean tableLoaded() {
        final ITrackerShieldPolicy service;
        synchronized (this) {
            service = connect();
        }
        if (service == null) {
            return false;
        }
        try {
            return service.isTableLoaded();
        } catch (RemoteException e) {
            synchronized (this) {
                dropLocked();
            }
            return false;
        }
    }

    int tableEntryCount() {
        final ITrackerShieldPolicy service;
        synchronized (this) {
            service = connect();
        }
        if (service == null) {
            return 0;
        }
        try {
            return service.getTableEntryCount();
        } catch (RemoteException e) {
            synchronized (this) {
                dropLocked();
            }
            return 0;
        }
    }

    synchronized int pendingGeneration() {
        return mPending == null ? -1 : mPending.generation;
    }

    synchronized int pendingUidCount() {
        return mPendingUidCount;
    }

    synchronized String pushedSummary() {
        final StringBuilder text = new StringBuilder();
        for (int i = 0; i < mPushedUids.length; i++) {
            text.append(' ').append(mPushedUids[i]).append("=0x")
                    .append(Integer.toHexString(mPushedMasks[i]));
        }
        return text.toString();
    }
}
