package com.amlproject.tron.sync;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class TokenBucketTest {

    private static final long SEC = 1_000_000_000L;

    @Test
    void startsEmptySoARestartCannotSpendAheadOfTime() {
        TokenBucket b = new TokenBucket(86_400, 21, 0); // 每秒 1 个
        assertFalse(b.tryTake(21, 0), "刚启动桶是空的");
        assertEquals(21 * SEC, b.nanosUntil(21, 0));
        assertFalse(b.tryTake(21, 20 * SEC));
        assertTrue(b.tryTake(21, 21 * SEC));
        assertFalse(b.tryTake(1, 21 * SEC), "扣掉了");
    }

    @Test
    void doesNotSaveUpMoreThanOneBatch() {
        TokenBucket b = new TokenBucket(86_400, 21, 0);
        assertTrue(b.tryTake(21, 3_600 * SEC), "停了一小时");
        assertFalse(b.tryTake(21, 3_600 * SEC), "也只攒了一批，不会连发");
    }

    @Test
    void longRunAverageMatchesTheDailyLimit() {
        TokenBucket b = new TokenBucket(90_000, 21, 0);
        long taken = 0;
        for (long t = 0; t <= 86_400 * SEC; t += SEC / 10) {
            if (b.tryTake(21, t)) {
                taken += 21;
            }
        }
        // 每次凑满一批时多出来的零头会被桶的上限截掉，所以略少于 9 万（偏保守，不会超）
        assertTrue(taken <= 90_000 && taken > 90_000 * 0.99, "一天 " + taken);
    }

    @Test
    void zeroMeansUnlimited() {
        TokenBucket b = new TokenBucket(0, 21, 0);
        assertTrue(b.unlimited());
        assertTrue(b.tryTake(21, 0));
        assertEquals(0, b.nanosUntil(21, 0));
    }

    @Test
    void rejectsBadArguments() {
        assertThrows(IllegalArgumentException.class, () -> new TokenBucket(-1, 21, 0));
        assertThrows(IllegalArgumentException.class, () -> new TokenBucket(100, 0, 0));
        assertThrows(IllegalArgumentException.class, () -> new TokenBucket(100, 21, 0).tryTake(22, 0));
    }
}
