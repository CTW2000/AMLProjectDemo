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
 * <p>按顺序比，原文先比，后面哪一步失败都挡不住原文的比对：
 * <ol>
 *   <li><b>JSON 原文</b>：HTTP 返回的 JSON 和 gRPC 转出来的 JSON（{@link GrpcJson}）逐字相同，
 *       连字段顺序都一样（原样入库的合约参数文本受顺序影响）。只去掉 HTTP 才有的交易字段 contract_address</li>
 *   <li><b>数据模型</b>：两边各自从自己的 JSON 树解析出的块、交易、回执（{@link BlockWithReceipts}）相等</li>
 *   <li><b>写库的行</b>：解析、映射后要写进每张表的每一行（包括内部转账的 log_index）相同。
 *       数据源名两边用同一个占位，那一列切换后本来就会变（用户定的：按地址记）</li>
 *   <li><b>出错也要一样</b>：原文一致、但解析或核对失败时（比如老块的 TRC10 用名字），两边必须报同样的错</li>
 * </ol>
 *
 * <p>只有「原文、模型、写库的行都一样」的块算证明了一致。原文一致、两边同样解析失败的块单独计数，不算证明；
 * 有一边没取到的块算失败。所以全部通过需要：没有不一致、没有取不到的块，而且至少一个块完全一致。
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

    /**
     * 一条路取到的原文。block / infos 是这条路自己的 JSON 树（解析用）；blockText / infosText 是比原文用的文本
     * （HTTP 去掉 contract_address、空回执统一成 []）。fetchError 不为 null 时没取到。
     */
    private record Raw(JsonNode block, JsonNode infos, String blockText, String infosText,
                       RuntimeException fetchError, long nanos) {
        static Raw failed(RuntimeException e, long nanos) {
            return new Raw(null, null, null, null, e, nanos);
        }
    }

    /** 一条路的 JSON 解析、核对、映射之后。error 不为 null 时解析或核对失败。 */
    private record Parsed(BlockWithReceipts value, String rows, RuntimeException error) {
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
        int sameFailure = 0;
        int different = 0;
        int unfetched = 0;
        int done = 0;
        for (long n : blocks) {
            Raw h = httpRaw(n);
            Raw g = grpcRaw(n);
            httpNanos += h.nanos();
            grpcNanos += g.nanos();
            if (h.fetchError() != null && g.fetchError() != null) {
                unfetched++;
                out.printf("✗ 块 %,d：两边都没取到，什么也没比上：HTTP %s；gRPC %s%n", n,
                        oneLine(h.fetchError()), oneLine(g.fetchError()));
            } else if (h.fetchError() != null || g.fetchError() != null) {
                different++;
                out.printf("✗ 块 %,d 不一致：HTTP %s，gRPC %s%n", n, fetchResult(h), fetchResult(g));
            } else {
                String diff = compareText(h, g);
                Parsed hp = null;
                if (diff == null) {
                    hp = parse(n, h);
                    diff = compareParsed(hp, parse(n, g));
                }
                if (diff != null) {
                    different++;
                    out.printf("✗ 块 %,d 不一致：%s%n", n, diff);
                } else if (hp.error() != null) {
                    sameFailure++;
                    out.printf("· 块 %,d：原文一致，两边解析同样失败（不算证明）：%s%n", n, oneLine(hp.error()));
                } else {
                    same++;
                    count(hp.value());
                    countSecondLayerFields(h.blockText(), h.infosText());
                }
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
        out.printf("结果：%d 个块完全一致，%d 个原文一致、两边解析同样失败，%d 个不一致，%d 个两边都没取到%n",
                same, sameFailure, different, unfetched);
        out.printf("覆盖：%,d 笔交易、%,d 条事件日志、%,d 条内部交易；交易类型 %s%n",
                transactions, logs, internals, contractTypes);
        out.printf("第二层要用的字段：带备注（raw_data.data）的交易 %,d 笔；事件日志 Transfer %,d、Approval %,d、其它 %,d 条%n",
                memos, transferLogs, approvalLogs, otherLogs);
        if (done > 0) {
            out.printf("耗时（取块 + 回执，HTTP 含读 JSON，gRPC 含转 JSON，都不含解析）：HTTP 平均 %.1f 毫秒/块，"
                    + "gRPC 平均 %.1f 毫秒/块%n", httpNanos / 1e6 / done, grpcNanos / 1e6 / done);
        }
        out.printf("gRPC 最大消息：块 %,d 字节（块 %,d），回执 %,d 字节（块 %,d）%n",
                maxBlockBytes, maxBlockBytesAt, maxInfosBytes, maxInfosBytesAt);
        if (saveDir != null) {
            out.println("原始数据存在: " + saveDir);
        }
        if (same == 0) {
            out.println("✗ 没有一个块两边都解析成功、完全一致，这次比对什么也没证明");
        }
        return different == 0 && unfetched == 0 && same > 0;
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

    private Raw httpRaw(long n) {
        long t0 = System.nanoTime();
        HttpTronNodeClient.RawJson r;
        try {
            r = http.fetchRawJson(n);
        } catch (RuntimeException e) {
            return Raw.failed(e, System.nanoTime() - t0);
        }
        long nanos = System.nanoTime() - t0;
        ObjectNode block = r.blockJson().deepCopy();
        stripHttpOnly(block);
        // 节点对块号 ≤ 0 的回执请求直接回 {}，gRPC 回空数组；两者都是「没有回执」
        JsonNode infos = r.transactionInfosJson();
        String infosText = infos.isObject() && infos.isEmpty() ? "[]" : infos.toString();
        save("http-block-" + n + ".json", r.blockJson().toString().getBytes(StandardCharsets.UTF_8));
        save("http-txinfos-" + n + ".json", infos.toString().getBytes(StandardCharsets.UTF_8));
        return new Raw(r.blockJson(), infos, block.toString(), infosText, null, nanos);
    }

    /** gRPC 这边的「原文」= 节点给的 protobuf 经 {@link GrpcJson} 转成的 JSON；转不出来也算没取到。 */
    private Raw grpcRaw(long n) {
        long t0 = System.nanoTime();
        GrpcTronNodeClient.RawBlock r;
        JsonNode block;
        JsonNode infos;
        try {
            r = grpc.fetchRaw(n);
            block = GrpcJson.block(r.block());
            infos = GrpcJson.transactionInfos(r.transactionInfos());
        } catch (RuntimeException e) {
            return Raw.failed(e, System.nanoTime() - t0);
        }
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
        save("grpc-block-" + n + ".pb", r.block().toByteArray());
        save("grpc-txinfos-" + n + ".pb", r.transactionInfos().toByteArray());
        return new Raw(block, infos, block.toString(), infos.toString(), null, nanos);
    }

    private void save(String name, byte[] content) {
        if (saveDir == null) {
            return;
        }
        try {
            Files.write(saveDir.resolve(name), content);
        } catch (IOException e) {
            throw new java.io.UncheckedIOException(e);
        }
    }

    private static String fetchResult(Raw r) {
        return r.fetchError() == null ? "取到了" : "没取到（" + oneLine(r.fetchError()) + "）";
    }

    /**
     * 从这条路自己的 JSON 树解析（gRPC 那边 sync 也是直接解析树，不经过文本），核对块号和回执，映射成要写的行。
     * 核对和 HttpTronNodeClient / GrpcTronNodeClient 取块、取回执时一样。
     */
    private Parsed parse(long n, Raw raw) {
        try {
            Block block = HttpJsonParser.parseBlock(raw.block())
                    .orElseThrow(() -> new IncompleteDataException("节点上还没有块 " + n));
            if (block.number() != n) {
                throw new NodeException("请求块 " + n + "，节点却返回了块 " + block.number());
            }
            List<TransactionInfo> infos = HttpJsonParser.parseTransactionInfos(raw.infos());
            for (TransactionInfo info : infos) {
                if (info.blockNumber() != n) {
                    throw new NodeException("请求块 " + n + " 的回执，节点返回了块 " + info.blockNumber() + " 的回执");
                }
            }
            BlockWithReceipts parsed = BlockWithReceipts.of(block, infos, http.historyCoverage());
            return new Parsed(parsed, rows(parsed), null);
        } catch (RuntimeException e) {
            return new Parsed(null, null, e);
        }
    }

    /**
     * 映射成要写的行（不连库），拼成一段文本。这一步出错（比如 2019 年以前的 TRC10 用名字不用编号）时照样抛出，
     * 算作「解析失败」：两边报一样的错算一致，但不算证明。
     */
    private String rows(BlockWithReceipts parsed) {
        BlockExtraction e = extractor.extract(parsed);
        RowMapper.Rows rows = RowMapper.map(List.of(e), SOURCE_PLACEHOLDER);
        return rows.detail() + " blocks=" + rows.blocks();
    }

    /** HTTP 有、gRPC 不复刻的字段：CreateSmartContract 交易上的 contract_address。 */
    private static void stripHttpOnly(ObjectNode block) {
        for (JsonNode tx : block.path("transactions")) {
            ((ObjectNode) tx).remove(GrpcJson.HTTP_ONLY_TX_FIELD);
        }
    }

    /** @return null = 原文一致；否则是第一处差异的说明 */
    private static String compareText(Raw h, Raw g) {
        if (!h.blockText().equals(g.blockText())) {
            return "块 JSON 不同：" + firstDifference(h.blockText(), g.blockText());
        }
        if (!h.infosText().equals(g.infosText())) {
            return "回执 JSON 不同：" + firstDifference(h.infosText(), g.infosText());
        }
        return null;
    }

    /** 原文一致之后：两边解析的结果（或报错）和要写的行。@return null = 一致 */
    private static String compareParsed(Parsed h, Parsed g) {
        if (h.error() != null || g.error() != null) {
            if (h.error() != null && g.error() != null
                    && h.error().getClass() == g.error().getClass()
                    && String.valueOf(h.error().getMessage()).equals(String.valueOf(g.error().getMessage()))) {
                return null;
            }
            return "原文一致，解析却不一样：HTTP " + (h.error() == null ? "成功" : "失败（" + oneLine(h.error()) + "）")
                    + "，gRPC " + (g.error() == null ? "成功" : "失败（" + oneLine(g.error()) + "）");
        }
        if (!h.value().equals(g.value())) {
            return "原文相同、解析结果却不同（解析器是同一个，可能是 JSON 树里数字节点的类型不同）";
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
