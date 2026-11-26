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

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/** Compares two snapshots of the same application and reports what moved. */
final class AppWatchDiffer {
    static final String PERMISSION_ADDED = "PERMISSION_ADDED";
    static final String PERMISSION_REMOVED = "PERMISSION_REMOVED";
    static final String GRANT_CHANGED = "GRANT_CHANGED";
    static final String SIGNER_CHANGED = "SIGNER_CHANGED";
    static final String SIGNER_ROTATED = "SIGNER_ROTATED";
    static final String INSTALLER_CHANGED = "INSTALLER_CHANGED";
    static final String COMPONENT_ADDED = "COMPONENT_ADDED";
    static final String COMPONENT_REMOVED = "COMPONENT_REMOVED";
    static final String COMPONENT_EXPORTED = "COMPONENT_EXPORTED";
    static final String COMPONENT_PERMISSION_CHANGED = "COMPONENT_PERMISSION_CHANGED";
    static final String TRACKER_ADDED = "TRACKER_ADDED";
    static final String TRACKER_REMOVED = "TRACKER_REMOVED";
    static final String REINSTALL = "REINSTALL";

    private AppWatchDiffer() {
    }

    static List<Change> diff(State before, State after) {
        final List<Change> changes = new ArrayList<>();
        diffIdentity(before, after, changes);
        diffPermissions(before.permissions, after.permissions, changes);
        diffComponents(before.components, after.components, changes);
        diffTrackers(before.trackers, after.trackers, changes);
        return changes;
    }

    private static void diffIdentity(State before, State after, List<Change> changes) {
        if (!Objects.equals(before.installer, after.installer)) {
            changes.add(new Change(INSTALLER_CHANGED, null, before.installer, after.installer));
        }
        if (before.signers.isEmpty() && after.signers.isEmpty()) {
            return;
        }
        if (before.signers.equals(after.signers)) {
            return;
        }
        boolean known = false;
        for (String signer : after.signers) {
            if (before.signers.contains(signer)) {
                known = true;
                break;
            }
        }
        changes.add(new Change(known ? SIGNER_ROTATED : SIGNER_CHANGED, null,
                String.join(",", before.signers), String.join(",", after.signers)));
    }

    private static void diffPermissions(Map<String, Boolean> before, Map<String, Boolean> after,
            List<Change> changes) {
        for (Map.Entry<String, Boolean> entry : after.entrySet()) {
            final String permission = entry.getKey();
            if (!before.containsKey(permission)) {
                changes.add(new Change(PERMISSION_ADDED, permission, null,
                        entry.getValue() ? "granted" : "denied"));
            } else if (!Objects.equals(before.get(permission), entry.getValue())) {
                changes.add(new Change(GRANT_CHANGED, permission,
                        before.get(permission) ? "granted" : "denied",
                        entry.getValue() ? "granted" : "denied"));
            }
        }
        for (String permission : before.keySet()) {
            if (!after.containsKey(permission)) {
                changes.add(new Change(PERMISSION_REMOVED, permission, null, null));
            }
        }
    }

    private static void diffComponents(Map<String, Component> before,
            Map<String, Component> after, List<Change> changes) {
        for (Map.Entry<String, Component> entry : after.entrySet()) {
            final Component component = entry.getValue();
            final Component old = before.get(entry.getKey());
            final String detail = describe(component);
            if (old == null) {
                changes.add(new Change(COMPONENT_ADDED, detail, null,
                        component.exported ? "exported" : "not exported"));
                continue;
            }
            if (old.exported != component.exported) {
                changes.add(new Change(COMPONENT_EXPORTED, detail,
                        old.exported ? "exported" : "not exported",
                        component.exported ? "exported" : "not exported"));
            }
            if (!Objects.equals(old.permission, component.permission)) {
                changes.add(new Change(COMPONENT_PERMISSION_CHANGED, detail,
                        old.permission, component.permission));
            }
        }
        for (Map.Entry<String, Component> entry : before.entrySet()) {
            if (!after.containsKey(entry.getKey())) {
                final Component component = entry.getValue();
                changes.add(new Change(COMPONENT_REMOVED, describe(component), null, null));
            }
        }
    }

    private static void diffTrackers(Map<Integer, String> before, Map<Integer, String> after,
            List<Change> changes) {
        for (Map.Entry<Integer, String> entry : after.entrySet()) {
            if (!before.containsKey(entry.getKey())) {
                changes.add(new Change(TRACKER_ADDED, describe(entry.getKey(), entry.getValue()),
                        null, null));
            }
        }
        for (Map.Entry<Integer, String> entry : before.entrySet()) {
            if (!after.containsKey(entry.getKey())) {
                changes.add(new Change(TRACKER_REMOVED,
                        describe(entry.getKey(), entry.getValue()), null, null));
            }
        }
    }

    private static String describe(Component component) {
        final String flag = sensitiveFlag(component.permission);
        return flag == null
                ? component.kind + " " + component.name
                : component.kind + " " + component.name + " (" + flag + ")";
    }

    private static String sensitiveFlag(String permission) {
        if (permission == null) {
            return null;
        }
        switch (permission) {
            case "android.permission.BIND_ACCESSIBILITY_SERVICE":
                return "accessibility";
            case "android.permission.BIND_NOTIFICATION_LISTENER_SERVICE":
                return "notification listener";
            case "android.permission.BIND_VPN_SERVICE":
                return "VPN";
            default:
                return null;
        }
    }

    private static String describe(int trackerId, String marker) {
        return marker == null ? "tracker " + trackerId : marker;
    }

    static final class Change {
        final String kind;
        final String detail;
        final String oldValue;
        final String newValue;

        Change(String kind, String detail, String oldValue, String newValue) {
            this.kind = kind;
            this.detail = detail;
            this.oldValue = oldValue;
            this.newValue = newValue;
        }
    }

    static final class Component {
        final String kind;
        final String name;
        final boolean exported;
        final String permission;

        Component(String kind, String name, boolean exported, String permission) {
            this.kind = kind;
            this.name = name;
            this.exported = exported;
            this.permission = permission;
        }
    }

    static final class State {
        long versionCode;
        String installer;
        final Set<String> signers = new LinkedHashSet<>();
        final Map<String, Boolean> permissions = new LinkedHashMap<>();
        final Map<String, Component> components = new LinkedHashMap<>();
        final Map<Integer, String> trackers = new LinkedHashMap<>();
    }
}
