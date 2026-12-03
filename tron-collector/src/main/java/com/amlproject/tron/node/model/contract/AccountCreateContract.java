package com.amlproject.tron.node.model.contract;

/**
 * 激活一个新地址。TRON 的新地址要先被激活才能用，激活者是追踪资金来源的重要线索。
 * （向新地址转 TRX 或 TRC10 也会顺带激活它，那种情况不会出现这个类型。）
 *
 * @param ownerAddress   激活者
 * @param accountAddress 被激活的新地址
 */
public record AccountCreateContract(String ownerAddress, String accountAddress) implements Contract {
    @Override
    public String type() {
        return "AccountCreateContract";
    }
}
