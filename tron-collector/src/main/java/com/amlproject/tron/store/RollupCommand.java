package com.amlproject.tron.store;

import java.io.PrintStream;
import java.time.LocalDate;
import java.util.List;

/** rollup 命令：重算日汇总。指定 --day 只算那一天；不指定时把「没算过或过期、而且块已写全」的天都算一遍。 */
public final class RollupCommand {

    private final DailyRollup rollup;
    private final PrintStream out;

    public RollupCommand(DailyRollup rollup, PrintStream out) {
        this.rollup = rollup;
        this.out = out;
    }

    public boolean run(LocalDate day, int maxDays) {
        if (day != null) {
            DailyRollup.Coverage c = rollup.coverage(day);
            if (!c.complete()) {
                out.println("✗ " + day + " 不能汇总：" + c.missingReason());
                return false;
            }
            print(rollup.rollup(day));
            return true;
        }
        List<LocalDate> stale = rollup.staleDays();
        if (stale.isEmpty()) {
            out.println("没有要重算的天：每一天都算过，而且算过之后它的块没有变动（没有新提交，也没有撤销提交）。");
            return true;
        }
        int done = 0;
        for (LocalDate d : stale) {
            if (done >= maxDays) {
                out.printf("已算 %d 天，达到 --max-days 上限，其余下次再算。%n", done);
                break;
            }
            DailyRollup.Coverage c = rollup.coverage(d);
            if (!c.complete()) {
                out.println("  跳过 " + d + "：" + c.missingReason());
                continue;
            }
            print(rollup.rollup(d));
            done++;
        }
        return true;
    }

    private void print(DailyRollup.Result r) {
        out.printf("✓ %s（UTC）：块 %,d – %,d，汇总出 %,d 行（地址 × 币种）%n", r.day(), r.firstBlock(), r.lastBlock(),
                r.rows());
    }
}
