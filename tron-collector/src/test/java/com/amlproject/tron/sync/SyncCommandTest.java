package com.amlproject.tron.sync;

import com.amlproject.tron.config.AppConfig;
import org.junit.jupiter.api.Test;

import java.nio.file.Path;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;

class SyncCommandTest {

    private static final SyncSettings DEFAULTS =
            SyncSettings.from(AppConfig.load(Path.of("does-not-exist"), Map.of()));

    // 命令行参数怎么解析，在 AppCliTest 里测；这里只测解析出的选项怎么覆盖配置

    @Test
    void commandLineOverridesTheConfiguredBackfill() {
        SyncSettings configured = DEFAULTS.withBackfill(true, 1_000);
        assertFalse(SyncCommand.apply(configured, new SyncCommand.Options(false, -1, true, null)).backfill());
        assertEquals(5, SyncCommand.apply(configured, new SyncCommand.Options(false, 5, false, null)).backfillFromBlock());
        assertEquals(1_000, SyncCommand.apply(configured, new SyncCommand.Options(false, -1, false, null)).backfillFromBlock(),
                "没给参数就用配置");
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
