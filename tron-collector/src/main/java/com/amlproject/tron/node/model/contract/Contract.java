package com.amlproject.tron.node.model.contract;

/**
 * 一笔交易里的「合约」，也就是这笔交易做的系统操作。
 *
 * <p>TRON 的「合约」有两层意思，别混：
 * <ul>
 *   <li>这里的合约 = 交易类型，由链本身定义，例如 TRX 转账（TransferContract）、调用智能合约（TriggerSmartContract）</li>
 *   <li>智能合约 = 部署在链上的程序，例如 USDT。调用它的交易类型是 TriggerSmartContract</li>
 * </ul>
 *
 * <p>每种类型一个 record，字段名和 java-tron 的 protobuf 定义一致。地址都是 41 开头的十六进制（节点原样返回的格式），
 * 金额都是链上原始整数：TRX 的单位是 sun（1 TRX = 1,000,000 sun）。
 *
 * <p>用 sealed interface 的好处：在 switch 里漏掉某个类型时编译器会报错，新增类型不会被悄悄忽略。
 * 不认识的类型统一落到 {@link OtherContract}，只记类型名，便于统计「还有哪些类型没解析」。
 */
public sealed interface Contract permits TransferContract, TransferAssetContract, TriggerSmartContract,
        CreateSmartContract, DelegateResourceContract, UnDelegateResourceContract, AccountCreateContract,
        FreezeBalanceV2Contract, UnfreezeBalanceV2Contract, FreezeBalanceContract, UnfreezeBalanceContract,
        AccountPermissionUpdateContract, OtherContract {

    /** 交易类型名，如 TransferContract。 */
    String type();

    /** 发起方（签名方）地址，41 开头的十六进制。 */
    String ownerAddress();
}
