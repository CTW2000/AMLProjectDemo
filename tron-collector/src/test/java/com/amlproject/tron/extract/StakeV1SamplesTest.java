package com.amlproject.tron.extract;

import com.amlproject.tron.address.TronAddress;
import com.amlproject.tron.node.BlockWithReceipts;
import com.amlproject.tron.node.HttpJsonParser;
import com.amlproject.tron.node.model.Block;
import com.amlproject.tron.node.model.TransactionInfo;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.io.InputStream;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 老式质押（Stake 1.0）代理的真实交易：块 32,000,000 的 FreezeBalanceContract（代理 850 TRX 的能量）和
 * 块 36,000,000 的 UnfreezeBalanceContract（收回 732 TRX，数量只在回执的 unfreeze_amount）。
 * 节点原文 2026-12-04 取自 java-tron HTTP 接口（fixtures/real/stake1-samples-2026-12-04.json）。
 * 解析版本 2 及以前这两笔只记了类型和发起方，代理表 0 行。
 */
class StakeV1SamplesTest {

    static final JsonNode SAMPLES = load();

    static JsonNode load() {
        try (InputStream in = StakeV1SamplesTest.class.getResourceAsStream("/fixtures/real/stake1-samples-2026-12-04.json")) {
            return new ObjectMapper().readTree(in);
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
    }

    /** 节点原文拼成只有这一笔交易的块，走和 sync 一样的解析路径。 */
    static BlockExtraction extract(JsonNode tx, JsonNode info) {
        ObjectNode block = blockHeaderOf(info).deepCopy();
        block.set("transactions", JsonNodeFactory.instance.arrayNode().add(tx));
        Block b = HttpJsonParser.parseBlock(block).orElseThrow();
        TransactionInfo r = HttpJsonParser.parseTransactionInfos(JsonNodeFactory.instance.arrayNode().add(info)).get(0);
        return new BlockExtractor().extract(BlockWithReceipts.of(b, List.of(r)));
    }

    static JsonNode blockHeaderOf(JsonNode info) {
        String which = info.path("blockNumber").asLong() == 32_000_000L ? "freeze" : "unfreeze";
        return SAMPLES.path(which).path("header");
    }

    static String base58(String hex) {
        return TronAddress.hexToBase58(hex);
    }

    @Test
    void freezeWithAReceiverIsAStake1Delegation() {
        JsonNode s = SAMPLES.path("freeze");
        BlockExtraction r = extract(s.path("tx"), s.path("info"));
        assertEquals(1, r.delegations().size());
        ResourceDelegation d = r.delegations().get(0);
        JsonNode v = s.path("tx").path("raw_data").path("contract").get(0).path("parameter").path("value");
        assertTrue(d.delegate());
        assertEquals(base58(v.path("owner_address").asText()), d.ownerAddress());
        assertEquals(base58(v.path("receiver_address").asText()), d.receiverAddress());
        assertEquals("ENERGY", d.resource());
        assertEquals(850_000_000L, d.balanceSun());
        assertEquals(1, d.stakeVersion());
        assertEquals(0, d.seq());
        assertEquals(false, d.viaContract());
        assertEquals(base58(v.path("receiver_address").asText()), r.transactions().get(0).targetAddress(),
                "交易摘要的对象地址也是借用方");
    }

    @Test
    void unfreezeWithAReceiverTakesTheAmountFromTheReceipt() {
        JsonNode s = SAMPLES.path("unfreeze");
        BlockExtraction r = extract(s.path("tx"), s.path("info"));
        assertEquals(1, r.delegations().size());
        ResourceDelegation d = r.delegations().get(0);
        assertEquals(false, d.delegate());
        assertEquals(732_000_000L, d.balanceSun(), "收回数量只在回执 unfreeze_amount");
        assertEquals("ENERGY", d.resource());
        assertEquals(1, d.stakeVersion());
    }

    /** BANDWIDTH 是枚举第 0 个值，节点的 JSON 里不出现 resource 字段。 */
    @Test
    void missingResourceMeansBandwidth() {
        JsonNode s = SAMPLES.path("freeze");
        ObjectNode tx = s.path("tx").deepCopy();
        ((ObjectNode) tx.path("raw_data").path("contract").get(0).path("parameter").path("value")).remove("resource");
        assertEquals("BANDWIDTH", extract(tx, s.path("info")).delegations().get(0).resource());
    }

    /** 不带接收方是给自己质押，不是代理。 */
    @Test
    void freezeForYourselfIsNotADelegation() {
        JsonNode s = SAMPLES.path("freeze");
        ObjectNode tx = s.path("tx").deepCopy();
        ((ObjectNode) tx.path("raw_data").path("contract").get(0).path("parameter").path("value"))
                .remove("receiver_address");
        BlockExtraction r = extract(tx, s.path("info"));
        assertTrue(r.delegations().isEmpty());
        assertEquals(null, r.transactions().get(0).targetAddress());
    }

    /** 收回成功、回执却没有数量：不写 0，整块失败重试。 */
    @Test
    void unfreezeWithoutAmountInTheReceiptFailsTheBlock() {
        JsonNode s = SAMPLES.path("unfreeze");
        ObjectNode info = s.path("info").deepCopy();
        info.remove("unfreeze_amount");
        IllegalStateException e = assertThrows(IllegalStateException.class, () -> extract(s.path("tx"), info));
        assertTrue(e.getMessage().contains("unfreeze_amount"), e.getMessage());
    }

    /** 失败的交易不产生代理。 */
    @Test
    void aFailedFreezeIsNotADelegation() {
        JsonNode s = SAMPLES.path("freeze");
        ObjectNode info = s.path("info").deepCopy();
        info.put("result", "FAILED");
        assertTrue(extract(s.path("tx"), info).delegations().isEmpty());
    }
}
