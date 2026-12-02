package com.amlproject.tron.node.model;

import com.fasterxml.jackson.databind.JsonNode;

/**
 * 交易本体：谁发起、做了什么操作。
 *
 * <p>TRON 一笔交易里只有一个「合约」，这里的合约指系统操作类型（如 TransferContract 是 TRX 转账，
 * TriggerSmartContract 是调用智能合约），不是智能合约本身。
 *
 * @param txId          交易哈希
 * @param indexInBlock  在块中的序号，从 0 开始
 * @param contractType  合约类型名，如 TransferContract、TriggerSmartContract
 * @param contractRet   执行结果，如 SUCCESS、REVERT、OUT_OF_ENERGY；节点没返回时为 null
 * @param parameter     合约参数（protobuf 的 JSON 形式，地址是 41 开头的十六进制）。
 *                      不同合约类型字段不同，阶段 1 的解析器按类型读取。
 */
public record Transaction(
        String txId,
        int indexInBlock,
        String contractType,
        String contractRet,
        JsonNode parameter) {
}
