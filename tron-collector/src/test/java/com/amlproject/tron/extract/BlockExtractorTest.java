package com.amlproject.tron.extract;

import com.amlproject.tron.address.TronAddress;
import com.amlproject.tron.node.BlockWithReceipts;
import com.amlproject.tron.node.HistoryCoverage;
import com.amlproject.tron.node.model.Block;
import com.amlproject.tron.node.model.Transaction;
import com.amlproject.tron.node.model.TransactionInfo;
import com.amlproject.tron.node.model.TransactionInfo.CallValue;
import com.amlproject.tron.node.model.TransactionInfo.InternalTransaction;
import com.amlproject.tron.node.model.TransactionInfo.Log;
import com.amlproject.tron.node.model.contract.Contract;
import com.amlproject.tron.node.model.contract.CreateSmartContract;
import com.amlproject.tron.node.model.contract.DelegateResourceContract;
import com.amlproject.tron.node.model.contract.OtherContract;
import com.amlproject.tron.node.model.contract.TransferAssetContract;
import com.amlproject.tron.node.model.contract.TransferContract;
import com.amlproject.tron.node.model.contract.TriggerSmartContract;
import org.junit.jupiter.api.Test;

import java.math.BigInteger;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** 用手写的块测试解析规则：每条规则至少一个用例。真实链上数据的核对见 RealFixturesTest。 */
class BlockExtractorTest {

    static final long BLOCK = 88_000_000L;
    static final long TIME = 1_764_655_200_000L;
    static final String A_HEX = "41f44c6939d38b42e0ecee6c2ae0aef4468167a771";
    static final String A = "TYEwQzpP3pL756LJMw99ohEmV4ATDBy3j2";
    static final String B_HEX = "4160076f9fa39ed01a0ead2b129835558de4cdc7cc";
    static final String B = TronAddress.hexToBase58(B_HEX);
    static final String USDT_HEX = "41a614f803b6fd780986a42c78ec9c7f77e6ded13c";
    static final String USDT = "TR7NHqjeKQxGTCi8q8ZY4pL8otSzgjLj6t";
    static final String FAKE_TOKEN_HEX = "41421d91e024677c40d123e906996dc2fd5abddd64";

    /** 逐笔拼一个块：每笔交易配一条回执。 */
    static final class Builder {
        final List<Transaction> txs = new ArrayList<>();
        final List<TransactionInfo> infos = new ArrayList<>();

        Builder tx(String ret, Contract c, TransactionInfo info) {
            txs.add(new Transaction(info.txId(), txs.size(), ret, c));
            infos.add(info);
            return this;
        }

        Builder ok(Contract c) {
            return tx("SUCCESS", c, receipt(txs.size(), false, List.of(), List.of()));
        }

        BlockExtraction extract() {
            return extract(HistoryCoverage.FULL);
        }

        BlockExtraction extract(HistoryCoverage coverage) {
            Block b = new Block(BLOCK, "hash", "parent", TIME, null, txs);
            return new BlockExtractor(coverage).extract(BlockWithReceipts.of(b, infos));
        }
    }

    static TransactionInfo receipt(int i, boolean failed, List<Log> logs, List<InternalTransaction> internals) {
        return new TransactionInfo("tx" + i, BLOCK, TIME, 0, failed, null, null, logs, internals);
    }

    static String topic(String hex41) {
        return "000000000000000000000000" + hex41.substring(2);
    }

    static Log transferLog(String tokenHex41, String fromHex41, String toHex41, long amount) {
        return new Log(tokenHex41.substring(2),
                List.of(BlockExtractor.TRANSFER_TOPIC, topic(fromHex41), topic(toHex41)),
                String.format("%064x", amount));
    }

    static TriggerSmartContract callUsdt() {
        return new TriggerSmartContract(A_HEX, USDT_HEX, "a9059cbb", 0, 0, 0);
    }

    /** 一条内部交易。note 用节点解码后的文字，如 call。 */
    static InternalTransaction internal(String note, String from, String to, long trx) {
        return new InternalTransaction("i", from, to, List.of(new CallValue(trx, null)), note, false);
    }

    /** 一笔合约调用，回执里带这些内部交易。 */
    static BlockExtraction callWithInternals(InternalTransaction... internals) {
        Builder b = new Builder();
        b.tx("SUCCESS", callUsdt(), receipt(0, false, List.of(), List.of(internals)));
        return b.extract();
    }

    @Test
    void trxTransfer() {
        BlockExtraction r = new Builder().ok(new TransferContract(A_HEX, B_HEX, 1_500_000)).extract();
        assertEquals(1, r.transfers().size());
        Transfer t = r.transfers().get(0);
        assertEquals(TransferType.TRX, t.type());
        assertEquals("TRX", t.token());
        assertEquals(A, t.fromAddress());
        assertEquals(B, t.toAddress());
        assertEquals(BigInteger.valueOf(1_500_000), t.amountRaw());
        assertEquals(-1, t.logIndex());
        assertEquals(BLOCK, t.blockNumber());
        assertEquals(TIME, t.blockTimeMs());
        assertEquals("tx0", t.txHash());
    }

    @Test
    void trc10Transfer() {
        Transfer t = new Builder().ok(new TransferAssetContract(A_HEX, B_HEX, "1002000", 77))
                .extract().transfers().get(0);
        assertEquals(TransferType.TRC10, t.type());
        assertEquals("1002000", t.token());
        assertEquals(BigInteger.valueOf(77), t.amountRaw());
    }

    @Test
    void usdtTransferComesFromTheReceiptLog() {
        Builder b = new Builder();
        b.tx("SUCCESS", callUsdt(), receipt(0, false, List.of(transferLog(USDT_HEX, A_HEX, B_HEX, 100_000_000)),
                List.of()));
        BlockExtraction r = b.extract();
        assertEquals(1, r.transfers().size(), "调用本身不产生转账，转账来自事件日志");
        Transfer t = r.transfers().get(0);
        assertEquals(TransferType.TRC20, t.type());
        assertEquals(USDT, t.token());
        assertEquals(A, t.fromAddress());
        assertEquals(B, t.toAddress());
        assertEquals(BigInteger.valueOf(100_000_000), t.amountRaw());
        assertEquals(0, t.logIndex());
    }

    @Test
    void fakeUsdtIsIdentifiedByTheEmittingContract() {
        Builder b = new Builder();
        b.tx("SUCCESS", callUsdt(), receipt(0, false, List.of(transferLog(FAKE_TOKEN_HEX, A_HEX, B_HEX, 1)), List.of()));
        Transfer t = b.extract().transfers().get(0);
        assertEquals(TronAddress.hexToBase58(FAKE_TOKEN_HEX), t.token(), "代币 = 发出事件的合约，而不是被调用的合约");
    }

    @Test
    void zeroAmountTrc20IsKeptForAddressPoisoningDetection() {
        Builder b = new Builder();
        b.tx("SUCCESS", callUsdt(), receipt(0, false, List.of(transferLog(USDT_HEX, A_HEX, B_HEX, 0)), List.of()));
        Transfer t = b.extract().transfers().get(0);
        assertEquals(BigInteger.ZERO, t.amountRaw());
    }

    @Test
    void failedTransactionsProduceNoTransfersButKeepASummary() {
        Builder b = new Builder();
        b.tx("REVERT", callUsdt(), receipt(0, true, List.of(), List.of()));
        b.tx("SUCCESS", new TransferContract(A_HEX, B_HEX, 5), receipt(1, true, List.of(), List.of()));
        BlockExtraction r = b.extract();
        assertTrue(r.transfers().isEmpty());
        assertEquals(2, r.stats().failedTransactions());
        assertFalse(r.transactions().get(0).success());
        assertEquals("REVERT", r.transactions().get(0).contractRet());
        assertFalse(r.transactions().get(1).success(), "回执说 FAILED 就算失败，哪怕 contractRet 是 SUCCESS");
    }

    @Test
    void missingContractRetOnSystemContractCountsAsSuccess() {
        Builder b = new Builder();
        b.tx(null, new TransferContract(A_HEX, B_HEX, 5), receipt(0, false, List.of(), List.of()));
        assertEquals(1, b.extract().transfers().size());
    }

    @Test
    void defaultContractRetInOldBlocksCountsAsSuccess() {
        Builder b = new Builder();
        b.tx("DEFAULT", new TransferContract(A_HEX, B_HEX, 5), receipt(0, false, List.of(), List.of()));
        BlockExtraction r = b.extract();
        assertEquals(1, r.transfers().size());
        assertTrue(r.transactions().get(0).success());
    }

    @Test
    void negativeAmountFailsTheBlock() {
        // 创世块里有 Long.MIN_VALUE 这样的初始分配，不能当成一笔转账写进去
        Builder b = new Builder().ok(new TransferContract(A_HEX, B_HEX, Long.MIN_VALUE));
        IllegalStateException e = assertThrows(IllegalStateException.class, b::extract);
        assertTrue(e.getMessage().contains("负数"), e.getMessage());
    }

    @Test
    void trc10NameFromBeforeTheProposalIsNotStoredAsAnId() {
        Builder b = new Builder().ok(new TransferAssetContract(A_HEX, B_HEX, "BitTorrent", 5));
        IllegalStateException e = assertThrows(IllegalStateException.class, b::extract);
        assertTrue(e.getMessage().contains("代币名"), e.getMessage());
    }

    @Test
    void callValueIsATrxTransferToTheContract() {
        BlockExtraction r = new Builder()
                .ok(new TriggerSmartContract(A_HEX, USDT_HEX, "", 3_000_000, 40, 1002000)).extract();
        assertEquals(2, r.transfers().size());
        Transfer trx = r.transfers().get(0);
        assertEquals(TransferType.TRX, trx.type());
        assertEquals(USDT, trx.toAddress());
        assertEquals(BigInteger.valueOf(3_000_000), trx.amountRaw());
        Transfer trc10 = r.transfers().get(1);
        assertEquals(TransferType.TRC10, trc10.type());
        assertEquals("1002000", trc10.token());
        assertEquals(BigInteger.valueOf(40), trc10.amountRaw());
    }

    @Test
    void callTokenValueWithoutTokenIdFailsTheBlock() {
        Builder b = new Builder().ok(new TriggerSmartContract(A_HEX, USDT_HEX, "", 0, 40, 0));
        IllegalStateException e = assertThrows(IllegalStateException.class, b::extract);
        assertTrue(e.getMessage().contains("代币 ID"), e.getMessage());
    }

    @Test
    void deployingAContractWithCallValueSendsTrxToTheNewContract() {
        // 部署交易本身不知道新合约的地址，地址在回执的 contract_address 里
        TransactionInfo info = new TransactionInfo("tx0", BLOCK, TIME, 0, false, null, B_HEX, List.of(), List.of());
        Builder b = new Builder();
        b.tx("SUCCESS", new CreateSmartContract(A_HEX, 7_000_000, 0, 0), info);
        BlockExtraction r = b.extract();
        assertEquals(1, r.transfers().size());
        Transfer t = r.transfers().get(0);
        assertEquals(TransferType.TRX, t.type());
        assertEquals(A, t.fromAddress());
        assertEquals(B, t.toAddress());
        assertEquals(BigInteger.valueOf(7_000_000), t.amountRaw());
        assertEquals("CreateSmartContract", r.transactions().get(0).contractType());
        assertEquals(B, r.transactions().get(0).targetAddress(), "部署交易的对象是新合约");
    }

    @Test
    void deployingWithoutCallValueIsNotATransfer() {
        TransactionInfo info = new TransactionInfo("tx0", BLOCK, TIME, 0, false, null, B_HEX, List.of(), List.of());
        Builder b = new Builder();
        b.tx("SUCCESS", new CreateSmartContract(A_HEX, 0, 0, 0), info);
        assertTrue(b.extract().transfers().isEmpty());
    }

    @Test
    void internalTransactionsSkipRejectedAndZeroValues() {
        List<InternalTransaction> internals = List.of(
                new InternalTransaction("i1", USDT_HEX, B_HEX, List.of(new CallValue(2_000_000, null)), "call", false),
                new InternalTransaction("i2", USDT_HEX, B_HEX, List.of(new CallValue(9, null)), "call", true),
                new InternalTransaction("i3", USDT_HEX, A_HEX, List.of(new CallValue(0, null)), "call", false),
                new InternalTransaction("i4", USDT_HEX, A_HEX,
                        List.of(new CallValue(5, null), new CallValue(6, "1002000")), "call", false));
        Builder b = new Builder();
        b.tx("SUCCESS", callUsdt(), receipt(0, false, List.of(), internals));
        List<Transfer> ts = b.extract().transfers();
        assertEquals(3, ts.size(), "被回滚的和金额为 0 的不算");
        assertEquals(List.of(0, 3, 4), ts.stream().map(Transfer::logIndex).toList(),
                "编号 = 这笔交易里全部内部交易金额（含被回滚的、金额为 0 的）的流水号，跳过的条目照样占号，"
                        + "以后过滤规则变了，编号也不变");
        assertTrue(ts.stream().allMatch(t -> t.type() == TransferType.INTERNAL));
        assertEquals(USDT, ts.get(0).fromAddress());
        assertEquals(B, ts.get(0).toAddress());
        assertEquals("TRX", ts.get(1).token());
        assertEquals("1002000", ts.get(2).token());
    }

    @Test
    void createAndSuicideInternalTransactionsAreTransfers() {
        BlockExtraction r = callWithInternals(internal("create", USDT_HEX, B_HEX, 3),
                internal("suicide", USDT_HEX, A_HEX, 4),
                internal("withdrawExpireUnfreezeWhileSuiciding", USDT_HEX, A_HEX, 5));
        assertEquals(List.of(3L, 4L, 5L), r.transfers().stream().map(t -> t.amountRaw().longValueExact()).toList());
    }

    @Test
    void stakingAndDelegationInsideContractsAreCountedNotTransferred() {
        // 合约里质押 1000 TRX、代理能量：金额是质押或代理的数量，钱没有离开合约
        BlockExtraction r = callWithInternals(internal("freezeBalanceV2ForEnergy", USDT_HEX, USDT_HEX, 1_000_000_000),
                internal("delegateResourceOfEnergy", USDT_HEX, B_HEX, 500_000_000),
                internal("delegateResourceOfEnergy", USDT_HEX, A_HEX, 500_000_000),
                internal("call", USDT_HEX, B_HEX, 1));
        assertEquals(1, r.transfers().size(), "只有 call 那条是转账");
        assertEquals(Map.of("delegateResourceOfEnergy", 2, "freezeBalanceV2ForEnergy", 1),
                r.stats().nonTransferInternalTx());
    }

    @Test
    void unknownInternalNoteWithValueFailsTheBlock() {
        IllegalStateException e = assertThrows(IllegalStateException.class,
                () -> callWithInternals(internal("somethingNew", USDT_HEX, B_HEX, 5)));
        assertTrue(e.getMessage().contains("somethingNew"), e.getMessage());
        assertTrue(callWithInternals(internal("somethingNew", USDT_HEX, B_HEX, 0)).transfers().isEmpty(),
                "不认识但没动钱的，跳过就行");
    }

    @Test
    void blocksBeforeTheSourceRecordedInternalTransactionsAreFlagged() {
        Builder b = new Builder().ok(new TransferContract(A_HEX, B_HEX, 1));
        assertTrue(b.extract().internalTxRecorded());
        assertTrue(b.extract(new HistoryCoverage(0, BLOCK)).internalTxRecorded(), "边界那个块本身有");
        assertFalse(b.extract(new HistoryCoverage(0, BLOCK + 1)).internalTxRecorded());
    }

    @Test
    void nftAndMalformedTransferLogsAreCountedNotGuessed() {
        Log nft = new Log(USDT_HEX.substring(2), List.of(BlockExtractor.TRANSFER_TOPIC, topic(A_HEX), topic(B_HEX),
                String.format("%064x", 7)), "");
        Log noData = new Log(USDT_HEX.substring(2), List.of(BlockExtractor.TRANSFER_TOPIC, topic(A_HEX), topic(B_HEX)), "");
        Log notAnAddress = new Log(USDT_HEX.substring(2), List.of(BlockExtractor.TRANSFER_TOPIC,
                "ff" + topic(A_HEX).substring(2), topic(B_HEX)), String.format("%064x", 1));
        Log otherEvent = new Log(USDT_HEX.substring(2), List.of("8c5be1e5ebec7d5bd14f71427d1e84f3dd0314c0f7b2291e5b200ac8c7c3b925",
                topic(A_HEX), topic(B_HEX)), String.format("%064x", 1));
        Builder b = new Builder();
        b.tx("SUCCESS", callUsdt(), receipt(0, false, List.of(nft, noData, notAnAddress, otherEvent), List.of()));
        BlockExtraction r = b.extract();
        assertTrue(r.transfers().isEmpty());
        assertEquals(1, r.stats().nonFungibleTransferLogs());
        assertEquals(2, r.stats().malformedTransferLogs());
    }

    @Test
    void unindexedTransferEventIsDecodedFromData() {
        String data = topic(A_HEX) + topic(B_HEX) + String.format("%064x", 42);
        Log log = new Log(USDT_HEX.substring(2), List.of(BlockExtractor.TRANSFER_TOPIC), data);
        Builder b = new Builder();
        b.tx("SUCCESS", callUsdt(), receipt(0, false, List.of(log), List.of()));
        Transfer t = b.extract().transfers().get(0);
        assertEquals(A, t.fromAddress());
        assertEquals(B, t.toAddress());
        assertEquals(BigInteger.valueOf(42), t.amountRaw());
    }

    @Test
    void summaryCarriesTargetFeeAndResources() {
        TransactionInfo info = new TransactionInfo("tx0", BLOCK, TIME, 13_844_850, false, "SUCCESS", USDT_HEX,
                List.of(), List.of(), new TransactionInfo.Resources(64_285, 13_499_850, 0, 345_000));
        Builder b = new Builder();
        b.tx("SUCCESS", callUsdt(), info);
        b.ok(new DelegateResourceContract(A_HEX, B_HEX, "ENERGY", 1, false, 0));
        b.ok(new OtherContract("VoteWitnessContract", A_HEX));
        BlockExtraction r = b.extract();
        TxSummary s = r.transactions().get(0);
        assertEquals("TriggerSmartContract", s.contractType());
        assertEquals(A, s.ownerAddress());
        assertEquals(USDT, s.targetAddress());
        assertEquals(13_844_850L, s.feeSun());
        assertEquals(64_285L, s.energyUsageTotal());
        assertEquals(13_499_850L, s.energyFeeSun());
        assertEquals(345_000L, s.netFeeSun());
        assertEquals(B, r.transactions().get(1).targetAddress(), "资源代理的对象是接收方");
        assertNull(r.transactions().get(2).targetAddress());
        assertEquals(1, r.stats().unparsedContractTypes().get("VoteWitnessContract"));
    }

    @Test
    void transfersAreOrderedByTransactionThenTypeThenLogIndex() {
        Builder b = new Builder();
        b.tx("SUCCESS", new TriggerSmartContract(A_HEX, USDT_HEX, "", 1, 0, 0), receipt(0, false,
                List.of(transferLog(USDT_HEX, A_HEX, B_HEX, 3), transferLog(USDT_HEX, B_HEX, A_HEX, 4)),
                List.of(internal("call", USDT_HEX, B_HEX, 9))));
        b.ok(new TransferContract(A_HEX, B_HEX, 1));
        BlockExtraction r = b.extract();
        assertEquals(List.of("0:TRX:-1", "0:TRC20:0", "0:TRC20:1", "0:INTERNAL:0", "1:TRX:-1"),
                r.transfers().stream().map(t -> t.txIndex() + ":" + t.type() + ":" + t.logIndex()).toList());
        assertEquals(2, r.stats().transfersByType().get(TransferType.TRX));
        assertEquals(2, r.stats().transfersByType().get(TransferType.TRC20));
        assertEquals(1, r.stats().transfersByType().get(TransferType.INTERNAL));
        assertEquals(0, r.stats().transfersByType().get(TransferType.TRC10));
    }

    @Test
    void contradictoryDataFailsTheWholeBlockInsteadOfWritingHalfARow() {
        Builder b = new Builder();
        b.ok(new TransferContract(A_HEX, null, 1));
        IllegalStateException e = assertThrows(IllegalStateException.class, b::extract);
        assertTrue(e.getMessage().contains("收款人"), e.getMessage());
    }

    @Test
    void aSelfDestructCarryingManyTrc10KindsIsParsedNotFailed() {
        // 合约自毁时，节点把它持有的每种 TRC10 都列进同一条 suicide 内部交易。以前编号用「下标 × 10 + 金额序号」，
        // 超过 10 个金额就整块失败：任何人花几十 TRX 造一个这样的合约，就能让采集卡在这一块
        List<CallValue> values = new java.util.ArrayList<>();
        values.add(new CallValue(1_000, null));
        for (int k = 0; k < 11; k++) {
            values.add(new CallValue(100 + k, String.valueOf(1_000_001 + k)));
        }
        List<InternalTransaction> internals = List.of(
                new InternalTransaction("i0", USDT_HEX, B_HEX, List.of(new CallValue(7, null)), "call", false),
                new InternalTransaction("i1", USDT_HEX, A_HEX, values, "suicide", false),
                new InternalTransaction("i2", USDT_HEX, B_HEX, List.of(new CallValue(8, null)), "call", false));
        Builder b = new Builder();
        b.tx("SUCCESS", callUsdt(), receipt(0, false, List.of(), internals));
        List<Transfer> ts = b.extract().transfers();
        assertEquals(14, ts.size(), "1 + 1 条 TRX + 11 种 TRC10 + 1，一条都不能少");
        assertEquals(14, ts.stream().map(Transfer::logIndex).distinct().count(), "编号不能重复，否则写库去重时会吞掉转账");
        assertEquals(13, ts.get(ts.size() - 1).logIndex(), "自毁之后那条内部交易接着编号");
    }

    // ===================== 解析版本 2：授权、白名单事件、备注 =====================

    static Log approvalLog(String tokenHex41, String ownerHex41, String spenderHex41, String valueHex64) {
        return new Log(tokenHex41.substring(2),
                List.of(BlockExtractor.APPROVAL_TOPIC, topic(ownerHex41), topic(spenderHex41)), valueHex64);
    }

    static BlockExtraction withLogs(Log... logs) {
        return new Builder().tx("SUCCESS", callUsdt(), receipt(0, false, List.of(logs), List.of())).extract();
    }

    @Test
    void approvalOfAnyTokenGoesToTheApprovalTable() {
        String unlimited = "f".repeat(64);
        BlockExtraction r = withLogs(approvalLog(FAKE_TOKEN_HEX, A_HEX, B_HEX, unlimited));
        assertEquals(1, r.approvals().size());
        TokenApproval a = r.approvals().get(0);
        assertEquals(TronAddress.hexToBase58(FAKE_TOKEN_HEX), a.token(), "代币 = 发出事件的合约，假币也存");
        assertEquals(A, a.owner());
        assertEquals(B, a.spender());
        assertEquals(BigInteger.TWO.pow(256).subtract(BigInteger.ONE), a.amountRaw(), "无限授权");
        assertEquals(0, a.logIndex());
        assertEquals("tx0", a.txHash());
        assertTrue(r.unparsedLogs().isEmpty());
        assertTrue(r.transfers().isEmpty(), "授权不是转账");
    }

    @Test
    void aZeroApprovalIsARevocationAndIsKept() {
        BlockExtraction r = withLogs(approvalLog(USDT_HEX, A_HEX, B_HEX, "0".repeat(64)));
        assertEquals(BigInteger.ZERO, r.approvals().get(0).amountRaw());
    }

    /** 以前 USDT 的 Approval 被特意丢掉（不进 usdt_other），现在进授权表，也不能同时进 unparsed_logs。 */
    @Test
    void usdtApprovalGoesToTheApprovalTableNotToUnparsedLogs() {
        BlockExtraction r = withLogs(approvalLog(USDT_HEX, A_HEX, B_HEX, String.format("%064x", 5_000_000)));
        assertEquals(USDT, r.approvals().get(0).token());
        assertTrue(r.unparsedLogs().isEmpty());
    }

    @Test
    void oldStyleApprovalWithEverythingInDataIsParsed() {
        String data = topic(A_HEX) + topic(B_HEX) + String.format("%064x", 42);
        BlockExtraction r = withLogs(new Log(FAKE_TOKEN_HEX.substring(2), List.of(BlockExtractor.APPROVAL_TOPIC), data));
        TokenApproval a = r.approvals().get(0);
        assertEquals(A, a.owner());
        assertEquals(B, a.spender());
        assertEquals(BigInteger.valueOf(42), a.amountRaw());
    }

    /** NFT 的 Approval 签名和 TRC20 一样，第 3 个参数是 NFT 编号：不能当成额度存，原样留下。 */
    @Test
    void nftApprovalWithFourTopicsIsKeptRawNotParsed() {
        Log nft = new Log(FAKE_TOKEN_HEX.substring(2),
                List.of(BlockExtractor.APPROVAL_TOPIC, topic(A_HEX), topic(B_HEX), String.format("%064x", 7)), "");
        BlockExtraction r = withLogs(nft);
        assertTrue(r.approvals().isEmpty());
        assertEquals(UnparsedLog.Reason.APPROVAL_4_TOPICS, r.unparsedLogs().get(0).reason());
    }

    @Test
    void malformedApprovalsAreKeptRawNotGuessed() {
        BlockExtraction r = withLogs(
                new Log(FAKE_TOKEN_HEX.substring(2), List.of(BlockExtractor.APPROVAL_TOPIC, topic(A_HEX), topic(B_HEX)),
                        "00"),                                                            // 额度长度不对
                new Log(FAKE_TOKEN_HEX.substring(2), List.of(BlockExtractor.APPROVAL_TOPIC, "zz", topic(B_HEX)),
                        String.format("%064x", 1)),                                       // 地址不是十六进制
                new Log(null, List.of(BlockExtractor.APPROVAL_TOPIC, topic(A_HEX), topic(B_HEX)),
                        String.format("%064x", 1)));                                      // 没有合约地址
        assertTrue(r.approvals().isEmpty());
        assertEquals(3, r.unparsedLogs().size());
        for (UnparsedLog u : r.unparsedLogs()) {
            assertEquals(UnparsedLog.Reason.APPROVAL_MALFORMED, u.reason());
        }
    }

    @Test
    void allowlistedEventIsStoredRawWithItsNameAndNormalizedTopic0() {
        String oftSent = "85496b760a4b7f8d66384b9df21b381f5d1b1e79f229a47aaf4c232edc2fe59a";
        List<String> topics = List.of("0x" + oftSent.toUpperCase(), "ab".repeat(32), topic(A_HEX));
        BlockExtraction r = withLogs(transferLog(USDT_HEX, A_HEX, B_HEX, 1),
                new Log(FAKE_TOKEN_HEX.substring(2), topics, "0123"));
        assertEquals(1, r.contractEvents().size());
        ContractEvent e = r.contractEvents().get(0);
        assertEquals("OFTSent", e.event());
        assertEquals(oftSent, e.topic0(), "topic0 统一成小写、不带 0x，按它建排序键和查询");
        assertEquals(topics, e.topics(), "topics 原样保存");
        assertEquals("0123", e.data());
        assertEquals(TronAddress.hexToBase58(FAKE_TOKEN_HEX), e.contract(), "不限合约，带着合约让读的一方过滤");
        assertEquals(1, e.logIndex());
        assertEquals(1, r.transfers().size(), "同一笔里的 Transfer 照常解析");
    }

    @Test
    void eventsOutsideTheAllowlistAreNotStored() {
        String swap = "d78ad95fa46c994b6551d0da85fc275fe613ce37657fb8d5e3d130840159d822";
        BlockExtraction r = withLogs(new Log(FAKE_TOKEN_HEX.substring(2), List.of(swap), "00"));
        assertTrue(r.contractEvents().isEmpty());
        assertTrue(r.unparsedLogs().isEmpty());
    }

    /** USDC 的 Blacklisted 没有 data：节点返回里干脆没有 data 键，要当成空串，不能报错或存 null。 */
    @Test
    void allowlistedEventWithoutDataIsStoredWithEmptyData() {
        String blacklisted = "ffa4e6181777692565cf28528fc88fd1516ea86b56da075235fa575af6a4b855";
        BlockExtraction r = withLogs(new Log(FAKE_TOKEN_HEX.substring(2), List.of(blacklisted, topic(A_HEX)), null));
        assertEquals("Blacklisted", r.contractEvents().get(0).event());
        assertEquals("", r.contractEvents().get(0).data());
    }

    /** 失败的交易不产生事件，但备注是交易本体的一部分，照样记。 */
    @Test
    void memoIsKeptForSuccessfulAndFailedTransactions() {
        Builder b = new Builder();
        b.txs.add(new Transaction("tx0", 0, "SUCCESS", new TransferContract(A_HEX, B_HEX, 1), "3d3a6f"));
        b.infos.add(receipt(0, false, List.of(), List.of()));
        b.txs.add(new Transaction("tx1", 1, "REVERT", callUsdt(), "ff00"));
        b.infos.add(receipt(1, true, List.of(), List.of()));
        b.txs.add(new Transaction("tx2", 2, "SUCCESS", new TransferContract(A_HEX, B_HEX, 1)));
        b.infos.add(receipt(2, false, List.of(), List.of()));
        BlockExtraction r = b.extract();
        assertEquals("3d3a6f", r.transactions().get(0).memo());
        assertEquals("ff00", r.transactions().get(1).memo());
        assertNull(r.transactions().get(2).memo());
    }

    @Test
    void failedTransactionsProduceNoApprovalsOrEvents() {
        String oftSent = "85496b760a4b7f8d66384b9df21b381f5d1b1e79f229a47aaf4c232edc2fe59a";
        BlockExtraction r = new Builder().tx("REVERT", callUsdt(), receipt(0, true,
                List.of(approvalLog(USDT_HEX, A_HEX, B_HEX, "0".repeat(64)),
                        new Log(FAKE_TOKEN_HEX.substring(2), List.of(oftSent), "")), List.of())).extract();
        assertTrue(r.approvals().isEmpty());
        assertTrue(r.contractEvents().isEmpty());
    }

    // ===================== 解析版本 3：合约执行时代理、日志目录 =====================

    /** 一条带接收方的内部交易，金额是 TRX；rejected 时是 java-tron 执行失败后标的。 */
    static InternalTransaction stakeInternal(String note, String caller, String to, long trx, boolean rejected) {
        return new InternalTransaction("i", caller, to, List.of(new CallValue(trx, null)), note, rejected);
    }

    /**
     * 合约一次调用里代理、收回（Stake 2.0）和老式 freezeFor / unfreezeFor：出借方是合约（caller），借用方是 transferTo，
     * 序号 = 在回执内部交易列表里的下标 + 1，前面的 call 和被回滚的也占号。
     */
    @Test
    void delegationsDoneByAContractGoToTheDelegationTable() {
        BlockExtraction r = callWithInternals(
                internal("call", USDT_HEX, B_HEX, 1),
                stakeInternal("delegateResourceOfEnergy", USDT_HEX, B_HEX, 500_000_000, false),
                stakeInternal("delegateResourceOfEnergy", USDT_HEX, A_HEX, 7, true),
                stakeInternal("unDelegateResourceOfBandwidth", USDT_HEX, A_HEX, 300_000_000, false),
                stakeInternal("freezeForEnergy", USDT_HEX, B_HEX, 100_000_000, false),
                stakeInternal("unfreezeForBandwidth", USDT_HEX, A_HEX, 42_000_000, false));
        assertEquals(1, r.transfers().size(), "只有 call 是转账");
        List<ResourceDelegation> d = r.delegations();
        assertEquals(List.of(2, 4, 5, 6), d.stream().map(ResourceDelegation::seq).toList(), "被回滚的第 3 条跳过但占号");
        assertEquals(List.of(true, false, true, false), d.stream().map(ResourceDelegation::delegate).toList());
        assertEquals(List.of(2, 2, 1, 1), d.stream().map(ResourceDelegation::stakeVersion).toList());
        assertEquals(List.of("ENERGY", "BANDWIDTH", "ENERGY", "BANDWIDTH"),
                d.stream().map(ResourceDelegation::resource).toList());
        assertEquals(List.of(500_000_000L, 300_000_000L, 100_000_000L, 42_000_000L),
                d.stream().map(ResourceDelegation::balanceSun).toList());
        assertTrue(d.stream().allMatch(x -> x.viaContract() && x.ownerAddress().equals(USDT) && !x.lock()));
        assertEquals(List.of(B, A, B, A), d.stream().map(ResourceDelegation::receiverAddress).toList());
        assertEquals(4, r.stats().nonTransferInternalTx().values().stream().mapToInt(Integer::intValue).sum(),
                "统计照旧：4 条成功的代理类内部交易（回滚的那条不计）");
    }

    /** 合约给自己质押（freezeFor 的接收方是合约自己）不是代理；Stake 2.0 的质押 freezeBalanceV2For 本来就没有接收方。 */
    @Test
    void aContractFreezingForItselfIsNotADelegation() {
        BlockExtraction r = callWithInternals(stakeInternal("freezeForEnergy", USDT_HEX, USDT_HEX, 9, false),
                stakeInternal("unfreezeForEnergy", USDT_HEX, USDT_HEX, 9, false),
                stakeInternal("freezeBalanceV2ForEnergy", USDT_HEX, USDT_HEX, 9, false));
        assertTrue(r.delegations().isEmpty());
    }

    /** 成功的代理却是不认识的资源（TronPower 只能给自己质押，UnknownType 执行会失败）：不猜，整块失败。 */
    @Test
    void aSuccessfulContractDelegationOfAnUnknownResourceFailsTheBlock() {
        IllegalStateException e = assertThrows(IllegalStateException.class,
                () -> callWithInternals(stakeInternal("delegateResourceOfUnknownType", USDT_HEX, B_HEX, 9, false)));
        assertTrue(e.getMessage().contains("delegateResourceOfUnknownType"), e.getMessage());
        assertTrue(callWithInternals(stakeInternal("delegateResourceOfUnknownType", USDT_HEX, B_HEX, 9, true))
                .delegations().isEmpty(), "回滚了的就跳过");
    }

    /** 整笔交易失败时节点把内部交易都标成回滚；就算没标，失败交易也不产生关系数据。 */
    @Test
    void aFailedCallProducesNoContractDelegation() {
        BlockExtraction r = new Builder().tx("REVERT", callUsdt(), receipt(0, false, List.of(),
                List.of(stakeInternal("delegateResourceOfEnergy", USDT_HEX, B_HEX, 5, false)))).extract();
        assertTrue(r.delegations().isEmpty());
    }

    /** 日志目录：哪张表都没进的日志各一行（含匿名事件），进了表的一条都不重复记。 */
    @Test
    void logsNotStoredAnywhereElseGoToTheDirectory() {
        String unknown = "ab".repeat(32);
        BlockExtraction r = withLogs(
                transferLog(FAKE_TOKEN_HEX, A_HEX, B_HEX, 1),                                     // 0 转账
                approvalLog(FAKE_TOKEN_HEX, A_HEX, B_HEX, "0".repeat(64)),                        // 1 授权
                new Log(FAKE_TOKEN_HEX.substring(2), List.of("0x" + unknown.toUpperCase(), topic(A_HEX)), "00"), // 2 目录
                new Log(USDT_HEX.substring(2), List.of(unknown), ""),                             // 3 USDT 的其他事件
                new Log(FAKE_TOKEN_HEX.substring(2), List.of(), "ff"),                            // 4 匿名事件 → 目录
                new Log(FAKE_TOKEN_HEX.substring(2), List.of(ContractEvents.ALLOWLIST.keySet().iterator().next()), "")); // 5 白名单
        assertEquals(List.of(2, 4), r.otherLogs().stream().map(OtherLog::logIndex).toList());
        OtherLog l = r.otherLogs().get(0);
        assertEquals(unknown, l.topic0(), "统一成小写、不带 0x");
        assertEquals(TronAddress.hexToBase58(FAKE_TOKEN_HEX), l.contract());
        assertEquals(0, l.txIndex());
        assertEquals("", r.otherLogs().get(1).topic0(), "匿名事件没有签名");
        assertEquals(1, r.unparsedLogs().size(), "USDT 的其他事件照旧进 unparsed_logs");
    }

    /** 失败的交易没有日志可记。 */
    @Test
    void aFailedTransactionHasNoDirectoryRows() {
        BlockExtraction r = new Builder().tx("REVERT", callUsdt(), receipt(0, false,
                List.of(new Log(FAKE_TOKEN_HEX.substring(2), List.of("cd".repeat(32)), "")), List.of())).extract();
        assertTrue(r.otherLogs().isEmpty());
    }
}
