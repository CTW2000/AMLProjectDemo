package com.amlproject.tron.probe;

import com.amlproject.tron.extract.KnownTokens;

import com.amlproject.tron.address.TronAddress;
import com.amlproject.tron.node.BlockWithReceipts;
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
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.TreeMap;
import java.util.function.Supplier;

/**
 * 阶段 0 的「体检」命令：确认能连上节点、接口都能用、数据长得和预期一样。只读，不写任何数据库。
 *
 * <ol>
 *   <li>查最新固化块号，并和最新块号比较，看固化落后多少</li>
 *   <li>取一个固化块，统计交易数和合约类型</li>
 *   <li>取这个块的全部回执，核对「回执和交易一一对应」，统计 TRC20/USDT 转账事件，挑一笔给你去 Tronscan 核对</li>
 *   <li>用 getblockbylimitnext 一次取几个块，确认批量接口可用、块是连起来的</li>
 *   <li>扫最近若干个块的回执，看服务商有没有返回内部交易</li>
 *   <li>取一个很早的块，确认节点有完整历史（不是只保留最近数据的 Lite 节点）</li>
 * </ol>
 */
public final class ProbeCommand {

    /** TRC20 Transfer(address,address,uint256) 事件签名的 Keccak-256 哈希，和以太坊 ERC20 相同。 */
    static final String TRANSFER_TOPIC = "ddf252ad1be2c89b69c2b068fc378daa952ba7f163c4a11628f55a4df523b3ef";
    /** USDT-TRC20 合约地址（Base58 与日志里的 20 字节十六进制写法）。 */
    static final String USDT_BASE58 = KnownTokens.USDT;
    static final String USDT_LOG_HEX = KnownTokens.USDT_LOG_HEX;
    static final int USDT_DECIMALS = KnownTokens.USDT_DECIMALS;
    /** 第 6 项检查用的早期块（2018 年）。Lite FullNode 只保留最近 65,536 个块，取不到它。 */
    static final long HISTORY_BLOCK = 1_000_000L;
    /** 最新固化块偶尔在服务商的另一台后端节点上还没有，此时往前退几个块再试。 */
    static final int FALLBACK_BLOCKS = 3;

    private static final DateTimeFormatter TIME_FMT =
            DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss").withZone(ZoneId.of("UTC"));

    private final TronNodeClient client;
    private final PrintStream out;
    private int failures;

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
        failures = 0;
        out.println("== TRON 节点体检（阶段 0）==");
        out.println("数据源: " + client.describe());
        out.println();

        // ---- 1. 固化块号 ----
        out.println("[1/6] 最新固化块号");
        Long solidified = call(client::latestSolidifiedBlockNumber, "latestSolidifiedBlockNumber");
        if (solidified == null) {
            out.println("      ✗ 拿不到最新固化块号，后面的检查无法进行。");
            return summary(false);
        }
        out.printf("      最新固化块: %,d%n", solidified);
        Long head = call(client::latestBlockNumber, "latestBlockNumber");
        if (head != null) {
            long lag = head - solidified;
            out.printf("      最新块（未固化）: %,d，固化块落后 %d 个块（约 %d 秒）%n", head, lag, lag * 3);
            out.println("      说明：TRON 约 3 秒出一个块，固化通常落后约 19 个块（1 分钟左右）。我们只入库固化块。");
            out.println("      （用「按确认数」模式时，这个差值就是配置的确认数，表示程序只认这么老的块。）");
        } else {
            failures++;
        }

        // ---- 2. 取一个块 ----
        long target = blockNumber != null ? blockNumber : solidified;
        out.println();
        out.printf("[2/6] 取块 %,d（getblockbynum）%n", target);
        Optional<Block> maybeBlock = call(() -> client.getBlock(target), "getBlock");
        if (maybeBlock != null && maybeBlock.isEmpty() && blockNumber == null && target >= FALLBACK_BLOCKS) {
            long older = target - FALLBACK_BLOCKS;
            out.printf("      ⚠ 节点返回空：刚查到的最新固化块，在服务商的另一台后端节点上还没有（各节点高度略有差异）。"
                    + "改取块 %,d%n", older);
            maybeBlock = call(() -> client.getBlock(older), "getBlock");
        }
        if (maybeBlock == null || maybeBlock.isEmpty()) {
            out.println("      ✗ 没有取到块" + (maybeBlock != null ? "（节点返回空，可能块号超过了固化高度）" : ""));
            return summary(false);
        }
        Block block = maybeBlock.get();
        Instant blockTime = Instant.ofEpochMilli(block.timestampMs());
        out.printf("      块号: %,d%n", block.number());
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
        out.printf("[3/6] 取块 %,d 的全部回执（gettransactioninfobyblocknum）%n", block.number());
        List<TransactionInfo> infos = call(() -> client.getTransactionInfos(block.number()), "getTransactionInfos");
        if (infos == null) {
            failures++;
        } else {
            out.printf("      回执数: %d%n", infos.size());
            try {
                BlockWithReceipts.of(block, infos);
                out.println("      ✓ 回执和交易一一对应（数量相等，交易哈希全部对得上）");
            } catch (NodeException e) {
                failures++;
                out.println("      ✗ 回执和交易对不上: " + e.getMessage());
            }
            describeReceipts(infos);
        }

        // ---- 4. 批量取块 ----
        out.println();
        long rangeEnd = block.number() + 1;
        long rangeStart = Math.max(0, rangeEnd - 3);
        out.printf("[4/6] 批量取块 [%,d, %,d)（getblockbylimitnext）%n", rangeStart, rangeEnd);
        List<Block> range = call(() -> client.getBlocks(rangeStart, rangeEnd), "getBlocks");
        if (range == null) {
            failures++;
        } else {
            out.printf("      返回 %d 个块：%s%n", range.size(),
                    range.stream().map(b -> String.valueOf(b.number())).toList());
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
        out.printf("[5/6] 扫描最近 %d 个固化块的回执，看有没有内部交易%n", scanBlocks);
        checkInternalTransactions(block.number(), scanBlocks);

        // ---- 6. 历史数据 ----
        out.println();
        out.printf("[6/6] 取一个 2018 年的老块 %,d，确认节点有完整历史%n", HISTORY_BLOCK);
        Optional<Block> old = call(() -> client.getBlock(HISTORY_BLOCK), "getBlock");
        if (old != null && old.isPresent()) {
            out.printf("      ✓ 取到了，出块时间 %s UTC%n", TIME_FMT.format(Instant.ofEpochMilli(old.get().timestampMs())));
        } else {
            failures++;
            out.println("      ✗ 取不到老块：这个节点可能是只保留最近数据的 Lite 节点，不能用来回填历史。");
        }

        return summary(failures == 0);
    }

    private void describeReceipts(List<TransactionInfo> infos) {
        long failed = infos.stream().filter(TransactionInfo::failed).count();
        out.printf("      失败的交易: %d 笔（失败交易也收手续费，但不产生转账）%n", failed);
        int trc20Transfers = 0;
        int usdtTransfers = 0;
        String sampleLine = null;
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
    }

    private void checkInternalTransactions(long fromBlock, int scanBlocks) {
        int internalCount = 0;
        int internalWithValue = 0;
        int scanned = 0;
        for (long n = fromBlock; n > fromBlock - scanBlocks && n >= 0; n--) {
            long num = n;
            List<TransactionInfo> list = call(() -> client.getTransactionInfos(num), null);
            if (list == null) {
                // 一个块在重试用尽后仍失败，多半是持续限流或网络问题，后面的块也会一样失败。
                // 提前结束，免得每个块都白白重试几分钟。
                out.println("      已提前结束扫描：后面的块大概率也会同样失败。");
                break;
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
        int planned = (int) Math.min(scanBlocks, fromBlock + 1);
        out.printf("      成功扫了 %d/%d 个块，内部交易 %d 条，其中带金额的 %d 条%n",
                scanned, planned, internalCount, internalWithValue);
        if (scanned < planned) {
            // 「没检查成」和「检查结果是没有」必须分开说，否则会误导判断
            failures++;
            out.printf("      ✗ 有 %d 个块的回执没取到，这一项不能下结论。%n", planned - scanned);
        } else if (internalCount == 0 && client.historyCoverage().hasInternalTx(fromBlock)) {
            // 配置（node.history.internal-tx-from-block）说这些块应该有内部交易，数据源却一条都没给：
            // 不报错的话，经合约转出的 TRX 会整段漏记，而程序看起来一切正常（阶段 1 问题 A）
            failures++;
            out.printf("      ✗ 一条都没有，但配置说这个数据源从块 %,d 起有内部交易（node.history.internal-tx-from-block）。%n",
                    client.historyCoverage().internalTxFromBlock());
            out.println("        最可能的原因：节点没开 vm.saveInternalTx，或者配置的边界不对（用 coverage 命令重测）。");
            out.println("        不处理的话，经合约转出的 TRX 会漏记，而且不会有任何报错。扫的块很少（--scan 1、2）时也可能是碰巧没有。");
        } else if (internalCount == 0) {
            out.println("      ⚠ 一条都没有。最可能的原因：这个服务商的节点没开启 vm.saveInternalTx，拿不到内部交易。");
            out.println("        影响：经智能合约转出的 TRX（如 DEX 兑换后打给用户的 TRX）会断链。等自建节点开启该开关后补上。");
            out.println("        （配置里已经写明这段没有内部交易，所以是已知限制，不算体检失败。）");
        } else {
            out.println("      ✓ 服务商返回了内部交易");
        }
    }

    private boolean summary(boolean ok) {
        out.println();
        out.printf("本次共发出 %d 次请求（含重试）。%n", client.requestCount());
        out.println(ok ? "结论：✓ 全部检查通过" : "结论：✗ 有检查没通过，见上面的 ✗");
        return ok;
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
                    + "        金额:     " + amount.stripTrailingZeros().toPlainString() + " USDT（链上原始值 " + raw + "，精度 6 位）\n"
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

    /** 调用一次节点；失败时打印原因并返回 null。name 不为 null 时还打印耗时。 */
    private <T> T call(Supplier<T> call, String name) {
        long start = System.nanoTime();
        try {
            T result = call.get();
            if (name != null) {
                out.printf("      （%s 耗时 %d ms）%n", name, (System.nanoTime() - start) / 1_000_000);
            }
            return result;
        } catch (NodeException | IllegalArgumentException e) {
            out.println("      ✗ " + (name == null ? "" : name + " ") + "失败: " + e.getMessage());
            return null;
        }
    }
}
