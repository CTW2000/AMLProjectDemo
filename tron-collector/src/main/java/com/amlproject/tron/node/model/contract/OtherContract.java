package com.amlproject.tron.node.model.contract;

/**
 * 还没有单独解析的交易类型（投票、领奖励等）。只保留类型名、发起方和原始参数，
 * 解析统计里会列出各类型的数量，便于决定下一步补哪些。
 *
 * @param type         交易类型名
 * @param ownerAddress 发起方；节点没返回时为 null
 * @param rawParameter 节点返回的原始参数（JSON 文本）；没有时为 null。只有会动钱的几种类型会入库，
 *                     见 BlockExtractor.UNPARSED_TYPES_THAT_MOVE_VALUE
 */
public record OtherContract(String type, String ownerAddress, String rawParameter) implements Contract {

    /** 不关心原始参数时用（测试里常用）。 */
    public OtherContract(String type, String ownerAddress) {
        this(type, ownerAddress, null);
    }
}
