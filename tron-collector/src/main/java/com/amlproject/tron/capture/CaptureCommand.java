package com.amlproject.tron.capture;

import com.amlproject.tron.extract.BlockExtraction;
import com.amlproject.tron.extract.BlockExtractor;
import com.amlproject.tron.extract.KnownTokens;
import com.amlproject.tron.extract.Transfer;
import com.amlproject.tron.extract.TransferType;
import com.amlproject.tron.extract.TxSummary;
import com.amlproject.tron.node.HttpTronNodeClient;
import com.amlproject.tron.node.HttpTronNodeClient.RawBlock;
import com.amlproject.tron.node.NodeException;
import com.amlproject.tron.node.model.Transaction;
import com.amlproject.tron.node.model.contract.AccountCreateContract;
import com.amlproject.tron.node.model.contract.DelegateResourceContract;
import com.amlproject.tron.node.model.contract.FreezeBalanceV2Contract;
import com.amlproject.tron.node.model.contract.OtherContract;
import com.amlproject.tron.node.model.contract.TransferAssetContract;
import com.amlproject.tron.node.model.contract.TransferContract;
import com.amlproject.tron.node.model.contract.TriggerSmartContract;
import com.amlproject.tron.node.model.contract.UnDelegateResourceContract;
import com.amlproject.tron.node.model.contract.UnfreezeBalanceV2Contract;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.io.IOException;
import java.io.PrintStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.function.BiPredicate;

/**
 * capture 命令：从真实的块里挑出各种类型的交易各一笔，把节点原始 JSON 存成测试样例，
 * 同时从 Tronscan 取同几笔交易的解析结果存下来，供 RealFixturesTest 逐笔核对。
 *
 * <p>为什么只挑几笔、不存整块：一个块有几百笔交易、1–2 MB，放进代码仓库太大；而每种类型有一两笔就能覆盖解析规则。
 * 挑出来的交易在样例文件里会重新从 0 编号，所以样例里的「块内序号」和链上不同，核对时不比较序号。
 */
public final class CaptureCommand {

    static final String USDT = KnownTokens.USDT;
    static final String FAILED = "失败交易";

    /** 要找的交易种类：标签 → 判断条件。按这个顺序挑，每种挑第一笔。 */
    private static final Map<String, BiPredicate<Transaction, List<Transfer>>> CATEGORIES = new LinkedHashMap<>();

    static {
        CATEGORIES.put("TRX 转账", (tx, ts) -> tx.contract() instanceof TransferContract && !ts.isEmpty());
        CATEGORIES.put("TRC10 转账", (tx, ts) -> tx.contract() instanceof TransferAssetContract && !ts.isEmpty());
        CATEGORIES.put("USDT 转账", (tx, ts) -> ts.stream().anyMatch(t -> t.type() == TransferType.TRC20
                && USDT.equals(t.token()) && t.amountRaw().signum() > 0));
        CATEGORIES.put("其他 TRC20 转账", (tx, ts) -> ts.stream().anyMatch(t -> t.type() == TransferType.TRC20
                && !USDT.equals(t.token()) && t.amountRaw().signum() > 0));
        CATEGORIES.put("零金额 TRC20 转账", (tx, ts) -> ts.stream().anyMatch(t -> t.type() == TransferType.TRC20
                && t.amountRaw().signum() == 0));
        CATEGORIES.put("一笔交易多个 TRC20 转账（如 DEX 兑换）", (tx, ts) -> ts.stream()
                .filter(t -> t.type() == TransferType.TRC20).count() >= 2);
        CATEGORIES.put("调用合约附带 TRX", (tx, ts) -> tx.contract() instanceof TriggerSmartContract c
                && c.callValue() > 0 && !ts.isEmpty());
        CATEGORIES.put("内部交易", (tx, ts) -> ts.stream().anyMatch(t -> t.type() == TransferType.INTERNAL));
        CATEGORIES.put("资源代理", (tx, ts) -> tx.contract() instanceof DelegateResourceContract);
        CATEGORIES.put("收回代理", (tx, ts) -> tx.contract() instanceof UnDelegateResourceContract);
        CATEGORIES.put("激活地址", (tx, ts) -> tx.contract() instanceof AccountCreateContract);
        CATEGORIES.put("质押或解押", (tx, ts) -> tx.contract() instanceof FreezeBalanceV2Contract
                || tx.contract() instanceof UnfreezeBalanceV2Contract);
        CATEGORIES.put("其他类型", (tx, ts) -> tx.contract() instanceof OtherContract);
    }

    private final HttpTronNodeClient client;
    private final TronscanClient tronscan;
    private final PrintStream out;
    private final Path outDir;
    private final ObjectMapper mapper = new ObjectMapper().enable(SerializationFeature.INDENT_OUTPUT);

    /** @param tronscan 为 null 时不取 Tronscan 对照数据 */
    public CaptureCommand(HttpTronNodeClient client, TronscanClient tronscan, PrintStream out, Path outDir) {
        this.client = client;
        this.tronscan = tronscan;
        this.out = out;
        this.outDir = outDir;
    }

    /** 要找的全部种类（含「失败交易」），按挑选顺序。RealFixturesTest 用它检查样例是否齐全。 */
    public static List<String> categoryLabels() {
        List<String> labels = new ArrayList<>(CATEGORIES.keySet());
        labels.add(FAILED);
        return labels;
    }

    /** 每种交易挑一笔，已有样例的种类不重复抓。 */
    public boolean run(Long lastBlock, int scan, boolean all) throws IOException, InterruptedException {
        return run(lastBlock, scan, all, 1);
    }

    /**
     * 从 lastBlock 往前最多扫 scan 个块，每种交易挑 perKind 笔。
     *
     * @param all     为 false 时，输出目录里已有的样例也算数，只补不够的
     * @param perKind 每种交易要几笔样例
     * @return 是否成功（写出了样例，或者样例本来就够了）
     */
    public boolean run(Long lastBlock, int scan, boolean all, int perKind) throws IOException, InterruptedException {
        Files.createDirectories(outDir);
        Map<String, Integer> missing = new LinkedHashMap<>();
        Map<String, Integer> covered = all ? Map.of() : coveredLabels(outDir);
        for (String label : categoryLabels()) {
            int need = perKind - covered.getOrDefault(label, 0);
            if (need > 0) {
                missing.put(label, need);
            }
        }
        if (!all) {
            if (!covered.isEmpty()) {
                out.println("已有样例（种类=笔数，不重复抓，加 --all 可全部重抓）: " + covered);
            }
            if (missing.isEmpty()) {
                out.println("✓ 每种交易都已经有 " + perKind + " 笔样例了。");
                return true;
            }
            out.println("这次要找（种类=还差几笔）: " + missing);
        }
        long last = lastBlock != null ? lastBlock : client.latestSolidifiedBlockNumber();
        int written = 0;
        for (long n = last; n > last - scan && n >= 0 && !missing.isEmpty(); n--) {
            if (!all && Files.exists(outDir.resolve("manifest-" + n + ".json"))) {
                continue; // 这个块已经有样例文件，重写会把之前挑的交易冲掉
            }
            RawBlock raw;
            try {
                raw = client.fetchRaw(n);
            } catch (NodeException e) {
                out.printf("✗ 块 %,d 取数失败: %s%n", n, e.getMessage());
                return false;
            }
            BlockExtraction extraction = new BlockExtractor(client.historyCoverage()).extract(raw.parsed());
            Map<Integer, List<String>> picked = pick(raw, extraction, missing);
            if (!picked.isEmpty()) {
                write(n, raw, picked);
                written++;
            }
        }
        out.println();
        out.println(missing.isEmpty() ? "✓ 每种交易的样例都够了。"
                : "⚠ 这些种类在扫描范围内没找够（种类=还差几笔，可加大 --scan 再试）: " + missing);
        out.printf("共写出 %d 个块的样例到 %s，本次向节点发出 %d 次请求。%n", written, outDir, client.requestCount());
        return written > 0;
    }

    /** 读输出目录里已有的 manifest-*.json，统计每种交易已有几笔样例。 */
    static Map<String, Integer> coveredLabels(Path dir) throws IOException {
        Map<String, Integer> covered = new LinkedHashMap<>();
        if (!Files.isDirectory(dir)) {
            return covered;
        }
        List<Path> manifests;
        try (var files = Files.list(dir)) {
            manifests = files.filter(p -> p.getFileName().toString().matches("manifest-\\d+\\.json")).sorted().toList();
        }
        ObjectMapper reader = new ObjectMapper();
        for (Path p : manifests) {
            for (JsonNode item : reader.readTree(p.toFile())) {
                item.path("labels").forEach(l -> covered.merge(l.asText(), 1, Integer::sum));
            }
        }
        return covered;
    }

    /** 在一个块里为还缺的种类挑样例（每笔交易按顺序看），返回 块内序号 → 标签。 */
    private static Map<Integer, List<String>> pick(RawBlock raw, BlockExtraction extraction,
                                                   Map<String, Integer> missing) {
        List<Transaction> txs = raw.parsed().block().transactions();
        Map<Integer, List<Transfer>> transfersByTx = new TreeMap<>();
        for (Transfer t : extraction.transfers()) {
            transfersByTx.computeIfAbsent(t.txIndex(), k -> new ArrayList<>()).add(t);
        }
        Map<Integer, List<String>> picked = new TreeMap<>();
        for (int i = 0; i < txs.size() && !missing.isEmpty(); i++) {
            Transaction tx = txs.get(i);
            List<Transfer> ts = transfersByTx.getOrDefault(i, List.of());
            TxSummary summary = extraction.transactions().get(i);
            for (String label : List.copyOf(missing.keySet())) {
                boolean hit = label.equals(FAILED) ? !summary.success()
                        : summary.success() && CATEGORIES.get(label).test(tx, ts);
                if (hit) {
                    picked.computeIfAbsent(i, k -> new ArrayList<>()).add(label);
                    if (missing.merge(label, -1, Integer::sum) <= 0) {
                        missing.remove(label);
                    }
                }
            }
        }
        return picked;
    }

    private void write(long n, RawBlock raw, Map<Integer, List<String>> picked)
            throws IOException, InterruptedException {
        ObjectNode block = raw.blockJson().deepCopy();
        ArrayNode allTxs = (ArrayNode) raw.blockJson().path("transactions");
        ArrayNode keptTxs = mapper.createArrayNode();
        Set<String> keptIds = new LinkedHashSet<>();
        for (int i : picked.keySet()) {
            keptTxs.add(allTxs.get(i));
            keptIds.add(allTxs.get(i).path("txID").asText());
        }
        block.set("transactions", keptTxs);

        ArrayNode infos = mapper.createArrayNode();
        for (JsonNode info : raw.transactionInfosJson()) {
            if (keptIds.contains(info.path("id").asText())) {
                infos.add(info);
            }
        }

        ArrayNode manifest = mapper.createArrayNode();
        ObjectNode tronscanResults = mapper.createObjectNode();
        out.printf("块 %,d：挑了 %d 笔%n", n, picked.size());
        for (Map.Entry<Integer, List<String>> e : picked.entrySet()) {
            String hash = allTxs.get(e.getKey()).path("txID").asText();
            ObjectNode item = manifest.addObject();
            item.put("tx", hash);
            item.put("index_in_block", e.getKey());
            ArrayNode labels = item.putArray("labels");
            e.getValue().forEach(labels::add);
            out.printf("  %s  %s%n", hash, String.join("、", e.getValue()));
            if (tronscan != null) {
                tronscanResults.set(hash, tronscan.transactionInfo(hash));
            }
        }

        mapper.writeValue(outDir.resolve("block-" + n + ".json").toFile(), block);
        mapper.writeValue(outDir.resolve("txinfos-" + n + ".json").toFile(), infos);
        mapper.writeValue(outDir.resolve("manifest-" + n + ".json").toFile(), manifest);
        if (tronscan != null) {
            mapper.writeValue(outDir.resolve("tronscan-" + n + ".json").toFile(), tronscanResults);
        }
    }
}
