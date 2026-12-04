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
 * @param delegate        true = 代理出去，false = 收回
 * @param ownerAddress    出借方（Base58）
 * @param receiverAddress 借用方（Base58）
 * @param resource        ENERGY 或 BANDWIDTH
 * @param balanceSun      对应的质押 TRX 数量，单位 sun
 * @param lock            是否锁定（只有 Stake 2.0 的代理交易有，收回、老式质押、合约代执行时为 false）
 * @param lockPeriod      锁定时长，单位是块；不锁定或收回时为 0
 * @param seq             在这笔交易里的序号：0 = 交易本身；k = 回执里第 k 条内部交易（从 1 数，被回滚的也占号）。
 *                        一个合约一次调用可以代理给好几个地址，靠它区分，进排序键
 * @param viaContract     true = 合约执行时代理的（内部交易，出借方是合约）；false = 用户直接发的交易
 * @param stakeVersion    1 = 老式质押（FreezeBalance / UnfreezeBalance 带接收方，或合约的 freezeFor / unfreezeFor）；
 *                        2 = Stake 2.0（DelegateResource / UnDelegateResource，或合约的 delegateResourceOf 等）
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
        long lockPeriod,
        int seq,
        boolean viaContract,
        int stakeVersion) {

    /** 用户直接发的 Stake 2.0 代理交易（解析版本 3 之前只有这一种）。 */
    public ResourceDelegation(long blockNumber, long blockTimeMs, String txHash, int txIndex, boolean delegate,
                              String ownerAddress, String receiverAddress, String resource, long balanceSun,
                              boolean lock, long lockPeriod) {
        this(blockNumber, blockTimeMs, txHash, txIndex, delegate, ownerAddress, receiverAddress, resource, balanceSun,
                lock, lockPeriod, 0, false, 2);
    }
}
