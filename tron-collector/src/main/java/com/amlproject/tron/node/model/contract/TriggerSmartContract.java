package com.amlproject.tron.node.model.contract;

/**
 * 调用智能合约，例如调用 USDT 合约的 transfer 方法。
 *
 * <p>注意：调用本身只说明「谁调用了哪个合约、传了什么参数」，USDT 实际从谁转给谁、转了多少，
 * 要看回执里的 Transfer 事件日志，因为调用可能失败，也可能一次调用产生多笔转账。
 *
 * @param ownerAddress    调用方
 * @param contractAddress 被调用的智能合约
 * @param data            调用数据（十六进制）：前 4 字节是方法签名，后面是参数
 * @param callValue       随调用一起转给合约的 TRX，单位 sun，通常为 0
 * @param callTokenValue  随调用一起转给合约的 TRC10 数量，通常为 0
 * @param tokenId         callTokenValue 对应的 TRC10 代币 ID，没有时为 0
 */
public record TriggerSmartContract(String ownerAddress, String contractAddress, String data,
                                   long callValue, long callTokenValue, long tokenId) implements Contract {
    @Override
    public String type() {
        return "TriggerSmartContract";
    }
}
