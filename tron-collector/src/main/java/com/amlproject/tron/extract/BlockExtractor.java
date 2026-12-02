package com.amlproject.tron.extract;

import com.amlproject.tron.address.TronAddress;
import com.amlproject.tron.node.BlockWithReceipts;
import com.amlproject.tron.node.model.Block;
import com.amlproject.tron.node.model.Transaction;
import com.amlproject.tron.node.model.TransactionInfo;
import com.amlproject.tron.node.model.TransactionInfo.CallValue;
import com.amlproject.tron.node.model.TransactionInfo.InternalTransaction;
import com.amlproject.tron.node.model.TransactionInfo.Log;
import com.amlproject.tron.node.model.contract.AccountCreateContract;
import com.amlproject.tron.node.model.contract.Contract;
import com.amlproject.tron.node.model.contract.DelegateResourceContract;
import com.amlproject.tron.node.model.contract.FreezeBalanceV2Contract;
import com.amlproject.tron.node.model.contract.OtherContract;
import com.amlproject.tron.node.model.contract.TransferAssetContract;
import com.amlproject.tron.node.model.contract.TransferContract;
import com.amlproject.tron.node.model.contract.TriggerSmartContract;
import com.amlproject.tron.node.model.contract.UnDelegateResourceContract;
import com.amlproject.tron.node.model.contract.UnfreezeBalanceV2Contract;

import java.math.BigInteger;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/**
 * 把「块 + 回执」解析成交易摘要和转账。这是第一层数据的核心逻辑，规则如下：
 *
 * <ol>
 *   <li><b>只有成功的交易才产生转账。</b>失败交易（回执 result=FAILED，或 contractRet 不是 SUCCESS）只记摘要。</li>
 *   <li><b>TRX：</b>TransferContract 的 amount；以及调用合约时附带的 call_value（调用方 → 合约）。</li>
 *   <li><b>TRC10：</b>TransferAssetContract；以及调用合约时附带的 call_token_value（调用方 → 合约）。</li>
 *   <li><b>TRC20：</b>回执日志里的 Transfer(from, to, value) 事件。代币就是<b>发出事件的合约</b>，
 *       所以假 USDT 合约发的事件不会被当成真 USDT。金额为 0 的也保留：零金额转账是「地址投毒」诈骗的典型手法。</li>
 *   <li><b>内部交易：</b>合约执行中转出的 TRX/TRC10，跳过被回滚的（rejected）和金额为 0 的（只是调用，没转钱）。</li>
 * </ol>
 *
 * <p>解析不了的东西不丢、不猜，记进 {@link ExtractionStats}。数据本身自相矛盾时（如 TRX 转账没有收款人）直接抛异常，
 * 让这个块失败重试，而不是写入一条残缺的数据。
 */
public final class BlockExtractor {

    /** Transfer(address,address,uint256) 事件签名的 Keccak-256 哈希，所有 TRC20/ERC20 代币都一样。 */
    public static final String TRANSFER_TOPIC = "ddf252ad1be2c89b69c2b068fc378daa952ba7f163c4a11628f55a4df523b3ef";

    private static final Comparator<Transfer> ORDER = Comparator.comparingInt(Transfer::txIndex)
            .thenComparing(Transfer::type)
            .thenComparingInt(Transfer::logIndex);

    public BlockExtraction extract(BlockWithReceipts input) {
        Block block = input.block();
        List<Transaction> txs = block.transactions();
        List<TransactionInfo> receipts = input.receipts();

        List<TxSummary> summaries = new ArrayList<>(txs.size());
        List<Transfer> transfers = new ArrayList<>();
        Map<String, Integer> unparsed = new TreeMap<>();
        int failed = 0;
        int[] logProblems = new int[2]; // [0] NFT 转账，[1] 格式不对

        for (int i = 0; i < txs.size(); i++) {
            Transaction tx = txs.get(i);
            TransactionInfo info = receipts.get(i);
            Ctx ctx = new Ctx(block.number(), block.timestampMs(), tx.txId(), tx.indexInBlock());
            boolean success = isSuccess(tx, info);
            summaries.add(summary(ctx, tx, info, success));
            if (tx.contract() instanceof OtherContract other) {
                unparsed.merge(other.type(), 1, Integer::sum);
            }
            if (!success) {
                failed++;
                continue;
            }
            mainTransfers(ctx, tx.contract(), transfers);
            trc20Transfers(ctx, info.logs(), transfers, logProblems);
            internalTransfers(ctx, info.internalTransactions(), transfers);
        }

        transfers.sort(ORDER);
        Map<TransferType, Integer> byType = new EnumMap<>(TransferType.class);
        for (TransferType t : TransferType.values()) {
            byType.put(t, 0);
        }
        for (Transfer t : transfers) {
            byType.merge(t.type(), 1, Integer::sum);
        }
        return new BlockExtraction(block.number(), block.blockId(), block.parentHash(), block.timestampMs(),
                summaries, transfers,
                new ExtractionStats(byType, failed, logProblems[0], logProblems[1], unparsed));
    }

    /** 一笔交易的定位信息，生成转账时每条都要带上。 */
    private record Ctx(long blockNumber, long blockTimeMs, String txHash, int txIndex) {
        Transfer transfer(int logIndex, TransferType type, String token, String from, String to, BigInteger amount) {
            return new Transfer(blockNumber, blockTimeMs, txHash, txIndex, logIndex, type, token, from, to, amount);
        }

        String where() {
            return "块 " + blockNumber + " 交易 " + txHash;
        }
    }

    /**
     * 成功的判断：回执说失败就是失败；否则看 contractRet。
     * 系统合约（转账、代理等）能进块就说明执行成功了，老块里 contractRet 可能缺失或是 DEFAULT，也算成功。
     */
    static boolean isSuccess(Transaction tx, TransactionInfo info) {
        if (info.failed()) {
            return false;
        }
        String ret = tx.contractRet();
        return ret == null || "SUCCESS".equals(ret) || "DEFAULT".equals(ret);
    }

    private static void mainTransfers(Ctx ctx, Contract contract, List<Transfer> out) {
        switch (contract) {
            case TransferContract c -> out.add(ctx.transfer(-1, TransferType.TRX, Transfer.TRX,
                    required(c.ownerAddress(), "付款人", ctx), required(c.toAddress(), "收款人", ctx),
                    BigInteger.valueOf(c.amount())));
            case TransferAssetContract c -> {
                if (c.assetId() == null || c.assetId().isEmpty()) {
                    throw new IllegalStateException(ctx.where() + "：TRC10 转账缺少代币 ID");
                }
                out.add(ctx.transfer(-1, TransferType.TRC10, c.assetId(),
                        required(c.ownerAddress(), "付款人", ctx), required(c.toAddress(), "收款人", ctx),
                        BigInteger.valueOf(c.amount())));
            }
            case TriggerSmartContract c -> {
                // 调用合约时可以顺带转 TRX 或 TRC10 给合约，比如往 DEX 里存 TRX
                if (c.callValue() > 0) {
                    out.add(ctx.transfer(-1, TransferType.TRX, Transfer.TRX,
                            required(c.ownerAddress(), "调用方", ctx), required(c.contractAddress(), "合约", ctx),
                            BigInteger.valueOf(c.callValue())));
                }
                if (c.callTokenValue() > 0 && c.tokenId() > 0) {
                    out.add(ctx.transfer(-1, TransferType.TRC10, String.valueOf(c.tokenId()),
                            required(c.ownerAddress(), "调用方", ctx), required(c.contractAddress(), "合约", ctx),
                            BigInteger.valueOf(c.callTokenValue())));
                }
            }
            case DelegateResourceContract c -> { }
            case UnDelegateResourceContract c -> { }
            case AccountCreateContract c -> { }
            case FreezeBalanceV2Contract c -> { }
            case UnfreezeBalanceV2Contract c -> { }
            case OtherContract c -> { }
        }
    }

    private static void trc20Transfers(Ctx ctx, List<Log> logs, List<Transfer> out, int[] problems) {
        for (int i = 0; i < logs.size(); i++) {
            Log log = logs.get(i);
            List<String> topics = log.topics();
            if (topics.isEmpty() || !TRANSFER_TOPIC.equalsIgnoreCase(strip0x(topics.get(0)))) {
                continue;
            }
            String data = strip0x(log.data() == null ? "" : log.data());
            try {
                String from;
                String to;
                String value;
                if (topics.size() == 3 && data.length() == 64) {
                    // 标准写法：from、to 带 indexed，放在 topics 里；金额放在 data
                    from = TronAddress.fromTopic(topics.get(1));
                    to = TronAddress.fromTopic(topics.get(2));
                    value = data;
                } else if (topics.size() == 1 && data.length() == 192) {
                    // 少数老代币三个参数都没加 indexed，全部挤在 data 里
                    from = TronAddress.fromTopic(data.substring(0, 64));
                    to = TronAddress.fromTopic(data.substring(64, 128));
                    value = data.substring(128);
                } else if (topics.size() == 4) {
                    // TRC721（NFT）的 Transfer：第 3 个 indexed 参数是 tokenId，不是金额
                    problems[0]++;
                    continue;
                } else {
                    problems[1]++;
                    continue;
                }
                if (log.address() == null) {
                    problems[1]++;
                    continue;
                }
                String token = TronAddress.hexToBase58(log.address());
                out.add(ctx.transfer(i, TransferType.TRC20, token, from, to, new BigInteger(value, 16)));
            } catch (IllegalArgumentException e) {
                problems[1]++;
            }
        }
    }

    private static void internalTransfers(Ctx ctx, List<InternalTransaction> internals, List<Transfer> out) {
        int seq = 0;
        for (InternalTransaction it : internals) {
            if (it.rejected()) {
                continue;
            }
            for (CallValue cv : it.callValues()) {
                if (cv.amount() <= 0) {
                    continue;
                }
                String token = (cv.tokenId() == null || cv.tokenId().isEmpty()) ? Transfer.TRX : cv.tokenId();
                out.add(ctx.transfer(seq++, TransferType.INTERNAL, token,
                        required(it.callerAddress(), "内部交易发起方", ctx),
                        required(it.transferToAddress(), "内部交易接收方", ctx),
                        BigInteger.valueOf(cv.amount())));
            }
        }
    }

    private static TxSummary summary(Ctx ctx, Transaction tx, TransactionInfo info, boolean success) {
        Contract c = tx.contract();
        String target = switch (c) {
            case TransferContract t -> t.toAddress();
            case TransferAssetContract t -> t.toAddress();
            case TriggerSmartContract t -> t.contractAddress();
            case DelegateResourceContract t -> t.receiverAddress();
            case UnDelegateResourceContract t -> t.receiverAddress();
            case AccountCreateContract t -> t.accountAddress();
            case FreezeBalanceV2Contract t -> null;
            case UnfreezeBalanceV2Contract t -> null;
            case OtherContract t -> null;
        };
        TransactionInfo.Resources r = info.resources();
        return new TxSummary(ctx.blockNumber(), ctx.blockTimeMs(), ctx.txHash(), ctx.txIndex(), c.type(),
                lenientBase58(c.ownerAddress()), lenientBase58(target), success, tx.contractRet(),
                info.feeSun(), r.energyUsageTotal(), r.energyFeeSun(), r.netUsage(), r.netFeeSun());
    }

    /** 转账里的地址必须存在且合法，否则这条数据有问题，宁可让整块失败重试，也不写残缺数据。 */
    private static String required(String hex, String what, Ctx ctx) {
        if (hex == null) {
            throw new IllegalStateException(ctx.where() + "：缺少" + what + "地址");
        }
        try {
            return TronAddress.hexToBase58(hex);
        } catch (IllegalArgumentException e) {
            throw new IllegalStateException(ctx.where() + "：" + what + "地址不合法: " + hex, e);
        }
    }

    /** 摘要里的地址只用于展示和统计，不合法时记为 null，不影响整块。 */
    private static String lenientBase58(String hex) {
        if (hex == null) {
            return null;
        }
        try {
            return TronAddress.hexToBase58(hex);
        } catch (IllegalArgumentException e) {
            return null;
        }
    }

    private static String strip0x(String s) {
        return s.startsWith("0x") || s.startsWith("0X") ? s.substring(2) : s;
    }
}
