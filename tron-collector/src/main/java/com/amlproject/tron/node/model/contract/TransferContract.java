package com.amlproject.tron.node.model.contract;

/**
 * TRX 转账。
 *
 * @param ownerAddress 付款人
 * @param toAddress    收款人
 * @param amount       金额，单位 sun
 */
public record TransferContract(String ownerAddress, String toAddress, long amount) implements Contract {
    @Override
    public String type() {
        return "TransferContract";
    }
}
