package com.amlproject.tron.node.model.contract;

/**
 * 还没有单独解析的交易类型（投票、改权限、部署合约等）。只保留类型名和发起方，
 * 解析统计里会列出各类型的数量，便于决定下一步补哪些。
 *
 * @param type         交易类型名
 * @param ownerAddress 发起方；节点没返回时为 null
 */
public record OtherContract(String type, String ownerAddress) implements Contract {
}
