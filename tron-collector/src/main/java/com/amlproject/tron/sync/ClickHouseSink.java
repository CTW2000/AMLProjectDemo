package com.amlproject.tron.sync;

import com.amlproject.tron.config.AppConfig;
import com.amlproject.tron.extract.BlockExtraction;
import com.amlproject.tron.extract.BlockExtractor;
import com.amlproject.tron.node.BlockWithReceipts;
import com.amlproject.tron.node.HistoryCoverage;
import com.amlproject.tron.store.ClickHouseClient;
import com.amlproject.tron.store.ClickHouseException;
import com.amlproject.tron.store.ClickHouseWriter;
import com.amlproject.tron.store.DailyRollup;
import com.amlproject.tron.store.Schema;
import com.amlproject.tron.store.StoreConfig;
import com.amlproject.tron.store.WriterLock;

import java.io.IOException;
import java.io.PrintStream;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.OptionalLong;
import java.util.SortedSet;
import java.util.TreeSet;

/**
 * sync 写 ClickHouse：解析（阶段 1 的 BlockExtractor）后交给阶段 2 的 {@link ClickHouseWriter}。
 *
 * <p>打开时拿 {@link WriterLock}，一直拿到 {@link #close()}：同一台机器上 sync、ingest、rollup 不会同时写同一个库
 * （写入纪律的前提是只有一个写入者）。
 *
 * <p>ClickHouse 的报错（{@link ClickHouseException}）一律当「库暂时不可用」交给 sync 整批重试，次数有上限；
 * 解析出错（IllegalStateException 等）是数据或程序问题，原样抛出，sync 停下。
 */
public final class ClickHouseSink implements BlockSink, AutoCloseable {

    /** {@link ClickHouseWriter#committed} 一次最多查这么多块号。 */
    static final long MAX_COMMITTED_RANGE = 1_000_000;
    /** 每次重算日汇总最多算几天，免得一次占太久（回填一天只补约 3 天的链，够追上）。 */
    static final int ROLLUP_MAX_DAYS = 7;

    private final ClickHouseClient ch;
    private final ClickHouseWriter writer;
    private final DailyRollup rollup;
    private final BlockExtractor extractor;
    private final AutoCloseable lock;
    private final String source;
    private final PrintStream out;
    /** 连接是不是自己开的（{@link #open}）：是的话 {@link #close()} 时一起关。 */
    private boolean ownsClient;

    /** 测试用：连接由调用方管，close() 只放锁。 */
    ClickHouseSink(ClickHouseClient ch, String source, HistoryCoverage coverage, AutoCloseable lock, PrintStream out) {
        this.ch = ch;
        this.source = source;
        this.writer = new ClickHouseWriter(ch, source);
        this.rollup = new DailyRollup(ch);
        this.extractor = new BlockExtractor(coverage);
        this.lock = lock;
        this.out = out;
    }

    /** 连库、确认表已建好、拿写入锁。任何一步失败都关掉已打开的东西再抛。 */
    public static ClickHouseSink open(AppConfig config, HistoryCoverage coverage, PrintStream out) throws IOException {
        ClickHouseClient ch = new ClickHouseClient(StoreConfig.clickHouse(config));
        try {
            if (!Schema.exists(ch)) {
                throw new IllegalStateException("库 " + ch.database() + " 里还没有表，请先运行 schema 命令");
            }
            String source = StoreConfig.sourceName(config);
            WriterLock lock = WriterLock.acquire(WriterLock.defaultDir(), ch.database());
            ClickHouseSink sink = new ClickHouseSink(ch, source, coverage, lock, out);
            sink.ownsClient = true;
            return sink;
        } catch (IOException | RuntimeException e) {
            ch.close();
            throw e;
        }
    }

    @Override
    public WriteResult write(List<BlockWithReceipts> blocks) {
        List<BlockExtraction> extracted = new ArrayList<>(blocks.size());
        long transfers = 0;
        for (BlockWithReceipts b : blocks) {
            BlockExtraction e = extractor.extract(b);
            transfers += e.transfers().size();
            extracted.add(e);
        }
        ClickHouseWriter.Result r;
        try {
            r = writer.write(extracted);
        } catch (ClickHouseException e) {
            throw new StoreUnavailableException(e.getMessage(), e);
        }
        return new WriteResult(new ArrayList<>(r.skippedFromOtherSource().keySet()), transfers);
    }

    @Override
    public SortedSet<Long> committed(long fromInclusive, long toExclusive) {
        SortedSet<Long> all = new TreeSet<>();
        try {
            for (long lo = fromInclusive; lo < toExclusive; lo += MAX_COMMITTED_RANGE) {
                all.addAll(writer.committed(lo, Math.min(toExclusive, lo + MAX_COMMITTED_RANGE)));
            }
        } catch (ClickHouseException e) {
            throw new StoreUnavailableException(e.getMessage(), e);
        }
        return all;
    }

    @Override
    public OptionalLong maxCommitted() {
        try {
            return writer.maxCommitted();
        } catch (ClickHouseException e) {
            throw new StoreUnavailableException(e.getMessage(), e);
        }
    }

    /** 把块已写全、但没算过或过期的天重算一遍，最多 {@link #ROLLUP_MAX_DAYS} 天。只在真的算了时打印。 */
    @Override
    public void refreshRollups() {
        int done = 0;
        for (LocalDate day : rollup.staleDays()) {
            if (done >= ROLLUP_MAX_DAYS) {
                break;
            }
            if (rollup.coverage(day).complete()) {
                DailyRollup.Result r = rollup.rollup(day);
                out.printf("日汇总：%s（UTC）块 %,d – %,d，%,d 行%n", r.day(), r.firstBlock(), r.lastBlock(), r.rows());
                done++;
            }
        }
    }

    @Override
    public String describe() {
        return "ClickHouse " + ch.describe() + "，数据源名 " + source;
    }

    @Override
    public void close() throws Exception {
        try {
            lock.close();
        } finally {
            if (ownsClient) {
                ch.close();
            }
        }
    }
}
