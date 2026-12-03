package com.amlproject.tron.node;

import com.amlproject.tron.node.model.Block;
import com.amlproject.tron.node.model.Transaction;
import com.amlproject.tron.node.model.TransactionInfo;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * 一个块 + 它的全部回执，已核对一致，且回执按交易在块中的顺序排好。
 *
 * <p>为什么要核对：回执接口对「空块」和「这台节点上还没有这个块」都可能返回空列表；
 * 服务商还可能偶尔少返回几条。只有拿块里的交易清单来对，才能发现问题。
 *
 * @param block    区块
 * @param receipts 回执，receipts.get(i) 对应 block.transactions().get(i)
 */
public record BlockWithReceipts(Block block, List<TransactionInfo> receipts) {

    /** 不经过 {@link #of} 直接构造时也要保证一一对应，否则手续费、日志会安静地挂到别的交易上。 */
    public BlockWithReceipts {
        receipts = List.copyOf(receipts);
        List<Transaction> txs = block.transactions();
        if (receipts.size() != txs.size()) {
            throw new IllegalArgumentException("回执数 " + receipts.size() + " 和交易数 " + txs.size() + " 不一致");
        }
        for (int i = 0; i < txs.size(); i++) {
            if (!txs.get(i).txId().equals(receipts.get(i).txId())) {
                throw new IllegalArgumentException("第 " + i + " 条回执属于交易 " + receipts.get(i).txId()
                        + "，不是 " + txs.get(i).txId() + "；请用 BlockWithReceipts.of() 配对");
            }
        }
    }

    /** 核对并配对；对不上时抛 {@link IncompleteDataException}，调用方应稍后重试这个块。认为数据源历史完整。 */
    public static BlockWithReceipts of(Block block, List<TransactionInfo> infos) {
        return of(block, infos, HistoryCoverage.FULL);
    }

    /**
     * 核对并配对。和 {@link #of(Block, List)} 的区别：已知数据源没有这段历史的回执时，
     * 抛 {@link HistoryNotAvailableException}（重试没用），而不是 {@link IncompleteDataException}（稍后重试）。
     */
    public static BlockWithReceipts of(Block block, List<TransactionInfo> infos, HistoryCoverage coverage) {
        List<Transaction> txs = block.transactions();
        String where = "块 " + block.number();
        if (infos.isEmpty() && !txs.isEmpty()) {
            if (block.number() == 0) {
                throw new HistoryNotAvailableException("创世块（0 号块）的 " + txs.size()
                        + " 笔交易是初始分配，从来没有执行过，所以没有回执，需要单独处理");
            }
            if (!coverage.hasReceipts(block.number())) {
                throw new HistoryNotAvailableException(where + " 有 " + txs.size() + " 笔交易，但这个数据源从块 "
                        + String.format("%,d", coverage.receiptsFromBlock()) + " 起才有回执。重试没有用，这段历史要换数据源（如自建节点）");
            }
        }
        if (infos.size() != txs.size()) {
            throw new IncompleteDataException(where + " 有 " + txs.size() + " 笔交易，却只拿到 "
                    + infos.size() + " 条回执");
        }
        Map<String, TransactionInfo> byId = new HashMap<>();
        for (TransactionInfo info : infos) {
            if (info.blockNumber() != block.number()) {
                throw new NodeException(where + " 的回执里混入了块 " + info.blockNumber() + " 的回执（交易 " + info.txId() + "）");
            }
            if (byId.put(info.txId(), info) != null) {
                throw new NodeException(where + " 的回执里交易 " + info.txId() + " 出现了两次");
            }
        }
        List<TransactionInfo> ordered = new ArrayList<>(txs.size());
        for (Transaction tx : txs) {
            TransactionInfo info = byId.get(tx.txId());
            if (info == null) {
                throw new IncompleteDataException(where + " 的交易 " + tx.txId() + " 没有对应的回执");
            }
            ordered.add(info);
        }
        return new BlockWithReceipts(block, ordered);
    }
}
