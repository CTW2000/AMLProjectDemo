package com.amlproject.tron.extract;

import com.amlproject.tron.capture.CaptureCommand;
import com.amlproject.tron.node.BlockWithReceipts;
import com.amlproject.tron.node.HistoryCoverage;
import com.amlproject.tron.node.HttpJsonParser;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.DynamicTest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestFactory;

import java.io.IOException;
import java.net.URISyntaxException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 用真实交易核对解析规则：样例是 capture 命令在 Mac 上从 ZAN 抓的节点原始数据，
 * 对照答案是同一批交易在 Tronscan 上的解析结果。Tronscan 是独立的第三方，两边逐笔一致，
 * 才能说明我们抽出的转账没有漏、没有多，地址、金额、币种、成败、手续费都对。
 *
 * <p>样例文件在 src/test/resources/fixtures/real，每个块 4 个文件：
 * block-N.json（只留被挑中的交易）、txinfos-N.json（这些交易的回执）、
 * manifest-N.json（挑中的交易和它代表的种类）、tronscan-N.json（Tronscan 的解析结果）。
 *
 * <p>为了让对照答案独立于被测代码，「应有的转账」完全从 Tronscan 的字段推出来，不调用 BlockExtractor 的任何规则。
 * 明确<b>不</b>核对的：
 * <ul>
 *   <li>数据源没记内部交易的块里的内部转账（见 source.json，这是数据源缺口，不是解析错误）；</li>
 *   <li>我们还没解析的交易类型（OtherContract）的操作对象，我们记为空，Tronscan 可能有值；</li>
 *   <li>NFT（Tronscan tokenType=trc721），我们只计数不入转账表。</li>
 * </ul>
 * 部署合约（类型 30）附带 TRX 的规则写进了对照逻辑，但还没有真实样例，只有 BlockExtractorTest 的手写用例。
 */
class RealFixturesTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final Pattern MANIFEST = Pattern.compile("manifest-(\\d+)\\.json");

    /** Tronscan 用数字表示交易类型，这里是本项目会遇到的几种。 */
    private static final Map<Integer, String> CONTRACT_TYPES = Map.ofEntries(
            Map.entry(0, "AccountCreateContract"),
            Map.entry(1, "TransferContract"),
            Map.entry(2, "TransferAssetContract"),
            Map.entry(4, "VoteWitnessContract"),
            Map.entry(11, "FreezeBalanceContract"),
            Map.entry(12, "UnfreezeBalanceContract"),
            Map.entry(13, "WithdrawBalanceContract"),
            Map.entry(30, "CreateSmartContract"),
            Map.entry(31, "TriggerSmartContract"),
            Map.entry(54, "FreezeBalanceV2Contract"),
            Map.entry(55, "UnfreezeBalanceV2Contract"),
            Map.entry(56, "WithdrawExpireUnfreezeContract"),
            Map.entry(57, "DelegateResourceContract"),
            Map.entry(58, "UnDelegateResourceContract"));

    /**
     * 内部交易里哪些算转账：按 java-tron Program.java，默认只保存 call、create、suicide；
     * 质押、代理、投票等（vm.saveFeaturedInternalTx 打开时才出现）的金额不是转账。这里独立写一份，不引用被测代码的常量。
     */
    private static final Set<String> TRONSCAN_TRANSFER_NOTES = Set.of("call", "create", "suicide",
            "withdrawExpireUnfreezeWhileSuiciding");

    /** 我们已经解析出操作对象的交易类型；这些类型的操作对象必须和 Tronscan 的 toAddress 一致（都为空也算一致）。 */
    private static final Set<String> TYPES_WITH_TARGET_PARSED = Set.of("TransferContract", "TransferAssetContract",
            "TriggerSmartContract", "CreateSmartContract", "DelegateResourceContract", "UnDelegateResourceContract",
            "AccountCreateContract", "FreezeBalanceV2Contract", "UnfreezeBalanceV2Contract");

    /**
     * 一笔被挑中的交易：我们的解析结果 + Tronscan 的解析结果。
     *
     * @param sourceHasInternalTx 数据源在这个块有没有记录内部交易（见 source.json）
     */
    record Case(long block, String hash, List<String> labels, TxSummary ours, List<Transfer> ourTransfers,
                JsonNode tronscan, boolean sourceHasInternalTx) {
        String name() {
            return "块 " + block + " " + String.join("、", labels) + " " + hash.substring(0, 10)
                    + (sourceHasInternalTx ? "" : "（数据源这段没记内部交易）");
        }
    }

    static Path dir() throws URISyntaxException {
        return Path.of(RealFixturesTest.class.getResource("/fixtures/real").toURI());
    }

    static JsonNode read(Path p) throws IOException {
        return MAPPER.readTree(p.toFile());
    }

    /** 读出所有样例块，用和线上一样的代码（解析 → 配对回执 → 抽取）处理，再按交易拆开。 */
    static List<Case> cases() throws IOException, URISyntaxException {
        List<Case> cases = new ArrayList<>();
        JsonNode source = read(dir().resolve("source.json"));
        HistoryCoverage coverage = new HistoryCoverage(source.path("receipts_from_block").asLong(),
                source.path("internal_tx_from_block").asLong());
        List<Path> manifests;
        try (Stream<Path> files = Files.list(dir())) {
            manifests = files.filter(p -> MANIFEST.matcher(p.getFileName().toString()).matches()).sorted().toList();
        }
        for (Path manifest : manifests) {
            Matcher m = MANIFEST.matcher(manifest.getFileName().toString());
            m.matches();
            long n = Long.parseLong(m.group(1));
            var block = HttpJsonParser.parseBlock(read(dir().resolve("block-" + n + ".json"))).orElseThrow();
            var infos = HttpJsonParser.parseTransactionInfos(read(dir().resolve("txinfos-" + n + ".json")));
            // 和线上一样，把数据源的历史缺口告诉抽取器，看它给每个块打的「内部交易有没有记录」标记
            BlockExtraction ex = new BlockExtractor(coverage).extract(BlockWithReceipts.of(block, infos, coverage));
            JsonNode tronscan = read(dir().resolve("tronscan-" + n + ".json"));
            for (JsonNode item : read(manifest)) {
                String hash = item.path("tx").asText();
                List<String> labels = new ArrayList<>();
                item.path("labels").forEach(l -> labels.add(l.asText()));
                TxSummary summary = ex.transactions().stream().filter(s -> s.txHash().equals(hash))
                        .findFirst().orElseThrow(() -> new AssertionError("块 " + n + " 里没有交易 " + hash));
                List<Transfer> transfers = ex.transfers().stream().filter(t -> t.txHash().equals(hash)).toList();
                assertTrue(tronscan.has(hash), "tronscan-" + n + ".json 里缺少交易 " + hash);
                cases.add(new Case(n, hash, labels, summary, transfers, tronscan.get(hash), ex.internalTxRecorded()));
            }
        }
        return cases;
    }

    @TestFactory
    Stream<DynamicTest> everyCapturedTransactionMatchesTronscan() throws Exception {
        List<Case> cases = cases();
        assertFalse(cases.isEmpty(), "没有找到真实样例");
        return cases.stream().map(c -> DynamicTest.dynamicTest(c.name(), () -> compare(c)));
    }

    @Test
    void samplesCoverEveryKindOfTransaction() throws Exception {
        Set<String> covered = new TreeSet<>();
        cases().forEach(c -> covered.addAll(c.labels()));
        Set<String> missing = new TreeSet<>(CaptureCommand.categoryLabels());
        missing.removeAll(covered);
        assertTrue(missing.isEmpty(), "这些种类还没有真实样例: " + missing);
    }

    static void compare(Case c) {
        JsonNode ts = c.tronscan();
        TxSummary s = c.ours();

        // 1. 确认 Tronscan 给的是同一笔、已确认的交易
        assertEquals(c.hash(), ts.path("hash").asText(), "Tronscan 返回的交易哈希");
        assertTrue(ts.path("confirmed").asBoolean(), "Tronscan 上这笔交易应已确认");
        assertEquals(c.block(), ts.path("block").asLong(), "块号");
        assertEquals(ts.path("timestamp").asLong(), s.blockTimeMs(), "出块时间");

        // 2. 交易本身：类型、发起人、操作对象、成败
        String type = CONTRACT_TYPES.get(ts.path("contractType").asInt());
        if (type != null) {
            assertEquals(type, s.contractType(), "交易类型");
        }
        assertEquals(ts.path("ownerAddress").asText(), s.ownerAddress(), "发起人");
        String tronscanTarget = ts.path("toAddress").asText("");
        if (TYPES_WITH_TARGET_PARSED.contains(s.contractType())) {
            // 我们说「没有操作对象」时，Tronscan 也必须是空的，否则就是漏解析
            assertEquals(tronscanTarget.isEmpty() ? null : tronscanTarget, s.targetAddress(), "操作对象");
        } else {
            assertEquals(null, s.targetAddress(), "没解析的类型不应该有操作对象");
        }
        assertEquals("SUCCESS".equals(ts.path("contractRet").asText()), s.success(),
                "是否成功（Tronscan contractRet=" + ts.path("contractRet").asText() + "）");
        assertEquals(ts.path("contractRet").asText(), s.contractRet(), "执行结果");

        // 3. 资源和手续费。Tronscan 的 cost.fee 不是总手续费，总数要把各项加起来
        JsonNode cost = ts.path("cost");
        assertEquals(cost.path("energy_usage_total").asLong(), s.energyUsageTotal(), "能量消耗");
        assertEquals(cost.path("energy_fee").asLong(), s.energyFeeSun(), "为能量烧掉的 TRX");
        assertEquals(cost.path("net_usage").asLong(), s.netUsage(), "带宽消耗");
        assertEquals(cost.path("net_fee").asLong(), s.netFeeSun(), "为带宽烧掉的 TRX");
        long totalFee = cost.path("net_fee").asLong() + cost.path("energy_fee").asLong() + cost.path("fee").asLong()
                + cost.path("multi_sign_fee").asLong() + cost.path("memoFee").asLong();
        assertEquals(totalFee, s.feeSun(), "总手续费 = net_fee + energy_fee + fee + multi_sign_fee + memoFee");

        // 4. 转账：逐条比较（类型、币种、付款人、收款人、金额），顺序无关，条数必须一样
        List<String> expected = expectedTransfers(ts);
        List<String> actual = c.ourTransfers().stream()
                .map(t -> line(t.type(), t.token(), t.fromAddress(), t.toAddress(), t.amountRaw().toString()))
                .sorted().toList();
        if (!c.sourceHasInternalTx()) {
            // 数据源这段历史没记内部交易（节点后来才开 vm.saveInternalTx）：Tronscan 有、我们拿不到，
            // 这是数据源的缺口，不是解析错误。只核对其余转账，并确认我们没有凭空造出内部交易。
            String internal = TransferType.INTERNAL.name().toLowerCase() + " ";
            expected = expected.stream().filter(l -> !l.startsWith(internal)).toList();
            assertTrue(actual.stream().noneMatch(l -> l.startsWith(internal)), "数据源没记内部交易，我们却解析出了内部交易");
        }
        assertEquals(expected, actual, "转账");
    }

    /** 从 Tronscan 的结果里按我们的规则列出应有的转账。 */
    static List<String> expectedTransfers(JsonNode ts) {
        List<String> out = new ArrayList<>();
        if (!"SUCCESS".equals(ts.path("contractRet").asText())) {
            return out; // 失败的交易不产生转账
        }
        String owner = ts.path("ownerAddress").asText();
        JsonNode cd = ts.path("contractData");
        switch (ts.path("contractType").asInt()) {
            case 1 -> out.add(line(TransferType.TRX, Transfer.TRX, owner, cd.path("to_address").asText(),
                    cd.path("amount").asText()));
            case 2 -> out.add(line(TransferType.TRC10, cd.path("asset_name").asText(), owner,
                    cd.path("to_address").asText(), cd.path("amount").asText()));
            case 31 -> callValue(out, owner, cd.path("contract_address").asText(), cd.path("call_value"),
                    cd.path("call_token_value"), cd.path("token_id"));
            // 部署合约：call_value 在 new_contract 里，新合约地址是 Tronscan 的 toAddress
            case 30 -> callValue(out, owner, ts.path("toAddress").asText(), cd.path("new_contract").path("call_value"),
                    cd.path("call_token_value"), cd.path("token_id"));
            default -> { }
        }
        for (JsonNode t : ts.path("trc20TransferInfo")) {
            if ("trc20".equals(t.path("tokenType").asText())) { // NFT（trc721）不是同质化代币转账
                out.add(line(TransferType.TRC20, t.path("contract_address").asText(), t.path("from_address").asText(),
                        t.path("to_address").asText(), t.path("amount_str").asText()));
            }
        }
        // internal_transactions 是 {"1": [...], "2": [...]} 这样按调用深度分组的
        for (JsonNode group : ts.path("internal_transactions")) {
            for (JsonNode it : group) {
                if (it.path("rejected").asBoolean() || !TRONSCAN_TRANSFER_NOTES.contains(it.path("note").asText())) {
                    continue;
                }
                for (JsonNode v : tokenList(it)) {
                    long amount = v.path("call_value").asLong(0);
                    if (amount > 0) {
                        String id = v.path("token_id").asText();
                        out.add(line(TransferType.INTERNAL, "_".equals(id) ? Transfer.TRX : id,
                                it.path("caller_address").asText(), it.path("transfer_to_address").asText(),
                                String.valueOf(amount)));
                    }
                }
            }
        }
        out.sort(null);
        return out;
    }

    private static void callValue(List<String> out, String owner, String contract, JsonNode trx, JsonNode tokenValue,
                                  JsonNode tokenId) {
        if (trx.asLong(0) > 0) {
            out.add(line(TransferType.TRX, Transfer.TRX, owner, contract, trx.asText()));
        }
        if (tokenValue.asLong(0) > 0) {
            out.add(line(TransferType.TRC10, tokenId.asText(), owner, contract, tokenValue.asText()));
        }
    }

    /** 内部交易的金额列表：新数据在 token_list，老数据只有 value_info_list（一个 JSON 字符串）。 */
    private static JsonNode tokenList(JsonNode it) {
        if (it.path("token_list").isArray()) {
            return it.path("token_list");
        }
        try {
            return MAPPER.readTree(it.path("value_info_list").asText("[]"));
        } catch (IOException e) {
            throw new AssertionError("Tronscan 的 value_info_list 不是 JSON: " + it, e);
        }
    }

    private static String line(TransferType type, String token, String from, String to, String amount) {
        return type.name().toLowerCase() + " " + token + " " + from + " → " + to + " " + amount;
    }
}
