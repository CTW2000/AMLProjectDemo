package com.amlproject.tron.node;

/**
 * 数据源的历史数据从哪个块开始完整。
 *
 * <p>节点只在开启相关开关之后才保存回执和内部交易（vm.saveInternalTx），<b>不会补历史</b>；
 * 服务商的节点如果是从某个时间点的快照恢复的，更早的历史也没有这些数据。所以在边界之前，
 * 「回执为空」「没有内部交易」不代表链上真的没有，只是这个数据源拿不到。
 *
 * <p>边界用 coverage 命令实测，写进配置 node.history.*。默认 0，即认为数据源从创世块起什么都有（自建节点从头同步、
 * 并且一开始就开了 vm.saveInternalTx 时才成立）。
 *
 * @param receiptsFromBlock   从这个块开始有回执；之前的块只有交易本体
 * @param internalTxFromBlock 从这个块开始有内部交易
 */
public record HistoryCoverage(long receiptsFromBlock, long internalTxFromBlock) {

    /** 什么都有。 */
    public static final HistoryCoverage FULL = new HistoryCoverage(0, 0);

    public HistoryCoverage {
        if (receiptsFromBlock < 0 || internalTxFromBlock < 0) {
            throw new IllegalArgumentException("node.history.* 不能为负数");
        }
        if (internalTxFromBlock < receiptsFromBlock) {
            throw new IllegalArgumentException("内部交易记在回执里，node.history.internal-tx-from-block（"
                    + internalTxFromBlock + "）不能早于 node.history.receipts-from-block（" + receiptsFromBlock + "）");
        }
    }

    public boolean hasReceipts(long blockNumber) {
        return blockNumber >= receiptsFromBlock;
    }

    public boolean hasInternalTx(long blockNumber) {
        return blockNumber >= internalTxFromBlock;
    }

    public boolean isFull() {
        return receiptsFromBlock == 0 && internalTxFromBlock == 0;
    }

    /** 打印用。 */
    public String describe() {
        return isFull() ? "从创世块起完整"
                : String.format("回执从块 %,d 起才有，内部交易从块 %,d 起才有", receiptsFromBlock, internalTxFromBlock);
    }
}
