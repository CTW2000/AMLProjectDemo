package com.amlproject.tron.extract;

import java.util.Map;

/**
 * 要原样保存的合约事件白名单：topic0（事件签名的 Keccak-256）→ 事件名。
 *
 * <p>白名单写在代码里、不放配置文件：改了白名单，同一个块解析出来的结果就变了，必须同时把
 * {@link BlockExtractor#VERSION} 加 1，之后按版本号找出要重写的块。放在配置文件里就做不到「版本号相同 = 解析规则相同」。
 *
 * <p>每个 topic0 都由测试按签名重新算一遍（ContractEventsTest），并用链上真实交易核对过
 * （src/test/resources/fixtures/real/log-samples-2026-12-04.json，RealLogSamplesTest）。
 * 只按 topic0 筛、不限合约：同一种事件可能由很多合约发出，读的一方按 contract 过滤。
 */
public final class ContractEvents {

    private ContractEvents() {
    }

    /** topic0 → 事件名。 */
    public static final Map<String, String> ALLOWLIST = Map.of(
            // LayerZero V2 端点：每次跨链发消息一条，encodedPayload 里有目标链和收款方
            "1ab700d4ced0c005b164c0f789fd09fcbb0156d4c2041b8a3bfbcd961cd1567f", "PacketSent",
            // LayerZero OFT（USDT0 等跨链代币，每个代币一个合约）：目标链编号 dstEid、发送方、金额
            "85496b760a4b7f8d66384b9df21b381f5d1b1e79f229a47aaf4c232edc2fe59a", "OFTSent",
            // JustLend 能量租赁：谁（renter）替谁（receiver）租了多少能量或带宽。租和还各发两条内容重叠的事件，
            // resourceType 在 RentResource、ReturnResource 里放 data，在 ResourceRented、ResourceReturned 里放 topic3
            "cbf7e7bd355ef86ba2c3d4f8c101abbec40074070c31fcb142bd713cd5409158", "RentResource",
            "5a151e2359078593061df1c289b9edde3615dc488c6e7bb095698f3effff0897", "ResourceRented",
            "f7e21d5bf17851f93ab7bda7e390841620f59dfbe9d86add32824f33bd40d3f5", "ReturnResource",
            "f2def54ec5eba61fd8f18d019c7beaf6a47df317fb798b3263ad69ec227c9261", "ResourceReturned",
            // USDC（Circle FiatToken）等稳定币的冻结和解冻，只有 topics、没有 data
            "ffa4e6181777692565cf28528fc88fd1516ea86b56da075235fa575af6a4b855", "Blacklisted",
            "117e3210bb9aa7d9baff172026820255c6f6c30ba8999d1c2fd88e2848137c4e", "UnBlacklisted");

    /** 事件名 → 规范签名，测试用它重新算 topic0。 */
    static final Map<String, String> SIGNATURES = Map.of(
            "PacketSent", "PacketSent(bytes,bytes,address)",
            "OFTSent", "OFTSent(bytes32,uint32,address,uint256,uint256)",
            "RentResource", "RentResource(address,address,uint256,uint256,uint256,uint256,uint256,uint256)",
            "ResourceRented", "ResourceRented(address,address,uint256,uint256)",
            "ReturnResource", "ReturnResource(address,address,uint256,uint256,uint256,uint256,uint256,uint256,uint256)",
            "ResourceReturned", "ResourceReturned(address,address,uint256,uint256)",
            "Blacklisted", "Blacklisted(address)",
            "UnBlacklisted", "UnBlacklisted(address)");
}
