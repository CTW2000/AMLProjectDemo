package com.amlproject.tron.extract;

import java.math.BigInteger;

/**
 * 一次成功的价值转移，对应方案附录 D 的 transfers 表的一行。
 *
 * <p>(blockNumber, txIndex, type, logIndex) 唯一确定一行，这也是 transfers 表的排序键：
 * 同一个块重复写入时，ClickHouse 的 ReplacingMergeTree 会按它去重。
 *
 * @param blockNumber 块号
 * @param blockTimeMs 出块时间（毫秒）
 * @param txHash      交易哈希
 * @param txIndex     交易在块中的序号
 * @param logIndex    同一笔交易里的第几条：TRX/TRC10 主转账为 -1；TRC20 为事件日志在回执里的序号；
 *                    内部交易为该交易里全部内部交易金额的流水号（被回滚的、金额为 0 的也占号，见 BlockExtractor）
 * @param type        转账类型
 * @param token       币种：TRX 为 "TRX"；TRC10 为代币 ID（如 "1002000"）；TRC20 为合约地址（Base58）
 * @param fromAddress 付款方（Base58）
 * @param toAddress   收款方（Base58）
 * @param amountRaw   链上原始整数，还没按精度换算。TRX 的单位是 sun；USDT 要除以 10^6
 */
public record Transfer(
        long blockNumber,
        long blockTimeMs,
        String txHash,
        int txIndex,
        int logIndex,
        TransferType type,
        String token,
        String fromAddress,
        String toAddress,
        BigInteger amountRaw) {

    /** TRX 的 token 字段取值。 */
    public static final String TRX = "TRX";
}
