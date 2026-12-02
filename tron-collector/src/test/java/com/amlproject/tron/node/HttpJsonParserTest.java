package com.amlproject.tron.node;

import com.amlproject.tron.node.model.Block;
import com.amlproject.tron.node.model.TransactionInfo;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.io.InputStream;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class HttpJsonParserTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    static JsonNode fixture(String name) throws IOException {
        try (InputStream in = HttpJsonParserTest.class.getResourceAsStream("/fixtures/" + name)) {
            return MAPPER.readTree(in);
        }
    }

    @Test
    void parsesBlockHeaderAndTransactionsInOrder() throws IOException {
        Block b = HttpJsonParser.parseBlock(fixture("block-two-txs.json")).orElseThrow();
        assertEquals(78124999L, b.number());
        assertEquals(1764655200000L, b.timestampMs());
        assertEquals("41a2726afbecbd8e936000ed684cef5e2f5cf43008", b.witnessAddress());
        assertEquals(2, b.transactions().size());

        var trx = b.transactions().get(0);
        assertEquals(0, trx.indexInBlock());
        assertEquals("TransferContract", trx.contractType());
        assertEquals("SUCCESS", trx.contractRet());
        assertEquals(1500000L, trx.parameter().path("amount").asLong());

        var call = b.transactions().get(1);
        assertEquals(1, call.indexInBlock());
        assertEquals("TriggerSmartContract", call.contractType());
        assertEquals("REVERT", call.contractRet());
        assertEquals("41a614f803b6fd780986a42c78ec9c7f77e6ded13c", call.parameter().path("contract_address").asText());
    }

    @Test
    void emptyObjectMeansNoBlock() throws IOException {
        assertTrue(HttpJsonParser.parseBlock(MAPPER.readTree("{}")).isEmpty());
    }

    @Test
    void genesisBlockWithoutNumberFieldIsBlockZero() throws IOException {
        // protobuf 的 JSON 会省略等于默认值的字段，所以 0 号块没有 number 字段
        JsonNode genesis = MAPPER.readTree("""
                {"blockID":"g","block_header":{"raw_data":{"timestamp":1529891469000}}}""");
        Block b = HttpJsonParser.parseBlock(genesis).orElseThrow();
        assertEquals(0L, b.number());
        assertTrue(b.transactions().isEmpty());
        assertNull(b.parentHash());
    }

    @Test
    void parsesReceiptsWithLogsAndInternalTransactions() throws IOException {
        List<TransactionInfo> infos = HttpJsonParser.parseTransactionInfos(fixture("txinfos-two.json"));
        assertEquals(2, infos.size());

        TransactionInfo plain = infos.get(0);
        assertEquals(0L, plain.feeSun(), "没有 fee 字段 = 手续费为 0（只用了免费带宽）");
        assertFalse(plain.failed());
        assertNull(plain.receiptResult());
        assertTrue(plain.logs().isEmpty());
        assertTrue(plain.internalTransactions().isEmpty());

        TransactionInfo usdt = infos.get(1);
        assertEquals(13844850L, usdt.feeSun());
        assertEquals("SUCCESS", usdt.receiptResult());
        assertEquals(1, usdt.logs().size());
        assertEquals("a614f803b6fd780986a42c78ec9c7f77e6ded13c", usdt.logs().get(0).address());
        assertEquals(3, usdt.logs().get(0).topics().size());

        assertEquals(1, usdt.internalTransactions().size());
        var it = usdt.internalTransactions().get(0);
        assertEquals("41a614f803b6fd780986a42c78ec9c7f77e6ded13c", it.callerAddress());
        assertEquals(2, it.callValues().size());
        assertEquals(2000000L, it.callValues().get(0).amount());
        assertNull(it.callValues().get(0).tokenId(), "没有 tokenId = TRX");
        assertEquals(0L, it.callValues().get(1).amount(), "空对象 {} = 金额 0");
        assertFalse(it.rejected());
    }

    @Test
    void failedReceiptIsFlagged() throws IOException {
        List<TransactionInfo> infos = HttpJsonParser.parseTransactionInfos(MAPPER.readTree("""
                [{"id":"x","blockNumber":5,"result":"FAILED","receipt":{"result":"OUT_OF_ENERGY"}}]"""));
        assertTrue(infos.get(0).failed());
        assertEquals("OUT_OF_ENERGY", infos.get(0).receiptResult());
    }

    @Test
    void emptyBlockReceiptsMayComeBackAsObject() throws IOException {
        assertTrue(HttpJsonParser.parseTransactionInfos(MAPPER.readTree("{}")).isEmpty());
        assertTrue(HttpJsonParser.parseTransactionInfos(MAPPER.readTree("[]")).isEmpty());
    }
}
