package com.amlproject.tron.store;

import com.amlproject.tron.extract.BlockExtractor;

import java.io.PrintStream;
import java.util.List;
import java.util.Map;
import java.util.OptionalLong;

/**
 * refresh 命令：解析规则升级（{@link BlockExtractor#VERSION} 加 1）后，把按旧规则写的块撤销提交、删掉旧明细，
 * 之后 sync 的回填会把它们当成缺口，按新规则重写。
 *
 * <p>要先停 sync（同一把写入锁），也别和备份的快照同时跑：快照会拍到删了一半的明细。删完之后这些块在重写完成前
 * 查不到，按天的汇总和 balance 会把它们当缺口处理（拒绝或标成过期），不会给出错的数。
 */
public final class RefreshCommand {

    private final ClickHouseWriter writer;
    private final PrintStream out;

    public RefreshCommand(ClickHouseWriter writer, PrintStream out) {
        this.writer = writer;
        this.out = out;
    }

    /**
     * @param version 撤销解析版本低于它的块
     * @param from    只看块号 ≥ from 的
     * @param to      只看块号 ≤ to 的；null = 到库里最新的块
     * @param dryRun  只列出来，不删
     */
    public void run(int version, long from, Long to, boolean dryRun) {
        if (version < 2 || version > BlockExtractor.VERSION) {
            throw new IllegalArgumentException("--below-version 取值 2–" + BlockExtractor.VERSION
                    + "（当前程序的解析版本是 " + BlockExtractor.VERSION + "，比它新的块程序写不出来）");
        }
        OptionalLong max = writer.maxCommitted();
        if (max.isEmpty()) {
            out.println("库里一个块都没有，不用重刷");
            return;
        }
        long toExclusive = to == null ? max.getAsLong() + 1 : to + 1;
        ClickHouseWriter.Outdated o = writer.outdated(version, from, toExclusive);
        if (o.isEmpty()) {
            out.printf("[%,d, %,d] 里没有解析版本低于 %d 的块，不用重刷%n", from, toExclusive - 1, version);
            return;
        }
        out.printf("解析版本低于 %d 的块：%,d 个，%d 段：%s%n", version, o.blocks(), o.ranges().size(), describe(o.ranges()));
        // 没限定区间、库里又一个新版本的块都没有：要删的就是全部，整表清空比按段删快得多（见 truncatePerBlockTables）
        boolean whole = from == 0 && to == null && !writer.hasBlocksAtOrAbove(version);
        if (dryRun) {
            out.println(whole ? "（--dry-run：没有删。库里的块全都过时，真跑时用 TRUNCATE 清空 blocks 和明细表，汇总表不动）"
                    : "（--dry-run：只列出来，没有删）");
            return;
        }
        Map<String, Long> deleted = whole ? writer.truncatePerBlockTables() : writer.uncommitOutdated(o);
        StringBuilder sb = new StringBuilder();
        deleted.forEach((t, n) -> sb.append(String.format("%n  %-22s %,d 行", t, n)));
        out.println((whole ? "✓ 库里的块全都过时，已清空（TRUNCATE）：" : "✓ 已撤销提交、删掉旧明细：") + sb);
        out.println("下一步：启动 sync，回填会从新往旧把这些块当缺口按新规则重写（这期间它们查不到，涉及的天的汇总写完后会重算）");
    }

    /** 段太多时只列前后几段。 */
    static String describe(List<long[]> ranges) {
        StringBuilder sb = new StringBuilder();
        int show = ranges.size() <= 6 ? ranges.size() : 3;
        for (int i = 0; i < show; i++) {
            sb.append(i == 0 ? "" : "、").append(range(ranges.get(i)));
        }
        if (show < ranges.size()) {
            sb.append(" … ");
            for (int i = ranges.size() - 3; i < ranges.size(); i++) {
                sb.append(i == ranges.size() - 3 ? "" : "、").append(range(ranges.get(i)));
            }
        }
        return sb.toString();
    }

    private static String range(long[] r) {
        return r[0] == r[1] ? String.format("%,d", r[0]) : String.format("%,d–%,d", r[0], r[1]);
    }
}
