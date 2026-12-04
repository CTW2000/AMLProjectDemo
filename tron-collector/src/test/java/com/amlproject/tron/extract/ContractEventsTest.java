package com.amlproject.tron.extract;

import org.junit.jupiter.api.Test;

import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;

/** 代码里写死的 topic0 都按签名重新算一遍：抄错一位，这个事件就永远存不进来，而且不会有任何报错。 */
class ContractEventsTest {

    /** 先确认测试自己的 Keccak 没写错：用早就核对过真实交易的两个签名。 */
    @Test
    void keccakItselfMatchesTheKnownTransferAndApprovalTopics() {
        assertEquals(BlockExtractor.TRANSFER_TOPIC, Keccak256.hex("Transfer(address,address,uint256)"));
        assertEquals(BlockExtractor.APPROVAL_TOPIC, Keccak256.hex("Approval(address,address,uint256)"));
    }

    @Test
    void everyAllowlistedTopic0IsTheKeccakOfItsSignature() {
        assertEquals(ContractEvents.ALLOWLIST.size(), ContractEvents.SIGNATURES.size(), "每个事件都要登记签名");
        for (Map.Entry<String, String> e : ContractEvents.ALLOWLIST.entrySet()) {
            String signature = ContractEvents.SIGNATURES.get(e.getValue());
            assertEquals(e.getKey(), Keccak256.hex(signature), e.getValue());
            assertEquals(e.getValue(), signature.substring(0, signature.indexOf('(')), "事件名和签名对得上");
        }
    }

    /** 白名单不能和已经有专门去处的事件重叠，否则一条日志会被存两次或被抢走。 */
    @Test
    void allowlistDoesNotOverlapEventsThatHaveTheirOwnTable() {
        assertEquals(false, ContractEvents.ALLOWLIST.containsKey(BlockExtractor.TRANSFER_TOPIC));
        assertEquals(false, ContractEvents.ALLOWLIST.containsKey(BlockExtractor.APPROVAL_TOPIC));
        for (String t : BlockExtractor.BLACKLIST_TOPICS.keySet()) {
            assertEquals(false, ContractEvents.ALLOWLIST.containsKey(t), t);
        }
    }
}
