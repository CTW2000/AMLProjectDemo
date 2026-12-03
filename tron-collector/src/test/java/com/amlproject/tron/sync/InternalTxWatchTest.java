package com.amlproject.tron.sync;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class InternalTxWatchTest {

    @Test
    void alarmsAfterTheConfiguredRunOfEmptyBlocks() {
        InternalTxWatch w = new InternalTxWatch(3);
        assertNull(w.add(10, true, 0));
        assertNull(w.add(11, true, 0));
        String alarm = w.add(12, true, 0);
        assertNotNull(alarm);
        assertTrue(alarm.contains("连续 3 个块") && alarm.contains("10 到 12"), alarm);
    }

    @Test
    void anyInternalTransactionResetsTheRun() {
        InternalTxWatch w = new InternalTxWatch(3);
        w.add(10, true, 0);
        w.add(11, true, 0);
        assertNull(w.add(12, true, 7));
        assertNull(w.add(13, true, 0));
        assertNull(w.add(14, true, 0));
        assertTrue(w.summary().contains("最长连续 2 块没有"), w.summary());
    }

    @Test
    void blocksTheConfigSaysAreNotRecordedAreIgnored() {
        InternalTxWatch w = new InternalTxWatch(2);
        w.add(10, true, 0);
        assertNull(w.add(9, false, 0));
        assertNull(w.add(8, false, 0));
        assertNotNull(w.add(7, true, 0), "没记录的块不打断、也不计入");
    }

    @Test
    void worksInDescendingOrderToo() {
        InternalTxWatch w = new InternalTxWatch(2);
        w.add(100, true, 0);
        String alarm = w.add(99, true, 0);
        assertTrue(alarm.contains("99 到 100"), alarm);
    }

    @Test
    void zeroOnlyCounts() {
        InternalTxWatch w = new InternalTxWatch(0);
        for (int i = 0; i < 1_000; i++) {
            assertNull(w.add(i, true, 0));
        }
        assertTrue(w.summary().contains("看过 1,000 块，0 块有内部交易"), w.summary());
    }
}
