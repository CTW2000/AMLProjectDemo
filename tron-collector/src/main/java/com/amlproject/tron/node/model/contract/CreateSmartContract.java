package com.amlproject.tron.node.model.contract;

/**
 * 部署智能合约。部署时可以顺带给新合约转 TRX 或 TRC10，这也是一次价值转移。
 *
 * <p>新合约的地址不在交易里：节点执行部署时才算出来，写在回执的 contract_address 字段。
 *
 * @param ownerAddress   部署者
 * @param callValue      随部署转给新合约的 TRX，单位 sun（JSON 里在 new_contract.call_value）
 * @param callTokenValue 随部署转给新合约的 TRC10 数量
 * @param tokenId        callTokenValue 对应的 TRC10 代币 ID，没有时为 0
 */
public record CreateSmartContract(String ownerAddress, long callValue, long callTokenValue, long tokenId)
        implements Contract {
    @Override
    public String type() {
        return "CreateSmartContract";
    }
}
