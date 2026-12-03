package com.amlproject.tron.sync;

import com.amlproject.tron.node.BlockWithReceipts;

import java.util.List;
import java.util.OptionalLong;
import java.util.SortedSet;

/**
 * sync 写库时依赖的最小接口。sync 只认这几个方法，不关心背后是 ClickHouse 还是「只解析不写」。
 *
 * <p>实现：{@link ClickHouseSink}（真写库，调阶段 2 的写入层）、{@link DryRunSink}（--dry-run：只取、只解析，不写库）。
 *
 * <p>约定（sync 靠它们保证「每个块只成功写一次」）：
 * <ul>
 *   <li>{@link #write} 收到的块号递增、不重复；sync 只把「还没提交」的块交给它</li>
 *   <li>每个块要么完整提交（{@link #committed} 里能查到），要么当作没写过；写到一半的残留由下一次 write 清掉</li>
 *   <li>只有一个进程在写（进程锁由调用方拿）</li>
 * </ul>
 */
public interface BlockSink {

    /**
     * 写一批块。
     *
     * @return 写入结果
     * @throws StoreUnavailableException 库暂时不可用：稍等后用同一批整批重试
     * @throws RuntimeException          其他异常都是数据或程序问题，sync 停下等人看
     */
    WriteResult write(List<BlockWithReceipts> blocks);

    /** [fromInclusive, toExclusive) 里已提交的块号。 */
    SortedSet<Long> committed(long fromInclusive, long toExclusive);

    /** 已提交的最大块号；库是空的时返回 empty。 */
    OptionalLong maxCommitted();

    /** 已提交的最小块号；库是空的时返回 empty。回填默认补到这里：库里已有范围内的缺口一定会补上。 */
    OptionalLong minCommitted();

    /** 重算已经完整的 UTC 天的日汇总。没有汇总的实现什么也不做。 */
    void refreshRollups();

    /** 一句话描述，打印日志用。 */
    String describe();

    /**
     * @param skippedFromOtherSource 库里这些块是别的数据源写的，没有覆盖（当作已提交）。同一段块不能混用两个数据源，
     *                               因为内部转账的编号跟着数据源走；要换源得整段重灌。
     * @param transfers              这批解析出的转账条数（打印进度用）
     */
    record WriteResult(List<Long> skippedFromOtherSource, long transfers) {
        public WriteResult {
            skippedFromOtherSource = List.copyOf(skippedFromOtherSource);
        }
    }
}
