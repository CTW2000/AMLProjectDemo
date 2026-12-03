package com.amlproject.tron.probe;

import com.amlproject.tron.node.HistoryCoverage;
import com.amlproject.tron.node.NodeException;
import com.amlproject.tron.node.TronNodeClient;
import com.amlproject.tron.node.model.Block;
import com.amlproject.tron.node.model.Transaction;
import com.amlproject.tron.node.model.TransactionInfo;
import com.amlproject.tron.node.model.contract.TransferContract;
import com.amlproject.tron.node.model.contract.TriggerSmartContract;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** 用一个假的节点客户端测试体检的判断逻辑：该过的过、该报错的报错、不能把「没查成」说成「查过了」。 */
class ProbeCommandTest {

    static final long HEAD = 1000;
    static final String USDT_TOPIC_FROM = "000000000000000000000000f44c6939d38b42e0ecee6c2ae0aef4468167a771";
    static final String USDT_TOPIC_TO = "000000000000000000000000421d91e024677c40d123e906996dc2fd5abddd64";

    /** 可控的假客户端：每个块 2 笔交易，第 2 笔是 USDT 转账。 */
    static class FakeClient implements TronNodeClient {
        boolean withInternalTx = true;
        boolean hasHistory = true;
        HistoryCoverage coverage = HistoryCoverage.FULL;
        Set<Long> receiptFailures = new HashSet<>();
        Set<Long> missingBlocks = new HashSet<>();
        Set<Long> requestedReceipts = new HashSet<>();
        int requests;

        Block block(long n) {
            return new Block(n, "h" + n, "h" + (n - 1), 1_764_655_200_000L, "41a2726afbecbd8e936000ed684cef5e2f5cf43008",
                    List.of(new Transaction("t" + n + "a", 0, "SUCCESS", new TransferContract(
                                    "41f44c6939d38b42e0ecee6c2ae0aef4468167a771",
                                    "4160076f9fa39ed01a0ead2b129835558de4cdc7cc", 1_000_000)),
                            new Transaction("t" + n + "b", 1, "SUCCESS", new TriggerSmartContract(
                                    "41f44c6939d38b42e0ecee6c2ae0aef4468167a771",
                                    "41a614f803b6fd780986a42c78ec9c7f77e6ded13c", "a9059cbb", 0, 0, 0))));
        }

        @Override
        public long latestSolidifiedBlockNumber() {
            requests++;
            return HEAD;
        }

        @Override
        public long latestBlockNumber() {
            requests++;
            return HEAD + 19;
        }

        @Override
        public Optional<Block> getBlock(long n) {
            requests++;
            if (n == ProbeCommand.HISTORY_BLOCK) {
                return hasHistory ? Optional.of(block(n)) : Optional.empty();
            }
            return (n > HEAD || missingBlocks.contains(n)) ? Optional.empty() : Optional.of(block(n));
        }

        @Override
        public List<Block> getBlocks(long start, long end) {
            requests++;
            List<Block> list = new ArrayList<>();
            for (long n = start; n < end; n++) {
                list.add(block(n));
            }
            return list;
        }

        @Override
        public List<TransactionInfo> getTransactionInfos(long n) {
            requests++;
            requestedReceipts.add(n);
            if (receiptFailures.contains(n)) {
                throw new NodeException("模拟：回执请求失败");
            }
            var log = new TransactionInfo.Log(ProbeCommand.USDT_LOG_HEX,
                    List.of(ProbeCommand.TRANSFER_TOPIC, USDT_TOPIC_FROM, USDT_TOPIC_TO), "05f5e100");
            List<TransactionInfo.InternalTransaction> internals = withInternalTx
                    ? List.of(new TransactionInfo.InternalTransaction("i", "41a614f803b6fd780986a42c78ec9c7f77e6ded13c",
                    "4160076f9fa39ed01a0ead2b129835558de4cdc7cc",
                    List.of(new TransactionInfo.CallValue(5, null)), null, false))
                    : List.of();
            return List.of(
                    new TransactionInfo("t" + n + "a", n, 0, 0, false, null, null, List.of(), List.of()),
                    new TransactionInfo("t" + n + "b", n, 0, 100, false, "SUCCESS", null, List.of(log), internals));
        }

        @Override
        public long requestCount() {
            return requests;
        }

        @Override
        public HistoryCoverage historyCoverage() {
            return coverage;
        }

        @Override
        public String describe() {
            return "假节点";
        }

        @Override
        public void close() {
        }
    }

    static String run(FakeClient c, boolean expectOk) {
        ByteArrayOutputStream buf = new ByteArrayOutputStream();
        boolean ok = new ProbeCommand(c, new PrintStream(buf, true, StandardCharsets.UTF_8)).run(null, 5);
        String out = buf.toString(StandardCharsets.UTF_8);
        if (expectOk) {
            assertTrue(ok, out);
        } else {
            assertFalse(ok, out);
        }
        return out;
    }

    @Test
    void healthyNodePasses() {
        String out = run(new FakeClient(), true);
        assertTrue(out.contains("回执和交易一一对应"), out);
        assertTrue(out.contains("TQn9Y2khEsLJW1ChVWFMSMeRDow5KcbLSE"), "出块超级代表要显示成 Base58\n" + out);
        // 0x05f5e100 = 100,000,000 → 100 USDT（6 位精度）
        assertTrue(out.contains("100 USDT"), out);
        assertTrue(out.contains("TYEwQzpP3pL756LJMw99ohEmV4ATDBy3j2"), "付款人解码\n" + out);
        assertTrue(out.contains("服务商返回了内部交易"), out);
        assertTrue(out.contains("全部检查通过"), out);
    }

    @Test
    void noInternalTransactionsIsAWarningWhenConfigSaysTheSourceHasNone() {
        FakeClient c = new FakeClient();
        c.withInternalTx = false;
        c.coverage = new HistoryCoverage(0, HEAD + 1); // 配置说：这个数据源扫到的这些块都没有内部交易
        String out = run(c, true);
        assertTrue(out.contains("vm.saveInternalTx"), out);
    }

    @Test
    void noInternalTransactionsFailsWhenConfigSaysTheSourceRecordsThem() {
        // 阶段 1 问题 A：配置说「从这个块起有内部交易」，数据源却一条都没给，以前只是 ⚠、体检照样通过
        FakeClient c = new FakeClient();
        c.withInternalTx = false;
        String out = run(c, false);
        assertTrue(out.contains("internal-tx-from-block"), out);
        assertTrue(out.contains("vm.saveInternalTx"), out);
    }

    @Test
    void failedScansAreNotReportedAsMissingInternalTransactions() {
        FakeClient c = new FakeClient();
        c.withInternalTx = false;
        for (long n = HEAD - 4; n < HEAD; n++) {
            c.receiptFailures.add(n);
        }
        String out = run(c, false);
        assertTrue(out.contains("不能下结论"), out);
        assertFalse(out.contains("vm.saveInternalTx"), "没查成时不能归因于服务商没开内部交易\n" + out);
    }

    @Test
    void stopsScanningAfterFirstFailedBlock() {
        FakeClient c = new FakeClient();
        c.receiptFailures.add(HEAD - 1); // 第 2 个块失败，后面 3 个块不应再请求
        String out = run(c, false);
        assertTrue(out.contains("提前结束"), out);
        assertTrue(out.contains("成功扫了 1/5 个块"), out);
        assertFalse(c.requestedReceipts.contains(HEAD - 2), "失败之后不应再请求后面的块");
    }

    @Test
    void liteNodeWithoutHistoryFails() {
        FakeClient c = new FakeClient();
        c.hasHistory = false;
        String out = run(c, false);
        assertTrue(out.contains("Lite"), out);
    }

    @Test
    void fallsBackWhenNewestBlockIsNotYetOnThisBackend() {
        FakeClient c = new FakeClient();
        c.missingBlocks.add(HEAD);
        String out = run(c, true);
        assertTrue(out.contains("改取块 997"), out);
    }
}
