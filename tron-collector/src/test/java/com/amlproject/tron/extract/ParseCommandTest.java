package com.amlproject.tron.extract;

import com.amlproject.tron.node.HistoryCoverage;
import com.amlproject.tron.node.TronNodeClient;
import com.amlproject.tron.node.model.Block;
import com.amlproject.tron.node.model.Transaction;
import com.amlproject.tron.node.model.TransactionInfo;
import com.amlproject.tron.node.model.contract.TransferContract;
import com.amlproject.tron.node.model.contract.TriggerSmartContract;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ParseCommandTest {

    /** 每个块 2 笔：一笔 1.5 TRX 转账，一笔 1200 USDT 转账。 */
    static class FakeClient implements TronNodeClient {
        int requests;

        @Override
        public long latestSolidifiedBlockNumber() {
            requests++;
            return 100;
        }

        @Override
        public long latestBlockNumber() {
            return 119;
        }

        @Override
        public Optional<Block> getBlock(long n) {
            requests++;
            return Optional.of(new Block(n, "h" + n, "h" + (n - 1), 1_764_655_200_000L, null, List.of(
                    new Transaction("a" + n, 0, "SUCCESS", new TransferContract(BlockExtractorTest.A_HEX,
                            BlockExtractorTest.B_HEX, 1_500_000)),
                    new Transaction("b" + n, 1, "SUCCESS", new TriggerSmartContract(BlockExtractorTest.A_HEX,
                            BlockExtractorTest.USDT_HEX, "a9059cbb", 0, 0, 0)))));
        }

        @Override
        public List<Block> getBlocks(long start, long end) {
            throw new UnsupportedOperationException();
        }

        @Override
        public List<TransactionInfo> getTransactionInfos(long n) {
            requests++;
            return List.of(new TransactionInfo("a" + n, n, 0, 0, false, null, null, List.of(), List.of()),
                    new TransactionInfo("b" + n, n, 0, 0, false, "SUCCESS", null, List.of(BlockExtractorTest
                            .transferLog(BlockExtractorTest.USDT_HEX, BlockExtractorTest.A_HEX,
                                    BlockExtractorTest.B_HEX, 1_200_000_000L)), List.of()));
        }

        @Override
        public long requestCount() {
            return requests;
        }

        @Override
        public String describe() {
            return "假节点";
        }

        @Override
        public void close() {
        }
    }

    @Test
    void printsCountsAmountsAndTronscanLinks() {
        ByteArrayOutputStream buf = new ByteArrayOutputStream();
        boolean ok = new ParseCommand(new FakeClient(), new PrintStream(buf, true, StandardCharsets.UTF_8))
                .run(null, 3, 1);
        String out = buf.toString(StandardCharsets.UTF_8);
        assertTrue(ok, out);
        assertTrue(out.contains("解析块 98 – 100（共 3 个）"), out);
        assertTrue(out.contains("交易: 6 笔，其中失败 0 笔"), out);
        assertTrue(out.contains("TRX 3，TRC10 0，TRC20 3，内部交易 0，合计 6"), out);
        assertTrue(out.contains("USDT: 3 笔，合计 3,600 USDT"), out);
        assertTrue(out.contains("1.5 TRX"), out);
        assertTrue(out.contains("https://tronscan.org/#/transaction/a98"), out);
    }

    @Test
    void warnsWhenSomeBlocksAreBeforeTheSourceRecordedInternalTransactions() {
        FakeClient zanLike = new FakeClient() {
            @Override
            public HistoryCoverage historyCoverage() {
                return new HistoryCoverage(0, 100);
            }
        };
        ByteArrayOutputStream buf = new ByteArrayOutputStream();
        assertTrue(new ParseCommand(zanLike, new PrintStream(buf, true, StandardCharsets.UTF_8)).run(null, 3, 1));
        String out = buf.toString(StandardCharsets.UTF_8);
        assertTrue(out.contains("⚠ 其中 2 个块在数据源没记内部交易的那段历史里"), out);
    }

    @Test
    void stopsWithAClearMessageWhenTheSourceHasNoReceiptsForThatHistory() {
        FakeClient noOldReceipts = new FakeClient() {
            @Override
            public HistoryCoverage historyCoverage() {
                return new HistoryCoverage(100, 100);
            }

            @Override
            public List<TransactionInfo> getTransactionInfos(long n) {
                return n < 100 ? List.of() : super.getTransactionInfos(n);
            }
        };
        ByteArrayOutputStream buf = new ByteArrayOutputStream();
        assertFalse(new ParseCommand(noOldReceipts, new PrintStream(buf, true, StandardCharsets.UTF_8)).run(null, 3, 1));
        String out = buf.toString(StandardCharsets.UTF_8);
        assertTrue(out.contains("✗ 块 98 解析失败") && out.contains("重试没有用"), out);
    }

    @Test
    void formatsAmountsWithDecimalsAndGrouping() {
        assertEquals("1,200", ParseCommand.human(BigInteger.valueOf(1_200_000_000L), 6));
        assertEquals("1.5", ParseCommand.human(BigInteger.valueOf(1_500_000L), 6));
        assertEquals("0", ParseCommand.human(BigInteger.ZERO, 6));
        assertEquals("0.000001", ParseCommand.human(BigInteger.ONE, 6));
        assertEquals("12,345,678.9", ParseCommand.human(new BigInteger("12345678900000"), 6));
    }
}
