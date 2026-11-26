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

import android.os.Environment;
import android.util.AtomicFile;
import android.util.Slog;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.Map;

/** Per-package tracker shield profile, stored per user in device-encrypted storage. */
public final class TrackerShieldProfileStore {
    private static final String TAG = "TrackerShieldProfile";
    private static final String DIR = "tracker-shield";
    private static final String FILE = "profiles.json";
    private static final int FORMAT = 1;

    public static final int MODE_INHERIT = 0;
    public static final int MODE_OBSERVE = 1;
    public static final int MODE_BALANCED = 2;
    public static final int MODE_STRICT = 3;
    public static final int MODE_CUSTOM = 4;

    private static final String[] MODES = {"inherit", "observe", "balanced", "strict", "custom"};

    public static final class AppProfile {
        public int mode = MODE_INHERIT;
        public int dnsMask;
        public int[] allowedSignatureIds = new int[0];
        public long pauseUntil;

        boolean isEmpty() {
            return mode == MODE_INHERIT && dnsMask == 0 && allowedSignatureIds.length == 0
                    && pauseUntil == 0;
        }

        AppProfile copy() {
            final AppProfile copy = new AppProfile();
            copy.mode = mode;
            copy.dnsMask = dnsMask;
            copy.allowedSignatureIds = allowedSignatureIds.clone();
            copy.pauseUntil = pauseUntil;
            return copy;
        }
    }

    private final AtomicFile mFile;
    private final Map<String, AppProfile> mApps = new LinkedHashMap<>();

    public TrackerShieldProfileStore(int userId) {
        final File dir = new File(Environment.getDataSystemDeDirectory(userId), DIR);
        if (!dir.exists() && !dir.mkdirs()) {
            Slog.w(TAG, "cannot create " + dir);
        }
        mFile = new AtomicFile(new File(dir, FILE));
        load();
    }

    public synchronized AppProfile get(String packageName) {
        final AppProfile profile = mApps.get(packageName);
        return profile == null ? null : profile.copy();
    }

    public synchronized void put(String packageName, AppProfile profile) {
        if (profile == null || profile.isEmpty()) {
            if (mApps.remove(packageName) != null) {
                persist();
            }
            return;
        }
        mApps.put(packageName, profile.copy());
        persist();
    }

    public synchronized void remove(String packageName) {
        if (mApps.remove(packageName) != null) {
            persist();
        }
    }

    public synchronized void removeAll(Collection<String> packageNames) {
        boolean changed = false;
        for (String packageName : packageNames) {
            changed |= mApps.remove(packageName) != null;
        }
        if (changed) {
            persist();
        }
    }

    public synchronized Map<String, AppProfile> snapshot() {
        final Map<String, AppProfile> copy = new LinkedHashMap<>();
        for (Map.Entry<String, AppProfile> entry : mApps.entrySet()) {
            copy.put(entry.getKey(), entry.getValue().copy());
        }
        return copy;
    }

    public synchronized void delete() {
        mApps.clear();
        mFile.delete();
    }

    private void load() {
        final byte[] bytes;
        try {
            bytes = mFile.readFully();
        } catch (IOException e) {
            return;
        }
        try {
            final JSONObject root = new JSONObject(new String(bytes, StandardCharsets.UTF_8));
            if (root.optInt("format", 0) != FORMAT) {
                Slog.w(TAG, "unknown format " + root.optInt("format", 0));
                return;
            }
            final JSONObject apps = root.optJSONObject("apps");
            if (apps == null) {
                return;
            }
            for (String packageName : apps.keySet()) {
                final AppProfile profile = parse(apps.optJSONObject(packageName));
                if (profile != null && !profile.isEmpty()) {
                    mApps.put(packageName, profile);
                }
            }
        } catch (JSONException e) {
            Slog.w(TAG, "profile file unreadable, starting empty", e);
            mApps.clear();
        }
    }

    private static AppProfile parse(JSONObject json) {
        if (json == null) {
            return null;
        }
        final AppProfile profile = new AppProfile();
        profile.mode = modeFrom(json.optString("mode"));
        profile.dnsMask = json.optInt("dns_mask", 0);
        profile.pauseUntil = json.optLong("pause_until", 0);
        final JSONArray ids = json.optJSONArray("allowed_signature_ids");
        if (ids != null) {
            final int[] allowed = new int[ids.length()];
            for (int i = 0; i < ids.length(); i++) {
                allowed[i] = ids.optInt(i, -1);
            }
            profile.allowedSignatureIds = allowed;
        }
        return profile;
    }

    private static String modeName(int mode) {
        return mode >= 0 && mode < MODES.length ? MODES[mode] : MODES[MODE_INHERIT];
    }

    private static int modeFrom(String name) {
        for (int i = 0; i < MODES.length; i++) {
            if (MODES[i].equals(name)) {
                return i;
            }
        }
        return MODE_INHERIT;
    }

    private void persist() {
        final JSONObject root = new JSONObject();
        final JSONObject apps = new JSONObject();
        try {
            for (Map.Entry<String, AppProfile> entry : mApps.entrySet()) {
                final AppProfile profile = entry.getValue();
                final JSONObject json = new JSONObject();
                json.put("mode", modeName(profile.mode));
                if (profile.mode == MODE_CUSTOM) {
                    json.put("dns_mask", profile.dnsMask);
                }
                if (profile.allowedSignatureIds.length > 0) {
                    final JSONArray ids = new JSONArray();
                    for (int id : profile.allowedSignatureIds) {
                        ids.put(id);
                    }
                    json.put("allowed_signature_ids", ids);
                }
                if (profile.pauseUntil != 0) {
                    json.put("pause_until", profile.pauseUntil);
                }
                apps.put(entry.getKey(), json);
            }
            root.put("format", FORMAT);
            root.put("apps", apps);
        } catch (JSONException e) {
            Slog.wtf(TAG, "cannot serialize profiles", e);
            return;
        }

        FileOutputStream stream = null;
        try {
            stream = mFile.startWrite();
            stream.write(root.toString().getBytes(StandardCharsets.UTF_8));
            mFile.finishWrite(stream);
        } catch (IOException e) {
            if (stream != null) {
                mFile.failWrite(stream);
            }
            Slog.w(TAG, "cannot write " + mFile.getBaseFile(), e);
        }
    }
}
