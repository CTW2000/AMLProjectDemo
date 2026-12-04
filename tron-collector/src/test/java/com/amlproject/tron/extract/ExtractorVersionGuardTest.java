package com.amlproject.tron.extract;

import com.amlproject.tron.node.BlockWithReceipts;
import com.amlproject.tron.node.HttpJsonParser;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.net.URISyntaxException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * 防「改了解析规则、忘了升版本号」：那样旧块永远不会被 refresh 找出来，库里新旧规则的数据混在一起，查不出来。
 *
 * <p>做法：把全部真实样本（fixtures/real 下的块、日志样本、老式质押样本）解析一遍，对会写进库的结果算一个指纹，
 * 和登记在当前 {@link BlockExtractor#VERSION} 下的指纹比。规则一改（多存、少存、改了哪个字段）指纹就变，这里变红：
 * 是有意改的，就把 VERSION 加 1，再把新指纹登记到新版本号下；不是有意的，就是改出了 bug。
 * 只算写库的内容，不算 ExtractionStats（统计不进库，改统计不用重刷）。
 *
 * <p>覆盖不到的：样本里没出现的规则（比如合约代执行的代理只有手写用例）改了，指纹不变。
 */
class ExtractorVersionGuardTest {

    /** 解析版本 → 这批样本的输出指纹。 */
    static final Map<Integer, String> FINGERPRINTS = Map.of(
            3, "a0fa321953d6eb4e4106022c3c31a06d2865a1d0623b5505ea61739ce6d7c02d");

    @Test
    void changedOutputComesWithANewVersion() throws Exception {
        assertEquals(FINGERPRINTS.get(BlockExtractor.VERSION), fingerprint(),
                "解析输出和登记的不一样。有意改了规则：BlockExtractor.VERSION 加 1，把新指纹登记到新版本号下，"
                        + "上线后用 refresh 重刷旧块；不是有意的：就是改出了问题");
    }

    static String fingerprint() throws IOException, URISyntaxException, NoSuchAlgorithmException {
        MessageDigest sha = MessageDigest.getInstance("SHA-256");
        Path dir = Path.of(ExtractorVersionGuardTest.class.getResource("/fixtures/real").toURI());
        ObjectMapper mapper = new ObjectMapper();
        List<Path> blocks;
        try (Stream<Path> s = Files.list(dir)) {
            blocks = s.filter(p -> p.getFileName().toString().matches("block-\\d+\\.json")).sorted().toList();
        }
        for (Path p : blocks) {
            String n = p.getFileName().toString().replaceAll("\\D", "");
            var block = HttpJsonParser.parseBlock(mapper.readTree(p.toFile())).orElseThrow();
            var infos = HttpJsonParser.parseTransactionInfos(mapper.readTree(dir.resolve("txinfos-" + n + ".json").toFile()));
            add(sha, new BlockExtractor().extract(BlockWithReceipts.of(block, infos)));
        }
        for (String sample : List.of("memo_thorchain_trx_transfer", "layerzero_oft_usdt0_send", "justlend_energy_rent",
                "justlend_energy_return", "usdc_blacklisted", "usdc_unblacklisted")) {
            if (RealLogSamplesTest.SAMPLES.path(sample).has("info")) {
                add(sha, RealLogSamplesTest.extract(sample));
            }
        }
        for (String sample : List.of("freeze", "unfreeze")) {
            var s = StakeV1SamplesTest.SAMPLES.path(sample);
            add(sha, StakeV1SamplesTest.extract(s.path("tx"), s.path("info")));
        }
        return HexFormat.of().formatHex(sha.digest());
    }

    /** 会写进库的部分：块信息和每一类行（record 的 toString 是确定的）。 */
    private static void add(MessageDigest sha, BlockExtraction b) {
        String s = String.join("|", String.valueOf(b.blockNumber()), b.blockHash(), b.parentHash(),
                String.valueOf(b.blockTimeMs()), b.transactions().toString(), b.transfers().toString(),
                b.delegations().toString(), b.accountEvents().toString(), b.blacklistEvents().toString(),
                b.unparsedLogs().toString(), b.approvals().toString(), b.contractEvents().toString(),
                b.otherLogs().toString(), String.valueOf(b.internalTxRecorded()));
        sha.update(s.getBytes(StandardCharsets.UTF_8));
    }
}
