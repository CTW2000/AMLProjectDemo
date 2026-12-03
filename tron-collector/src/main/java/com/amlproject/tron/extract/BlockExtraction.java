package com.amlproject.tron.extract;

import java.util.List;

/**
 * 一个块解析后的全部结果：块信息、每笔交易的摘要、全部转账、统计。阶段 2 会把它原样写进 ClickHouse。
 *
 * @param blockNumber  块号
 * @param blockHash    块哈希
 * @param parentHash   父块哈希
 * @param blockTimeMs  出块时间（毫秒）
 * @param transactions 每笔交易的摘要，按块内顺序
 * @param transfers    全部成功的转账，按 (txIndex, 类型, logIndex) 排序
 * @param internalTxRecorded 数据源在这个块有没有记录内部交易。false 时「没有内部转账」不代表链上真的没有
 *                     （数据源这段历史没开 vm.saveInternalTx），阶段 2 写进 blocks 表，查询时据此区分
 * @param stats        统计
 */
public record BlockExtraction(
        long blockNumber,
        String blockHash,
        String parentHash,
        long blockTimeMs,
        List<TxSummary> transactions,
        List<Transfer> transfers,
        boolean internalTxRecorded,
        ExtractionStats stats) {

    public BlockExtraction {
        transactions = List.copyOf(transactions);
        transfers = List.copyOf(transfers);
    }
}
