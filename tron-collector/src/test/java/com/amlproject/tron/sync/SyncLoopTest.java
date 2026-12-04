package com.amlproject.tron.sync;

import com.amlproject.tron.node.HistoryCoverage;
import com.amlproject.tron.node.NodeException;
import com.amlproject.tron.node.model.TransactionInfo;
import com.amlproject.tron.sync.SyncFakes.FakeChain;
import com.amlproject.tron.sync.SyncFakes.FakeSink;
import com.amlproject.tron.sync.SyncFakes.FakeTicker;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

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
        return new SyncSettings(Duration.ofSeconds(3), 20, 28_800, false, -1, 20, 100_000, 0,
                Duration.ofMinutes(5), Duration.ofMinutes(10), 0, "/proc/pressure/io", 1, -1, Duration.ofHours(1), 0, 10, Duration.ofSeconds(5),
                Duration.ofMinutes(1), Duration.ofHours(1));
    }

    /** 回填打开，额度不限：下界是库里最小的块和 from 里小的那个（from = -1 只看库）。 */
    private static SyncSettings backfill(long from) {
        return settings().withBackfill(true, from);
    }

    private static SyncSettings with(SyncSettings s, long requestsPerDay, long canary, int silence) {
        return new SyncSettings(s.pollInterval(), s.tailBatchBlocks(), s.maxCatchUpBlocks(), s.backfill(),
                s.backfillFromBlock(), s.backfillBatchBlocks(), s.sliceBlocks(), requestsPerDay, s.backfillRetryPause(),
                s.backfillMaxNodeLag(), s.backfillMaxIoPressure(), s.ioPressureFile(), s.backfillParallelRequests(), canary, s.canaryInterval(), silence, s.storeMaxAttempts(), s.storeBackoff(), s.statusInterval(),
                s.rollupInterval());
    }

    /** 硬盘压力（PSI）。默认一读就失败：没开压力检查（max-io-pressure = 0）时根本不该去读。 */
    private IoPressure io = () -> {
        throw new AssertionError("max-io-pressure = 0 时不该读硬盘压力");
    };

    private SyncLoop.Result run(SyncSettings s, Duration d) {
        return new SyncLoop(chain, sink, s, out, ticker, io).run(d);
    }

    /** 假链创建后过了几秒（假时间）。 */
    private long elapsedSeconds() {
        return (ticker.nanoTime() - chain.startNanos) / 1_000_000_000L;
    }

    private static SyncSettings tune(SyncSettings s, Duration maxNodeLag, double maxIoPressure, int parallel) {
        return new SyncSettings(s.pollInterval(), s.tailBatchBlocks(), s.maxCatchUpBlocks(), s.backfill(),
                s.backfillFromBlock(), s.backfillBatchBlocks(), s.sliceBlocks(), s.backfillRequestsPerDay(),
                s.backfillRetryPause(), maxNodeLag, maxIoPressure, "/fake/io.pressure", parallel, s.canaryBlock(),
                s.canaryInterval(), s.silenceBlocks(), s.storeMaxAttempts(), s.storeBackoff(), s.statusInterval(),
                s.rollupInterval());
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
        assertTrue(output().contains("下次不加这个参数启动就会补"), output());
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
    void aNodeErrorAtStartupStopsWithExitCode1() {
        chain.failNext = new NodeException("模拟：节点返回了看不懂的数据");

        SyncLoop.Result r = run(settings(), Duration.ofMinutes(1));

        assertEquals(1, r.exitCode(), "暂时性的：退出码 1，systemd 过一会儿再拉起");
        assertTrue(r.reason().contains("启动时节点出错") && r.reason().contains("看不懂"), r.reason());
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

        assertEquals(1, r.exitCode(), "暂时性的：库修好后 systemd 拉起来接着写");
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
        assertEquals(3, sink.rollups, "启动时、第 60、120 分钟各一次");
        assertTrue(output().contains("日汇总重算失败"), output());
    }

    @Test
    void theFirstRollupRunsRightAfterStartNotAnHourLater() {
        run(settings(), Duration.ofMinutes(5));

        // 服务器上每重启一次，日汇总就要多等一小时；一天重启两次，address_daily 就空了两个小时
        assertEquals(1, sink.rollups, "启动后马上算一次，不用等满 rollup-interval");
    }

    // ------------------------------------------------------------------ 回填

    @Test
    void backfillFillsOnlyTheMissingBlocksNewestFirst() {
        SyncSettings s = backfill(HEIGHT - 1_000);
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
        SyncSettings s = with(backfill(HEIGHT - 50_000), 8_640, -1, 0);
        chain.isBackfill = n -> n >= 0 && n < HEIGHT;

        run(s, Duration.ofHours(2));

        long allowed = 8_640L * 2 / 24;
        assertTrue(chain.backfillRequests <= allowed, "两小时最多 " + allowed + " 次，实际 " + chain.backfillRequests);
        assertTrue(chain.backfillRequests >= allowed - 21, "额度要用上: " + chain.backfillRequests);
    }

    @Test
    void restartingDoesNotGrantExtraBudget() {
        SyncSettings s = with(backfill(HEIGHT - 50_000), 8_640, -1, 0);
        chain.isBackfill = n -> n >= 0 && n < HEIGHT;

        // 每次跑 10 分钟就重启，重启 12 次（共 2 小时）
        for (int i = 0; i < 12; i++) {
            new SyncLoop(chain, sink, s, out, ticker).run(Duration.ofMinutes(10));
        }

        long allowed = 8_640L * 2 / 24;
        assertTrue(chain.backfillRequests <= allowed, "重启不能多给额度：两小时最多 " + allowed + "，实际 " + chain.backfillRequests);
        // 桶从空开始，每次重启丢掉不到一批的零头：10 分钟攒 60 个令牌，够 2 批（42 次）
        assertTrue(chain.backfillRequests >= 12 * 42, "重启后回填照常用额度: " + chain.backfillRequests);
    }

    @Test
    void backfillLowerBoundIsRaisedPastGenesisAndTheReceiptsBoundary() {
        chain.coverage = new HistoryCoverage(HEIGHT - 300, HEIGHT - 300);
        SyncSettings s = backfill(0);

        run(with(s, 0, -1, 0), Duration.ofMinutes(30));

        assertEquals(List.of(), sink.gaps(HEIGHT - 300, HEIGHT));
        assertFalse(sink.committed.contains(HEIGHT - 301), "边界之前不取");
        assertFalse(chain.receiptRequests.contains(0L), "创世块不取");
        assertTrue(output().contains("回填下界从 0 抬到 " + String.format("%,d", HEIGHT - 300)), output());
    }

    @Test
    void aStoreOutageWhileLookingForGapsPausesBackfillInsteadOfStopping() {
        sink.committedFailures = 2;
        SyncSettings s = with(backfill(HEIGHT - 100), 0, -1, 0);

        SyncLoop.Result r = run(s, Duration.ofMinutes(30));

        assertEquals(0, r.exitCode(), output());
        assertEquals(List.of(), sink.gaps(HEIGHT - 100, HEIGHT), output());
        assertTrue(output().contains("回填查提交记录失败"), output());
    }

    @Test
    void temporarilyMissingBlocksAreRetriedInTheNextPass() {
        chain.incompleteTimes.put(HEIGHT - 10, 1);
        SyncSettings s = with(backfill(HEIGHT - 100), 0, -1, 0);

        SyncLoop.Result r = run(s, Duration.ofMinutes(20));

        assertEquals(0, r.exitCode(), output());
        assertEquals(List.of(), sink.gaps(HEIGHT - 100, HEIGHT), output());
        assertTrue(output().contains("暂时取不到"), output());
        assertTrue(output().contains("回填完成"), output());
    }

    @Test
    void aBlockThatNeverComesIsRetriedEveryPauseWithoutStoppingAnything() {
        chain.alwaysIncomplete.add(HEIGHT - 10);
        SyncSettings s = with(backfill(HEIGHT - 100), 0, -1, 0);

        SyncLoop.Result r = run(s, Duration.ofMinutes(30));

        assertEquals(0, r.exitCode(), output());
        assertEquals(List.of(HEIGHT - 10), sink.gaps(HEIGHT - 100, HEIGHT));
        long tries = chain.receiptRequests.stream().filter(n -> n == HEIGHT - 10).count();
        assertTrue(tries >= 5 && tries <= 8, "每 5 分钟再试一次，不停也不狂试: " + tries);
        assertTrue(output().contains("暂时取不到"), output());
        assertTrue(sink.committed.last() > HEIGHT + 500, "跟块照常");
    }

    @Test
    void aReceiptsBoundaryConfiguredTooLowDoesNotBurnTheBudget() {
        // 现实：块 HEIGHT-1000 以前数据源没有回执；配置却说从创世块起都有
        chain.noReceiptsBelow = HEIGHT - 1_000;
        chain.isBackfill = n -> n >= 0 && n < HEIGHT;
        SyncSettings s = with(backfill(HEIGHT - 100_000), 0, -1, 0);

        run(s, Duration.ofHours(2));

        assertEquals(List.of(), sink.gaps(HEIGHT - 1_000, HEIGHT), "边界之后的照常补");
        long wasted = chain.receiptRequests.stream().filter(n -> n < HEIGHT - 1_000).count();
        // 连续 5 批全失败就暂停 5 分钟：两小时最多 25 次暂停 × 5 批 × 20 块
        long limit = (2 * 60 / 5 + 1) * SyncLoop.BACKFILL_FAILED_BATCH_LIMIT * 20L;
        assertTrue(wasted <= limit, "白费的请求有上限: " + wasted + " > " + limit);
        assertTrue(output().contains("回执边界配低了"), output());
    }

    // ------------------------------------------------------------------ 审查后补：缺口不能被孤立

    @Test
    void aGapLeftByTheCatchUpCapIsBackfilledEvenAcrossRestarts() {
        sink.commitRange(HEIGHT - 60_000, HEIGHT - 57_600); // 停机两天：落后 57,600 块，超过追块上限
        SyncSettings s = with(backfill(-1), 300_000, -1, 0);  // 每天 30 万次：半小时补不完，几小时能补完

        SyncLoop.Result first = run(s, Duration.ofMinutes(30));
        assertTrue(output().contains("中间的缺口由回填按额度补"), output());
        assertFalse(sink.gaps(HEIGHT - 57_600, HEIGHT).isEmpty(), "30 分钟补不完");
        ticker.advance(Duration.ofMinutes(1));
        SyncLoop.Result second = run(s, Duration.ofHours(6));

        assertEquals(0, first.exitCode(), output());
        assertEquals(0, second.exitCode(), output());
        assertEquals(List.of(), sink.gaps(HEIGHT - 60_000, sink.committed.last() + 1), "重启后接着补，补齐");
        assertEquals(List.of(), sink.writtenTwice());
        assertTrue(output().contains("回填完成"), output());
    }

    @Test
    void blocksIngestedByHandDuringDowntimeDoNotHideTheGapBelowThem() {
        sink.commitRange(HEIGHT - 5_000, HEIGHT - 4_000); // 上次 sync 停在这里
        sink.commitRange(HEIGHT - 20, HEIGHT);            // 停机期间有人跑了 ingest --count 20

        SyncLoop.Result r = run(backfill(-1), Duration.ofHours(1));

        assertEquals(0, r.exitCode(), output());
        assertEquals(List.of(), sink.gaps(HEIGHT - 5_000, HEIGHT), "停机缺口补上");
        assertEquals(List.of(), sink.writtenTwice());
    }

    @Test
    void backfillOnAnEmptyStoreHasNothingToDoUnlessToldWhereToStart() {
        SyncLoop.Result r = run(backfill(-1), Duration.ofMinutes(5));

        assertEquals(0, r.exitCode(), output());
        assertTrue(output().contains("没有要补的缺口"), output());
        assertEquals(HEIGHT, (long) sink.committed.first(), "只跟新块");
    }

    @Test
    void backfillFromExtendsTheRangeBelowTheLowestCommittedBlock() {
        sink.commitRange(HEIGHT - 100, HEIGHT - 50);
        sink.commitRange(HEIGHT - 20, HEIGHT);

        run(backfill(HEIGHT - 300), Duration.ofHours(1));

        assertEquals(List.of(), sink.gaps(HEIGHT - 300, HEIGHT), "下界取 --backfill-from 和库里最小块里小的那个");
    }

    @Test
    void aBackfillFromAboveTheLowestBlockDoesNotNarrowTheRange() {
        sink.commitRange(HEIGHT - 300, HEIGHT - 290);
        sink.commitRange(HEIGHT - 20, HEIGHT);

        run(backfill(HEIGHT - 100), Duration.ofHours(1));

        assertEquals(List.of(), sink.gaps(HEIGHT - 300, HEIGHT), "库里已有范围内的缺口照样补");
    }

    // ------------------------------------------------------------------ 审查后补：暂时的故障不该让 sync 停下

    @Test
    void aProviderOutageStallsTheTailButDoesNotStopIt() {
        chain.outageFrom = Duration.ofSeconds(4);
        chain.outageUntil = Duration.ofSeconds(24);

        SyncLoop.Result r = run(settings(), Duration.ofMinutes(5));

        assertEquals(0, r.exitCode(), output());
        assertEquals(List.of(), sink.gaps(HEIGHT, sink.committed.last() + 1), "卡住期间的块恢复后补上");
        assertTrue(sink.committed.last() >= chain.latest() - 1, "故障过后追上: " + sink.committed.last());
        assertTrue(output().contains("跟块恢复"), output());
    }

    @Test
    void aLongOutageIsPolledLessAndLessOften() {
        chain.outageFrom = Duration.ofSeconds(4);
        chain.outageUntil = Duration.ofHours(2);

        SyncLoop.Result r = run(settings(), Duration.ofHours(1));

        assertEquals(0, r.exitCode(), output());
        // 不退避的话每 3 秒问一次，一小时 1,200 次；退避到最多每分钟一次后约 60 次
        assertTrue(chain.requests <= 100, "卡住时要退避: " + chain.requests);
        assertTrue(output().contains("跟块卡了"), output());
    }

    @ParameterizedTest(name = "parallel-requests = {0}")
    @ValueSource(ints = {1, 4})
    void aNodeErrorOnAnOldBlockOnlyFailsThatBlockInBackfill(int parallel) {
        chain.nodeErrorReceipts.add(HEIGHT - 10);
        SyncSettings s = tune(with(backfill(HEIGHT - 100), 0, -1, 0), Duration.ZERO, 0, parallel);

        SyncLoop.Result r = run(s, Duration.ofMinutes(30));

        assertEquals(0, r.exitCode(), output());
        assertEquals(List.of(HEIGHT - 10), sink.gaps(HEIGHT - 100, HEIGHT), "其他块照常补");
        assertTrue(sink.committed.last() > HEIGHT + 500, "跟块照常");
    }

    @Test
    void aDataErrorInBackfillStopsOnlyBackfillAndTheStatusKeepsSayingWhy() {
        sink.poison.add(HEIGHT - 10);
        SyncSettings s = with(backfill(HEIGHT - 100), 0, -1, 0);

        SyncLoop.Result r = run(s, Duration.ofMinutes(30));

        assertEquals(0, r.exitCode(), output());
        assertTrue(sink.committed.last() > HEIGHT + 500, "跟块照常");
        String o = output();
        assertTrue(o.contains("⚠ 回填停止"), o);
        String lastStatus = o.substring(o.lastIndexOf("回填："));
        assertTrue(lastStatus.contains("解析器没见过"), "之后的状态行要一直带着停止原因: " + lastStatus);
    }

    @Test
    void aShortOutageInBackfillPausesItInsteadOfStoppingItForGood() {
        for (long n = HEIGHT - 100; n < HEIGHT; n++) {
            chain.incompleteTimes.put(n, 1); // 每块第一次都取不全：5 批连着失败
        }
        SyncSettings s = with(backfill(HEIGHT - 100), 0, -1, 0);

        SyncLoop.Result r = run(s, Duration.ofMinutes(30));

        assertEquals(0, r.exitCode(), output());
        assertEquals(List.of(), sink.gaps(HEIGHT - 100, HEIGHT), "暂停一会儿后再试，补齐: " + output());
    }

    @Test
    void failuresBetweenSuccessesDoNotCountAsInARow() {
        // 隔一批失败一批：失败从来不连续，不能触发「连续几批失败就暂停」
        for (long n = HEIGHT - 200; n < HEIGHT; n++) {
            if ((HEIGHT - 1 - n) / 20 % 2 == 0) {
                chain.incompleteTimes.put(n, 1);
            }
        }
        SyncSettings s = with(backfill(HEIGHT - 200), 0, -1, 0);

        run(s, Duration.ofMinutes(30));

        assertFalse(output().contains("批一个块都没取到"), output());
        assertEquals(List.of(), sink.gaps(HEIGHT - 200, HEIGHT), output());
    }

    @Test
    void storeRetriesDoubleTheWaitUpToOneMinute() {
        sink.unavailableTimes = 9;

        SyncLoop.Result r = run(settings(), Duration.ofMinutes(10));

        assertEquals(0, r.exitCode(), output());
        String o = output();
        assertTrue(o.contains("第 1 次），5 秒后"), o);
        assertTrue(o.contains("第 4 次），40 秒后"), o);
        assertTrue(o.contains("第 9 次），60 秒后"), "等待翻倍，最多 1 分钟: " + o);
    }

    // ------------------------------------------------------------------ 节点追块优先

    private static SyncSettings maxNodeLag(SyncSettings s, Duration lag) {
        return new SyncSettings(s.pollInterval(), s.tailBatchBlocks(), s.maxCatchUpBlocks(), s.backfill(),
                s.backfillFromBlock(), s.backfillBatchBlocks(), s.sliceBlocks(), s.backfillRequestsPerDay(),
                s.backfillRetryPause(), lag, s.backfillMaxIoPressure(), s.ioPressureFile(), s.backfillParallelRequests(),
                s.canaryBlock(), s.canaryInterval(), s.silenceBlocks(),
                s.storeMaxAttempts(), s.storeBackoff(), s.statusInterval(), s.rollupInterval());
    }

    @Test
    void backfillSendsNothingWhileTheNodeIsDaysBehindButTheTailKeepsGoing() {
        // 服务器上的节点现在就是这样：落后约 10 天，正在追
        chain.behindBlocksAt = t -> 288_000;
        long tip = HEIGHT - 288_000;
        sink.commitRange(tip - 100, tip);
        chain.isBackfill = n -> n >= 0 && n < tip - 100;

        SyncLoop.Result r = run(with(backfill(tip - 2_000), 0, -1, 0), Duration.ofHours(1));

        assertEquals(0, r.exitCode(), output());
        assertEquals(0, chain.backfillRequests, "节点追块时回填一个请求都不发");
        assertTrue(sink.committed.last() >= chain.latest() - 1, "跟块照常");
        assertTrue(output().contains("回填暂停：节点的最新固化块比现在晚 10.0 天"), output());
        String lastStatus = output().substring(output().lastIndexOf("回填："));
        assertTrue(lastStatus.contains("暂停中"), "状态行要一直说回填在等节点: " + lastStatus);
    }

    @Test
    void backfillPausesWhenTheNodeStallsAndResumesOnlyWhenItIsWellBack() {
        // 0–20 分钟正常；20–60 分钟节点卡住不长块（落后涨到 40 分钟）；之后以 3 倍速追，第 80 分钟追平
        chain.behindBlocksAt = t -> t < 1_200 ? 0 : t < 3_600 ? (t - 1_200) / 3 : Math.max(0, 800 - (t - 3_600) * 2 / 3);
        chain.isBackfill = n -> n >= 0 && n < HEIGHT;
        // 每天 8,640 次 = 每 210 秒一批：两小时补不完，整个过程回填都有活干
        SyncSettings s = with(backfill(HEIGHT - 50_000), 8_640, -1, 0);

        SyncLoop.Result r = run(s, Duration.ofHours(2));

        assertEquals(0, r.exitCode(), output());
        List<Long> t = chain.backfillRequestSeconds;
        assertTrue(t.stream().anyMatch(x -> x < 1_200), "节点正常时照常回填");
        // 第 1,800 秒落后超过 10 分钟；第 4,500 秒回到 10 分钟，第 4,650 秒回到 5 分钟（落后 100 块）
        assertEquals(List.of(), t.stream().filter(x -> x > 1_810 && x < 4_650).toList(),
                "落后超过 10 分钟就不发回填请求，回到 5 分钟以内才继续，不是一回到 10 分钟就继续: " + output());
        assertTrue(t.stream().anyMatch(x -> x >= 4_650), "节点追上后接着回填");
        assertTrue(output().contains("回填暂停") && output().contains("回填继续"), output());
        assertEquals(List.of(), sink.writtenTwice());
    }

    @Test
    void backfillAlsoWaitsWhenTheLastPollDidNotReachTheNode() {
        chain.outageFrom = Duration.ofMinutes(10);
        chain.outageUntil = Duration.ofMinutes(40);
        chain.isBackfill = n -> n >= 0 && n < HEIGHT;
        SyncSettings s = with(backfill(HEIGHT - 50_000), 8_640, -1, 0);

        SyncLoop.Result r = run(s, Duration.ofHours(1));

        assertEquals(0, r.exitCode(), output());
        List<Long> t = chain.backfillRequestSeconds;
        assertEquals(List.of(), t.stream().filter(x -> x > 605 && x < 2_400).toList(),
                "节点没回答时不发回填请求，不往出故障的节点上加压: " + output());
        assertTrue(t.stream().anyMatch(x -> x >= 2_400), "节点恢复后接着回填");
        assertTrue(output().contains("不知道它落后多少"), output());
    }

    @Test
    void aZeroLagLimitTurnsTheGuardOff() {
        chain.behindBlocksAt = t -> 288_000;
        long tip = HEIGHT - 288_000;
        sink.commitRange(tip - 100, tip);
        SyncSettings s = maxNodeLag(with(backfill(tip - 2_000), 0, -1, 0), Duration.ZERO);

        run(s, Duration.ofMinutes(30));

        assertEquals(List.of(), sink.gaps(tip - 2_000, tip), "关掉检查就照常回填");
        assertFalse(output().contains("回填暂停"), output());
    }

    // ------------------------------------------------------------------ 和节点追块一起跑：看硬盘压力，并行取回执

    @Test
    void backfillWaitsWhileTheDiskIsSaturatedButTheTailKeepsGoing() {
        io = () -> 45.0; // 2026-12-04 03:17 那次存储卡顿实测 full 80–90%
        sink.commitRange(HEIGHT - 100, HEIGHT);
        chain.isBackfill = n -> n >= 0 && n < HEIGHT - 100;
        // 节点落后的检查关掉：节点在追块，落后好几天，回填照样要跑
        SyncSettings s = tune(with(backfill(HEIGHT - 2_000), 0, -1, 0), Duration.ZERO, 25, 1);

        SyncLoop.Result r = run(s, Duration.ofHours(1));

        assertEquals(0, r.exitCode(), output());
        assertEquals(0, chain.backfillRequests, "硬盘卡着时回填一个请求都不发");
        assertTrue(sink.committed.last() >= chain.latest() - 1, "跟块照常");
        String lastStatus = output().substring(output().lastIndexOf("回填："));
        assertTrue(lastStatus.contains("硬盘压力 45.0%"), "状态行要说为什么停: " + lastStatus);
    }

    @Test
    void backfillPausesWhenTheDiskSaturatesAndResumesOnlyWellBelowTheLimit() {
        // 0–10 分钟 5%；10–30 分钟 40%（超过上限 25%）；30–40 分钟 20%（低于上限，但没回到一半 12.5% 以内）；之后 5%
        io = () -> {
            long t = elapsedSeconds();
            return t < 600 ? 5 : t < 1_800 ? 40 : t < 2_400 ? 20 : 5;
        };
        chain.isBackfill = n -> n >= 0 && n < HEIGHT;
        // 每天 8,640 次 = 每 210 秒一批：一小时补不完，整个过程回填都有活干
        SyncSettings s = tune(with(backfill(HEIGHT - 50_000), 8_640, -1, 0), Duration.ZERO, 25, 1);

        SyncLoop.Result r = run(s, Duration.ofHours(1));

        assertEquals(0, r.exitCode(), output());
        List<Long> t = chain.backfillRequestSeconds;
        assertTrue(t.stream().anyMatch(x -> x < 600), "硬盘不忙时照常回填");
        assertEquals(List.of(), t.stream().filter(x -> x > 600 && x < 2_400).toList(),
                "超过 25% 就停，回到 12.5% 以内才继续，不是一低于 25% 就继续: " + output());
        assertTrue(t.stream().anyMatch(x -> x >= 2_400), "压力下来后接着回填");
        assertTrue(output().contains("回填第一次因为硬盘压力暂停"), output());
        String lastStatus = output().substring(output().lastIndexOf("回填："));
        assertTrue(lastStatus.matches("(?s).*因硬盘压力暂停过 1 次，共 (29 分|30 分).*"), "停了约 30 分钟: " + lastStatus);
    }

    @Test
    void backfillStopsWhenThePressureFileCanNoLongerBeRead() {
        io = () -> {
            if (elapsedSeconds() >= 600) {
                throw new java.io.IOException("模拟：节点重启后它的 cgroup 目录没了");
            }
            return 5;
        };
        chain.isBackfill = n -> n >= 0 && n < HEIGHT;
        SyncSettings s = tune(with(backfill(HEIGHT - 50_000), 8_640, -1, 0), Duration.ZERO, 25, 1);

        SyncLoop.Result r = run(s, Duration.ofHours(1));

        assertEquals(0, r.exitCode(), "只停回填，跟块照常: " + output());
        assertEquals(List.of(), chain.backfillRequestSeconds.stream().filter(x -> x > 600).toList(),
                "读不到压力就不回填：没有刹车时不跑");
        assertTrue(output().contains("读不到硬盘压力") && output().contains("cgroup 目录没了"), output());
    }

    @Test
    void anUnreadablePressureFileAtStartupPausesOnlyBackfill() {
        // 节点服务停着时它的 cgroup 目录不在。退出的话 systemd 重试几次就放弃，跟块也跟着停，所以只停回填
        boolean[] nodeBack = {false};
        io = () -> {
            if (!nodeBack[0]) {
                throw new java.nio.file.NoSuchFileException("/fake/io.pressure");
            }
            return 5;
        };
        chain.isBackfill = n -> n >= 0 && n < HEIGHT;
        SyncSettings s = tune(with(backfill(HEIGHT - 100), 0, -1, 0), Duration.ZERO, 25, 1);

        SyncLoop.Result r = run(s, Duration.ofMinutes(10));

        assertEquals(0, r.exitCode(), output());
        assertEquals(0, chain.backfillRequests, "读不到就不回填");
        assertTrue(sink.committed.last() >= chain.latest() - 1, "跟块照常");
        assertTrue(output().contains("读不到硬盘压力") && output().contains("sync.backfill.io-pressure-file"), output());
        String lastStatus = output().substring(output().lastIndexOf("回填："));
        assertTrue(lastStatus.contains("读不到"), "状态行一直说原因: " + lastStatus);

        nodeBack[0] = true;
        run(s, Duration.ofMinutes(10));
        assertEquals(List.of(), sink.gaps(HEIGHT - 100, HEIGHT), "读得到了就接着补: " + output());
    }

    @Test
    void parallelBackfillKeepsSeveralReceiptRequestsInFlightButNoMoreThanConfigured() {
        chain.isBackfill = n -> n >= 0 && n < HEIGHT;
        chain.receiptsSleepMs = 20; // 真实时间：让并行的请求真的叠在一起
        SyncSettings s = tune(with(backfill(HEIGHT - 200), 0, -1, 0), Duration.ZERO, 0, 4);

        SyncLoop.Result r = run(s, Duration.ofMinutes(10));

        assertEquals(0, r.exitCode(), output());
        assertEquals(List.of(), sink.gaps(HEIGHT - 200, HEIGHT), "并行取，照样一块不缺");
        assertEquals(List.of(), sink.writtenTwice(), "每块只写一次");
        int max = chain.maxReceiptsInFlight.get();
        assertTrue(max >= 2 && max <= 4, "同时在路上的回执请求要 >1（真的并行）且 ≤ 4（不超过配置）: " + max);
    }

    @Test
    void inParallelBackfillABlockWhoseReceiptsAreIncompleteIsRetriedInTheNextPass() {
        chain.incompleteTimes.put(HEIGHT - 10, 1);
        chain.incompleteTimes.put(HEIGHT - 11, 1);
        SyncSettings s = tune(with(backfill(HEIGHT - 100), 0, -1, 0), Duration.ZERO, 0, 4);

        SyncLoop.Result r = run(s, Duration.ofMinutes(20));

        assertEquals(0, r.exitCode(), output());
        assertEquals(List.of(), sink.gaps(HEIGHT - 100, HEIGHT), output());
        assertEquals(List.of(), sink.writtenTwice());
        assertTrue(output().contains("2 块暂时取不到"), output());
        assertTrue(output().contains("回填完成"), output());
    }

    @Test
    void parallelBackfillFetchesABatchsBlocksAndItsReceiptsTogetherWithinTheSameLimit() {
        // 服务器实测：一批 100 块的取块要 1.3–1.5 秒，回执只要块号、不用等块，所以两者一起发；节点上同时的请求数不变
        chain.isBackfill = n -> n >= 0 && n < HEIGHT;
        chain.blocksSleepMs = 100;
        chain.receiptsSleepMs = 5;
        SyncSettings s = tune(with(backfill(HEIGHT - 300), 0, -1, 0), Duration.ZERO, 0, 4);

        SyncLoop.Result r = run(s, Duration.ofMinutes(10));

        assertEquals(0, r.exitCode(), output());
        assertEquals(List.of(), sink.gaps(HEIGHT - 300, HEIGHT), "一起取，照样一块不缺");
        assertEquals(List.of(), sink.writtenTwice(), "每块只写一次");
        assertTrue(chain.receiptsWhileBlocksInFlight.get() > 0, "取块还在路上时回执已经在取");
        int max = chain.maxRequestsInFlight.get();
        assertTrue(max >= 2 && max <= 4, "取块和取回执合计，同时在路上的请求 ≤ 4: " + max);
        assertTrue(output().contains("回填每批平均（最近 "), output());
    }

    @Test
    void whenAParallelBatchsBlocksCannotBeFetchedItsQueuedReceiptRequestsAreDroppedAndTheBatchIsRetried() {
        chain.isBackfill = n -> n >= 0 && n < HEIGHT;
        chain.receiptsSleepMs = 50;
        chain.backfillBlocksFailures = 1;
        SyncSettings s = tune(with(backfill(HEIGHT - 100), 0, -1, 0), Duration.ZERO, 0, 4);

        SyncLoop.Result r = run(s, Duration.ofMinutes(20));

        assertEquals(0, r.exitCode(), output());
        assertEquals(List.of(), sink.gaps(HEIGHT - 100, HEIGHT), "下一轮补上: " + output());
        assertEquals(List.of(), sink.writtenTwice());
        assertEquals(1, chain.failedBlockRanges.size());
        long[] failed = chain.failedBlockRanges.get(0);
        long size = failed[1] - failed[0];
        long receipts = chain.receiptRequests.stream().filter(n -> n >= failed[0] && n < failed[1]).count();
        // 重取时每块 1 次；失败那次最多是已经在路上的 3 个，排队的取消掉，不白发
        assertTrue(receipts >= size && receipts <= size + 4, "这批块的回执请求次数 " + receipts + "（一批 " + size + " 块）");
        assertTrue(output().contains(size + " 块暂时取不到") && output().contains("模拟：取块"), output());
    }

    @Test
    void theStatusLineShowsWhereABackfillBatchSpendsItsTime() {
        // 一个一个取，三步的用时才确定、互不相同：取块 1.4 秒，20 块回执各 10 毫秒，写库 0.3 秒
        chain.isBackfill = n -> n >= 0 && n < HEIGHT;
        chain.blocksFakeTime = Duration.ofMillis(1_400);
        chain.receiptsFakeTime = Duration.ofMillis(10);
        sink.onWrite = () -> ticker.advance(Duration.ofMillis(300));
        SyncSettings s = with(backfill(HEIGHT - 2_000), 0, -1, 0);

        run(s, Duration.ofMinutes(10));

        String line = output().lines().filter(l -> l.contains("回填每批平均")).findFirst().orElse("没有这一行");
        assertTrue(line.matches(".*最近 \\d+ 批，共 [\\d,]+ 块）：取块 1\\.40 秒，块和回执都到 1\\.60 秒，写库 0\\.30 秒"), line);
        long lines = output().lines().filter(l -> l.contains("回填每批平均")).count();
        long batches = output().lines().filter(l -> l.contains("回填每批平均"))
                .mapToLong(l -> Long.parseLong(l.replaceAll(".*最近 (\\d+) 批.*", "$1"))).sum();
        assertTrue(lines >= 2, "每个状态行各算各的: " + output());
        assertEquals(2_000 / 20, batches, "每批只算进一个状态行（打印后清零）");
    }

    // ------------------------------------------------------------------ 内部交易检查

    @Test
    void tailStopsWhenTheSourceStopsRecordingInternalTransactions() {
        chain.noInternalFrom = HEIGHT + 20;

        SyncLoop.Result r = run(with(settings(), 0, -1, 50), Duration.ofHours(1));

        assertEquals(3, r.exitCode(), "继续写会写坏数据：退出码 3，systemd 不再拉起，等人看");
        assertTrue(r.reason().contains("连续 50 个块"), r.reason());
        assertTrue(r.reason().contains(String.format("%,d", HEIGHT + 20)), "报出从哪块开始: " + r.reason());
        assertTrue(sink.committed.last() < HEIGHT + 80, "发现后马上停");
    }

    @Test
    void backfillStopsWhenItCrossesAnUnconfiguredInternalTxBoundary() {
        // ZAN 的情况：块 HEIGHT-300 以前没记内部交易，但配置漏了 node.history.internal-tx-from-block
        chain.noInternalBelow = HEIGHT - 300;
        SyncSettings s = with(backfill(HEIGHT - 2_000), 0, -1, 100);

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
        SyncSettings s = with(backfill(HEIGHT - 2_000), 0, -1, 100);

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

        assertEquals(3, r.exitCode(), "继续写会写坏数据：退出码 3，等人看");
        assertTrue(r.reason().contains("一条内部交易都没有"), r.reason());
        assertTrue(sink.committed.isEmpty());
    }

    @Test
    void canaryIsCheckedHourlyAndPrintsTheCountEachTime() {
        chain.canaryBlock = 1234;
        // 启动时 1 条，之后变成 2 条（比如服务商换成了开 featured 的后端）：条数打在日志里，人能看到
        chain.canaryReceiptsLater = List.of(FakeChain.receipts(1234, true).get(0),
                withTwoInternal(FakeChain.receipts(1234, true).get(1)));

        SyncLoop.Result r = run(with(settings(), 0, 1234, 0), Duration.ofMinutes(130));

        assertEquals(0, r.exitCode(), output());
        assertEquals(3, chain.canaryCalls, "启动时、第 60 分钟、第 120 分钟");
        assertTrue(output().contains("金丝雀块 1234：1 条内部交易"), output());
        assertTrue(output().contains("金丝雀块 1234：2 条内部交易"), output());
    }

    @Test
    void canaryWithEmptyReceiptsIsOnlyAWarning() {
        // 回执是空的：这时什么错的数据都写不进库（新块回执不全也会卡住），只是这次查不了
        chain.canaryBlock = 1234;
        chain.canaryReceipts = List.of();

        SyncLoop.Result r = run(with(settings(), 0, 1234, 0), Duration.ofHours(4));

        assertEquals(0, r.exitCode(), output());
        assertTrue(output().contains("这次取不到"), output());
        assertTrue(sink.committed.size() >= 4_700, "跟块照常（4 小时约 4,800 块）: " + sink.committed.size());
    }

    @Test
    void canaryWithPartialReceiptsIsRetriedLaterInsteadOfStopping() {
        chain.canaryBlock = 1234;
        chain.canaryReceipts = FakeChain.receipts(1234, true).subList(0, 1); // 少了带内部交易的那条

        SyncLoop.Result r = run(with(settings(), 0, 1234, 0), Duration.ofMinutes(5));

        assertEquals(0, r.exitCode(), output());
        assertTrue(output().contains("这次取不到"), output());
    }

    @Test
    void canaryAboveTheChainHeadIsAConfigError() {
        SyncLoop.Result r = run(with(settings(), 0, HEIGHT + 1_000, 0), Duration.ofMinutes(1));

        assertEquals(3, r.exitCode(), "配置错误重启也没用：退出码 3: " + output());
        assertTrue(r.reason().contains("配置错误"), r.reason());
    }

    @Test
    void canaryBeforeTheInternalTxBoundaryIsAConfigError() {
        chain.coverage = new HistoryCoverage(0, 61_639_105);

        SyncLoop.Result r = run(with(settings(), 0, 1234, 0), Duration.ofMinutes(1));

        assertEquals(3, r.exitCode(), "配置错误重启也没用：退出码 3");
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
