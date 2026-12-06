// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright DroidVM contributors
// Additional permissions apply; see ADDITIONAL-PERMISSIONS in the repository root.
package cn.classfun.droidvm.lib.daemon;

import static org.junit.Assert.assertEquals;

import org.junit.Test;

/**
 * The two Gunyah failures are both ordinary non-zero exits; only stderr distinguishes the
 * leftover-VM case (full reboot) from the memory-share case (free memory first). Misreading
 * them would bring back the retry loop this diagnosis exists to stop.
 */
public final class VMExitDiagnosisTest {
    @Test
    public void recognisesLeftoverResourceManagerState() {
        var log = "[INFO] GH-SHIM: window shared as 1 parcel(s)\n"
            + "[ERROR] GH-SHIM: gave up: the resource manager refused MEM_ACCEPT (error 0x15)";
        assertEquals(VMExitDiagnosis.Kind.GUNYAH_BUSY, VMExitDiagnosis.classify(log));
    }

    @Test
    public void recognisesShareTimeout() {
        var log = "[ERROR] GUNYAH-SHARE-BLOB: gpa=0x80600000 size=0x7f200000 flags=0x7\n"
            + "FAILED after 14.4s: Not a data message (os error 74)";
        assertEquals(VMExitDiagnosis.Kind.GUNYAH_MEMORY, VMExitDiagnosis.classify(log));
    }

    @Test
    public void treatsOtherMemAcceptRefusalsAsMemoryPressure() {
        var log = "GH-SHIM: gave up: the resource manager refused MEM_ACCEPT (error 0x2)";
        assertEquals(VMExitDiagnosis.Kind.GUNYAH_MEMORY, VMExitDiagnosis.classify(log));
    }

    @Test
    public void leavesUnrelatedFailuresAlone() {
        assertEquals(VMExitDiagnosis.Kind.NONE, VMExitDiagnosis.classify(null));
        assertEquals(VMExitDiagnosis.Kind.NONE, VMExitDiagnosis.classify(""));
        assertEquals(VMExitDiagnosis.Kind.NONE,
            VMExitDiagnosis.classify("open_disk_file failed: No such file or directory"));
        assertEquals(VMExitDiagnosis.Kind.NONE,
            VMExitDiagnosis.classify("GH-PIN[share]: region not fully populated"));
    }
}
