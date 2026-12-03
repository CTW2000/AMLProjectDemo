package com.amlproject.tron.extract;

import com.amlproject.tron.address.TronAddress;
import com.amlproject.tron.node.BlockWithReceipts;
import com.amlproject.tron.node.HttpJsonParser;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

import java.math.BigInteger;
import java.nio.file.Path;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 用 6 笔真实的 USDT 黑名单交易核对解析（2026-12-03 从 TronGrid 公共接口抓取，见 fixtures/usdt-blacklist）。
 * 对照答案是 TronGrid 事件接口解码后的结果（expected.json），和我们的解析代码无关。
 *
 * <p>这批样例纠正过一个假设：以太坊版 USDT 的黑名单事件参数不带 indexed，TRON 版带，地址在 topics[1]。
 * 另外，这几笔交易的最外层调用的是多签合约，黑名单事件是 USDT 在内部调用里发出的，所以必须按日志的发出合约识别。
 */
class UsdtBlacklistFixturesTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final Map<String, BlacklistEvent.Kind> KINDS = Map.of("AddedBlackList", BlacklistEvent.Kind.ADDED,
            "RemovedBlackList", BlacklistEvent.Kind.REMOVED, "DestroyedBlackFunds", BlacklistEvent.Kind.DESTROYED);

    static Path dir() throws Exception {
        return Path.of(UsdtBlacklistFixturesTest.class.getResource("/fixtures/usdt-blacklist").toURI());
    }

    static BlockExtraction extract(long block) throws Exception {
        var b = HttpJsonParser.parseBlock(MAPPER.readTree(dir().resolve("block-" + block + ".json").toFile())).orElseThrow();
        var infos = HttpJsonParser.parseTransactionInfos(MAPPER.readTree(dir().resolve("txinfos-" + block + ".json").toFile()));
        return new BlockExtractor().extract(BlockWithReceipts.of(b, infos));
    }

    @Test
    void everyRealBlacklistEventMatchesTronGrid() throws Exception {
        JsonNode expected = MAPPER.readTree(dir().resolve("expected.json").toFile()).path("events");
        assertEquals(6, expected.size());
        for (JsonNode e : expected) {
            BlockExtraction r = extract(e.path("block").asLong());
            String what = e.path("event").asText() + " " + e.path("tx").asText().substring(0, 10);
            assertEquals(1, r.blacklistEvents().size(), what);
            BlacklistEvent got = r.blacklistEvents().get(0);
            assertEquals(e.path("tx").asText(), got.txHash(), what);
            assertEquals(KINDS.get(e.path("event").asText()), got.kind(), what);
            assertEquals(TronAddress.hexToBase58(e.path("address_hex").asText()), got.address(), what);
            assertEquals(new BigInteger(e.path("amount").asText()), got.amountRaw(), what);
            assertEquals(1, got.logIndex(), what + "：3 条日志里的第 2 条（第 1、3 条是多签合约自己的事件）");
            assertTrue(r.unparsedLogs().isEmpty(), what + "：多签合约的其他事件不关心，也不算没解析");
            assertTrue(r.transfers().isEmpty(), what + "：内部调用没带钱，不是转账");
        }
    }
}
