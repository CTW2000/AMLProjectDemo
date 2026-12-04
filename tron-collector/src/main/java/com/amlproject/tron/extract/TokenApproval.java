package com.amlproject.tron.extract;

import java.math.BigInteger;

/**
 * 一条 TRC20 授权事件 Approval(owner, spender, value)，对应 token_approvals 表的一行。
 *
 * <p>AML 用途：授权盗币。受害人先被骗去授权（approve）给盗币者的地址，之后盗币者用 transferFrom 把钱转走；
 * 转走的那笔 Transfer 里 from 是受害人，看不出是谁动的手，授权记录才说明「谁有权动这笔钱」。
 * 所有合约发出的 Approval 都存（假币也存），金额为 0 的是撤销授权，也存。
 *
 * @param blockNumber 块号
 * @param blockTimeMs 出块时间（毫秒）
 * @param txHash      交易哈希
 * @param txIndex     交易在块中的序号
 * @param logIndex    事件在回执日志里的序号
 * @param token       发出事件的合约（Base58），和 transfers.token 一样：假 USDT 发的授权不会算到真 USDT 头上
 * @param owner       授权人（Base58）
 * @param spender     被授权人（Base58）
 * @param amountRaw   授权额度，链上原始整数；0 = 撤销；2^256-1 是常见的「无限授权」
 */
public record TokenApproval(
        long blockNumber,
        long blockTimeMs,
        String txHash,
        int txIndex,
        int logIndex,
        String token,
        String owner,
        String spender,
        BigInteger amountRaw) {
}
