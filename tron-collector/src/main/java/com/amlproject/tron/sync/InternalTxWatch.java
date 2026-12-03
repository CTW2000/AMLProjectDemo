package com.amlproject.tron.sync;

/**
 * 顺手看「数据源还在不在记内部交易」，不额外花请求。跟新块、回填各用一个。
 *
 * <p>为什么要看：块表里的 internal_tx_recorded 来自配置（node.history.internal-tx-from-block），不是实测。两种情况会安静地丢数据：
 * <ul>
 *   <li>服务商把后端换成了没开 vm.saveInternalTx 的节点：回执照样能取到，只是内部交易全空</li>
 *   <li>配置漏了边界（比如 ZAN 从 2024-05-13 的块 61,639,105 起才有内部交易）：往回补越过边界后，
 *       我们会把「数据源没记」的块写成「记了、只是没有」</li>
 * </ul>
 *
 * <p>做法：只数配置说「有内部交易」的块，连续 N 个块一条内部交易都没有就报警。主网上几乎每个块都有合约互相调用，
 * N 取多大要看实测的「最长连续无内部交易的块数」（见 {@link #summary()}）。块号顺序不限（回填是从新往旧补）。
 */
final class InternalTxWatch {

    private final int silenceBlocks;
    private int zeroRun;
    private long zeroRunLow = Long.MAX_VALUE;
    private long zeroRunHigh = Long.MIN_VALUE;
    private long blocksSeen;
    private long blocksWithInternal;
    private int longestZeroRun;

    /** @param silenceBlocks 连续多少个块没有内部交易就报警；0 表示不检查（只统计） */
    InternalTxWatch(int silenceBlocks) {
        if (silenceBlocks < 0) {
            throw new IllegalArgumentException("sync.internal-tx.silence-blocks 不能是负数");
        }
        this.silenceBlocks = silenceBlocks;
    }

    /**
     * 记一个块。
     *
     * @param recorded      配置说这个块的数据源记了内部交易（不在范围内的块不算，也不打断计数）
     * @param internalCount 这个块全部回执里内部交易的条数
     * @return 连续没有内部交易的块数达到门槛时，返回说明（哪段块）；否则 null
     */
    String add(long blockNumber, boolean recorded, int internalCount) {
        if (!recorded) {
            return null;
        }
        blocksSeen++;
        if (internalCount > 0) {
            blocksWithInternal++;
            zeroRun = 0;
            zeroRunLow = Long.MAX_VALUE;
            zeroRunHigh = Long.MIN_VALUE;
            return null;
        }
        zeroRun++;
        zeroRunLow = Math.min(zeroRunLow, blockNumber);
        zeroRunHigh = Math.max(zeroRunHigh, blockNumber);
        longestZeroRun = Math.max(longestZeroRun, zeroRun);
        if (silenceBlocks > 0 && zeroRun >= silenceBlocks) {
            return String.format("连续 %d 个块（%,d 到 %,d 之间）一条内部交易都没有，但配置说这些块的数据源记了内部交易",
                    zeroRun, zeroRunLow, zeroRunHigh);
        }
        return null;
    }

    /** 门槛：连续多少块没有就报警；0 = 不检查。 */
    int silenceBlocks() {
        return silenceBlocks;
    }

    /** 打印用：看过多少块、多少块有内部交易、最长连续没有的块数。 */
    String summary() {
        if (blocksSeen == 0) {
            return "还没看过记了内部交易的块";
        }
        return String.format("看过 %,d 块，%,d 块有内部交易（%.1f%%），最长连续 %d 块没有",
                blocksSeen, blocksWithInternal, 100.0 * blocksWithInternal / blocksSeen, longestZeroRun);
    }
}
