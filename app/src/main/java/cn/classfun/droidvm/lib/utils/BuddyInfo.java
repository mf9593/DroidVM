// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright DroidVM contributors
// Additional permissions apply; see ADDITIONAL-PERMISSIONS in the repository root.
package cn.classfun.droidvm.lib.utils;

import androidx.annotation.NonNull;

/**
 * What {@code /proc/buddyinfo} says about the largest blocks the allocator still has.
 *
 * <p>{@code MemAvailable} answers "how much memory can be reclaimed", which is not the question a
 * Gunyah start asks. Handing 2 GB to the hypervisor needs that memory as <em>2 MB blocks</em>:
 * mTHP collapses the region into 2 MB folios before it is pinned, and the huge-page reserve hands
 * out 2 MB folios directly. A phone can report several GB available and still have almost no
 * order-9 blocks, and then the start sits in compaction/migration for minutes with a black screen
 * -- measured here at {@code compact_fail 34424 / compact_stall 35807}.</p>
 *
 * <p>The parsing is separated from the read so it can be tested on the host: the file itself is
 * root-only on some ROMs, and its page size is the kernel's (4 KB on most phones, 16 KB on a few),
 * so both the text and the page size are inputs here.</p>
 */
public final class BuddyInfo {
    /** The block size that matters: one mTHP folio, one reserve page, one TLB entry. */
    private static final long BLOCK_BYTES = 2L * 1024 * 1024;

    private BuddyInfo() {
    }

    /**
     * The buddy order whose block is at least 2 MB, for a kernel with [pageKb]-sized pages.
     *
     * <p>Order 9 on a 4 KB kernel (512 pages), order 7 on a 16 KB one (128 pages). Derived rather
     * than hardcoded because reading order 9 on a 16 KB kernel would count 8 MB blocks and
     * understate what is actually there.</p>
     */
    public static int twoMbOrder(int pageKb) {
        long pages = BLOCK_BYTES / Math.max(1, (long) pageKb * 1024);
        int order = 0;
        while ((1L << order) < pages) order++;
        return order;
    }

    /**
     * Free memory in blocks of at least 2 MB, in MB, summed over every zone.
     *
     * <p>Only orders at or above {@link #twoMbOrder(int)} count: smaller blocks cannot serve the
     * allocation this is asked about, and adding them would report the same reassuring number
     * {@code MemAvailable} already reports.</p>
     *
     * <p>Returns 0 for text it cannot parse rather than -1: an unreadable file is a different
     * answer (the caller cannot read it) from a file that lists no large blocks (the kernel has
     * none), and only the second one is a reason to warn.</p>
     */
    public static long twoMbFreeMb(@NonNull String buddyInfo, int pageKb) {
        int minOrder = twoMbOrder(pageKb);
        long pages = 0;
        for (var line : buddyInfo.split("\n")) {
            var parts = line.trim().split("\\s+");
            // "Node 0, zone   Normal  2047 18266 ..." -- the counts start after the zone name.
            int zone = -1;
            for (int i = 0; i < parts.length; i++)
                if (parts[i].equals("zone")) {
                    zone = i;
                    break;
                }
            if (zone < 0 || zone + 2 >= parts.length) continue;
            int first = zone + 2;
            for (int i = first; i < parts.length; i++) {
                long blocks;
                try {
                    blocks = Long.parseLong(parts[i]);
                } catch (NumberFormatException e) {
                    continue;
                }
                int order = i - first;
                if (order < minOrder) continue;
                pages += blocks << order;
            }
        }
        return pages * Math.max(1, pageKb) / 1024;
    }
}
