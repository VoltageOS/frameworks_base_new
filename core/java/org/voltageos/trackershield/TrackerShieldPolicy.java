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

package org.voltageos.trackershield;

import android.annotation.NonNull;
import android.os.Parcel;
import android.os.Parcelable;

/**
 * The blocking policy the resolver applies, pushed over binder whenever it changes.
 *
 * @hide
 */
public final class TrackerShieldPolicy implements Parcelable {
    public int generation;
    public boolean enabled;
    public int defaultMask;
    public int[] uids;
    public int[] masks;
    public int[] allowUids = new int[0];
    public int[] allowTrackerIds = new int[0];
    public int[] exemptUids = new int[0];
    public String[] exemptHosts = new String[0];

    public TrackerShieldPolicy() {
        uids = new int[0];
        masks = new int[0];
    }

    private TrackerShieldPolicy(Parcel in) {
        generation = in.readInt();
        enabled = in.readInt() != 0;
        defaultMask = in.readInt();
        uids = in.createIntArray();
        masks = in.createIntArray();
        allowUids = in.createIntArray();
        allowTrackerIds = in.createIntArray();
        exemptUids = in.createIntArray();
        exemptHosts = in.createStringArray();
        if (uids == null) {
            uids = new int[0];
        }
        if (masks == null) {
            masks = new int[0];
        }
        if (allowUids == null) {
            allowUids = new int[0];
        }
        if (allowTrackerIds == null) {
            allowTrackerIds = new int[0];
        }
        if (exemptUids == null) {
            exemptUids = new int[0];
        }
        if (exemptHosts == null) {
            exemptHosts = new String[0];
        }
    }

    @Override
    public int describeContents() {
        return 0;
    }

    @Override
    public void writeToParcel(@NonNull Parcel dest, int flags) {
        dest.writeInt(generation);
        dest.writeInt(enabled ? 1 : 0);
        dest.writeInt(defaultMask);
        dest.writeIntArray(uids);
        dest.writeIntArray(masks);
        dest.writeIntArray(allowUids);
        dest.writeIntArray(allowTrackerIds);
        dest.writeIntArray(exemptUids);
        dest.writeStringArray(exemptHosts);
    }

    @NonNull
    public static final Creator<TrackerShieldPolicy> CREATOR =
            new Creator<TrackerShieldPolicy>() {
                @Override
                public TrackerShieldPolicy createFromParcel(Parcel in) {
                    return new TrackerShieldPolicy(in);
                }

                @Override
                public TrackerShieldPolicy[] newArray(int size) {
                    return new TrackerShieldPolicy[size];
                }
            };
}
