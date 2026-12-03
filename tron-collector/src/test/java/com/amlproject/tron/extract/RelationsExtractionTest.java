package com.amlproject.tron.extract;

import com.amlproject.tron.node.BlockWithReceipts;
import com.amlproject.tron.node.HttpJsonParser;
import com.amlproject.tron.node.model.Block;
import com.amlproject.tron.node.model.TransactionInfo;
import com.amlproject.tron.node.model.TransactionInfo.Log;
import com.amlproject.tron.node.model.contract.AccountCreateContract;
import com.amlproject.tron.node.model.contract.DelegateResourceContract;
import com.amlproject.tron.node.model.contract.UnDelegateResourceContract;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

import java.math.BigInteger;
import java.util.List;

import static com.amlproject.tron.extract.BlockExtractorTest.A;
import static com.amlproject.tron.extract.BlockExtractorTest.A_HEX;
import static com.amlproject.tron.extract.BlockExtractorTest.B;
import static com.amlproject.tron.extract.BlockExtractorTest.B_HEX;
import static com.amlproject.tron.extract.BlockExtractorTest.FAKE_TOKEN_HEX;
import static com.amlproject.tron.extract.BlockExtractorTest.USDT_HEX;
import static com.amlproject.tron.extract.BlockExtractorTest.callUsdt;
import static com.amlproject.tron.extract.BlockExtractorTest.receipt;
import static com.amlproject.tron.extract.BlockExtractorTest.topic;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** 阶段 2 新增的解析：4 张关系表的数据、没解析的日志原样保存、会动钱的未解析类型存原始参数。 */
class RelationsExtractionTest {

    static final String ADDED = "42e160154868087d6bfdc0ca23d96a1c1cfa32f1b72ba9ba27b69b98a0d819dc";
    static final String DESTROYED = "61e6e66b0d6339b2980aecc6ccc0039736791f0ccde9ed512e789a7fbdd698c6";
    static final ObjectMapper MAPPER = new ObjectMapper();

    @Test
    void delegationsAndActivationsComeOnlyFromSuccessfulTransactions() {
        BlockExtractorTest.Builder b = new BlockExtractorTest.Builder();
        b.ok(new DelegateResourceContract(A_HEX, B_HEX, "ENERGY", 5_000_000, true, 86_400));
        b.ok(new UnDelegateResourceContract(A_HEX, B_HEX, "BANDWIDTH", 2_000_000));
        b.ok(new AccountCreateContract(A_HEX, B_HEX));
        b.tx("REVERT", new DelegateResourceContract(B_HEX, A_HEX, "ENERGY", 1, false, 0),
                receipt(3, true, List.of(), List.of()));
        BlockExtraction r = b.extract();

        assertEquals(2, r.delegations().size(), "失败的那笔代理不算");
        ResourceDelegation d = r.delegations().get(0);
        assertTrue(d.delegate());
        assertEquals(A, d.ownerAddress());
        assertEquals(B, d.receiverAddress());
        assertEquals("ENERGY", d.resource());
        assertEquals(5_000_000, d.balanceSun());
        assertTrue(d.lock());
        assertEquals(86_400, d.lockPeriod());
        ResourceDelegation u = r.delegations().get(1);
        assertFalse(u.delegate());
        assertEquals("BANDWIDTH", u.resource());
        assertEquals(1, u.txIndex());

        assertEquals(1, r.accountEvents().size());
        AccountEvent e = r.accountEvents().get(0);
        assertEquals(AccountEvent.Kind.CREATE, e.kind());
        assertEquals(B, e.address(), "被激活的是 account_address");
        assertEquals(A, e.actor(), "激活者是发起方");
        assertNull(e.permissionsJson());
    }

    /** 从节点 JSON 一路解析：改权限交易的 owner、active 签名地址，以及原始参数原样保留。 */
    @Test
    void permissionUpdateRecordsWhoNowControlsTheAccount() throws Exception {
        String params = "{\"owner_address\":\"" + A_HEX + "\","
                + "\"owner\":{\"permission_name\":\"owner\",\"threshold\":1,\"keys\":[{\"address\":\"" + B_HEX
                + "\",\"weight\":1}]},"
                + "\"actives\":[{\"type\":\"Active\",\"id\":2,\"permission_name\":\"active\",\"threshold\":2,"
                + "\"operations\":\"7fff1fc0033e0000000000000000000000000000000000000000000000000000\","
                + "\"keys\":[{\"address\":\"" + B_HEX + "\",\"weight\":1},{\"address\":\"" + A_HEX + "\",\"weight\":1}]},"
                + "{\"type\":\"Active\",\"id\":3,\"permission_name\":\"spare\",\"threshold\":1,"
                + "\"keys\":[{\"address\":\"" + B_HEX + "\",\"weight\":1}]}]}";
        BlockExtraction r = extractOne("AccountPermissionUpdateContract", params, "SUCCESS");
        assertEquals(1, r.accountEvents().size());
        AccountEvent e = r.accountEvents().get(0);
        assertEquals(AccountEvent.Kind.PERMISSION_UPDATE, e.kind());
        assertEquals(A, e.address());
        assertEquals(A, e.actor());
        assertEquals(List.of(B), e.ownerKeys(), "owner 已经不是自己：这个账户归 B 控制了");
        assertEquals(List.of(B, A), e.activeKeys(), "所有 active 权限的地址，去重");
        assertEquals(MAPPER.readTree(params), MAPPER.readTree(e.permissionsJson()), "原始参数原样保存");
        assertNull(r.transactions().get(0).rawParams(), "改权限已结构化，不再重复存一份");
    }

    @Test
    void failedPermissionUpdateIsNotAnEvent() {
        String params = "{\"owner_address\":\"" + A_HEX + "\",\"owner\":{\"keys\":[{\"address\":\"" + B_HEX + "\"}]}}";
        assertTrue(extractOne("AccountPermissionUpdateContract", params, "REVERT").accountEvents().isEmpty());
    }

    /** 方案 A：会动钱但还没解析成转账的类型，交易表里原样存参数；别的未解析类型不存（没有 AML 用途）。 */
    @Test
    void rawParamsAreKeptOnlyForTypesThatMoveValue() throws Exception {
        String bancor = "{\"owner_address\":\"" + A_HEX + "\",\"exchange_id\":7,\"token_id\":\"5f\",\"quant\":1000,\"expected\":1}";
        TxSummary s = extractOne("ExchangeTransactionContract", bancor, "SUCCESS").transactions().get(0);
        assertEquals(MAPPER.readTree(bancor), MAPPER.readTree(s.rawParams()));
        assertEquals(A, s.ownerAddress());

        String vote = "{\"owner_address\":\"" + A_HEX + "\",\"votes\":[{\"vote_address\":\"" + B_HEX + "\",\"vote_count\":1}]}";
        assertNull(extractOne("VoteWitnessContract", vote, "SUCCESS").transactions().get(0).rawParams());

        assertTrue(BlockExtractor.UNPARSED_TYPES_THAT_MOVE_VALUE.contains("MarketCancelOrderContract"),
                "撤单会把挂单锁住的资产退回，也算动钱");
    }

    @Test
    void blacklistEventsOnlyFromTheRealUsdtContract() {
        Log real = new Log(USDT_HEX.substring(2), List.of(ADDED, topic(B_HEX)), "");
        Log fake = new Log(FAKE_TOKEN_HEX.substring(2), List.of(ADDED, topic(A_HEX)), "");
        Log destroyed = new Log(USDT_HEX.substring(2), List.of(DESTROYED, topic(A_HEX)), String.format("%064x", 1_910_000_000L));
        BlockExtractorTest.Builder b = new BlockExtractorTest.Builder();
        b.tx("SUCCESS", callUsdt(), receipt(0, false, List.of(real, fake, destroyed), List.of()));
        BlockExtraction r = b.extract();
        assertEquals(2, r.blacklistEvents().size(), "假合约发的同名事件不算");
        BlacklistEvent added = r.blacklistEvents().get(0);
        assertEquals(BlacklistEvent.Kind.ADDED, added.kind());
        assertEquals(B, added.address());
        assertEquals(0, added.logIndex());
        assertEquals(BigInteger.ZERO, added.amountRaw());
        BlacklistEvent d = r.blacklistEvents().get(1);
        assertEquals(BlacklistEvent.Kind.DESTROYED, d.kind());
        assertEquals(A, d.address());
        assertEquals(2, d.logIndex());
        assertEquals(BigInteger.valueOf(1_910_000_000L), d.amountRaw());
        assertTrue(r.unparsedLogs().isEmpty());
        assertTrue(r.transfers().isEmpty(), "销毁黑名单余额不产生 Transfer");
    }

    /** 以太坊版 USDT 的写法（地址不 indexed、放在 data 里）在 TRON 上没见过，遇到就原样存，不猜。 */
    @Test
    void blacklistEventInAnUnexpectedLayoutIsKeptRaw() {
        Log ethStyle = new Log(USDT_HEX.substring(2), List.of(ADDED), topic(B_HEX));
        BlockExtractorTest.Builder b = new BlockExtractorTest.Builder();
        b.tx("SUCCESS", callUsdt(), receipt(0, false, List.of(ethStyle), List.of()));
        BlockExtraction r = b.extract();
        assertTrue(r.blacklistEvents().isEmpty());
        assertEquals(1, r.unparsedLogs().size());
        UnparsedLog u = r.unparsedLogs().get(0);
        assertEquals(UnparsedLog.Reason.BLACKLIST_MALFORMED, u.reason());
        assertEquals(BlockExtractorTest.USDT, u.contract());
        assertEquals(List.of(ADDED), u.topics());
        assertEquals(topic(B_HEX), u.data());
    }

    /** 问题 B：4 个 topic 的 Transfer 以前只计数，现在原样存；格式不对的也存，方便人工看。 */
    @Test
    void fourTopicAndMalformedTransferLogsAreStoredRaw() {
        Log nft = new Log(FAKE_TOKEN_HEX.substring(2), List.of(BlockExtractor.TRANSFER_TOPIC, topic(A_HEX), topic(B_HEX),
                String.format("%064x", 7)), "");
        Log noData = new Log(USDT_HEX.substring(2), List.of(BlockExtractor.TRANSFER_TOPIC, topic(A_HEX), topic(B_HEX)), "");
        BlockExtractorTest.Builder b = new BlockExtractorTest.Builder();
        b.tx("SUCCESS", callUsdt(), receipt(0, false, List.of(nft, noData), List.of()));
        BlockExtraction r = b.extract();
        assertEquals(1, r.stats().nonFungibleTransferLogs());
        assertEquals(1, r.stats().malformedTransferLogs());
        assertEquals(2, r.unparsedLogs().size());
        UnparsedLog n = r.unparsedLogs().get(0);
        assertEquals(UnparsedLog.Reason.TRANSFER_4_TOPICS, n.reason());
        assertEquals(0, n.logIndex());
        assertEquals(nft.topics(), n.topics());
        assertEquals(UnparsedLog.Reason.TRANSFER_MALFORMED, r.unparsedLogs().get(1).reason());
        assertEquals(1, r.unparsedLogs().get(1).logIndex());
    }

    @Test
    void failedTransactionsProduceNoRelationsOrLogs() {
        Log real = new Log(USDT_HEX.substring(2), List.of(ADDED, topic(B_HEX)), "");
        BlockExtractorTest.Builder b = new BlockExtractorTest.Builder();
        b.tx("REVERT", callUsdt(), receipt(0, true, List.of(real), List.of()));
        BlockExtraction r = b.extract();
        assertTrue(r.blacklistEvents().isEmpty());
        assertTrue(r.unparsedLogs().isEmpty());
    }

    /** 拼一个只有一笔交易的块的节点 JSON，走一遍真实的解析流程。 */
    private static BlockExtraction extractOne(String type, String paramsJson, String ret) {
        try {
            String tx = "{\"txID\":\"" + "ab".repeat(32) + "\",\"ret\":[{\"contractRet\":\"" + ret + "\"}],"
                    + "\"raw_data\":{\"contract\":[{\"type\":\"" + type + "\",\"parameter\":{\"value\":" + paramsJson
                    + "}}]}}";
            String block = "{\"blockID\":\"" + "cd".repeat(32) + "\",\"block_header\":{\"raw_data\":{\"number\":"
                    + BlockExtractorTest.BLOCK + ",\"timestamp\":" + BlockExtractorTest.TIME + ",\"parentHash\":\""
                    + "ef".repeat(32) + "\"}},\"transactions\":[" + tx + "]}";
            Block b = HttpJsonParser.parseBlock(MAPPER.readTree(block)).orElseThrow();
            TransactionInfo info = new TransactionInfo("ab".repeat(32), BlockExtractorTest.BLOCK, BlockExtractorTest.TIME,
                    0, !"SUCCESS".equals(ret), null, null, List.of(), List.of());
            return new BlockExtractor().extract(BlockWithReceipts.of(b, List.of(info)));
        } catch (java.io.IOException e) {
            throw new AssertionError(e);
        }
    }
}
