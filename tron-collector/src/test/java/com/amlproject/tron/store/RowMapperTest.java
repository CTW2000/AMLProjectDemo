package com.amlproject.tron.store;

import com.amlproject.tron.extract.BlockExtraction;
import com.amlproject.tron.extract.Transfer;
import com.amlproject.tron.extract.TransferType;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.Test;

import java.math.BigInteger;
import java.util.List;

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
}
