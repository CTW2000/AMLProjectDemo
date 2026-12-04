package com.amlproject.tron.store;

import com.amlproject.tron.extract.BlockExtraction;
import com.amlproject.tron.extract.Transfer;
import com.amlproject.tron.extract.TransferType;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.Test;

import java.math.BigInteger;
import java.util.List;
import java.util.Map;

import static com.amlproject.tron.store.StoreFixtures.A;
import static com.amlproject.tron.store.StoreFixtures.B;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class RowMapperTest {

    static final long TIME_MS = 1_796_228_883_000L;

    @Test
    void everyTableGetsItsRowsWithDatabaseUnits() {
        RowMapper.Rows rows = RowMapper.map(List.of(StoreFixtures.everyTable(100, TIME_MS)), "api.zan.top");
        for (String t : RowMapper.INSERT_ORDER) {
            assertEquals(t.equals("transactions") ? 3 : t.equals("unparsed_logs") ? 2 : 1, rows.detail().get(t).size(), t);
        }
        ObjectNode tx = rows.detail().get("transactions").get(2);
        assertEquals(1_796_228_883L, tx.get("block_time").asLong(), "毫秒换成秒（Unix 时间戳），和服务器时区无关");
        assertEquals("{\"exchange_id\":7}", tx.get("raw_params").asText());
        assertEquals("{\"exchange_received_amount\":12345}", tx.get("raw_receipt").asText());
        assertTrue(tx.get("contract_ret").isNull(), "没有就写 null，不写空串");
        ObjectNode t = rows.detail().get("transfers").get(0);
        assertEquals(BigInteger.TWO.pow(200).toString(), t.get("amount_raw").asText(), "大整数按字符串写，不丢精度");
        assertEquals("trc20", t.get("transfer_type").asText());
        ObjectNode e = rows.detail().get("account_events").get(0);
        assertEquals(2, e.get("active_keys").size());
        ObjectNode b = rows.blocks().get(0);
        assertEquals("api.zan.top", b.get("source").asText());
        assertEquals(3, b.get("tx_count").asInt());
        assertTrue(b.get("internal_tx_recorded").asBoolean());
    }

    /** 解析版本 3：代理表的三列新字段，日志目录不存交易哈希，匿名事件的 topic0 是空串。 */
    @Test
    void version3ColumnsAreMapped() {
        RowMapper.Rows rows = RowMapper.map(List.of(StoreFixtures.everyTable(100, TIME_MS)), "s");
        ObjectNode d = rows.detail().get("resource_delegations").get(0);
        assertEquals(0, d.get("seq").asInt());
        assertEquals(false, d.get("via_contract").asBoolean());
        assertEquals(2, d.get("stake_version").asInt(), "用户直接发的 Stake 2.0 代理交易");
        ObjectNode l = rows.detail().get("other_logs").get(0);
        java.util.Set<String> columns = new java.util.HashSet<>();
        l.fieldNames().forEachRemaining(columns::add);
        assertEquals(java.util.Set.of("block_number", "block_time", "tx_index", "log_index", "contract", "topic0"),
                columns, "不存交易哈希");
        assertEquals(8, l.get("log_index").asInt());

        BlockExtraction b = StoreFixtures.everyTable(100, TIME_MS);
        BlockExtraction anonymous = new BlockExtraction(b.blockNumber(), b.blockHash(), b.parentHash(), b.blockTimeMs(),
                b.transactions(), b.transfers(), b.delegations(), b.accountEvents(), b.blacklistEvents(),
                b.unparsedLogs(), b.approvals(), b.contractEvents(),
                List.of(new com.amlproject.tron.extract.OtherLog(100, TIME_MS, 2, 9, "T", "")), true, b.stats());
        assertEquals("", RowMapper.map(List.of(anonymous), "s").detail().get("other_logs").get(0).get("topic0").asText());
        BlockExtraction bad = new BlockExtraction(b.blockNumber(), b.blockHash(), b.parentHash(), b.blockTimeMs(),
                b.transactions(), b.transfers(), b.delegations(), b.accountEvents(), b.blacklistEvents(),
                b.unparsedLogs(), b.approvals(), b.contractEvents(),
                List.of(new com.amlproject.tron.extract.OtherLog(100, TIME_MS, 2, 9, "T", "0xABCD")), true, b.stats());
        assertThrows(IllegalStateException.class, () -> RowMapper.map(List.of(bad), "s"), "topic0 要么空，要么 64 位小写哈希");
    }

    /** 一个合约一次调用代理给两个地址：序号不同就是两行，不能被排序键合并；序号相同才算重复。 */
    @Test
    void twoContractDelegationsInOneTransactionAreTwoRows() {
        BlockExtraction b = StoreFixtures.everyTable(100, TIME_MS);
        String tx = b.transactions().get(1).txHash();
        var first = new com.amlproject.tron.extract.ResourceDelegation(100, TIME_MS, tx, 1, true, A, B, "ENERGY", 1, false,
                0, 1, true, 2);
        var second = new com.amlproject.tron.extract.ResourceDelegation(100, TIME_MS, tx, 1, true, A, B, "ENERGY", 2, false,
                0, 2, true, 2);
        BlockExtraction two = new BlockExtraction(b.blockNumber(), b.blockHash(), b.parentHash(), b.blockTimeMs(),
                b.transactions(), b.transfers(), List.of(first, second), b.accountEvents(), b.blacklistEvents(),
                b.unparsedLogs(), b.approvals(), b.contractEvents(), b.otherLogs(), true, b.stats());
        assertEquals(2, RowMapper.map(List.of(two), "s").detail().get("resource_delegations").size());
        BlockExtraction same = new BlockExtraction(b.blockNumber(), b.blockHash(), b.parentHash(), b.blockTimeMs(),
                b.transactions(), b.transfers(), List.of(first, first), b.accountEvents(), b.blacklistEvents(),
                b.unparsedLogs(), b.approvals(), b.contractEvents(), b.otherLogs(), true, b.stats());
        assertThrows(IllegalStateException.class, () -> RowMapper.map(List.of(same), "s"));
    }

    /** ReplacingMergeTree 在同一条 INSERT 里就会把排序键相同的行合成一行，写进去会悄悄少一行，所以先拦下来。 */
    @Test
    void duplicateSortKeyFailsTheBlockInsteadOfLosingARowSilently() {
        Transfer t1 = StoreFixtures.trx(100, TIME_MS, 0, A, B, BigInteger.ONE);
        Transfer t2 = new Transfer(100, TIME_MS, t1.txHash(), 0, -1, TransferType.TRX, "TRX", A, B, BigInteger.TEN);
        BlockExtraction block = StoreFixtures.block(100, TIME_MS, List.of(t1, t2));
        IllegalStateException e = assertThrows(IllegalStateException.class,
                () -> RowMapper.map(List.of(block), "s"));
        assertTrue(e.getMessage().contains("transfers"), e.getMessage());
    }

    /** 每张表的排序键检查都要真的生效：把某张表的一行原样多放一份，必须整块失败，并且报出是哪张表。 */
    @Test
    void everyTableChecksItsSortKey() {
        BlockExtraction b = StoreFixtures.everyTable(100, TIME_MS);
        Map<String, BlockExtraction> doubled = new java.util.LinkedHashMap<>();
        for (String t : RowMapper.INSERT_ORDER) {
            doubled.put(t, doubling(b, t));
        }
        for (Map.Entry<String, BlockExtraction> e : doubled.entrySet()) {
            IllegalStateException x = assertThrows(IllegalStateException.class,
                    () -> RowMapper.map(List.of(e.getValue()), "s"), e.getKey());
            assertTrue(x.getMessage().contains("表 " + e.getKey() + " "), x.getMessage());
        }
        IllegalStateException x = assertThrows(IllegalStateException.class, () -> RowMapper.map(List.of(b, b), "s"));
        assertTrue(x.getMessage().contains("表 blocks "), x.getMessage());
    }

    private static <T> List<T> twice(List<T> rows) {
        List<T> out = new java.util.ArrayList<>(rows);
        out.addAll(rows);
        return out;
    }

    /** 只把 table 那张表的行原样多放一份。新表忘了在这里加分支时什么都不会翻倍，上面的 assertThrows 会变红。 */
    private static BlockExtraction doubling(BlockExtraction b, String table) {
        return new BlockExtraction(b.blockNumber(), b.blockHash(), b.parentHash(), b.blockTimeMs(),
                table.equals("transactions") ? twice(b.transactions()) : b.transactions(),
                table.equals("transfers") ? twice(b.transfers()) : b.transfers(),
                table.equals("resource_delegations") ? twice(b.delegations()) : b.delegations(),
                table.equals("account_events") ? twice(b.accountEvents()) : b.accountEvents(),
                table.equals("usdt_blacklist_events") ? twice(b.blacklistEvents()) : b.blacklistEvents(),
                table.equals("unparsed_logs") ? twice(b.unparsedLogs()) : b.unparsedLogs(),
                table.equals("token_approvals") ? twice(b.approvals()) : b.approvals(),
                table.equals("contract_events") ? twice(b.contractEvents()) : b.contractEvents(),
                table.equals("other_logs") ? twice(b.otherLogs()) : b.otherLogs(),
                b.internalTxRecorded(), b.stats());
    }

    @Test
    void hashesMustBe64LowercaseHex() {
        BlockExtraction ok = StoreFixtures.block(100, TIME_MS, List.of());
        BlockExtraction shortHash = new BlockExtraction(100, "abc", ok.parentHash(), TIME_MS, List.of(), List.of(),
                List.of(), List.of(), List.of(), List.of(), true, StoreFixtures.emptyStats());
        assertThrows(IllegalStateException.class, () -> RowMapper.map(List.of(shortHash), "s"),
                "FixedString(64) 遇到短值会悄悄补 \\0");
        BlockExtraction upper = new BlockExtraction(100, ok.blockHash().toUpperCase().replace('0', 'A'), ok.parentHash(),
                TIME_MS, List.of(), List.of(), List.of(), List.of(), List.of(), List.of(), true, StoreFixtures.emptyStats());
        assertThrows(IllegalStateException.class, () -> RowMapper.map(List.of(upper), "s"));
    }

    /**
     * 出块时间决定分区，清残留也按它筛。节点漏给时间戳时解析出 0（1970 年），这份数据会落进别的分区，
     * 下次同一个块按正确时间写入时清不掉它，两份永远合并不了。所以块号大于 0 时时间必须为正；
     * 超出 DateTime 能表示的范围（2106 年以后）也会被 JSON 悄悄回绕，一起拦下。
     */
    @Test
    void blockTimeMustBeUsable() {
        assertThrows(IllegalStateException.class, () -> RowMapper.map(List.of(StoreFixtures.block(100, 0, List.of())), "s"));
        assertThrows(IllegalStateException.class,
                () -> RowMapper.map(List.of(StoreFixtures.block(100, (1L << 32) * 1000, List.of())), "s"));
        assertEquals(0, RowMapper.map(List.of(StoreFixtures.block(0, 0, List.of())), "s").blocks().get(0)
                .get("block_time").asLong(), "创世块的时间就是 0");
    }

    /** 清残留用的表清单和写入用的表清单是两份：以后加新表只改了一份，新表的残留就清不掉。 */
    @Test
    void cleanupCoversEveryTableThatIsWritten() {
        java.util.Set<String> expected = new java.util.HashSet<>(RowMapper.INSERT_ORDER);
        expected.add("address_transfers");   // 物化视图写的
        assertEquals(expected, java.util.Set.copyOf(RowMapper.DETAIL_TABLES));
        assertEquals(RowMapper.INSERT_ORDER.size() + 1, RowMapper.DETAIL_TABLES.size());
    }

    // ===================== 解析版本 2 =====================

    @Test
    void blocksRowCarriesTheParserVersionSoOldBlocksCanBeFoundLater() {
        RowMapper.Rows rows = RowMapper.map(List.of(StoreFixtures.everyTable(100, 1_764_633_600_000L)), "s");
        assertEquals(com.amlproject.tron.extract.BlockExtractor.VERSION, rows.blocks().get(0).get("extractor_version").asInt(),
                "不写这一列会落成默认值 1，新块就被当成旧块，之后又被重刷一遍");
    }

    @Test
    void newTablesAndTheMemoColumnAreMapped() {
        RowMapper.Rows rows = RowMapper.map(List.of(StoreFixtures.everyTable(100, 1_764_633_600_000L)), "s");
        ObjectNode tx = rows.detail().get("transactions").get(0);
        assertEquals("3d3a6f3aff", tx.get("memo").asText());
        assertTrue(rows.detail().get("transactions").get(1).get("memo").isNull(), "没有备注写 NULL，不写空串");

        ObjectNode a = rows.detail().get("token_approvals").get(0);
        assertEquals(StoreFixtures.C, a.get("token").asText());
        assertEquals(A, a.get("owner").asText());
        assertEquals(B, a.get("spender").asText());
        assertEquals(BigInteger.TWO.pow(256).subtract(BigInteger.ONE).toString(), a.get("amount_raw").asText(),
                "UInt256 按十进制字符串写，不经过 double");
        assertEquals(1, a.get("log_index").asInt());

        ObjectNode e = rows.detail().get("contract_events").get(0);
        assertEquals("OFTSent", e.get("event").asText());
        assertEquals(2, e.get("topics").size());
        assertEquals("0123", e.get("data").asText());
    }

    @Test
    void twoApprovalsWithTheSameKeyInOneBlockAreRejected() {
        BlockExtraction base = StoreFixtures.everyTable(100, 1_764_633_600_000L);
        com.amlproject.tron.extract.TokenApproval a = base.approvals().get(0);
        BlockExtraction dup = new BlockExtraction(base.blockNumber(), base.blockHash(), base.parentHash(),
                base.blockTimeMs(), base.transactions(), base.transfers(), base.delegations(), base.accountEvents(),
                base.blacklistEvents(), base.unparsedLogs(), List.of(a, a), base.contractEvents(),
                base.internalTxRecorded(), base.stats());
        IllegalStateException ex = assertThrows(IllegalStateException.class, () -> RowMapper.map(List.of(dup), "s"));
        assertTrue(ex.getMessage().contains("token_approvals"), ex.getMessage());
    }

    @Test
    void contractEventTopic0MustBeA64CharLowercaseHash() {
        BlockExtraction base = StoreFixtures.everyTable(100, 1_764_633_600_000L);
        com.amlproject.tron.extract.ContractEvent e = base.contractEvents().get(0);
        BlockExtraction bad = new BlockExtraction(base.blockNumber(), base.blockHash(), base.parentHash(),
                base.blockTimeMs(), base.transactions(), base.transfers(), base.delegations(), base.accountEvents(),
                base.blacklistEvents(), base.unparsedLogs(), base.approvals(),
                List.of(new com.amlproject.tron.extract.ContractEvent(e.blockNumber(), e.blockTimeMs(), e.txHash(),
                        e.txIndex(), e.logIndex(), e.contract(), e.event(), "0x" + e.topic0(), e.topics(), e.data())),
                base.internalTxRecorded(), base.stats());
        assertThrows(IllegalStateException.class, () -> RowMapper.map(List.of(bad), "s"),
                "FixedString(64) 遇到 66 个字符会报错、短了会补 \\0；按 topic0 查就查不到");
    }

    /** 程序写的每张明细表都要在「清残留」的清单里，否则写到一半失败留下的行永远清不掉，重写后就重复了。 */
    @Test
    void everyTableTheWriterWritesIsInTheLeftoverCleanupList() {
        java.util.Set<String> expected = new java.util.TreeSet<>(RowMapper.INSERT_ORDER);
        expected.add("address_transfers"); // 物化视图从 transfers 写进去的
        assertEquals(expected, new java.util.TreeSet<>(RowMapper.DETAIL_TABLES));
    }
}
