// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright DroidVM contributors
// Additional permissions apply; see ADDITIONAL-PERMISSIONS in the repository root.
package cn.classfun.droidvm.lib.daemon;

import android.content.Context;
import android.os.SystemClock;
import android.provider.Settings;

import androidx.annotation.NonNull;

/**
 * Remembers that the last VM start was refused by Gunyah because a previous VM still owns the
 * resource-manager slot.
 *
 * <p>This is not a VM property and there is no query for it: the only evidence is the exit log
 * ({@code MEM_ACCEPT (error 0x15)}). The home card is the one place that can warn before the next
 * attempt, so the diagnosis is persisted when the exit event arrives. The warning is cleared by a
 * full reboot -- {@link Settings.Global#BOOT_COUNT} changes then, unlike a soft reboot -- or by
 * the user dismissing the card.</p>
 */
public final class GunyahWarningStore {
    private static final String PREFS = "gunyah_warning";
    private static final String KEY_BUSY = "busy";
    private static final String KEY_BOOT_COUNT = "boot_count";
    private static final String KEY_RECORDED_AT = "recorded_at";

    private GunyahWarningStore() {}

    public static void recordBusy(@NonNull Context context) {
        var prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
        prefs.edit()
            .putBoolean(KEY_BUSY, true)
            .putInt(KEY_BOOT_COUNT, currentBootCount(context))
            .putLong(KEY_RECORDED_AT, System.currentTimeMillis())
            .apply();
    }

    /**
     * Whether the last recorded start is still blocked by the same boot's resource manager.
     *
     * <p>A changed boot count means a full reboot already happened, so the warning is stale and
     * is cleared. A soft reboot leaves the count alone, which is exactly why the warning survives
     * it. The wall-clock fallback covers devices where the boot-count setting is unreadable: the
     * recorded instant is compared with the approximate boot instant.</p>
     */
    public static boolean isBusy(@NonNull Context context) {
        var prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
        if (!prefs.getBoolean(KEY_BUSY, false)) return false;
        int savedBootCount = prefs.getInt(KEY_BOOT_COUNT, -1);
        int bootCount = currentBootCount(context);
        if (savedBootCount >= 0 && bootCount >= 0 && savedBootCount != bootCount) {
            clear(context);
            return false;
        }
        long recordedAt = prefs.getLong(KEY_RECORDED_AT, 0);
        if (recordedAt > 0) {
            long bootWallTime = System.currentTimeMillis() - SystemClock.elapsedRealtime();
            if (recordedAt < bootWallTime) {
                clear(context);
                return false;
            }
        }
        return true;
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
