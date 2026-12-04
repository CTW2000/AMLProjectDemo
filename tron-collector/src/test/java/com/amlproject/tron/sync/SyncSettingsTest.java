package com.amlproject.tron.sync;

import com.amlproject.tron.config.AppConfig;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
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
        assertTrue(s.backfill(), "默认补库里已有范围内的缺口");
        assertEquals(-1, s.backfillFromBlock(), "默认不往库里最小的块以下扩");
        assertEquals(20, s.tailBatchBlocks(), "一批 20 块约 10 MB，30 秒的请求超时里取得完");
        assertEquals(88_509_840L, s.canaryBlock());
        // ZAN 免费：每月 1.5 亿 credits ÷ 30 credits/次 ÷ 31 天 ≈ 每天 161,290 次。
        // 跟块每块 ≤ 2.05 次请求是 SyncLoopTest.whenCaughtUpEachNewBlockCostsAboutTwoRequests 量出来的
        // （假链的 getnowblock 和真客户端固化模式一样是 1 次，见 HttpTronNodeClientTest）；Mac 上实测合计每天约 7.8 万次
        long tailPerDay = (long) (2.05 * 28_800);
        assertTrue(tailPerDay + s.backfillRequestsPerDay() < 150_000_000L / 30 / 31,
                "跟块 + 回填要在免费额度以内并留余量");
    }

    @Test
    void commandLineCanTurnBackfillOffOrExtendIt() {
        SyncSettings base = SyncSettings.from(AppConfig.load(Path.of("does-not-exist"), Map.of()));
        assertFalse(base.withBackfill(false, -1).backfill());
        assertEquals(1_000, base.withBackfill(true, 1_000).backfillFromBlock());
        assertThrows(IllegalArgumentException.class, () -> base.withBackfill(true, -2));
    }

    @Test
    void rejectsBatchesTheNodeCannotServe() {
        SyncSettings base = SyncSettings.from(AppConfig.load(Path.of("does-not-exist"), Map.of()));
        assertThrows(IllegalArgumentException.class, () -> new SyncSettings(base.pollInterval(), 101,
                base.maxCatchUpBlocks(), false, -1, 20, 100_000, 0, base.backfillRetryPause(), base.backfillMaxNodeLag(), -1,
                base.canaryInterval(), 0, 10, base.storeBackoff(), base.statusInterval(), base.rollupInterval()));
        assertThrows(IllegalArgumentException.class, () -> new SyncSettings(Duration.ZERO, 100,
                base.maxCatchUpBlocks(), false, -1, 20, 100_000, 0, base.backfillRetryPause(), base.backfillMaxNodeLag(), -1,
                base.canaryInterval(), 0, 10, base.storeBackoff(), base.statusInterval(), base.rollupInterval()));
    }

    @Test
    void backfillPausesWhenTheNodeIsTenMinutesBehindByDefaultAndZeroTurnsItOff(@TempDir Path dir) throws Exception {
        SyncSettings base = SyncSettings.from(AppConfig.load(Path.of("does-not-exist"), Map.of()));
        assertEquals(Duration.ofMinutes(10), base.backfillMaxNodeLag());
        Path local = Files.writeString(dir.resolve("local.properties"), "sync.backfill.max-node-lag-ms=0\n");
        SyncSettings off = SyncSettings.from(AppConfig.load(local, Map.of()));
        assertEquals(Duration.ZERO, off.backfillMaxNodeLag(), "0 = 不检查，要能配");
        assertThrows(IllegalArgumentException.class, () -> new SyncSettings(base.pollInterval(), 20,
                base.maxCatchUpBlocks(), false, -1, 20, 100_000, 0, base.backfillRetryPause(), Duration.ofMillis(-1), -1,
                base.canaryInterval(), 0, 10, base.storeBackoff(), base.statusInterval(), base.rollupInterval()));
    }
}
