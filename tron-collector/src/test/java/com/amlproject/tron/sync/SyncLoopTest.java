package com.amlproject.tron.sync;

import com.amlproject.tron.node.HistoryCoverage;
import com.amlproject.tron.node.NodeException;
import com.amlproject.tron.node.model.TransactionInfo;
import com.amlproject.tron.sync.SyncFakes.FakeChain;
import com.amlproject.tron.sync.SyncFakes.FakeSink;
import com.amlproject.tron.sync.SyncFakes.FakeTicker;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class SyncLoopTest {

    private static final long HEIGHT = 88_000_000L;

    private final FakeTicker ticker = new FakeTicker();
    private final FakeChain chain = new FakeChain(ticker, HEIGHT);
    private final FakeSink sink = new FakeSink();
    private final ByteArrayOutputStream buf = new ByteArrayOutputStream();
    private final PrintStream out = new PrintStream(buf, true, StandardCharsets.UTF_8);

    /** 测试默认：不回填、不查金丝雀块、不查内部交易，其他同正式默认值。 */
    private static SyncSettings settings() {
        return new SyncSettings(Duration.ofSeconds(3), 100, 28_800, -1, -1, 20, 100_000, 0,
                Duration.ofMinutes(5), -1, Duration.ofHours(1), 0, 10, Duration.ofSeconds(5),
                Duration.ofMinutes(1), Duration.ofHours(1));
    }

    private static SyncSettings with(SyncSettings s, long requestsPerDay, long canary, int silence) {
        return new SyncSettings(s.pollInterval(), s.tailBatchBlocks(), s.maxCatchUpBlocks(), s.backfillFromBlock(),
                s.backfillLastBlocks(), s.backfillBatchBlocks(), s.sliceBlocks(), requestsPerDay, s.backfillRetryPause(),
                canary, s.canaryInterval(), silence, s.storeMaxAttempts(), s.storeBackoff(), s.statusInterval(),
                s.rollupInterval());
    }

    private SyncLoop.Result run(SyncSettings s, Duration d) {
        return new SyncLoop(chain, sink, s, out, ticker).run(d);
    }

    private String output() {
        return buf.toString(StandardCharsets.UTF_8);
    }

    // ------------------------------------------------------------------ 跟新块

    @Test
    void freshStoreStartsAtTheLatestBlockAndKeepsUpWithoutGaps() {
        SyncLoop.Result r = run(settings(), Duration.ofMinutes(10));

        assertEquals(0, r.exitCode(), output());
        long last = sink.committed.last();
        assertEquals(HEIGHT, (long) sink.committed.first(), "空库从启动时的最新固化块开始");
        assertTrue(last >= chain.latest() - 1, "一直跟到最新块附近: " + last + " vs " + chain.latest());
        assertEquals(List.of(), sink.gaps(HEIGHT, last + 1), "中间不能有缺口");
        assertEquals(List.of(), sink.writtenTwice(), "每块只写一次");
    }

    @Test
    void whenCaughtUpEachNewBlockCostsAboutTwoRequests() {
        run(settings(), Duration.ofHours(1));

        long blocks = sink.committed.size();
        assertTrue(blocks >= 1199, "一小时约 1200 块: " + blocks);
        // 每次轮询：getnowblock 1 次（顺带拿到块本身）+ 新块的回执 1 次；不再单独 getblockbynum
        double perBlock = (double) chain.requests / blocks;
        assertTrue(perBlock <= 2.05, "每块请求数 " + perBlock);
        assertEquals(0, chain.getBlockCalls, "追上以后最新块直接用 getnowblock 带回来的");
    }

    @Test
    void resumesRightAfterTheHighestCommittedBlock() {
        sink.commitRange(HEIGHT - 500, HEIGHT - 50);

        run(settings(), Duration.ofMinutes(2));

        assertEquals(List.of(), sink.writtenTwice());
        assertEquals(List.of(), sink.gaps(HEIGHT - 500, sink.committed.last() + 1), "落后的 50 块补上，然后接着跟");
        assertTrue(output().contains("接着跟"), output());
    }

    @Test
    void farBehindStartsAtTheLatestBlockAndLeavesTheGapToBackfill() {
        sink.commitRange(HEIGHT - 40_000, HEIGHT - 39_000);

        run(settings(), Duration.ofMinutes(1));

        assertFalse(sink.committed.contains(HEIGHT - 38_999), "超过 1 天的落后不由跟块一口气补");
        assertTrue(sink.committed.contains(HEIGHT), "直接从最新块开始跟");
        assertTrue(output().contains("回填没开，这段会一直缺"), output());
    }

    @Test
    void neverSkipsABlockWhoseReceiptsAreIncomplete() {
        chain.incompleteTimes.put(HEIGHT + 5, 4);

        run(settings(), Duration.ofMinutes(3));

        assertEquals(List.of(), sink.gaps(HEIGHT, sink.committed.last() + 1), "卡住的块重取成功后才往后写");
        assertTrue(sink.committed.last() > HEIGHT + 5);
        assertTrue(output().contains("跟块恢复"), output());
    }

    @Test
    void reportsATailStuckOnOneBlock() {
        chain.alwaysIncomplete.add(HEIGHT + 3);

        SyncLoop.Result r = run(settings(), Duration.ofMinutes(3));

        assertEquals(0, r.exitCode(), "暂时取不到不是要停的错");
        assertEquals(HEIGHT + 2, (long) sink.committed.last(), "停在卡住的块前面，绝不跳过");
        assertTrue(output().contains("跟块卡了"), output());
    }

    @Test
    void nodeErrorStopsWithExitCode1() {
        chain.failNext = new NodeException("模拟：节点返回了看不懂的数据");

        SyncLoop.Result r = run(settings(), Duration.ofMinutes(1));

        assertEquals(1, r.exitCode());
        assertTrue(r.reason().contains("节点出错") && r.reason().contains("看不懂"), r.reason());
        assertTrue(sink.committed.isEmpty());
    }

    @Test
    void worksWhenTheMonotonicClockIsNegative() {
        // System.nanoTime() 的起点是任意的，可以是负数；「不检查」不能靠 Long.MAX_VALUE 当截止时间（相减会溢出）
        FakeTicker t = new FakeTicker();
        t.nanos = -5_000_000_000_000L;
        FakeChain c = new FakeChain(t, HEIGHT);
        FakeSink k = new FakeSink();

        SyncLoop.Result r = new SyncLoop(c, k, settings(), out, t).run(Duration.ofMinutes(2));

        assertEquals(0, r.exitCode(), output());
        assertFalse(c.receiptRequests.contains(-1L), "金丝雀块关着（-1），不能去取块 -1 的回执");
        assertTrue(k.committed.size() >= 39, "两分钟约 40 块: " + k.committed.size());
    }

    @Test
    void stopRequestEndsTheLoopCleanly() {
        SyncLoop loop = new SyncLoop(chain, sink, settings(), out, ticker);
        loop.requestStop();

        SyncLoop.Result r = loop.run(null);

        assertEquals(0, r.exitCode());
        assertTrue(r.reason().contains("停止信号"), r.reason());
    }

    // ------------------------------------------------------------------ 写库

    @Test
    void storeOutageRetriesTheSameBatchThenGoesOn() {
        sink.unavailableTimes = 3;

        SyncLoop.Result r = run(settings(), Duration.ofMinutes(5));

        assertEquals(0, r.exitCode(), output());
        assertEquals(List.of(), sink.gaps(HEIGHT, sink.committed.last() + 1));
        assertEquals(List.of(), sink.writtenTwice());
        assertTrue(output().contains("整批重写"), output());
    }

    @Test
    void storeOutageThatLastsStopsWithExitCode1() {
        sink.unavailableTimes = 100;

        SyncLoop.Result r = run(settings(), Duration.ofHours(1));

        assertEquals(1, r.exitCode());
        assertTrue(r.reason().contains("写库连续 10 次失败"), r.reason());
        assertTrue(sink.committed.isEmpty());
    }

    @Test
    void blocksWrittenByAnotherSourceAreReported() {
        sink.otherSource.add(HEIGHT + 2);

        run(settings(), Duration.ofMinutes(1));

        assertTrue(output().contains("别的数据源写过"), output());
        assertTrue(output().contains("1 块因别的数据源写过而跳过"), output());
    }

    @Test
    void rollupRunsHourlyAndAFailureDoesNotStopIngestion() {
        sink.rollupFailure = new IllegalStateException("模拟：某天明细行数和块表对不上");

        SyncLoop.Result r = run(settings(), Duration.ofMinutes(130));

        assertEquals(0, r.exitCode(), output());
        assertEquals(2, sink.rollups, "第 60、120 分钟各一次");
        assertTrue(output().contains("日汇总重算失败"), output());
    }

    // ------------------------------------------------------------------ 回填

    @Test
    void backfillFillsOnlyTheMissingBlocksNewestFirst() {
        SyncSettings s = settings().withBackfill(-1, 1_000);
        sink.commitRange(HEIGHT - 1_000, HEIGHT - 900);
        sink.commitRange(HEIGHT - 500, HEIGHT - 450);
        sink.commitRange(HEIGHT - 3, HEIGHT);
        chain.isBackfill = n -> n >= 0 && n < HEIGHT;

        SyncLoop.Result r = run(with(s, 0, -1, 0), Duration.ofHours(1));

        assertEquals(0, r.exitCode(), output());
        assertEquals(List.of(), sink.gaps(HEIGHT - 1_000, HEIGHT), "回填范围补齐");
        assertEquals(List.of(), sink.writtenTwice(), "已提交的块一个都没重写");
        assertTrue(output().contains("回填完成"), output());
        // 从新往旧：回填的批按起点递减
        List<long[]> backfillBatches = sink.batches.stream().filter(b -> b[1] < HEIGHT - 3).toList();
        for (int i = 1; i < backfillBatches.size(); i++) {
            assertTrue(backfillBatches.get(i)[0] < backfillBatches.get(i - 1)[0], "从新往旧");
        }
    }

    @Test
    void backfillStaysWithinTheDailyRequestBudget() {
        // 每天 8,640 次 = 每秒 0.1 次；一批 20 块要 21 次请求
        SyncSettings s = with(settings().withBackfill(HEIGHT - 50_000, -1), 8_640, -1, 0);
        chain.isBackfill = n -> n >= 0 && n < HEIGHT;

        run(s, Duration.ofHours(2));

        long allowed = 8_640L * 2 / 24;
        assertTrue(chain.backfillRequests <= allowed, "两小时最多 " + allowed + " 次，实际 " + chain.backfillRequests);
        assertTrue(chain.backfillRequests >= allowed - 21, "额度要用上: " + chain.backfillRequests);
    }

    @Test
    void restartingDoesNotGrantExtraBudget() {
        SyncSettings s = with(settings().withBackfill(HEIGHT - 50_000, -1), 8_640, -1, 0);
        chain.isBackfill = n -> n >= 0 && n < HEIGHT;

        // 每次跑 3 分钟就重启，重启 20 次（共 1 小时）
        for (int i = 0; i < 20; i++) {
            new SyncLoop(chain, sink, s, out, ticker).run(Duration.ofMinutes(3));
        }

        long allowed = 8_640L / 24;
        assertTrue(chain.backfillRequests <= allowed, "重启不能多给额度：一小时最多 " + allowed + "，实际 " + chain.backfillRequests);
    }

    @Test
    void backfillStartIsRaisedPastGenesisAndTheReceiptsBoundary() {
        chain.coverage = new HistoryCoverage(HEIGHT - 300, HEIGHT - 300);
        SyncSettings s = settings().withBackfill(0, -1);

        run(with(s, 0, -1, 0), Duration.ofMinutes(30));

        assertEquals(List.of(), sink.gaps(HEIGHT - 300, HEIGHT));
        assertFalse(sink.committed.contains(HEIGHT - 301), "边界之前不取");
        assertFalse(chain.receiptRequests.contains(0L), "创世块不取");
        assertTrue(output().contains("回填起点从 0 抬到 " + String.format("%,d", HEIGHT - 300)), output());
    }

    @Test
    void aStoreOutageWhileLookingForGapsPausesBackfillInsteadOfStopping() {
        sink.committedFailures = 2;
        SyncSettings s = with(settings().withBackfill(-1, 100), 0, -1, 0);

        SyncLoop.Result r = run(s, Duration.ofMinutes(30));

        assertEquals(0, r.exitCode(), output());
        assertEquals(List.of(), sink.gaps(HEIGHT - 100, HEIGHT), output());
        assertTrue(output().contains("回填查提交记录失败"), output());
    }

    @Test
    void temporarilyMissingBlocksAreRetriedInTheNextPass() {
        chain.incompleteTimes.put(HEIGHT - 10, 1);
        SyncSettings s = with(settings().withBackfill(-1, 100), 0, -1, 0);

        SyncLoop.Result r = run(s, Duration.ofMinutes(20));

        assertEquals(0, r.exitCode(), output());
        assertEquals(List.of(), sink.gaps(HEIGHT - 100, HEIGHT), output());
        assertTrue(output().contains("暂时取不到"), output());
        assertTrue(output().contains("回填完成"), output());
    }

    @Test
    void aBlockThatNeverComesStopsBackfillButNotTheTail() {
        chain.alwaysIncomplete.add(HEIGHT - 10);
        SyncSettings s = with(settings().withBackfill(-1, 100), 0, -1, 0);

        SyncLoop.Result r = run(s, Duration.ofMinutes(30));

        assertEquals(0, r.exitCode(), output());
        assertEquals(List.of(HEIGHT - 10), sink.gaps(HEIGHT - 100, HEIGHT));
        assertTrue(output().contains("一个块也没写进去"), output());
        assertTrue(sink.committed.last() > HEIGHT + 500, "跟块照常");
    }

    @Test
    void aReceiptsBoundaryConfiguredTooLowDoesNotBurnTheBudget() {
        // 现实：块 HEIGHT-1000 以前数据源没有回执；配置却说从创世块起都有
        chain.noReceiptsBelow = HEIGHT - 1_000;
        chain.isBackfill = n -> n >= 0 && n < HEIGHT;
        SyncSettings s = with(settings().withBackfill(HEIGHT - 100_000, -1), 0, -1, 0);

        run(s, Duration.ofHours(2));

        assertEquals(List.of(), sink.gaps(HEIGHT - 1_000, HEIGHT), "边界之后的照常补");
        long wasted = chain.receiptRequests.stream().filter(n -> n < HEIGHT - 1_000).count();
        assertTrue(wasted <= SyncLoop.BACKFILL_FAILED_BATCH_LIMIT * 20, "连续几批全失败就停，白费的请求有上限: " + wasted);
        assertTrue(output().contains("回执边界配低了"), output());
    }

    // ------------------------------------------------------------------ 内部交易检查

    @Test
    void tailStopsWhenTheSourceStopsRecordingInternalTransactions() {
        chain.noInternalFrom = HEIGHT + 20;

        SyncLoop.Result r = run(with(settings(), 0, -1, 50), Duration.ofHours(1));

        assertEquals(1, r.exitCode());
        assertTrue(r.reason().contains("连续 50 个块"), r.reason());
        assertTrue(r.reason().contains(String.format("%,d", HEIGHT + 20)), "报出从哪块开始: " + r.reason());
        assertTrue(sink.committed.last() < HEIGHT + 80, "发现后马上停");
    }

    @Test
    void backfillStopsWhenItCrossesAnUnconfiguredInternalTxBoundary() {
        // ZAN 的情况：块 HEIGHT-300 以前没记内部交易，但配置漏了 node.history.internal-tx-from-block
        chain.noInternalBelow = HEIGHT - 300;
        SyncSettings s = with(settings().withBackfill(-1, 2_000), 0, -1, 100);

        SyncLoop.Result r = run(s, Duration.ofHours(1));

        assertEquals(0, r.exitCode(), "只停回填，跟块照常: " + output());
        assertTrue(output().contains("node.history.internal-tx-from-block"), output());
        assertTrue(sink.committed.first() >= HEIGHT - 300 - 100 - 20, "越过边界 100 块左右就停: " + sink.committed.first());
        assertTrue(sink.committed.last() > HEIGHT + 1_000, "跟块照常");
    }

    @Test
    void internalTxCheckIgnoresBlocksTheConfigSaysAreNotRecorded() {
        chain.noInternalBelow = HEIGHT - 300;
        chain.coverage = new HistoryCoverage(0, HEIGHT - 300);
        SyncSettings s = with(settings().withBackfill(-1, 2_000), 0, -1, 100);

        run(s, Duration.ofHours(1));

        assertEquals(List.of(), sink.gaps(HEIGHT - 2_000, HEIGHT), "配置写明了边界，边界之前没有内部交易是已知的");
        assertTrue(output().contains("回填完成"), output());
    }

    @Test
    void canaryWithInternalTransactionsPassesAtStartup() {
        chain.canaryBlock = 1234;
        run(with(settings(), 0, 1234, 0), Duration.ofSeconds(10));
        assertTrue(output().contains("金丝雀块 1234：1 条内部交易"), output());
    }

    @Test
    void canaryWithoutInternalTransactionsStopsBeforeWritingAnything() {
        chain.canaryBlock = 1234;
        chain.canaryReceipts = FakeChain.receipts(1234, false);

        SyncLoop.Result r = run(with(settings(), 0, 1234, 0), Duration.ofMinutes(5));

        assertEquals(1, r.exitCode());
        assertTrue(r.reason().contains("一条内部交易都没有"), r.reason());
        assertTrue(sink.committed.isEmpty());
    }

    @Test
    void canaryIsCheckedHourlyAndAChangedCountIsOnlyAWarning() {
        chain.canaryBlock = 1234;
        // 启动时 1 条，之后变成 2 条（比如服务商换成了开 featured 的后端）
        chain.canaryReceiptsLater = List.of(FakeChain.receipts(1234, true).get(0),
                withTwoInternal(FakeChain.receipts(1234, true).get(1)));

        SyncLoop.Result r = run(with(settings(), 0, 1234, 0), Duration.ofMinutes(130));

        assertEquals(0, r.exitCode(), output());
        assertEquals(3, chain.canaryCalls, "启动时、第 60 分钟、第 120 分钟");
        assertTrue(output().contains("从 1 条变成 2 条"), output());
    }

    @Test
    void canaryWithEmptyReceiptsIsToleratedTwiceThenStops() {
        chain.canaryBlock = 1234;
        chain.canaryReceipts = List.of();

        SyncLoop.Result r = run(with(settings(), 0, 1234, 0), Duration.ofHours(4));

        assertEquals(1, r.exitCode());
        assertTrue(r.reason().contains("连续 3 次回执是空的"), r.reason());
        assertTrue(sink.committed.size() >= 2_000, "前两次只警告，跟块照常（两小时约 2,400 块）: " + sink.committed.size());
    }

    @Test
    void canaryBeforeTheInternalTxBoundaryIsAConfigError() {
        chain.coverage = new HistoryCoverage(0, 61_639_105);

        SyncLoop.Result r = run(with(settings(), 0, 1234, 0), Duration.ofMinutes(1));

        assertEquals(1, r.exitCode());
        assertTrue(r.reason().contains("配置错误"), r.reason());
    }

    private static TransactionInfo withTwoInternal(TransactionInfo i) {
        var one = i.internalTransactions().get(0);
        return new TransactionInfo(i.txId(), i.blockNumber(), i.blockTimestampMs(), i.feeSun(), i.failed(),
                i.receiptResult(), i.contractAddress(), i.logs(), List.of(one, one));
    }

    // ------------------------------------------------------------------ 进度

    @Test
    void statusShowsLagRequestRateAndInternalTxStats() {
        run(with(settings(), 0, -1, 0), Duration.ofMinutes(3));
        String o = output();
        assertTrue(o.contains("跟块：已写到"), o);
        assertTrue(o.contains("每天约"), o);
        assertTrue(o.contains("块有内部交易"), o);
    }
}
