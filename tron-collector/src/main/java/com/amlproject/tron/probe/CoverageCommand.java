package com.amlproject.tron.probe;

import com.amlproject.tron.node.NodeException;
import com.amlproject.tron.node.TronNodeClient;
import com.amlproject.tron.node.model.Block;
import com.amlproject.tron.node.model.TransactionInfo;
import com.amlproject.tron.node.model.contract.TriggerSmartContract;

import java.io.PrintStream;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.List;
import java.util.function.Function;

/**
 * coverage 命令：实测数据源的历史数据从哪个块开始是完整的。
 *
 * <p>为什么要测：节点只在开启相关开关之后才保存回执和内部交易，而且<b>不会补历史</b>（方案附录 B.1）。
 * 服务商的节点什么时候开的开关、是不是从快照恢复的，文档里不会写，只能实测。测两件事：
 * <ol>
 *   <li><b>回执</b>：块里有交易，回执接口却返回空，说明这段历史没有回执。手续费、TRC20 事件、内部交易全都拿不到，
 *       只剩交易本体里的 TRX/TRC10 转账。</li>
 *   <li><b>内部交易</b>：回执在，但看了很多笔合约调用都没有 internal_transactions，说明这段历史没记内部交易。
 *       这时 TRX 经合约流转的资金会「断链」。</li>
 * </ol>
 *
 * <p>做法：先在整个范围内等距抽查若干个位置，找到「从没有到有」的相邻两点，再在两点之间二分，
 * 缩小到相差 {@link #RESOLUTION} 个块以内。每个位置从该块往后看，直到能下结论为止。
 */
public final class CoverageCommand {

    /** 每次取多少个块（1 次请求）。 */
    static final int BATCH = 10;
    /** 每个位置最多往后看多少个块。 */
    static final int MAX_BLOCKS = 30;
    /** 每个位置最多取多少个块的回执（每个块 1 次请求）。 */
    static final int MAX_RECEIPT_CALLS = 15;
    /** 看了这么多笔合约调用都没有内部交易，才判定「这段没记内部交易」。普通 USDT 转账本来就没有内部交易，所以门槛要高。 */
    static final int CONTRACT_CALLS_FOR_ABSENT = 200;
    /** 二分到相差多少个块为止。 */
    static final long RESOLUTION = 100;

    private static final DateTimeFormatter DAY = DateTimeFormatter.ofPattern("yyyy-MM-dd").withZone(ZoneOffset.UTC);

    /** 某个位置的结论。 */
    enum State {
        YES("有"), NO("没有"), UNKNOWN("判断不了");

        final String text;

        State(String text) {
            this.text = text;
        }
    }

    /**
     * 一个位置的抽查结果。
     *
     * @param start         从哪个块开始看
     * @param timeMs        看到的第一个块的时间；一个块都没看到时为 -1
     * @param receipts      这里有没有回执
     * @param internal      这里有没有内部交易（没有回执时也算「没有」）
     * @param firstChecked  第一个查了回执的块（「有没有回执」就看它）；没查时为 -1
     * @param lastChecked   最后一个查了回执的块（有内部交易时就是第一个出现内部交易的块）；没查时为 -1
     * @param blocksSeen    看了几个块
     * @param contractCalls 看到的合约调用笔数
     */
    record Sample(long start, long timeMs, State receipts, State internal, long firstChecked, long lastChecked,
                  int blocksSeen, int contractCalls) {
    }

    private final TronNodeClient client;
    private final PrintStream out;

    public CoverageCommand(TronNodeClient client, PrintStream out) {
        this.client = client;
        this.out = out;
    }

    /**
     * @param from   范围起点（含）
     * @param to     范围终点（含）；null 表示最新固化块
     * @param points 等距抽查几个位置，至少 2 个
     */
    public boolean run(long from, Long to, int points) {
        long last = to != null ? to : client.latestSolidifiedBlockNumber();
        long end = Math.max(from, last - MAX_BLOCKS + 1); // 最后一个位置也要能往后看 MAX_BLOCKS 个块
        out.printf("== 实测数据源的历史数据：块 %,d – %,d ==%n", from, last);
        out.println("数据源: " + client.describe());
        out.println();
        out.println("第一步：等距抽查 " + points + " 个位置");
        out.printf("  %-14s %-11s %-6s %-8s %s%n", "块号", "日期(UTC)", "回执", "内部交易", "依据");
        List<Sample> ladder = new ArrayList<>();
        try {
            for (int i = 0; i < points; i++) {
                long h = from + (end - from) * i / (points - 1);
                Sample s = sample(h, last);
                ladder.add(s);
                print("  ", s);
            }
            out.println();
            out.println("第二步：找起点");
            boundary("回执", ladder, Sample::receipts, Sample::firstChecked, last);
            boundary("内部交易", ladder, Sample::internal, Sample::lastChecked, last);
        } catch (NodeException e) {
            out.println("✗ 取数失败: " + e.getMessage());
            return false;
        }
        out.println();
        out.printf("本次共发出 %d 次请求。%n", client.requestCount());
        return true;
    }

    /** 从块 h 往后看，直到能判断「有没有回执」和「有没有内部交易」为止。 */
    Sample sample(long h, long last) {
        State receipts = State.UNKNOWN;
        State internal = State.UNKNOWN;
        long timeMs = -1;
        long first = -1;
        long evidence = -1;
        int blocksSeen = 0;
        int receiptCalls = 0;
        int contractCalls = 0;
        long stop = Math.min(h + MAX_BLOCKS, last + 1);
        scan:
        for (long s = h; s < stop; s += BATCH) {
            for (Block b : client.getBlocks(s, Math.min(s + BATCH, stop))) {
                blocksSeen++;
                if (timeMs < 0) {
                    timeMs = b.timestampMs();
                }
                if (b.transactions().isEmpty()) {
                    continue;
                }
                if (receiptCalls >= MAX_RECEIPT_CALLS) {
                    break scan;
                }
                List<TransactionInfo> infos = client.getTransactionInfos(b.number());
                receiptCalls++;
                if (first < 0) {
                    first = b.number();
                }
                evidence = b.number();
                if (infos.size() != b.transactions().size()) {
                    receipts = State.NO;
                    internal = State.NO; // 内部交易记在回执里，没有回执就没有内部交易
                    break scan;
                }
                receipts = State.YES;
                contractCalls += (int) b.transactions().stream()
                        .filter(tx -> tx.contract() instanceof TriggerSmartContract).count();
                if (infos.stream().anyMatch(i -> !i.internalTransactions().isEmpty())) {
                    internal = State.YES;
                    break scan;
                }
                if (contractCalls >= CONTRACT_CALLS_FOR_ABSENT) {
                    internal = State.NO;
                    break scan;
                }
            }
        }
        return new Sample(h, timeMs, receipts, internal, first, evidence, blocksSeen, contractCalls);
    }

    /** 在抽查结果里找最后一个「没有」，和它后面第一个「有」，在两者之间二分。 */
    private void boundary(String what, List<Sample> ladder, Function<Sample, State> state,
                          Function<Sample, Long> evidence, long last) {
        int lastNo = -1;
        for (int i = 0; i < ladder.size(); i++) {
            if (state.apply(ladder.get(i)) == State.NO) {
                lastNo = i;
            }
        }
        if (lastNo < 0) {
            out.println("  " + what + "：抽查的位置里没有发现缺失。");
            return;
        }
        int firstYes = -1;
        for (int i = lastNo + 1; i < ladder.size(); i++) {
            if (state.apply(ladder.get(i)) == State.YES) {
                firstYes = i;
                break;
            }
        }
        if (firstYes < 0) {
            out.printf("  %s：从块 %,d 往后一直没有。%n", what, ladder.get(lastNo).start());
            return;
        }
        for (int i = 0; i < lastNo; i++) {
            if (state.apply(ladder.get(i)) == State.YES) {
                out.printf("  ⚠ %s不是一段连续的历史：块 %,d 有，后面的块 %,d 又没有。下面只找最后一次断档的终点。%n",
                        what, ladder.get(i).start(), ladder.get(lastNo).start());
                break;
            }
        }
        long lo = ladder.get(lastNo).start();
        Sample hi = ladder.get(firstYes);
        out.printf("  %s：在块 %,d（没有）和块 %,d（有）之间二分%n", what, lo, hi.start());
        while (hi.start() - lo > RESOLUTION) {
            long mid = lo + (hi.start() - lo) / 2;
            Sample s = sample(mid, last);
            print("    ", s);
            State st = state.apply(s);
            if (st == State.YES) {
                hi = s;
            } else if (st == State.NO) {
                lo = mid;
            } else {
                out.printf("    块 %,d 附近判断不了（交易或合约调用太少），停在块 %,d – %,d 之间。%n", mid, lo, hi.start());
                break;
            }
        }
        out.printf("  ⇒ %s大约从块 %,d 开始有（块 %,d 还没有），日期约 %s%n", what, evidence.apply(hi), lo,
                hi.timeMs() < 0 ? "?" : DAY.format(Instant.ofEpochMilli(hi.timeMs())));
    }

    private void print(String indent, Sample s) {
        String date = s.timeMs() < 0 ? "?" : DAY.format(Instant.ofEpochMilli(s.timeMs()));
        String basis = s.lastChecked() < 0
                ? "看了 " + s.blocksSeen() + " 个块，都没有交易"
                : String.format("查了块 %,d – %,d 的回执，%d 笔合约调用", s.firstChecked(), s.lastChecked(),
                        s.contractCalls());
        out.printf("%s%-14s %-11s %-6s %-8s %s%n", indent, String.format("%,d", s.start()), date,
                s.receipts().text, s.internal().text, basis);
    }
}
