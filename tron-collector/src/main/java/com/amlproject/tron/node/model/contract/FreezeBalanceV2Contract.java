package com.amlproject.tron.node.model.contract;

/**
 * 质押 TRX 换取能量或带宽（Stake 2.0）。TRX 没有转给别人，只是被锁定。
 *
 * @param ownerAddress  质押方
 * @param frozenBalance 质押数量，单位 sun
 * @param resource      ENERGY 或 BANDWIDTH
 */
public record FreezeBalanceV2Contract(String ownerAddress, long frozenBalance, String resource) implements Contract {
    @Override
    public String type() {
        return "FreezeBalanceV2Contract";
    }
}
