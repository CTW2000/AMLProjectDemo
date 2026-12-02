package com.amlproject.tron.extract;

import com.amlproject.tron.node.NodeException;
import com.amlproject.tron.node.TronNodeClient;

import java.io.PrintStream;
import java.math.BigDecimal;
import java.math.BigInteger;
import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.EnumMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/**
 * 阶段 1 的 parse 命令：取真实的块，跑一遍解析，打印统计和样例，方便和 Tronscan 对照。只读，不写数据库。
 */
public final class ParseCommand {

    static final String USDT = KnownTokens.USDT;
    private static final DateTimeFormatter TIME_FMT =
            DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss").withZone(ZoneId.of("UTC"));

    private final TronNodeClient client;
    private final PrintStream out;
    private final BlockExtractor extractor;

    public ParseCommand(TronNodeClient client, PrintStream out) {
        this.client = client;
        this.out = out;
        this.extractor = new BlockExtractor(client.historyCoverage());
    }

    /**
     * @param lastBlock 最后一个要解析的块；null 表示最新固化块
     * @param count     连续解析多少个块（以 lastBlock 结尾）
     * @param show      每类转账打印几条样例
     * @return 是否全部成功
     */
    public boolean run(Long lastBlock, int count, int show) {
        long last;
        try {
            last = lastBlock != null ? lastBlock : client.latestSolidifiedBlockNumber();
        } catch (NodeException e) {
            out.println("✗ 拿不到最新固化块号: " + e.getMessage());
            return false;
        }
        long first = Math.max(0, last - count + 1);
        out.printf("== 解析块 %,d – %,d（共 %d 个）==%n", first, last, last - first + 1);
        out.println("数据源: " + client.describe());
        out.println();

        List<BlockExtraction> results = new ArrayList<>();
        for (long n = first; n <= last; n++) {
            try {
                results.add(extractor.extract(client.getBlockWithReceipts(n)));
            } catch (NodeException | IllegalStateException e) {
                out.printf("✗ 块 %,d 解析失败: %s%n", n, e.getMessage());
                return false;
            }
        }

        int txCount = 0;
        int failed = 0;
        int nft = 0;
        int malformed = 0;
        Map<TransferType, Integer> byType = new EnumMap<>(TransferType.class);
        Map<String, Integer> unparsed = new TreeMap<>();
        Map<String, Integer> nonTransferInternal = new TreeMap<>();
        int blocksWithoutInternalTx = 0;
        Map<String, Integer> trc20Tokens = new LinkedHashMap<>();
        BigInteger usdtTotal = BigInteger.ZERO;
        int usdtZero = 0;
        Map<TransferType, List<Transfer>> samples = new EnumMap<>(TransferType.class);
        for (BlockExtraction r : results) {
            txCount += r.transactions().size();
            failed += r.stats().failedTransactions();
            nft += r.stats().nonFungibleTransferLogs();
            malformed += r.stats().malformedTransferLogs();
            r.stats().transfersByType().forEach((k, v) -> byType.merge(k, v, Integer::sum));
            r.stats().unparsedContractTypes().forEach((k, v) -> unparsed.merge(k, v, Integer::sum));
            r.stats().nonTransferInternalTx().forEach((k, v) -> nonTransferInternal.merge(k, v, Integer::sum));
            if (!r.internalTxRecorded()) {
                blocksWithoutInternalTx++;
            }
            for (Transfer t : r.transfers()) {
                samples.computeIfAbsent(t.type(), k -> new ArrayList<>());
                if (samples.get(t.type()).size() < show) {
                    samples.get(t.type()).add(t);
                }
                if (t.type() == TransferType.TRC20) {
                    trc20Tokens.merge(t.token(), 1, Integer::sum);
                    if (USDT.equals(t.token())) {
                        usdtTotal = usdtTotal.add(t.amountRaw());
                        if (t.amountRaw().signum() == 0) {
                            usdtZero++;
                        }
                    }
                }
            }
        }

        BlockExtraction lastResult = results.get(results.size() - 1);
        out.printf("最后一个块 %,d：出块时间 %s UTC，哈希 %s%n", lastResult.blockNumber(),
                TIME_FMT.format(Instant.ofEpochMilli(lastResult.blockTimeMs())), lastResult.blockHash());
        out.printf("交易: %,d 笔，其中失败 %,d 笔（失败交易只记摘要，不产生转账）%n", txCount, failed);
        int total = byType.values().stream().mapToInt(Integer::intValue).sum();
        out.printf("转账: TRX %,d，TRC10 %,d，TRC20 %,d，内部交易 %,d，合计 %,d%n",
                byType.getOrDefault(TransferType.TRX, 0), byType.getOrDefault(TransferType.TRC10, 0),
                byType.getOrDefault(TransferType.TRC20, 0), byType.getOrDefault(TransferType.INTERNAL, 0), total);
        out.printf("USDT: %,d 笔，合计 %s USDT，其中金额为 0 的 %d 笔（地址投毒的典型特征）%n",
                trc20Tokens.getOrDefault(USDT, 0), human(usdtTotal, 6), usdtZero);
        out.println("TRC20 代币按笔数排前 5: " + top(trc20Tokens, 5));
        if (blocksWithoutInternalTx > 0) {
            out.printf("⚠ 其中 %d 个块在数据源没记内部交易的那段历史里（%s）：内部交易为 0 不代表链上没有，"
                    + "经合约流转的 TRX 会断链%n", blocksWithoutInternalTx, client.historyCoverage().describe());
        }
        out.println("还没单独解析的交易类型: " + (unparsed.isEmpty() ? "无" : unparsed));
        List<String> movesMoney = unparsed.keySet().stream()
                .filter(BlockExtractor.UNPARSED_TYPES_THAT_MOVE_VALUE::contains).toList();
        if (!movesMoney.isEmpty()) {
            out.println("  ⚠ 其中 " + movesMoney + " 会动钱，但还没解析成转账，这部分资金流向目前缺失");
        }
        if (!nonTransferInternal.isEmpty()) {
            out.println("不是转账的内部操作（质押、代理等，没算成转账）: " + nonTransferInternal);
        }
        out.printf("Transfer 事件里跳过的: 4 个 topic 的（一般是 NFT）%d 条，格式不对 %d 条%s%n", nft, malformed,
                malformed > 0 ? "  ⚠ 格式不对的要人工看一下" : "");
        out.println();
        out.println("样例（拿去 Tronscan 核对：付款人、收款人、金额、币种）:");
        for (TransferType type : TransferType.values()) {
            for (Transfer t : samples.getOrDefault(type, List.of())) {
                out.printf("  [%s] %s → %s  %s%n", type.dbName(), t.fromAddress(), t.toAddress(), describeAmount(t));
                out.printf("        https://tronscan.org/#/transaction/%s%n", t.txHash());
            }
        }
        out.println();
        out.printf("本次共发出 %d 次请求。%n", client.requestCount());
        return true;
    }

    static String describeAmount(Transfer t) {
        if (Transfer.TRX.equals(t.token())) {
            return human(t.amountRaw(), 6) + " TRX";
        }
        if (USDT.equals(t.token())) {
            return human(t.amountRaw(), 6) + " USDT";
        }
        String kind = t.type() == TransferType.TRC20 ? "TRC20 合约 " : "TRC10 代币 ";
        return "原始值 " + t.amountRaw() + "（" + kind + t.token() + "，精度待查）";
    }

    /** 按精度换算并加千分位，例如 human(1200000000, 6) = "1,200"，human(1500000, 6) = "1.5"。 */
    static String human(BigInteger raw, int decimals) {
        BigDecimal v = new BigDecimal(raw).movePointLeft(decimals).stripTrailingZeros();
        if (v.scale() < 0) {
            v = v.setScale(0);
        }
        String plain = v.toPlainString();
        int dot = plain.indexOf('.');
        String intPart = dot < 0 ? plain : plain.substring(0, dot);
        String frac = dot < 0 ? "" : plain.substring(dot);
        return String.format("%,d", new BigInteger(intPart)) + frac;
    }

    private static String top(Map<String, Integer> counts, int n) {
        if (counts.isEmpty()) {
            return "无";
        }
        StringBuilder sb = new StringBuilder();
        counts.entrySet().stream()
                .sorted(Map.Entry.<String, Integer>comparingByValue(Comparator.reverseOrder()))
                .limit(n)
                .forEach(e -> sb.append(sb.isEmpty() ? "" : "，").append(e.getKey())
                        .append(USDT.equals(e.getKey()) ? "(USDT)" : "").append(" ").append(e.getValue()));
        return sb.toString();
    }
}
