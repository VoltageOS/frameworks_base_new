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

import android.app.trackershield.TrackerBlocked;
import android.app.trackershield.TrackerShieldManager;
import android.os.Process;
import android.os.ShellCommand;

import java.io.PrintWriter;
import java.util.List;
import java.util.Map;

/**
 * The test surface: everything the suites need to arrange and read state without a tap or a
 * dumpsys parse. Read commands print JSON, failures print to stderr and exit non-zero.
 *
 * Only shell and root may call it. That grants nothing new - adb shell can already write the secure
 * settings this service reads - but it keeps an ordinary app from steering another app's profile.
 */
final class TrackerShieldShell extends ShellCommand {
    static final int VERSION = 3;

    private final TrackerShieldService mService;

    TrackerShieldShell(TrackerShieldService service) {
        mService = service;
    }

    @Override
    public int onCommand(String cmd) {
        final int uid = android.os.Binder.getCallingUid();
        if (uid != Process.SHELL_UID && uid != Process.ROOT_UID) {
            getErrPrintWriter().println("only shell and root may call this service");
            return 1;
        }
        if (cmd == null) {
            return handleDefaultCommands(null);
        }
        switch (cmd) {
            case "help":
                return help();
            case "state":
                return state();
            case "effective-state":
                return effectiveState();
            case "totals":
                return totals();
            case "series":
                return series();
            case "top-apps":
                return topApps();
            case "set-profile":
                return setProfile();
            case "set-mode":
                return setMode();
            case "set-pause":
                return setPause();
            case "allow-tracker":
                return setAllowed(true);
            case "disallow-tracker":
                return setAllowed(false);
            case "explain":
                return explain();
            case "observed":
                return observed();
            case "blocked":
                return blocked();
            case "drain-now":
                mService.shellDrain();
                return 0;
            case "flush-now":
                mService.shellFlush();
                return 0;
            case "sweep-now":
                mService.shellSweep();
                return 0;
            case "repush":
                mService.shellRepush();
                return 0;
            case "clear-history":
                return clearHistory();
            default:
                return handleDefaultCommands(cmd);
        }
    }

    @Override
    public void onHelp() {
        final PrintWriter out = getOutPrintWriter();
        out.println("Tracker Shield commands:");
        out.println("  help                             this text");
        out.println("  state                            JSON snapshot of settings and policy");
        out.println("  effective-state                  JSON: mode, generations, whether netd applied them");
        out.println("  totals <days>                    JSON tracker-matched lookups over the window");
        out.println("  series <days>                    JSON per-day observed and blocked counts");
        out.println("  top-apps <days> <limit>          JSON apps ranked by lookups in the window");
        out.println("  set-profile <pkg|--uid N> <inherit|observe|balanced|strict>");
        out.println("  set-mode <off|observe|block>     write every key that defines the mode");
        out.println("  set-pause <pkg> <+seconds|0>     pause blocking for a while");
        out.println("  allow-tracker <pkg> <id>         stop blocking one tracker for an app");
        out.println("  disallow-tracker <pkg> <id>");
        out.println("  explain <pkg|--uid N> <host>     the resolver's verdict, without recording it");
        out.println("  observed <pkg>                   matched lookups seen for an app");
        out.println("  blocked <pkg> [days]             blocked lookups recorded for an app");
        out.println("  drain-now | sweep-now | repush   force a periodic job");
        out.println("  flush-now                        write the pending rows to the store");
        out.println("  clear-history <pkg>              drop an app's rows");
        out.println("  version                          " + VERSION);
    }

    private int help() {
        onHelp();
        getOutPrintWriter().println("version " + VERSION);
        return 0;
    }

    private int state() {
        final TrackerShieldService s = mService;
        final PrintWriter out = getOutPrintWriter();
        out.print(s.shellStateJson());
        out.println();
        return 0;
    }

    private int setProfile() {
        final String target = getNextArg();
        if (target == null) {
            return usage("expected <pkg|--uid N> <mode>");
        }
        final String uidArg = "--uid".equals(target) ? getNextArg() : null;
        final String modeName = getNextArg();
        if (modeName == null) {
            return usage("expected a mode");
        }
        int mode;
        switch (modeName) {
            case "inherit":
                mode = TrackerShieldProfileStore.MODE_INHERIT;
                break;
            case "observe":
                mode = TrackerShieldProfileStore.MODE_OBSERVE;
                break;
            case "balanced":
                mode = TrackerShieldProfileStore.MODE_BALANCED;
                break;
            case "strict":
                mode = TrackerShieldProfileStore.MODE_STRICT;
                break;
            default:
                return usage("unknown mode " + modeName);
        }
        final String packageName;
        if (uidArg != null) {
            try {
                packageName = mService.shellPackageForUid(Integer.parseInt(uidArg));
            } catch (NumberFormatException e) {
                return usage("not a uid: " + uidArg);
            }
            if (packageName == null) {
                getErrPrintWriter().println("no package for that uid");
                return 1;
            }
        } else {
            packageName = target;
        }
        mService.shellSetProfile(packageName, mode);
        return 0;
    }

    private int setMode() {
        final String name = getNextArg();
        if (name == null) {
            return usage("expected <off|observe|block>");
        }
        int mode;
        switch (name) {
            case "off":
                mode = TrackerShieldManager.MODE_OFF;
                break;
            case "observe":
                mode = TrackerShieldManager.MODE_OBSERVE;
                break;
            case "block":
                mode = TrackerShieldManager.MODE_BLOCK;
                break;
            default:
                return usage("unknown mode " + name);
        }
        mService.shellSetMode(mode);
        return 0;
    }

    private int setPause() {
        final String packageName = getNextArg();
        final String amount = getNextArg();
        if (packageName == null || amount == null) {
            return usage("expected <pkg> <+seconds|0>");
        }
        final long seconds;
        try {
            seconds = Long.parseLong(amount.replace("+", ""));
        } catch (NumberFormatException e) {
            return usage("not a number: " + amount);
        }
        mService.shellSetPause(packageName,
                seconds <= 0 ? 0 : System.currentTimeMillis() + seconds * 1000L);
        return 0;
    }

    private int setAllowed(boolean allowed) {
        final String packageName = getNextArg();
        final String id = getNextArg();
        if (packageName == null || id == null) {
            return usage("expected <pkg> <tracker id>");
        }
        try {
            mService.shellSetAllowed(packageName, Integer.parseInt(id), allowed);
        } catch (NumberFormatException e) {
            return usage("not a tracker id: " + id);
        }
        return 0;
    }

    private int explain() {
        final String target = getNextArg();
        if (target == null) {
            return usage("expected <pkg|--uid N> <host>");
        }
        final String uidArg = "--uid".equals(target) ? getNextArg() : null;
        final String host = getNextArg();
        if (host == null) {
            return usage("expected <pkg|--uid N> <host>");
        }
        int uid;
        if (uidArg != null) {
            try {
                uid = Integer.parseInt(uidArg);
            } catch (NumberFormatException e) {
                return usage("not a uid: " + uidArg);
            }
        } else {
            uid = mService.shellUidForPackage(target);
            if (uid < 0) {
                getErrPrintWriter().println("no uid for " + target);
                return 1;
            }
        }
        final String json = mService.shellExplain(uid, host);
        if (json == null) {
            getErrPrintWriter().println("resolver not reachable");
            return 1;
        }
        getOutPrintWriter().println(json);
        return 0;
    }

    private int observed() {
        final String packageName = getNextArg();
        if (packageName == null) {
            return usage("expected <pkg>");
        }
        final List<TrackerShieldHistoryStore.Observed> rows = mService.shellObserved(packageName);
        if (rows == null) {
            getErrPrintWriter().println("no history for " + packageName);
            return 1;
        }
        final PrintWriter out = getOutPrintWriter();
        out.print("[");
        for (int i = 0; i < rows.size(); i++) {
            final TrackerShieldHistoryStore.Observed row = rows.get(i);
            if (i > 0) {
                out.print(',');
            }
            out.print("{\"host\":\"" + escape(row.hostname) + "\",\"tracker\":\"" + escape(
                    row.trackerId) + "\",\"queries\":" + row.queries + ",\"days\":" + row.daysMask
                    + ",\"categories\":" + mService.shellCategories(row.hostname)
                    + ",\"lastSeen\":" + row.lastSeen + "}");
        }
        out.println("]");
        return 0;
    }

    private int blocked() {
        final String packageName = getNextArg();
        if (packageName == null) {
            return usage("expected <pkg> [days]");
        }
        final int days = intArg(getNextArg(), 7);
        final TrackerBlocked[] rows = mService.shellBlocked(packageName, days);
        if (rows == null) {
            getErrPrintWriter().println("no history for " + packageName);
            return 1;
        }
        final PrintWriter out = getOutPrintWriter();
        out.print("[");
        for (int i = 0; i < rows.length; i++) {
            final TrackerBlocked row = rows[i];
            if (i > 0) {
                out.print(',');
            }
            out.print("{\"host\":\"" + escape(row.hostname) + "\",\"tracker\":" + row.trackerId
                    + ",\"name\":\"" + escape(row.trackerName) + "\",\"categories\":"
                    + row.categories + ",\"count\":" + row.count
                    + ",\"lastBlocked\":" + row.lastBlocked + "}");
        }
        out.println("]");
        return 0;
    }

    private int effectiveState() {
        getOutPrintWriter().println(mService.shellEffectiveStateJson());
        return 0;
    }

    private int totals() {
        final String daysArg = getNextArg();
        if (daysArg == null) {
            return usage("expected <days>");
        }
        getOutPrintWriter().println(mService.shellTotalsJson(intArg(daysArg, 7)));
        return 0;
    }

    private int series() {
        final String daysArg = getNextArg();
        if (daysArg == null) {
            return usage("expected <days>");
        }
        getOutPrintWriter().println(mService.shellSeriesJson(intArg(daysArg, 7)));
        return 0;
    }

    private int topApps() {
        final String daysArg = getNextArg();
        final String limitArg = getNextArg();
        if (daysArg == null || limitArg == null) {
            return usage("expected <days> <limit>");
        }
        getOutPrintWriter().println(mService.shellTopAppsJson(intArg(daysArg, 7),
                intArg(limitArg, 10)));
        return 0;
    }

    private static int intArg(String value, int fallback) {
        try {
            return value == null ? fallback : Integer.parseInt(value);
        } catch (NumberFormatException e) {
            return fallback;
        }
    }

    private int clearHistory() {
        final String packageName = getNextArg();
        if (packageName == null) {
            return usage("expected <pkg>");
        }
        if (packageName.contains("/") || packageName.contains("=") || packageName.startsWith("--")) {
            return usage("not a package name: " + packageName);
        }
        mService.shellClearHistory(packageName);
        return 0;
    }

    private int usage(String problem) {
        getErrPrintWriter().println(problem);
        return 1;
    }

    private static String escape(String value) {
        if (value == null) {
            return "";
        }
        return value.replace("\\", "\\\\").replace("\"", "\\\"");
    }
}
