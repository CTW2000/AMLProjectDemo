package com.amlproject.tron.extract;

/**
 * 一次资源代理或收回，对应 resource_delegations 表的一行。只记成功的交易。
 *
 * <p>AML 用途：A 把能量代理给 B，就是 A 在替 B 付手续费。黑产团伙常由同一个地址给大量收款地址代理能量，
 * 这是资金流之外最强的关联线索之一。
 *
 * @param blockNumber     块号
 * @param blockTimeMs     出块时间（毫秒）
 * @param txHash          交易哈希
 * @param txIndex         交易在块中的序号
 * @param delegate        true = 代理出去（DelegateResourceContract），false = 收回（UnDelegateResourceContract）
 * @param ownerAddress    出借方（Base58）
 * @param receiverAddress 借用方（Base58）
 * @param resource        ENERGY 或 BANDWIDTH
 * @param balanceSun      对应的质押 TRX 数量，单位 sun
 * @param lock            是否锁定（只有代理有，收回时为 false）
 * @param lockPeriod      锁定时长，单位是块；不锁定或收回时为 0
 */
public record ResourceDelegation(
        long blockNumber,
        long blockTimeMs,
        String txHash,
        int txIndex,
        boolean delegate,
        String ownerAddress,
        String receiverAddress,
        String resource,
        long balanceSun,
        boolean lock,
        long lockPeriod) {
}
