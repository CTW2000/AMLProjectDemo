package com.amlproject.tron.node.model;

import java.util.List;

/**
 * 一个区块。
 *
 * @param number         块号
 * @param blockId        块哈希（64 位十六进制）
 * @param parentHash     父块哈希，用来校验块是不是连续的
 * @param timestampMs    出块时间，毫秒级 Unix 时间戳
 * @param witnessAddress 出块的超级代表地址（41 开头的十六进制）
 * @param transactions   块里的交易，按在块中的顺序排列
 */
public record Block(
        long number,
        String blockId,
        String parentHash,
        long timestampMs,
        String witnessAddress,
        List<Transaction> transactions) {

    public Block {
        transactions = List.copyOf(transactions);
    }
}
