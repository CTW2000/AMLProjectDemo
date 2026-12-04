package com.amlproject.tron.store;

import com.amlproject.tron.extract.BlockExtraction;
import com.amlproject.tron.extract.BlockExtractor;
import com.amlproject.tron.node.BlockWithReceipts;
import com.amlproject.tron.node.GrpcJson;
import com.amlproject.tron.node.GrpcTronNodeClient;
import com.amlproject.tron.node.HttpJsonParser;
import com.amlproject.tron.node.HttpTronNodeClient;
import com.amlproject.tron.node.IncompleteDataException;
import com.amlproject.tron.node.NodeException;
import com.amlproject.tron.node.model.Block;
import com.amlproject.tron.node.model.Transaction;
import com.amlproject.tron.node.model.TransactionInfo;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.io.IOException;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/**
 * 换传输方式之前的比对：同一批块，用 HTTP 和 gRPC 各从节点取一遍，逐层比，必须完全一样才能切。只读，不写库。
 *
 * <p>比四层，前一层一样后一层才有意义，但每层都比（哪层先出差异，说明问题在哪一步）：
 * <ol>
 *   <li><b>JSON 原文</b>：HTTP 返回的 JSON 和 gRPC 转出来的 JSON（{@link GrpcJson}）逐字相同，
 *       连字段顺序都一样（原样入库的合约参数文本受顺序影响）。只去掉 HTTP 才有的交易字段 contract_address</li>
 *   <li><b>数据模型</b>：两边解析出的块、交易、回执（{@link BlockWithReceipts}）相等</li>
 *   <li><b>写库的行</b>：解析、映射后要写进每张表的每一行（包括内部转账的 log_index）相同。
 *       数据源名两边用同一个占位，那一列切换后本来就会变（用户定的：按地址记）</li>
 *   <li><b>出错也要一样</b>：一边取不到或解析失败时，另一边必须同样失败、报同样的错</li>
 * </ol>
 *
 * <p>同时记下两边的耗时和 gRPC 消息大小（给 node.grpc.max-inbound-message-mb 留余量用）。
 */
public final class CompareSourcesCommand {

    /** 比写库行时两边用的数据源名占位。 */
    private static final String SOURCE_PLACEHOLDER = "compare";

    private final HttpTronNodeClient http;
    private final GrpcTronNodeClient grpc;
    private final PrintStream out;
    private final Path saveDir;
    private final Duration pause;
    private final BlockExtractor extractor;

    /** 一条路的结果；error 不为 null 时其余字段可能为空。 */
    private record Side(String blockJson, String infosJson, BlockWithReceipts parsed, String rows,
                        RuntimeException error, long nanos) {
    }

    /** 汇总。 */
    private final Map<String, Integer> contractTypes = new TreeMap<>();
    private long httpNanos;
    private long grpcNanos;
    private long maxBlockBytes;
    private long maxBlockBytesAt = -1;
    private long maxInfosBytes;
    private long maxInfosBytesAt = -1;
    private long transactions;
    private long logs;
    private long internals;
    /** 第二层要存的字段在样本里出现了多少（样本没碰到的，比对就没证明它）。 */
    private long memos;
    private long transferLogs;
    private long approvalLogs;
    private long otherLogs;
    private static final String TRANSFER_TOPIC = "ddf252ad1be2c89b69c2b068fc378daa952ba7f163c4a11628f55a4df523b3ef";
    private static final String APPROVAL_TOPIC = "8c5be1e5ebec7d5bd14f71427b1e84f3dd0314c0f7b2291e5b200ac8c7c3b925";

    /**
     * @param saveDir 不为 null 时，把每个块两边的原始数据存下来（HTTP 的 JSON、gRPC 的 protobuf 二进制），做测试样例用
     * @param pause   两个块之间歇多久，别和回填抢节点的硬盘
     */
    public CompareSourcesCommand(HttpTronNodeClient http, GrpcTronNodeClient grpc, PrintStream out, Path saveDir,
                                 Duration pause) {
        this.http = http;
        this.grpc = grpc;
        this.out = out;
        this.saveDir = saveDir;
        this.pause = pause;
        this.extractor = new BlockExtractor(http.historyCoverage());
        if (!http.historyCoverage().equals(grpc.historyCoverage())) {
            throw new IllegalStateException("两边的历史边界配置不一样，比不了");
        }
    }

    /** 两条路都能取到的最新固化块（取两边里小的那个）。 */
    public long latestCommonBlock() {
        return Math.min(http.latestSolidifiedBlockNumber(), grpc.latestSolidifiedBlockNumber());
    }

    /** @return true = 全部一致 */
    public boolean run(List<Long> blocks) throws IOException, InterruptedException {
        out.println("HTTP: " + http.describe());
        out.println("gRPC: " + grpc.describe());
        long httpHead = http.latestSolidifiedBlockNumber();
        long grpcHead = grpc.latestSolidifiedBlockNumber();
        long fullHead = grpc.latestBlockNumber();
        out.printf("最新固化块：HTTP %,d，gRPC %,d；gRPC 全节点的最新块 %,d（比固化块新 %d 块）%n",
                httpHead, grpcHead, fullHead, fullHead - grpcHead);
        if (Math.abs(httpHead - grpcHead) > 5) {
            // 固化块每 3 秒涨一个，两次查询之间差一两个正常；差得多说明 gRPC 那个端口给的不是固化数据
            out.println("✗ 两边的最新固化块差得太多：node.grpc.solidity-target 可能不是节点的固化端口（java-tron 默认 50061）");
            return false;
        }
        long head = Math.min(httpHead, grpcHead);
        out.printf("这次比 %d 个块（都不能比 %,d 新）%n", blocks.size(), head);
        for (long n : blocks) {
            if (n > head) {
                out.printf("✗ 块 %,d 比最新固化块还新，去掉它再比%n", n);
                return false;
            }
        }
        probeMissingBlock(grpcHead + 1_000_000);
        if (saveDir != null) {
            Files.createDirectories(saveDir);
        }

        int same = 0;
        int different = 0;
        int bothFailed = 0;
        int done = 0;
        for (long n : blocks) {
            Side h = httpSide(n);
            Side g = grpcSide(n);
            httpNanos += h.nanos();
            grpcNanos += g.nanos();
            String diff = compare(h, g);
            if (diff == null && h.error() != null) {
                bothFailed++;
                out.printf("· 块 %,d：两边都失败，报错相同：%s%n", n, oneLine(h.error()));
            } else if (diff == null) {
                same++;
                count(h.parsed());
                countSecondLayerFields(h.blockJson(), h.infosJson());
            } else {
                different++;
                out.printf("✗ 块 %,d 不一致：%s%n", n, diff);
            }
            done++;
            if (done % 50 == 0 && done < blocks.size()) {
                out.printf("  …已比 %d / %d 个块，%d 个不一致%n", done, blocks.size(), different);
            }
            if (!pause.isZero()) {
                Thread.sleep(pause);
            }
        }

        out.println();
        out.printf("结果：%d 个块完全一致，%d 个两边都失败且报错相同，%d 个不一致%n", same, bothFailed, different);
        out.printf("覆盖：%,d 笔交易、%,d 条事件日志、%,d 条内部交易；交易类型 %s%n",
                transactions, logs, internals, contractTypes);
        out.printf("第二层要用的字段：带备注（raw_data.data）的交易 %,d 笔；事件日志 Transfer %,d、Approval %,d、其它 %,d 条%n",
                memos, transferLogs, approvalLogs, otherLogs);
        int compared = same + bothFailed + different;
        if (compared > 0) {
            out.printf("耗时（取块 + 回执，含解析）：HTTP 平均 %.1f 毫秒/块，gRPC 平均 %.1f 毫秒/块%n",
                    httpNanos / 1e6 / compared, grpcNanos / 1e6 / compared);
        }
        out.printf("gRPC 最大消息：块 %,d 字节（块 %,d），回执 %,d 字节（块 %,d）%n",
                maxBlockBytes, maxBlockBytesAt, maxInfosBytes, maxInfosBytesAt);
        if (saveDir != null) {
            out.println("原始数据存在: " + saveDir);
        }
        return different == 0;
    }

    /**
     * 节点对还没有的块怎么回：源码里是对 null 调 onNext，客户端收到什么取决于节点的 grpc-java 版本。
     * 客户端不靠它（先和最新固化块比），这里只是把真实行为记下来。
     */
    private void probeMissingBlock(long n) {
        try {
            int size = grpc.rawBlock(n).getSerializedSize();
            out.println("节点对还没有的块（" + n + "）：回了" + (size == 0
                    ? "空消息，客户端当作「没有这个块」，和 HTTP 的 {} 一样" : "一个块（不应该）：" + size + " 字节"));
        } catch (RuntimeException e) {
            out.println("节点对还没有的块（" + n + "）：报错 " + oneLine(e) + "。客户端取块前先和最新固化块比，不受影响");
        }
    }

    private Side httpSide(long n) {
        long t0 = System.nanoTime();
        try {
            HttpTronNodeClient.RawBlock r = http.fetchRaw(n);
            long nanos = System.nanoTime() - t0;
            ObjectNode block = r.blockJson().deepCopy();
            stripHttpOnly(block);
            // 节点对块号 ≤ 0 的回执请求直接回 {}，gRPC 回空数组；两者都是「没有回执」
            JsonNode infos = r.transactionInfosJson();
            String infosText = infos.isObject() && infos.isEmpty() ? "[]" : infos.toString();
            if (saveDir != null) {
                Files.writeString(saveDir.resolve("http-block-" + n + ".json"), r.blockJson().toString(),
                        StandardCharsets.UTF_8);
                Files.writeString(saveDir.resolve("http-txinfos-" + n + ".json"), infos.toString(),
                        StandardCharsets.UTF_8);
            }
            return new Side(block.toString(), infosText, r.parsed(), rows(r.parsed()), null, nanos);
        } catch (IOException e) {
            throw new java.io.UncheckedIOException(e);
        } catch (RuntimeException e) {
            return new Side(null, null, null, null, e, System.nanoTime() - t0);
        }
    }

    private Side grpcSide(long n) {
        long t0 = System.nanoTime();
        try {
            GrpcTronNodeClient.RawBlock r = grpc.fetchRaw(n);
            JsonNode blockJson = GrpcJson.block(r.block());
            JsonNode infosJson = GrpcJson.transactionInfos(r.transactionInfos());
            // 和 HttpTronNodeClient.fetchRaw 同样的解析和核对，报错文字也一样，两边失败时才能比报错
            Block block = HttpJsonParser.parseBlock(blockJson)
                    .orElseThrow(() -> new IncompleteDataException("节点上还没有块 " + n));
            if (block.number() != n) {
                throw new NodeException("请求块 " + n + "，节点却返回了块 " + block.number());
            }
            BlockWithReceipts parsed = BlockWithReceipts.of(block,
                    HttpJsonParser.parseTransactionInfos(infosJson), grpc.historyCoverage());
            long nanos = System.nanoTime() - t0;
            long blockBytes = r.block().getSerializedSize();
            long infosBytes = r.transactionInfos().getSerializedSize();
            if (blockBytes > maxBlockBytes) {
                maxBlockBytes = blockBytes;
                maxBlockBytesAt = n;
            }
            if (infosBytes > maxInfosBytes) {
                maxInfosBytes = infosBytes;
                maxInfosBytesAt = n;
            }
            if (saveDir != null) {
                Files.write(saveDir.resolve("grpc-block-" + n + ".pb"), r.block().toByteArray());
                Files.write(saveDir.resolve("grpc-txinfos-" + n + ".pb"), r.transactionInfos().toByteArray());
            }
            return new Side(blockJson.toString(), infosJson.toString(), parsed, rows(parsed), null, nanos);
        } catch (IOException e) {
            throw new java.io.UncheckedIOException(e);
        } catch (RuntimeException e) {
            return new Side(null, null, null, null, e, System.nanoTime() - t0);
        }
    }

    /**
     * 解析、映射成要写的行（不连库），拼成一段文本。这一步出错（比如 2019 年以前的 TRC10 用名字不用编号）时，
     * 返回报错文字：两边报一样的错也算一致，JSON 和数据模型照样比。
     */
    private String rows(BlockWithReceipts parsed) {
        try {
            BlockExtraction e = extractor.extract(parsed);
            RowMapper.Rows rows = RowMapper.map(List.of(e), SOURCE_PLACEHOLDER);
            return rows.detail() + " blocks=" + rows.blocks();
        } catch (RuntimeException e) {
            return "解析或映射失败: " + e.getClass().getSimpleName() + ": " + e.getMessage();
        }
    }

    /** HTTP 有、gRPC 不复刻的字段：CreateSmartContract 交易上的 contract_address。 */
    private static void stripHttpOnly(ObjectNode block) {
        for (JsonNode tx : block.path("transactions")) {
            ((ObjectNode) tx).remove(GrpcJson.HTTP_ONLY_TX_FIELD);
        }
    }

    /** @return null = 一致；否则是第一处差异的说明 */
    static String compare(Side h, Side g) {
        if (h.error() != null || g.error() != null) {
            if (h.error() != null && g.error() != null
                    && h.error().getClass() == g.error().getClass()
                    && String.valueOf(h.error().getMessage()).equals(String.valueOf(g.error().getMessage()))) {
                return null;
            }
            return "HTTP " + (h.error() == null ? "成功" : "失败（" + oneLine(h.error()) + "）")
                    + "，gRPC " + (g.error() == null ? "成功" : "失败（" + oneLine(g.error()) + "）");
        }
        if (!h.blockJson().equals(g.blockJson())) {
            return "块 JSON 不同：" + firstDifference(h.blockJson(), g.blockJson());
        }
        if (!h.infosJson().equals(g.infosJson())) {
            return "回执 JSON 不同：" + firstDifference(h.infosJson(), g.infosJson());
        }
        if (!h.parsed().equals(g.parsed())) {
            return "JSON 相同、解析结果却不同（不应该发生，解析器是同一个）";
        }
        if (!h.rows().equals(g.rows())) {
            return "解析结果相同、写库的行却不同（不应该发生）：HTTP " + clip(h.rows()) + "，gRPC " + clip(g.rows());
        }
        return null;
    }

    /** 两段 JSON 文本第一处不同的位置（字段路径）和两边的值。 */
    static String firstDifference(String a, String b) {
        try {
            com.fasterxml.jackson.databind.ObjectMapper m = new com.fasterxml.jackson.databind.ObjectMapper();
            String d = diff("$", m.readTree(a), m.readTree(b));
            return d != null ? d : "内容相同但文本不同（数字写法或转义不同）";
        } catch (IOException e) {
            return "JSON 读不出来: " + e.getMessage();
        }
    }

    private static String diff(String path, JsonNode a, JsonNode b) {
        if (a.isObject() && b.isObject()) {
            Iterator<String> ia = a.fieldNames();
            Iterator<String> ib = b.fieldNames();
            while (ia.hasNext() || ib.hasNext()) {
                String ka = ia.hasNext() ? ia.next() : null;
                String kb = ib.hasNext() ? ib.next() : null;
                if (ka == null || !ka.equals(kb)) {
                    return path + " 的字段（按顺序）不同：HTTP 是 " + ka + "，gRPC 是 " + kb;
                }
                String d = diff(path + "." + ka, a.get(ka), b.get(kb));
                if (d != null) {
                    return d;
                }
            }
            return null;
        }
        if (a.isArray() && b.isArray()) {
            for (int i = 0; i < Math.min(a.size(), b.size()); i++) {
                String d = diff(path + "[" + i + "]", a.get(i), b.get(i));
                if (d != null) {
                    return d;
                }
            }
            return a.size() == b.size() ? null : path + " 长度不同：HTTP " + a.size() + "，gRPC " + b.size();
        }
        if (!a.toString().equals(b.toString())) {
            return path + "：HTTP " + clip(a.toString()) + "，gRPC " + clip(b.toString());
        }
        return null;
    }

    private void count(BlockWithReceipts parsed) {
        for (Transaction tx : parsed.block().transactions()) {
            contractTypes.merge(tx.contractType(), 1, Integer::sum);
        }
        transactions += parsed.block().transactions().size();
        for (TransactionInfo info : parsed.receipts()) {
            logs += info.logs().size();
            internals += info.internalTransactions().size();
        }
    }

    private void countSecondLayerFields(String blockJson, String infosJson) {
        try {
            com.fasterxml.jackson.databind.ObjectMapper m = new com.fasterxml.jackson.databind.ObjectMapper();
            for (JsonNode tx : m.readTree(blockJson).path("transactions")) {
                if (tx.path("raw_data").has("data")) {
                    memos++;
                }
            }
            for (JsonNode info : m.readTree(infosJson)) {
                for (JsonNode log : info.path("log")) {
                    String topic0 = log.path("topics").path(0).asText("");
                    if (topic0.equals(TRANSFER_TOPIC)) {
                        transferLogs++;
                    } else if (topic0.equals(APPROVAL_TOPIC)) {
                        approvalLogs++;
                    } else {
                        otherLogs++;
                    }
                }
            }
        } catch (IOException e) {
            throw new java.io.UncheckedIOException(e);
        }
    }

    private static String oneLine(Throwable e) {
        return clip(e.getClass().getSimpleName() + ": " + String.valueOf(e.getMessage()).replaceAll("\\s+", " "));
    }

    private static String clip(String s) {
        return s.length() <= 200 ? s : s.substring(0, 200) + "…";
    }
}
