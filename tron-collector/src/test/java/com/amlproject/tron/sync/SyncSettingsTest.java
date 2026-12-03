package com.amlproject.tron.sync;

import com.amlproject.tron.config.AppConfig;
import org.junit.jupiter.api.Test;

import java.nio.file.Path;
import java.time.Duration;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class SyncSettingsTest {

    @Test
    void defaultsLoadAndFitTheZanFreeTier() {
        SyncSettings s = SyncSettings.from(AppConfig.load(Path.of("does-not-exist"), Map.of()));
        assertEquals(Duration.ofSeconds(3), s.pollInterval());
        assertFalse(s.backfillEnabled(), "默认不回填，要明确打开");
        assertEquals(88_509_840L, s.canaryBlock());
        // ZAN 免费：每月 1.5 亿 credits ÷ 30 credits/次 ÷ 31 天 ≈ 每天 161,290 次
        long tailPerDay = 2 * 28_800; // 每 3 秒一次 getnowblock + 一次回执
        assertTrue(tailPerDay + s.backfillRequestsPerDay() < 150_000_000L / 30 / 31,
                "跟块 + 回填要在免费额度以内并留余量");
    }

    @Test
    void backfillRangeCanBeAbsoluteOrRelative() {
        SyncSettings base = SyncSettings.from(AppConfig.load(Path.of("does-not-exist"), Map.of()));
        assertEquals(1_000, base.withBackfill(1_000, -1).backfillStart(5_000));
        assertEquals(4_000, base.withBackfill(-1, 1_000).backfillStart(5_000));
        assertEquals(0, base.withBackfill(-1, 9_000).backfillStart(5_000));
        assertThrows(IllegalArgumentException.class, () -> base.withBackfill(1_000, 1_000), "只能设一个");
    }

    @Test
    void rejectsBatchesTheNodeCannotServe() {
        SyncSettings base = SyncSettings.from(AppConfig.load(Path.of("does-not-exist"), Map.of()));
        assertThrows(IllegalArgumentException.class, () -> new SyncSettings(base.pollInterval(), 101,
                base.maxCatchUpBlocks(), -1, -1, 20, 100_000, 0, base.backfillRetryPause(), -1,
                base.canaryInterval(), 0, 10, base.storeBackoff(), base.statusInterval(), base.rollupInterval()));
        assertThrows(IllegalArgumentException.class, () -> new SyncSettings(Duration.ZERO, 100,
                base.maxCatchUpBlocks(), -1, -1, 20, 100_000, 0, base.backfillRetryPause(), -1,
                base.canaryInterval(), 0, 10, base.storeBackoff(), base.statusInterval(), base.rollupInterval()));
    }
}
