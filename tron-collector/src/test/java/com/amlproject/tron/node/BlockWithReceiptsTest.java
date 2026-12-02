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
    void duplicateOrForeignReceiptIsAnError() {
        NodeException dup = assertThrows(NodeException.class,
                () -> BlockWithReceipts.of(block(7, "a", "b"), List.of(info(7, "a"), info(7, "a"))));
        assertFalse(dup instanceof IncompleteDataException);
        assertThrows(NodeException.class,
                () -> BlockWithReceipts.of(block(7, "a"), List.of(info(8, "a"))));
    }
}
