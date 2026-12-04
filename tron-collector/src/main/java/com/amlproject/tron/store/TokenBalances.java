package com.amlproject.tron.store;

import com.amlproject.tron.address.TronAddress;
import com.amlproject.tron.extract.KnownTokens;
import com.fasterxml.jackson.databind.JsonNode;

import java.math.BigDecimal;
import java.math.BigInteger;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/**
 * 按地址算 TRC20 代币的余额：某个块、某个时刻，或者一段时间里每天（UTC）的收盘余额。只用库里已存的数据，不连节点。
 *
 * <p>做法是从代币上线的块开始，把这个地址的转入、转出全部相加（业内也是这么做的，TRON 没有能查历史余额的归档节点）。
 * 有三处不能只看 Transfer 事件：
 * <ul>
 *   <li>创建合约时构造函数直接给创建者记了初始发行，没有发事件（USDT：10 USDT）。</li>
 *   <li>USDT 销毁黑名单地址的资金只发 DestroyedBlackFunds，不发 Transfer，要从 usdt_blacklist_events 里扣掉。</li>
 *   <li>增发、赎回在 TRON 的 USDT 上会同时发「零地址转出 / 转入零地址」的 Transfer（实测），不用另算；
 *       所以零地址算出来是负数，绝对值 = 累计增发 − 累计赎回，这是正常的。</li>
 * </ul>
 *
 * <p><b>数据要全才给数</b>：从代币上线的块到要查的块，中间一个块都不能缺，否则缺的那段会被当成 0，悄悄算错。
 * 查之前核对 blocks 里这一段的块数，查完再核对一次（块数和最晚的提交时间都没变）：
 * 中间有人跑 ingest --reingest 撤销、重写了某个块时，明细可能读到一半，这次结果不可信。
 * 只读，不拿写入锁，可以和 sync 同时跑（sync 只会在缺口处提交新块，而有缺口时根本不会算）。
 *
 * <p>已知不查的：已提交的块明细被两个写入者撞坏（rollup 会按天核对行数，这里全历史核对太贵）。
 * 销毁对账（{@link #checkDestroyed}）能抽查出这类问题。
 */
public final class TokenBalances {

    /**
     * 一种代币。
     *
     * @param createdBlock          合约创建的块：之前余额都是 0
     * @param creator               创建者：构造函数给它记了初始发行
     * @param initialSupply         构造函数记的初始发行（原始整数），没有对应事件
     * @param subtractUsdtDestroyed 是否扣掉 usdt_blacklist_events 里的销毁金额（只有 USDT）
     */
    public record Token(String symbol, String contract, int decimals, long createdBlock, String creator,
                        BigInteger initialSupply, boolean subtractUsdtDestroyed) {
    }

    /**
     * USDT。2026-12-04 用 TronGrid 查的创建交易 3b27180746e68744e5e2e981ae6fa54d502f2aa6e18b8a98824fd1a69069d55a：
     * 块 8,418,292（2019-04-16 07:43:48 UTC），没有日志；构造函数参数 _initialSupply = 10,000,000（10 USDT）。
     * 合约的第一条事件在块 8,418,440，是创建者转出 0.1 USDT：不加初始发行，创建者从这里起就是负数。
     */
    public static final Token USDT = new Token("USDT", KnownTokens.USDT, KnownTokens.USDT_DECIMALS, 8_418_292L,
            "THPvaUhoh2Qn2y9THCZML3H815hhFhn5YC", BigInteger.valueOf(10_000_000), true);

    /** 零地址。增发记成从它转出、赎回记成转给它，所以它的余额是负数。 */
    public static final String ZERO_ADDRESS = "T9yD14Nj9j7xAB4dbGeiX9h8unkKHxuWwb";

    /** 数据不全，算不了（或者算的过程中数据变了）。调用方应拒绝给出余额，并把原因告诉用户。 */
    public static final class MissingDataException extends RuntimeException {
        public MissingDataException(String message) {
            super(message);
        }
    }

    /**
     * 一个地址在块 block 执行完之后的余额。
     *
     * @param blockTime 块的出块时间；块在代币上线之前（余额必然是 0）时为 null
     * @param destroyed 其中被 Tether 销毁的黑名单资金（已经扣掉了）
     */
    public record Balance(String address, long block, Instant blockTime, BigInteger raw, BigInteger destroyed) {
    }

    /** 一天（UTC）的收盘余额：这一天最后一个块执行完之后。 */
    public record Day(LocalDate day, BigInteger closing) {
    }

    /** 一条对不上的销毁记录。 */
    public record Mismatch(String address, long block, String txHash, BigInteger destroyed, BigInteger computed) {
    }

    /**
     * 销毁对账的结果。
     *
     * @param checkedThrough 从代币上线起连续入库到这个块；之后的销毁事件跳过。一个都没有时小于上线的块
     */
    public record DestroyCheck(int matched, List<Mismatch> mismatches, int skipped, long checkedThrough) {
    }

    private static final String FINAL_SETTINGS = " SETTINGS do_not_merge_across_partitions_select_final = 1";

    private final ClickHouseClient ch;
    private final Token token;
    private final Runnable betweenChecks;

    public TokenBalances(ClickHouseClient ch, Token token) {
        this(ch, token, () -> { });
    }

    /** 测试用：前后两次核对之间回调一次，模拟查询过程中有人重写数据。 */
    TokenBalances(ClickHouseClient ch, Token token, Runnable betweenChecks) {
        this.ch = ch;
        this.token = token;
        this.betweenChecks = betweenChecks;
    }

    public Token token() {
        return token;
    }

    /** 库里最新的块。库是空的时抛 {@link MissingDataException}。 */
    public long latestBlock() {
        JsonNode r = ch.query("SELECT maxOrNull(block_number) AS n FROM " + t("blocks")).get(0);
        if (r.get("n").isNull()) {
            throw new MissingDataException("库里还没有任何块");
        }
        return r.get("n").asLong();
    }

    /**
     * 时刻 at 的余额对应哪个块：at 之前（含）的最后一个块。
     * 要靠「at 之后的第一个块已经入库」才能确定 at 之前没有更晚的块了，所以库里还没有 at 之后的块时抛 {@link MissingDataException}。
     * 返回的块本身不一定已入库，{@link #at} 会核对。
     */
    public long lastBlockAtOrBefore(Instant at) {
        // block_time 精确到秒：block_time > at 等价于 block_time > at 向下取整到秒。
        // DateTime 只能表示 1970 – 2106 年。26.8、25.8 实测会把超出的值截到边上；这里先截好，不依赖版本行为
        long second = Math.clamp(at.getEpochSecond(), 0L, 4_294_967_295L);
        JsonNode r = ch.query("SELECT minOrNull(block_number) AS n FROM " + t("blocks")
                + " WHERE block_time > toDateTime(" + second + ", 'UTC')").get(0);
        if (r.get("n").isNull()) {
            long latest = latestBlock();
            throw new MissingDataException(String.format("库里最新的块是 %,d（%s），还没有 %s 之后的块，"
                    + "不能确定那一刻之前的块都已入库", latest, blockTime(latest), at));
        }
        return r.get("n").asLong() - 1;
    }

    /** 地址在块 block 执行完之后的余额。从代币上线到 block 有块没入库时抛 {@link MissingDataException}。 */
    public Balance at(String address, long block) {
        requireAddress(address);
        if (block < token.createdBlock()) {
            return new Balance(address, block, null, BigInteger.ZERO, BigInteger.ZERO);
        }
        Snapshot before = requireComplete(token.createdBlock(), block);
        betweenChecks.run();
        String upTo = "block_number <= " + block;
        BigInteger destroyed = destroyed(address, upTo);
        BigInteger raw = initial(address).add(transfers(address, upTo)).subtract(destroyed);
        requireUnchanged(before);
        return new Balance(address, block, blockTime(block), raw, destroyed);
    }

    /**
     * from 到 to 每天（UTC）的收盘余额。to 那一天要已经写完（库里有下一天的块），
     * 从代币上线到 to 那天的最后一个块不能缺块，否则抛 {@link MissingDataException}。
     */
    public List<Day> daily(String address, LocalDate from, LocalDate to) {
        requireAddress(address);
        if (from.isAfter(to)) {
            throw new IllegalArgumentException("开始日期 " + from + " 晚于结束日期 " + to);
        }
        long end = lastBlockAtOrBefore(to.plusDays(1).atStartOfDay().toInstant(ZoneOffset.UTC).minusSeconds(1));
        Map<LocalDate, BigInteger> change = new TreeMap<>();
        if (end >= token.createdBlock()) {
            Snapshot before = requireComplete(token.createdBlock(), end);
            betweenChecks.run();
            String upTo = " AND block_number <= " + end;
            for (JsonNode r : ch.query("SELECT toString(toDate(block_time, 'UTC')) AS d,"
                    + " toString(sum(toInt256(amount_raw) * direction)) AS net FROM " + t("address_transfers") + " FINAL"
                    + " WHERE " + transfersOf(address) + upTo + " GROUP BY d" + FINAL_SETTINGS)) {
                change.merge(LocalDate.parse(r.get("d").asText()), new BigInteger(r.get("net").asText()), BigInteger::add);
            }
            if (token.subtractUsdtDestroyed()) {
                for (JsonNode r : ch.query("SELECT toString(toDate(block_time, 'UTC')) AS d,"
                        + " toString(sum(amount_raw)) AS amount FROM " + t("usdt_blacklist_events") + " FINAL"
                        + " WHERE " + destroyedOf(address) + upTo + " GROUP BY d" + FINAL_SETTINGS)) {
                    change.merge(LocalDate.parse(r.get("d").asText()), new BigInteger(r.get("amount").asText()).negate(),
                            BigInteger::add);
                }
            }
            if (address.equals(token.creator())) {
                change.merge(LocalDate.ofInstant(blockTime(token.createdBlock()), ZoneOffset.UTC), token.initialSupply(),
                        BigInteger::add);
            }
            requireUnchanged(before);
        }
        BigInteger balance = BigInteger.ZERO;
        for (Map.Entry<LocalDate, BigInteger> e : change.entrySet()) {
            if (e.getKey().isBefore(from)) {
                balance = balance.add(e.getValue());
            }
        }
        List<Day> days = new ArrayList<>();
        for (LocalDate d = from; !d.isAfter(to); d = d.plusDays(1)) {
            balance = balance.add(change.getOrDefault(d, BigInteger.ZERO));
            days.add(new Day(d, balance));
        }
        return days;
    }

    /**
     * 销毁对账：DestroyedBlackFunds 带的金额就是销毁前一刻这个地址的真实余额（合约把余额整个清零），
     * 所以它必须等于我们从流水算出的、这条事件之前的余额。对不上说明数据缺了或者算错了。
     * 只核对从代币上线起连续入库的那一段里的事件，之后的跳过。address 为 null 时核对所有地址。
     */
    public DestroyCheck checkDestroyed(String address) {
        if (address != null) {
            requireAddress(address);
        }
        if (!token.subtractUsdtDestroyed()) {
            throw new IllegalArgumentException(token.symbol() + " 没有黑名单销毁事件");
        }
        List<JsonNode> events = ch.query("SELECT block_number, tx_index, log_index, tx_hash, address,"
                + " toString(amount_raw) AS amount FROM " + t("usdt_blacklist_events") + " FINAL"
                + " WHERE event_type = 'destroyed'" + (address == null ? "" : " AND address = '" + address + "'")
                + " ORDER BY block_number, tx_index, log_index" + FINAL_SETTINGS);
        long created = token.createdBlock();
        if (events.isEmpty()) {
            return new DestroyCheck(0, List.of(), 0, created - 1);
        }
        long last = events.get(events.size() - 1).get("block_number").asLong();
        long missing = firstMissing(created, last);
        long through = missing < 0 ? last : missing - 1;
        Snapshot before = through >= created ? snapshot(created, through) : null;
        betweenChecks.run();
        int matched = 0;
        int skipped = 0;
        List<Mismatch> mismatches = new ArrayList<>();
        for (JsonNode e : events) {
            long n = e.get("block_number").asLong();
            if (n > through || n < created) {
                skipped++;
                continue;
            }
            String who = e.get("address").asText();
            // 这条事件之前：更早的块，或同一块里更早的交易、同一交易里更早的日志
            String earlier = "block_number <= " + n + " AND (block_number, tx_index, log_index) < (" + n + ", "
                    + e.get("tx_index").asLong() + ", " + e.get("log_index").asLong() + ")";
            BigInteger computed = initial(who).add(transfers(who, earlier)).subtract(destroyed(who, earlier));
            BigInteger amount = new BigInteger(e.get("amount").asText());
            if (computed.equals(amount)) {
                matched++;
            } else {
                mismatches.add(new Mismatch(who, n, e.get("tx_hash").asText(), amount, computed));
            }
        }
        if (before != null) {
            requireUnchanged(before);
        }
        return new DestroyCheck(matched, mismatches, skipped, through);
    }

    /**
     * [from, to] 里第一个没入库的块；全部入库时返回 -1。
     * 先数整段，不全再二分：每次只数一半，扫的总行数约为整段的两倍。块数用 groupBitmap（精确去重，合并前的重复行只算一次）。
     */
    long firstMissing(long from, long to) {
        if (to < from) {
            return -1;
        }
        if (committedCount(from, to) == to - from + 1) {
            return -1;
        }
        // 不变式：[from, lo) 全部入库，[lo, hi] 里有缺的
        long lo = from;
        long hi = to;
        while (lo < hi) {
            long mid = lo + (hi - lo) / 2;
            if (committedCount(lo, mid) < mid - lo + 1) {
                hi = mid;
            } else {
                lo = mid + 1;
            }
        }
        return lo;
    }

    /** 金额按代币精度显示，带千分位，如 1,910.000000。 */
    public static String format(BigInteger raw, int decimals) {
        return String.format("%,." + decimals + "f", new BigDecimal(raw, decimals));
    }

    // ---------------------------------------------------------------- 内部

    /** 一段块的状态：入库的块数，最晚的提交时间。查询前后各取一次，不变才说明这段数据在查询期间没被改写。 */
    private record Snapshot(long from, long to, long count, String lastIngest) {
    }

    private Snapshot snapshot(long from, long to) {
        JsonNode r = ch.query("SELECT groupBitmap(block_number) AS n, toString(max(ingested_at)) AS last FROM "
                + t("blocks") + " WHERE block_number >= " + from + " AND block_number <= " + to).get(0);
        return new Snapshot(from, to, r.get("n").asLong(), r.get("last").asText());
    }

    private Snapshot requireComplete(long from, long to) {
        Snapshot s = snapshot(from, to);
        long expected = to - from + 1;
        if (s.count() != expected) {
            long missing = firstMissing(from, to);
            JsonNode next = ch.query("SELECT minOrNull(block_number) AS n FROM " + t("blocks")
                    + " WHERE block_number > " + missing).get(0);
            throw new MissingDataException(String.format("%s 从块 %,d 上线，算到块 %,d 要求中间的块全部入库；"
                            + "但块 %,d 还没入库（这一段应有 %,d 个块，已入库 %,d 个）。%s",
                    token.symbol(), from, to, missing, expected, s.count(),
                    next.get("n").isNull() ? "库里没有更晚的块了"
                            : String.format("下一个已入库的块是 %,d", next.get("n").asLong())));
        }
        return s;
    }

    private void requireUnchanged(Snapshot before) {
        Snapshot after = snapshot(before.from(), before.to());
        if (!after.equals(before)) {
            throw new MissingDataException(String.format("查询期间块 %,d – %,d 里有块被撤销或重写了"
                    + "（可能有人在跑 ingest --reingest），这次的结果不可信，等它跑完再查", before.from(), before.to()));
        }
    }

    private long committedCount(long from, long to) {
        return ch.queryLong("SELECT groupBitmap(block_number) FROM " + t("blocks")
                + " WHERE block_number >= " + from + " AND block_number <= " + to);
    }

    private BigInteger transfers(String address, String where) {
        // FINAL：合并前同一笔转账可能有排序键相同的两行。重复行一定在同一个块、同一个月份分区里，
        // 所以只在分区内去重（do_not_merge_across_partitions_select_final），结果不变，实测快约 20 倍
        return bigInteger("SELECT toString(sum(toInt256(amount_raw) * direction)) FROM " + t("address_transfers")
                + " FINAL WHERE " + transfersOf(address) + " AND " + where + FINAL_SETTINGS);
    }

    private BigInteger destroyed(String address, String where) {
        if (!token.subtractUsdtDestroyed()) {
            return BigInteger.ZERO;
        }
        return bigInteger("SELECT toString(sum(amount_raw)) FROM " + t("usdt_blacklist_events")
                + " FINAL WHERE " + destroyedOf(address) + " AND " + where + FINAL_SETTINGS);
    }

    private String transfersOf(String address) {
        return "address = '" + address + "' AND token = '" + token.contract() + "' AND transfer_type = 'trc20'";
    }

    private static String destroyedOf(String address) {
        return "address = '" + address + "' AND event_type = 'destroyed'";
    }

    private BigInteger initial(String address) {
        return address.equals(token.creator()) ? token.initialSupply() : BigInteger.ZERO;
    }

    private BigInteger bigInteger(String sql) {
        List<JsonNode> rows = ch.query(sql);
        return rows.isEmpty() ? BigInteger.ZERO : new BigInteger(rows.get(0).elements().next().asText());
    }

    private Instant blockTime(long block) {
        JsonNode r = ch.query("SELECT toUnixTimestamp(any(block_time)) AS t FROM " + t("blocks")
                + " WHERE block_number = " + block).get(0);
        return Instant.ofEpochSecond(r.get("t").asLong());
    }

    /** 地址会拼进 SQL：只接受合法的 Base58 地址（字符集里没有引号、反斜杠）。 */
    private static void requireAddress(String address) {
        if (address == null || !TronAddress.isValidBase58(address)) {
            throw new IllegalArgumentException("不是合法的 TRON 地址（T 开头的 Base58）: " + address);
        }
    }

    private String t(String name) {
        return ch.database() + "." + name;
    }
}
