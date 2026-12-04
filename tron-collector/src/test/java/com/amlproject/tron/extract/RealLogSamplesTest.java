package com.amlproject.tron.extract;

import com.amlproject.tron.node.BlockWithReceipts;
import com.amlproject.tron.node.HttpJsonParser;
import com.amlproject.tron.node.model.Block;
import com.amlproject.tron.node.model.Transaction;
import com.amlproject.tron.node.model.TransactionInfo;
import com.amlproject.tron.node.model.contract.TriggerSmartContract;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.HexFormat;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 用链上真实交易的节点原文核对解析版本 2：白名单事件、授权、备注。样本 2026-12-04 取自 java-tron HTTP 接口
 * （fixtures/real/log-samples-2026-12-04.json，每笔的块号和交易哈希都在里面，可以去 Tronscan 对照）。
 * 同一笔交易里不在白名单的事件（JustLend 的 RentIndex、OrderIndex，LayerZero 的手续费事件）也在样本里，必须不存。
 */
class RealLogSamplesTest {

    static final JsonNode SAMPLES = load();

    static JsonNode load() {
        try (InputStream in = RealLogSamplesTest.class.getResourceAsStream("/fixtures/real/log-samples-2026-12-04.json")) {
            return new ObjectMapper().readTree(in);
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
    }

    /** 把一条真实回执放进一个只有这笔交易的块里解析。 */
    static BlockExtraction extract(String sample) {
        JsonNode info = SAMPLES.path(sample).path("info");
        TransactionInfo receipt = HttpJsonParser.parseTransactionInfos(
                JsonNodeFactory.instance.arrayNode().add(info)).get(0);
        Transaction tx = new Transaction(receipt.txId(), 0, "SUCCESS",
                new TriggerSmartContract("41" + "11".repeat(20), info.path("contract_address").asText(), "", 0, 0, 0));
        Block block = new Block(receipt.blockNumber(), "h", "p", 1_796_000_000_000L, null, List.of(tx));
        return new BlockExtractor().extract(BlockWithReceipts.of(block, List.of(receipt)));
    }

    static List<String> events(BlockExtraction r) {
        return r.contractEvents().stream().map(ContractEvent::event).toList();
    }

    @Test
    void layerZeroUsdt0SendKeepsPacketSentAndOftSentButNotTheFeeEvents() {
        BlockExtraction r = extract("layerzero_oft_usdt0_send");
        assertEquals(List.of("PacketSent", "OFTSent"), events(r), "5 条日志：USDT 转账、2 条手续费事件、PacketSent、OFTSent");
        assertEquals(List.of(3, 4), r.contractEvents().stream().map(ContractEvent::logIndex).toList());
        assertEquals("TAy9xwjYjBBN6kutzrZJaAZJHCAejjK1V9", r.contractEvents().get(0).contract(), "LayerZero 端点");
        assertEquals("TFG4wBaDQ8sHWWP1ACeSGnoNR6RRzevLPt", r.contractEvents().get(1).contract(), "USDT0 的 OFT 合约");
        assertEquals(1, r.transfers().size(), "同一笔里的 USDT 转账照常进转账表");
        assertEquals(704, r.contractEvents().get(0).data().length(), "data 原样，不截断");
    }

    @Test
    void justLendRentAndReturnKeepTheirTwoEventsEach() {
        BlockExtraction rent = extract("justlend_energy_rent");
        assertEquals(List.of("ResourceRented", "RentResource"), events(rent), "RentIndex、OrderIndex 不存");
        BlockExtraction ret = extract("justlend_energy_return");
        assertEquals(List.of("ResourceReturned", "ReturnResource"), events(ret));
        for (ContractEvent e : rent.contractEvents()) {
            assertEquals("TU2MJ5Veik1LRAgjeSzEdvmDYx7mefJZvd", e.contract(), "JustLend 能量租赁合约");
        }
        assertEquals(4, ret.contractEvents().get(0).topics().size(), "ResourceReturned 的 resourceType 在 topic3");
    }

    @Test
    void usdcBlacklistEventsHaveNoDataKeyAndAreKeptWithEmptyData() {
        for (String sample : List.of("usdc_blacklisted", "usdc_unblacklisted")) {
            BlockExtraction r = extract(sample);
            assertEquals(1, r.contractEvents().size(), sample);
            ContractEvent e = r.contractEvents().get(0);
            assertEquals("", e.data(), sample);
            assertEquals("TEkxiTehnzSmSe2XqrBj4w32RUN966rdz8", e.contract(), "USDC");
            assertTrue(r.unparsedLogs().isEmpty());
        }
        assertEquals("Blacklisted", events(extract("usdc_blacklisted")).get(0));
        assertEquals("UnBlacklisted", events(extract("usdc_unblacklisted")).get(0));
    }

    /** THORChain 兑换的备注：节点给十六进制，原样存；解出来就是另一条链上的收款指令。 */
    @Test
    void thorchainMemoIsReadAsHexAndDecodesToTheSwapInstruction() {
        JsonNode sample = SAMPLES.path("memo_thorchain_trx_transfer");
        JsonNode vf = sample.path("visible_false");
        ObjectNode rawData = JsonNodeFactory.instance.objectNode();
        rawData.put("data", vf.path("data").asText());
        rawData.set("contract", JsonNodeFactory.instance.arrayNode().add(vf.path("contract")));
        ObjectNode tx = JsonNodeFactory.instance.objectNode().put("txID", vf.path("txID").asText());
        tx.set("raw_data", rawData);
        ObjectNode block = JsonNodeFactory.instance.objectNode().put("blockID", "00".repeat(32));
        block.set("block_header", JsonNodeFactory.instance.objectNode().set("raw_data",
                JsonNodeFactory.instance.objectNode().put("number", sample.path("block").asLong()).put("timestamp", 1L)));
        block.set("transactions", JsonNodeFactory.instance.arrayNode().add(tx));

        Transaction parsed = HttpJsonParser.parseBlock(block).orElseThrow().transactions().get(0);
        assertEquals(vf.path("data").asText(), parsed.memo());
        assertEquals(sample.path("data_utf8").asText(),
                new String(HexFormat.of().parseHex(parsed.memo()), StandardCharsets.UTF_8));
        assertEquals(sample.path("visible_true").path("data").asText(), parsed.memo(),
                "visible=true 和 false 下备注原文一样，换参数也不会存成两种样子");
    }

    /**
     * 解析版本 3 的日志目录：同一笔交易里没进任何表的事件各记一行，进了表的不重复记。
     * JustLend 租能量那笔里不在白名单的 RentIndex、OrderIndex 类事件，LayerZero 那笔里的手续费事件，都该在目录里。
     */
    @Test
    void eventsOutsideEveryTableAreListedInTheDirectory() {
        for (String sample : List.of("layerzero_oft_usdt0_send", "justlend_energy_rent", "justlend_energy_return")) {
            BlockExtraction r = extract(sample);
            JsonNode logs = SAMPLES.path(sample).path("info").path("log");
            int stored = r.transfers().size() + r.approvals().size() + r.contractEvents().size()
                    + r.unparsedLogs().size() + r.blacklistEvents().size();
            assertEquals(logs.size(), stored + r.otherLogs().size(), sample + "：每条日志恰好进一个地方");
            for (OtherLog l : r.otherLogs()) {
                JsonNode raw = logs.get(l.logIndex());
                String topic0 = raw.path("topics").size() == 0 ? "" : raw.path("topics").get(0).asText();
                assertEquals(topic0.toLowerCase(java.util.Locale.ROOT), l.topic0(), sample);
                assertTrue(!ContractEvents.ALLOWLIST.containsKey(l.topic0()), sample);
            }
            assertTrue(!r.otherLogs().isEmpty(), sample + "：样本里有白名单外的事件");
        }
    }
}
