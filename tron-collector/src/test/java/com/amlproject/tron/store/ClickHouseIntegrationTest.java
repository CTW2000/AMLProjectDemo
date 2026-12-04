package com.amlproject.tron.store;

import com.amlproject.tron.extract.BlockExtraction;
import com.amlproject.tron.extract.BlockExtractor;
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
 *   docker run -d --name ch -p 8123:8123 -e CLICKHOUSE_PASSWORD=devpass -e TZ=Asia/Shanghai clickhouse/clickhouse-server:26.8
 *   CLICKHOUSE_URL=http://localhost:8123 CLICKHOUSE_PASSWORD=devpass mvn test
 * </pre>
 * 每个测试新建一个随机名字的库，测完删掉，不碰 tron 库。
 *
 * <p>服务器必须<b>不是</b> UTC 时区（上面的 TZ=Asia/Shanghai）：汇总按 UTC 切天，服务器本身是 UTC 时，
 * 「SQL 里忘了写 'UTC'」这种错误结果碰巧也对，测不出来。{@link #serverIsNotOnUtcSoTheUtcDayBoundaryIsReallyTested} 守着这一点。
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

    /** 见类注释：在 UTC 服务器上，按 UTC 切天的那些断言会碰巧通过，等于没测。直接失败，并说怎么改。 */
    @Test
    void serverIsNotOnUtcSoTheUtcDayBoundaryIsReallyTested() {
        // 2026-12-01 00:00:00 UTC 在服务器时区里是几点；12 月取值，避开夏令时让伦敦这类时区碰巧不是 0
        long hour = ch.queryLong("SELECT toHour(toDateTime(1796083200))");
        assertTrue(hour != 0, "测试用的 ClickHouse 是 UTC（或零时差）时区，按 UTC 切天的测试会碰巧通过。"
                + "请用 docker run ... -e TZ=Asia/Shanghai 重新起一个测试库");
    }

    /** 建库时执行了全部版本并记了下来；再迁移一次什么都不做。 */
    @Test
    void schemaCanBeAppliedAgain() {
        assertTrue(Schema.exists(ch));
        assertEquals(8, ch.queryLong("SELECT count() FROM " + ch.database()
                + ".flyway_schema_history WHERE success AND version IN ('1', '2', '3', '4', '5', '6', '7', '8')"));
        assertEquals(0, Schema.apply(ch));
        assertEquals(15, ch.queryLong("SELECT count() FROM system.tables WHERE database = '" + ch.database()
                + "' AND name != 'flyway_schema_history'"), "13 张表 + 2 个物化视图");
    }

    /**
     * 第 1 版建的库（服务器上就是）升级到新版本：已有数据不动，旧块的解析版本读出来是 1，旧交易的备注是 NULL，
     * 旧的代理行是用户直接发的 Stake 2.0 交易（序号 0）；第 6 版给 unparsed_logs 的 Enum 加值、第 7 版改代理表的排序键，
     * 都只改表定义，不应该产生要重写数据的 mutation。
     */
    @Test
    void upgradingAVersion1DatabaseKeepsOldRowsAndMarksThemVersion1() throws Exception {
        java.nio.file.Path dir = java.nio.file.Files.createTempDirectory("migrations");
        try (java.io.InputStream v1 = Schema.class.getResourceAsStream("/db/migration/clickhouse/V1__init.sql")) {
            java.nio.file.Files.copy(v1, dir.resolve("V1__init.sql"));
        }
        ch.execute("DROP DATABASE " + ch.database());
        Schema.apply(ch, "filesystem:" + dir);
        RowMapper.Rows rows = RowMapper.map(List.of(StoreFixtures.everyTable(100, D)), "s");
        ObjectNode oldBlock = rows.blocks().get(0).deepCopy();
        oldBlock.remove("extractor_version");
        ObjectNode oldTx = rows.detail().get("transactions").get(0).deepCopy();
        oldTx.remove("memo");
        ch.insert("transactions", List.of(oldTx));
        ch.insert("blocks", List.of(oldBlock));
        ObjectNode oldLog = rows.detail().get("unparsed_logs").get(0).deepCopy();
        ch.insert("unparsed_logs", List.of(oldLog));
        ObjectNode oldDelegation = rows.detail().get("resource_delegations").get(0).deepCopy();
        oldDelegation.remove("seq");
        oldDelegation.remove("via_contract");
        oldDelegation.remove("stake_version");
        ch.insert("resource_delegations", List.of(oldDelegation));

        assertEquals(7, Schema.apply(ch), "在第 1 版的库上执行第 2–8 版");
        JsonNode d = ch.query("SELECT seq, via_contract, stake_version FROM " + ch.database()
                + ".resource_delegations").get(0);
        assertEquals(0, d.get("seq").asInt());
        assertEquals(false, d.get("via_contract").asBoolean());
        assertEquals(2, d.get("stake_version").asInt(), "加列之前只有 Stake 2.0 的代理交易");
        assertEquals(1, ch.queryLong("SELECT extractor_version FROM " + ch.database() + ".blocks"));
        assertEquals(1, ch.queryLong("SELECT count() FROM " + ch.database() + ".transactions WHERE memo IS NULL"));
        assertEquals("transfer_4_topics", ch.query("SELECT toString(reason) AS r FROM " + ch.database()
                + ".unparsed_logs").get(0).get("r").asText(), "Enum 加值后旧行的值不变");
        assertEquals(0, ch.queryLong("SELECT count() FROM system.mutations WHERE database = '" + ch.database() + "'"),
                "加列、建表、Enum 加值都只改表定义");
    }

    /**
     * ClickHouse 没有事务：一个版本中途失败时 Flyway 记下失败，之后拒绝迁移，直到人工清理后 repair。
     * 这里用一个必定失败的第 2 版走一遍：失败 → 再迁移也被拒 → repair → 改好脚本后重新执行成功。
     */
    @Test
    void aFailedMigrationBlocksFurtherMigrationsUntilRepaired() throws Exception {
        java.nio.file.Path dir = java.nio.file.Files.createTempDirectory("migrations");
        try (java.io.InputStream v1 = Schema.class.getResourceAsStream("/db/migration/clickhouse/V1__init.sql")) {
            java.nio.file.Files.copy(v1, dir.resolve("V1__init.sql"));
        }
        java.nio.file.Path v2 = dir.resolve("V2__add_note.sql");
        java.nio.file.Files.writeString(v2, "ALTER TABLE ${db}.no_such_table ADD COLUMN note String DEFAULT '';\n");
        String location = "filesystem:" + dir;
        ch.execute("DROP DATABASE " + ch.database()); // 从只有第 1 版的库开始（建库时已执行了全部真版本，版本号会撞）
        IllegalStateException failed = assertThrows(IllegalStateException.class, () -> Schema.apply(ch, location));
        assertTrue(failed.getMessage().contains("no_such_table"), failed.getMessage());
        IllegalStateException refused = assertThrows(IllegalStateException.class, () -> Schema.apply(ch, location));
        assertTrue(refused.getMessage().contains("failed migration"), "失败过的版本挡住后面的迁移: " + refused.getMessage());
        assertEquals(1, Schema.repair(ch, location));
        java.nio.file.Files.writeString(v2, "ALTER TABLE ${db}.blocks ADD COLUMN IF NOT EXISTS note String DEFAULT '';\n");
        assertEquals(1, Schema.apply(ch, location));
        assertEquals(1, ch.queryLong("SELECT count() FROM system.columns WHERE database = '" + ch.database()
                + "' AND table = 'blocks' AND name = 'note'"));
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
            // 有默认值、但程序必须自己写的列：默认值是给加这一列之前写的旧行用的，新行落成默认值就错了
            if (e.getKey().equals("blocks")) {
                columns.add("extractor_version");
            }
            if (e.getKey().equals("resource_delegations")) {
                columns.add("via_contract");
                columns.add("stake_version");
            }
            assertEquals(columns, fields, e.getKey());
        }
    }

    /**
     * 写入前查重用的排序键（RowMapper.SORT_KEYS）必须和表上真正的排序键一模一样：
     * 写窄了，键相同的两行会被数据库悄悄合成一行；写宽了，查重就拦不住这种情况。
     */
    @Test
    void sortKeysCheckedBeforeWritingAreTheTablesSortKeys() {
        Map<String, String> actual = new java.util.TreeMap<>();
        for (JsonNode r : ch.query("SELECT name, sorting_key FROM system.tables WHERE database = '" + ch.database()
                + "' AND engine LIKE '%MergeTree'")) {
            actual.put(r.get("name").asText(), r.get("sorting_key").asText());
        }
        for (Map.Entry<String, List<String>> e : RowMapper.SORT_KEYS.entrySet()) {
            assertEquals(actual.get(e.getKey()), String.join(", ", e.getValue()), e.getKey());
        }
        Set<String> written = new TreeSet<>(RowMapper.INSERT_ORDER);
        written.add("blocks");
        assertEquals(written, RowMapper.SORT_KEYS.keySet(), "程序直接写的每张表都要查重");
    }

    /**
     * 每个写入请求显式带的两个设置，26.8 的默认值正好相反。删掉它们：字段名拼错会被悄悄丢掉、
     * 往文本列写 null 会悄悄变成空串，都不报错。这里确认它们真的在生效。
     * （往数字列写 null，两个设置都管不了，会存成 0；靠 Java 记录用基本类型保证不出现。）
     */
    @Test
    void strictInsertSettingsTurnSilentLossIntoErrors() {
        ObjectNode row = RowMapper.map(List.of(StoreFixtures.block(700, D, List.of())), "s").blocks().get(0);
        ClickHouseException extra = assertThrows(ClickHouseException.class,
                () -> ch.insert("blocks", List.of(row.deepCopy().put("sourse", "typo"))));
        assertTrue(extra.getMessage().contains("sourse"), extra.getMessage());
        assertThrows(ClickHouseException.class, () -> ch.insert("blocks", List.of(row.deepCopy().putNull("source"))));
        assertEquals(0, count("blocks"));
        ch.insert("blocks", List.of(row));
        assertEquals(1, count("blocks"), "同一行去掉问题字段就能写进去，说明上面是设置在起作用");
    }

    /**
     * 26.x 的服务器默认把 INSERT 变成异步写入（实测：不显式关掉时，查询日志里出现 AsyncInsertFlush），
     * 官方客户端也不替我们关。异步写入时「INSERT 返回成功」不代表已落盘，提交标记就不可靠了。
     * 这里确认我们的写入都是同步的：日志里没有这个库的异步写入。25.8 默认就是同步，这条在 25.8 上恒过。
     */
    @Test
    void insertsAreSynchronousEvenWhereTheServerDefaultIsAsync() {
        new ClickHouseWriter(ch, "s").write(List.of(StoreFixtures.block(900, D, List.of())));
        ch.execute("SYSTEM FLUSH LOGS");
        assertTrue(ch.queryLong("SELECT count() FROM system.query_log WHERE query_kind = 'Insert' AND type = 'QueryFinish'"
                + " AND has(databases, '" + ch.database() + "')") > 0, "应能在日志里找到这次写入");
        assertEquals(0, ch.queryLong("SELECT count() FROM system.query_log WHERE query_kind = 'AsyncInsertFlush'"
                + " AND has(databases, '" + ch.database() + "')"));
    }

    /** 同一批里同一个块出现两次：在查库之前就拒绝，什么都不写。 */
    @Test
    void theSameBlockTwiceInOneBatchIsRefused() {
        BlockExtraction b = StoreFixtures.block(800, D, List.of());
        assertThrows(IllegalArgumentException.class, () -> new ClickHouseWriter(ch, "s").write(List.of(b, b)));
        assertEquals(0, count("blocks"));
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

    /**
     * 明细写完、提交之前崩了：块没提交；重试时先清残留再写，结果和一次写成完全一样。
     * 逐张核对全部 7 张明细表：哪张表漏清，那张表的行数就会翻倍。
     */
    @Test
    void crashBeforeCommitIsCleanedUpOnRetry() throws Exception {
        List<BlockExtraction> blocks = new java.util.ArrayList<>(StoreFixtures.realBlocks());
        blocks.add(StoreFixtures.everyTable(100, D)); // 保证 7 张表都有残留
        ClickHouseWriter crashing = new ClickHouseWriter(ch, "api.zan.top", table -> {
            if (table.equals("blocks")) {
                throw new ClickHouseException("模拟：提交前进程崩了", 0);
            }
        });
        assertThrows(ClickHouseException.class, () -> crashing.write(blocks));
        assertEquals(0, count("blocks"), "没提交");
        Map<String, Long> afterCrash = new java.util.LinkedHashMap<>();
        for (String t : RowMapper.DETAIL_TABLES) {
            afterCrash.put(t, count(t));
            assertTrue(afterCrash.get(t) > 0, t + " 应该有残留，否则这张表的清理没被测到");
        }
        long transfers = blocks.stream().mapToLong(b -> b.transfers().size()).sum();
        assertEquals(transfers, afterCrash.get("transfers"), "明细已经写进去了（这就是残留）");

        ClickHouseWriter.Result r = new ClickHouseWriter(ch, "api.zan.top").write(blocks);
        assertEquals(blocks.size(), r.written());
        assertEquals(afterCrash, r.leftoversDeleted(), "每张表的残留都被找到并删掉");
        for (String t : RowMapper.DETAIL_TABLES) {
            assertEquals(afterCrash.get(t), count(t), t + "：不加 FINAL 也没有重复");
        }
        assertEquals(2 * transfers, count("address_transfers"));
    }

    /**
     * 多副本表（Replicated，生产计划用 2 副本）默认给 INSERT 去重：同样的数据再写一遍会被当成「已经写过」悄悄丢掉。
     * 而清残留后原样重写正是「同样的数据再写一遍」，结果会是块已提交、明细却是空的。
     * 单机表默认不去重，这里把每张表的去重窗口打开来模拟多副本，确认写入请求里关掉去重的设置在起作用。
     * 25.8 和 26.8 的设置名不同、互不认（实测见阶段 2 文档），两个版本都要跑一遍这个测试。
     */
    @Test
    void rewriteAfterCleanupIsNotSwallowedByInsertDeduplication() {
        List<String> tables = new ArrayList<>(RowMapper.DETAIL_TABLES);
        tables.add("blocks");
        for (String t : tables) {
            ch.execute("ALTER TABLE " + ch.database() + "." + t + " MODIFY SETTING non_replicated_deduplication_window = 100");
        }
        List<BlockExtraction> blocks = List.of(StoreFixtures.everyTable(100, D));
        assertThrows(ClickHouseException.class, () -> new ClickHouseWriter(ch, "s", t -> {
            if (t.equals("blocks")) {
                throw new ClickHouseException("模拟：提交前进程崩了", 0);
            }
        }).write(blocks));
        Map<String, Long> afterCrash = new java.util.LinkedHashMap<>();
        for (String t : RowMapper.DETAIL_TABLES) {
            afterCrash.put(t, count(t));
        }
        new ClickHouseWriter(ch, "s").write(blocks);
        assertEquals(1, count("blocks"));
        for (String t : RowMapper.DETAIL_TABLES) {
            assertEquals(afterCrash.get(t), count(t), t + "：清掉后重写的数据被当成重复丢掉了");
        }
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

    /** 阶段 3 续跑、找缺口用的两个查询：区间左闭右开，撤销提交后不算，重写后的重复行不重复计。 */
    @Test
    void committedBlocksInARangeAndTheHighestOne() {
        ClickHouseWriter w = new ClickHouseWriter(ch, "s");
        assertTrue(w.maxCommitted().isEmpty(), "空库");
        List<BlockExtraction> blocks = new ArrayList<>();
        for (long n : List.of(100L, 101L, 103L, 105L)) {
            blocks.add(StoreFixtures.block(n, D + n * 3000, List.of()));
        }
        w.write(blocks);
        assertEquals(java.util.Set.of(101L, 103L), w.committed(101, 105), "105 不在 [101, 105) 里");
        assertEquals(105L, w.maxCommitted().getAsLong());
        w.uncommit(List.of(103L));
        assertEquals(java.util.Set.of(101L), w.committed(101, 105), "撤销提交的块不算");
        w.write(List.of(blocks.get(2)));
        w.uncommit(List.of(105L));
        w.write(List.of(blocks.get(3)));
        assertEquals(List.of(100L, 101L, 103L, 105L), List.copyOf(w.committed(0, 1000)), "重写后合并前的两行只算一个");
        assertTrue(w.committed(7, 7).isEmpty());
        assertThrows(IllegalArgumentException.class, () -> w.committed(0, ClickHouseWriter.MAX_RANGE + 1));
        assertThrows(IllegalArgumentException.class, () -> w.committed(10, 5));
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

    /** 2026-12-02 前后 5 个块：1000 在前一天，1001–1003 在这一天，1004 在后一天。A 这一天转出 3 笔、转入 1 笔。 */
    /**
     * 合并前，同一笔转账可能有两行排序键相同的副本：客户端等超时放弃了，服务端其实把那条 INSERT 写完了，
     * 而重试时清残留又早于它落盘（见文档「已知限制」）。汇总用 FINAL，每个排序键只算一次。
     */
    @Test
    void rollupCountsEachTransferOnceEvenWithSameKeyCopiesBeforeMerge() {
        writeOneFullDay(new ClickHouseWriter(ch, "s"));
        ch.execute("INSERT INTO " + ch.database() + ".transfers SELECT * FROM " + ch.database()
                + ".transfers WHERE block_number = 1002");
        assertEquals(8, count("address_transfers", "block_number = 1002"), "两笔转账 × 两个视角 × 两份");
        new DailyRollup(ch).rollup(LocalDate.of(2026, 12, 2));
        JsonNode a = ch.query("SELECT in_count, out_count FROM " + ch.database() + ".address_daily WHERE address = '"
                + A + "'").get(0);
        assertEquals(1, a.get("in_count").asLong(), "B → A 只算一次");
        assertEquals(3, a.get("out_count").asLong());
    }

    void writeOneFullDay(ClickHouseWriter w) {
        w.write(List.of(
                StoreFixtures.block(1000, D - 3000, List.of(StoreFixtures.trx(1000, D - 3000, 0, A, B, BigInteger.ONE))),
                StoreFixtures.block(1001, D, List.of(StoreFixtures.trx(1001, D, 0, A, B, BigInteger.TEN))),
                StoreFixtures.block(1002, D + 60_000, List.of(StoreFixtures.trx(1002, D + 60_000, 0, A, C, BigInteger.TEN),
                        StoreFixtures.trx(1002, D + 60_000, 1, B, A, BigInteger.TWO))),
                StoreFixtures.block(1003, D + DAY_MS - 3000, List.of(StoreFixtures.trx(1003, D + DAY_MS - 3000, 0, A, B, BigInteger.TEN))),
                StoreFixtures.block(1004, D + DAY_MS, List.of())));
    }

    /** 提交标记说有、明细却没有的块（两个写入者撞坏的样子）：这一天拒绝汇总，并报出块号。 */
    @Test
    void rollupRefusesADayWhoseCommittedBlockHasMissingDetails() {
        writeOneFullDay(new ClickHouseWriter(ch, "s"));
        ch.delete("DELETE FROM " + ch.database() + ".transfers WHERE block_number = 1002");
        DailyRollup rollup = new DailyRollup(ch);
        LocalDate day = LocalDate.of(2026, 12, 2);
        DailyRollup.Coverage c = rollup.coverage(day);
        assertFalse(c.complete());
        assertTrue(c.missingReason().contains("1,002"), c.missingReason());
        assertThrows(IllegalStateException.class, () -> rollup.rollup(day));
        assertEquals(0, count("address_daily"));
    }

    /**
     * 算过的一天，之后有块被撤销提交、还没重写（--reingest 写到一半失败）：旧汇总还按撤销前的块算，
     * 这一天必须重新算作过期，rollup 再因为「没写全」跳过它并说出原因，不能一声不吭。
     * 整天的块都撤销了也一样。重写回来、重算之后不再过期；合并前 blocks 里同一个块有两行不算变动。
     */
    @Test
    void uncommittingBlocksOfAComputedDayMakesItStaleAndTheReasonIsReported() {
        ClickHouseWriter w = new ClickHouseWriter(ch, "s");
        writeOneFullDay(w);
        DailyRollup rollup = new DailyRollup(ch);
        LocalDate day = LocalDate.of(2026, 12, 2);
        rollup.rollup(day);
        assertFalse(rollup.staleDays().contains(day));

        ch.execute("INSERT INTO " + ch.database() + ".blocks SELECT * FROM " + ch.database() + ".blocks WHERE block_number = 1002");
        assertEquals(2, count("blocks", "block_number = 1002"), "合并前同一个块两行");
        assertFalse(rollup.staleDays().contains(day), "块还是那几个，不算变动");

        w.uncommit(List.of(1003L));
        assertTrue(rollup.staleDays().contains(day), "1003 撤销了提交，汇总里却还有它的转账");
        ByteArrayOutputStream buf = new ByteArrayOutputStream();
        new RollupCommand(rollup, new PrintStream(buf, true, StandardCharsets.UTF_8)).run(null, 7);
        String said = buf.toString(StandardCharsets.UTF_8);
        assertTrue(said.contains("跳过 2026-12-02") && said.contains("只提交了 2 个"), said);

        w.uncommit(List.of(1001L, 1002L));
        assertEquals(0, count("blocks", "toDate(block_time) = '2026-12-02'"));
        assertTrue(rollup.staleDays().contains(day), "整天的块都撤销了，这一天在 blocks 里已经没有行");

        writeOneFullDay(w);
        rollup.rollup(day);
        assertFalse(rollup.staleDays().contains(day), "重写、重算之后不再过期");
    }

    /** 重算失败时旧结果原样留着：以前是先删后写，INSERT 失败这一天就空了，而且不算过期，再也不会被重算。 */
    @Test
    void failedRecomputeKeepsThePreviousResult() {
        writeOneFullDay(new ClickHouseWriter(ch, "s"));
        DailyRollup rollup = new DailyRollup(ch);
        LocalDate day = LocalDate.of(2026, 12, 2);
        rollup.rollup(day);
        assertEquals(3, count("address_daily"));
        ch.execute("ALTER TABLE " + ch.database() + ".address_daily ADD CONSTRAINT always_fails CHECK in_count > 1000000");
        assertThrows(ClickHouseException.class, () -> rollup.rollup(day));
        assertEquals(3, count("address_daily"), "旧结果还在");
        assertEquals(1, ch.queryLong("SELECT in_count FROM " + ch.database() + ".address_daily WHERE address = '" + A + "'"));
        ch.execute("ALTER TABLE " + ch.database() + ".address_daily DROP CONSTRAINT always_fails");
        rollup.rollup(day);
        assertEquals(3, count("address_daily"), "新结果写入、旧结果删掉，不加 FINAL 也只有一份");
    }

    /** ingest 命令：节点偶尔没给全会重取，写 ClickHouse 失败会整批重写，最后数据不多不少。 */
    /** 命令行这一层的 --reingest：不加时别的数据源写的块原样跳过并提醒；加了才整段换成当前数据源，行数不变。 */
    @Test
    void ingestReplacesAnotherSourcesBlocksOnlyWithReingest() throws Exception {
        ByteArrayOutputStream buf = new ByteArrayOutputStream();
        PrintStream out = new PrintStream(buf, true, StandardCharsets.UTF_8);
        assertTrue(new IngestCommand(new FakeNode(2000, 2009), new ClickHouseWriter(ch, "old"), out, 1)
                .run(2009L, 10, 4, false));
        buf.reset();
        assertTrue(new IngestCommand(new FakeNode(2000, 2009), new ClickHouseWriter(ch, "new"), out, 1)
                .run(2009L, 10, 4, false));
        assertEquals(10, count("blocks", "source = 'old'"), "不加 --reingest 不换");
        assertTrue(buf.toString(StandardCharsets.UTF_8).contains("别的数据源写的"), buf.toString(StandardCharsets.UTF_8));
        assertTrue(new IngestCommand(new FakeNode(2000, 2009), new ClickHouseWriter(ch, "new"), out, 1)
                .run(2009L, 10, 4, true));
        assertEquals(10, count("blocks", "source = 'new'"));
        assertEquals(10, count("blocks"), "撤销提交后重写，不加 FINAL 也只有一份");
        assertEquals(10, count("transfers"));
    }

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

    // ===================== 解析版本 2：新表、新列、重刷旧块 =====================

    @Test
    void newTablesAndColumnsRoundTrip() {
        new ClickHouseWriter(ch, "s").write(List.of(StoreFixtures.everyTable(100, D)));
        String db = ch.database();
        assertEquals(BlockExtractor.VERSION, ch.queryLong("SELECT extractor_version FROM " + db + ".blocks"));
        assertEquals("=:o:", ch.query("SELECT substring(unhex(memo), 1, 4) AS m FROM " + db
                + ".transactions WHERE tx_index = 0").get(0).get("m").asText(), "备注存十六进制，unhex 还原字节");
        JsonNode a = ch.query("SELECT token, owner, spender, toString(amount_raw) AS amt FROM " + db + ".token_approvals").get(0);
        assertEquals(StoreFixtures.C, a.get("token").asText());
        assertEquals(BigInteger.TWO.pow(256).subtract(BigInteger.ONE).toString(), a.get("amt").asText(), "无限授权存得下");
        JsonNode e = ch.query("SELECT event, topic0, length(topics) AS n, data FROM " + db + ".contract_events").get(0);
        assertEquals("OFTSent", e.get("event").asText());
        assertEquals(2, e.get("n").asInt());
        assertEquals("approval_4_topics", ch.query("SELECT toString(reason) AS r FROM " + db
                + ".unparsed_logs WHERE log_index = 6").get(0).get("r").asText());
    }

    /** 模拟升级前写的块：blocks 的行不带 extractor_version 列，落成默认值 1（和服务器上老程序写的一样）。 */
    void markVersion1(List<BlockExtraction> blocks) {
        List<ObjectNode> old = new ArrayList<>();
        for (ObjectNode b : RowMapper.map(blocks, "s").blocks()) {
            ObjectNode o = b.deepCopy();
            o.remove("extractor_version");
            old.add(o);
        }
        ch.delete("DELETE FROM " + ch.database() + ".blocks WHERE block_number IN ("
                + String.join(",", blocks.stream().map(b -> String.valueOf(b.blockNumber())).toList()) + ")");
        ch.insert("blocks", old);
    }

    /**
     * refresh：只撤销旧版本的块、只删它们的明细；新版本的块（哪怕夹在中间）原样不动。之后照常写入就按新规则补回来，
     * 不加 FINAL 也没有重复。旧块跨两个月份分区，检查删除的时间条件没把别的分区漏掉。
     */
    @Test
    void refreshUncommitsOnlyOutdatedBlocksAndTheirDetailsAndTheRewriteHasNoDuplicates() {
        List<BlockExtraction> all = List.of(StoreFixtures.everyTable(100, D), StoreFixtures.everyTable(101, D + 3_000),
                StoreFixtures.everyTable(102, D + 6_000), StoreFixtures.everyTable(103, D + 9_000),
                StoreFixtures.everyTable(104, D + 40 * DAY_MS));
        ClickHouseWriter w = new ClickHouseWriter(ch, "s");
        w.write(all);
        Map<String, Long> full = new java.util.LinkedHashMap<>();
        for (String t : RowMapper.DETAIL_TABLES) {
            full.put(t, count(t));
        }
        markVersion1(List.of(all.get(0), all.get(1), all.get(2), all.get(4)));

        ClickHouseWriter.Outdated o = w.outdated(2, 0, 1_000);
        assertEquals(4, o.blocks());
        assertEquals("[100, 102] [104, 104]", o.ranges().stream().map(r -> "[" + r[0] + ", " + r[1] + "]")
                .collect(java.util.stream.Collectors.joining(" ")), "103 是新版本，把旧块切成两段");
        assertTrue(w.outdated(2, 101, 104).blocks() == 2, "按区间筛：101、102");

        Map<String, Long> deleted = w.uncommitOutdated(o);
        assertEquals(4L, deleted.get("blocks"));
        assertEquals(java.util.Set.of(103L), w.committed(0, 1_000), "只剩新版本的 103");
        for (String t : RowMapper.DETAIL_TABLES) {
            assertEquals(full.get(t) / 5, count(t), t + "：只剩 103 的明细");
            assertEquals(full.get(t) / 5 * 4, deleted.get(t), t + "：删掉的行数如实报告");
        }

        ClickHouseWriter.Result r = w.write(all);
        assertEquals(4, r.written());
        assertEquals(1, r.skipped());
        assertTrue(r.leftoversDeleted().isEmpty(), "明细已经一次删干净，重写时不用再逐批清");
        for (String t : RowMapper.DETAIL_TABLES) {
            assertEquals(full.get(t), count(t), t + "：重写后不加 FINAL 也没有重复");
        }
        assertTrue(w.outdated(2, 0, 1_000).isEmpty());
        assertEquals(5, count("blocks", "extractor_version = " + BlockExtractor.VERSION));
    }

    /** 同一个块合并前可能有两行（撤销后重写）：只要有一行是新版本，它就不算旧块，不能被撤销。 */
    @Test
    void aBlockWithAnyCurrentVersionRowIsNotOutdated() {
        BlockExtraction b = StoreFixtures.everyTable(100, D);
        ClickHouseWriter w = new ClickHouseWriter(ch, "s");
        w.write(List.of(b));
        ObjectNode old = RowMapper.map(List.of(b), "s").blocks().get(0).deepCopy();
        old.remove("extractor_version");
        ch.insert("blocks", List.of(old));
        assertEquals(2, count("blocks"), "一行版本 1、一行版本 2");
        assertTrue(w.outdated(2, 0, 1_000).isEmpty());
    }

    @Test
    void refreshCommandDryRunListsButDeletesNothing() {
        List<BlockExtraction> all = List.of(StoreFixtures.everyTable(100, D), StoreFixtures.everyTable(101, D + 3_000));
        ClickHouseWriter w = new ClickHouseWriter(ch, "s");
        w.write(all);
        markVersion1(all);
        ByteArrayOutputStream buf = new ByteArrayOutputStream();
        new RefreshCommand(w, new PrintStream(buf, true, StandardCharsets.UTF_8)).run(2, 0, null, true);
        String out = buf.toString(StandardCharsets.UTF_8);
        assertTrue(out.contains("2 个") && out.contains("100–101") && out.contains("没有删"), out);
        assertTrue(out.contains("TRUNCATE"), "块全都过时：说清楚真跑时会整表清空 " + out);
        assertEquals(2, count("blocks"));

        buf.reset();
        new RefreshCommand(w, new PrintStream(buf, true, StandardCharsets.UTF_8)).run(2, 0, null, false);
        assertEquals(0, count("blocks"));
        assertEquals(0, count("transactions"));
        buf.reset();
        new RefreshCommand(w, new PrintStream(buf, true, StandardCharsets.UTF_8)).run(2, 0, null, false);
        assertTrue(buf.toString(StandardCharsets.UTF_8).contains("一个块都没有"), "再跑一次什么都不做");
    }

    /**
     * 库里的块全都过时、没限定区间：整表清空。只清 blocks 和明细表，汇总表不动；每条 TRUNCATE 都关掉 50 GB 的删表上限
     * （这里的表很小，碰不到上限，所以从查询日志里查这条设置真的带上了；上限本身的行为另外实测过）。清空后照常重写，没有重复。
     */
    @Test
    void refreshTruncatesWhenEveryBlockIsOutdatedAndLeavesTheSummaryTablesAlone() {
        List<BlockExtraction> all = List.of(StoreFixtures.everyTable(100, D), StoreFixtures.everyTable(101, D + 3_000),
                StoreFixtures.everyTable(102, D + 40 * DAY_MS));
        ClickHouseWriter w = new ClickHouseWriter(ch, "s");
        w.write(all);
        Map<String, Long> full = new java.util.LinkedHashMap<>();
        for (String t : RowMapper.DETAIL_TABLES) {
            full.put(t, count(t));
        }
        markVersion1(all);
        ch.execute("INSERT INTO " + ch.database() + ".rollup_log (day, computed_at, first_block, last_block, rows_written)"
                + " VALUES ('2026-12-02', now(), 100, 101, 7)");

        ByteArrayOutputStream buf = new ByteArrayOutputStream();
        new RefreshCommand(w, new PrintStream(buf, true, StandardCharsets.UTF_8)).run(2, 0, null, false);
        assertTrue(buf.toString(StandardCharsets.UTF_8).contains("已清空（TRUNCATE）"), buf.toString(StandardCharsets.UTF_8));
        assertEquals(0, count("blocks"));
        for (String t : RowMapper.DETAIL_TABLES) {
            assertEquals(0, count(t), t);
        }
        assertEquals(1, count("rollup_log"), "汇总表不动");

        ch.execute("SYSTEM FLUSH LOGS");
        String truncates = " FROM system.query_log WHERE type = 'QueryFinish' AND query_kind = 'Drop'"
                + " AND has(databases, '" + ch.database() + "')";
        Set<String> truncated = new TreeSet<>();
        for (JsonNode r : ch.query("SELECT DISTINCT arrayJoin(tables) AS t" + truncates)) {
            truncated.add(r.get("t").asText().substring(ch.database().length() + 1));
        }
        Set<String> expected = new TreeSet<>(RowMapper.DETAIL_TABLES);
        expected.add("blocks");
        assertEquals(expected, truncated);
        assertEquals(0, ch.queryLong("SELECT count()" + truncates + " AND Settings['max_table_size_to_drop'] != '0'"),
                "每条 TRUNCATE 都要关掉删表上限，否则全量回填后的大表清不掉");

        assertEquals(3, w.write(all).written());
        for (String t : RowMapper.DETAIL_TABLES) {
            assertEquals(full.get(t), count(t), t + "：重写后没有重复");
        }
    }

    /** 给了区间，或者库里有新版本的块：只按段删旧块，绝不整表清空。 */
    @Test
    void refreshWithARangeOrAnyCurrentBlockDeletesOnlyTheOutdatedBlocks() {
        List<BlockExtraction> old = List.of(StoreFixtures.everyTable(100, D), StoreFixtures.everyTable(101, D + 3_000));
        ClickHouseWriter w = new ClickHouseWriter(ch, "s");
        w.write(old);
        markVersion1(old);
        ByteArrayOutputStream buf = new ByteArrayOutputStream();
        new RefreshCommand(w, new PrintStream(buf, true, StandardCharsets.UTF_8)).run(2, 101, null, false);
        assertTrue(buf.toString(StandardCharsets.UTF_8).contains("已撤销提交"), buf.toString(StandardCharsets.UTF_8));
        assertEquals(Set.of(100L), w.committed(0, 1_000), "给了 --from：区间外的旧块 100 留着");

        w.write(List.of(StoreFixtures.everyTable(102, D + 6_000)));
        buf.reset();
        new RefreshCommand(w, new PrintStream(buf, true, StandardCharsets.UTF_8)).run(2, 0, null, false);
        assertTrue(buf.toString(StandardCharsets.UTF_8).contains("已撤销提交"), buf.toString(StandardCharsets.UTF_8));
        assertEquals(Set.of(102L), w.committed(0, 1_000), "有新版本的块 102：只删旧块，102 留着");
        assertEquals(count("transactions", "block_number = 102"), count("transactions"));
    }

    /**
     * 解析版本 3 写进库再读出来：同一笔交易里合约代理的两条（只差序号）在 OPTIMIZE FINAL 之后还是两条；
     * 日志目录的行原样读回，匿名事件的 topic0 是空串。
     */
    @Test
    void version3RowsRoundTripAndContractDelegationsAreNotMerged() {
        BlockExtraction b = StoreFixtures.everyTable(100, D);
        String tx = b.transactions().get(1).txHash();
        List<com.amlproject.tron.extract.ResourceDelegation> delegations = List.of(
                new com.amlproject.tron.extract.ResourceDelegation(100, D, tx, 1, true, StoreFixtures.A, StoreFixtures.B,
                        "ENERGY", 5, false, 0, 2, true, 2),
                new com.amlproject.tron.extract.ResourceDelegation(100, D, tx, 1, true, StoreFixtures.A, StoreFixtures.B,
                        "ENERGY", 6, false, 0, 3, true, 1));
        List<com.amlproject.tron.extract.OtherLog> logs = List.of(b.otherLogs().get(0),
                new com.amlproject.tron.extract.OtherLog(100, D, 2, 9, StoreFixtures.C, ""));
        new ClickHouseWriter(ch, "s").write(List.of(new BlockExtraction(b.blockNumber(), b.blockHash(), b.parentHash(),
                b.blockTimeMs(), b.transactions(), b.transfers(), delegations, b.accountEvents(), b.blacklistEvents(),
                b.unparsedLogs(), b.approvals(), b.contractEvents(), logs, true, b.stats())));
        String db = ch.database();
        ch.execute("OPTIMIZE TABLE " + db + ".resource_delegations FINAL");
        assertEquals("2,3", ch.query("SELECT arrayStringConcat(arraySort(groupArray(toString(seq))), ',') AS s FROM "
                + db + ".resource_delegations").get(0).get("s").asText(), "只差序号的两条不能被合并");
        assertEquals(1, count("resource_delegations", "stake_version = 1 AND via_contract"));
        JsonNode l = ch.query("SELECT contract, topic0, tx_index, log_index FROM " + db
                + ".other_logs ORDER BY log_index").get(0);
        assertEquals(StoreFixtures.C, l.get("contract").asText());
        assertEquals(b.otherLogs().get(0).topic0(), l.get("topic0").asText());
        assertEquals(1, count("other_logs", "topic0 = ''"), "匿名事件");
    }

    /** 迁移里新建的表只要有 block_number（按块写的明细），就必须登记进清残留和重刷的清单。 */
    @Test
    void everyPerBlockTableInTheDatabaseIsInTheCleanupList() {
        Set<String> perBlock = new TreeSet<>();
        for (JsonNode r : ch.query("SELECT DISTINCT c.table AS t FROM system.columns c JOIN system.tables s"
                + " ON s.database = c.database AND s.name = c.table WHERE c.database = '" + ch.database()
                + "' AND c.name = 'block_number' AND s.engine LIKE '%MergeTree' AND c.table != 'blocks'")) {
            perBlock.add(r.get("t").asText());
        }
        assertEquals(perBlock, new TreeSet<>(RowMapper.DETAIL_TABLES));
    }
}
