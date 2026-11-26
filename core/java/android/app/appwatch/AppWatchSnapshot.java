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

package android.app.appwatch;

import android.annotation.NonNull;
import android.annotation.Nullable;
import android.os.Parcel;
import android.os.Parcelable;

/**
 * What one application declared at a point in time.
 *
 * @hide
 */
public final class AppWatchSnapshot implements Parcelable {
    public final long versionCode;
    public final long lastUpdateTime;
    public final long firstInstallTime;
    public final @Nullable String installer;
    public final @Nullable String signers;
    public final @Nullable String certStatus;
    public final long collectedAt;
    public final int permissionCount;
    public final int grantedCount;
    public final int componentCount;
    public final int trackerCount;

    public AppWatchSnapshot(long versionCode, long lastUpdateTime, long firstInstallTime,
            @Nullable String installer, @Nullable String signers, @Nullable String certStatus,
            long collectedAt, int permissionCount, int grantedCount, int componentCount,
            int trackerCount) {
        this.versionCode = versionCode;
        this.lastUpdateTime = lastUpdateTime;
        this.firstInstallTime = firstInstallTime;
        this.installer = installer;
        this.signers = signers;
        this.certStatus = certStatus;
        this.collectedAt = collectedAt;
        this.permissionCount = permissionCount;
        this.grantedCount = grantedCount;
        this.componentCount = componentCount;
        this.trackerCount = trackerCount;
    }

    private AppWatchSnapshot(Parcel in) {
        versionCode = in.readLong();
        lastUpdateTime = in.readLong();
        firstInstallTime = in.readLong();
        installer = in.readString();
        signers = in.readString();
        certStatus = in.readString();
        collectedAt = in.readLong();
        permissionCount = in.readInt();
        grantedCount = in.readInt();
        componentCount = in.readInt();
        trackerCount = in.readInt();
    }

    @Override
    public int describeContents() {
        return 0;
    }

    @Override
    public void writeToParcel(@NonNull Parcel dest, int flags) {
        dest.writeLong(versionCode);
        dest.writeLong(lastUpdateTime);
        dest.writeLong(firstInstallTime);
        dest.writeString(installer);
        dest.writeString(signers);
        dest.writeString(certStatus);
        dest.writeLong(collectedAt);
        dest.writeInt(permissionCount);
        dest.writeInt(grantedCount);
        dest.writeInt(componentCount);
        dest.writeInt(trackerCount);
    }

    @NonNull
    public static final Creator<AppWatchSnapshot> CREATOR = new Creator<AppWatchSnapshot>() {
        @Override
        public AppWatchSnapshot createFromParcel(Parcel in) {
            return new AppWatchSnapshot(in);
        }

        @Override
        public AppWatchSnapshot[] newArray(int size) {
            return new AppWatchSnapshot[size];
        }
    };
}
