package com.amlproject.tron.extract;

import java.util.List;

/**
 * 一个块解析后的全部结果：块信息、每笔交易的摘要、全部转账、4 类关系数据、统计。store.ClickHouseWriter 把它写进 ClickHouse。
 *
 * @param blockNumber  块号
 * @param blockHash    块哈希
 * @param parentHash   父块哈希
 * @param blockTimeMs  出块时间（毫秒）
 * @param transactions 每笔交易的摘要，按块内顺序
 * @param transfers    全部成功的转账，按 (txIndex, 类型, logIndex) 排序
 * @param delegations  成功的资源代理和收回，按块内顺序
 * @param accountEvents 成功的账户激活（AccountCreateContract）和权限变更，按块内顺序
 * @param blacklistEvents 真 USDT 合约发出的黑名单事件，按块内顺序
 * @param unparsedLogs 没能解析、原样保存的日志（4 个 topic 的 Transfer、格式不对的 Transfer 或黑名单事件），按块内顺序
 * @param approvals    TRC20 授权事件（所有合约），按块内顺序
 * @param contractEvents 白名单里的合约事件原文（{@link ContractEvents}），按块内顺序
 * @param otherLogs    日志目录：没进上面任何一张表的日志，只记位置和事件签名（{@link OtherLog}），按块内顺序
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
        List<ResourceDelegation> delegations,
        List<AccountEvent> accountEvents,
        List<BlacklistEvent> blacklistEvents,
        List<UnparsedLog> unparsedLogs,
        List<TokenApproval> approvals,
        List<ContractEvent> contractEvents,
        List<OtherLog> otherLogs,
        boolean internalTxRecorded,
        ExtractionStats stats) {

    /** 解析版本 2 的字段（没有日志目录）。 */
    public BlockExtraction(long blockNumber, String blockHash, String parentHash, long blockTimeMs,
                           List<TxSummary> transactions, List<Transfer> transfers,
                           List<ResourceDelegation> delegations, List<AccountEvent> accountEvents,
                           List<BlacklistEvent> blacklistEvents, List<UnparsedLog> unparsedLogs,
                           List<TokenApproval> approvals, List<ContractEvent> contractEvents,
                           boolean internalTxRecorded, ExtractionStats stats) {
        this(blockNumber, blockHash, parentHash, blockTimeMs, transactions, transfers, delegations, accountEvents,
                blacklistEvents, unparsedLogs, approvals, contractEvents, List.of(), internalTxRecorded, stats);
    }

    /** 没有授权和白名单事件的块（测试用）。 */
    public BlockExtraction(long blockNumber, String blockHash, String parentHash, long blockTimeMs,
                           List<TxSummary> transactions, List<Transfer> transfers,
                           List<ResourceDelegation> delegations, List<AccountEvent> accountEvents,
                           List<BlacklistEvent> blacklistEvents, List<UnparsedLog> unparsedLogs,
                           boolean internalTxRecorded, ExtractionStats stats) {
        this(blockNumber, blockHash, parentHash, blockTimeMs, transactions, transfers, delegations, accountEvents,
                blacklistEvents, unparsedLogs, List.of(), List.of(), List.of(), internalTxRecorded, stats);
    }

    public BlockExtraction {
        transactions = List.copyOf(transactions);
        transfers = List.copyOf(transfers);
        delegations = List.copyOf(delegations);
        accountEvents = List.copyOf(accountEvents);
        blacklistEvents = List.copyOf(blacklistEvents);
        unparsedLogs = List.copyOf(unparsedLogs);
        approvals = List.copyOf(approvals);
        contractEvents = List.copyOf(contractEvents);
        otherLogs = List.copyOf(otherLogs);
    }
}
