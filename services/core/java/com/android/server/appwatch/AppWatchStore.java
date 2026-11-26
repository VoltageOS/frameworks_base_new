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

import android.content.ContentValues;
import android.content.Context;
import android.database.Cursor;
import android.database.sqlite.SQLiteDatabase;
import android.app.appwatch.AppWatchChange;
import android.app.appwatch.AppWatchComponent;
import android.app.appwatch.AppWatchSnapshot;
import android.os.Environment;
import android.util.Slog;

import java.io.File;
import java.util.ArrayList;
import java.util.List;

/** Device encrypted app snapshots for App Watch. */
final class AppWatchStore {
    private static final String TAG = "AppWatchStore";
    private static final String DB_NAME = "store.db";
    private static final String FORMAT = "1";
    static final int MAX_SNAPSHOTS_PER_APP = 10;

    private final int mUserId;
    private final File mFile;
    private volatile SQLiteDatabase mDb;

    private AppWatchStore(int userId, File file) {
        mUserId = userId;
        mFile = file;
    }

    static AppWatchStore open(Context context, int userId) {
        final File dir = new File(Environment.getUserSystemDirectory(userId), "appwatch");
        final AppWatchStore store = new AppWatchStore(userId, new File(dir, DB_NAME));
        if (!store.open()) {
            return null;
        }
        return store;
    }

    int userId() {
        return mUserId;
    }

    /** Runs the body as one transaction. The store lock is held for the whole body, so a reader
     * on another thread waits instead of taking the connection the writer needs. */
    synchronized void inTransaction(Runnable body) {
        if (mDb == null) {
            body.run();
            return;
        }
        mDb.beginTransaction();
        try {
            body.run();
            mDb.setTransactionSuccessful();
        } finally {
            if (mDb != null && mDb.inTransaction()) {
                mDb.endTransaction();
            }
        }
    }

    private synchronized boolean open() {
        try {
            if (!mFile.getParentFile().exists() && !mFile.getParentFile().mkdirs()) {
                Slog.w(TAG, "cannot create " + mFile.getParentFile());
                return false;
            }
            mDb = SQLiteDatabase.openOrCreateDatabase(mFile, null);
            createSchema();
            return true;
        } catch (RuntimeException e) {
            Slog.w(TAG, "cannot open " + mFile, e);
            close();
            return false;
        }
    }

    private void createSchema() {
        mDb.execSQL("CREATE TABLE IF NOT EXISTS meta(key TEXT PRIMARY KEY, value TEXT NOT NULL)");
        final Cursor cursor = mDb.rawQuery(
                "SELECT value FROM meta WHERE key = 'format'", null);
        try {
            if (cursor.moveToFirst()) {
                final String format = cursor.getString(0);
                if (!FORMAT.equals(format)) {
                    Slog.w(TAG, "format " + format + " is not " + FORMAT + ", rebuilding");
                    mDb.execSQL("DROP TABLE IF EXISTS change_event");
                    mDb.execSQL("DROP TABLE IF EXISTS tracker_snapshot");
                    mDb.execSQL("DROP TABLE IF EXISTS component_snapshot");
                    mDb.execSQL("DROP TABLE IF EXISTS permission_snapshot");
                    mDb.execSQL("DROP TABLE IF EXISTS snapshot");
                    mDb.execSQL("DROP TABLE IF EXISTS meta");
                } else {
                    return;
                }
            }
        } finally {
            cursor.close();
        }
        mDb.execSQL("CREATE TABLE IF NOT EXISTS snapshot("
                + "id INTEGER PRIMARY KEY AUTOINCREMENT,"
                + "package TEXT NOT NULL,"
                + "user_id INTEGER NOT NULL,"
                + "version_code INTEGER NOT NULL,"
                + "long_version_code INTEGER NOT NULL,"
                + "last_update_time INTEGER NOT NULL,"
                + "first_install_time INTEGER NOT NULL,"
                + "installer TEXT,"
                + "signing_digest TEXT,"
                + "cert_status TEXT,"
                + "flags INTEGER NOT NULL DEFAULT 0,"
                + "collected_at INTEGER NOT NULL,"
                + "scan_version INTEGER NOT NULL,"
                + "UNIQUE(package, user_id, long_version_code, last_update_time))");
        mDb.execSQL("CREATE INDEX IF NOT EXISTS snapshot_package"
                + " ON snapshot(package, user_id, collected_at)");
        mDb.execSQL("CREATE TABLE IF NOT EXISTS permission_snapshot("
                + "snapshot_id INTEGER NOT NULL,"
                + "name TEXT NOT NULL,"
                + "granted INTEGER NOT NULL,"
                + "flags INTEGER NOT NULL DEFAULT 0)");
        mDb.execSQL("CREATE TABLE IF NOT EXISTS component_snapshot("
                + "snapshot_id INTEGER NOT NULL,"
                + "kind TEXT NOT NULL,"
                + "name TEXT NOT NULL,"
                + "exported INTEGER NOT NULL,"
                + "permission TEXT,"
                + "intent_actions TEXT)");
        mDb.execSQL("CREATE TABLE IF NOT EXISTS tracker_snapshot("
                + "snapshot_id INTEGER NOT NULL,"
                + "tracker_id INTEGER NOT NULL,"
                + "marker TEXT,"
                + "source TEXT)");
        mDb.execSQL("CREATE TABLE IF NOT EXISTS change_event("
                + "id INTEGER PRIMARY KEY AUTOINCREMENT,"
                + "package TEXT NOT NULL,"
                + "user_id INTEGER NOT NULL,"
                + "kind TEXT NOT NULL,"
                + "detail TEXT,"
                + "old_value TEXT,"
                + "new_value TEXT,"
                + "at INTEGER NOT NULL)");
        mDb.execSQL("CREATE INDEX IF NOT EXISTS change_event_package"
                + " ON change_event(package, user_id, at)");
        final ContentValues meta = new ContentValues();
        meta.put("key", "format");
        meta.put("value", FORMAT);
        mDb.insertWithOnConflict("meta", null, meta, SQLiteDatabase.CONFLICT_REPLACE);
    }

    synchronized boolean hasSnapshot(String packageName, long versionCode, long lastUpdateTime) {
        final Cursor cursor = mDb.rawQuery(
                "SELECT 1 FROM snapshot WHERE package = ? AND user_id = ? AND long_version_code = ?"
                        + " AND last_update_time = ?",
                new String[] {packageName, Integer.toString(mUserId),
                        Long.toString(versionCode), Long.toString(lastUpdateTime)});
        try {
            return cursor.moveToFirst();
        } finally {
            cursor.close();
        }
    }

    synchronized long insertSnapshot(Snapshot snapshot) {
        final ContentValues values = new ContentValues();
        values.put("package", snapshot.packageName);
        values.put("user_id", mUserId);
        values.put("version_code", snapshot.versionCode);
        values.put("long_version_code", snapshot.longVersionCode);
        values.put("last_update_time", snapshot.lastUpdateTime);
        values.put("first_install_time", snapshot.firstInstallTime);
        values.put("installer", snapshot.installer);
        values.put("signing_digest", snapshot.signingDigest);
        values.put("cert_status", snapshot.certStatus);
        values.put("flags", snapshot.flags);
        values.put("collected_at", snapshot.collectedAt);
        values.put("scan_version", snapshot.scanVersion);
        final long replaced = snapshotIdOf(snapshot.packageName, snapshot.longVersionCode,
                snapshot.lastUpdateTime);
        final long id = mDb.insertWithOnConflict("snapshot", null, values,
                SQLiteDatabase.CONFLICT_REPLACE);
        if (replaced > 0 && replaced != id) {
            deleteSnapshotChildren(replaced);
        }
        return id;
    }

    private long snapshotIdOf(String packageName, long versionCode, long lastUpdateTime) {
        final Cursor cursor = mDb.rawQuery(
                "SELECT id FROM snapshot WHERE package = ? AND user_id = ? AND long_version_code = ?"
                        + " AND last_update_time = ?",
                new String[] {packageName, Integer.toString(mUserId),
                        Long.toString(versionCode), Long.toString(lastUpdateTime)});
        try {
            return cursor.moveToFirst() ? cursor.getLong(0) : -1;
        } finally {
            cursor.close();
        }
    }

    private void deleteSnapshotChildren(long snapshotId) {
        final String[] args = new String[] {Long.toString(snapshotId)};
        mDb.delete("permission_snapshot", "snapshot_id = ?", args);
        mDb.delete("component_snapshot", "snapshot_id = ?", args);
        mDb.delete("tracker_snapshot", "snapshot_id = ?", args);
    }

    synchronized void insertPermission(long snapshotId, String name, boolean granted) {
        final ContentValues values = new ContentValues();
        values.put("snapshot_id", snapshotId);
        values.put("name", name);
        values.put("granted", granted ? 1 : 0);
        mDb.insert("permission_snapshot", null, values);
    }

    synchronized void insertComponent(long snapshotId, String kind, String name, boolean exported,
            String permission, String intentActions) {
        final ContentValues values = new ContentValues();
        values.put("snapshot_id", snapshotId);
        values.put("kind", kind);
        values.put("name", name);
        values.put("exported", exported ? 1 : 0);
        values.put("permission", permission);
        values.put("intent_actions", intentActions);
        mDb.insert("component_snapshot", null, values);
    }

    synchronized void insertTracker(long snapshotId, int trackerId, String marker, String source) {
        final ContentValues values = new ContentValues();
        values.put("snapshot_id", snapshotId);
        values.put("tracker_id", trackerId);
        values.put("marker", marker);
        values.put("source", source);
        mDb.insert("tracker_snapshot", null, values);
    }

    synchronized void prune(String packageName) {
        final List<Long> keep = new ArrayList<>();
        final Cursor cursor = mDb.rawQuery(
                "SELECT id FROM snapshot WHERE package = ? AND user_id = ?"
                        + " ORDER BY collected_at DESC LIMIT " + MAX_SNAPSHOTS_PER_APP,
                new String[] {packageName, Integer.toString(mUserId)});
        try {
            while (cursor.moveToNext()) {
                keep.add(cursor.getLong(0));
            }
        } finally {
            cursor.close();
        }
        if (keep.size() < MAX_SNAPSHOTS_PER_APP) {
            return;
        }
        final StringBuilder ids = new StringBuilder();
        for (int i = 0; i < keep.size(); i++) {
            if (i > 0) {
                ids.append(',');
            }
            ids.append(keep.get(i));
        }
        final String where = "snapshot_id NOT IN (" + ids + ") AND snapshot_id IN"
                + " (SELECT id FROM snapshot WHERE package = ? AND user_id = ?)";
        final String[] args = new String[] {packageName, Integer.toString(mUserId)};
        mDb.delete("permission_snapshot", where, args);
        mDb.delete("component_snapshot", where, args);
        mDb.delete("tracker_snapshot", where, args);
        mDb.delete("snapshot", "package = ? AND user_id = ? AND id NOT IN (" + ids + ")",
                new String[] {packageName, Integer.toString(mUserId)});
    }

    synchronized void removePackage(String packageName) {
        final String[] args = new String[] {packageName, Integer.toString(mUserId)};
        final String ids = "(SELECT id FROM snapshot WHERE package = ? AND user_id = ?)";
        mDb.delete("permission_snapshot", "snapshot_id IN " + ids, args);
        mDb.delete("component_snapshot", "snapshot_id IN " + ids, args);
        mDb.delete("tracker_snapshot", "snapshot_id IN " + ids, args);
        mDb.delete("snapshot", "package = ? AND user_id = ?", args);
        mDb.delete("change_event", "package = ? AND user_id = ?", args);
    }

    synchronized List<String> packages() {
        final List<String> out = new ArrayList<>();
        final Cursor cursor = mDb.rawQuery(
                "SELECT DISTINCT package FROM snapshot WHERE user_id = ? ORDER BY package",
                new String[] {Integer.toString(mUserId)});
        try {
            while (cursor.moveToNext()) {
                out.add(cursor.getString(0));
            }
        } finally {
            cursor.close();
        }
        return out;
    }

    synchronized void setGranted(long snapshotId, String permission, boolean granted) {
        final ContentValues values = new ContentValues();
        values.put("granted", granted ? 1 : 0);
        mDb.update("permission_snapshot", values, "snapshot_id = ? AND name = ?",
                new String[] {Long.toString(snapshotId), permission});
    }

    synchronized long latestSnapshotId(String packageName) {
        final Cursor cursor = mDb.rawQuery(
                "SELECT id FROM snapshot WHERE package = ? AND user_id = ?"
                        + " ORDER BY collected_at DESC LIMIT 1",
                new String[] {packageName, Integer.toString(mUserId)});
        try {
            return cursor.moveToFirst() ? cursor.getLong(0) : -1;
        } finally {
            cursor.close();
        }
    }

    synchronized AppWatchDiffer.State stateOf(long snapshotId) {
        final AppWatchDiffer.State state = new AppWatchDiffer.State();
        final Cursor snapshot = mDb.rawQuery(
                "SELECT long_version_code, installer, signing_digest FROM snapshot WHERE id = ?",
                new String[] {Long.toString(snapshotId)});
        try {
            if (snapshot.moveToFirst()) {
                state.versionCode = snapshot.getLong(0);
                state.installer = snapshot.getString(1);
                final String signers = snapshot.getString(2);
                if (signers != null && !signers.isEmpty()) {
                    for (String signer : signers.split(",")) {
                        if (!signer.isEmpty()) {
                            state.signers.add(signer);
                        }
                    }
                }
            }
        } finally {
            snapshot.close();
        }
        final String id = Long.toString(snapshotId);
        final Cursor permissions = mDb.rawQuery(
                "SELECT name, granted FROM permission_snapshot WHERE snapshot_id = ?",
                new String[] {id});
        try {
            while (permissions.moveToNext()) {
                state.permissions.put(permissions.getString(0), permissions.getInt(1) != 0);
            }
        } finally {
            permissions.close();
        }
        final Cursor components = mDb.rawQuery(
                "SELECT kind, name, exported, permission FROM component_snapshot"
                        + " WHERE snapshot_id = ?",
                new String[] {id});
        try {
            while (components.moveToNext()) {
                final String kind = components.getString(0);
                final String name = components.getString(1);
                state.components.put(kind + "\u0000" + name, new AppWatchDiffer.Component(
                        kind, name, components.getInt(2) != 0, components.getString(3)));
            }
        } finally {
            components.close();
        }
        final Cursor trackers = mDb.rawQuery(
                "SELECT tracker_id, marker FROM tracker_snapshot WHERE snapshot_id = ?",
                new String[] {id});
        try {
            while (trackers.moveToNext()) {
                state.trackers.put(trackers.getInt(0), trackers.getString(1));
            }
        } finally {
            trackers.close();
        }
        return state;
    }

    synchronized List<AppWatchComponent> components(long snapshotId) {
        final List<AppWatchComponent> out = new ArrayList<>();
        final Cursor cursor = mDb.rawQuery(
                "SELECT kind, name, exported, permission FROM component_snapshot"
                        + " WHERE snapshot_id = ? ORDER BY kind, name",
                new String[] {Long.toString(snapshotId)});
        try {
            while (cursor.moveToNext()) {
                out.add(new AppWatchComponent(cursor.getString(0), cursor.getString(1),
                        cursor.getInt(2) != 0, cursor.getString(3)));
            }
        } finally {
            cursor.close();
        }
        return out;
    }

    synchronized void insertEvent(String packageName, AppWatchDiffer.Change change) {
        final ContentValues values = new ContentValues();
        values.put("package", packageName);
        values.put("user_id", mUserId);
        values.put("kind", change.kind);
        values.put("detail", change.detail);
        values.put("old_value", change.oldValue);
        values.put("new_value", change.newValue);
        values.put("at", System.currentTimeMillis());
        mDb.insert("change_event", null, values);
    }

    synchronized void pruneEvents(long keepMillis) {
        mDb.delete("change_event", "user_id = ? AND at < ?",
                new String[] {Integer.toString(mUserId),
                        Long.toString(System.currentTimeMillis() - keepMillis)});
    }

    synchronized int eventCount() {
        final Cursor cursor = mDb.rawQuery(
                "SELECT COUNT(*) FROM change_event WHERE user_id = ?",
                new String[] {Integer.toString(mUserId)});
        try {
            return cursor.moveToFirst() ? cursor.getInt(0) : 0;
        } finally {
            cursor.close();
        }
    }

    synchronized List<AppWatchChange> changes(String packageName, int limit) {
        final List<AppWatchChange> out = new ArrayList<>();
        final Cursor cursor = mDb.rawQuery(
                "SELECT kind, detail, old_value, new_value, at FROM change_event"
                        + " WHERE package = ? AND user_id = ? ORDER BY at DESC, id DESC LIMIT "
                        + limit,
                new String[] {packageName, Integer.toString(mUserId)});
        try {
            while (cursor.moveToNext()) {
                out.add(new AppWatchChange(cursor.getString(0), packageName,
                        cursor.getString(1), cursor.getString(2), cursor.getString(3),
                        cursor.getLong(4)));
            }
        } finally {
            cursor.close();
        }
        return out;
    }

    synchronized List<String> changedPackages(int days) {
        final List<String> out = new ArrayList<>();
        final Cursor cursor = mDb.rawQuery(
                "SELECT DISTINCT package FROM change_event WHERE user_id = ? AND at >= ?"
                        + " ORDER BY package",
                new String[] {Integer.toString(mUserId),
                        Long.toString(System.currentTimeMillis() - days * 24L * 60 * 60 * 1000)});
        try {
            while (cursor.moveToNext()) {
                out.add(cursor.getString(0));
            }
        } finally {
            cursor.close();
        }
        return out;
    }

    synchronized int snapshotCount() {
        final Cursor cursor = mDb.rawQuery("SELECT COUNT(*) FROM snapshot WHERE user_id = ?",
                new String[] {Integer.toString(mUserId)});
        try {
            return cursor.moveToFirst() ? cursor.getInt(0) : 0;
        } finally {
            cursor.close();
        }
    }

    synchronized int snapshotCount(String packageName) {
        final Cursor cursor = mDb.rawQuery(
                "SELECT COUNT(*) FROM snapshot WHERE package = ? AND user_id = ?",
                new String[] {packageName, Integer.toString(mUserId)});
        try {
            return cursor.moveToFirst() ? cursor.getInt(0) : 0;
        } finally {
            cursor.close();
        }
    }

    synchronized List<AppWatchSnapshot> snapshots(String packageName) {
        final List<AppWatchSnapshot> out = new ArrayList<>();
        final Cursor cursor = mDb.rawQuery(
                "SELECT long_version_code, last_update_time, first_install_time, installer,"
                        + " signing_digest, cert_status, collected_at,"
                        + " (SELECT COUNT(*) FROM permission_snapshot WHERE snapshot_id = snapshot.id),"
                        + " (SELECT COUNT(*) FROM permission_snapshot WHERE snapshot_id = snapshot.id"
                        + " AND granted != 0),"
                        + " (SELECT COUNT(*) FROM component_snapshot WHERE snapshot_id = snapshot.id),"
                        + " (SELECT COUNT(*) FROM tracker_snapshot WHERE snapshot_id = snapshot.id)"
                        + " FROM snapshot WHERE package = ? AND user_id = ?"
                        + " ORDER BY collected_at DESC",
                new String[] {packageName, Integer.toString(mUserId)});
        try {
            while (cursor.moveToNext()) {
                out.add(new AppWatchSnapshot(cursor.getLong(0), cursor.getLong(1),
                        cursor.getLong(2), cursor.getString(3), cursor.getString(4),
                        cursor.getString(5), cursor.getLong(6), cursor.getInt(7),
                        cursor.getInt(8), cursor.getInt(9), cursor.getInt(10)));
            }
        } finally {
            cursor.close();
        }
        return out;
    }

    static String shortDigest(String digest) {
        if (digest == null || digest.length() < 16) {
            return digest;
        }
        return digest.substring(0, 16);
    }

    void close() {
        if (mDb != null) {
            try {
                mDb.close();
            } catch (RuntimeException e) {
                Slog.w(TAG, "cannot close " + mFile, e);
            }
            mDb = null;
        }
    }

    synchronized void delete() {
        close();
        if (mFile.exists() && !mFile.delete()) {
            Slog.w(TAG, "cannot delete " + mFile);
        }
    }

    static final class Snapshot {
        String packageName;
        long versionCode;
        long longVersionCode;
        long lastUpdateTime;
        long firstInstallTime;
        String installer;
        String signingDigest;
        String certStatus;
        int flags;
        long collectedAt;
        long scanVersion;
    }
}
