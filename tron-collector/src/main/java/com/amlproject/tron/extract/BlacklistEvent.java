package com.amlproject.tron.extract;

import java.math.BigInteger;

/**
 * USDT 合约发出的一条黑名单事件，对应 usdt_blacklist_events 表的一行。这是 Tether 冻结地址的一手记录。
 *
 * <p>只认真 USDT 合约（{@link KnownTokens#USDT}）发出的事件，别的合约发同名事件不算。
 *
 * @param blockNumber 块号
 * @param blockTimeMs 出块时间（毫秒）
 * @param txHash      交易哈希
 * @param txIndex     交易在块中的序号
 * @param logIndex    事件在回执日志里的序号
 * @param kind        加入黑名单 / 移出黑名单 / 销毁黑名单地址的余额
 * @param address     被操作的地址（Base58）
 * @param amountRaw   DESTROYED 时被销毁的 USDT（原始整数，除以 10^6 是 USDT）；其余为 0。
 *                    销毁不发 Transfer 事件，所以用转账表推算余额时要减去这一项
 */
public record BlacklistEvent(
        long blockNumber,
        long blockTimeMs,
        String txHash,
        int txIndex,
        int logIndex,
        Kind kind,
        String address,
        BigInteger amountRaw) {

    public enum Kind {
        ADDED("added"),
        REMOVED("removed"),
        DESTROYED("destroyed");

        private final String dbName;

        Kind(String dbName) {
            this.dbName = dbName;
        }

        public String dbName() {
            return dbName;
        }
    }
}
