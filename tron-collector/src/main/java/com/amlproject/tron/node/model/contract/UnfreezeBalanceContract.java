package com.amlproject.tron.node.model.contract;

/**
 * 老式解除质押（Stake 1.0）。带 receiver_address 时是收回代理给别人的资源。
 * <b>收回多少不在交易里</b>，只在回执的 unfreeze_amount 里（一次收回这一对地址之间这种资源的全部质押）。
 *
 * @param ownerAddress    质押方（代理时是出借方）
 * @param resource        ENERGY 或 BANDWIDTH
 * @param receiverAddress 借用方；解除给自己的质押时为 null
 */
public record UnfreezeBalanceContract(String ownerAddress, String resource, String receiverAddress)
        implements Contract {
    @Override
    public String type() {
        return "UnfreezeBalanceContract";
    }
}
