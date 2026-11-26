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

package android.app.trackershield;

import android.annotation.NonNull;
import android.annotation.Nullable;
import android.os.Parcel;
import android.os.Parcelable;

import java.util.Objects;

/**
 * One sensitive app op an app used inside the requested window.
 * @hide
 */
public final class TrackerPermissionUse implements Parcelable {
    public final @Nullable String packageName;
    public final @Nullable String opName;
    public final int count;
    public final long lastAccessTime;

    public TrackerPermissionUse(@Nullable String packageName, @Nullable String opName, int count,
            long lastAccessTime) {
        this.packageName = packageName;
        this.opName = opName;
        this.count = count;
        this.lastAccessTime = lastAccessTime;
    }

    private TrackerPermissionUse(@NonNull Parcel in) {
        packageName = in.readString();
        opName = in.readString();
        count = in.readInt();
        lastAccessTime = in.readLong();
    }

    @Override
    public void writeToParcel(@NonNull Parcel dest, int flags) {
        dest.writeString(packageName);
        dest.writeString(opName);
        dest.writeInt(count);
        dest.writeLong(lastAccessTime);
    }

    @Override
    public int describeContents() {
        return 0;
    }

    @Override
    public boolean equals(Object other) {
        if (!(other instanceof TrackerPermissionUse)) {
            return false;
        }
        final TrackerPermissionUse that = (TrackerPermissionUse) other;
        return count == that.count && lastAccessTime == that.lastAccessTime
                && Objects.equals(packageName, that.packageName)
                && Objects.equals(opName, that.opName);
    }

    @Override
    public int hashCode() {
        return Objects.hash(packageName, opName, count, lastAccessTime);
    }

    @Override
    public String toString() {
        return "TrackerPermissionUse{" + packageName + ", " + opName + ", " + count + "}";
    }

    public static final @NonNull Parcelable.Creator<TrackerPermissionUse> CREATOR =
            new Parcelable.Creator<TrackerPermissionUse>() {
                @Override
                public TrackerPermissionUse createFromParcel(@NonNull Parcel in) {
                    return new TrackerPermissionUse(in);
                }

                @Override
                public TrackerPermissionUse[] newArray(int size) {
                    return new TrackerPermissionUse[size];
                }
            };
}
