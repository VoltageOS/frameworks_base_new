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

import android.Manifest;
import android.app.AlarmManager;
import android.app.PendingIntent;
import android.app.trackershield.ITrackerShield;
import android.app.trackershield.TrackerActivity;
import android.app.trackershield.TrackerAppTotal;
import android.app.trackershield.TrackerBlocked;
import android.app.trackershield.TrackerDayTotal;
import android.app.trackershield.TrackerEffectiveState;
import android.app.trackershield.TrackerMarker;
import android.app.trackershield.TrackerPermissionUse;
import android.app.trackershield.TrackerShieldManager;
import android.app.trackershield.TrackerTotals;
import android.content.BroadcastReceiver;
import android.app.AppOpsManager;
import android.content.ContentResolver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.content.pm.PackageManagerInternal;
import android.content.pm.UserInfo;
import android.content.res.Resources;
import android.database.ContentObserver;
import android.net.INetdEventCallback;
import android.net.IIpConnectivityMetrics;
import android.net.Uri;
import android.net.metrics.IpConnectivityLog;
import android.os.Binder;
import android.os.Handler;
import android.os.IBinder;
import android.os.Process;
import android.os.RemoteException;
import android.os.ServiceManager;
import android.os.UserHandle;
import android.os.UserManager;
import android.provider.Settings;
import android.util.Slog;

import org.voltageos.trackershield.TrackerShieldPolicy;
import android.util.SparseArray;

import com.android.internal.util.DumpUtils;
import com.android.server.LocalServices;
import com.android.server.ServiceThread;
import com.android.server.SystemService;

import java.io.FileDescriptor;
import java.io.PrintWriter;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.TimeZone;

/** Observes tracker DNS lookups and keeps the per-user endpoint history. */
public final class TrackerShieldService extends SystemService {
    private static final String TAG = "TrackerShield";
    private static final String SERVICE_NAME = "tracker_shield";
    private static final int FLUSH_SIZE = 200;
    private static final long FLUSH_DELAY_MS = 30 * 1000L;
    private static final long SWEEP_DELAY_MS = 6 * 60 * 60 * 1000L;
    private static final long INITIAL_SWEEP_DELAY_MS = 60 * 1000L;
    private static final long OPEN_RETRY_MS = 60 * 1000L;
    private static final long BLOCKED_DRAIN_MS = 60 * 1000L;
    private static final long OP_DAY_MILLIS = 24L * 60L * 60L * 1000L;
    private static final int OP_USAGE_DAYS = 7;
    private static final int OP_USAGE_RETENTION_DAYS = 90;
    private static final String NETWORK_STACK_PACKAGE = "com.android.networkstack";
    private static final String DEFAULT_PROBE_HOST = "connectivitycheck.gstatic.com";
    private static final String PAUSE_ALARM_ACTION = "com.android.server.tracker.PAUSE_EXPIRED";
    private static final int PAUSE_ALARM_REQUEST = 0x5453;
    private static final String[] PROBE_URL_KEYS = {
            Settings.Global.CAPTIVE_PORTAL_HTTP_URL,
            Settings.Global.CAPTIVE_PORTAL_HTTPS_URL,
            Settings.Global.CAPTIVE_PORTAL_FALLBACK_URL,
    };
    private static final int MAX_PENDING = 4096;
    private static final int MAX_PENDING_POSTS = 1024;
    private static final int MAX_POLICY_RETRIES = 5;
    private static final int RETENTION_DAYS_DEFAULT = 14;
    private static final int MAX_ACTIVE_PACKAGES = 100;
    private static final int MAX_TOP_APPS = 50;
    private static final int MAX_SPLITS = 16;
    private static final String CONFIG_SPLIT_PREFIX = "config.";
    private static final int MAX_DAYS = 90;
    private static final long STATIC_INVENTORY_INTERVAL_MS = 6 * 60 * 60 * 1000L;
    private static final long PARTIAL_CACHE_MS = 6 * 60 * 60 * 1000L;

    private static final String[] PERMISSION_OPS = {
            AppOpsManager.OPSTR_CAMERA,
            AppOpsManager.OPSTR_RECORD_AUDIO,
            AppOpsManager.OPSTR_FINE_LOCATION,
            AppOpsManager.OPSTR_COARSE_LOCATION,
            AppOpsManager.OPSTR_READ_CONTACTS,
            AppOpsManager.OPSTR_READ_CALL_LOG,
            AppOpsManager.OPSTR_CALL_PHONE,
            AppOpsManager.OPSTR_READ_SMS,
            AppOpsManager.OPSTR_BODY_SENSORS,
            AppOpsManager.OPSTR_READ_CALENDAR,
    };
    private static final List<String> PERMISSION_OPS_LIST = List.of(PERMISSION_OPS);
    private static final Set<String> PERMISSION_OPS_SET = new HashSet<>(PERMISSION_OPS_LIST);

    private static final int MASK_BALANCED = 0x03;
    private static final int MASK_STRICT = 0x3f;

    private static final class StaticEntry {
        final long versionCode;
        final long lastUpdateTime;
        final String dbVersion;
        final List<TrackerShieldScanner.Finding> findings;
        final boolean partial;
        final long scannedAt;

        StaticEntry(long versionCode, long lastUpdateTime, String dbVersion,
                List<TrackerShieldScanner.Finding> findings, boolean partial, long scannedAt) {
            this.versionCode = versionCode;
            this.lastUpdateTime = lastUpdateTime;
            this.dbVersion = dbVersion;
            this.findings = findings;
            this.partial = partial;
            this.scannedAt = scannedAt;
        }
    }

    private volatile boolean mPublished;
    private final Object mLock = new Object();
    private final SparseArray<PerUser> mUsers = new SparseArray<>();
    private final Map<String, StaticEntry> mStatic = new HashMap<>();
    private final SparseArray<List<String>> mStaticPackages = new SparseArray<>();
    private final SparseArray<Long> mStaticInventoryAt = new SparseArray<>();
    private final AtomicInteger mPendingPosts = new AtomicInteger();
    private final ExecutorService mBackground = Executors.newSingleThreadExecutor(
            runnable -> new Thread(runnable, "tracker-shield-slow"));
    private PendingIntent mPauseAlarm;
    private final IBinder mBinder = new ITrackerShield.Stub() {
        @Override
        public boolean isEnabled() {
            enforceManage();
            return asSelf(() -> TrackerShieldService.this.isEnabled(
                    getContext().getContentResolver()));
        }

        @Override
        public int getDefaultProfile() {
            enforceManage();
            return asSelf(() -> Settings.Secure.getIntForUser(getContext().getContentResolver(),
                    Settings.Secure.TRACKER_SHIELD_DEFAULT_PROFILE,
                    TrackerShieldProfileStore.MODE_OBSERVE, UserHandle.USER_SYSTEM));
        }

        @Override
        public void setMode(int mode) {
            enforceManage();
            asSelf(() -> {
                TrackerShieldService.this.setMode(mode);
                return null;
            });
        }

        @Override
        public TrackerActivity[] getActivity(String packageName) {
            enforceManage();
            return activityOf(packageName, UserHandle.getCallingUserId());
        }

        @Override
        public TrackerBlocked[] getBlocked(String packageName, int days) {
            enforceManage();
            return blockedOf(packageName, days, UserHandle.getCallingUserId());
        }

        @Override
        public TrackerTotals getTotals(int days) {
            enforceManage();
            return totalsOf(days, UserHandle.getCallingUserId());
        }

        @Override
        public TrackerDayTotal[] getDailySeries(int days) {
            enforceManage();
            return seriesOf(days, UserHandle.getCallingUserId());
        }

        @Override
        public TrackerAppTotal[] getTopApps(int days, int limit) {
            enforceManage();
            return topAppsOf(days, limit, UserHandle.getCallingUserId());
        }

        @Override
        public TrackerEffectiveState getEffectiveState() {
            enforceManage();
            return asSelf(TrackerShieldService.this::effectiveState);
        }

        @Override
        public String[] getActivePackages() {
            enforceManage();
            final int userId = UserHandle.getCallingUserId();
            final PerUser perUser = user(userId);
            if (!perUser.historyOpen) {
                return new String[0];
            }
            final List<String> uidKeys = perUser.history.uidKeysWithObserved(MAX_ACTIVE_PACKAGES);
            final List<String> packages = new ArrayList<>(uidKeys.size());
            for (String uidKey : uidKeys) {
                final String packageName = packageOf(uidKey);
                if (packageName != null && !packages.contains(packageName)) {
                    packages.add(packageName);
                }
            }
            return packages.toArray(new String[0]);
        }

        @Override
        public TrackerPermissionUse[] getPermissionUsage(int days) {
            enforceManage();
            return permissionUsage(Math.max(1, days));
        }

        @Override
        public String[] getStaticPackages() {
            enforceManage();
            return staticPackages(UserHandle.getCallingUserId());
        }

        @Override
        public long getPauseUntil(String packageName) {
            enforceManage();
            final TrackerShieldProfileStore.AppProfile profile =
                    user(UserHandle.getCallingUserId()).profiles.get(packageName);
            return profile == null ? 0 : profile.pauseUntil;
        }

        @Override
        public TrackerMarker[] getStaticFindings(String packageName) {
            enforceManage();
            return staticFindingsOf(packageName, UserHandle.getCallingUserId());
        }

        @Override
        public boolean isStaticScanPartial(String packageName) {
            enforceManage();
            return staticScanPartialOf(packageName, UserHandle.getCallingUserId());
        }

        @Override
        public int getProfile(String packageName) {
            enforceManage();
            final TrackerShieldProfileStore.AppProfile profile =
                    user(UserHandle.getCallingUserId()).profiles.get(packageName);
            return profile == null ? TrackerShieldProfileStore.MODE_INHERIT : profile.mode;
        }

        @Override
        public void setProfile(String packageName, int mode, int dnsMask) {
            enforceManage();
            final PerUser perUser = user(UserHandle.getCallingUserId());
            final TrackerShieldProfileStore.AppProfile profile =
                    perUser.profiles.get(packageName);
            final TrackerShieldProfileStore.AppProfile updated = profile == null
                    ? new TrackerShieldProfileStore.AppProfile() : profile;
            updated.mode = mode;
            updated.dnsMask = mode == TrackerShieldProfileStore.MODE_CUSTOM ? dnsMask : 0;
            perUser.profiles.put(packageName, updated);
            pushPolicy();
        }

        @Override
        public void setPauseUntil(String packageName, long pauseUntil) {
            enforceManage();
            final PerUser perUser = user(UserHandle.getCallingUserId());
            final TrackerShieldProfileStore.AppProfile profile =
                    perUser.profiles.get(packageName);
            final TrackerShieldProfileStore.AppProfile updated = profile == null
                    ? new TrackerShieldProfileStore.AppProfile() : profile;
            updated.pauseUntil = pauseUntil;
            perUser.profiles.put(packageName, updated);
            pushPolicy();
        }

        @Override
        public void onShellCommand(FileDescriptor in, FileDescriptor out, FileDescriptor err,
                String[] args, android.os.ShellCallback callback,
                android.os.ResultReceiver resultReceiver) {
            mShell.exec(this, in, out, err, args, callback, resultReceiver);
        }

        @Override
        public void setTrackerAllowed(String packageName, int trackerId, boolean allowed) {
            enforceManage();
            final PerUser perUser = user(UserHandle.getCallingUserId());
            final TrackerShieldProfileStore.AppProfile profile =
                    perUser.profiles.get(packageName);
            final TrackerShieldProfileStore.AppProfile updated = profile == null
                    ? new TrackerShieldProfileStore.AppProfile() : profile;
            final List<Integer> ids = new ArrayList<>();
            for (int id : updated.allowedSignatureIds) {
                if (id != trackerId) {
                    ids.add(id);
                }
            }
            if (allowed) {
                ids.add(trackerId);
            }
            updated.allowedSignatureIds = new int[ids.size()];
            for (int i = 0; i < ids.size(); i++) {
                updated.allowedSignatureIds[i] = ids.get(i);
            }
            perUser.profiles.put(packageName, updated);
            pushPolicy();
        }

        @Override
        public int[] getAllowedTrackers(String packageName) {
            enforceManage();
            final TrackerShieldProfileStore.AppProfile profile =
                    user(UserHandle.getCallingUserId()).profiles.get(packageName);
            return profile == null ? new int[0] : profile.allowedSignatureIds;
        }

        @Override
        public void clearHistory(String packageName) {
            enforceManage();
            final int userId = UserHandle.getCallingUserId();
            final PerUser perUser = user(userId);
            final String uidKey = uidKeyOf(packageName, userId);
            if (uidKey != null && perUser.historyOpen) {
                perUser.history.removeForUids(List.of(uidKey));
            }
        }

        @Override
        protected void dump(FileDescriptor fd, PrintWriter pw, String[] args) {
            if (!DumpUtils.checkDumpPermission(getContext(), TAG, pw)) {
                return;
            }
            dumpState(pw);
        }

        private void enforceManage() {
            getContext().enforceCallingOrSelfPermission(
                    Manifest.permission.MANAGE_TRACKER_SHIELD, TAG);
        }
    };

    private Handler mHandler;
    private PackageManagerInternal mPmInternal;
    private volatile TrackerShieldDb mDb;
    private long mObserved;
    private long mDropped;
    private long mWouldBlockBalanced;
    private long mWouldBlockStrict;
    private long mUnmatched;
    private int mLastSweepDay;

    private final INetdEventCallback mCallback = new INetdEventCallback.Stub() {
        @Override
        public void onDnsEvent(int netId, int eventType, int returnCode, String hostname,
                String[] ipAddresses, int ipAddressesCount, long timestamp, int uid) {
            if (hostname == null) {
                return;
            }
            final Handler handler = mHandler;
            if (handler == null) {
                return;
            }
            if (handler.getLooper().isCurrentThread()) {
                try {
                    handleDnsEvent(netId, hostname, timestamp, uid);
                } catch (RuntimeException e) {
                    Slog.w(TAG, "dns event failed", e);
                }
            } else {
                if (mPendingPosts.get() >= MAX_PENDING_POSTS) {
                    mDropped++;
                    return;
                }
                mPendingPosts.incrementAndGet();
                if (!handler.post(() -> {
                    mPendingPosts.decrementAndGet();
                    try {
                        handleDnsEvent(netId, hostname, timestamp, uid);
                    } catch (RuntimeException e) {
                        Slog.w(TAG, "dns event failed", e);
                    }
                })) {
                    mPendingPosts.decrementAndGet();
                    mDropped++;
                }
            }
        }

        @Override
        public void onNat64PrefixEvent(int netId, boolean added, String prefixString,
                int prefixLength) {
        }

        @Override
        public void onPrivateDnsValidationEvent(int netId, String ipAddress, String hostname,
                boolean validated) {
        }

        @Override
        public void onConnectEvent(String ipAddr, int port, long timestamp, int uid) {
        }
    };

    private final ContentObserver mSettingsObserver = new ContentObserver(null) {
        @Override
        public void onChange(boolean selfChange) {
            pushPolicy();
        }

        @Override
        public void onChange(boolean selfChange, Uri uri) {
            onChange(selfChange);
            if (uri == null || !uri.equals(Settings.Secure.getUriFor(
                    Settings.Secure.TRACKER_SHIELD_RETENTION_DAYS))) {
                return;
            }
            final Handler handler = mHandler;
            if (handler != null) {
                handler.post(() -> {
                    try {
                        mLastSweepDay = -1;
                        sweepAll();
                    } catch (RuntimeException e) {
                        Slog.w(TAG, "sweep failed", e);
                    }
                });
            }
        }
    };

    private static final class PerUser {
        final TrackerShieldProfileStore profiles;
        final TrackerShieldHistoryStore history;
        final List<TrackerShieldHistoryStore.Event> observed = new ArrayList<>();
        final List<TrackerShieldHistoryStore.Event> daily = new ArrayList<>();
        final List<TrackerShieldHistoryStore.Event> debug = new ArrayList<>();
        volatile boolean historyOpen;
        long historyOpenAttemptAt;

        PerUser(int userId) {
            profiles = new TrackerShieldProfileStore(userId);
            history = new TrackerShieldHistoryStore(userId);
        }
    }

    private final TrackerShieldPolicyClient mPolicy = new TrackerShieldPolicyClient();
    private final TrackerShieldShell mShell = new TrackerShieldShell(this);
    private final TrackerShieldDexClient mDex = new TrackerShieldDexClient();
    private int mBlockedDrained;
    private int mBlockedCounted;
    private volatile boolean mSweeping;

    public TrackerShieldService(Context context) {
        super(context);
    }

    @Override
    public void onStart() {
        final ServiceThread thread =
                new ServiceThread(TAG, Process.THREAD_PRIORITY_BACKGROUND, false);
        thread.start();
        mHandler = new Handler(thread.getLooper());
        mPolicy.setOnLost(this::onPolicyServiceLost);
        try {
            publishBinderService(SERVICE_NAME, mBinder);
        } catch (RuntimeException e) {
            Slog.e(TAG, "cannot publish " + SERVICE_NAME + ", tracking stays off", e);
            return;
        }
        mPublished = true;
    }

    @Override
    public void onBootPhase(int phase) {
        if (phase == SystemService.PHASE_SYSTEM_SERVICES_READY) {
            mPmInternal = LocalServices.getService(PackageManagerInternal.class);
        } else if (phase == SystemService.PHASE_BOOT_COMPLETED) {
            final Handler handler = mHandler;
            if (handler == null) {
                return;
            }
            handler.post(this::startObservers);
        }
    }

    private void startObservers() {
        mDb = TrackerShieldDb.load();
        if (mDb == null) {
            Slog.w(TAG, "no signature table, observation disabled");
        } else {
            Slog.i(TAG, "signature table " + mDb.version() + ", " + mDb.size() + " entries");
        }
        final ContentResolver resolver = getContext().getContentResolver();
        mPolicy.seedGeneration(Settings.Secure.getIntForUser(resolver,
                Settings.Secure.TRACKER_SHIELD_EFFECTIVE_GENERATION, 0,
                UserHandle.USER_SYSTEM));
        for (String key : new String[] {Settings.Secure.TRACKER_SHIELD_ENABLED,
                Settings.Secure.TRACKER_SHIELD_DEFAULT_PROFILE,
                Settings.Secure.TRACKER_SHIELD_OBSERVE_ONLY,
                Settings.Secure.TRACKER_SHIELD_RETENTION_DAYS,
                Settings.Secure.TRACKER_SHIELD_RECORD_ALL_DOMAINS}) {
            resolver.registerContentObserver(Settings.Secure.getUriFor(key), false,
                    mSettingsObserver, UserHandle.USER_ALL);
        }
        for (String key : new String[] {Settings.Global.CAPTIVE_PORTAL_HTTP_URL,
                Settings.Global.CAPTIVE_PORTAL_HTTPS_URL,
                Settings.Global.CAPTIVE_PORTAL_FALLBACK_URL,
                Settings.Global.CAPTIVE_PORTAL_OTHER_FALLBACK_URLS}) {
            resolver.registerContentObserver(Settings.Global.getUriFor(key), false,
                    mSettingsObserver, UserHandle.USER_ALL);
        }
        final IntentFilter filter = new IntentFilter(Intent.ACTION_PACKAGE_FULLY_REMOVED);
        filter.addAction(Intent.ACTION_PACKAGE_ADDED);
        filter.addAction(Intent.ACTION_PACKAGE_REPLACED);
        filter.addDataScheme("package");
        getContext().registerReceiverForAllUsers(new PackageRemovedReceiver(), filter, null,
                mHandler, Context.RECEIVER_NOT_EXPORTED);
        final IntentFilter pauseFilter = new IntentFilter(PAUSE_ALARM_ACTION);
        pauseFilter.addAction(Intent.ACTION_TIME_CHANGED);
        pauseFilter.addAction(Intent.ACTION_TIMEZONE_CHANGED);
        pauseFilter.addAction(Intent.ACTION_SCREEN_ON);
        getContext().registerReceiver(new BroadcastReceiver() {
            @Override
            public void onReceive(Context context, Intent intent) {
                final Handler handler = mHandler;
                if (handler != null) {
                    handler.post(TrackerShieldService.this::expirePauses);
                }
            }
        }, pauseFilter, null, mHandler, Context.RECEIVER_NOT_EXPORTED);
        mHandler.postDelayed(new Runnable() {
            @Override
            public void run() {
                try {
                    flushAll();
                } catch (RuntimeException e) {
                    Slog.w(TAG, "flush failed", e);
                }
                mHandler.postDelayed(this, FLUSH_DELAY_MS);
            }
        }, FLUSH_DELAY_MS);
        mHandler.postDelayed(new Runnable() {
            @Override
            public void run() {
                try {
                    sweepAll();
                } catch (RuntimeException e) {
                    Slog.w(TAG, "sweep failed", e);
                }
                mHandler.postDelayed(this, SWEEP_DELAY_MS);
            }
        }, INITIAL_SWEEP_DELAY_MS);
        mHandler.postDelayed(new Runnable() {
            @Override
            public void run() {
                try {
                    drainBlocked();
                } catch (RuntimeException e) {
                    Slog.w(TAG, "blocked drain failed", e);
                }
                mHandler.postDelayed(this, BLOCKED_DRAIN_MS);
            }
        }, BLOCKED_DRAIN_MS);
        registerCallback();
        pushPolicy();
    }

    private void registerCallback() {
        final IIpConnectivityMetrics metrics = IIpConnectivityMetrics.Stub.asInterface(
                ServiceManager.getService(IpConnectivityLog.SERVICE_NAME));
        if (metrics == null) {
            Slog.w(TAG, "no connectivity metrics service, observation disabled");
            return;
        }
        try {
            if (!metrics.addNetdEventCallback(
                    INetdEventCallback.CALLBACK_CALLER_TRACKER_SHIELD, mCallback)) {
                Slog.w(TAG, "netd event callback rejected");
            }
        } catch (RemoteException e) {
            Slog.w(TAG, "cannot register netd event callback", e);
        }
    }

    /**
     * Runs work that reads or writes a protected system setting as this service rather than as
     * the caller. The settings provider checks the calling uid, and a Settings switch or tile
     * click arrives as uid 1000, which is not allowed to read these keys directly.
     */
    private <T> T asSelf(java.util.function.Supplier<T> body) {
        final long token = Binder.clearCallingIdentity();
        try {
            return body.get();
        } finally {
            Binder.restoreCallingIdentity(token);
        }
    }

    private boolean isEnabled(ContentResolver resolver) {
        return Settings.Secure.getIntForUser(resolver, Settings.Secure.TRACKER_SHIELD_ENABLED, 0,
                UserHandle.USER_SYSTEM) != 0;
    }

    private boolean observe(ContentResolver resolver) {
        return isEnabled(resolver);
    }

    private boolean recordAllDomains(ContentResolver resolver) {
        return Settings.Secure.getIntForUser(resolver,
                Settings.Secure.TRACKER_SHIELD_RECORD_ALL_DOMAINS, 0,
                UserHandle.USER_SYSTEM) != 0;
    }

    private void drainBlocked() {
        drainBlockedRows();
        drainBlockedCounts();
    }

    private void drainBlockedRows() {
        final String[] events = mPolicy.drainBlocked();
        if (events == null || events.length == 0) {
            return;
        }
        mBlockedDrained += events.length;
        final Map<Integer, List<TrackerShieldHistoryStore.Event>> byUser = new HashMap<>();
        for (String event : events) {
            final String[] parts = event.split("\\|", 3);
            if (parts.length != 3) {
                continue;
            }
            final int uid;
            final long time;
            try {
                uid = Integer.parseInt(parts[0]);
                time = Long.parseLong(parts[1]);
            } catch (NumberFormatException e) {
                continue;
            }
            final int appUid = Process.isSdkSandboxUid(uid)
                    ? Process.getAppUidForSdkSandboxUid(uid) : uid;
            final String uidKey = attribution(appUid);
            if (uidKey == null) {
                continue;
            }
            final TrackerShieldHistoryStore.Event record = new TrackerShieldHistoryStore.Event();
            record.uidKey = uidKey;
            record.hostname = parts[2];
            record.time = time;
            record.day = dayOf(time);
            final int userId = UserHandle.getUserId(appUid);
            List<TrackerShieldHistoryStore.Event> batch = byUser.get(userId);
            if (batch == null) {
                batch = new ArrayList<>();
                byUser.put(userId, batch);
            }
            batch.add(record);
        }
        for (Map.Entry<Integer, List<TrackerShieldHistoryStore.Event>> entry : byUser.entrySet()) {
            user(entry.getKey()).history.recordBlocked(entry.getValue());
        }
    }

    private void drainBlockedCounts() {
        final String[] counts = mPolicy.drainBlockedCounts();
        if (counts == null || counts.length == 0) {
            return;
        }
        final int day = dayOf(System.currentTimeMillis());
        final Map<Integer, List<TrackerShieldHistoryStore.BlockedTotal>> byUser = new HashMap<>();
        for (String line : counts) {
            final String[] parts = line.split("\\|", 3);
            if (parts.length != 3) {
                continue;
            }
            int uid;
            final int trackerId;
            final int count;
            try {
                uid = Integer.parseInt(parts[0]);
                trackerId = Integer.parseInt(parts[1]);
                count = Integer.parseInt(parts[2]);
            } catch (NumberFormatException e) {
                continue;
            }
            if (Process.isSdkSandboxUid(uid)) {
                uid = Process.getAppUidForSdkSandboxUid(uid);
            }
            final String uidKey = attribution(uid);
            if (uidKey == null || count <= 0) {
                continue;
            }
            mBlockedCounted += count;
            final TrackerShieldHistoryStore.BlockedTotal total =
                    new TrackerShieldHistoryStore.BlockedTotal();
            total.uidKey = uidKey;
            total.trackerId = Integer.toString(trackerId);
            total.day = day;
            total.count = count;
            List<TrackerShieldHistoryStore.BlockedTotal> pending =
                    byUser.get(UserHandle.getUserId(uid));
            if (pending == null) {
                pending = new ArrayList<>();
                byUser.put(UserHandle.getUserId(uid), pending);
            }
            pending.add(total);
        }
        for (Map.Entry<Integer, List<TrackerShieldHistoryStore.BlockedTotal>> entry
                : byUser.entrySet()) {
            user(entry.getKey()).history.recordBlockedTotals(entry.getValue());
        }
    }

    private void pushPolicy() {
        final Handler handler = mHandler;
        if (handler == null) {
            return;
        }
        handler.post(() -> {
            final ContentResolver resolver = getContext().getContentResolver();
            final boolean enabled = Settings.Secure.getIntForUser(resolver,
                    Settings.Secure.TRACKER_SHIELD_ENABLED, 0, UserHandle.USER_SYSTEM) != 0
                    && Settings.Secure.getIntForUser(resolver,
                            Settings.Secure.TRACKER_SHIELD_OBSERVE_ONLY, 1,
                            UserHandle.USER_SYSTEM) == 0;
            final TrackerShieldPolicy policy = new TrackerShieldPolicy();
            policy.generation = mPolicy.nextGeneration();
            policy.enabled = enabled;
            policy.defaultMask = enabled ? defaultMask(resolver) : 0;
            final List<Integer> uids = new ArrayList<>();
            final List<Integer> masks = new ArrayList<>();
            final List<Integer> allowUids = new ArrayList<>();
            final List<Integer> allowTrackerIds = new ArrayList<>();
            final PackageManagerInternal pm = mPmInternal;
            if (pm == null) {
                Slog.w(TAG, "no package manager, policy carries no per-app entries");
            }
            final UserManager um = getContext().getSystemService(UserManager.class);
            final List<UserInfo> users = um == null ? new ArrayList<>() : um.getAliveUsers();
            long earliestPause = Long.MAX_VALUE;
            synchronized (mLock) {
                for (UserInfo info : users) {
                    final int userId = info.id;
                    final TrackerShieldProfileStore profiles = profilesFor(userId);
                    for (Map.Entry<String, TrackerShieldProfileStore.AppProfile> entry
                            : profiles.snapshot().entrySet()) {
                        final long pauseUntil = entry.getValue().pauseUntil;
                        if (pauseUntil > 0 && pauseUntil < earliestPause) {
                            earliestPause = pauseUntil;
                        }
                        final int mask = maskOf(entry.getValue(), System.currentTimeMillis());
                        if (mask <= 0 || pm == null) {
                            continue;
                        }
                        final int uid = pm.getPackageUid(entry.getKey(), 0, userId);
                        if (uid < 0) {
                            Slog.w(TAG, "no uid for " + entry.getKey() + " user " + userId);
                            continue;
                        }
                        uids.add(uid);
                        masks.add(mask);
                        for (int allowed : entry.getValue().allowedSignatureIds) {
                            allowUids.add(uid);
                            allowTrackerIds.add(allowed);
                        }
                    }
                }
            }
            policy.uids = new int[uids.size()];
            policy.masks = new int[masks.size()];
            for (int i = 0; i < uids.size(); i++) {
                policy.uids[i] = uids.get(i);
                policy.masks[i] = masks.get(i);
            }
            policy.allowUids = new int[allowUids.size()];
            policy.allowTrackerIds = new int[allowTrackerIds.size()];
            for (int i = 0; i < allowUids.size(); i++) {
                policy.allowUids[i] = allowUids.get(i);
                policy.allowTrackerIds[i] = allowTrackerIds.get(i);
            }
            policy.exemptUids = new int[0];
            final List<String> hosts = probeHosts(resolver);
            policy.exemptHosts = hosts.toArray(new String[0]);
            mPolicy.push(policy);
            Settings.Secure.putIntForUser(resolver,
                    Settings.Secure.TRACKER_SHIELD_EFFECTIVE_GENERATION, policy.generation,
                    UserHandle.USER_SYSTEM);
            schedulePauseExpiry(earliestPause == Long.MAX_VALUE ? 0 : earliestPause);
            schedulePolicyRetry(policy.generation, 0);
        });
    }

    private void schedulePolicyRetry(int generation, int attempt) {
        final Handler handler = mHandler;
        if (handler == null || attempt >= MAX_POLICY_RETRIES) {
            return;
        }
        handler.postDelayed(() -> {
            if (mPolicy.pendingGeneration() != generation) {
                return;
            }
            if (mPolicy.appliedGeneration() == generation) {
                return;
            }
            mPolicy.push();
            schedulePolicyRetry(generation, attempt + 1);
        }, 2000L << attempt);
    }

    private void onPolicyServiceLost() {
        final Handler handler = mHandler;
        if (handler == null) {
            return;
        }
        handler.post(() -> {
            mPolicy.push();
            final int generation = mPolicy.pendingGeneration();
            if (generation >= 0) {
                schedulePolicyRetry(generation, 0);
            }
        });
    }

    private void schedulePauseExpiry(long pauseUntil) {
        final AlarmManager alarms = getContext().getSystemService(AlarmManager.class);
        if (alarms == null) {
            return;
        }
        if (mPauseAlarm == null) {
            mPauseAlarm = PendingIntent.getBroadcast(getContext(), PAUSE_ALARM_REQUEST,
                    new Intent(PAUSE_ALARM_ACTION).setPackage(getContext().getPackageName()),
                    PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);
        }
        alarms.cancel(mPauseAlarm);
        if (pauseUntil == 0) {
            return;
        }
        final long at = Math.max(System.currentTimeMillis() + 1000L, pauseUntil + 1000L);
        alarms.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, at, mPauseAlarm);
    }

    private void expirePauses() {
        final ContentResolver resolver = getContext().getContentResolver();
        if (!isEnabled(resolver)) {
            return;
        }
        final long now = System.currentTimeMillis();
        final UserManager um = getContext().getSystemService(UserManager.class);
        final List<UserInfo> users = um == null ? new ArrayList<>() : um.getAliveUsers();
        boolean changed = false;
        synchronized (mLock) {
            for (UserInfo info : users) {
                final TrackerShieldProfileStore profiles = profilesFor(info.id);
                for (Map.Entry<String, TrackerShieldProfileStore.AppProfile> entry
                        : profiles.snapshot().entrySet()) {
                    final long until = entry.getValue().pauseUntil;
                    if (until == 0 || until > now) {
                        continue;
                    }
                    final TrackerShieldProfileStore.AppProfile updated = entry.getValue();
                    updated.pauseUntil = 0;
                    profiles.put(entry.getKey(), updated);
                    changed = true;
                }
            }
        }
        if (changed) {
            pushPolicy();
        }
    }

    /**
     * Only on the per-app path: binding an isolated process once per installed package would cost
     * more than the answer is worth during the boot inventory.
     */
    private boolean addDexFindings(List<TrackerShieldScanner.Finding> findings, TrackerShieldDb db,
            String packageName, int userId) {
        final List<TrackerShieldDb.Marker> markers = db.dexMarkers();
        if (markers.isEmpty()) {
            return false;
        }
        final android.content.pm.ApplicationInfo info;
        try {
            info = getContext().getPackageManager()
                    .getApplicationInfoAsUser(packageName, 0, userId);
        } catch (android.content.pm.PackageManager.NameNotFoundException e) {
            return true;
        }
        final String[] prefixes = new String[markers.size()];
        for (int i = 0; i < markers.size(); i++) {
            prefixes[i] = markers.get(i).value;
        }
        final List<String> apks = new ArrayList<>();
        if (info.sourceDir != null) {
            apks.add(info.sourceDir);
        }
        boolean incomplete = false;
        final String[] splitDirs = info.splitSourceDirs;
        final String[] splitNames = info.splitNames;
        if (splitDirs != null) {
            int scanned = 0;
            for (int i = 0; i < splitDirs.length; i++) {
                if (splitDirs[i] == null) {
                    continue;
                }
                if (splitNames != null && i < splitNames.length && splitNames[i] != null
                        && splitNames[i].startsWith(CONFIG_SPLIT_PREFIX)) {
                    continue;
                }
                if (scanned >= MAX_SPLITS) {
                    incomplete = true;
                    break;
                }
                scanned++;
                apks.add(splitDirs[i]);
            }
        }
        final Set<String> foundPrefixes = new LinkedHashSet<>();
        for (String apk : apks) {
            final TrackerShieldDexClient.Result result =
                    mDex.findMarkers(getContext(), apk, prefixes);
            foundPrefixes.addAll(result.markers);
            if (result.truncated) {
                incomplete = true;
            }
        }
        for (String prefix : foundPrefixes) {
            for (TrackerShieldDb.Marker marker : markers) {
                if (marker.value.equals(prefix)) {
                    findings.add(new TrackerShieldScanner.Finding(marker.trackerId,
                            marker.trackerName, "dex:" + prefix, marker.categories));
                    break;
                }
            }
        }
        return incomplete;
    }

    /**
     * The hosts the system itself probes to decide whether the network works. Blocking one of them
     * would make a healthy network look broken.
     */
    List<String> probeHosts(ContentResolver resolver) {
        final List<String> hosts = new ArrayList<>();
        for (String key : PROBE_URL_KEYS) {
            addHost(hosts, Settings.Global.getStringForUser(resolver, key,
                    UserHandle.USER_SYSTEM));
        }
        final String others = Settings.Global.getStringForUser(resolver,
                Settings.Global.CAPTIVE_PORTAL_OTHER_FALLBACK_URLS, UserHandle.USER_SYSTEM);
        if (others != null) {
            for (String url : others.split("[\\s,]+")) {
                addHost(hosts, url);
            }
        }
        addResourceHosts(hosts);
        if (hosts.isEmpty()) {
            hosts.add(DEFAULT_PROBE_HOST);
        }
        return hosts;
    }

    private void addResourceHosts(List<String> hosts) {
        try {
            final Resources res = getContext().getPackageManager()
                    .getResourcesForApplication(NETWORK_STACK_PACKAGE);
            for (String name : new String[] {"default_captive_portal_http_url",
                    "default_captive_portal_https_url",
                    "default_captive_portal_http_url_grapheneos",
                    "default_captive_portal_https_url_grapheneos"}) {
                final int id = res.getIdentifier(name, "string", NETWORK_STACK_PACKAGE);
                if (id != 0) {
                    addHost(hosts, res.getString(id));
                }
            }
            for (String name : new String[] {"default_captive_portal_fallback_urls",
                    "default_captive_portal_fallback_urls_grapheneos"}) {
                final int id = res.getIdentifier(name, "array", NETWORK_STACK_PACKAGE);
                if (id == 0) {
                    continue;
                }
                for (String url : res.getStringArray(id)) {
                    addHost(hosts, url);
                }
            }
        } catch (android.content.pm.PackageManager.NameNotFoundException | RuntimeException e) {
            Slog.w(TAG, "cannot read captive portal defaults", e);
        }
    }

    private static void addHost(List<String> hosts, String url) {
        if (url == null || url.isEmpty()) {
            return;
        }
        final String host = android.net.Uri.parse(url.trim()).getHost();
        if (host == null || host.isEmpty()) {
            return;
        }
        final String lowered = host.toLowerCase();
        if (!hosts.contains(lowered)) {
            hosts.add(lowered);
        }
    }

    String shellStateJson() {
        final ContentResolver resolver = getContext().getContentResolver();
        final int userId = UserHandle.USER_SYSTEM;
        final boolean enabled = isEnabled(resolver);
        final boolean observeOnly = Settings.Secure.getIntForUser(resolver,
                Settings.Secure.TRACKER_SHIELD_OBSERVE_ONLY, 1, userId) != 0;
        final int defaultProfile = Settings.Secure.getIntForUser(resolver,
                Settings.Secure.TRACKER_SHIELD_DEFAULT_PROFILE,
                TrackerShieldProfileStore.MODE_OBSERVE, userId);
        final TrackerShieldPolicy policy = mPolicy.pending();
        final boolean blocking = isEnabled(resolver)
                && Settings.Secure.getIntForUser(resolver,
                        Settings.Secure.TRACKER_SHIELD_OBSERVE_ONLY, 1, userId) == 0
                && (defaultMask(resolver) != 0 || blockingAppsFor(userId) > 0);
        final int pushed = mPolicy.pendingGeneration();
        final int applied = mPolicy.appliedGeneration();
        final TrackerShieldDb db = mDb;
        final int[] rowCounts = user(userId).history.counts();
        final StringBuilder json = new StringBuilder();
        json.append("{\"enabled\":").append(enabled)
                .append(",\"observeOnly\":").append(observeOnly)
                .append(",\"mode\":").append(!enabled ? TrackerShieldManager.MODE_OFF
                        : blocking ? TrackerShieldManager.MODE_BLOCK
                                : TrackerShieldManager.MODE_OBSERVE)
                .append(",\"recordAllDomains\":").append(recordAllDomains(resolver))
                .append(",\"retentionDays\":").append(Settings.Secure.getIntForUser(resolver,
                        Settings.Secure.TRACKER_SHIELD_RETENTION_DAYS, RETENTION_DAYS_DEFAULT,
                        userId))
                .append(",\"defaultProfile\":").append(defaultProfile)
                .append(",\"pushedGeneration\":").append(pushed)
                .append(",\"appliedGeneration\":").append(applied)
                .append(",\"applied\":").append(pushed >= 0 && pushed == applied)
                .append(",\"tableLoaded\":").append(mPolicy.tableLoaded())
                .append(",\"tableEntries\":").append(mPolicy.tableEntryCount())
                .append(",\"dbEntries\":").append(db == null ? 0 : db.size())
                .append(",\"tableVersion\":\"").append(db == null ? "" : db.version())
                .append("\",\"dexMarkers\":").append(db == null ? 0 : db.dexMarkers().size())
                .append(",\"policyUids\":").append(mPolicy.pendingUidCount())
                .append(",\"blockedDrained\":").append(mBlockedDrained)
                .append(",\"blockedCounted\":").append(mBlockedCounted)
                .append(",\"observed\":").append(mObserved)
                .append(",\"unmatched\":").append(mUnmatched)
                .append(",\"dropped\":").append(mDropped)
                .append(",\"rowsObserved\":").append(rowCounts[0])
                .append(",\"rowsDaily\":").append(rowCounts[1])
                .append(",\"rowsBlocked\":").append(rowCounts[2])
                .append(",\"wouldBlockBalanced\":").append(mWouldBlockBalanced)
                .append(",\"wouldBlockStrict\":").append(mWouldBlockStrict);
        json.append(",\"exemptHosts\":[");
        final List<String> hosts = probeHosts(resolver);
        for (int i = 0; i < hosts.size(); i++) {
            if (i > 0) {
                json.append(',');
            }
            json.append('"').append(hosts.get(i)).append('"');
        }
        json.append("],\"profiles\":[");
        final TrackerShieldProfileStore profiles = profilesFor(userId);
        boolean first = true;
        for (Map.Entry<String, TrackerShieldProfileStore.AppProfile> entry
                : profiles.snapshot().entrySet()) {
            if (!first) {
                json.append(',');
            }
            first = false;
            final TrackerShieldProfileStore.AppProfile profile = entry.getValue();
            final int uid = mPmInternal == null
                    ? -1 : mPmInternal.getPackageUid(entry.getKey(), 0, userId);
            json.append("{\"pkg\":\"").append(entry.getKey()).append("\",\"uid\":").append(uid)
                    .append(",\"mode\":").append(profile.mode)
                    .append(",\"mask\":").append(maskOf(profile, System.currentTimeMillis()))
                    .append(",\"pauseUntil\":").append(profile.pauseUntil)
                    .append(",\"allowed\":[");
            for (int i = 0; i < profile.allowedSignatureIds.length; i++) {
                if (i > 0) {
                    json.append(',');
                }
                json.append(profile.allowedSignatureIds[i]);
            }
            json.append("]}");
        }
        json.append("]}");
        return json.toString();
    }

    void shellSetProfile(String packageName, int mode) {
        final int userId = shellUserId(packageName);
        final TrackerShieldProfileStore profiles = profilesFor(userId);
        final TrackerShieldProfileStore.AppProfile profile = profiles.get(packageName);
        final TrackerShieldProfileStore.AppProfile updated = profile == null
                ? new TrackerShieldProfileStore.AppProfile() : profile;
        updated.mode = mode;
        updated.dnsMask = 0;
        profiles.put(packageName, updated);
        pushPolicy();
    }

    void shellSetPause(String packageName, long pauseUntil) {
        final int userId = shellUserId(packageName);
        final TrackerShieldProfileStore profiles = profilesFor(userId);
        final TrackerShieldProfileStore.AppProfile profile = profiles.get(packageName);
        final TrackerShieldProfileStore.AppProfile updated = profile == null
                ? new TrackerShieldProfileStore.AppProfile() : profile;
        updated.pauseUntil = pauseUntil;
        profiles.put(packageName, updated);
        pushPolicy();
    }

    void shellSetAllowed(String packageName, int trackerId, boolean allowed) {
        final int userId = shellUserId(packageName);
        final TrackerShieldProfileStore profiles = profilesFor(userId);
        final TrackerShieldProfileStore.AppProfile profile = profiles.get(packageName);
        final TrackerShieldProfileStore.AppProfile updated = profile == null
                ? new TrackerShieldProfileStore.AppProfile() : profile;
        final List<Integer> ids = new ArrayList<>();
        for (int id : updated.allowedSignatureIds) {
            if (id != trackerId) {
                ids.add(id);
            }
        }
        if (allowed) {
            ids.add(trackerId);
        }
        updated.allowedSignatureIds = new int[ids.size()];
        for (int i = 0; i < ids.size(); i++) {
            updated.allowedSignatureIds[i] = ids.get(i);
        }
        profiles.put(packageName, updated);
        pushPolicy();
    }

    String shellPackageForUid(int uid) {
        final String[] names = getContext().getPackageManager().getPackagesForUid(uid);
        return names == null || names.length == 0 ? null : names[0];
    }

    int shellUidForPackage(String packageName) {
        final PackageManagerInternal pm = mPmInternal;
        return pm == null ? -1 : pm.getPackageUid(packageName, 0, shellUserId(packageName));
    }

    String shellExplain(int uid, String host) {
        return mPolicy.explain(uid, host);
    }

    List<TrackerShieldHistoryStore.Observed> shellObserved(String packageName) {
        final int userId = shellUserId(packageName);
        final PerUser perUser = user(userId);
        final String uidKey = uidKeyOf(packageName, userId);
        if (uidKey == null || !perUser.historyOpen) {
            return null;
        }
        return perUser.history.observedFor(uidKey, dayOf(System.currentTimeMillis()));
    }

    TrackerBlocked[] shellBlocked(String packageName, int days) {
        final int userId = shellUserId(packageName);
        if (uidKeyOf(packageName, userId) == null) {
            return null;
        }
        return blockedOf(packageName, days, userId);
    }

    String shellEffectiveStateJson() {
        final TrackerEffectiveState state = effectiveState();
        return "{\"mode\":" + state.mode + ",\"enabled\":" + state.enabled
                + ",\"observeOnly\":" + state.observeOnly
                + ",\"defaultProfile\":" + state.defaultProfile
                + ",\"blockingApps\":" + state.blockingApps
                + ",\"pushedGeneration\":" + state.pushedGeneration
                + ",\"appliedGeneration\":" + state.appliedGeneration
                + ",\"applied\":" + state.applied
                + ",\"tableLoaded\":" + state.tableLoaded
                + ",\"tableEntries\":" + state.tableEntries + "}";
    }

    void shellSetMode(int mode) {
        // The shell arrives with its own identity, which the settings provider does not accept
        // for these keys; write as the service, the same way the binder path does.
        asSelf(() -> {
            setMode(mode);
            return null;
        });
    }

    String shellTotalsJson(int days) {
        final TrackerTotals totals = totalsOf(days, UserHandle.USER_SYSTEM);
        return "{\"observed\":" + totals.observed + ",\"blocked\":" + totals.blocked
                + ",\"apps\":" + totals.apps + ",\"trackers\":" + totals.trackers + "}";
    }

    String shellSeriesJson(int days) {
        final StringBuilder json = new StringBuilder("[");
        final TrackerDayTotal[] series = seriesOf(days, UserHandle.USER_SYSTEM);
        for (int i = 0; i < series.length; i++) {
            if (i > 0) {
                json.append(',');
            }
            json.append("{\"day\":").append(series[i].day)
                    .append(",\"observed\":").append(series[i].observed)
                    .append(",\"blocked\":").append(series[i].blocked).append('}');
        }
        return json.append(']').toString();
    }

    String shellTopAppsJson(int days, int limit) {
        final StringBuilder json = new StringBuilder("[");
        final TrackerAppTotal[] apps = topAppsOf(days, limit, UserHandle.USER_SYSTEM);
        for (int i = 0; i < apps.length; i++) {
            if (i > 0) {
                json.append(',');
            }
            json.append("{\"pkg\":\"").append(apps[i].packageName)
                    .append("\",\"observed\":").append(apps[i].observed)
                    .append(",\"blocked\":").append(apps[i].blocked)
                    .append(",\"trackers\":").append(apps[i].trackers).append('}');
        }
        return json.append(']').toString();
    }

    void shellSweep() {
        final Handler handler = mHandler;
        if (handler != null) {
            handler.post(() -> {
                try {
                    sweepAll();
                } catch (RuntimeException e) {
                    Slog.w(TAG, "sweep failed", e);
                }
            });
        }
    }

    void shellFlush() {
        final Handler handler = mHandler;
        if (handler != null) {
            handler.post(() -> {
                try {
                    flushAll();
                } catch (RuntimeException e) {
                    Slog.w(TAG, "flush failed", e);
                }
            });
        }
    }

    int shellCategories(String host) {
        final TrackerShieldDb db = mDb;
        final TrackerShieldDb.Signature signature = db == null ? null : db.match(host);
        return signature == null ? 0 : signature.categories;
    }

    void shellDrain() {
        final Handler handler = mHandler;
        if (handler != null) {
            handler.post(() -> {
                try {
                    drainBlocked();
                } catch (RuntimeException e) {
                    Slog.w(TAG, "blocked drain failed", e);
                }
            });
        }
    }

    void shellRepush() {
        pushPolicy();
    }

    void shellClearHistory(String packageName) {
        final int userId = shellUserId(packageName);
        final PerUser perUser = user(userId);
        final String uidKey = uidKeyOf(packageName, userId);
        if (uidKey != null && perUser.historyOpen) {
            perUser.history.removeForUids(List.of(uidKey));
        }
    }

    private int shellUserId(String packageName) {
        final PackageManagerInternal pm = mPmInternal;
        if (pm == null) {
            return UserHandle.USER_SYSTEM;
        }
        final UserManager um = getContext().getSystemService(UserManager.class);
        if (um != null) {
            for (UserInfo info : um.getAliveUsers()) {
                if (pm.getPackageUid(packageName, 0, info.id) >= 0) {
                    return info.id;
                }
            }
        }
        return UserHandle.USER_SYSTEM;
    }

    private static int maskOf(TrackerShieldProfileStore.AppProfile profile, long now) {
        if (profile.pauseUntil > now) {
            return 0;
        }
        switch (profile.mode) {
            case TrackerShieldProfileStore.MODE_BALANCED:
                return MASK_BALANCED;
            case TrackerShieldProfileStore.MODE_STRICT:
                return MASK_STRICT;
            case TrackerShieldProfileStore.MODE_CUSTOM:
                return profile.dnsMask;
            default:
                return 0;
        }
    }

    private int defaultMask(ContentResolver resolver) {
        final int profile = Settings.Secure.getIntForUser(resolver,
                Settings.Secure.TRACKER_SHIELD_DEFAULT_PROFILE,
                TrackerShieldProfileStore.MODE_OBSERVE, UserHandle.USER_SYSTEM);
        switch (profile) {
            case TrackerShieldProfileStore.MODE_BALANCED:
                return MASK_BALANCED;
            case TrackerShieldProfileStore.MODE_STRICT:
                return MASK_STRICT;
            default:
                return 0;
        }
    }

    private TrackerShieldProfileStore profilesFor(int userId) {
        synchronized (mLock) {
            PerUser perUser = mUsers.get(userId);
            if (perUser == null) {
                perUser = new PerUser(userId);
                mUsers.put(userId, perUser);
            }
            return perUser.profiles;
        }
    }

    private PerUser user(int userId) {
        synchronized (mLock) {
            PerUser perUser = mUsers.get(userId);
            if (perUser == null) {
                perUser = new PerUser(userId);
                mUsers.put(userId, perUser);
            }
            if (!perUser.historyOpen
                    && System.currentTimeMillis() - perUser.historyOpenAttemptAt >= OPEN_RETRY_MS) {
                perUser.historyOpenAttemptAt = System.currentTimeMillis();
                perUser.historyOpen = perUser.history.open();
            }
            return perUser;
        }
    }

    private void reopenForUnlock(int userId) {
        synchronized (mLock) {
            PerUser perUser = mUsers.get(userId);
            if (perUser == null) {
                perUser = new PerUser(userId);
                mUsers.put(userId, perUser);
            }
            perUser.historyOpenAttemptAt = 0;
            if (!perUser.historyOpen) {
                perUser.historyOpenAttemptAt = System.currentTimeMillis();
                perUser.historyOpen = perUser.history.open();
            }
        }
    }

    private static int dayOf(long time) {
        return (int) ((time + TimeZone.getDefault().getOffset(time)) / 86_400_000L);
    }

    private void handleDnsEvent(int netId, String rawHostname, long timestamp, int uid) {
        final long now = timestamp > 0 ? timestamp : System.currentTimeMillis();
        int appUid = uid;
        if (Process.isSdkSandboxUid(appUid)) {
            appUid = Process.getAppUidForSdkSandboxUid(appUid);
        }
        if (UserHandle.getAppId(appUid) < Process.FIRST_APPLICATION_UID) {
            return;
        }
        final String hostname = normalize(rawHostname);
        if (hostname == null) {
            return;
        }
        final int userId = UserHandle.getUserId(appUid);
        final ContentResolver resolver = getContext().getContentResolver();
        if (!observe(resolver)) {
            return;
        }
        final PerUser perUser = user(userId);
        final String uidKey = attribution(appUid);
        final TrackerShieldDb db = mDb;
        final TrackerShieldDb.Signature signature = db == null ? null : db.match(hostname);
        if (signature == null) {
            mUnmatched++;
            if (recordAllDomains(resolver) && uidKey != null) {
                synchronized (mLock) {
                    perUser.debug.add(event(uidKey, hostname, "", netId, now));
                    if (perUser.debug.size() >= MAX_PENDING) {
                        perUser.debug.remove(0);
                        mDropped++;
                    }
                }
            }
            return;
        }
        if (uidKey == null) {
            return;
        }
        final int mask = maskFor(resolver, perUser, uidKey);
        if ((signature.categories & MASK_BALANCED) != 0 && (mask & MASK_BALANCED) == 0) {
            mWouldBlockBalanced++;
        }
        if ((signature.categories & MASK_STRICT) != 0 && (mask & MASK_STRICT) == 0) {
            mWouldBlockStrict++;
        }
        final List<TrackerShieldHistoryStore.Event> pendingObserved;
        final List<TrackerShieldHistoryStore.Event> pendingDaily;
        synchronized (mLock) {
            mObserved++;
            perUser.observed.add(event(uidKey, hostname, Integer.toString(signature.trackerId),
                    netId, now));
            perUser.daily.add(event(uidKey, hostname, Integer.toString(signature.trackerId),
                    netId, now));
            trim(perUser.observed);
            trim(perUser.daily);
            if (perUser.observed.size() >= FLUSH_SIZE) {
                pendingObserved = new ArrayList<>(perUser.observed);
                pendingDaily = new ArrayList<>(perUser.daily);
                perUser.observed.clear();
                perUser.daily.clear();
            } else {
                pendingObserved = null;
                pendingDaily = null;
            }
        }
        if (pendingObserved != null) {
            perUser.history.recordObserved(pendingObserved);
            perUser.history.recordDailyTotals(pendingDaily);
        }
    }

    private void trim(List<TrackerShieldHistoryStore.Event> events) {
        while (events.size() >= MAX_PENDING) {
            events.remove(0);
            mDropped++;
        }
    }

    private static TrackerShieldHistoryStore.Event event(String uidKey, String hostname,
            String trackerId, int netId, long time) {
        final TrackerShieldHistoryStore.Event event = new TrackerShieldHistoryStore.Event();
        event.uidKey = uidKey;
        event.hostname = hostname;
        event.trackerId = trackerId;
        event.netId = netId;
        event.time = time;
        event.day = dayOf(time);
        return event;
    }

    private int maskFor(ContentResolver resolver, PerUser perUser, String uidKey) {
        final String packageName = packageOf(uidKey);
        if (packageName != null) {
            final TrackerShieldProfileStore.AppProfile profile = perUser.profiles.get(packageName);
            if (profile != null) {
                switch (profile.mode) {
                    case TrackerShieldProfileStore.MODE_BALANCED:
                        return MASK_BALANCED;
                    case TrackerShieldProfileStore.MODE_STRICT:
                        return MASK_STRICT;
                    case TrackerShieldProfileStore.MODE_CUSTOM:
                        return profile.dnsMask;
                    default:
                        break;
                }
            }
        }
        return defaultMask(resolver);
    }

    private static String packageOf(String uidKey) {
        if (uidKey == null) {
            return null;
        }
        final int colon = uidKey.indexOf(':');
        return colon > 0 ? uidKey.substring(0, colon) : uidKey;
    }

    private String attribution(int uid) {
        final PackageManagerInternal pm = mPmInternal;
        if (pm == null) {
            return null;
        }
        try {
            return pm.getNameForUid(uid);
        } catch (RuntimeException e) {
            return null;
        }
    }

    private static String normalize(String hostname) {
        String host = hostname.trim();
        if (host.isEmpty()) {
            return null;
        }
        if (host.endsWith(".")) {
            host = host.substring(0, host.length() - 1);
        }
        host = host.toLowerCase();
        if (host.isEmpty() || host.indexOf('/') >= 0 || host.indexOf(' ') >= 0) {
            return null;
        }
        return host;
    }

    private String[] staticPackages(int userId) {
        final TrackerShieldDb db = mDb;
        if (db == null) {
            return new String[0];
        }
        synchronized (mLock) {
            final List<String> cached = mStaticPackages.get(userId);
            final Long inventoryAt = mStaticInventoryAt.get(userId);
            if (cached != null && !cached.isEmpty() && inventoryAt != null
                    && System.currentTimeMillis() - inventoryAt < STATIC_INVENTORY_INTERVAL_MS) {
                return cached.toArray(new String[0]);
            }
        }
        final List<String> found = new ArrayList<>();
        final PerUser perUser = user(userId);
        try {
            final List<PackageInfo> packages = getContext().getPackageManager()
                    .getInstalledPackagesAsUser(PackageManager.PackageInfoFlags.of(0), userId);
            for (PackageInfo info : packages) {
                if (info.applicationInfo == null
                        || UserHandle.getAppId(info.applicationInfo.uid)
                        < Process.FIRST_APPLICATION_UID) {
                    continue;
                }
                final List<TrackerShieldScanner.Finding> findings =
                        TrackerShieldScanner.scan(getContext(), db, info.packageName, userId);
                if (findings.isEmpty()) {
                    continue;
                }
                found.add(info.packageName);
                if (perUser.historyOpen) {
                    for (TrackerShieldScanner.Finding finding : findings) {
                        perUser.history.recordStaticFinding(info.packageName,
                                info.getLongVersionCode(), info.lastUpdateTime,
                                Integer.toString(finding.trackerId), finding.marker, db.version());
                    }
                }
            }
        } catch (RuntimeException e) {
            Slog.w(TAG, "manifest inventory failed", e);
        }
        synchronized (mLock) {
            mStaticPackages.put(userId, new ArrayList<>(found));
            mStaticInventoryAt.put(userId, System.currentTimeMillis());
        }
        return found.toArray(new String[0]);
    }

    private TrackerPermissionUse[] permissionUsage(int days) {
        final long end = System.currentTimeMillis();
        final long begin = Math.max(0, end - days * 24L * 60L * 60L * 1000L);
        final int userId = UserHandle.getCallingUserId();
        final PerUser perUser = user(userId);
        if (perUser.historyOpen) {
            final List<TrackerPermissionUse> stored =
                    perUser.history.opUsage(userId, PERMISSION_OPS_SET,
                            begin / OP_DAY_MILLIS);
            if (!stored.isEmpty()) {
                return stored.toArray(new TrackerPermissionUse[0]);
            }
        }
        return historicalOps(begin, end, userId);
    }

    private TrackerPermissionUse[] historicalOps(long begin, long end, int userId) {
        final AppOpsManager appOps = getContext().getSystemService(AppOpsManager.class);
        if (appOps == null) {
            return new TrackerPermissionUse[0];
        }
        final AppOpsManager.HistoricalOpsRequest request =
                new AppOpsManager.HistoricalOpsRequest.Builder(begin, end)
                        .setOpNames(PERMISSION_OPS_LIST)
                        .setFlags(AppOpsManager.OP_FLAG_SELF
                                | AppOpsManager.OP_FLAG_TRUSTED_PROXIED)
                        .setHistoryFlags(AppOpsManager.HISTORY_FLAG_DISCRETE)
                        .build();
        final CountDownLatch latch = new CountDownLatch(1);
        final AtomicReference<AppOpsManager.HistoricalOps> result = new AtomicReference<>();
        appOps.getHistoricalOps(request, Runnable::run, ops -> {
            result.set(ops);
            latch.countDown();
        });
        try {
            latch.await(3, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        final AppOpsManager.HistoricalOps history = result.get();
        if (history == null) {
            return new TrackerPermissionUse[0];
        }
        final List<TrackerPermissionUse> usage = new ArrayList<>();
        final int flags = AppOpsManager.OP_FLAG_SELF | AppOpsManager.OP_FLAG_TRUSTED_PROXIED;
        for (int i = 0; i < history.getUidCount(); i++) {
            final AppOpsManager.HistoricalUidOps uidOps = history.getUidOpsAt(i);
            final int uid = uidOps.getUid();
            if (UserHandle.getUserId(uid) != userId) {
                continue;
            }
            if (UserHandle.getAppId(uid) < Process.FIRST_APPLICATION_UID) {
                continue;
            }
            for (int j = 0; j < uidOps.getPackageCount(); j++) {
                final AppOpsManager.HistoricalPackageOps packageOps = uidOps.getPackageOpsAt(j);
                for (int k = 0; k < packageOps.getOpCount(); k++) {
                    final AppOpsManager.HistoricalOp op = packageOps.getOpAt(k);
                    if (!PERMISSION_OPS_SET.contains(op.getOpName())) {
                        continue;
                    }
                    final int count = (int) (op.getForegroundAccessCount(flags)
                            + op.getBackgroundAccessCount(flags));
                    if (count == 0) {
                        continue;
                    }
                    long last = 0;
                    for (AppOpsManager.AttributedOpEntry entry
                            : op.getForegroundDiscreteAccesses(flags)) {
                        last = Math.max(last, entry.getLastAccessTime(flags));
                    }
                    for (AppOpsManager.AttributedOpEntry entry
                            : op.getBackgroundDiscreteAccesses(flags)) {
                        last = Math.max(last, entry.getLastAccessTime(flags));
                    }
                    usage.add(new TrackerPermissionUse(packageOps.getPackageName(),
                            op.getOpName(), count, last));
                }
            }
        }
        return usage.toArray(new TrackerPermissionUse[0]);
    }

    private TrackerMarker[] staticFindingsOf(String packageName, int userId) {
        final StaticEntry entry = staticEntryOf(packageName, userId);
        return entry == null ? new TrackerMarker[0] : toMarkers(entry.findings, entry.partial);
    }

    private boolean staticScanPartialOf(String packageName, int userId) {
        final StaticEntry entry = staticEntryOf(packageName, userId);
        return entry == null || entry.partial;
    }

    private StaticEntry staticEntryOf(String packageName, int userId) {
        final TrackerShieldDb db = mDb;
        if (db == null) {
            return null;
        }
        final long[] version = TrackerShieldScanner.versionOf(getContext(), packageName, userId);
        if (version == null) {
            return null;
        }
        final String key = userId + "/" + packageName;
        synchronized (mLock) {
            final StaticEntry cached = mStatic.get(key);
            if (cached != null && cached.versionCode == version[0]
                    && cached.lastUpdateTime == version[1]
                    && cached.dbVersion.equals(db.version())
                    && (!cached.partial
                            || System.currentTimeMillis() - cached.scannedAt
                                    < PARTIAL_CACHE_MS)) {
                return cached;
            }
        }
        final List<TrackerShieldScanner.Finding> findings =
                TrackerShieldScanner.scan(getContext(), db, packageName, userId);
        final boolean dexIncomplete = addDexFindings(findings, db, packageName, userId);
        final PerUser perUser = user(userId);
        if (perUser.historyOpen) {
            for (TrackerShieldScanner.Finding finding : findings) {
                perUser.history.recordStaticFinding(packageName, version[0], version[1],
                        Integer.toString(finding.trackerId), finding.marker, db.version());
            }
        }
        final StaticEntry entry = new StaticEntry(version[0], version[1], db.version(), findings,
                dexIncomplete, System.currentTimeMillis());
        synchronized (mLock) {
            mStatic.put(key, entry);
        }
        return entry;
    }

    private static TrackerMarker[] toMarkers(List<TrackerShieldScanner.Finding> findings,
            boolean partial) {
        final TrackerMarker[] markers = new TrackerMarker[findings.size()];
        for (int i = 0; i < findings.size(); i++) {
            final TrackerShieldScanner.Finding finding = findings.get(i);
            final TrackerMarker marker = new TrackerMarker();
            marker.trackerId = finding.trackerId;
            marker.trackerName = finding.trackerName;
            marker.marker = finding.marker;
            marker.categories = finding.categories;
            marker.partialCoverage = partial;
            markers[i] = marker;
        }
        return markers;
    }

    private String uidKeyOf(String packageName, int userId) {
        final PackageManagerInternal pm = mPmInternal;
        if (pm == null) {
            return null;
        }
        final int uid = pm.getPackageUid(packageName, 0, userId);
        return uid < 0 ? null : attribution(uid);
    }

    private String trackerName(int trackerId) {
        final TrackerShieldDb db = mDb;
        return db == null ? null : db.trackerName(trackerId);
    }

    private TrackerActivity[] activityOf(String packageName, int userId) {
        final String uidKey = uidKeyOf(packageName, userId);
        if (uidKey == null) {
            return new TrackerActivity[0];
        }
        final PerUser perUser = user(userId);
        if (!perUser.historyOpen) {
            return new TrackerActivity[0];
        }
        final int nowDay = dayOf(System.currentTimeMillis());
        final List<TrackerShieldHistoryStore.Observed> rows =
                perUser.history.observedFor(uidKey, nowDay);
        final TrackerActivity[] activity = new TrackerActivity[rows.size()];
        final TrackerShieldDb db = mDb;
        for (int i = 0; i < rows.size(); i++) {
            final TrackerShieldHistoryStore.Observed row = rows.get(i);
            final int trackerId = parseTrackerId(row.trackerId);
            final TrackerShieldDb.Signature signature = db == null ? null : db.match(row.hostname);
            final TrackerActivity entry = new TrackerActivity();
            entry.hostname = row.hostname;
            entry.trackerId = trackerId;
            entry.trackerName = trackerName(trackerId);
            entry.queries = row.queries;
            entry.daysMask = row.daysMask;
            entry.lastSeen = row.lastSeen;
            entry.categories = signature == null ? 0 : signature.categories;
            activity[i] = entry;
        }
        return activity;
    }

    private TrackerBlocked[] blockedOf(String packageName, int days, int userId) {
        final String uidKey = uidKeyOf(packageName, userId);
        if (uidKey == null) {
            return new TrackerBlocked[0];
        }
        final PerUser perUser = user(userId);
        if (!perUser.historyOpen) {
            return new TrackerBlocked[0];
        }
        final long since = System.currentTimeMillis() - clampDays(days) * OP_DAY_MILLIS;
        final List<TrackerShieldHistoryStore.Blocked> rows =
                perUser.history.blockedFor(uidKey, since);
        final TrackerBlocked[] blocked = new TrackerBlocked[rows.size()];
        final TrackerShieldDb db = mDb;
        for (int i = 0; i < rows.size(); i++) {
            final TrackerShieldHistoryStore.Blocked row = rows.get(i);
            final TrackerShieldDb.Signature signature = db == null ? null : db.match(row.hostname);
            final TrackerBlocked entry = new TrackerBlocked();
            entry.hostname = row.hostname;
            entry.count = row.count;
            entry.lastBlocked = row.lastBlocked;
            entry.trackerId = signature == null ? -1 : signature.trackerId;
            entry.trackerName = signature == null ? null : signature.trackerName;
            entry.categories = signature == null ? 0 : signature.categories;
            blocked[i] = entry;
        }
        return blocked;
    }

    private TrackerTotals totalsOf(int days, int userId) {
        final PerUser perUser = user(userId);
        if (!perUser.historyOpen) {
            return new TrackerTotals();
        }
        return perUser.history.totals(sinceDay(days));
    }

    private TrackerDayTotal[] seriesOf(int days, int userId) {
        final PerUser perUser = user(userId);
        if (!perUser.historyOpen) {
            return new TrackerDayTotal[0];
        }
        return perUser.history.dailySeries(sinceDay(days)).toArray(new TrackerDayTotal[0]);
    }

    private TrackerAppTotal[] topAppsOf(int days, int limit, int userId) {
        final PerUser perUser = user(userId);
        if (!perUser.historyOpen) {
            return new TrackerAppTotal[0];
        }
        final int capped = Math.max(1, Math.min(MAX_TOP_APPS, limit));
        final List<TrackerAppTotal> rows = perUser.history.topApps(sinceDay(days), capped);
        final List<TrackerAppTotal> apps = new ArrayList<>(rows.size());
        for (TrackerAppTotal row : rows) {
            if (row.observed + row.blocked == 0) {
                continue;
            }
            final String packageName = packageOf(row.packageName);
            if (packageName.isEmpty()) {
                continue;
            }
            row.packageName = packageName;
            apps.add(row);
        }
        return apps.toArray(new TrackerAppTotal[0]);
    }

    private TrackerEffectiveState effectiveState() {
        final ContentResolver resolver = getContext().getContentResolver();
        final int settingsUser = UserHandle.USER_SYSTEM;
        final boolean enabled = isEnabled(resolver);
        final boolean observeOnly = Settings.Secure.getIntForUser(resolver,
                Settings.Secure.TRACKER_SHIELD_OBSERVE_ONLY, 1, settingsUser) != 0;
        final int blockingApps = blockingAppsFor(settingsUser);
        final boolean blocking = enabled && !observeOnly
                && (defaultMask(resolver) != 0 || blockingApps > 0);
        final int pushed = mPolicy.pendingGeneration();
        final int applied = mPolicy.appliedGeneration();
        final TrackerEffectiveState state = new TrackerEffectiveState();
        state.enabled = enabled;
        state.observeOnly = observeOnly;
        state.mode = !enabled ? TrackerShieldManager.MODE_OFF
                : blocking ? TrackerShieldManager.MODE_BLOCK : TrackerShieldManager.MODE_OBSERVE;
        state.defaultProfile = Settings.Secure.getIntForUser(resolver,
                Settings.Secure.TRACKER_SHIELD_DEFAULT_PROFILE,
                TrackerShieldProfileStore.MODE_OBSERVE, settingsUser);
        state.blockingApps = blockingApps;
        state.pushedGeneration = pushed;
        state.appliedGeneration = applied;
        state.applied = pushed >= 0 && pushed == applied;
        state.tableLoaded = mPolicy.tableLoaded();
        state.tableEntries = mPolicy.tableEntryCount();
        return state;
    }

    /**
     * Apps whose own profile blocks more than nothing right now. Counted from the same store the
     * policy is built from, so a paused or vanished app does not inflate it.
     */
    private int blockingAppsFor(int userId) {
        final PackageManagerInternal pm = mPmInternal;
        if (pm == null) {
            return 0;
        }
        final long now = System.currentTimeMillis();
        int count = 0;
        for (Map.Entry<String, TrackerShieldProfileStore.AppProfile> entry
                : profilesFor(userId).snapshot().entrySet()) {
            if (maskOf(entry.getValue(), now) <= 0) {
                continue;
            }
            if (pm.getPackageUid(entry.getKey(), 0, userId) >= 0) {
                count++;
            }
        }
        return count;
    }

    private void setMode(int mode) {
        final ContentResolver resolver = getContext().getContentResolver();
        if (mode == TrackerShieldManager.MODE_OFF) {
            // Recording off never leaves blocking armed: whoever resumes recording has to ask
            // for blocking again, and a stale observe flag is what makes that the safe default.
            Settings.Secure.putIntForUser(resolver, Settings.Secure.TRACKER_SHIELD_OBSERVE_ONLY, 1,
                    UserHandle.USER_SYSTEM);
            Settings.Secure.putIntForUser(resolver, Settings.Secure.TRACKER_SHIELD_ENABLED, 0,
                    UserHandle.USER_SYSTEM);
        } else if (mode == TrackerShieldManager.MODE_OBSERVE) {
            Settings.Secure.putIntForUser(resolver, Settings.Secure.TRACKER_SHIELD_OBSERVE_ONLY, 1,
                    UserHandle.USER_SYSTEM);
            Settings.Secure.putIntForUser(resolver, Settings.Secure.TRACKER_SHIELD_ENABLED, 1,
                    UserHandle.USER_SYSTEM);
        } else if (mode == TrackerShieldManager.MODE_BLOCK) {
            final int current = Settings.Secure.getIntForUser(resolver,
                    Settings.Secure.TRACKER_SHIELD_DEFAULT_PROFILE,
                    TrackerShieldProfileStore.MODE_OBSERVE, UserHandle.USER_SYSTEM);
            if (current < TrackerShieldProfileStore.MODE_BALANCED) {
                Settings.Secure.putIntForUser(resolver,
                        Settings.Secure.TRACKER_SHIELD_DEFAULT_PROFILE,
                        TrackerShieldProfileStore.MODE_BALANCED, UserHandle.USER_SYSTEM);
            }
            Settings.Secure.putIntForUser(resolver, Settings.Secure.TRACKER_SHIELD_OBSERVE_ONLY, 0,
                    UserHandle.USER_SYSTEM);
            Settings.Secure.putIntForUser(resolver, Settings.Secure.TRACKER_SHIELD_ENABLED, 1,
                    UserHandle.USER_SYSTEM);
        } else {
            return;
        }
        pushPolicy();
    }

    private static int clampDays(int days) {
        return Math.max(1, Math.min(MAX_DAYS, days));
    }

    private int sinceDay(int days) {
        return dayOf(System.currentTimeMillis()) - clampDays(days) + 1;
    }

    private static int parseTrackerId(String trackerId) {
        try {
            return Integer.parseInt(trackerId);
        } catch (NumberFormatException e) {
            return -1;
        }
    }

    private void flushAll() {
        final List<PerUser> users = new ArrayList<>();
        synchronized (mLock) {
            for (int i = 0; i < mUsers.size(); i++) {
                if (mUsers.valueAt(i).historyOpen) {
                    users.add(mUsers.valueAt(i));
                }
            }
        }
        for (PerUser perUser : users) {
            try {
                flushPending(perUser);
            } catch (RuntimeException e) {
                Slog.w(TAG, "flush failed", e);
            }
        }
    }

    private void flushPending(PerUser perUser) {
        final List<TrackerShieldHistoryStore.Event>[] taken;
        synchronized (mLock) {
            taken = takePending(perUser);
        }
        writePending(perUser, taken);
    }

    private static List<TrackerShieldHistoryStore.Event>[] takePending(PerUser perUser) {
        @SuppressWarnings("unchecked")
        final List<TrackerShieldHistoryStore.Event>[] taken = new List[3];
        taken[0] = new ArrayList<>(perUser.observed);
        taken[1] = new ArrayList<>(perUser.daily);
        taken[2] = new ArrayList<>(perUser.debug);
        perUser.observed.clear();
        perUser.daily.clear();
        perUser.debug.clear();
        return taken;
    }

    private static void writePending(PerUser perUser,
            List<TrackerShieldHistoryStore.Event>[] taken) {
        perUser.history.recordObserved(taken[0]);
        perUser.history.recordDailyTotals(taken[1]);
        perUser.history.recordDebug(taken[2]);
    }

    private void sweepOpUsage() {
        final long now = System.currentTimeMillis();
        final long today = now / OP_DAY_MILLIS;
        for (int userId : mUserIds()) {
            final PerUser perUser = user(userId);
            if (!perUser.historyOpen) {
                continue;
            }
            for (int day = 0; day < OP_USAGE_DAYS; day++) {
                final long dayStart = (today - day) * OP_DAY_MILLIS;
                final long dayEnd = Math.min(now, dayStart + OP_DAY_MILLIS);
                if (dayStart >= now) {
                    continue;
                }
                for (TrackerPermissionUse use : historicalOps(dayStart, dayEnd, userId)) {
                    perUser.history.recordOpUsage(userId, use.packageName, use.opName,
                            today - day, use.count, use.lastAccessTime);
                }
            }
            perUser.history.pruneOpUsage(userId, today - OP_USAGE_RETENTION_DAYS);
        }
    }

    private int[] mUserIds() {
        final UserManager userManager = getContext().getSystemService(UserManager.class);
        if (userManager == null) {
            return new int[] {UserHandle.USER_SYSTEM};
        }
        final List<UserHandle> users = userManager.getUserHandles(true);
        final int[] ids = new int[users.size()];
        for (int i = 0; i < users.size(); i++) {
            ids[i] = users.get(i).getIdentifier();
        }
        return ids;
    }

    private void sweepAll() {
        final int nowDay = dayOf(System.currentTimeMillis());
        if (nowDay == mLastSweepDay) {
            return;
        }
        mLastSweepDay = nowDay;
        final ContentResolver resolver = getContext().getContentResolver();
        final long now = System.currentTimeMillis();
        final List<PerUser> users = new ArrayList<>();
        final List<Integer> userIds = new ArrayList<>();
        synchronized (mLock) {
            for (int i = 0; i < mUsers.size(); i++) {
                final PerUser perUser = mUsers.valueAt(i);
                if (!perUser.historyOpen) {
                    continue;
                }
                users.add(perUser);
                userIds.add(mUsers.keyAt(i));
            }
        }
        for (int i = 0; i < users.size(); i++) {
            int retention = Settings.Secure.getIntForUser(resolver,
                    Settings.Secure.TRACKER_SHIELD_RETENTION_DAYS, RETENTION_DAYS_DEFAULT,
                    userIds.get(i));
            if (retention <= 0) {
                retention = RETENTION_DAYS_DEFAULT;
            }
            users.get(i).history.sweep(retention, nowDay, now);
        }
        if (mSweeping) {
            return;
        }
        mSweeping = true;
        mBackground.execute(() -> {
            try {
                sweepOpUsage();
            } catch (RuntimeException e) {
                Slog.w(TAG, "op usage sweep failed", e);
            } finally {
                mSweeping = false;
            }
        });
    }

    private final class PackageRemovedReceiver extends BroadcastReceiver {
        @Override
        public void onReceive(Context context, Intent intent) {
            final String packageName = intent.getData() == null ? null
                    : intent.getData().getSchemeSpecificPart();
            if (packageName == null) {
                return;
            }
            final int uid = intent.getIntExtra(Intent.EXTRA_UID, -1);
            final int userId = uid < 0 ? UserHandle.USER_SYSTEM : UserHandle.getUserId(uid);
            mHandler.post(() -> {
                try {
                    synchronized (mLock) {
                        mStatic.remove(userId + "/" + packageName);
                        mStaticInventoryAt.remove(userId);
                        mStaticPackages.remove(userId);
                    }
                } catch (RuntimeException e) {
                    Slog.w(TAG, "static cache cleanup failed", e);
                }
            });
            if (!Intent.ACTION_PACKAGE_FULLY_REMOVED.equals(intent.getAction())) {
                return;
            }
            mHandler.post(() -> {
                try {
                    final PerUser perUser = user(userId);
                    perUser.profiles.remove(packageName);
                    if (perUser.historyOpen) {
                        perUser.history.removeStaticFindings(packageName);
                        perUser.history.removeOpUsage(packageName);
                        final List<String> keys = new ArrayList<>();
                        final String uidKey = uid < 0 ? null : attribution(uid);
                        if (uidKey != null) {
                            keys.add(uidKey);
                        }
                        keys.add(packageName);
                        perUser.history.removeForUids(keys);
                    }
                    pushPolicy();
                } catch (RuntimeException e) {
                    Slog.w(TAG, "uninstall cleanup failed", e);
                }
            });
        }
    }

    private void dumpState(PrintWriter pw) {
        pw.println("TrackerShield");
        pw.println("  signature table: " + (mDb == null ? "unavailable"
                : mDb.version() + " (" + mDb.size() + " entries)"));
        pw.println("  observed=" + mObserved + " unmatched=" + mUnmatched
                + " dropped=" + mDropped);
        pw.println("  shadow verdicts: balanced=" + mWouldBlockBalanced
                + " strict=" + mWouldBlockStrict);
        pw.println("  static scans cached: " + mStatic.size());
        pw.println("  published: " + mPublished + " blocked drained: " + mBlockedDrained
                + " counted: " + mBlockedCounted);
        pw.println("  policy generation=" + mPolicy.pendingGeneration()
                + " applied=" + mPolicy.appliedGeneration()
                + " uids=" + mPolicy.pendingUidCount() + mPolicy.pushedSummary());
        synchronized (mLock) {
            for (int i = 0; i < mUsers.size(); i++) {
                final PerUser perUser = mUsers.valueAt(i);
                pw.println("  user " + mUsers.keyAt(i) + ": history="
                        + (perUser.historyOpen ? perUser.history.countObserved() + " endpoints"
                        : "closed")
                        + " pending=" + (perUser.observed.size() + perUser.daily.size()
                        + perUser.debug.size()));
                for (java.util.Map.Entry<String, TrackerShieldProfileStore.AppProfile> entry
                        : perUser.profiles.snapshot().entrySet()) {
                    final TrackerShieldProfileStore.AppProfile profile = entry.getValue();
                    pw.println("    " + entry.getKey() + " mode=" + profile.mode
                            + " mask=0x" + Integer.toHexString(profile.dnsMask)
                            + " allowed=" + profile.allowedSignatureIds.length
                            + " paused=" + profile.pauseUntil);
                }
            }
        }
    }

    @Override
    public void onUserUnlocking(TargetUser user) {
        final int userId = user.getUserHandle().getIdentifier();
        if (mHandler != null) {
            mHandler.post(() -> {
                try {
                    reopenForUnlock(userId);
                    pushPolicy();
                    sweepAll();
                } catch (RuntimeException e) {
                    Slog.w(TAG, "user unlock work failed", e);
                }
            });
        }
    }

    @Override
    public void onUserStopping(TargetUser user) {
        if (mHandler != null) {
            final int userId = user.getUserHandle().getIdentifier();
            mHandler.post(() -> {
                try {
                    final PerUser perUser;
                    synchronized (mLock) {
                        perUser = mUsers.get(userId);
                        if (perUser == null) {
                            return;
                        }
                        perUser.historyOpen = false;
                    }
                    flushPending(perUser);
                    perUser.history.close();
                } catch (RuntimeException e) {
                    Slog.w(TAG, "user stop flush failed", e);
                }
            });
        }
    }
}
