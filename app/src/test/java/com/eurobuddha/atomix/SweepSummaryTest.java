package com.eurobuddha.atomix;

import static org.junit.Assert.assertEquals;

import org.junit.Test;

import java.util.Arrays;

/** 0.2.53: a sweep's status names every part; one part's failure is that part's line, never the sweep's. */
public class SweepSummaryTest {
    @Test public void everyPartIsNamedAndAFailedPartIsOnlyItsOwnLine() {
        String hash = "0x" + "ab".repeat(32);
        assertEquals("Sweep finished — 2 of 3 parts sent.\n"
                        + "Part 1 of 3 (5 MxUSD): locked, swap " + hash + "\n"
                        + "Part 2 of 3 (7 MxUSD): not sent: This swap needs about 0.001 more ETH for gas.\n"
                        + "Part 3 of 3 (9 MxUSD): locked, swap " + hash,
                MainActivity.sweepSummary(Arrays.asList("Part 1 of 3 (5 MxUSD): locked, swap " + hash,
                        "Part 2 of 3 (7 MxUSD): not sent: This swap needs about 0.001 more ETH for gas.",
                        "Part 3 of 3 (9 MxUSD): locked, swap " + hash), true, false));
        assertEquals("Sweeping — 0 of 1 parts locked so far…\nPart 1 of 1 (5 MxUSD): waiting for change to become spendable",
                MainActivity.sweepSummary(Arrays.asList("Part 1 of 1 (5 MxUSD): waiting for change to become spendable"), false, true));
    }
}
