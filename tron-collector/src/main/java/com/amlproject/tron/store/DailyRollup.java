package com.amlproject.tron.store;

import com.fasterxml.jackson.databind.JsonNode;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;

/**
 * 日汇总 address_daily：一天（UTC）的块全部写完后，从 address_transfers 重算这一天。
 *
 * <p>为什么不用计划初稿里的「物化视图实时累加」：物化视图在插入时就累加了，同一个块万一写了两次，
 * 明细表合并后会去重，汇总却已经加了两遍、再也减不回去（实测见阶段 2 文档）。
 * 改成「从去重后的明细重算这一天，写入新结果后删掉这一天的旧结果」，重跑多少次结果都一样。
 * 代价：汇总只有完整的天，当天的数据要直接查明细；重算的那一小会儿，不加 FINAL 的查询会同时看到新旧两份。
 *
 * <p>什么时候要重算：从没算过；这一天有块在上次计算开始之后才提交（换数据源重灌过）；
 * 或者这一天已提交的块数和上次计算覆盖的块数对不上（有块被撤销提交、还没重写）。见 {@link #staleDays}。
 * 计算时间取计算<b>开始</b>的时刻，用 ClickHouse 自己的时钟，和 blocks.ingested_at 是同一个钟。
 */
public final class DailyRollup {

    private final ClickHouseClient ch;

    public DailyRollup(ClickHouseClient ch) {
        this.ch = ch;
    }

    /** 一次重算的结果。 */
    public record Result(LocalDate day, long rows, long firstBlock, long lastBlock) {
    }

    /** 这一天覆盖的块号范围；块没写全时为空，并说明原因。 */
    public record Coverage(LocalDate day, long firstBlock, long lastBlock, String missingReason) {
        public boolean complete() {
            return missingReason == null;
        }
    }

    /**
     * 判断一天的块是不是都已提交：前一天的最后一个块、后一天的第一个块都已入库，而且两者之间的块一个不缺。
     * 只有这样才知道「这一天的块就是这些，没有别的了」。
     */
    public Coverage coverage(LocalDate day) {
        String start = dayStart(day);
        String end = dayStart(day.plusDays(1));
        JsonNode r = ch.query("SELECT"
                + " (SELECT maxOrNull(block_number) FROM " + t("blocks") + " WHERE block_time < " + start + ") AS lo,"
                + " (SELECT minOrNull(block_number) FROM " + t("blocks") + " WHERE block_time >= " + end + ") AS hi").get(0);
        if (r.get("lo").isNull()) {
            return new Coverage(day, 0, 0, "前一天的最后一个块还没入库，无法确认这一天从哪个块开始");
        }
        if (r.get("hi").isNull()) {
            return new Coverage(day, 0, 0, "后一天的第一个块还没入库，这一天可能还没写完");
        }
        long lo = r.get("lo").asLong();
        long hi = r.get("hi").asLong();
        long expected = hi - lo - 1;
        long have = ch.queryLong("SELECT uniqExact(block_number) FROM " + t("blocks")
                + " WHERE block_number > " + lo + " AND block_number < " + hi);
        if (have != expected) {
            return new Coverage(day, lo + 1, hi - 1, String.format("块 %,d – %,d 应有 %,d 个，只提交了 %,d 个",
                    lo + 1, hi - 1, expected, have));
        }
        String broken = brokenBlocks(lo, hi);
        if (broken != null) {
            return new Coverage(day, lo + 1, hi - 1, broken);
        }
        return new Coverage(day, lo + 1, hi - 1, null);
    }

    /**
     * 核对提交标记说的是真话：每个已提交的块，transactions、transfers 里的行数（按排序键去重）要等于 blocks 里记的
     * tx_count、transfer_count。对不上说明这个块被两个写入者撞坏了（或提交后明细被删），不能拿它汇总。
     * 返回前几个坏块的说明；都对得上时返回 null。
     */
    private String brokenBlocks(long lo, long hi) {
        String range = "block_number > " + lo + " AND block_number < " + hi;
        List<JsonNode> bad = ch.query("SELECT b.block_number AS n, b.tx_count AS tx_expected, t.c AS tx_found,"
                + " b.transfer_count AS tr_expected, f.c AS tr_found FROM"
                + " (SELECT block_number, any(tx_count) AS tx_count, any(transfer_count) AS transfer_count FROM "
                + t("blocks") + " WHERE " + range + " GROUP BY block_number) AS b"
                + " LEFT JOIN (SELECT block_number, uniqExact(tx_index) AS c FROM " + t("transactions")
                + " WHERE " + range + " GROUP BY block_number) AS t ON b.block_number = t.block_number"
                + " LEFT JOIN (SELECT block_number, uniqExact(tx_index, transfer_type, log_index) AS c FROM "
                + t("transfers") + " WHERE " + range + " GROUP BY block_number) AS f ON b.block_number = f.block_number"
                + " WHERE b.tx_count != t.c OR b.transfer_count != f.c ORDER BY n LIMIT 5");
        if (bad.isEmpty()) {
            return null;
        }
        StringBuilder sb = new StringBuilder("有已提交的块明细对不上（可能被两个写入者同时写坏了，要用 --reingest 重写）：");
        for (JsonNode r : bad) {
            sb.append(String.format(" 块 %,d 交易应有 %d 行、实有 %d 行，转账应有 %d 行、实有 %d 行；",
                    r.get("n").asLong(), r.get("tx_expected").asLong(), r.get("tx_found").asLong(),
                    r.get("tr_expected").asLong(), r.get("tr_found").asLong()));
        }
        return sb.toString();
    }

    /** 重算一天。块没写全时抛 IllegalStateException，不写任何东西。 */
    public Result rollup(LocalDate day) {
        Coverage c = coverage(day);
        if (!c.complete()) {
            throw new IllegalStateException(day + " 不能汇总：" + c.missingReason());
        }
        // 先记下开始时刻：之后才提交的块，提交时间一定晚于它，下次能发现这一天要重算
        String computedAt = ch.query("SELECT toString(now64(3, 'UTC')) AS t").get(0).get("t").asText();
        String start = dayStart(day);
        String end = dayStart(day.plusDays(1));
        // 先写新的，再删旧的：INSERT 失败时旧结果原样留着，不会出现「这一天被删空、又不算过期」。
        // FINAL：合并前同一笔转账可能有两行键相同的副本（客户端超时后服务端仍写完那条 INSERT），FINAL 让每个排序键只算一次。
        // 代价是读的时候现场合并，按月分区要扫整个月；阶段 3 数据量上来后要实测耗时。
        ch.execute("INSERT INTO " + t("address_daily")
                + " (address, token, day, in_count, out_count, in_amount_raw, out_amount_raw, counterparties,"
                + " first_time, last_time, computed_at)"
                + " SELECT address, token, toDate(block_time) AS day,"
                + " countIf(direction = 1), countIf(direction = -1),"
                + " sumIf(amount_raw, direction = 1), sumIf(amount_raw, direction = -1),"
                + " uniqState(counterparty), min(block_time), max(block_time),"
                + " toDateTime64('" + computedAt + "', 3, 'UTC')"
                + " FROM " + t("address_transfers") + " FINAL"
                + " WHERE block_time >= " + start + " AND block_time < " + end
                + " GROUP BY address, token, day");
        String older = "day = '" + day + "' AND computed_at < toDateTime64('" + computedAt + "', 3, 'UTC')";
        if (ch.queryLong("SELECT count() FROM " + t("address_daily") + " WHERE " + older) > 0) {
            ch.delete("DELETE FROM " + t("address_daily") + " WHERE " + older);
        }
        long rows = ch.queryLong("SELECT count() FROM " + t("address_daily") + " WHERE day = '" + day + "'");
        ch.execute("INSERT INTO " + t("rollup_log") + " (day, computed_at, first_block, last_block, rows_written)"
                + " VALUES ('" + day + "', toDateTime64('" + computedAt + "', 3, 'UTC'), " + c.firstBlock() + ", "
                + c.lastBlock() + ", " + rows + ")");
        return new Result(day, rows, c.firstBlock(), c.lastBlock());
    }

    /**
     * 要重算的天，按日期排序。不检查是否写全（交给 {@link #coverage}）。三种情况：
     * <ul>
     *   <li>有块入库，但从没汇总过；</li>
     *   <li>上次计算开始之后又有块提交（换数据源重灌过）；</li>
     *   <li>上次计算之后有块被撤销提交、还没重写（--reingest 写到一半失败）：这一天已提交的块数，
     *       和上次计算覆盖的块数（rollup_log 记的起止块号）对不上。整天都撤销了时 blocks 里已经没有这一天，
     *       所以从 rollup_log 这边也要能列出来（FULL JOIN）。这种天通常还没写全，rollup 会跳过它并说出原因。</li>
     * </ul>
     * 块数用 groupBitmap（精确的去重计数）：合并前 blocks 里同一个块可能有两行，不能算成变动。
     * 不用 uniqExact：它把全部块号放进哈希表，八千万块（TRON 全部历史）实测一次要 1.37 GB 内存，而这个查询同步时每小时跑一次；
     * 块号是连续整数，位图只要约 42 MB。也不用 count() FINAL：未合并的分片多时实测要 450–640 MB。
     */
    public List<LocalDate> staleDays() {
        List<LocalDate> days = new ArrayList<>();
        for (JsonNode r : ch.query("SELECT toString(if(b.day IS NULL, r.day, b.day)) AS d FROM"
                + " (SELECT toDate(block_time) AS day, max(ingested_at) AS last_ingest,"
                + " groupBitmap(block_number) AS committed FROM " + t("blocks") + " GROUP BY day) AS b"
                + " FULL OUTER JOIN (SELECT day, max(computed_at) AS computed,"
                + " argMax(last_block - first_block + 1, computed_at) AS covered FROM " + t("rollup_log")
                + " GROUP BY day) AS r ON b.day = r.day"
                + " WHERE r.computed IS NULL OR b.day IS NULL OR b.last_ingest >= r.computed OR b.committed != r.covered"
                + " ORDER BY d SETTINGS join_use_nulls = 1")) {
            days.add(LocalDate.parse(r.get("d").asText()));
        }
        return days;
    }

    private static String dayStart(LocalDate day) {
        return "toDateTime('" + day + " 00:00:00', 'UTC')";
    }

    private String t(String name) {
        return ch.database() + "." + name;
    }
}
