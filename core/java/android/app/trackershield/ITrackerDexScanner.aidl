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

import android.os.ParcelFileDescriptor;

/**
 * Implemented by an isolated process: it gets a file descriptor and a prefix list,
 * nothing else, so the app being scanned is never opened by system_server and the
 * scanner never gains a permission it could abuse.
 *
 * @hide
 */
interface ITrackerDexScanner {
    const String INCOMPLETE_MARKER = "!incomplete";

    /**
     * Prefixes found in the dex of the APK behind the descriptor. Reads at most
     * maxBytes of the archive; returns fewer results rather than failing.
     */
    String[] findMarkers(in ParcelFileDescriptor apk, in String[] prefixes, int maxBytes);
}
