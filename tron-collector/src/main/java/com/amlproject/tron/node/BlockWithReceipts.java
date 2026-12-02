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

    public BlockWithReceipts {
        receipts = List.copyOf(receipts);
    }

    /** 核对并配对；对不上时抛 {@link IncompleteDataException}，调用方应稍后重试这个块。 */
    public static BlockWithReceipts of(Block block, List<TransactionInfo> infos) {
        List<Transaction> txs = block.transactions();
        String where = "块 " + block.number();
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
