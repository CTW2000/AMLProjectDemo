package com.amlproject.tron.store;

import java.io.PrintStream;
import java.math.BigInteger;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;

/**
 * balance 命令：按地址查代币余额（某个块、某个时刻、最新、每天收盘），或者做销毁对账。只读，不拿写入锁。
 * 数据不全时不给数，说明缺哪个块。返回 false（退出码 1）的情况：数据不全、余额是负数、销毁对账有对不上的。
 */
public final class BalanceCommand {

    /**
     * 命令行参数。at、block、from/to 最多给一种；都不给时查库里最新的块。checkDestroyed 时 address 可以为 null（核对所有地址）。
     */
    public record Options(String address, Instant at, Long block, LocalDate from, LocalDate to, boolean checkDestroyed) {

        public static Options latest(String address) {
            return new Options(address, null, null, null, null, false);
        }

        public static Options atBlock(String address, long block) {
            return new Options(address, null, block, null, null, false);
        }

        public static Options checkDestroyed(String address) {
            return new Options(address, null, null, null, null, true);
        }
    }

    private final TokenBalances balances;
    private final PrintStream out;

    public BalanceCommand(TokenBalances balances, PrintStream out) {
        this.balances = balances;
        this.out = out;
    }

    public boolean run(Options o) {
        try {
            if (o.checkDestroyed()) {
                return checkDestroyed(o.address());
            }
            if (o.from() != null) {
                return daily(o.address(), o.from(), o.to());
            }
            long block = o.block() != null ? o.block()
                    : o.at() != null ? balances.lastBlockAtOrBefore(o.at()) : balances.latestBlock();
            return balance(o.address(), block, o.at());
        } catch (TokenBalances.MissingDataException e) {
            out.println("✗ 算不了：" + e.getMessage());
            return false;
        }
    }

    private boolean balance(String address, long block, Instant at) {
        TokenBalances.Token token = balances.token();
        TokenBalances.Balance b = balances.at(address, block);
        out.println(token.symbol() + " 余额：" + address);
        if (b.blockTime() == null) {
            out.printf("  %s 在块 %,d 才上线，块 %,d 时余额为 0%n", token.symbol(), token.createdBlock(), block);
            return true;
        }
        out.printf("  截至块 %,d（%s）%s%n", b.block(), b.blockTime(), at == null ? "" : "，即 " + at + " 之前的最后一个块");
        out.printf("  余额 %s %s（原始值 %s）%n", amount(b.raw()), token.symbol(), b.raw());
        if (b.destroyed().signum() != 0) {
            out.printf("  其中被 Tether 销毁 %s %s（黑名单资金，已扣除）%n", amount(b.destroyed()), token.symbol());
        }
        out.printf("  依据：从 %s 上线的块 %,d 到块 %,d 全部入库，查询前后各核对一次%n", token.symbol(),
                token.createdBlock(), b.block());
        return notNegative(address, List.of(b.raw()));
    }

    private boolean daily(String address, LocalDate from, LocalDate to) {
        TokenBalances.Token token = balances.token();
        List<TokenBalances.Day> days = balances.daily(address, from, to);
        out.println(token.symbol() + " 每日收盘余额（按 UTC 切天，当天最后一个块之后）：" + address);
        for (TokenBalances.Day d : days) {
            out.printf("  %s  %s%n", d.day(), amount(d.closing()));
        }
        out.printf("  依据：从 %s 上线的块 %,d 到 %s 的最后一个块全部入库，查询前后各核对一次%n", token.symbol(),
                token.createdBlock(), to);
        return notNegative(address, days.stream().map(TokenBalances.Day::closing).toList());
    }

    private boolean checkDestroyed(String address) {
        TokenBalances.Token token = balances.token();
        TokenBalances.DestroyCheck c = balances.checkDestroyed(address);
        out.println(token.symbol() + " 销毁对账：每条 DestroyedBlackFunds 的金额，应等于销毁前一刻从流水算出的余额"
                + (address == null ? "" : "（只看 " + address + "）"));
        int checked = c.matched() + c.mismatches().size();
        if (checked == 0 && c.skipped() == 0) {
            out.println("  库里没有销毁事件");
            return true;
        }
        out.printf("  核对 %,d 条，对上 %,d 条，对不上 %,d 条%n", checked, c.matched(), c.mismatches().size());
        if (c.skipped() > 0 && c.checkedThrough() < token.createdBlock()) {
            out.printf("  跳过 %,d 条：%s 上线的块 %,d 还没入库，一条都没法核对（要先把历史回填到上线的块）%n", c.skipped(),
                    token.symbol(), token.createdBlock());
        } else if (c.skipped() > 0) {
            out.printf("  跳过 %,d 条：从块 %,d 起只连续入库到块 %,d，之后的销毁事件没法核对%n", c.skipped(),
                    token.createdBlock(), c.checkedThrough());
        }
        for (TokenBalances.Mismatch m : c.mismatches()) {
            out.printf("  ✗ %s 块 %,d 交易 %s：销毁 %s，算出的余额 %s%n", m.address(), m.block(), m.txHash(),
                    amount(m.destroyed()), amount(m.computed()));
        }
        if (!c.mismatches().isEmpty()) {
            out.println("  对不上说明这个地址的流水缺了或算错了，它的余额不可信");
        }
        return c.mismatches().isEmpty();
    }

    /** 余额不会是负数（合约不允许转出超过余额）；负数说明数据有问题。零地址除外。 */
    private boolean notNegative(String address, List<BigInteger> values) {
        if (address.equals(TokenBalances.ZERO_ADDRESS)) {
            out.println("  注意：这是零地址。增发记成从它转出、赎回记成转给它，余额为负是正常的（绝对值 = 累计增发 − 累计赎回）");
            return true;
        }
        if (values.stream().anyMatch(v -> v.signum() < 0)) {
            out.println("  ✗ 余额出现负数，数据有问题：可能缺了某种不发 Transfer 的余额变动，或者明细不全。不要使用这个结果");
            return false;
        }
        return true;
    }

    private String amount(BigInteger raw) {
        return TokenBalances.format(raw, balances.token().decimals());
    }
}
