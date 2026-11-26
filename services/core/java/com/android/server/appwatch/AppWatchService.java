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

package com.android.server.appwatch;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.appwatch.AppWatchChange;
import android.app.appwatch.AppWatchComponent;
import android.app.appwatch.AppWatchSnapshot;
import android.app.appwatch.IAppWatch;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.pm.ComponentInfo;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.content.pm.Signature;
import android.net.Uri;
import android.os.Binder;
import android.os.Bundle;
import android.os.Handler;
import android.os.Process;
import android.os.UserHandle;
import android.os.UserManager;
import android.util.Slog;

import com.android.internal.util.DumpUtils;
import com.android.server.ServiceThread;
import com.android.server.SystemService;
import com.android.server.tracker.TrackerShieldDb;
import com.android.server.tracker.TrackerShieldScanner;

import java.io.FileDescriptor;
import java.io.PrintWriter;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** Snapshots what each application declares, so updates can be compared later. */
public final class AppWatchService extends SystemService {
    private static final String TAG = "AppWatch";
    private static final String SERVICE_NAME = "app_watch";
    private static final String CHANNEL_ID = "app_watch";
    private static final int NOTIFY_ID_BASE = 0x4157;
    private static final long SCAN_VERSION = 1;
    private static final long EVENT_RETENTION_MILLIS = 180L * 24 * 60 * 60 * 1000;
    private static final int DUMP_EVENT_LIMIT = 50;

    private static final int FLAGS = PackageManager.GET_PERMISSIONS
            | PackageManager.GET_ACTIVITIES
            | PackageManager.GET_SERVICES
            | PackageManager.GET_RECEIVERS
            | PackageManager.GET_PROVIDERS
            | PackageManager.GET_SIGNING_CERTIFICATES
            | PackageManager.MATCH_DISABLED_COMPONENTS;

    private final Handler mHandler;
    private final Object mLock = new Object();
    private final List<AppWatchStore> mStores = new ArrayList<>();
    private volatile TrackerShieldDb mTrackerDb;
    private final android.os.ShellCommand mShell = new android.os.ShellCommand() {
        @Override
        public int onCommand(String cmd) {
            final int uid = Binder.getCallingUid();
            if (uid != Process.SHELL_UID && uid != Process.ROOT_UID) {
                getErrPrintWriter().println("only shell and root may call this service");
                return 1;
            }
            if (cmd == null) {
                return handleDefaultCommands(null);
            }
            switch (cmd) {
                case "help":
                    onHelp();
                    getOutPrintWriter().println("version 1");
                    return 0;
                case "changes":
                    return printChanges();
                case "snapshots":
                    return printSnapshots();
                case "rescan":
                    return rescan();
                default:
                    return handleDefaultCommands(cmd);
            }
        }

        @Override
        public void onHelp() {
            final PrintWriter out = getOutPrintWriter();
            out.println("App Watch commands:");
            out.println("  help                       this text");
            out.println("  changes <pkg>              JSON change events");
            out.println("  snapshots <pkg>            JSON snapshots");
            out.println("  rescan <pkg>               force a diff cycle");
            out.println("  version                    1");
        }

        private int printChanges() {
            final String packageName = getNextArg();
            if (packageName == null) {
                getErrPrintWriter().println("expected <pkg>");
                return 1;
            }
            final AppWatchStore store = storeFor(UserHandle.USER_SYSTEM);
            final List<AppWatchChange> changes =
                    store == null ? new ArrayList<>() : store.changes(packageName, 100);
            final PrintWriter out = getOutPrintWriter();
            out.print("[");
            for (int i = 0; i < changes.size(); i++) {
                final AppWatchChange change = changes.get(i);
                if (i > 0) {
                    out.print(',');
                }
                out.print("{\"kind\":\"" + change.kind + "\",\"detail\":\""
                        + safe(change.detail) + "\",\"old\":\"" + safe(change.oldValue)
                        + "\",\"new\":\"" + safe(change.newValue) + "\",\"time\":"
                        + change.time + "}");
            }
            out.println("]");
            return 0;
        }

        private int printSnapshots() {
            final String packageName = getNextArg();
            if (packageName == null) {
                getErrPrintWriter().println("expected <pkg>");
                return 1;
            }
            final AppWatchStore store = storeFor(UserHandle.USER_SYSTEM);
            final List<AppWatchSnapshot> snapshots =
                    store == null ? new ArrayList<>() : store.snapshots(packageName);
            final PrintWriter out = getOutPrintWriter();
            out.print("[");
            for (int i = 0; i < snapshots.size(); i++) {
                final AppWatchSnapshot snapshot = snapshots.get(i);
                if (i > 0) {
                    out.print(',');
                }
                out.print("{\"versionCode\":" + snapshot.versionCode + ",\"collectedAt\":"
                        + snapshot.collectedAt + ",\"signers\":\"" + safe(snapshot.signers)
                        + "\",\"certStatus\":\"" + safe(snapshot.certStatus)
                        + "\",\"permissions\":" + snapshot.permissionCount
                        + ",\"components\":" + snapshot.componentCount + "}");
            }
            out.println("]");
            return 0;
        }

        private int rescan() {
            final String packageName = getNextArg();
            if (packageName == null) {
                getErrPrintWriter().println("expected <pkg>");
                return 1;
            }
            collect(packageName, UserHandle.USER_SYSTEM, false);
            return 0;
        }

        private String safe(String value) {
            if (value == null) {
                return "";
            }
            return value.replace("\\", "\\\\").replace("\"", "\\\"");
        }
    };

    private final IAppWatch.Stub mBinder = new IAppWatch.Stub() {
        @Override
        public List<AppWatchChange> getChanges(String packageName, int limit) {
            enforceReader();
            final AppWatchStore store = storeFor(UserHandle.getCallingUserId());
            return store == null ? new ArrayList<>() : store.changes(packageName, limit);
        }

        @Override
        public List<AppWatchSnapshot> getSnapshots(String packageName) {
            enforceReader();
            final AppWatchStore store = storeFor(UserHandle.getCallingUserId());
            return store == null ? new ArrayList<>() : store.snapshots(packageName);
        }

        @Override
        public List<AppWatchComponent> getComponents(String packageName) {
            enforceReader();
            final AppWatchStore store = storeFor(UserHandle.getCallingUserId());
            if (store == null) {
                return new ArrayList<>();
            }
            final long snapshot = store.latestSnapshotId(packageName);
            return snapshot <= 0 ? new ArrayList<>() : store.components(snapshot);
        }

        @Override
        public List<String> getPackages() {
            enforceReader();
            final AppWatchStore store = storeFor(UserHandle.getCallingUserId());
            return store == null ? new ArrayList<>() : store.packages();
        }

        @Override
        public List<String> getChangedPackages(int days) {
            enforceReader();
            final AppWatchStore store = storeFor(UserHandle.getCallingUserId());
            return store == null ? new ArrayList<>() : store.changedPackages(days);
        }

        @Override
        public void onShellCommand(FileDescriptor in, FileDescriptor out, FileDescriptor err,
                String[] args, android.os.ShellCallback callback,
                android.os.ResultReceiver resultReceiver) {
            mShell.exec(this, in, out, err, args, callback, resultReceiver);
        }

        @Override
        protected void dump(FileDescriptor fd, PrintWriter pw, String[] args) {
            if (!DumpUtils.checkDumpPermission(getContext(), TAG, pw)) {
                return;
            }
            dumpState(pw, args);
        }
    };

    public AppWatchService(Context context) {
        super(context);
        final ServiceThread thread =
                new ServiceThread(TAG, Process.THREAD_PRIORITY_BACKGROUND, false);
        thread.start();
        mHandler = new Handler(thread.getLooper());
    }

    @Override
    public void onStart() {
        try {
            publishBinderService(SERVICE_NAME, mBinder);
        } catch (RuntimeException e) {
            Slog.e(TAG, "cannot publish " + SERVICE_NAME, e);
        }
    }

    @Override
    public void onBootPhase(int phase) {
        if (phase != SystemService.PHASE_BOOT_COMPLETED) {
            return;
        }
        mHandler.post(this::startObservers);
    }

    private void startObservers() {
        mTrackerDb = TrackerShieldDb.load();
        final PackageReceiver receiver = new PackageReceiver();
        final IntentFilter packageFilter = new IntentFilter(Intent.ACTION_PACKAGE_ADDED);
        packageFilter.addAction(Intent.ACTION_PACKAGE_REPLACED);
        packageFilter.addAction(Intent.ACTION_PACKAGE_FULLY_REMOVED);
        packageFilter.addDataScheme("package");
        getContext().registerReceiverForAllUsers(receiver, packageFilter, null, mHandler,
                Context.RECEIVER_NOT_EXPORTED);
        getContext().registerReceiverForAllUsers(receiver,
                new IntentFilter(Intent.ACTION_USER_REMOVED), null, mHandler,
                Context.RECEIVER_NOT_EXPORTED);
        try {
            getContext().getPackageManager().addOnPermissionsChangeListener(
                    uid -> mHandler.post(() -> onPermissionsChanged(uid)));
        } catch (RuntimeException e) {
            Slog.w(TAG, "cannot observe permission changes", e);
        }
        registerChannel();
        mHandler.post(this::inventory);
    }

    private final class PackageReceiver extends BroadcastReceiver {
        @Override
        public void onReceive(Context context, Intent intent) {
            final String action = intent.getAction();
            if (Intent.ACTION_USER_REMOVED.equals(action)) {
                final int userId = intent.getIntExtra(Intent.EXTRA_USER_HANDLE, -1);
                mHandler.post(() -> removeUser(userId));
                return;
            }
            final String packageName = intent.getData() == null
                    ? null : intent.getData().getSchemeSpecificPart();
            if (packageName == null) {
                return;
            }
            final int uid = intent.getIntExtra(Intent.EXTRA_UID, -1);
            if (uid < 0) {
                return;
            }
            final int userId = UserHandle.getUserId(uid);
            final boolean reinstall = Intent.ACTION_PACKAGE_ADDED.equals(action);
            mHandler.post(() -> {
                if (Intent.ACTION_PACKAGE_FULLY_REMOVED.equals(action)) {
                    removePackage(packageName, userId);
                } else {
                    collect(packageName, userId, reinstall);
                }
            });
        }
    }

    private void registerChannel() {
        ensureChannel(getContext().createContextAsUser(UserHandle.SYSTEM, 0));
    }

    private void ensureChannel(Context userContext) {
        final NotificationManager manager =
                userContext.getSystemService(NotificationManager.class);
        if (manager == null) {
            return;
        }
        manager.createNotificationChannel(new NotificationChannel(CHANNEL_ID,
                userContext.getString(com.android.internal.R.string.app_watch_channel_name),
                NotificationManager.IMPORTANCE_LOW));
    }

    private void notifyChanges(String packageName, int count, int userId) {
        final UserHandle user = UserHandle.of(userId);
        final Context userContext = getContext().createContextAsUser(user, 0);
        final NotificationManager manager =
                userContext.getSystemService(NotificationManager.class);
        if (manager == null) {
            return;
        }
        ensureChannel(userContext);
        final String label;
        try {
            final PackageManager pm = userContext.getPackageManager();
            label = pm.getApplicationInfo(packageName, 0).loadLabel(pm).toString();
        } catch (PackageManager.NameNotFoundException | RuntimeException e) {
            return;
        }
        final Bundle args = new Bundle();
        args.putString("package", packageName);
        final Intent intent = new Intent(Intent.ACTION_MAIN)
                .setClassName("com.android.settings", "com.android.settings.Settings")
                .setData(Uri.parse("trackershield://" + userId + "/" + packageName))
                .putExtra(":settings:show_fragment",
                        "com.android.settings.tracker.TrackerAppDetailSettings")
                .putExtra(":settings:show_fragment_args", args)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        final int requestCode = (userId * 31) ^ packageName.hashCode();
        final PendingIntent pending = PendingIntent.getActivityAsUser(getContext(), requestCode,
                intent, PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT, null,
                user);
        final Notification notification = new Notification.Builder(getContext(), CHANNEL_ID)
                .setSmallIcon(android.R.drawable.ic_dialog_info)
                .setContentTitle(getContext().getString(
                        com.android.internal.R.string.app_watch_notification_title, label))
                .setContentText(getContext().getString(
                        com.android.internal.R.string.app_watch_notification_text, count))
                .setContentIntent(pending)
                .setAutoCancel(true)
                .build();
        manager.notifyAsUser(userId + ":" + packageName,
                NOTIFY_ID_BASE + (packageName.hashCode() & 0x7fffffff), notification, user);
    }

    private void onPermissionsChanged(int uid) {
        final int userId = UserHandle.getUserId(uid);
        final AppWatchStore store = storeFor(userId);
        if (store == null) {
            return;
        }
        final PackageManager pm = getContext().getPackageManager();
        final String[] packages;
        try {
            packages = pm.getPackagesForUid(uid);
        } catch (RuntimeException e) {
            return;
        }
        if (packages == null) {
            return;
        }
        for (String packageName : packages) {
            try {
                recordGrantChanges(store, pm, packageName, userId);
            } catch (RuntimeException e) {
                Slog.w(TAG, "cannot diff grants for " + packageName, e);
            }
        }
    }

    private void recordGrantChanges(AppWatchStore store, PackageManager pm, String packageName,
            int userId) {
        final long snapshotId = store.latestSnapshotId(packageName);
        if (snapshotId <= 0) {
            return;
        }
        final PackageInfo info;
        try {
            info = pm.getPackageInfoAsUser(packageName, PackageManager.GET_PERMISSIONS, userId);
        } catch (PackageManager.NameNotFoundException e) {
            return;
        }
        if (info.requestedPermissions == null) {
            return;
        }
        final Map<String, Boolean> known = store.stateOf(snapshotId).permissions;
        final int[] flags = info.requestedPermissionsFlags == null
                ? new int[0] : info.requestedPermissionsFlags;
        for (int i = 0; i < info.requestedPermissions.length; i++) {
            final String permission = info.requestedPermissions[i];
            final Boolean before = known.get(permission);
            if (before == null) {
                continue;
            }
            final boolean granted = i < flags.length
                    && (flags[i] & PackageInfo.REQUESTED_PERMISSION_GRANTED) != 0;
            if (before == granted) {
                continue;
            }
            store.insertEvent(packageName, new AppWatchDiffer.Change(
                    AppWatchDiffer.GRANT_CHANGED, permission,
                    before ? "granted" : "denied", granted ? "granted" : "denied"));
            store.setGranted(snapshotId, permission, granted);
        }
    }

    private void inventory() {
        final UserManager userManager = getContext().getSystemService(UserManager.class);
        final PackageManager pm = getContext().getPackageManager();
        final List<UserHandle> users = userManager == null
                ? List.of(UserHandle.SYSTEM) : userManager.getUserHandles(true);
        for (UserHandle user : users) {
            final AppWatchStore store = storeFor(user.getIdentifier());
            if (store == null) {
                continue;
            }
            final int userId = user.getIdentifier();
            final List<PackageInfo> packages;
            try {
                packages = pm.getInstalledPackagesAsUser(
                        PackageManager.PackageInfoFlags.of(FLAGS), userId);
            } catch (RuntimeException e) {
                Slog.w(TAG, "cannot list packages for user " + userId, e);
                continue;
            }
            for (PackageInfo info : packages) {
                if (info.applicationInfo == null
                        || UserHandle.getAppId(info.applicationInfo.uid)
                        < Process.FIRST_APPLICATION_UID) {
                    continue;
                }
                if (store.hasSnapshot(info.packageName, info.getLongVersionCode(),
                        info.lastUpdateTime)) {
                    continue;
                }
                try {
                    record(store, info, userId, false, false);
                } catch (RuntimeException e) {
                    Slog.w(TAG, "cannot snapshot " + info.packageName, e);
                }
            }
            Slog.i(TAG, "user " + userId + " inventory: " + store.snapshotCount() + " snapshots");
        }
    }

    private void collect(String packageName, int userId, boolean reinstall) {
        final AppWatchStore store = storeFor(userId);
        if (store == null) {
            return;
        }
        try {
            final PackageInfo info = getContext().getPackageManager().getPackageInfoAsUser(
                    packageName, FLAGS, userId);
            if (store.hasSnapshot(packageName, info.getLongVersionCode(), info.lastUpdateTime)) {
                return;
            }
            record(store, info, userId, reinstall, true);
        } catch (PackageManager.NameNotFoundException | RuntimeException e) {
            Slog.w(TAG, "cannot snapshot " + packageName, e);
        }
    }

    private void record(AppWatchStore store, PackageInfo info, int userId, boolean reinstall,
            boolean notify) {
        final AppWatchStore.Snapshot snapshot = new AppWatchStore.Snapshot();
        snapshot.packageName = info.packageName;
        snapshot.versionCode = info.versionCode;
        snapshot.longVersionCode = info.getLongVersionCode();
        snapshot.lastUpdateTime = info.lastUpdateTime;
        snapshot.firstInstallTime = info.firstInstallTime;
        snapshot.installer = installerOf(info.packageName, userId);
        snapshot.signingDigest = signingDigestOf(info);
        snapshot.certStatus = certStatusOf(info);
        snapshot.flags = info.applicationInfo == null ? 0 : info.applicationInfo.flags;
        snapshot.collectedAt = System.currentTimeMillis();
        snapshot.scanVersion = SCAN_VERSION;

        final long previous = store.latestSnapshotId(info.packageName);
        final int[] recorded = {0};
        store.inTransaction(() -> {
            final long id = store.insertSnapshot(snapshot);
            if (id <= 0) {
                return;
            }
            insertPermissions(store, id, info);
            insertComponents(store, id, info);
            insertTrackers(store, id, info.packageName, userId);
            store.prune(info.packageName);
            if (previous > 0) {
                if (reinstall) {
                    store.insertEvent(info.packageName, new AppWatchDiffer.Change(
                            AppWatchDiffer.REINSTALL, null, null, null));
                }
                recorded[0] = recordChanges(store, info.packageName, previous, id);
                store.pruneEvents(EVENT_RETENTION_MILLIS);
            }
        });
        if (notify && recorded[0] > 0) {
            notifyChanges(info.packageName, recorded[0], userId);
        }
    }

    private int recordChanges(AppWatchStore store, String packageName, long before, long after) {
        int count = 0;
        for (AppWatchDiffer.Change change
                : AppWatchDiffer.diff(store.stateOf(before), store.stateOf(after))) {
            store.insertEvent(packageName, change);
            count++;
        }
        return count;
    }

    private void insertPermissions(AppWatchStore store, long id, PackageInfo info) {
        final String[] requested = info.requestedPermissions;
        if (requested == null) {
            return;
        }
        final int[] flags = info.requestedPermissionsFlags == null
                ? new int[0] : info.requestedPermissionsFlags;
        for (int i = 0; i < requested.length; i++) {
            final int flag = i < flags.length ? flags[i] : 0;
            store.insertPermission(id, requested[i],
                    (flag & PackageInfo.REQUESTED_PERMISSION_GRANTED) != 0);
        }
    }

    private void insertComponents(AppWatchStore store, long id, PackageInfo info) {
        insertComponents(store, id, "activity", info.activities);
        insertComponents(store, id, "service", info.services);
        insertComponents(store, id, "receiver", info.receivers);
        insertComponents(store, id, "provider", info.providers);
    }

    private void insertComponents(AppWatchStore store, long id, String kind,
            ComponentInfo[] components) {
        if (components == null) {
            return;
        }
        for (ComponentInfo component : components) {
            if (component == null || component.name == null) {
                continue;
            }
            store.insertComponent(id, kind, component.name, component.exported,
                    permissionOf(component), null);
        }
    }

    private static String permissionOf(ComponentInfo component) {
        if (component instanceof android.content.pm.ActivityInfo) {
            return ((android.content.pm.ActivityInfo) component).permission;
        }
        if (component instanceof android.content.pm.ServiceInfo) {
            return ((android.content.pm.ServiceInfo) component).permission;
        }
        if (component instanceof android.content.pm.ProviderInfo) {
            return ((android.content.pm.ProviderInfo) component).readPermission;
        }
        return null;
    }

    private void insertTrackers(AppWatchStore store, long id, String packageName, int userId) {
        final TrackerShieldDb db = mTrackerDb;
        if (db == null) {
            return;
        }
        for (TrackerShieldScanner.Finding finding
                : TrackerShieldScanner.scan(getContext(), db, packageName, userId)) {
            store.insertTracker(id, finding.trackerId, finding.marker, "manifest");
        }
    }

    private String installerOf(String packageName, int userId) {
        try {
            return getContext().createContextAsUser(UserHandle.of(userId), 0)
                    .getPackageManager().getInstallSourceInfo(packageName)
                    .getInstallingPackageName();
        } catch (PackageManager.NameNotFoundException | RuntimeException e) {
            return null;
        }
    }

    private static String certStatusOf(PackageInfo info) {
        if (info.signingInfo == null) {
            return "unsigned";
        }
        return info.signingInfo.hasMultipleSigners() ? "multiple-signers" : "signing-history";
    }

    private String signingDigestOf(PackageInfo info) {
        if (info.signingInfo == null) {
            return null;
        }
        final Signature[] signatures = info.signingInfo.hasMultipleSigners()
                ? info.signingInfo.getApkContentsSigners()
                : info.signingInfo.getSigningCertificateHistory();
        if (signatures == null || signatures.length == 0) {
            return null;
        }
        final Set<String> digests = new LinkedHashSet<>();
        for (Signature signature : signatures) {
            digests.add(sha256(signature.toByteArray()));
        }
        return String.join(",", digests);
    }

    private static String sha256(byte[] data) {
        try {
            final MessageDigest digest = MessageDigest.getInstance("SHA-256");
            final byte[] hash = digest.digest(data);
            final StringBuilder out = new StringBuilder(hash.length * 2);
            for (byte b : hash) {
                out.append(Character.forDigit((b >> 4) & 0xf, 16));
                out.append(Character.forDigit(b & 0xf, 16));
            }
            return out.toString();
        } catch (NoSuchAlgorithmException e) {
            return null;
        }
    }

    private void removePackage(String packageName, int userId) {
        final AppWatchStore store = storeFor(userId);
        if (store == null) {
            return;
        }
        try {
            store.removePackage(packageName);
        } catch (RuntimeException e) {
            Slog.w(TAG, "cannot remove " + packageName, e);
        }
    }

    private void removeUser(int userId) {
        if (userId < 0) {
            return;
        }
        synchronized (mLock) {
            AppWatchStore found = null;
            for (AppWatchStore store : mStores) {
                if (store.userId() == userId) {
                    found = store;
                    break;
                }
            }
            if (found != null) {
                mStores.remove(found);
                found.delete();
            }
        }
    }

    private AppWatchStore storeFor(int userId) {
        synchronized (mLock) {
            for (AppWatchStore store : mStores) {
                if (store.userId() == userId) {
                    return store;
                }
            }
            final AppWatchStore store = AppWatchStore.open(getContext(), userId);
            if (store != null) {
                mStores.add(store);
            }
            return store;
        }
    }

    private static void enforceReader() {
        final int appId = UserHandle.getAppId(Binder.getCallingUid());
        if (appId != Process.SYSTEM_UID && appId != Process.SHELL_UID) {
            throw new SecurityException("App Watch is readable by the system only");
        }
    }

    private void dumpState(PrintWriter pw, String[] args) {
        pw.println("AppWatch");
        pw.println("  scan version: " + SCAN_VERSION);
        pw.println("  tracker table: " + (mTrackerDb == null
                ? "unavailable" : mTrackerDb.version()));
        synchronized (mLock) {
            pw.println("  users: " + mStores.size());
            for (AppWatchStore store : mStores) {
                pw.println("  user " + store.userId() + ": snapshots=" + store.snapshotCount()
                        + " changes=" + store.eventCount());
            }
        }
        if (args == null) {
            return;
        }
        for (int i = 0; i < args.length; i++) {
            if ("--changes".equals(args[i]) && i + 1 < args.length) {
                final String packageName = args[i + 1];
                synchronized (mLock) {
                    for (AppWatchStore store : mStores) {
                        pw.println("  changes for " + packageName + " user " + store.userId());
                        final List<AppWatchChange> events =
                                store.changes(packageName, DUMP_EVENT_LIMIT);
                        if (events.isEmpty()) {
                            pw.println("    none");
                        }
                        for (AppWatchChange event : events) {
                            pw.println("    " + event.kind
                                    + (event.detail == null ? "" : " " + event.detail)
                                    + (event.oldValue == null && event.newValue == null
                                            ? "" : " (" + event.oldValue + " -> "
                                                    + event.newValue + ")")
                                    + " @ " + event.time);
                        }
                    }
                }
                return;
            }
            if (!"--snapshots".equals(args[i]) || i + 1 >= args.length) {
                continue;
            }
            final String packageName = args[i + 1];
            synchronized (mLock) {
                for (AppWatchStore store : mStores) {
                    pw.println("  " + packageName + " user " + store.userId() + ": "
                            + store.snapshotCount(packageName) + " snapshots");
                    for (AppWatchSnapshot snapshot : store.snapshots(packageName)) {
                        pw.println("    version=" + snapshot.versionCode
                                + " updated=" + snapshot.lastUpdateTime
                                + " installer=" + snapshot.installer
                                + " signer=" + AppWatchStore.shortDigest(snapshot.signers)
                                + " cert=" + snapshot.certStatus
                                + " permissions=" + snapshot.grantedCount + "/"
                                + snapshot.permissionCount
                                + " components=" + snapshot.componentCount
                                + " trackers=" + snapshot.trackerCount
                                + " collected=" + snapshot.collectedAt);
                    }
                }
            }
            return;
        }
    }
}
