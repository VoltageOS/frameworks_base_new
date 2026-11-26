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

/**
 * Implemented by netd. The policy carries no domain table: the table is read-only
 * data on /system. Primitives only, so the same definition compiles to the Java
 * stub in system_server and the C++ stub in netd.
 *
 * @hide
 */
interface ITrackerShieldPolicy {
    void setPolicy(int generation, boolean enabled, int defaultMask, in int[] uids, in int[] masks,
            in int[] allowUids, in int[] allowTrackerIds, in int[] exemptUids,
            in String[] exemptHosts);

    String explain(int uid, String host);
    void clearPolicy();
    int getAppliedGeneration();
    boolean isTableLoaded();
    int getTableEntryCount();
    /**
     * Blocked lookups since the last drain, each "uid|time|hostname". The queue is
     * bounded and drops the oldest entries, so a slow reader loses history, never
     * the verdict.
     */
    String[] drainBlocked();
    /**
     * Blocked lookups since the last drain, each "uid|trackerId|count", for every
     * (uid, trackerId) pair that was refused. Not capped by the row queue: the count is
     * exact. Counting rule: blocked <= observed, lookups = observed.
     */
    String[] drainBlockedCounts();
}
