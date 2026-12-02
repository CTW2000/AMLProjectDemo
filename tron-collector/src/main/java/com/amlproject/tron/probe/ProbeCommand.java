package com.amlproject.tron.probe;

import com.amlproject.tron.address.TronAddress;
import com.amlproject.tron.node.NodeException;
import com.amlproject.tron.node.TronNodeClient;
import com.amlproject.tron.node.model.Block;
import com.amlproject.tron.node.model.Transaction;
import com.amlproject.tron.node.model.TransactionInfo;

import java.io.PrintStream;
import java.math.BigDecimal;
import java.math.BigInteger;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;
import java.util.function.Supplier;

/**
 * 阶段 0 的「体检」命令：确认能连上节点、接口都能用、数据长得和预期一样。
 *
 * <p>它做 5 件事：
 * <ol>
 *   <li>查最新固化块号，并和最新块号比较，看固化落后多少</li>
 *   <li>取一个固化块，统计交易数和合约类型</li>
 *   <li>取这个块的全部回执，核对「交易数 = 回执数」，统计 TRC20/USDT 转账事件，挑一笔给你去 Tronscan 核对</li>
 *   <li>用 getblockbylimitnext 一次取几个块，确认批量接口可用</li>
 *   <li>扫最近若干个块的回执，看服务商有没有返回内部交易</li>
 * </ol>
 * 不写任何数据库，只读不写。
 */
public final class ProbeCommand {

    /** TRC20 Transfer(address,address,uint256) 事件签名的 Keccak-256 哈希，和以太坊 ERC20 相同。 */
    static final String TRANSFER_TOPIC = "ddf252ad1be2c89b69c2b068fc378daa952ba7f163c4a11628f55a4df523b3ef";
    /** USDT-TRC20 合约地址（Base58 与日志里的 20 字节十六进制写法）。 */
    static final String USDT_BASE58 = "TR7NHqjeKQxGTCi8q8ZY4pL8otSzgjLj6t";
    static final String USDT_LOG_HEX = "a614f803b6fd780986a42c78ec9c7f77e6ded13c";
    static final int USDT_DECIMALS = 6;

    private static final DateTimeFormatter TIME_FMT =
            DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss").withZone(ZoneId.of("UTC"));

    private final TronNodeClient client;
    private final PrintStream out;

    public ProbeCommand(TronNodeClient client, PrintStream out) {
        this.client = client;
        this.out = out;
    }

    /**
     * @param blockNumber 要检查的块号；为 null 时用最新固化块
     * @param scanBlocks  检查内部交易时扫描多少个块
     * @return 是否全部检查通过
     */
    public boolean run(Long blockNumber, int scanBlocks) {
        out.println("== TRON 节点体检（阶段 0）==");
        out.println("数据源: " + client.describe());
        out.println();
        int failures = 0;

        // ---- 1. 固化块号 ----
        out.println("[1/5] 最新固化块号");
        Long solidified = timed(client::latestSolidifiedBlockNumber, "latestSolidifiedBlockNumber");
        if (solidified == null) {
            out.println("      ✗ 拿不到最新固化块号，后面的检查无法进行。");
            return false;
        }
        out.printf("      最新固化块: %,d%n", solidified);
        Long head = timed(client::latestBlockNumber, "latestBlockNumber");
        if (head != null) {
            long lag = head - solidified;
            out.printf("      最新块（未固化）: %,d，固化块落后 %d 个块（约 %d 秒）%n", head, lag, lag * 3);
            out.println("      说明：TRON 约 3 秒出一个块，固化通常落后约 19 个块（1 分钟左右）。我们只入库固化块。");
        } else {
            failures++;
        }

        // ---- 2. 取一个块 ----
        long target = blockNumber != null ? blockNumber : solidified;
        out.println();
        out.printf("[2/5] 取块 %,d（getblockbynum）%n", target);
        Optional<Block> maybeBlock = timed(() -> client.getBlock(target), "getBlock");
        if (maybeBlock == null || maybeBlock.isEmpty()) {
            out.println("      ✗ 没有取到这个块" + (maybeBlock != null ? "（节点返回空，可能块号超过了固化高度）" : ""));
            return false;
        }
        Block block = maybeBlock.get();
        Instant blockTime = Instant.ofEpochMilli(block.timestampMs());
        out.printf("      块哈希: %s%n", block.blockId());
        out.printf("      出块时间: %s UTC（距现在 %d 秒）%n", TIME_FMT.format(blockTime),
                Duration.between(blockTime, Instant.now()).toSeconds());
        out.printf("      出块超级代表: %s%n", safeBase58(block.witnessAddress()));
        out.printf("      交易数: %d%n", block.transactions().size());
        Map<String, Integer> typeCounts = new TreeMap<>();
        for (Transaction tx : block.transactions()) {
            typeCounts.merge(String.valueOf(tx.contractType()), 1, Integer::sum);
        }
        out.println("      合约类型分布: " + typeCounts);

        // ---- 3. 回执 ----
        out.println();
        out.printf("[3/5] 取块 %,d 的全部回执（gettransactioninfobyblocknum）%n", target);
        List<TransactionInfo> infos = timed(() -> client.getTransactionInfos(target), "getTransactionInfos");
        if (infos == null) {
            return false;
        }
        out.printf("      回执数: %d%n", infos.size());
        Set<String> txIds = new HashSet<>();
        block.transactions().forEach(t -> txIds.add(t.txId()));
        long matched = infos.stream().filter(i -> txIds.contains(i.txId())).count();
        if (infos.size() == block.transactions().size() && matched == infos.size()) {
            out.println("      ✓ 交易数 = 回执数，且每条回执都能对上块里的交易");
        } else {
            failures++;
            out.printf("      ✗ 交易数 %d，回执数 %d，能对上的 %d —— 需要排查%n",
                    block.transactions().size(), infos.size(), matched);
        }
        long failed = infos.stream().filter(TransactionInfo::failed).count();
        out.printf("      失败的交易: %d 笔（失败交易也收手续费，但不产生转账）%n", failed);

        int trc20Transfers = 0;
        int usdtTransfers = 0;
        String sampleLine = null;
        Map<String, Transaction> txById = new HashMap<>();
        block.transactions().forEach(t -> txById.put(t.txId(), t));
        for (TransactionInfo info : infos) {
            for (TransactionInfo.Log logEntry : info.logs()) {
                if (logEntry.topics().size() == 3 && TRANSFER_TOPIC.equals(logEntry.topics().get(0))) {
                    trc20Transfers++;
                    if (USDT_LOG_HEX.equalsIgnoreCase(logEntry.address())) {
                        usdtTransfers++;
                        if (sampleLine == null) {
                            sampleLine = describeUsdtTransfer(info, logEntry);
                        }
                    }
                }
            }
        }
        out.printf("      TRC20 Transfer 事件: %d 条，其中 USDT（%s）: %d 条%n", trc20Transfers, USDT_BASE58, usdtTransfers);
        if (sampleLine != null) {
            out.println("      抽一笔 USDT 转账给你核对：");
            out.println(sampleLine);
        }

        // ---- 4. 批量取块 ----
        out.println();
        long rangeEnd = Math.min(target, solidified) + 1;
        long rangeStart = Math.max(0, rangeEnd - 3);
        out.printf("[4/5] 批量取块 [%,d, %,d)（getblockbylimitnext）%n", rangeStart, rangeEnd);
        List<Block> range = timed(() -> client.getBlocks(rangeStart, rangeEnd), "getBlocks");
        if (range == null) {
            failures++;
        } else if (range.size() != rangeEnd - rangeStart) {
            failures++;
            out.printf("      ✗ 期望 %d 个块，实际 %d 个%n", rangeEnd - rangeStart, range.size());
        } else {
            out.printf("      返回 %d 个块：%s%n", range.size(),
                    range.stream().map(b -> String.valueOf(b.number())).toList());
            // 同一个块用两种接口取到的哈希必须一样
            boolean sameAsSingle = range.stream()
                    .filter(b -> b.number() == block.number())
                    .allMatch(b -> b.blockId().equals(block.blockId()));
            if (!sameAsSingle) {
                failures++;
                out.println("      ✗ 批量接口和单块接口返回的块哈希不一致");
            }
            if (!checkParentLinks(range)) {
                failures++;
            }
        }

        // ---- 5. 内部交易 ----
        out.println();
        out.printf("[5/5] 扫描最近 %d 个固化块的回执，看有没有内部交易%n", scanBlocks);
        int internalCount = 0;
        int internalWithValue = 0;
        int scanned = 0;
        for (long n = solidified; n > solidified - scanBlocks && n >= 0; n--) {
            long num = n;
            List<TransactionInfo> list = timedQuiet(() -> client.getTransactionInfos(num));
            if (list == null) {
                continue;
            }
            scanned++;
            for (TransactionInfo info : list) {
                internalCount += info.internalTransactions().size();
                for (TransactionInfo.InternalTransaction it : info.internalTransactions()) {
                    if (it.callValues().stream().anyMatch(cv -> cv.amount() > 0)) {
                        internalWithValue++;
                    }
                }
            }
        }
        out.printf("      扫了 %d 个块，内部交易 %d 条，其中带金额的 %d 条%n", scanned, internalCount, internalWithValue);
        if (internalCount == 0) {
            out.println("      ⚠ 一条都没有：这个服务商的节点很可能没开启 vm.saveInternalTx，拿不到内部交易。");
            out.println("        影响：经智能合约转出的 TRX（如 DEX 兑换后打给用户的 TRX）会断链。等自建节点开启该开关后补上。");
        } else {
            out.println("      ✓ 服务商返回了内部交易");
        }

        // ---- 总结 ----
        out.println();
        out.printf("本次共发出 %d 次请求（含重试）。%n", client.requestCount());
        out.println(failures == 0 ? "结论：✓ 全部检查通过" : "结论：✗ 有 " + failures + " 项检查没通过，见上面的 ✗");
        return failures == 0;
    }

    private boolean checkParentLinks(List<Block> blocks) {
        for (int i = 1; i < blocks.size(); i++) {
            Block prev = blocks.get(i - 1);
            Block cur = blocks.get(i);
            if (cur.number() != prev.number() + 1 || !prev.blockId().equals(cur.parentHash())) {
                out.printf("      ✗ 块 %d 的父哈希对不上块 %d%n", cur.number(), prev.number());
                return false;
            }
        }
        out.println("      ✓ 块号连续，且每个块的 parentHash 都等于前一个块的哈希（这就是「链」）");
        return true;
    }

    private String describeUsdtTransfer(TransactionInfo info, TransactionInfo.Log logEntry) {
        try {
            String from = TronAddress.fromTopic(logEntry.topics().get(1));
            String to = TronAddress.fromTopic(logEntry.topics().get(2));
            BigInteger raw = logEntry.data().isEmpty() ? BigInteger.ZERO : new BigInteger(logEntry.data(), 16);
            BigDecimal amount = new BigDecimal(raw).movePointLeft(USDT_DECIMALS);
            return "        交易哈希: " + info.txId() + "\n"
                    + "        付款人:   " + from + "\n"
                    + "        收款人:   " + to + "\n"
                    + "        金额:     " + amount.toPlainString() + " USDT（链上原始值 " + raw + "，精度 6 位）\n"
                    + "        核对地址: https://tronscan.org/#/transaction/" + info.txId();
        } catch (RuntimeException e) {
            return "        （解码失败: " + e.getMessage() + "）";
        }
    }

    private static String safeBase58(String hex) {
        try {
            return hex == null ? "(无)" : TronAddress.hexToBase58(hex);
        } catch (IllegalArgumentException e) {
            return hex + "（无法转换）";
        }
    }

    private <T> T timed(Supplier<T> call, String name) {
        long start = System.nanoTime();
        try {
            T result = call.get();
            out.printf("      （%s 耗时 %d ms）%n", name, (System.nanoTime() - start) / 1_000_000);
            return result;
        } catch (NodeException | IllegalArgumentException e) {
            out.println("      ✗ " + name + " 失败: " + e.getMessage());
            return null;
        }
    }

    private <T> T timedQuiet(Supplier<T> call) {
        try {
            return call.get();
        } catch (NodeException e) {
            out.println("      ✗ 失败: " + e.getMessage());
            return null;
        }
    }
}
