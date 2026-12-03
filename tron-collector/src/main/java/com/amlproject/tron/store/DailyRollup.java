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
 * 改成「先删这一天，再从去重后的明细算这一天」，重跑多少次结果都一样。代价：汇总只有完整的天，当天的数据要直接查明细。
 *
 * <p>什么时候要重算：从没算过，或者这一天有块在上次计算开始之后才提交（换数据源重灌过）。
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
        return new Coverage(day, lo + 1, hi - 1, null);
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
        if (ch.queryLong("SELECT count() FROM " + t("address_daily") + " WHERE day = '" + day + "'") > 0) {
            ch.delete("DELETE FROM " + t("address_daily") + " WHERE day = '" + day + "'");
        }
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
        long rows = ch.queryLong("SELECT count() FROM " + t("address_daily") + " WHERE day = '" + day + "'");
        ch.execute("INSERT INTO " + t("rollup_log") + " (day, computed_at, first_block, last_block, rows_written)"
                + " VALUES ('" + day + "', toDateTime64('" + computedAt + "', 3, 'UTC'), " + c.firstBlock() + ", "
                + c.lastBlock() + ", " + rows + ")");
        return new Result(day, rows, c.firstBlock(), c.lastBlock());
    }

    /**
     * 有块入库、但从没汇总过或汇总已过期的天，按日期排序。不检查是否写全（交给 {@link #coverage}）。
     */
    public List<LocalDate> staleDays() {
        List<LocalDate> days = new ArrayList<>();
        for (JsonNode r : ch.query("SELECT toString(b.day) AS day FROM"
                + " (SELECT toDate(block_time) AS day, max(ingested_at) AS last_ingest FROM " + t("blocks")
                + " GROUP BY day) AS b"
                + " LEFT JOIN (SELECT day, max(computed_at) AS computed FROM " + t("rollup_log") + " GROUP BY day) AS r"
                + " ON b.day = r.day"
                + " WHERE r.computed IS NULL OR b.last_ingest >= r.computed"
                + " ORDER BY b.day SETTINGS join_use_nulls = 1")) {
            days.add(LocalDate.parse(r.get("day").asText()));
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
