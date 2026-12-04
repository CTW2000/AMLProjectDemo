package com.amlproject.tron.extract;

/**
 * 日志目录（other_logs 表的一行）：没进任何表的合约事件日志，只记在哪、谁发的、什么事件，不存参数。
 *
 * <p>为什么要：以后要用白名单外的某种事件（新的跨链桥、新的诈骗合约）时，靠它查出是哪些交易，
 * 只按交易补拉这些回执，不用把全链回执重拉一遍。参数原文在节点上，随时能补。
 *
 * @param blockNumber 块号
 * @param blockTimeMs 出块时间（毫秒）
 * @param txIndex     交易在块中的序号（交易哈希用 transactions 表按块号和序号查）
 * @param logIndex    在这笔交易日志里的下标（从 0 开始）
 * @param contract    发出事件的合约（Base58；地址不合法时原样）
 * @param topic0      事件签名哈希，小写、不带 0x；匿名事件（没有 topic）为空串
 */
public record OtherLog(long blockNumber, long blockTimeMs, int txIndex, int logIndex, String contract,
                       String topic0) {
}
