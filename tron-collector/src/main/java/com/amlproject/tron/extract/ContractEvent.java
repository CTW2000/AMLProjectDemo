package com.amlproject.tron.extract;

import java.util.List;

/**
 * 白名单里的一条合约事件，原样保存，对应 contract_events 表的一行。白名单见 {@link ContractEvents}。
 *
 * <p>只按事件签名（topic0）筛，不按合约地址筛：同一种跨链桥事件会由很多合约发出（每个 OFT 代币一个合约），
 * 按地址筛会漏掉新部署的；假合约也可能发同名事件，所以每行都带着发出事件的合约，用的时候按合约过滤。
 *
 * @param blockNumber 块号
 * @param blockTimeMs 出块时间（毫秒）
 * @param txHash      交易哈希
 * @param txIndex     交易在块中的序号
 * @param logIndex    事件在回执日志里的序号
 * @param contract    发出事件的合约（Base58）；地址不合法时是节点给的原文；节点没给时是空串
 * @param event       事件名，如 OFTSent（由 topic0 查白名单得到，方便看；以 topic0 为准）
 * @param topic0      事件签名的 Keccak-256，64 位小写十六进制
 * @param topics      节点给的全部 topics 原文（含 topic0）
 * @param data        节点给的 data 原文（十六进制）
 */
public record ContractEvent(
        long blockNumber,
        long blockTimeMs,
        String txHash,
        int txIndex,
        int logIndex,
        String contract,
        String event,
        String topic0,
        List<String> topics,
        String data) {

    public ContractEvent {
        topics = List.copyOf(topics);
    }
}
