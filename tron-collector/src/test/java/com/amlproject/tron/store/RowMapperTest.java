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
            assertEquals(t.equals("transactions") ? 3 : 1, rows.detail().get(t).size(), t);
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
        doubled.put("transactions", with(b, twice(b.transactions()), b.transfers(), b.delegations(), b.accountEvents(),
                b.blacklistEvents(), b.unparsedLogs()));
        doubled.put("transfers", with(b, b.transactions(), twice(b.transfers()), b.delegations(), b.accountEvents(),
                b.blacklistEvents(), b.unparsedLogs()));
        doubled.put("resource_delegations", with(b, b.transactions(), b.transfers(), twice(b.delegations()),
                b.accountEvents(), b.blacklistEvents(), b.unparsedLogs()));
        doubled.put("account_events", with(b, b.transactions(), b.transfers(), b.delegations(), twice(b.accountEvents()),
                b.blacklistEvents(), b.unparsedLogs()));
        doubled.put("usdt_blacklist_events", with(b, b.transactions(), b.transfers(), b.delegations(), b.accountEvents(),
                twice(b.blacklistEvents()), b.unparsedLogs()));
        doubled.put("unparsed_logs", with(b, b.transactions(), b.transfers(), b.delegations(), b.accountEvents(),
                b.blacklistEvents(), twice(b.unparsedLogs())));
        assertEquals(java.util.Set.copyOf(RowMapper.INSERT_ORDER), doubled.keySet(), "每张直接写的表都要有一个用例");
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

    private static BlockExtraction with(BlockExtraction b, List<com.amlproject.tron.extract.TxSummary> txs,
                                        List<Transfer> transfers,
                                        List<com.amlproject.tron.extract.ResourceDelegation> delegations,
                                        List<com.amlproject.tron.extract.AccountEvent> events,
                                        List<com.amlproject.tron.extract.BlacklistEvent> blacklist,
                                        List<com.amlproject.tron.extract.UnparsedLog> unparsed) {
        return new BlockExtraction(b.blockNumber(), b.blockHash(), b.parentHash(), b.blockTimeMs(), txs, transfers,
                delegations, events, blacklist, unparsed, b.internalTxRecorded(), b.stats());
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
}
