package com.amlproject.tron.node.model.contract;

/**
 * 收回之前代理出去的能量或带宽。
 *
 * @param ownerAddress    出借方
 * @param receiverAddress 借用方
 * @param resource        ENERGY 或 BANDWIDTH
 * @param balance         收回的质押 TRX 数量，单位 sun
 */
public record UnDelegateResourceContract(String ownerAddress, String receiverAddress, String resource,
                                         long balance) implements Contract {
    @Override
    public String type() {
        return "UnDelegateResourceContract";
    }
}
