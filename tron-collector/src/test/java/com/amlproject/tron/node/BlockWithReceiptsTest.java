package com.amlproject.tron.node;

import com.amlproject.tron.node.model.Block;
import com.amlproject.tron.node.model.Transaction;
import com.amlproject.tron.node.model.TransactionInfo;
import com.amlproject.tron.node.model.contract.OtherContract;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class BlockWithReceiptsTest {

    static Block block(long number, String... txIds) {
        List<Transaction> txs = new java.util.ArrayList<>();
        for (int i = 0; i < txIds.length; i++) {
            txs.add(new Transaction(txIds[i], i, "SUCCESS", new OtherContract("TransferContract", null)));
        }
        return new Block(number, "h" + number, "h" + (number - 1), 0, null, txs);
    }

    static TransactionInfo info(long block, String txId) {
        return new TransactionInfo(txId, block, 0, 0, false, null, null, List.of(), List.of());
    }

    @Test
    void pairsReceiptsInTransactionOrder() {
        var b = BlockWithReceipts.of(block(7, "a", "b", "c"), List.of(info(7, "c"), info(7, "a"), info(7, "b")));
        assertEquals(List.of("a", "b", "c"), b.receipts().stream().map(TransactionInfo::txId).toList());
    }

    @Test
    void emptyBlockWithNoReceiptsIsFine() {
        assertTrue(BlockWithReceipts.of(block(7), List.of()).receipts().isEmpty());
    }

    @Test
    void emptyReceiptsForNonEmptyBlockIsIncomplete() {
        // 最危险的情况：回执接口返回 []，如果当成「空块」就会把整块的 USDT 转账静默丢掉
        IncompleteDataException e = assertThrows(IncompleteDataException.class,
                () -> BlockWithReceipts.of(block(7, "a", "b"), List.of()));
        assertTrue(e.getMessage().contains("2 笔交易"), e.getMessage());
    }

    @Test
    void mismatchedTransactionIdIsIncomplete() {
        assertThrows(IncompleteDataException.class,
                () -> BlockWithReceipts.of(block(7, "a", "b"), List.of(info(7, "a"), info(7, "x"))));
    }

    @Test
    void missingReceiptsBeforeTheSourceHasThemIsPermanentNotRetried() {
        HistoryCoverage zan = new HistoryCoverage(2_447_391, 61_639_105);
        HistoryNotAvailableException e = assertThrows(HistoryNotAvailableException.class,
                () -> BlockWithReceipts.of(block(1_000_000, "a"), List.of(), zan));
        assertTrue(e.getMessage().contains("2,447,391"), e.getMessage());
        assertFalse(IncompleteDataException.class.isInstance(e), "重试没用，调用方不应该无限重试");
        assertThrows(IncompleteDataException.class,
                () -> BlockWithReceipts.of(block(3_000_000, "a"), List.of(), zan), "边界之后缺回执还是「稍后重试」");
    }

    @Test
    void genesisBlockHasNoReceiptsBecauseItWasNeverExecuted() {
        HistoryNotAvailableException e = assertThrows(HistoryNotAvailableException.class,
                () -> BlockWithReceipts.of(block(0, "a", "b"), List.of()));
        assertTrue(e.getMessage().contains("创世块"), e.getMessage());
    }

    @Test
    void constructingDirectlyStillChecksPairing() {
        // 绕过 of() 直接 new 时，回执顺序错了就会让手续费挂到别的交易上，所以构造器也要查
        assertThrows(IllegalArgumentException.class,
                () -> new BlockWithReceipts(block(7, "a", "b"), List.of(info(7, "b"), info(7, "a"))));
        assertThrows(IllegalArgumentException.class,
                () -> new BlockWithReceipts(block(7, "a", "b"), List.of(info(7, "a"))));
    }

    @Test
    void coverageMustBeConsistent() {
        assertThrows(IllegalArgumentException.class, () -> new HistoryCoverage(100, 50), "内部交易记在回执里，不能比回执早");
        assertThrows(IllegalArgumentException.class, () -> new HistoryCoverage(-1, 0));
        HistoryCoverage c = new HistoryCoverage(10, 20);
        assertFalse(c.hasReceipts(9));
        assertTrue(c.hasReceipts(10));
        assertFalse(c.hasInternalTx(19));
        assertTrue(c.hasInternalTx(20));
        assertTrue(HistoryCoverage.FULL.isFull());
    }

    @Test
    void duplicateOrForeignReceiptIsAnError() {
        NodeException dup = assertThrows(NodeException.class,
                () -> BlockWithReceipts.of(block(7, "a", "b"), List.of(info(7, "a"), info(7, "a"))));
        assertFalse(dup instanceof IncompleteDataException);
        assertThrows(NodeException.class,
                () -> BlockWithReceipts.of(block(7, "a"), List.of(info(8, "a"))));
    }
}
