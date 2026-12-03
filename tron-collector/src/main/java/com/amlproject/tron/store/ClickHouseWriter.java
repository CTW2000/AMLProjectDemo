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
import java.util.Set;
import java.util.TreeMap;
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
