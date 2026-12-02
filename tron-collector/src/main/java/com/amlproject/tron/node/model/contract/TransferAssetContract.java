package com.amlproject.tron.node.model.contract;

/**
 * TRC10 代币转账。TRC10 是 TRON 链自带的代币（不是智能合约），用一个数字 ID 标识，例如 1002000 是 BTT（旧版）。
 *
 * @param ownerAddress 付款人
 * @param toAddress    收款人
 * @param assetId      代币 ID。节点返回的 asset_name 是这个 ID 字符串的十六进制编码，这里已经解码，例如 "1002000"
 * @param amount       金额，链上原始整数（还没按精度换算）
 */
public record TransferAssetContract(String ownerAddress, String toAddress, String assetId, long amount)
        implements Contract {
    @Override
    public String type() {
        return "TransferAssetContract";
    }
}
