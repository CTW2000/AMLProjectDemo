package com.amlproject.tron.store;

import com.amlproject.tron.extract.BlockExtraction;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.util.ArrayList;
import java.util.Collection;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.OptionalLong;
import java.util.Set;
import java.util.SortedSet;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.function.Consumer;
import java.util.stream.Collectors;

/**
 * 把解析结果写进 ClickHouse，保证<b>每个块只成功写一次</b>。
 *
 * <p>为什么要有这套纪律：ReplacingMergeTree 只在后台合并时才去重，合并之前重复的行都查得到；
 * 而汇总一旦重复累加就再也减不回去。所以不能指望数据库帮我们去重，要从写入顺序上保证不重复。
 *
 * <p>规则（一批 = 若干个块，一般连续）：
 * <ol>
 *   <li><b>先查哪些块已经提交</b>（blocks 表里有它）。已提交的跳过，永不重写，所以同一个块不会出现两个数据源的数据。</li>
 *   <li><b>再清残留</b>：没提交的块如果在明细表里已经有行，说明上次写到一半失败了（或者写入超时但服务器其实写进去了一部分），
 *       先把这些块在全部明细表里的行删掉。正常情况下查出来是 0，不删任何东西。</li>
 *   <li><b>写明细</b>：transactions、transfers（物化视图同时写 address_transfers）、4 张关系表、unparsed_logs。</li>
 *   <li><b>最后写 blocks</b>，这一步就是「提交」。只有前面全部成功才会走到这里。</li>
 * </ol>
 * 任何一步失败都直接抛异常，不在这里重试。调用方稍后用同一批块再调一次 {@link #write} 即可：第 2 步会把半截数据清掉。
 * 重试放在「批」这一层而不是 HTTP 这一层，是因为一条 INSERT 失败时可能已经部分提交，原样重发它会重复。
 *
 * <p>不变式：blocks 里有某个块 ⇒ 这个块的明细已经完整写入。
 *
 * <p><b>前提：同一个库同时只有一个写入者。</b>第 2 步分不清「上次失败的残留」和「另一个进程正在写的明细」。
 * 两个进程同时写同一个块，一个清残留后崩溃、另一个照常提交，就会留下明细是空的已提交块，之后永远被跳过。
 * 命令行入口用 {@link WriterLock} 保证这一点；在同一个进程里调用时，调用方自己保证各线程写的块不重叠。
 * 万一还是坏了，{@link DailyRollup} 汇总前会按 tx_count、transfer_count 核对出来。
 */
public final class ClickHouseWriter {

    private final ClickHouseClient ch;
    private final String source;
    private final Consumer<String> beforeInsert;

    /** 一次 write 的结果。 */
    public record Result(int written, int skipped, Map<Long, String> skippedFromOtherSource,
                         Map<String, Long> leftoversDeleted, int detailRows) {
    }

    /**
     * @param source 数据源名（节点地址的主机名），写进 blocks.source
     */
    public ClickHouseWriter(ClickHouseClient ch, String source) {
        this(ch, source, table -> { });
    }

    /** 测试用：每写一张表之前回调一次（参数是表名），在回调里抛异常可以模拟「写到一半崩了」。 */
    ClickHouseWriter(ClickHouseClient ch, String source, Consumer<String> beforeInsert) {
        if (source == null || source.isBlank()) {
            throw new IllegalArgumentException("数据源名不能为空");
        }
        this.ch = ch;
        this.source = source;
        this.beforeInsert = beforeInsert;
    }

    public Result write(List<BlockExtraction> batch) {
        if (batch.isEmpty()) {
            return new Result(0, 0, Map.of(), Map.of(), 0);
        }
        Set<Long> numbers = new HashSet<>();
        for (BlockExtraction b : batch) {
            if (!numbers.add(b.blockNumber())) {
                throw new IllegalArgumentException("同一批里块 " + b.blockNumber() + " 出现了两次");
            }
        }

        // 1. 已提交的块跳过
        Map<Long, String> committed = committedSources(numbers);
        List<BlockExtraction> todo = batch.stream().filter(b -> !committed.containsKey(b.blockNumber())).toList();
        Map<Long, String> otherSource = new TreeMap<>();
        committed.forEach((n, s) -> {
            if (!source.equals(s)) {
                otherSource.put(n, s);
            }
        });
        if (todo.isEmpty()) {
            return new Result(0, committed.size(), otherSource, Map.of(), 0);
        }
        List<Long> todoNumbers = todo.stream().map(BlockExtraction::blockNumber).toList();

        // 映射放在删残留之前：数据本身有问题（比如排序键重复）时直接失败，不去动数据库
        RowMapper.Rows rows = RowMapper.map(todo, source);

        // 2. 清残留
        long minSec = todo.stream().mapToLong(BlockExtraction::blockTimeMs).min().orElseThrow() / 1000;
        long maxSec = todo.stream().mapToLong(BlockExtraction::blockTimeMs).max().orElseThrow() / 1000;
        Map<String, Long> deleted = deleteLeftovers(todoNumbers, minSec, maxSec);

        // 3. 写明细
        for (Map.Entry<String, List<ObjectNode>> e : rows.detail().entrySet()) {
            if (!e.getValue().isEmpty()) {
                beforeInsert.accept(e.getKey());
                ch.insert(e.getKey(), e.getValue());
            }
        }

        // 4. 提交
        beforeInsert.accept("blocks");
        ch.insert("blocks", rows.blocks());
        return new Result(todo.size(), committed.size(), otherSource, deleted, rows.detailRowCount());
    }

    /**
     * 撤销这些块的提交：删掉它们在 blocks 里的行，它们就变回「没写过」，下一次 {@link #write} 会先清掉旧明细再重写。
     * 换数据源后整段重灌时用（例如从服务商换到自建节点：内部转账的编号跟着节点的内部交易列表走，两边不一样，
     * 必须整块换掉，不能混）。先撤提交再删明细：中途失败也只是多了「没提交的残留」，下次写入会清掉。
     *
     * <p>撤销后，涉及的那些天的日汇总会过期，rollup 能发现（块的提交时间晚于汇总计算时间）。
     */
    public void uncommit(Collection<Long> blockNumbers) {
        if (blockNumbers.isEmpty()) {
            return;
        }
        ch.delete("DELETE FROM " + table("blocks") + " WHERE block_number IN (" + list(blockNumbers) + ")");
    }

    /**
     * 按旧解析规则写的块：块数、连续段、出块时间范围。
     *
     * @param version 「旧」= 解析版本低于它
     * @param blocks  块数
     * @param ranges  连续段 [首块, 末块]（都含），升序
     * @param minSec  最早的出块时间（秒）
     * @param maxSec  最晚的出块时间（秒）
     */
    public record Outdated(int version, long blocks, List<long[]> ranges, long minSec, long maxSec) {
        public boolean isEmpty() {
            return blocks == 0;
        }
    }

    /**
     * [from, toExclusive) 里解析版本低于 version 的已提交块。同一个块合并前可能有两行（撤销后重写），
     * 只要有一行版本够新就不算旧：按块号分组取最大版本。
     */
    public Outdated outdated(int version, long from, long toExclusive) {
        String where = "block_number >= " + from + " AND block_number < " + toExclusive;
        String old = "SELECT block_number, min(block_time) AS t FROM " + table("blocks") + " WHERE " + where
                + " GROUP BY block_number HAVING max(extractor_version) < " + version;
        // 连续段：块号减去它在有序结果里的名次，同一段里这个差相同（经典的 gaps-and-islands 写法）
        List<long[]> ranges = new ArrayList<>();
        long blocks = 0;
        long minSec = Long.MAX_VALUE;
        long maxSec = Long.MIN_VALUE;
        for (JsonNode r : ch.query("SELECT min(block_number) AS lo, max(block_number) AS hi, count() AS n,"
                + " toUnixTimestamp(min(t)) AS t0, toUnixTimestamp(max(t)) AS t1 FROM ("
                + "SELECT block_number, t, block_number - row_number() OVER (ORDER BY block_number) AS grp FROM ("
                + old + ")) GROUP BY grp ORDER BY lo")) {
            ranges.add(new long[]{r.get("lo").asLong(), r.get("hi").asLong()});
            blocks += r.get("n").asLong();
            minSec = Math.min(minSec, r.get("t0").asLong());
            maxSec = Math.max(maxSec, r.get("t1").asLong());
        }
        return ranges.isEmpty() ? new Outdated(version, 0, List.of(), 0, 0)
                : new Outdated(version, blocks, ranges, minSec, maxSec);
    }

    /** 一条 DELETE 里最多放多少个连续段，免得语句太长。 */
    static final int RANGES_PER_DELETE = 500;

    /**
     * 解析规则升级后，把按旧规则写的块变回「没写过」：先撤销它们的提交（删 blocks 里的行），再一次性删掉它们在
     * 全部明细表里的行。之后回填扫到这些块会当成缺口、按新规则重写。
     *
     * <p>为什么不只撤销提交、让写入时逐批清残留：那样每批 100 块要发 9 条 DELETE，几十万块就是几万次删除
     * （每次都是 ClickHouse 的一个 mutation），重写会慢很多；这里每张表按连续段删一次。
     *
     * <p>顺序和 {@link #uncommit} 一样先撤提交再删明细：中途失败只会留下「没提交的残留」，写入时会被清掉，
     * 不会出现「已提交但明细被删了」的块。先删明细再撤提交就会出现。
     *
     * @return 每张表删掉的行数（含 blocks）
     */
    public Map<String, Long> uncommitOutdated(Outdated o) {
        Map<String, Long> deleted = new LinkedHashMap<>();
        if (o.isEmpty()) {
            return deleted;
        }
        String time = "block_time BETWEEN toDateTime(" + o.minSec() + ", 'UTC') AND toDateTime(" + o.maxSec() + ", 'UTC')";
        List<String> chunks = new ArrayList<>();
        for (int i = 0; i < o.ranges().size(); i += RANGES_PER_DELETE) {
            chunks.add(o.ranges().subList(i, Math.min(o.ranges().size(), i + RANGES_PER_DELETE)).stream()
                    .map(r -> "block_number BETWEEN " + r[0] + " AND " + r[1])
                    .collect(Collectors.joining(" OR ", "(", ")")));
        }
        List<String> tables = new ArrayList<>();
        tables.add("blocks");
        tables.addAll(RowMapper.DETAIL_TABLES);
        for (String t : tables) {
            long n = 0;
            for (String c : chunks) {
                n += ch.query("SELECT count() AS c FROM " + table(t) + " WHERE " + time + " AND " + c)
                        .get(0).get("c").asLong();
            }
            deleted.put(t, n);
        }
        // 1. 撤销提交。段内都是旧版本的块（新版本的块会把段切开），按版本再筛一次只是多一道保险
        for (String c : chunks) {
            ch.delete("DELETE FROM " + table("blocks") + " WHERE extractor_version < " + o.version() + " AND " + c);
        }
        // 2. 删明细：这些块已经不算提交了，它们的明细就是残留
        for (String t : RowMapper.DETAIL_TABLES) {
            if (deleted.get(t) > 0) {
                for (String c : chunks) {
                    ch.delete("DELETE FROM " + table(t) + " WHERE " + time + " AND " + c);
                }
            }
        }
        return deleted;
    }

    /** 库里有没有解析版本 ≥ version 的已提交块（哪怕只有一行）。 */
    public boolean hasBlocksAtOrAbove(int version) {
        return ch.queryLong("SELECT count() FROM " + table("blocks") + " WHERE extractor_version >= " + version) > 0;
    }

    /**
     * 库里已提交的块全都过时时，{@link #uncommitOutdated} 的替代：TRUNCATE 清空 blocks 和全部明细表。
     * 汇总表（address_daily、rollup_log）不动，日汇总按 ingested_at 发现这些天重写过，写全后会重算。
     *
     * <p>为什么不用 DELETE：轻量删除只写删除标记（2026-12-04 实测 800 万行的分片只新写 36 KB），但删掉的行
     * 一直占着盘，要等后台合并重写整个分片才释放；而且每个分片都要落几次盘，服务器那块慢盘上耗时看分片数。
     * TRUNCATE 直接扔掉分片，立刻释放（快照还硬链接着的除外）。
     *
     * <p>ClickHouse 默认不许 DROP / TRUNCATE 超过 50 GB 的表（max_table_size_to_drop），全量回填后 transactions
     * 一定超过，所以每条都在语句里把它设成 0（不限）。实测 25.8、26.8 上语句级设置都能覆盖它。
     *
     * <p>顺序同 {@link #uncommitOutdated}：先清 blocks（撤提交），再清明细；中途失败只留下没提交的残留。
     *
     * @return 每张表清空前的行数（含 blocks）
     */
    public Map<String, Long> truncatePerBlockTables() {
        List<String> tables = new ArrayList<>();
        tables.add("blocks");
        tables.addAll(RowMapper.DETAIL_TABLES);
        Map<String, Long> rows = new LinkedHashMap<>();
        for (String t : tables) {
            rows.put(t, ch.queryLong("SELECT count() FROM " + table(t)));
        }
        for (String t : tables) {
            ch.execute("TRUNCATE TABLE " + table(t) + " SETTINGS max_table_size_to_drop = 0");
        }
        return rows;
    }

    /** 一次最多查多大的块号区间：结果整个放在内存里，100 万个块号约几十 MB。 */
    public static final long MAX_RANGE = 1_000_000;

    /**
     * [from, toExclusive) 里已提交的块号（不管哪个数据源写的），升序。阶段 3 续跑、找缺口用。
     * 区间超过 {@link #MAX_RANGE} 时抛 IllegalArgumentException，请分段查。
     */
    public SortedSet<Long> committed(long from, long toExclusive) {
        if (from < 0 || toExclusive < from) {
            throw new IllegalArgumentException("区间不对: [" + from + ", " + toExclusive + ")");
        }
        if (toExclusive - from > MAX_RANGE) {
            throw new IllegalArgumentException("一次最多查 " + MAX_RANGE + " 个块号，实际 " + (toExclusive - from) + "，请分段");
        }
        SortedSet<Long> out = new TreeSet<>();
        if (from == toExclusive) {
            return out;
        }
        // DISTINCT：撤销提交后重写的块，合并前可能有两行
        for (JsonNode r : ch.query("SELECT DISTINCT block_number FROM " + table("blocks")
                + " WHERE block_number >= " + from + " AND block_number < " + toExclusive)) {
            out.add(r.get("block_number").asLong());
        }
        return out;
    }

    /** 已提交的最大块号；库里一个块都没有时为空。 */
    public OptionalLong maxCommitted() {
        JsonNode r = ch.query("SELECT maxOrNull(block_number) AS m FROM " + table("blocks")).get(0);
        return r.get("m").isNull() ? OptionalLong.empty() : OptionalLong.of(r.get("m").asLong());
    }

    /** 已提交的最小块号；库是空的时返回 empty。 */
    public OptionalLong minCommitted() {
        JsonNode r = ch.query("SELECT minOrNull(block_number) AS m FROM " + table("blocks")).get(0);
        return r.get("m").isNull() ? OptionalLong.empty() : OptionalLong.of(r.get("m").asLong());
    }

    /** 块号 → 写入它的数据源。 */
    private Map<Long, String> committedSources(Collection<Long> numbers) {
        Map<Long, String> out = new LinkedHashMap<>();
        for (JsonNode r : ch.query("SELECT block_number, any(source) AS source FROM " + table("blocks")
                + " WHERE block_number IN (" + list(numbers) + ") GROUP BY block_number")) {
            out.put(r.get("block_number").asLong(), r.get("source").asText());
        }
        return out;
    }

    /**
     * 查没提交的块在各明细表里有没有残留，有就删掉。返回 表名 → 删掉的行数（只列有残留的表）。
     * 条件里带上出块时间范围，ClickHouse 只看对应月份的分区；按地址排序的表再靠 block_number 的 minmax 索引跳过无关数据。
     */
    private Map<String, Long> deleteLeftovers(List<Long> uncommitted, long minSec, long maxSec) {
        String in = "block_time BETWEEN toDateTime(" + minSec + ", 'UTC') AND toDateTime(" + maxSec + ", 'UTC')"
                + " AND block_number IN (" + list(uncommitted) + ")";
        List<String> parts = new ArrayList<>();
        for (String t : RowMapper.DETAIL_TABLES) {
            parts.add("SELECT '" + t + "' AS t, count() AS c FROM " + table(t) + " WHERE " + in);
        }
        Map<String, Long> found = new LinkedHashMap<>();
        for (JsonNode r : ch.query(String.join(" UNION ALL ", parts))) {
            long c = r.get("c").asLong();
            if (c > 0) {
                found.put(r.get("t").asText(), c);
            }
        }
        for (String t : found.keySet()) {
            ch.delete("DELETE FROM " + table(t) + " WHERE " + in);
        }
        return found;
    }

    private String table(String name) {
        return ch.database() + "." + name;
    }

    private static String list(Collection<Long> numbers) {
        return numbers.stream().map(String::valueOf).collect(Collectors.joining(","));
    }
}
