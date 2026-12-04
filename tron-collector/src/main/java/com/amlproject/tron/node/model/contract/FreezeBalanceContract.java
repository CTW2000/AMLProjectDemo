package com.amlproject.tron.node.model.contract;

/**
 * 老式质押（Stake 1.0，2023 年 Stake 2.0 上线前的写法）。带 receiver_address 时是把质押换来的能量或带宽<b>代理给别人</b>，
 * 和 Stake 2.0 的 {@link DelegateResourceContract} 一个意思；不带就是给自己质押。
 *
 * @param ownerAddress    质押方（代理时是出借方）
 * @param frozenBalance   质押数量，单位 sun
 * @param frozenDuration  锁定天数（主网固定 3 天）
 * @param resource        ENERGY 或 BANDWIDTH（BANDWIDTH 是枚举第 0 个值，节点的 JSON 里不出现这个字段）
 * @param receiverAddress 借用方；给自己质押时为 null
 */
public record FreezeBalanceContract(String ownerAddress, long frozenBalance, long frozenDuration, String resource,
                                    String receiverAddress) implements Contract {
    @Override
    public String type() {
        return "FreezeBalanceContract";
    }
}
