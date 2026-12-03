package com.amlproject.tron.sync;

import java.util.Optional;
import java.util.SortedSet;

/**
 * 回填的一轮扫描：在 [from, to) 里从新往旧找「还没提交」的块，每次给出一段连续的缺口（最多一批）。
 *
 * <p>为什么从新往旧：服务商额度有限，回填一天只能补两三天的链；先补最近的，最近的数据先能用。
 *
 * <p>为什么按切片查：已提交的块号可能不连续（以前手动 ingest 过的零散区间、写库超时但其实写完了……），
 * 所以不能只看「最大已提交块号」，要把整个窗口扫一遍。一次查一片（默认 10 万块，实测约 5 毫秒），
 * 内存里只放这一片的结果。
 *
 * <p>一轮扫到底（{@link #next()} 返回 empty）就结束；要不要再扫一轮由调用方决定。不是线程安全的。
 */
final class BackfillPlan {

    /** 一段连续的块 [start, end)。 */
    record Range(long start, long end) {
        Range {
            if (end <= start) {
                throw new IllegalArgumentException("空区间 [" + start + ", " + end + ")");
            }
        }

        int size() {
            return (int) (end - start);
        }

        @Override
        public String toString() {
            return end - start == 1 ? String.format("%,d", start) : String.format("%,d–%,d", start, end - 1);
        }
    }

    private final BlockSink sink;
    private final long from;
    private final int sliceBlocks;
    private final int batchBlocks;
    /** 下一次从这里往下找（不含）。 */
    private long cursor;
    private long sliceLow = Long.MAX_VALUE;
    private SortedSet<Long> sliceCommitted;

    BackfillPlan(BlockSink sink, long from, long toExclusive, int sliceBlocks, int batchBlocks) {
        if (from < 0) {
            throw new IllegalArgumentException("回填起点不能是负数: " + from);
        }
        if (sliceBlocks < 1 || batchBlocks < 1) {
            throw new IllegalArgumentException("切片和批大小至少 1");
        }
        this.sink = sink;
        this.from = from;
        this.sliceBlocks = sliceBlocks;
        this.batchBlocks = batchBlocks;
        this.cursor = Math.max(from, toExclusive);
    }

    /** 下一段要补的连续块（从新往旧）；这一轮扫完返回 empty。 */
    Optional<Range> next() {
        while (cursor > from) {
            if (cursor <= sliceLow) {
                // 进入新的一片：片的边界对齐到 sliceBlocks 的整数倍，日志里的进度好读。
                // 先查、查成功了再一起换：查询失败（库暂时连不上）时计划保持原样，稍后再调 next() 照样对
                long top = cursor;
                long low = Math.max(from, Math.floorDiv(top - 1, (long) sliceBlocks) * sliceBlocks);
                SortedSet<Long> found = sink.committed(low, top);
                sliceLow = low;
                sliceCommitted = found;
            }
            long m = cursor - 1;
            while (m >= sliceLow && sliceCommitted.contains(m)) {
                m--;
            }
            if (m < sliceLow) {
                cursor = sliceLow;
                continue;
            }
            long start = m;
            while (start - 1 >= sliceLow && m - (start - 1) < batchBlocks && !sliceCommitted.contains(start - 1)) {
                start--;
            }
            cursor = start;
            return Optional.of(new Range(start, m + 1));
        }
        return Optional.empty();
    }

    /** 这一轮还剩下 [from, cursor) 没扫。 */
    long remainingBlocks() {
        return Math.max(0, cursor - from);
    }
}
