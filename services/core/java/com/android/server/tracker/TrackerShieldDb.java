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

import android.database.Cursor;
import android.database.sqlite.SQLiteDatabase;
import android.util.Slog;

import java.io.File;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/** Read-only view of the compiled tracker signature table. */
public final class TrackerShieldDb {
    private static final String TAG = "TrackerShieldDb";
    static final String PATH = "/system/etc/tracker-shield/trackers.sqlite";

    public static final class Signature {
        public final String host;
        public final boolean suffix;
        public final int categories;
        public final int trackerId;
        public final int ownerId;
        public final String trackerName;

        Signature(String host, boolean suffix, int categories, int trackerId, int ownerId,
                String trackerName) {
            this.host = host;
            this.suffix = suffix;
            this.categories = categories;
            this.trackerId = trackerId;
            this.ownerId = ownerId;
            this.trackerName = trackerName;
        }
    }

    public static final class Marker {
        public final String value;
        public final int trackerId;
        public final String trackerName;
        public final int categories;

        Marker(String value, int trackerId, String trackerName, int categories) {
            this.value = value;
            this.trackerId = trackerId;
            this.trackerName = trackerName;
            this.categories = categories;
        }
    }

    private final Map<Integer, String> mTrackerNames = new HashMap<>();
    private final Map<Integer, Integer> mTrackerCategories = new HashMap<>();
    private final Map<String, Marker> mMetaDataMarkers = new HashMap<>();
    private final List<Marker> mComponentMarkers = new ArrayList<>();
    private final List<Marker> mDexMarkers = new ArrayList<>();
    private final Map<String, Signature> mExact = new HashMap<>();
    private final Map<String, Signature> mSuffix = new HashMap<>();
    private String mVersion = "0";

    private TrackerShieldDb() {
    }

    public static TrackerShieldDb load() {
        return load(new File(PATH));
    }

    public static TrackerShieldDb load(File file) {
        final TrackerShieldDb db = new TrackerShieldDb();
        SQLiteDatabase sql = null;
        try {
            sql = SQLiteDatabase.openDatabase(file.getPath(), null,
                    SQLiteDatabase.OPEN_READONLY | SQLiteDatabase.NO_LOCALIZED_COLLATORS);
            try (Cursor cursor = sql.rawQuery("SELECT key, value FROM db_meta", null)) {
                while (cursor.moveToNext()) {
                    if ("version".equals(cursor.getString(0))) {
                        db.mVersion = cursor.getString(1);
                    }
                }
            }
            try (Cursor cursor = sql.rawQuery(
                    "SELECT s.host, s.match_type, s.categories, s.tracker_id, s.owner_id, t.name"
                            + " FROM signature s JOIN tracker t ON t.id = s.tracker_id", null)) {
                while (cursor.moveToNext()) {
                    final Signature signature = new Signature(cursor.getString(0),
                            "SUFFIX".equals(cursor.getString(1)), cursor.getInt(2),
                            cursor.getInt(3), cursor.getInt(4), cursor.getString(5));
                    (signature.suffix ? db.mSuffix : db.mExact).put(signature.host, signature);
                    db.mTrackerNames.put(signature.trackerId, signature.trackerName);
                    final Integer mask = db.mTrackerCategories.get(signature.trackerId);
                    db.mTrackerCategories.put(signature.trackerId,
                            (mask == null ? 0 : mask) | signature.categories);
                }
            }
            try (Cursor cursor = sql.rawQuery(
                    "SELECT m.kind, m.value, m.tracker_id, t.name FROM manifest_marker m"
                            + " JOIN tracker t ON t.id = m.tracker_id", null)) {
                while (cursor.moveToNext()) {
                    final Marker marker = new Marker(cursor.getString(1), cursor.getInt(2),
                            cursor.getString(3), db.trackerCategories(cursor.getInt(2)));
                    if ("META_DATA".equals(cursor.getString(0))) {
                        db.mMetaDataMarkers.put(marker.value, marker);
                    } else {
                        db.mComponentMarkers.add(marker);
                    }
                }
            }
            try (Cursor cursor = sql.rawQuery(
                    "SELECT d.prefix, d.tracker_id, t.name FROM dex_marker d"
                            + " JOIN tracker t ON t.id = d.tracker_id", null)) {
                while (cursor.moveToNext()) {
                    db.mDexMarkers.add(new Marker(cursor.getString(0), cursor.getInt(1),
                            cursor.getString(2), db.trackerCategories(cursor.getInt(1))));
                }
            }
        } catch (RuntimeException e) {
            Slog.w(TAG, "cannot read " + file + ", tracking is disabled", e);
            return null;
        } finally {
            if (sql != null) {
                sql.close();
            }
        }
        return db;
    }

    public String version() {
        return mVersion;
    }

    public int size() {
        return mExact.size() + mSuffix.size();
    }

    public String trackerName(int trackerId) {
        return mTrackerNames.get(trackerId);
    }

    public int trackerCategories(int trackerId) {
        final Integer categories = mTrackerCategories.get(trackerId);
        return categories == null ? 0 : categories;
    }

    public Marker metaDataMarker(String key) {
        return mMetaDataMarkers.get(key);
    }

    public List<Marker> dexMarkers() {
        return mDexMarkers;
    }

    public Marker componentMarker(String className) {
        for (int i = 0; i < mComponentMarkers.size(); i++) {
            final Marker marker = mComponentMarkers.get(i);
            if (className.startsWith(marker.value)) {
                return marker;
            }
        }
        return null;
    }

    public Signature match(String host) {
        final Signature exact = mExact.get(host);
        if (exact != null) {
            return exact;
        }
        final Signature whole = mSuffix.get(host);
        if (whole != null) {
            return whole;
        }
        int index = host.indexOf('.');
        while (index >= 0) {
            final Signature suffix = mSuffix.get(host.substring(index + 1));
            if (suffix != null) {
                return suffix;
            }
            index = host.indexOf('.', index + 1);
        }
        return null;
    }
}
