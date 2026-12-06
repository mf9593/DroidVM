// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright DroidVM contributors
// Additional permissions apply; see ADDITIONAL-PERMISSIONS in the repository root.
package cn.classfun.droidvm.lib.daemon;

import android.content.Context;
import android.os.SystemClock;
import android.provider.Settings;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

/**
 * Remembers that the last VM start was refused by Gunyah because a previous VM still owns the
 * resource-manager slot.
 *
 * <p>This is not a VM property and there is no query for it: the only evidence is the exit log
 * ({@code MEM_ACCEPT (error 0x15)}). The home card is the one place that can warn before the next
 * attempt, so the diagnosis is persisted when the event arrives. The warning is cleared by a full
 * reboot -- {@link Settings.Global#BOOT_COUNT} changes then, unlike a soft reboot -- or by the
 * user dismissing the card.</p>
 */
public final class GunyahWarningStore {
    private static final String PREFS = "gunyah_warning";
    private static final String KEY_BUSY = "busy";
    private static final String KEY_BOOT_COUNT = "boot_count";
    private static final String KEY_RECORDED_AT = "recorded_at";
    private static final String KEY_DETAIL = "detail";
    private static final String KEY_EXIT_CODE = "exit_code";
    private static final String KEY_VM_ID = "vm_id";
    private static final String KEY_VM_NAME = "vm_name";

    public static final class Warning {
        public final String detail;
        public final int exitCode;
        public final String vmId;
        public final String vmName;

        private Warning(String detail, int exitCode, String vmId, String vmName) {
            this.detail = detail;
            this.exitCode = exitCode;
            this.vmId = vmId;
            this.vmName = vmName;
        }
    }

    private GunyahWarningStore() {}

    /**
     * Records the diagnosis as soon as stderr names it. The exit code is not known yet -- crosvm
     * can still be alive -- so it is stored later by {@link #recordExitCode(Context, int)}.
     */
    public static void recordBusy(@NonNull Context context, @NonNull String detail,
                                  @Nullable String vmId, @Nullable String vmName) {
        var prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
        prefs.edit()
            .putBoolean(KEY_BUSY, true)
            .putString(KEY_DETAIL, detail)
            .putString(KEY_VM_ID, vmId == null ? "" : vmId)
            .putString(KEY_VM_NAME, vmName == null ? "" : vmName)
            .remove(KEY_EXIT_CODE)
            .putInt(KEY_BOOT_COUNT, currentBootCount(context))
            .putLong(KEY_RECORDED_AT, System.currentTimeMillis())
            .apply();
    }

    /** Adds the exit code once the process has actually exited. */
    public static void recordExitCode(@NonNull Context context, int exitCode) {
        var prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
        if (!prefs.getBoolean(KEY_BUSY, false)) return;
        int savedBootCount = prefs.getInt(KEY_BOOT_COUNT, -1);
        int bootCount = currentBootCount(context);
        if (savedBootCount >= 0 && bootCount >= 0 && savedBootCount != bootCount) {
            clear(context);
            return;
        }
        prefs.edit().putInt(KEY_EXIT_CODE, exitCode).apply();
    }

    /**
     * The warning for the current boot, or null when there is none or a full reboot already
     * invalidated it.
     *
     * <p>A changed boot count means a full reboot happened, so the warning is stale and is
     * cleared. A soft reboot leaves the count alone, which is exactly why the warning survives
     * it. The wall-clock fallback covers devices where the boot-count setting is unreadable: the
     * recorded instant is compared with the approximate boot instant.</p>
     */
    @Nullable
    public static Warning getWarning(@NonNull Context context) {
        var prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
        if (!prefs.getBoolean(KEY_BUSY, false)) return null;
        int savedBootCount = prefs.getInt(KEY_BOOT_COUNT, -1);
        int bootCount = currentBootCount(context);
        if (savedBootCount >= 0 && bootCount >= 0 && savedBootCount != bootCount) {
            clear(context);
            return null;
        }
        long recordedAt = prefs.getLong(KEY_RECORDED_AT, 0);
        if (recordedAt > 0) {
            long bootWallTime = System.currentTimeMillis() - SystemClock.elapsedRealtime();
            if (recordedAt < bootWallTime) {
                clear(context);
                return null;
            }
        }
        return new Warning(
            prefs.getString(KEY_DETAIL, ""),
            prefs.getInt(KEY_EXIT_CODE, -1),
            prefs.getString(KEY_VM_ID, ""),
            prefs.getString(KEY_VM_NAME, ""));
    }

    public static boolean isBusy(@NonNull Context context) {
        return getWarning(context) != null;
    }

    public static void clear(@NonNull Context context) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().clear().apply();
    }

    private static int currentBootCount(@NonNull Context context) {
        try {
            return Settings.Global.getInt(context.getContentResolver(), Settings.Global.BOOT_COUNT);
        } catch (Exception e) {
            return -1;
        }
    }
}
