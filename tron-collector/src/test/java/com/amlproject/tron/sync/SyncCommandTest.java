package com.amlproject.tron.sync;

import com.amlproject.tron.config.AppConfig;
import org.junit.jupiter.api.Test;

import java.nio.file.Path;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class SyncCommandTest {

    private static final SyncSettings DEFAULTS =
            SyncSettings.from(AppConfig.load(Path.of("does-not-exist"), Map.of()));

    @Test
    void parsesOptions() {
        SyncCommand.Options o = SyncCommand.parse(new String[]{"sync", "--dry-run", "--backfill-from", "88,000,000",
                "--max-minutes", "3"});
        assertTrue(o.dryRun());
        assertEquals(88_000_000, o.backfillFrom());
        assertEquals(3L, o.maxMinutes());

        SyncCommand.Options plain = SyncCommand.parse(new String[]{"sync"});
        assertFalse(plain.dryRun());
        assertNull(plain.maxMinutes());
    }

    @Test
    void commandLineOverridesTheConfiguredBackfill() {
        SyncSettings configured = DEFAULTS.withBackfill(true, 1_000);
        assertFalse(SyncCommand.apply(configured, SyncCommand.parse(new String[]{"sync", "--no-backfill"})).backfill());
        assertEquals(5, SyncCommand.apply(configured,
                SyncCommand.parse(new String[]{"sync", "--backfill-from", "5"})).backfillFromBlock());
        assertEquals(1_000, SyncCommand.apply(configured, SyncCommand.parse(new String[]{"sync"})).backfillFromBlock(),
                "没给参数就用配置");
    }

    @Test
    void rejectsConflictingOrBadOptions() {
        assertThrows(IllegalArgumentException.class,
                () -> SyncCommand.parse(new String[]{"sync", "--no-backfill", "--backfill-from", "5"}));
        assertThrows(IllegalArgumentException.class,
                () -> SyncCommand.parse(new String[]{"sync", "--backfill-last", "5"}), "相对窗口已删掉，只能给绝对块号");
        assertThrows(IllegalArgumentException.class, () -> SyncCommand.parse(new String[]{"sync", "--max-minutes", "0"}));
        assertThrows(IllegalArgumentException.class, () -> SyncCommand.parse(new String[]{"sync", "--backfill-from"}));
        assertThrows(IllegalArgumentException.class, () -> SyncCommand.parse(new String[]{"sync", "--fast"}));
    }

    @Test
    void dryRunSinkParsesAndRemembersBlocks() {
        DryRunSink sink = new DryRunSink(com.amlproject.tron.node.HistoryCoverage.FULL);
        SyncFakes.FakeTicker t = new SyncFakes.FakeTicker();
        SyncFakes.FakeChain chain = new SyncFakes.FakeChain(t, 100);
        var b = com.amlproject.tron.node.BlockWithReceipts.of(chain.block(100), SyncFakes.FakeChain.receipts(100, true));
        BlockSink.WriteResult r = sink.write(java.util.List.of(b));
        assertEquals(2, r.transfers(), "一笔 TRX 转账 + 一笔内部 TRX 转账（TRC20 调用没有事件日志，不算）");
        assertEquals(100L, sink.maxCommitted().getAsLong());
        assertEquals(100L, sink.minCommitted().getAsLong());
        assertEquals(java.util.Set.of(100L), sink.committed(0, 1_000));
    }
}
