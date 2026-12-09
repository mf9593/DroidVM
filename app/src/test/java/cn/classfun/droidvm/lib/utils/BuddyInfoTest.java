// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright DroidVM contributors
// Additional permissions apply; see ADDITIONAL-PERMISSIONS in the repository root.
package cn.classfun.droidvm.lib.utils;

import static org.junit.Assert.assertEquals;

import org.junit.Test;

/**
 * The point of this parser is the difference between "memory is free" and "memory is free in 2 MB
 * blocks", so the cases that matter are the ones where the two disagree: a phone with several GB
 * of scattered pages must not read as if it had blocks to spare.
 */
public final class BuddyInfoTest {
    /** A real line from this phone, before compaction: no order-9 block at all. */
    private static final String FRAGMENTED =
        "Node 0, zone   Normal   2047  18266  24096  21681   9025   6381   2626    607      1      0      1\n";

    /** The same zone right after `echo 1 > compact_memory`: order-9 came back. */
    private static final String COMPACTED =
        "Node 0, zone   Normal  11385  22689  23255  16732   6828   5682   2650    932    183      9     92\n";

    @Test
    public void orderFollowsThePageSize() {
        assertEquals(9, BuddyInfo.twoMbOrder(4));
        assertEquals(7, BuddyInfo.twoMbOrder(16));
    }

    @Test
    public void countsOnlyBlocksOfAtLeastTwoMb() {
        // 9 x order-9 (2 MB) + 92 x order-10 (4 MB) = 18 + 368 MB. Everything below order 9 is
        // free memory that cannot serve this allocation and is deliberately left out.
        assertEquals(386, BuddyInfo.twoMbFreeMb(COMPACTED, 4));
    }

    @Test
    public void reportsOnlyTheLargeBlocksThatExist() {
        // One order-10 block (4 MB) and nothing at order 9: the 2 GB of smaller blocks below it
        // cannot serve this allocation, so the answer is 4 MB, not "2 GB free".
        assertEquals(4, BuddyInfo.twoMbFreeMb(FRAGMENTED, 4));
    }

    @Test
    public void sumsEveryZone() {
        var twoZones = "Node 0, zone   Normal   0 0 0 0 0 0 0 0 0 2 0\n"
            + "Node 0, zone  Movable   0 0 0 0 0 0 0 0 0 3 1\n";
        // 2 + 3 blocks at order 9 (2 MB each) plus 1 block at order 10 (4 MB).
        assertEquals(2 * 2 + 3 * 2 + 4, BuddyInfo.twoMbFreeMb(twoZones, 4));
    }

    @Test
    public void ignoresTextItCannotRead() {
        assertEquals(0, BuddyInfo.twoMbFreeMb("", 4));
        assertEquals(0, BuddyInfo.twoMbFreeMb("Node 0, zone\n", 4));
        assertEquals(0, BuddyInfo.twoMbFreeMb("garbage\n", 4));
    }

    @Test
    public void sixteenKbPagesReadTheSameWay() {
        // 128 x order-7 (2 MB on a 16 KB kernel) = 256 MB, with the smaller orders ignored.
        var line = "Node 0, zone   Normal  100 200 300 400 500 600 700 128\n";
        assertEquals(256, BuddyInfo.twoMbFreeMb(line, 16));
    }
}
