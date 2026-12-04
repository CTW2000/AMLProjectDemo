package com.amlproject.tron.store;

import com.amlproject.tron.address.TronAddress;
import com.amlproject.tron.extract.BlockExtraction;
import com.amlproject.tron.extract.KnownTokens;
import com.amlproject.tron.extract.Transfer;
import com.amlproject.tron.extract.TransferType;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import static com.amlproject.tron.store.StoreFixtures.A;
import static com.amlproject.tron.store.StoreFixtures.B;
import static com.amlproject.tron.store.StoreFixtures.block;
import static com.amlproject.tron.store.StoreFixtures.destroyed;
import static com.amlproject.tron.store.StoreFixtures.trc20;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 余额查询，连真的 ClickHouse（设置 CLICKHOUSE_URL 才运行，见 {@link ClickHouseIntegrationTest} 的类注释）。
 *
 * <p>测试用的代币就是 USDT 合约，但把「上线的块」设成 100、创建者设成 A、初始发行 10，这样 8 个合成块就够从上线写到最后。
 * <pre>
 *   块   时间（UTC）              内容
 *   100  12-01 23:59:54          上线（A 凭空有 10，没有事件）；A → B 3
 *   101  12-01 23:59:57          空块
 *   102  12-02 00:00:00          B → E 1
 *   103  12-02 17:00:00          E → B 1         东八区已经是 12-03 01:00：按服务器时区切天会算错
 *   104  12-03 01:00:00          销毁 B 的 3；同块 A → B 1000 TRX（不是 USDT，不能算进来）
 *   105  12-05 00:00:00          A → B 5         12-04 一个块都没有，收盘余额要沿用前一天
 *   106  12-05 00:00:03          B → B 2（自己转自己）；另一个代币 A → B 100（不能算进来）
 *   107  12-06 00:00:00          空块：有了它，才能确认 12-05 这一天写完了
 * </pre>
 */
@EnabledIfEnvironmentVariable(named = "CLICKHOUSE_URL", matches = ".+")
class TokenBalancesIntegrationTest {

    static final long DAY_MS = 86_400_000L;
    static final long HOUR_MS = 3_600_000L;
    /** 2026-12-02 00:00:00 UTC。 */
    static final long D = Instant.parse("2026-12-02T00:00:00Z").toEpochMilli();
    static final String E = TronAddress.hexToBase58("41" + "11".repeat(20));
    static final String OTHER_TOKEN = TronAddress.hexToBase58("41" + "22".repeat(20));
    static final String USDT = KnownTokens.USDT;
    static final TokenBalances.Token TOKEN = new TokenBalances.Token("USDT", USDT, 6, 100, A, BigInteger.TEN, true);

    ClickHouseClient ch;
    ClickHouseWriter writer;

    @BeforeEach
    void createDatabase() {
        String url = System.getenv("CLICKHOUSE_URL");
        String user = Optional.ofNullable(System.getenv("CLICKHOUSE_USER")).orElse("default");
        String db = "tron_test_" + UUID.randomUUID().toString().replace("-", "").substring(0, 12);
        ch = new ClickHouseClient(new ClickHouseClient.Settings(url, user, System.getenv("CLICKHOUSE_PASSWORD"), db,
                Duration.ofSeconds(10), Duration.ofSeconds(120)));
        Schema.apply(ch);
        writer = new ClickHouseWriter(ch, "test");
    }

    @AfterEach
    void dropDatabase() {
        ch.execute("DROP DATABASE IF EXISTS " + ch.database());
        ch.close();
    }

    static long time(long n) {
        return switch ((int) n) {
            case 100 -> D - 6_000;
            case 101 -> D - 3_000;
            case 102 -> D;
            case 103 -> D + 17 * HOUR_MS;
            case 104 -> D + DAY_MS + HOUR_MS;
            case 105 -> D + 3 * DAY_MS;
            case 106 -> D + 3 * DAY_MS + 3_000;
            case 107 -> D + 4 * DAY_MS;
            default -> D + 4 * DAY_MS + (n - 107) * 3_000;
        };
    }

    static BlockExtraction scenario(long n) {
        long t = time(n);
        return switch ((int) n) {
            case 100 -> block(n, t, List.of(trc20(n, t, 0, 0, USDT, A, B, 3)));
            case 102 -> block(n, t, List.of(trc20(n, t, 0, 0, USDT, B, E, 1)));
            case 103 -> block(n, t, List.of(trc20(n, t, 0, 0, USDT, E, B, 1)));
            case 104 -> block(n, t, List.of(new Transfer(n, t, StoreFixtures.hash(n * 1000 + 1), 1, -1,
                    TransferType.TRX, "TRX", A, B, BigInteger.valueOf(1000))), List.of(destroyed(n, t, 0, 0, B, 3)));
            case 105 -> block(n, t, List.of(trc20(n, t, 0, 0, USDT, A, B, 5)));
            case 106 -> block(n, t, List.of(trc20(n, t, 0, 0, USDT, B, B, 2),
                    trc20(n, t, 1, 0, OTHER_TOKEN, A, B, 100)));
            default -> block(n, t, List.of());
        };
    }

    /** 写入 [from, to] 里的场景块，跳过 skip 里的块号。 */
    void write(long from, long to, long... skip) {
        List<BlockExtraction> blocks = new ArrayList<>();
        for (long n = from; n <= to; n++) {
            long k = n;
            if (java.util.Arrays.stream(skip).noneMatch(s -> s == k)) {
                blocks.add(scenario(n));
            }
        }
        writer.write(blocks);
    }

    TokenBalances balances() {
        return new TokenBalances(ch, TOKEN);
    }

    static BigInteger raw(long v) {
        return BigInteger.valueOf(v);
    }

    @Test
    void balanceSumsTransfersAddsTheUneventedInitialSupplyAndSubtractsDestroyedFunds() {
        write(100, 107);
        TokenBalances b = balances();
        assertEquals(raw(0), b.at(A, 99).raw(), "代币上线之前余额是 0，不需要块 99 入库");
        assertEquals(raw(7), b.at(A, 100).raw(), "创建者凭空有 10（构造函数没发事件），转出 3 后是 7；漏掉初始发行会算成 -3");
        assertEquals(raw(3), b.at(B, 100).raw());
        assertEquals(raw(2), b.at(B, 102).raw());
        assertEquals(raw(1), b.at(E, 102).raw());
        assertEquals(raw(3), b.at(B, 103).raw());
        assertEquals(raw(0), b.at(E, 103).raw());

        TokenBalances.Balance afterDestroy = b.at(B, 104);
        assertEquals(raw(0), afterDestroy.raw(), "销毁黑名单资金不发 Transfer，要扣掉");
        assertEquals(raw(3), afterDestroy.destroyed());
        assertEquals(raw(7), b.at(A, 104).raw(), "同块的 TRX 转账不算");

        assertEquals(raw(5), b.at(B, 106).raw(), "自己转自己不变，别的代币不算");
        assertEquals(raw(2), b.at(A, 107).raw());
        assertEquals(Instant.ofEpochMilli(time(106)), b.at(B, 106).blockTime());
    }

    @Test
    void aMissingBlockAnywhereSinceTheTokenWasCreatedRefusesTheQuery() {
        write(100, 107, 103);
        TokenBalances b = balances();
        assertEquals(103, b.firstMissing(100, 107));
        assertEquals(-1, b.firstMissing(100, 102));
        assertEquals(-1, b.firstMissing(104, 107));
        assertEquals(108, b.firstMissing(104, 200), "库里的数据只到 107");
        assertEquals(99, b.firstMissing(99, 107), "99 也没入库");

        assertEquals(raw(2), b.at(B, 102).raw(), "缺口之前的块照样能查");
        TokenBalances.MissingDataException e = assertThrows(TokenBalances.MissingDataException.class,
                () -> b.at(B, 105));
        assertTrue(e.getMessage().contains("块 103 还没入库"), e.getMessage());
        assertTrue(e.getMessage().contains("下一个已入库的块是 104"), e.getMessage());
        assertThrows(TokenBalances.MissingDataException.class, () -> b.at(B, 200), "要查的块本身还没入库");
    }

    @Test
    void aTimeResolvesToTheLastBlockAtOrBeforeItAndNeedsALaterBlockToBeSure() {
        write(100, 107);
        TokenBalances b = balances();
        assertEquals(103, b.lastBlockAtOrBefore(Instant.ofEpochMilli(time(103))), "正好是出块时刻：包含这个块");
        assertEquals(103, b.lastBlockAtOrBefore(Instant.ofEpochMilli(time(103) + 500)));
        assertEquals(102, b.lastBlockAtOrBefore(Instant.ofEpochMilli(time(103) - 1)));
        assertEquals(99, b.lastBlockAtOrBefore(Instant.ofEpochMilli(time(100) - 1_000)), "上线之前");
        assertEquals(raw(0), b.at(B, b.lastBlockAtOrBefore(Instant.ofEpochMilli(time(100) - 1_000))).raw());

        TokenBalances.MissingDataException e = assertThrows(TokenBalances.MissingDataException.class,
                () -> b.lastBlockAtOrBefore(Instant.ofEpochMilli(time(107))));
        assertTrue(e.getMessage().contains("107"), "说清楚库里最新到哪个块\n" + e.getMessage());
    }

    @Test
    void leftoversOfAnUncommittedBlockAreNeverCounted() {
        write(100, 107);
        // 块 108 写到一半：明细在，提交标记没有（模拟写入中途崩溃）；109 已提交
        long t108 = time(108);
        writer.write(List.of(block(108, t108, List.of(trc20(108, t108, 0, 0, USDT, A, B, 1)),
                List.of(destroyed(108, t108, 1, 0, E, 99)))));
        writer.uncommit(List.of(108L));
        write(109, 109);
        TokenBalances b = balances();

        assertThrows(TokenBalances.MissingDataException.class, () -> b.at(B, 109));
        assertEquals(108, b.lastBlockAtOrBefore(Instant.ofEpochMilli(t108)), "108 时刻之后第一个已提交的块是 109");
        assertThrows(TokenBalances.MissingDataException.class, () -> b.at(B, 108), "但 108 本身没提交");
        assertEquals(raw(5), b.at(B, 107).raw());
        TokenBalances.DestroyCheck check = b.checkDestroyed(null);
        assertEquals(1, check.matched());
        assertEquals(1, check.skipped(), "没提交的块里的销毁事件不拿来对账");
        assertEquals(107, check.checkedThrough());
    }

    @Test
    void rowsDuplicatedBeforeMergeAreCountedOnce() {
        write(100, 107);
        // 客户端超时后服务端仍写完那条 INSERT，会留下排序键相同的副本；停掉合并让副本一直在
        for (String table : List.of("blocks", "address_transfers", "usdt_blacklist_events")) {
            ch.execute("SYSTEM STOP MERGES " + ch.database() + "." + table);
            ch.execute("INSERT INTO " + ch.database() + "." + table + " SELECT * FROM " + ch.database() + "." + table);
        }
        TokenBalances b = balances();
        assertEquals(raw(5), b.at(B, 106).raw());
        assertEquals(raw(3), b.at(B, 104).destroyed());
        assertEquals(List.of(raw(3), raw(3), raw(0), raw(0), raw(5)),
                closings(b.daily(B, LocalDate.of(2026, 12, 1), LocalDate.of(2026, 12, 5))));
        assertEquals(1, b.checkDestroyed(null).matched());
    }

    static List<BigInteger> closings(List<TokenBalances.Day> days) {
        return days.stream().map(TokenBalances.Day::closing).toList();
    }

    @Test
    void dailyClosingBalancesUseUtcDaysAndCarryForwardQuietDays() {
        write(100, 107);
        TokenBalances b = balances();
        List<TokenBalances.Day> days = b.daily(B, LocalDate.of(2026, 12, 1), LocalDate.of(2026, 12, 5));
        assertEquals(List.of(LocalDate.of(2026, 12, 1), LocalDate.of(2026, 12, 2), LocalDate.of(2026, 12, 3),
                LocalDate.of(2026, 12, 4), LocalDate.of(2026, 12, 5)), days.stream().map(TokenBalances.Day::day).toList());
        assertEquals(List.of(raw(3), raw(3), raw(0), raw(0), raw(5)), closings(days),
                "12-02 收盘是 3：块 103 在 UTC 17 点，按东八区切天会被算到 12-03");
        assertEquals(List.of(raw(0), raw(0)), closings(b.daily(B, LocalDate.of(2026, 12, 3), LocalDate.of(2026, 12, 4))),
                "开盘余额来自更早的天");
        assertEquals(List.of(raw(0), raw(7)), closings(b.daily(A, LocalDate.of(2026, 11, 30), LocalDate.of(2026, 12, 1))),
                "上线之前是 0；创建者有初始发行");

        TokenBalances.MissingDataException e = assertThrows(TokenBalances.MissingDataException.class,
                () -> b.daily(B, LocalDate.of(2026, 12, 5), LocalDate.of(2026, 12, 6)), "12-06 还没写完");
        assertTrue(e.getMessage().contains("107"), e.getMessage());
        assertThrows(IllegalArgumentException.class,
                () -> b.daily(B, LocalDate.of(2026, 12, 5), LocalDate.of(2026, 12, 4)));
    }

    @Test
    void dailyRefusesWhenABlockIsMissing() {
        write(100, 107, 101);
        assertThrows(TokenBalances.MissingDataException.class,
                () -> balances().daily(B, LocalDate.of(2026, 12, 3), LocalDate.of(2026, 12, 4)));
    }

    @Test
    void eachDestroyedAmountMustEqualTheBalanceComputedJustBeforeIt() {
        write(100, 107);
        long t = time(108);
        // 块 108 里按交易顺序：
        //   tx0 销毁 A 的 2   创建者：10 - 3 - 5 = 2，对得上；漏掉初始发行就会算成 -8
        //   tx1 B → E 4
        //   tx2 销毁 E 的 4   要算上同一块里更早的 tx1，不能算上更晚的 tx3
        //   tx3 B → E 1      黑名单地址还能收钱
        //   tx4 销毁 B 的 7   B 此时是 5 - 4 - 1 = 0，对不上：数据缺了或算错了
        writer.write(List.of(block(108, t,
                List.of(trc20(108, t, 1, 0, USDT, B, E, 4), trc20(108, t, 3, 0, USDT, B, E, 1)),
                List.of(destroyed(108, t, 0, 0, A, 2), destroyed(108, t, 2, 0, E, 4), destroyed(108, t, 4, 0, B, 7)))));
        // 110 有销毁事件但 109 没入库：不连续，跳过
        long t110 = time(110);
        writer.write(List.of(block(110, t110, List.of(), List.of(destroyed(110, t110, 0, 0, B, 5)))));

        TokenBalances.DestroyCheck check = balances().checkDestroyed(null);
        assertEquals(3, check.matched(), "B 在 104，A、E 在 108\n" + check);
        assertEquals(1, check.mismatches().size(), check.mismatches().toString());
        TokenBalances.Mismatch m = check.mismatches().get(0);
        assertEquals(B, m.address());
        assertEquals(108, m.block());
        assertEquals(raw(7), m.destroyed());
        assertEquals(raw(0), m.computed());
        assertEquals(1, check.skipped());
        assertEquals(108, check.checkedThrough());

        TokenBalances.DestroyCheck onlyA = balances().checkDestroyed(A);
        assertEquals(1, onlyA.matched());
        assertTrue(onlyA.mismatches().isEmpty());
        assertEquals(raw(0), balances().at(A, 108).raw(), "销毁后清零");
        assertEquals(raw(1), balances().at(E, 108).raw(), "4 被销毁，之后又收到 1");
    }

    @Test
    void aBlockRewrittenWhileTheQueryRunsMakesTheResultUntrusted() {
        write(100, 107);
        // 查询的两次检查之间有人跑了 ingest --reingest：撤销 103 的提交并重写
        TokenBalances rewritten = new TokenBalances(ch, TOKEN, () -> {
            writer.uncommit(List.of(103L));
            writer.write(List.of(scenario(103)));
        });
        TokenBalances.MissingDataException e = assertThrows(TokenBalances.MissingDataException.class,
                () -> rewritten.at(B, 105));
        assertTrue(e.getMessage().contains("重写"), e.getMessage());

        // 只撤销、还没重写完
        TokenBalances halfway = new TokenBalances(ch, TOKEN, () -> writer.uncommit(List.of(104L)));
        assertThrows(TokenBalances.MissingDataException.class, () -> halfway.at(B, 105));
    }

    // ---------------------------------------------------------------- 命令

    record Run(boolean ok, String out) {
    }

    Run command(BalanceCommand.Options o) {
        ByteArrayOutputStream buf = new ByteArrayOutputStream();
        boolean ok = new BalanceCommand(balances(), new PrintStream(buf, true, StandardCharsets.UTF_8)).run(o);
        return new Run(ok, buf.toString(StandardCharsets.UTF_8));
    }

    @Test
    void commandPrintsTheBalanceAndWhatItIsBasedOn() {
        write(100, 107);
        Run r = command(BalanceCommand.Options.atBlock(B, 104));
        assertTrue(r.ok(), r.out());
        assertTrue(r.out().contains("0.000000 USDT"), r.out());
        assertTrue(r.out().contains("被 Tether 销毁 0.000003 USDT"), r.out());
        assertTrue(r.out().contains("块 100 到块 104"), r.out());

        Run latest = command(BalanceCommand.Options.latest(B));
        assertTrue(latest.ok(), latest.out());
        assertTrue(latest.out().contains("截至块 107"), latest.out());
        assertTrue(latest.out().contains("0.000005 USDT"), latest.out());
    }

    @Test
    void commandFailsAndSaysWhyWhenDataIsMissingOrTheBalanceIsNegative() {
        write(100, 107, 103);
        Run missing = command(BalanceCommand.Options.atBlock(B, 105));
        assertFalse(missing.ok());
        assertTrue(missing.out().contains("✗"), missing.out());
        assertTrue(missing.out().contains("块 103 还没入库"), missing.out());

        write(103, 103);
        long t = time(108);
        writer.write(List.of(block(108, t, List.of(), List.of(destroyed(108, t, 0, 0, E, 7)))));
        Run negative = command(BalanceCommand.Options.atBlock(E, 108));
        assertFalse(negative.ok(), "余额不会是负数：负数说明数据有问题\n" + negative.out());
        assertTrue(negative.out().contains("负数"), negative.out());

        Run check = command(BalanceCommand.Options.checkDestroyed(null));
        assertFalse(check.ok(), check.out());
        assertTrue(check.out().contains(E), check.out());
    }

    @Test
    void checkDestroyedSaysSoWhenTheLaunchBlockIsNotInTheDatabaseYet() {
        write(104, 107);   // 现在服务器上就是这样：只跟了新块，历史还没回填到上线的块
        Run r = command(BalanceCommand.Options.checkDestroyed(null));
        assertTrue(r.ok(), "没有对不上的，只是没法核对\n" + r.out());
        assertTrue(r.out().contains("跳过 1 条：USDT 上线的块 100 还没入库，一条都没法核对"), r.out());
    }
}
