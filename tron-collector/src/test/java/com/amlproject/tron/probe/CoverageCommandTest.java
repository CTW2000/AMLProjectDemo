package com.amlproject.tron.probe;

import com.amlproject.tron.node.TronNodeClient;
import com.amlproject.tron.node.model.Block;
import com.amlproject.tron.node.model.Transaction;
import com.amlproject.tron.node.model.TransactionInfo;
import com.amlproject.tron.node.model.TransactionInfo.InternalTransaction;
import com.amlproject.tron.node.model.contract.TriggerSmartContract;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** 用一条假链测试 coverage：回执从 RECEIPTS_FROM 开始有，内部交易从 INTERNAL_FROM 开始有。 */
class CoverageCommandTest {

    static final long LATEST = 100_000;
    static final long RECEIPTS_FROM = 23_456;
    static final long INTERNAL_FROM = 61_234;
    /** 前 100 个块是空块，就像主网刚启动时。 */
    static final long EMPTY_UNTIL = 100;

    /** 每个非空块 20 笔合约调用；有内部交易的块里第 1 笔带一条内部交易。 */
    static final class FakeChain implements TronNodeClient {
        long requests;

        @Override
        public long latestSolidifiedBlockNumber() {
            requests++;
            return LATEST;
        }

        @Override
        public long latestBlockNumber() {
            return LATEST;
        }

        @Override
        public Optional<Block> getBlock(long number) {
            requests++;
            return Optional.of(block(number));
        }

        @Override
        public List<Block> getBlocks(long startInclusive, long endExclusive) {
            requests++;
            List<Block> blocks = new ArrayList<>();
            for (long n = startInclusive; n < endExclusive; n++) {
                blocks.add(block(n));
            }
            return blocks;
        }

        @Override
        public List<TransactionInfo> getTransactionInfos(long n) {
            requests++;
            if (n < RECEIPTS_FROM || n < EMPTY_UNTIL) {
                return List.of(); // 节点上没有这段回执：块里有交易，回执却是空的
            }
            List<TransactionInfo> infos = new ArrayList<>();
            for (Transaction tx : block(n).transactions()) {
                List<InternalTransaction> internals = n >= INTERNAL_FROM && tx.indexInBlock() == 0
                        ? List.of(new InternalTransaction("i", "41aa", "41bb", List.of(), null, false))
                        : List.of();
                infos.add(new TransactionInfo(tx.txId(), n, 0, 0, false, null, null, List.of(), internals));
            }
            return infos;
        }

        static Block block(long n) {
            List<Transaction> txs = new ArrayList<>();
            if (n >= EMPTY_UNTIL) {
                for (int i = 0; i < 20; i++) {
                    txs.add(new Transaction(n + "-" + i, i, "SUCCESS",
                            new TriggerSmartContract("41aa", "41cc", "", 0, 0, 0)));
                }
            }
            return new Block(n, "h" + n, "h" + (n - 1), 1_600_000_000_000L + n * 3000, null, txs);
        }

        @Override
        public long requestCount() {
            return requests;
        }

        @Override
        public String describe() {
            return "假链";
        }

        @Override
        public void close() {
        }
    }

    @Test
    void findsWhereReceiptsAndInternalTransactionsStart() {
        ByteArrayOutputStream buf = new ByteArrayOutputStream();
        boolean ok = new CoverageCommand(new FakeChain(), new PrintStream(buf, true, StandardCharsets.UTF_8))
                .run(0, null, 11);
        String out = buf.toString(StandardCharsets.UTF_8);
        assertTrue(ok, out);

        long receipts = startOf(out, "回执");
        assertTrue(receipts >= RECEIPTS_FROM && receipts <= RECEIPTS_FROM + CoverageCommand.RESOLUTION,
                "回执起点 " + receipts + "\n" + out);
        long internal = startOf(out, "内部交易");
        assertTrue(internal >= INTERNAL_FROM && internal <= INTERNAL_FROM + CoverageCommand.RESOLUTION,
                "内部交易起点 " + internal + "\n" + out);
        assertTrue(out.contains("看了 30 个块，都没有交易"), "块 0 附近都是空块，应判断不了\n" + out);
    }

    @Test
    void reportsNoGapWhenEverythingIsThere() {
        ByteArrayOutputStream buf = new ByteArrayOutputStream();
        new CoverageCommand(new FakeChain(), new PrintStream(buf, true, StandardCharsets.UTF_8))
                .run(70_000, null, 3);
        String out = buf.toString(StandardCharsets.UTF_8);
        assertTrue(out.contains("回执：抽查的位置里没有发现缺失"), out);
        assertTrue(out.contains("内部交易：抽查的位置里没有发现缺失"), out);
    }

    @Test
    void sampleNeedsManyContractCallsBeforeSayingInternalTransactionsAreMissing() {
        var cmd = new CoverageCommand(new FakeChain(), new PrintStream(new ByteArrayOutputStream()));
        CoverageCommand.Sample s = cmd.sample(30_000, LATEST);
        assertEquals(CoverageCommand.State.YES, s.receipts());
        assertEquals(CoverageCommand.State.NO, s.internal());
        assertTrue(s.contractCalls() >= CoverageCommand.CONTRACT_CALLS_FOR_ABSENT, s.toString());

        CoverageCommand.Sample before = cmd.sample(1_000, LATEST);
        assertEquals(CoverageCommand.State.NO, before.receipts());
        assertEquals(CoverageCommand.State.NO, before.internal(), "没有回执就没有内部交易");
    }

    private static long startOf(String out, String what) {
        Matcher m = Pattern.compile("⇒ " + what + "大约从块 ([\\d,]+) 开始有").matcher(out);
        assertTrue(m.find(), "没找到「" + what + "」的起点\n" + out);
        return Long.parseLong(m.group(1).replace(",", ""));
    }
}
