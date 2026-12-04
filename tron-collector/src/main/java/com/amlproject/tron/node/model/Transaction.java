package com.amlproject.tron.node.model;

import com.amlproject.tron.node.model.contract.Contract;

/**
 * 交易本体：谁发起、做了什么操作。
 *
 * <p>TRON 一笔交易里只有一个「合约」，这里的合约指系统操作类型（如 TransferContract 是 TRX 转账，
 * TriggerSmartContract 是调用智能合约），不是智能合约本身。具体字段见 {@link Contract} 的各个实现。
 *
 * @param txId         交易哈希
 * @param indexInBlock 在块中的序号，从 0 开始
 * @param contractRet  执行结果，如 SUCCESS、REVERT、OUT_OF_ENERGY；节点没返回时为 null
 * @param contract     这笔交易做的操作，已按类型解析好
 * @param memo         交易备注（raw_data.data），节点给的十六进制原文（不带 0x）；没有备注时为 null。
 *                     备注是发起方随手写的任意字节，不一定是合法 UTF-8，所以不在这里解码
 */
public record Transaction(
        String txId,
        int indexInBlock,
        String contractRet,
        Contract contract,
        String memo) {

    /** 没有备注的交易（测试和不关心备注的地方用）。 */
    public Transaction(String txId, int indexInBlock, String contractRet, Contract contract) {
        this(txId, indexInBlock, contractRet, contract, null);
    }

    /** 交易类型名，如 TransferContract、TriggerSmartContract。 */
    public String contractType() {
        return contract.type();
    }
}
