// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright DroidVM contributors
// Additional permissions apply; see ADDITIONAL-PERMISSIONS in the repository root.
package cn.classfun.droidvm.lib.utils;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;

import org.junit.Test;

/**
 * The state is not the first letter after the pid: the comm field can contain spaces and
 * parentheses (a thread can rename itself to anything), so the parser must start after the
 * last ')' rather than after the first space.
 */
public final class ProcessUtilsTest {
    @Test
    public void readsStateAfterACommWithSpacesAndParentheses() {
        assertEquals("D", ProcessUtils.parseProcState(
            "27112 (crosvm worker (gpu)) D 1 27112 27112 0 -1 4194560"));
    }

    @Test
    public void readsPlainState() {
        assertEquals("S", ProcessUtils.parseProcState("123 (crosvm) S 1 123 123 0 -1"));
    }

    @Test
    public void rejectsMalformedLines() {
        assertNull(ProcessUtils.parseProcState(null));
        assertNull(ProcessUtils.parseProcState(""));
        assertNull(ProcessUtils.parseProcState("123 (crosvm)"));
        assertNull(ProcessUtils.parseProcState("123 crosvm S 1"));
    }
}
