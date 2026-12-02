package com.amlproject.tron.node.model.contract;

/**
 * 解除质押（Stake 2.0）。解除后要等 14 天才能取回 TRX。
 *
 * @param ownerAddress    质押方
 * @param unfreezeBalance 解除的数量，单位 sun
 * @param resource        ENERGY 或 BANDWIDTH
 */
public record UnfreezeBalanceV2Contract(String ownerAddress, long unfreezeBalance, String resource)
        implements Contract {
    @Override
    public String type() {
        return "UnfreezeBalanceV2Contract";
    }
}
