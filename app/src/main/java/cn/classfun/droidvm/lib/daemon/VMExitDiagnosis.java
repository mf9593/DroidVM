// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright DroidVM contributors
// Additional permissions apply; see ADDITIONAL-PERMISSIONS in the repository root.
package cn.classfun.droidvm.lib.daemon;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

/**
 * Recognises Gunyah start failures whose remedy is not another tap on Start.
 *
 * <p>Two of them look alike in the UI -- the VM page simply goes back to stopped -- but they
 * come from the Gunyah resource manager, not from the guest: a leftover VM keeps the memory
 * parcel busy ({@code MEM_ACCEPT} EBUSY), or the SHIM never gets the parcel accepted. Neither
 * is cleared by {@code ksud soft-reboot}: that restarts Android userspace, while the resource
 * manager lives on the kernel/firmware side. Only a full reboot resets it. Saying so in the
 * exit dialog is the difference between a user rebooting once and a user retrying forever.</p>
 *
 * <p>The classification is intentionally textual. crosvm reports both failures as an ordinary
 * non-zero exit, and the only place that names the cause is its stderr, which the daemon already
 * ships with the exit event. The patterns are stable diagnostics from the hypervisor, not
 * user-facing text.</p>
 */
public final class VMExitDiagnosis {
    public enum Kind {
        /** No Gunyah-specific cause found; use the ordinary exit-code message. */
        NONE,
        /** The resource manager still owns the previous VM: full reboot required. */
        GUNYAH_BUSY,
        /** The memory parcel could not be shared/accepted: free memory, full reboot if it repeats. */
        GUNYAH_MEMORY,
    }

    private static final String MEM_ACCEPT = "MEM_ACCEPT";
    private static final String MEM_ACCEPT_BUSY = "MEM_ACCEPT (error 0x15)";
    private static final String SHARE_BLOB = "GUNYAH-SHARE-BLOB";
    private static final String ENOMSG = "Not a data message (os error 74)";

    private VMExitDiagnosis() {}

    @NonNull
    public static Kind classify(@Nullable String stdio) {
        if (stdio == null || stdio.isEmpty()) return Kind.NONE;
        if (stdio.contains(MEM_ACCEPT_BUSY)) return Kind.GUNYAH_BUSY;
        if (stdio.contains(MEM_ACCEPT)) return Kind.GUNYAH_MEMORY;
        if (stdio.contains(SHARE_BLOB) && stdio.contains(ENOMSG)) return Kind.GUNYAH_MEMORY;
        return Kind.NONE;
    }
}
