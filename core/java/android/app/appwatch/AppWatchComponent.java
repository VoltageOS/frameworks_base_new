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
 * One component declared by an application.
 *
 * @hide
 */
public final class AppWatchComponent implements Parcelable {
    public final @NonNull String kind;
    public final @NonNull String name;
    public final boolean exported;
    public final @Nullable String permission;

    public AppWatchComponent(@NonNull String kind, @NonNull String name, boolean exported,
            @Nullable String permission) {
        this.kind = kind;
        this.name = name;
        this.exported = exported;
        this.permission = permission;
    }

    private AppWatchComponent(Parcel in) {
        kind = in.readString();
        name = in.readString();
        exported = in.readInt() != 0;
        permission = in.readString();
    }

    @Override
    public int describeContents() {
        return 0;
    }

    @Override
    public void writeToParcel(@NonNull Parcel dest, int flags) {
        dest.writeString(kind);
        dest.writeString(name);
        dest.writeInt(exported ? 1 : 0);
        dest.writeString(permission);
    }

    @NonNull
    public static final Creator<AppWatchComponent> CREATOR = new Creator<AppWatchComponent>() {
        @Override
        public AppWatchComponent createFromParcel(Parcel in) {
            return new AppWatchComponent(in);
        }

        @Override
        public AppWatchComponent[] newArray(int size) {
            return new AppWatchComponent[size];
        }
    };
}
