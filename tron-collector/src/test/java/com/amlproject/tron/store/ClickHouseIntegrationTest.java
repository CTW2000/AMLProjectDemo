package com.amlproject.tron.store;

import com.amlproject.tron.extract.BlockExtraction;
import com.amlproject.tron.extract.Transfer;
import com.amlproject.tron.extract.TransferType;
import com.amlproject.tron.node.BlockWithReceipts;
import com.amlproject.tron.node.HistoryCoverage;
import com.amlproject.tron.node.IncompleteDataException;
import com.amlproject.tron.node.TronNodeClient;
import com.amlproject.tron.node.model.Block;
import com.amlproject.tron.node.model.Transaction;
import com.amlproject.tron.node.model.TransactionInfo;
import com.amlproject.tron.node.model.contract.TransferContract;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeSet;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;

import static com.amlproject.tron.store.StoreFixtures.A;
import static com.amlproject.tron.store.StoreFixtures.B;
import static com.amlproject.tron.store.StoreFixtures.C;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 连真的 ClickHouse 测写入纪律。设置了环境变量 CLICKHOUSE_URL 才运行（没有 ClickHouse 时自动跳过），例如：
 * <pre>
 *   docker run -d --name ch -p 8123:8123 -e CLICKHOUSE_PASSWORD=devpass clickhouse/clickhouse-server:26.8
 *   CLICKHOUSE_URL=http://localhost:8123 CLICKHOUSE_PASSWORD=devpass mvn test
 * </pre>
 * 每个测试新建一个随机名字的库，测完删掉，不碰 tron 库。
 *
 * <p>为了不让测试只在「默认查询会自动去重」时才通过，所有计数都<b>不加 FINAL</b>：
 * 重复的行在合并前都查得到，计数对得上才说明真的没写重复。
 */
@EnabledIfEnvironmentVariable(named = "CLICKHOUSE_URL", matches = ".+")
class ClickHouseIntegrationTest {

    static final long DAY_MS = 86_400_000L;
    /** 2026-12-02 00:00:00 UTC。 */
    static final long D = LocalDate.of(2026, 12, 2).atStartOfDay().toInstant(ZoneOffset.UTC).toEpochMilli();

    ClickHouseClient ch;

    @BeforeEach
    void createDatabase() {
        String url = System.getenv("CLICKHOUSE_URL");
        String user = Optional.ofNullable(System.getenv("CLICKHOUSE_USER")).orElse("default");
        String db = "tron_test_" + UUID.randomUUID().toString().replace("-", "").substring(0, 12);
        ch = new ClickHouseClient(new ClickHouseClient.Settings(url, user, System.getenv("CLICKHOUSE_PASSWORD"), db,
                Duration.ofSeconds(10), Duration.ofSeconds(120)));
        Schema.apply(ch);
    }

    @AfterEach
    void dropDatabase() {
        ch.execute("DROP DATABASE IF EXISTS " + ch.database());
        ch.close();
    }

    long count(String table) {
        return ch.queryLong("SELECT count() FROM " + ch.database() + "." + table);
    }

    long count(String table, String where) {
        return ch.queryLong("SELECT count() FROM " + ch.database() + "." + table + " WHERE " + where);
    }

    @Test
    void schemaCanBeAppliedAgain() {
        assertEquals(13, Schema.apply(ch));
        assertTrue(Schema.exists(ch));
    }

    /** 程序写的字段和表的列一一对应：字段多了会报错（已设置），少了会被悄悄填默认值，所以要逐表核对。 */
    @Test
    void mapperFieldsMatchTableColumnsExactly() {
        RowMapper.Rows rows = RowMapper.map(List.of(StoreFixtures.everyTable(100, D)), "s");
        Map<String, List<ObjectNode>> all = new java.util.LinkedHashMap<>(rows.detail());
        all.put("blocks", rows.blocks());
        for (Map.Entry<String, List<ObjectNode>> e : all.entrySet()) {
            Set<String> fields = new TreeSet<>();
            e.getValue().get(0).fieldNames().forEachRemaining(fields::add);
            Set<String> columns = new TreeSet<>();
            for (JsonNode r : ch.query("SELECT name FROM system.columns WHERE database = '" + ch.database()
                    + "' AND table = '" + e.getKey() + "' AND default_kind = ''")) {
                columns.add(r.get("name").asText());
            }
            assertEquals(columns, fields, e.getKey());
        }
    }

    /** 27 个真实样例块写进去，每张表的行数和解析结果一致，地址视角是转账的两倍，金额和时间原样往返。 */
    @Test
    void realBlocksLandInEveryTable() throws Exception {
        List<BlockExtraction> blocks = StoreFixtures.realBlocks();
        ClickHouseWriter.Result r = new ClickHouseWriter(ch, "api.zan.top").write(blocks);
        assertEquals(blocks.size(), r.written());
        assertTrue(r.leftoversDeleted().isEmpty());

        long txs = blocks.stream().mapToLong(b -> b.transactions().size()).sum();
        long transfers = blocks.stream().mapToLong(b -> b.transfers().size()).sum();
        assertEquals(blocks.size(), count("blocks"));
        assertEquals(txs, count("transactions"));
        assertEquals(transfers, count("transfers"));
        assertEquals(2 * transfers, count("address_transfers"), "物化视图：每笔转账两行");
        assertEquals(blocks.stream().mapToLong(b -> b.delegations().size()).sum(), count("resource_delegations"));
        assertEquals(blocks.stream().mapToLong(b -> b.accountEvents().size()).sum(), count("account_events"));
        assertEquals(6, count("usdt_blacklist_events"));
        assertTrue(count("resource_delegations") >= 8 && count("account_events") >= 4, "样例里有代理和激活");

        // 抽一笔 USDT 转账，金额、时间原样往返
        Transfer usdt = blocks.stream().flatMap(b -> b.transfers().stream())
                .filter(t -> t.type() == TransferType.TRC20 && t.token().equals(C) && t.amountRaw().signum() > 0)
                .findFirst().orElseThrow();
        JsonNode row = ch.query("SELECT toString(amount_raw) AS a, toUnixTimestamp(block_time) AS t FROM "
                + ch.database() + ".transfers WHERE tx_hash = '" + usdt.txHash() + "' AND log_index = "
                + usdt.logIndex()).get(0);
        assertEquals(usdt.amountRaw().toString(), row.get("a").asText());
        assertEquals(usdt.blockTimeMs() / 1000, row.get("t").asLong());
        assertEquals(1910000000L, ch.queryLong("SELECT sum(amount_raw) FROM " + ch.database()
                + ".usdt_blacklist_events WHERE tx_hash = '29171a1bbc58d8a887b3a13743ede78f28a00d1898b01e372f81dd6e82827482'"));

        // 数据源没记内部交易的那段历史，blocks 里如实标出来
        assertEquals(blocks.stream().filter(b -> !b.internalTxRecorded()).count(),
                count("blocks", "NOT internal_tx_recorded"));
        assertTrue(count("blocks", "NOT internal_tx_recorded") > 0, "样例里有 2024-05 之前的块");
    }

    @Test
    void writingTheSameBlocksAgainChangesNothing() throws Exception {
        List<BlockExtraction> blocks = StoreFixtures.realBlocks();
        ClickHouseWriter w = new ClickHouseWriter(ch, "api.zan.top");
        w.write(blocks);
        long before = count("transfers") + count("address_transfers") + count("transactions");
        ClickHouseWriter.Result again = w.write(blocks);
        assertEquals(0, again.written());
        assertEquals(blocks.size(), again.skipped());
        assertEquals(before, count("transfers") + count("address_transfers") + count("transactions"));
    }

    /** 明细写完、提交之前崩了：块没提交；重试时先清残留再写，结果和一次写成完全一样。 */
    @Test
    void crashBeforeCommitIsCleanedUpOnRetry() throws Exception {
        List<BlockExtraction> blocks = StoreFixtures.realBlocks();
        ClickHouseWriter crashing = new ClickHouseWriter(ch, "api.zan.top", table -> {
            if (table.equals("blocks")) {
                throw new ClickHouseException("模拟：提交前进程崩了", 0);
            }
        });
        assertThrows(ClickHouseException.class, () -> crashing.write(blocks));
        assertEquals(0, count("blocks"), "没提交");
        long transfers = blocks.stream().mapToLong(b -> b.transfers().size()).sum();
        assertEquals(transfers, count("transfers"), "但明细已经写进去了（这就是残留）");

        ClickHouseWriter.Result r = new ClickHouseWriter(ch, "api.zan.top").write(blocks);
        assertEquals(blocks.size(), r.written());
        assertEquals(transfers, r.leftoversDeleted().get("transfers"));
        assertEquals(2 * transfers, r.leftoversDeleted().get("address_transfers"));
        assertEquals(transfers, count("transfers"), "不加 FINAL 也没有重复");
        assertEquals(2 * transfers, count("address_transfers"));
        assertEquals(blocks.stream().mapToLong(b -> b.transactions().size()).sum(), count("transactions"));
    }

    /**
     * 为什么不能只靠 ReplacingMergeTree：残留和重写的内容不一样时（比如换了数据源，内部转账的编号变了），
     * 排序键不同，合并也去不掉。清残留这一步保证旧的那份不会留下来。
     */
    @Test
    void leftoverWithDifferentKeysDoesNotSurviveTheRetry() {
        BlockExtraction good = StoreFixtures.block(500, D, List.of(
                new Transfer(500, D, StoreFixtures.hash(9), 0, 7, TransferType.INTERNAL, "TRX", A, B, BigInteger.TEN)));
        BlockExtraction renumbered = StoreFixtures.block(500, D, List.of(
                new Transfer(500, D, StoreFixtures.hash(9), 0, 3, TransferType.INTERNAL, "TRX", A, B, BigInteger.TEN)));
        assertThrows(ClickHouseException.class, () -> new ClickHouseWriter(ch, "own-node", t -> {
            if (t.equals("blocks")) {
                throw new ClickHouseException("模拟崩溃", 0);
            }
        }).write(List.of(renumbered)));
        new ClickHouseWriter(ch, "api.zan.top").write(List.of(good));
        ch.execute("OPTIMIZE TABLE " + ch.database() + ".transfers FINAL");
        assertEquals(1, count("transfers"));
        assertEquals(1, count("transfers", "log_index = 7"));
    }

    /** 已经由别的数据源写入的块不会被覆盖；要换就显式 uncommit（--reingest）再写。 */
    @Test
    void blocksFromAnotherSourceAreSkippedUntilReingested() {
        BlockExtraction b = StoreFixtures.block(600, D, List.of(StoreFixtures.trx(600, D, 0, A, B, BigInteger.ONE)));
        new ClickHouseWriter(ch, "api.zan.top").write(List.of(b));

        ClickHouseWriter own = new ClickHouseWriter(ch, "10.0.0.10:8091");
        ClickHouseWriter.Result skipped = own.write(List.of(b));
        assertEquals(0, skipped.written());
        assertEquals(Map.of(600L, "api.zan.top"), skipped.skippedFromOtherSource());

        own.uncommit(List.of(600L));
        ClickHouseWriter.Result redone = own.write(List.of(b));
        assertEquals(1, redone.written());
        assertEquals(1, count("blocks"));
        assertEquals(1, count("blocks", "source = '10.0.0.10:8091'"));
        assertEquals(1, count("transfers"), "旧数据源的那份已删掉");
        assertEquals(2, count("address_transfers"));
    }

    /**
     * 日汇总：按 UTC 切天（测试容器故意设成东八区也一样），只算块写全的天，重算不累加，
     * 块重灌后能发现过期并重算。金额用超过 2^64 的数，确认 UInt256 求和没有截断。
     */
    @Test
    void dailyRollupIsCompleteDaysOnlyAndIdempotent() {
        BigInteger big = BigInteger.TWO.pow(70);
        List<BlockExtraction> blocks = new ArrayList<>();
        blocks.add(StoreFixtures.block(1000, D - 3000, List.of(StoreFixtures.trx(1000, D - 3000, 0, A, B, BigInteger.ONE))));
        blocks.add(StoreFixtures.block(1001, D, List.of(StoreFixtures.trx(1001, D, 0, A, B, big))));
        blocks.add(StoreFixtures.block(1002, D + 16 * 3_600_000L + 3000, List.of(   // UTC 16:00:03，东八区已是第二天
                StoreFixtures.trx(1002, D + 16 * 3_600_000L + 3000, 0, A, C, big),
                StoreFixtures.trx(1002, D + 16 * 3_600_000L + 3000, 1, B, A, BigInteger.valueOf(5)))));
        blocks.add(StoreFixtures.block(1003, D + DAY_MS - 3000, List.of(StoreFixtures.trx(1003, D + DAY_MS - 3000, 0, A, B, big))));
        BlockExtraction nextDay = StoreFixtures.block(1004, D + DAY_MS, List.of());
        ClickHouseWriter w = new ClickHouseWriter(ch, "s");
        DailyRollup rollup = new DailyRollup(ch);
        LocalDate day = LocalDate.of(2026, 12, 2);

        w.write(blocks);
        assertFalse(rollup.coverage(day).complete(), "后一天的第一个块还没入库，不能确定这一天写完了");
        assertThrows(IllegalStateException.class, () -> rollup.rollup(day));
        w.write(List.of(nextDay));
        DailyRollup.Coverage cov = rollup.coverage(day);
        assertTrue(cov.complete());
        assertEquals(1001, cov.firstBlock());
        assertEquals(1003, cov.lastBlock());

        DailyRollup.Result r = rollup.rollup(day);
        assertEquals(3, r.rows(), "A、B、C 各一行（都是 TRX）");
        JsonNode a = ch.query("SELECT in_count, out_count, toString(in_amount_raw) AS i, toString(out_amount_raw) AS o,"
                + " uniqMerge(counterparties) AS cp FROM " + ch.database() + ".address_daily WHERE address = '" + A
                + "' GROUP BY in_count, out_count, in_amount_raw, out_amount_raw").get(0);
        assertEquals(1, a.get("in_count").asLong());
        assertEquals(3, a.get("out_count").asLong(), "UTC 16 点以后那笔也算在这一天");
        assertEquals("5", a.get("i").asText());
        assertEquals(big.multiply(BigInteger.valueOf(3)).toString(), a.get("o").asText(), "超过 2^64 的求和没截断");
        assertEquals(2, a.get("cp").asLong(), "对手方 B、C");

        rollup.rollup(day);
        assertEquals(3, count("address_daily"), "重算不累加（不加 FINAL）");
        assertEquals(List.of(), rollup.staleDays().stream().filter(day::equals).toList(), "刚算过，不过期");

        // 块 1002 换数据源重灌，金额变了：这一天过期，重算后用新值
        BlockExtraction changed = StoreFixtures.block(1002, D + 16 * 3_600_000L + 3000, List.of(
                StoreFixtures.trx(1002, D + 16 * 3_600_000L + 3000, 0, A, C, BigInteger.ONE)));
        w.uncommit(List.of(1002L));
        assertFalse(rollup.coverage(day).complete(), "撤销提交后这一天又不完整了");
        w.write(List.of(changed));
        assertTrue(rollup.staleDays().contains(day));
        rollup.rollup(day);
        assertEquals(big.multiply(BigInteger.TWO).add(BigInteger.ONE).toString(), ch.query("SELECT toString(out_amount_raw) AS o FROM "
                + ch.database() + ".address_daily FINAL WHERE address = '" + A + "'").get(0).get("o").asText());
        assertEquals(0, ch.queryLong("SELECT in_count FROM " + ch.database() + ".address_daily FINAL WHERE address = '"
                + A + "'"), "B → A 那笔在新数据里不存在，旧值没有留下");
        assertEquals(3, count("address_daily"), "先删这一天再算，没有旧行残留（不加 FINAL）");
    }

    /** ingest 命令：节点偶尔没给全会重取，写 ClickHouse 失败会整批重写，最后数据不多不少。 */
    @Test
    void ingestRetriesFlakyNodeAndFailedWrites() throws Exception {
        FakeNode node = new FakeNode(2000, 2009);
        AtomicInteger failures = new AtomicInteger();
        ClickHouseWriter flaky = new ClickHouseWriter(ch, "fake", t -> {
            if (t.equals("transfers") && failures.getAndIncrement() == 0) {
                throw new ClickHouseException("模拟：写 transfers 时连接断了", 0);
            }
        });
        ByteArrayOutputStream buf = new ByteArrayOutputStream();
        PrintStream out = new PrintStream(buf, true, StandardCharsets.UTF_8);
        assertTrue(new IngestCommand(node, flaky, out, 1).run(2009L, 10, 4, false), buf.toString(StandardCharsets.UTF_8));
        assertEquals(10, count("blocks"));
        assertEquals(10, count("transfers"));
        assertEquals(10, count("transactions"));
        String log = buf.toString(StandardCharsets.UTF_8);
        assertTrue(log.contains("写入失败（第 1 次）"), log);
        assertTrue(node.incompleteServed, "节点第一次少给回执，重取后成功");
    }

    /** 每个块一笔 TRX 转账的假节点。第一个块第一次请求时少给回执。 */
    static final class FakeNode implements TronNodeClient {
        final long first;
        final long last;
        boolean incompleteServed;

        FakeNode(long first, long last) {
            this.first = first;
            this.last = last;
        }

        @Override
        public BlockWithReceipts getBlockWithReceipts(long n) {
            if (n == first && !incompleteServed) {
                incompleteServed = true;
                throw new IncompleteDataException("模拟：回执少了");
            }
            String tx = StoreFixtures.hash(n * 7);
            Block b = new Block(n, StoreFixtures.hash(n), StoreFixtures.hash(n - 1), D + (n - first) * 3000, null,
                    List.of(new Transaction(tx, 0, "SUCCESS", new TransferContract(
                            "41f44c6939d38b42e0ecee6c2ae0aef4468167a771", "4160076f9fa39ed01a0ead2b129835558de4cdc7cc", n))));
            TransactionInfo info = new TransactionInfo(tx, n, b.timestampMs(), 0, false, null, null, List.of(), List.of());
            return BlockWithReceipts.of(b, List.of(info));
        }

        @Override
        public long latestSolidifiedBlockNumber() {
            return last;
        }

        @Override
        public long latestBlockNumber() {
            return last;
        }

        @Override
        public Optional<Block> getBlock(long number) {
            throw new UnsupportedOperationException();
        }

        @Override
        public List<Block> getBlocks(long startInclusive, long endExclusive) {
            throw new UnsupportedOperationException();
        }

        @Override
        public List<TransactionInfo> getTransactionInfos(long blockNumber) {
            throw new UnsupportedOperationException();
        }

        @Override
        public HistoryCoverage historyCoverage() {
            return HistoryCoverage.FULL;
        }

        @Override
        public long requestCount() {
            return 0;
        }

        @Override
        public String describe() {
            return "假节点";
        }

        @Override
        public void close() {
        }
    }
}
