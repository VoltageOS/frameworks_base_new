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

import android.app.trackershield.TrackerAppTotal;
import android.app.trackershield.TrackerDayTotal;
import android.app.trackershield.TrackerPermissionUse;
import android.app.trackershield.TrackerTotals;
import android.content.ContentValues;
import android.database.Cursor;
import android.database.sqlite.SQLiteDatabase;
import android.os.Environment;
import android.util.Slog;

import java.io.File;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Set;

/** Observed and blocked tracker endpoints, per user, in credential-encrypted storage. */
public final class TrackerShieldHistoryStore {
    private static final String TAG = "TrackerShieldHistory";
    private static final String DIR = "tracker-shield";
    private static final String FILE = "store.db";
    private static final int DAYS = 14;
    private static final int DAYS_MASK_LIMIT = (1 << DAYS) - 1;
    private static final int DAILY_KEEP_DAYS = 90;
    private static final int SCHEMA_VERSION = 2;
    private static final long DAY_MILLIS = 24L * 60L * 60L * 1000L;
    private static final long DEBUG_KEEP_MILLIS = 24L * 60L * 60L * 1000L;

    public static final class Event {
        public String uidKey;
        public String hostname;
        public String trackerId;
        public int netId;
        public long time;
        public int day;
    }

    public static final class Blocked {
        public String hostname;
        public int count;
        public long lastBlocked;
    }

    public static final class BlockedTotal {
        public String uidKey;
        public String trackerId;
        public int day;
        public int count;
    }

    public static final class Observed {
        public String hostname;
        public String trackerId;
        public int queries;
        public int daysMask;
        public long firstSeen;
        public long lastSeen;
    }

    private final int mUserId;
    private final File mFile;
    private volatile SQLiteDatabase mDb;

    public TrackerShieldHistoryStore(int userId) {
        mUserId = userId;
        mFile = new File(new File(Environment.getDataSystemCeDirectory(userId), DIR), FILE);
    }

    public synchronized boolean open() {
        if (mDb != null) {
            return true;
        }
        final File dir = mFile.getParentFile();
        if (dir == null || (!dir.exists() && !dir.mkdirs())) {
            Slog.w(TAG, "no directory for " + mFile);
            return false;
        }
        try {
            mDb = SQLiteDatabase.openOrCreateDatabase(mFile, null);
            mDb.enableWriteAheadLogging();
            createTables();
        } catch (RuntimeException e) {
            Slog.w(TAG, "cannot open " + mFile, e);
            close();
            return false;
        }
        return true;
    }

    public synchronized void close() {
        if (mDb != null) {
            try {
                mDb.close();
            } catch (RuntimeException e) {
                Slog.w(TAG, "cannot close " + mFile, e);
            }
            mDb = null;
        }
    }

    private void createTables() {
        mDb.execSQL("CREATE TABLE IF NOT EXISTS static_finding ("
                + "pkg TEXT NOT NULL, version_code INTEGER NOT NULL,"
                + " last_update_time INTEGER NOT NULL, tracker_id TEXT NOT NULL,"
                + " signature_id TEXT NOT NULL, db_version TEXT NOT NULL,"
                + " PRIMARY KEY (pkg, version_code, last_update_time, tracker_id, signature_id))");
        mDb.execSQL("CREATE TABLE IF NOT EXISTS observed_endpoint ("
                + "user_id INTEGER NOT NULL, uid_key TEXT NOT NULL, hostname TEXT NOT NULL,"
                + " tracker_id TEXT NOT NULL, queries INTEGER NOT NULL DEFAULT 0,"
                + " mask_day INTEGER NOT NULL DEFAULT 0, days_mask INTEGER NOT NULL DEFAULT 0,"
                + " first_seen INTEGER NOT NULL, last_seen INTEGER NOT NULL, last_netid INTEGER,"
                + " PRIMARY KEY (user_id, uid_key, hostname))");
        mDb.execSQL("CREATE TABLE IF NOT EXISTS daily_total ("
                + "user_id INTEGER NOT NULL, uid_key TEXT NOT NULL, tracker_id TEXT NOT NULL,"
                + " day INTEGER NOT NULL, queries INTEGER NOT NULL DEFAULT 0,"
                + " blocked INTEGER NOT NULL DEFAULT 0,"
                + " PRIMARY KEY (user_id, uid_key, tracker_id, day))");
        mDb.execSQL("CREATE TABLE IF NOT EXISTS blocked_endpoint ("
                + "user_id INTEGER NOT NULL, uid_key TEXT NOT NULL, hostname TEXT NOT NULL,"
                + " blocked INTEGER NOT NULL DEFAULT 0, last_blocked INTEGER NOT NULL,"
                + " PRIMARY KEY (user_id, uid_key, hostname))");
        mDb.execSQL("CREATE TABLE IF NOT EXISTS op_usage ("
                + "user_id INTEGER NOT NULL, pkg TEXT NOT NULL, op TEXT NOT NULL,"
                + " day INTEGER NOT NULL, count INTEGER NOT NULL DEFAULT 0,"
                + " last_access INTEGER NOT NULL DEFAULT 0,"
                + " PRIMARY KEY (user_id, pkg, op, day))");
        mDb.execSQL("CREATE TABLE IF NOT EXISTS debug_endpoint ("
                + "user_id INTEGER NOT NULL, uid_key TEXT NOT NULL, hostname TEXT NOT NULL,"
                + " queries INTEGER NOT NULL DEFAULT 0, last_seen INTEGER NOT NULL,"
                + " PRIMARY KEY (user_id, uid_key, hostname))");
        migrate();
    }

    private void migrate() {
        if (!hasColumn("daily_total", "blocked")) {
            try {
                mDb.execSQL("ALTER TABLE daily_total ADD COLUMN blocked INTEGER NOT NULL"
                        + " DEFAULT 0");
            } catch (RuntimeException e) {
                Slog.w(TAG, "daily_total needs a rebuild, keeping the other tables", e);
                mDb.execSQL("DROP TABLE IF EXISTS daily_total");
                mDb.execSQL("CREATE TABLE daily_total ("
                        + "user_id INTEGER NOT NULL, uid_key TEXT NOT NULL,"
                        + " tracker_id TEXT NOT NULL, day INTEGER NOT NULL,"
                        + " queries INTEGER NOT NULL DEFAULT 0,"
                        + " blocked INTEGER NOT NULL DEFAULT 0,"
                        + " PRIMARY KEY (user_id, uid_key, tracker_id, day))");
            }
        }
        mDb.execSQL("PRAGMA user_version = " + SCHEMA_VERSION);
    }

    private boolean hasColumn(String table, String column) {
        try (Cursor cursor = mDb.rawQuery("PRAGMA table_info(" + table + ")", null)) {
            while (cursor.moveToNext()) {
                if (column.equals(cursor.getString(1))) {
                    return true;
                }
            }
        }
        return false;
    }

    public static int shiftDaysMask(int daysMask, int maskDay, int nowDay) {
        final int delta = nowDay - maskDay;
        if (delta <= 0) {
            return daysMask & DAYS_MASK_LIMIT;
        }
        if (delta >= DAYS) {
            return 0;
        }
        return (daysMask << delta) & DAYS_MASK_LIMIT;
    }

    public synchronized void recordObserved(List<Event> events) {
        if (mDb == null || events.isEmpty()) {
            return;
        }
        mDb.beginTransaction();
        try {
            for (Event event : events) {
                final Cursor cursor = mDb.rawQuery(
                        "SELECT queries, mask_day, days_mask, first_seen FROM observed_endpoint"
                                + " WHERE user_id = ? AND uid_key = ? AND hostname = ?",
                        new String[] {Integer.toString(mUserId), event.uidKey, event.hostname});
                final int queries;
                final int mask;
                final long firstSeen;
                try {
                    if (cursor.moveToFirst()) {
                        queries = cursor.getInt(0);
                        mask = shiftDaysMask(cursor.getInt(2), cursor.getInt(1), event.day) | 1;
                        firstSeen = cursor.getLong(3);
                    } else {
                        queries = 0;
                        mask = 1;
                        firstSeen = event.time;
                    }
                } finally {
                    cursor.close();
                }
                final ContentValues values = new ContentValues();
                values.put("user_id", mUserId);
                values.put("uid_key", event.uidKey);
                values.put("hostname", event.hostname);
                values.put("tracker_id", event.trackerId);
                values.put("queries", queries + 1);
                values.put("mask_day", event.day);
                values.put("days_mask", mask);
                values.put("first_seen", firstSeen);
                values.put("last_seen", event.time);
                if (event.netId != 0) {
                    values.put("last_netid", event.netId);
                }
                mDb.insertWithOnConflict("observed_endpoint", null, values,
                        SQLiteDatabase.CONFLICT_REPLACE);
            }
            mDb.setTransactionSuccessful();
        } finally {
            mDb.endTransaction();
        }
    }

    public synchronized void recordBlocked(List<Event> events) {
        if (mDb == null || events.isEmpty()) {
            return;
        }
        mDb.beginTransaction();
        try {
            for (Event event : events) {
                mDb.execSQL("INSERT INTO blocked_endpoint(user_id, uid_key, hostname, blocked,"
                                + " last_blocked) VALUES(?, ?, ?, 1, ?)"
                                + " ON CONFLICT(user_id, uid_key, hostname) DO UPDATE SET"
                                + " blocked = blocked + 1, last_blocked = ?",
                        new Object[] {mUserId, event.uidKey, event.hostname, event.time,
                                event.time});
            }
            mDb.setTransactionSuccessful();
        } finally {
            mDb.endTransaction();
        }
    }

    public synchronized void recordDebug(List<Event> events) {
        if (mDb == null || events.isEmpty()) {
            return;
        }
        mDb.beginTransaction();
        try {
            for (Event event : events) {
                mDb.execSQL("INSERT INTO debug_endpoint(user_id, uid_key, hostname, queries,"
                                + " last_seen) VALUES(?, ?, ?, 1, ?)"
                                + " ON CONFLICT(user_id, uid_key, hostname) DO UPDATE SET"
                                + " queries = queries + 1, last_seen = ?",
                        new Object[] {mUserId, event.uidKey, event.hostname, event.time,
                                event.time});
            }
            mDb.setTransactionSuccessful();
        } finally {
            mDb.endTransaction();
        }
    }

    public synchronized void recordBlockedTotals(List<BlockedTotal> totals) {
        if (mDb == null || totals.isEmpty()) {
            return;
        }
        mDb.beginTransaction();
        try {
            for (BlockedTotal total : totals) {
                mDb.execSQL("INSERT INTO daily_total(user_id, uid_key, tracker_id, day, blocked)"
                                + " VALUES(?, ?, ?, ?, ?)"
                                + " ON CONFLICT(user_id, uid_key, tracker_id, day) DO UPDATE SET"
                                + " blocked = blocked + ?",
                        new Object[] {mUserId, total.uidKey, total.trackerId, total.day,
                                total.count, total.count});
            }
            mDb.setTransactionSuccessful();
        } finally {
            mDb.endTransaction();
        }
    }

    public synchronized void recordDailyTotals(List<Event> events) {
        if (mDb == null || events.isEmpty()) {
            return;
        }
        mDb.beginTransaction();
        try {
            for (Event event : events) {
                mDb.execSQL("INSERT INTO daily_total(user_id, uid_key, tracker_id, day, queries)"
                                + " VALUES(?, ?, ?, ?, 1)"
                                + " ON CONFLICT(user_id, uid_key, tracker_id, day) DO UPDATE SET"
                                + " queries = queries + 1",
                        new Object[] {mUserId, event.uidKey, event.trackerId, event.day});
            }
            mDb.setTransactionSuccessful();
        } finally {
            mDb.endTransaction();
        }
    }

    public synchronized void seedDailyTotal(String uidKey, String trackerId, int day, int observed,
            int blocked) {
        if (mDb == null) {
            return;
        }
        mDb.execSQL("INSERT INTO daily_total(user_id, uid_key, tracker_id, day, queries, blocked)"
                        + " VALUES(?, ?, ?, ?, ?, ?)"
                        + " ON CONFLICT(user_id, uid_key, tracker_id, day) DO UPDATE SET"
                        + " queries = excluded.queries, blocked = excluded.blocked",
                new Object[] {mUserId, uidKey, trackerId, day, observed, blocked});
    }

    public synchronized void recordOpUsage(int userId, String pkg, String op, long day, int count,
            long lastAccess) {
        if (mDb == null) {
            return;
        }
        final ContentValues values = new ContentValues();
        values.put("user_id", userId);
        values.put("pkg", pkg);
        values.put("op", op);
        values.put("day", day);
        values.put("count", count);
        values.put("last_access", lastAccess);
        mDb.insertWithOnConflict("op_usage", null, values, SQLiteDatabase.CONFLICT_REPLACE);
    }

    public synchronized void pruneOpUsage(int userId, long beforeDay) {
        if (mDb == null) {
            return;
        }
        mDb.delete("op_usage", "user_id = ? AND day < ?",
                new String[] {Integer.toString(userId), Long.toString(beforeDay)});
    }

    public synchronized List<TrackerPermissionUse> opUsage(int userId, Set<String> ops,
            long sinceDay) {
        final List<TrackerPermissionUse> rows = new ArrayList<>();
        if (mDb == null || ops.isEmpty()) {
            return rows;
        }
        final StringBuilder placeholders = new StringBuilder();
        final String[] args = new String[ops.size() + 2];
        args[0] = Integer.toString(userId);
        args[1] = Long.toString(sinceDay);
        int index = 2;
        for (String op : ops) {
            placeholders.append(index == 2 ? "?" : ",?");
            args[index++] = op;
        }
        final Cursor cursor = mDb.rawQuery(
                "SELECT pkg, op, SUM(count), MAX(last_access) FROM op_usage"
                        + " WHERE user_id = ? AND day >= ? AND op IN (" + placeholders + ")"
                        + " GROUP BY pkg, op",
                args);
        try {
            while (cursor.moveToNext()) {
                rows.add(new TrackerPermissionUse(cursor.getString(0), cursor.getString(1),
                        cursor.getInt(2), cursor.getLong(3)));
            }
        } finally {
            cursor.close();
        }
        return rows;
    }

    /**
     * Keeps one row set per package: a new version replaces the previous version's findings
     * instead of piling up next to it.
     */
    public synchronized void recordStaticFinding(String pkg, long versionCode, long lastUpdateTime,
            String trackerId, String signatureId, String dbVersion) {
        if (mDb == null) {
            return;
        }
        mDb.delete("static_finding",
                "pkg = ? AND (version_code != ? OR last_update_time != ?)",
                new String[] {pkg, Long.toString(versionCode), Long.toString(lastUpdateTime)});
        final ContentValues values = new ContentValues();
        values.put("pkg", pkg);
        values.put("version_code", versionCode);
        values.put("last_update_time", lastUpdateTime);
        values.put("tracker_id", trackerId);
        values.put("signature_id", signatureId);
        values.put("db_version", dbVersion);
        mDb.insertWithOnConflict("static_finding", null, values,
                SQLiteDatabase.CONFLICT_REPLACE);
    }

    public synchronized List<Blocked> blockedFor(String uidKey, long since) {
        final List<Blocked> rows = new ArrayList<>();
        if (mDb == null) {
            return rows;
        }
        try (android.database.Cursor cursor = mDb.rawQuery(
                "SELECT hostname, blocked, last_blocked FROM blocked_endpoint"
                        + " WHERE user_id = ? AND uid_key = ? AND last_blocked >= ?"
                        + " ORDER BY blocked DESC",
                new String[] {Integer.toString(mUserId), uidKey, Long.toString(since)})) {
            while (cursor.moveToNext()) {
                final Blocked row = new Blocked();
                row.hostname = cursor.getString(0);
                row.count = cursor.getInt(1);
                row.lastBlocked = cursor.getLong(2);
                rows.add(row);
            }
        }
        return rows;
    }

    public synchronized int[] counts() {
        final int[] counts = new int[3];
        if (mDb == null) {
            return counts;
        }
        final String[] tables = {"observed_endpoint", "daily_total", "blocked_endpoint"};
        for (int i = 0; i < tables.length; i++) {
            try (Cursor cursor = mDb.rawQuery("SELECT COUNT(*) FROM " + tables[i]
                    + " WHERE user_id = ?", new String[] {Integer.toString(mUserId)})) {
                if (cursor.moveToFirst()) {
                    counts[i] = cursor.getInt(0);
                }
            }
        }
        return counts;
    }

    public synchronized TrackerTotals totals(long sinceDay) {
        final TrackerTotals totals = new TrackerTotals();
        if (mDb == null) {
            return totals;
        }
        try (Cursor cursor = mDb.rawQuery(
                "SELECT SUM(queries), SUM(blocked), COUNT(DISTINCT uid_key),"
                        + " COUNT(DISTINCT tracker_id) FROM daily_total"
                        + " WHERE user_id = ? AND day >= ?",
                new String[] {Integer.toString(mUserId), Long.toString(sinceDay)})) {
            if (cursor.moveToFirst()) {
                totals.observed = cursor.getInt(0);
                totals.blocked = cursor.getInt(1);
                totals.apps = cursor.getInt(2);
                totals.trackers = cursor.getInt(3);
            }
        }
        return totals;
    }

    public synchronized List<TrackerDayTotal> dailySeries(long sinceDay) {
        final List<TrackerDayTotal> rows = new ArrayList<>();
        if (mDb == null) {
            return rows;
        }
        try (Cursor cursor = mDb.rawQuery(
                "SELECT day, SUM(queries), SUM(blocked) FROM daily_total"
                        + " WHERE user_id = ? AND day >= ? GROUP BY day ORDER BY day",
                new String[] {Integer.toString(mUserId), Long.toString(sinceDay)})) {
            while (cursor.moveToNext()) {
                final TrackerDayTotal row = new TrackerDayTotal();
                row.day = cursor.getInt(0);
                row.observed = cursor.getInt(1);
                row.blocked = cursor.getInt(2);
                rows.add(row);
            }
        }
        return rows;
    }

    /**
     * Ranked by the number each row states, which is the lookup count: a row that shows
     * "2 lookups" must never sit above one that shows "6 lookups", whatever its blocked count.
     */
    public synchronized List<TrackerAppTotal> topApps(long sinceDay, int limit) {
        final List<TrackerAppTotal> rows = new ArrayList<>();
        if (mDb == null) {
            return rows;
        }
        try (Cursor cursor = mDb.rawQuery(
                "SELECT uid_key, SUM(queries), SUM(blocked), COUNT(DISTINCT tracker_id)"
                        + " FROM daily_total WHERE user_id = ? AND day >= ? GROUP BY uid_key"
                        + " ORDER BY SUM(queries) DESC, SUM(blocked) DESC, uid_key LIMIT ?",
                new String[] {Integer.toString(mUserId), Long.toString(sinceDay),
                        Integer.toString(limit)})) {
            while (cursor.moveToNext()) {
                final TrackerAppTotal row = new TrackerAppTotal();
                row.packageName = cursor.getString(0);
                row.observed = cursor.getInt(1);
                row.blocked = cursor.getInt(2);
                row.trackers = cursor.getInt(3);
                rows.add(row);
            }
        }
        return rows;
    }

    public synchronized List<Observed> observedFor(String uidKey, int nowDay) {
        final List<Observed> rows = new ArrayList<>();
        if (mDb == null) {
            return rows;
        }
        final Cursor cursor = mDb.rawQuery(
                "SELECT hostname, tracker_id, queries, mask_day, days_mask, first_seen, last_seen"
                        + " FROM observed_endpoint WHERE user_id = ? AND uid_key = ?"
                        + " ORDER BY last_seen DESC",
                new String[] {Integer.toString(mUserId), uidKey});
        try {
            while (cursor.moveToNext()) {
                final Observed row = new Observed();
                row.hostname = cursor.getString(0);
                row.trackerId = cursor.getString(1);
                row.queries = cursor.getInt(2);
                row.daysMask = shiftDaysMask(cursor.getInt(4), cursor.getInt(3), nowDay);
                row.firstSeen = cursor.getLong(5);
                row.lastSeen = cursor.getLong(6);
                if (row.daysMask != 0) {
                    rows.add(row);
                }
            }
        } finally {
            cursor.close();
        }
        return rows;
    }

    public synchronized List<String> uidKeysWithObserved(int limit) {
        final List<String> keys = new ArrayList<>();
        if (mDb == null) {
            return keys;
        }
        final Cursor cursor = mDb.rawQuery(
                "SELECT uid_key, MAX(last_seen) AS last FROM observed_endpoint WHERE user_id = ?"
                        + " GROUP BY uid_key ORDER BY last DESC LIMIT ?",
                new String[] {Integer.toString(mUserId), Integer.toString(limit)});
        try {
            while (cursor.moveToNext()) {
                keys.add(cursor.getString(0));
            }
        } finally {
            cursor.close();
        }
        return keys;
    }

    public synchronized void removeForUids(Collection<String> uidKeys) {
        if (mDb == null || uidKeys.isEmpty()) {
            return;
        }
        mDb.beginTransaction();
        try {
            for (String uidKey : uidKeys) {
                for (String table : new String[] {"observed_endpoint", "daily_total",
                        "blocked_endpoint", "debug_endpoint"}) {
                    mDb.delete(table, "user_id = ? AND uid_key = ?",
                            new String[] {Integer.toString(mUserId), uidKey});
                }
            }
            mDb.setTransactionSuccessful();
        } finally {
            mDb.endTransaction();
        }
    }

    public synchronized void removeStaticFindings(String pkg) {
        if (mDb == null) {
            return;
        }
        mDb.delete("static_finding", "pkg = ?", new String[] {pkg});
    }

    public synchronized void removeOpUsage(String pkg) {
        if (mDb == null) {
            return;
        }
        mDb.delete("op_usage", "pkg = ?", new String[] {pkg});
    }

    public synchronized void sweep(int retentionDays, int nowDay, long now) {
        if (mDb == null) {
            return;
        }
        final int keepDays = retentionDays > 0 ? retentionDays : DAYS;
        final int keepMaskDays = Math.min(keepDays, DAYS);
        final long keepMillis = keepDays * DAY_MILLIS;
        final long keepDebugMillis = Math.min(DEBUG_KEEP_MILLIS, keepMillis);
        mDb.beginTransaction();
        try {
            final Cursor cursor = mDb.rawQuery(
                    "SELECT rowid, mask_day, days_mask FROM observed_endpoint WHERE user_id = ?",
                    new String[] {Integer.toString(mUserId)});
            final List<Long> stale = new ArrayList<>();
            try {
                while (cursor.moveToNext()) {
                    final int mask = shiftDaysMask(cursor.getInt(2), cursor.getInt(1), nowDay);
                    if ((mask & ((1 << keepMaskDays) - 1)) == 0) {
                        stale.add(cursor.getLong(0));
                    }
                }
            } finally {
                cursor.close();
            }
            for (long rowid : stale) {
                mDb.delete("observed_endpoint", "rowid = ?", new String[] {Long.toString(rowid)});
            }
            mDb.delete("blocked_endpoint", "user_id = ? AND last_blocked < ?",
                    new String[] {Integer.toString(mUserId),
                            Long.toString(now - keepMillis)});
            mDb.delete("daily_total", "user_id = ? AND day < ?",
                    new String[] {Integer.toString(mUserId),
                            Integer.toString(nowDay - DAILY_KEEP_DAYS)});
            mDb.delete("debug_endpoint", "user_id = ? AND last_seen < ?",
                    new String[] {Integer.toString(mUserId),
                            Long.toString(now - keepDebugMillis)});
            mDb.setTransactionSuccessful();
        } finally {
            mDb.endTransaction();
        }
    }

    public synchronized void deleteAll() {
        close();
        if (mFile.exists() && !mFile.delete()) {
            Slog.w(TAG, "cannot delete " + mFile);
        }
    }

    public synchronized int countObserved() {
        if (mDb == null) {
            return 0;
        }
        final Cursor cursor = mDb.rawQuery(
                "SELECT COUNT(*) FROM observed_endpoint WHERE user_id = ?",
                new String[] {Integer.toString(mUserId)});
        try {
            return cursor.moveToFirst() ? cursor.getInt(0) : 0;
        } finally {
            cursor.close();
        }
    }
}
