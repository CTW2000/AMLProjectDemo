package com.amlproject.tron.sync;

import com.amlproject.tron.node.BlockWithReceipts;
import com.amlproject.tron.store.ClickHouseClient;
import com.amlproject.tron.store.ClickHouseWriter;
import com.amlproject.tron.store.Schema;
import com.amlproject.tron.store.WriterLock;
import com.amlproject.tron.sync.SyncFakes.FakeChain;
import com.amlproject.tron.sync.SyncFakes.FakeTicker;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * sync 连真的 ClickHouse：跟块 + 回填 + 日汇总一起跑，查库确认每个块恰好一份、中间没有缺口。
 * 和阶段 2 的连库测试一样，设置了 CLICKHOUSE_URL 才运行（用法见 store 包的 ClickHouseIntegrationTest）。
 * 计数一律不加 FINAL：重复的行在合并前都查得到，计数对得上才说明真的没写重复。
 */
@EnabledIfEnvironmentVariable(named = "CLICKHOUSE_URL", matches = ".+")
class SyncClickHouseIntegrationTest {

    private static final long HEIGHT = 88_000_000L;

    private ClickHouseClient ch;
    private final FakeTicker ticker = new FakeTicker();
    private final FakeChain chain = new FakeChain(ticker, HEIGHT);
    private final ByteArrayOutputStream buf = new ByteArrayOutputStream();
    private final PrintStream out = new PrintStream(buf, true, StandardCharsets.UTF_8);

    @TempDir
    Path lockDir;

    @BeforeEach
    void createDatabase() {
        String db = "tron_sync_test_" + UUID.randomUUID().toString().replace("-", "").substring(0, 12);
        ch = new ClickHouseClient(new ClickHouseClient.Settings(System.getenv("CLICKHOUSE_URL"),
                Optional.ofNullable(System.getenv("CLICKHOUSE_USER")).orElse("default"),
                System.getenv("CLICKHOUSE_PASSWORD"), db, Duration.ofSeconds(10), Duration.ofSeconds(120)));
        Schema.apply(ch);
        // 块时间间隔放大到 2 分钟：一天 720 块，几千个块就能跨几天，日汇总有完整的天可算
        chain.blockSpacingMs = 120_000;
    }

    @AfterEach
    void dropDatabase() {
        ch.execute("DROP DATABASE IF EXISTS " + ch.database());
        ch.close();
    }

    private ClickHouseSink sink() throws Exception {
        return new ClickHouseSink(ch, "test-source", chain.historyCoverage(),
                WriterLock.acquire(lockDir, ch.database()), out);
    }

    /** @param backfillFrom 回填往下补到哪个块 */
    private static SyncSettings settings(long backfillFrom) {
        return new SyncSettings(Duration.ofSeconds(3), 20, 28_800, true, backfillFrom, 50, 1_000, 0,
                Duration.ofMinutes(5), Duration.ofMinutes(10), 0, "/proc/pressure/io", 1, -1, Duration.ofHours(1), 200, 3, Duration.ofSeconds(5),
                Duration.ofMinutes(1), Duration.ofMinutes(10));
    }

    private long q(String sql) {
        return ch.queryLong(sql.replace("$db", ch.database()));
    }

    private String output() {
        return buf.toString(StandardCharsets.UTF_8);
    }

    @Test
    void tailAndBackfillWriteEveryBlockExactlyOnceAndDailyRollupsFollow() throws Exception {
        SyncLoop.Result r;
        try (ClickHouseSink sink = sink()) {
            r = new SyncLoop(chain, sink, settings(HEIGHT - 2_000), out, ticker).run(Duration.ofMinutes(30));
        }

        assertEquals(0, r.exitCode(), output());
        long rows = q("SELECT count() FROM $db.blocks");
        long distinct = q("SELECT uniqExact(block_number) FROM $db.blocks");
        long lo = q("SELECT min(block_number) FROM $db.blocks");
        long hi = q("SELECT max(block_number) FROM $db.blocks");
        assertEquals(HEIGHT - 2_000, lo, "回填到了起点: " + output());
        try (ClickHouseSink sink = sink()) {
            assertEquals(lo, sink.minCommitted().getAsLong());
            assertEquals(hi, sink.maxCommitted().getAsLong());
            assertEquals(distinct, sink.committed(lo, hi + ClickHouseWriter.MAX_RANGE).size(), "超过一次能查的范围时分段查");
        }
        assertTrue(hi >= HEIGHT + 590, "跟块跑了 30 分钟（约 600 块）: " + hi);
        assertEquals(rows, distinct, "没有块写了两次");
        assertEquals(hi - lo + 1, distinct, "中间没有缺口");
        assertEquals(2 * distinct, q("SELECT count() FROM $db.transactions"), "每块两笔交易，一笔不多一笔不少");
        assertTrue(q("SELECT count() FROM $db.transfers") >= distinct, "每块至少一笔 TRX 转账");
        assertTrue(q("SELECT count() FROM $db.rollup_log") >= 2, "完整的天算了日汇总: " + output());
        assertTrue(output().contains("回填完成"), output());
    }

    @Test
    void restartingResumesWithoutDuplicatesOrGaps() throws Exception {
        for (int i = 0; i < 3; i++) {
            try (ClickHouseSink sink = sink()) {
                new SyncLoop(chain, sink, settings(HEIGHT - 300), out, ticker).run(Duration.ofMinutes(2));
            }
            ticker.advance(Duration.ofSeconds(30)); // 停了 30 秒（10 个块）再启动
        }

        long distinct = q("SELECT uniqExact(block_number) FROM $db.blocks");
        assertEquals(q("SELECT count() FROM $db.blocks"), distinct, "没有块写了两次");
        assertEquals(q("SELECT max(block_number) - min(block_number) + 1 FROM $db.blocks"), distinct,
                "停机期间的块重启后补上了: " + output());
    }

    @Test
    void aDayWhoseCommittedBlocksLostTheirDetailsIsReportedNotSilentlySkipped() throws Exception {
        try (ClickHouseSink sink = sink()) {
            // 块 HEIGHT-2,200 到 HEIGHT+10，每天 720 块，跨 4 天
            for (long start = HEIGHT - 2_200; start <= HEIGHT + 10; start += 100) {
                List<BlockWithReceipts> batch = new ArrayList<>();
                for (long n = start; n < Math.min(start + 100, HEIGHT + 11); n++) {
                    batch.add(BlockWithReceipts.of(chain.block(n), SyncFakes.FakeChain.receipts(n, true)));
                }
                sink.write(batch);
            }
            // 已提交的块明细却被删了（两个写入者撞坏、或提交后被删）：阶段 2 的核对会发现，sync 要把它说出来
            ch.delete("DELETE FROM " + ch.database() + ".transfers WHERE block_number = " + (HEIGHT - 1_080));
            sink.refreshRollups();
        }

        assertTrue(output().contains("明细对不上"), output());
    }

    @Test
    void theWriterLockIsHeldUntilTheSinkIsClosed() throws Exception {
        ClickHouseSink sink = sink();
        IllegalStateException e = assertThrows(IllegalStateException.class,
                () -> WriterLock.acquire(lockDir, ch.database()));
        assertTrue(e.getMessage().contains("已经有一个写入进程"), e.getMessage());
        sink.close();
        WriterLock.acquire(lockDir, ch.database()).close();
    }
}
