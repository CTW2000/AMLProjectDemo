package com.amlproject.tron.sync;

import com.amlproject.tron.node.BlockWithReceipts;
import com.amlproject.tron.node.HistoryCoverage;
import com.amlproject.tron.node.HistoryNotAvailableException;
import com.amlproject.tron.node.IncompleteDataException;
import com.amlproject.tron.node.NodeException;
import com.amlproject.tron.node.TronNodeClient;
import com.amlproject.tron.node.model.Block;
import com.amlproject.tron.node.model.TransactionInfo;

import java.io.PrintStream;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.OptionalLong;

/**
 * 阶段 3：持续跟新块，空闲时按额度回填历史。单线程，一个循环里轮流做这几件事：
 *
 * <ol>
 *   <li><b>跟新块</b>（优先）：每隔 poll-interval 问一次最新固化块，把 [已写到的下一块, 最新块] 取回来写库。
 *       落后时一批最多 100 块、不等待连着取，直到追上。</li>
 *   <li><b>回填</b>（空闲时）：在 [回填起点, 跟块起点) 里从新往旧找没提交的块，一批批补。每批先从令牌桶里拿够
 *       「1 + 块数」个令牌（每天最多 N 次请求），拿不够就等。</li>
 *   <li><b>检查</b>：每小时取一次金丝雀块的回执，确认数据源还在记内部交易；跟块、回填时顺手数内部交易，
 *       连续 N 块都没有就报警。</li>
 *   <li><b>日汇总</b>：每小时重算一次已经完整的 UTC 天。</li>
 * </ol>
 *
 * <p>为什么跟块和回填不重叠：跟块只写 ≥ 跟块起点的块，回填只写 &lt; 跟块起点的块，同一个块不会有两个写入者。
 * 跟块起点每次启动重新算（库里已提交的最大块号 + 1），不用另外存。
 *
 * <p>出错怎么办（三种节点异常的约定见 node 包）：
 * <ul>
 *   <li>{@link IncompleteDataException}（数据源暂时没有这块、回执不全）：跟块停在这块，下次轮询再取，绝不跳过；
 *       回填跳过这一批，下一轮再补</li>
 *   <li>{@link HistoryNotAvailableException}（数据源没有这段历史）：回填停下（配置的回执边界不对），跟块整个停下</li>
 *   <li>{@link NodeException}（要人看）、写库重试用完、内部交易检查不过：整个 sync 停下，退出码 1</li>
 * </ul>
 *
 * <p>不是线程安全的；{@link #requestStop()} 可以从别的线程（Ctrl-C）调用。
 */
public final class SyncLoop {

    private static final DateTimeFormatter TIME = DateTimeFormatter.ofPattern("MM-dd HH:mm:ss").withZone(ZoneOffset.UTC);
    private static final Duration MAX_SLEEP = Duration.ofSeconds(1);
    private static final Duration MAX_STORE_BACKOFF = Duration.ofMinutes(1);
    /** 金丝雀块连续几次回执为空就停（偶尔一次可能是服务商后端节点没同步好）。 */
    static final int CANARY_EMPTY_LIMIT = 3;
    /**
     * 回填连续几批一个块都没写进去就停回填。不设上限的话，回执边界配低了（比如 ZAN 漏配 2,447,391）时，
     * 回填会把边界之前几百万个块挨个请求一遍、全部失败，白白烧掉几个月的额度。
     */
    static final int BACKFILL_FAILED_BATCH_LIMIT = 5;

    /** @param exitCode 0 = 正常停下（到时间或收到停止信号），1 = 出了问题要人看 */
    public record Result(int exitCode, String reason) {
    }

    private final TronNodeClient client;
    private final BlockSink sink;
    private final SyncSettings s;
    private final Ticker ticker;
    private final PrintStream out;
    private final HistoryCoverage coverage;
    private volatile boolean stopRequested;

    // ---- 跟块 ----
    private long tailStart;
    private long tailNext;
    private long latestSeen = -1;
    private long lastWrittenTimeMs = -1;
    private long tailBlocks;
    private long tailStuckSince = -1;
    private String tailProblem;
    private final InternalTxWatch tailWatch;

    // ---- 回填 ----
    private long backfillFrom;
    private BackfillPlan plan;
    private BackfillPlan.Range pending;
    private TokenBucket budget;
    private long backfillResumeAt;
    private int pass;
    private long passWritten;
    private long passFailed;
    private String lastBackfillProblem;
    private int failedBatchesInARow;
    private long backfillBlocks;
    private String backfillState = "关闭";
    private final InternalTxWatch backfillWatch;

    // ---- 其他 ----
    private long started;
    private long requestsAtStart;
    private long transfers;
    private long skippedOtherSource;
    private Integer canaryBaseline;
    private int canaryEmpty;
    private long nextPollAt;
    private long nextStatusAt;
    private long nextCanaryAt;
    private long nextRollupAt;

    public SyncLoop(TronNodeClient client, BlockSink sink, SyncSettings settings, PrintStream out) {
        this(client, sink, settings, out, Ticker.SYSTEM);
    }

    SyncLoop(TronNodeClient client, BlockSink sink, SyncSettings settings, PrintStream out, Ticker ticker) {
        this.client = client;
        this.sink = sink;
        this.s = settings;
        this.out = out;
        this.ticker = ticker;
        this.coverage = client.historyCoverage();
        this.tailWatch = new InternalTxWatch(settings.silenceBlocks());
        this.backfillWatch = new InternalTxWatch(settings.silenceBlocks());
    }

    /** 让循环在当前这一步做完后停下（Ctrl-C 时调用）。正在写的这一批会写完。 */
    public void requestStop() {
        stopRequested = true;
    }

    /**
     * 跑到收到停止信号、出错，或者跑满 maxRuntime。
     *
     * @param maxRuntime 最多跑多久；null = 一直跑
     */
    public Result run(Duration maxRuntime) {
        started = ticker.nanoTime();
        requestsAtStart = client.requestCount();
        long deadline = maxRuntime == null ? 0 : started + maxRuntime.toNanos();
        try {
            start();
            while (!stopRequested) {
                long now = ticker.nanoTime();
                if (maxRuntime != null && now - deadline >= 0) {
                    return finish(0, "跑满了设定的时间（" + maxRuntime.toMinutes() + " 分钟）");
                }
                if (s.canaryBlock() >= 0 && now - nextCanaryAt >= 0) {
                    checkCanary();
                    nextCanaryAt = ticker.nanoTime() + s.canaryInterval().toNanos();
                    continue;
                }
                if (now - nextRollupAt >= 0) {
                    refreshRollups();
                    nextRollupAt = ticker.nanoTime() + s.rollupInterval().toNanos();
                    continue;
                }
                if (now - nextStatusAt >= 0) {
                    printStatus();
                    nextStatusAt = now + s.statusInterval().toNanos();
                    continue;
                }
                if (now - nextPollAt >= 0) {
                    boolean caughtUp = tailStep();
                    nextPollAt = caughtUp ? ticker.nanoTime() + s.pollInterval().toNanos() : ticker.nanoTime();
                    continue;
                }
                if (backfillReady(now)) {
                    backfillStep();
                    continue;
                }
                // 按「还差多久」比，不按绝对时刻比：nanoTime 的起点是任意的（可以是负数），拿 Long.MAX_VALUE
                // 当「不用等」的截止时刻，相减会溢出
                long delay = Math.min(MAX_SLEEP.toNanos(), Math.min(nextPollAt - now, nextStatusAt - now));
                delay = Math.min(delay, nextRollupAt - now);
                if (s.canaryBlock() >= 0) {
                    delay = Math.min(delay, nextCanaryAt - now);
                }
                if (plan != null) {
                    delay = Math.min(delay, backfillDelay(now));
                }
                if (maxRuntime != null) {
                    delay = Math.min(delay, deadline - now);
                }
                ticker.sleep(Duration.ofNanos(Math.max(0, delay)));
            }
            return finish(0, "收到停止信号");
        } catch (SyncStoppedException e) {
            return finish(1, e.getMessage());
        } catch (NodeException e) {
            return finish(1, "节点出错，需要人看：" + e.getMessage());
        } catch (StoreUnavailableException e) {
            return finish(1, "库连不上：" + e.getMessage());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return finish(1, "被中断");
        } catch (RuntimeException e) {
            e.printStackTrace(out);
            return finish(1, "意外错误（数据或程序问题），需要人看：" + e);
        }
    }

    // =====================================================================
    // 启动：决定跟块起点和回填范围
    // =====================================================================

    private void start() throws InterruptedException {
        say("数据源：" + client.describe());
        say("写入：" + sink.describe());
        say("数据源历史：" + coverage.describe());
        long now = ticker.nanoTime();
        nextStatusAt = now + s.statusInterval().toNanos();
        nextRollupAt = now + s.rollupInterval().toNanos();
        if (s.canaryBlock() >= 0) {
            if (!coverage.hasInternalTx(s.canaryBlock())) {
                throw new SyncStoppedException("配置错误：金丝雀块 " + s.canaryBlock() + " 在数据源的内部交易边界之前（"
                        + coverage.describe() + "），查它没有意义。sync.canary.block 要选边界之后、已知有内部交易的块");
            }
            checkCanary();
            nextCanaryAt = ticker.nanoTime() + s.canaryInterval().toNanos();
        } else {
            say("金丝雀块检查：关闭（sync.canary.block = -1）");
        }

        long latest = client.latestSolidifiedBlockNumber();
        latestSeen = latest;
        OptionalLong max = sink.maxCommitted();
        if (max.isEmpty()) {
            tailNext = latest;
            say(String.format("库是空的：从最新固化块 %,d 开始跟", latest));
        } else if (max.getAsLong() >= latest) {
            tailNext = max.getAsLong() + 1;
            say(String.format("⚠ 库里已写到 %,d，数据源的最新固化块才 %,d：数据源落后，等它追上。"
                    + "如果刚换了数据源，注意同一段块不能混用两个数据源", max.getAsLong(), latest));
        } else if (latest - max.getAsLong() > s.maxCatchUpBlocks()) {
            tailNext = latest;
            say(String.format("⚠ 库里最新的块 %,d 落后 %,d 块，超过 %,d（sync.tail.max-catch-up-blocks）："
                            + "跟块从最新的 %,d 开始，中间的缺口交给回填（受每日额度限制）%s",
                    max.getAsLong(), latest - max.getAsLong(), s.maxCatchUpBlocks(), latest,
                    s.backfillEnabled() ? "" : "。回填没开，这段会一直缺"));
        } else {
            tailNext = max.getAsLong() + 1;
            say(String.format("从块 %,d 接着跟（落后 %,d 块）", tailNext, latest - max.getAsLong()));
        }
        tailStart = tailNext;
        nextPollAt = ticker.nanoTime();

        if (!s.backfillEnabled()) {
            say("回填：关闭");
            return;
        }
        long wanted = s.backfillStart(tailStart);
        // 0 号块（创世块）的交易是初始分配，没有回执；回执边界之前的块数据源拿不到。从两者之后开始
        backfillFrom = Math.max(wanted, Math.max(1, coverage.receiptsFromBlock()));
        if (backfillFrom != wanted) {
            say(String.format("回填起点从 %,d 抬到 %,d（创世块没有回执；%s）", wanted, backfillFrom, coverage.describe()));
        }
        if (backfillFrom >= tailStart) {
            say(String.format("回填：范围是空的（起点 %,d ≥ 跟块起点 %,d）", backfillFrom, tailStart));
            backfillState = "范围是空的";
            return;
        }
        budget = new TokenBucket(s.backfillRequestsPerDay(), s.backfillBatchBlocks() + 1, ticker.nanoTime());
        newPass(ticker.nanoTime());
        say(String.format("回填：[%,d, %,d)，共 %,d 块，从新往旧补；%s", backfillFrom, tailStart, tailStart - backfillFrom,
                budget.unlimited() ? "请求不限额" : String.format("每天最多 %,d 次请求（约 %,d 块）",
                        s.backfillRequestsPerDay(), blocksPerDay())));
    }

    private long blocksPerDay() {
        long perBatch = s.backfillBatchBlocks() + 1L;
        return s.backfillRequestsPerDay() / perBatch * s.backfillBatchBlocks();
    }

    // =====================================================================
    // 跟新块
    // =====================================================================

    /** @return true = 已经追上（或这次取不到），按间隔再问；false = 还落后，马上接着取 */
    private boolean tailStep() throws InterruptedException {
        Block latestBlock;
        try {
            latestBlock = client.latestSolidifiedBlock();
        } catch (IncompleteDataException e) {
            tailProblem(e);
            return true;
        }
        long latest = latestBlock.number();
        latestSeen = Math.max(latestSeen, latest);
        if (latest < tailNext) {
            return true;
        }
        long last = Math.min(latest, tailNext + s.tailBatchBlocks() - 1);
        List<Block> blocks = new ArrayList<>();
        try {
            if (last == latest) {
                // 最新块 getnowblock 已经带回来了，不用再取
                if (latest > tailNext) {
                    blocks.addAll(fetch(tailNext, latest));
                }
                blocks.add(latestBlock);
            } else {
                blocks.addAll(fetch(tailNext, last + 1));
            }
        } catch (IncompleteDataException e) {
            tailProblem(e);
            return true;
        }
        List<BlockWithReceipts> ready = new ArrayList<>();
        boolean incomplete = false;
        for (Block b : blocks) {
            try {
                ready.add(BlockWithReceipts.of(b, client.getTransactionInfos(b.number()), coverage));
            } catch (IncompleteDataException e) {
                // 只写到这块之前：跟块绝不跳过块，下次轮询从这块重取
                tailProblem(e);
                incomplete = true;
                break;
            } catch (HistoryNotAvailableException e) {
                throw new SyncStoppedException("跟新块时数据源说没有块 " + b.number() + " 的回执："
                        + e.getMessage() + "。新块不该这样，检查 node.history.receipts-from-block 配置", e);
            }
        }
        if (ready.isEmpty()) {
            return true;
        }
        write(ready);
        long firstWritten = ready.get(0).block().number();
        BlockWithReceipts lastReady = ready.get(ready.size() - 1);
        tailNext = lastReady.block().number() + 1;
        lastWrittenTimeMs = lastReady.block().timestampMs();
        tailBlocks += ready.size();
        if (tailStuckSince >= 0) {
            say(String.format("跟块恢复：块 %,d 起写进去了（卡了 %d 秒）", firstWritten,
                    Duration.ofNanos(ticker.nanoTime() - tailStuckSince).toSeconds()));
            tailStuckSince = -1;
            tailProblem = null;
        }
        String alarm = watch(tailWatch, ready);
        if (alarm != null) {
            throw new SyncStoppedException("跟新块时 " + alarm + "。数据源可能不再记内部交易了，继续写会把「没记」当成「没有」。"
                    + "这些块已经写进库：确认数据源（vm.saveInternalTx）后，这段要整段重灌。"
                    + "如果确认是正常现象，调大 sync.internal-tx.silence-blocks");
        }
        return incomplete || lastReady.block().number() == latest;
    }

    private void tailProblem(IncompleteDataException e) {
        if (tailStuckSince < 0) {
            tailStuckSince = ticker.nanoTime();
        }
        tailProblem = e.getMessage();
    }

    // =====================================================================
    // 回填
    // =====================================================================

    private boolean backfillReady(long now) {
        if (plan == null || now - backfillResumeAt < 0) {
            return false;
        }
        if (pending == null) {
            Optional<BackfillPlan.Range> r;
            try {
                r = plan.next();
            } catch (StoreUnavailableException e) {
                say(String.format("⚠ 回填查提交记录失败，%d 秒后再试：%s", s.backfillRetryPause().toSeconds(), e.getMessage()));
                backfillResumeAt = now + s.backfillRetryPause().toNanos();
                return false;
            }
            if (r.isEmpty()) {
                endPass(now);
                return false;
            }
            pending = r.get();
        }
        return budget.tryTake(cost(pending), now);
    }

    /** 回填还要等多少纳秒才能做下一步（只在 plan != null 时调用）。 */
    private long backfillDelay(long now) {
        if (now - backfillResumeAt < 0) {
            return backfillResumeAt - now;
        }
        if (pending == null) {
            return 0;
        }
        return budget.nanosUntil(cost(pending), now);
    }

    /** 取一批块要几次请求：一个块用 getblockbynum，多个块用 getblockbylimitnext；再加每块一次回执。 */
    private static int cost(BackfillPlan.Range r) {
        return 1 + r.size();
    }

    private void backfillStep() throws InterruptedException {
        BackfillPlan.Range r = pending;
        pending = null;
        List<Block> blocks;
        try {
            blocks = fetch(r.start(), r.end());
        } catch (IncompleteDataException e) {
            passFailed += r.size();
            lastBackfillProblem = "块 " + r + "：" + e.getMessage();
            batchFailed();
            return;
        }
        List<BlockWithReceipts> ready = new ArrayList<>();
        String noHistory = null;
        for (Block b : blocks) {
            try {
                ready.add(BlockWithReceipts.of(b, client.getTransactionInfos(b.number()), coverage));
            } catch (IncompleteDataException e) {
                passFailed++;
                lastBackfillProblem = e.getMessage();
            } catch (HistoryNotAvailableException e) {
                noHistory = e.getMessage();
                break;
            }
        }
        if (ready.isEmpty() && noHistory == null) {
            batchFailed();
            return;
        }
        if (!ready.isEmpty()) {
            failedBatchesInARow = 0;
            write(ready);
            passWritten += ready.size();
            backfillBlocks += ready.size();
            String alarm = watch(backfillWatch, ready);
            if (alarm != null) {
                stopBackfill("回填时 " + alarm + "。最可能是配置漏了数据源的内部交易边界（node.history.internal-tx-from-block，"
                        + "ZAN 是 61,639,105）；如果是很早的历史（2019 年以前合约很少），也可能是正常现象，调大或关掉 "
                        + "sync.internal-tx.silence-blocks。这些块已经写进库，配好边界后要整段重灌。跟新块不受影响");
                return;
            }
        }
        if (noHistory != null) {
            stopBackfill("回填时数据源说没有这段历史：" + noHistory
                    + "。回执边界配置（node.history.receipts-from-block）可能太低，用 coverage 命令实测后改配置再启动。跟新块不受影响");
        }
    }

    private void batchFailed() {
        failedBatchesInARow++;
        if (failedBatchesInARow >= BACKFILL_FAILED_BATCH_LIMIT) {
            stopBackfill(String.format("连续 %d 批一个块都没取到（最后一次：%s）。可能是数据源故障，"
                            + "也可能是回执边界配低了（node.history.receipts-from-block，用 coverage 命令实测）。"
                            + "停止回填免得白烧额度，下次启动会再试。跟新块不受影响",
                    failedBatchesInARow, lastBackfillProblem));
        }
    }

    private void endPass(long now) {
        if (passWritten == 0) {
            if (passFailed == 0) {
                say(String.format("回填完成：[%,d, %,d) 全部已提交（第 %d 轮核对没有缺口）", backfillFrom, tailStart, pass));
                backfillState = "完成";
                plan = null;
            } else {
                stopBackfill(String.format("回填第 %d 轮一个块也没写进去，还有 %,d 个块取不到（最后一次：%s）。"
                        + "停止回填，下次启动会再试", pass, passFailed, lastBackfillProblem));
            }
            return;
        }
        boolean hadFailures = passFailed > 0;
        if (hadFailures) {
            say(String.format("回填第 %d 轮：写了 %,d 块，%,d 块暂时取不到（最后一次：%s），%d 秒后再扫一轮",
                    pass, passWritten, passFailed, lastBackfillProblem, s.backfillRetryPause().toSeconds()));
        }
        newPass(hadFailures ? now + s.backfillRetryPause().toNanos() : now);
    }

    /** 开新的一轮：重新从提交记录里找缺口（上一轮写进去的块这次会被跳过，所以写满一轮后还要再扫一轮确认没有缺口）。 */
    private void newPass(long resumeAt) {
        pass++;
        failedBatchesInARow = 0;
        passWritten = 0;
        passFailed = 0;
        pending = null;
        backfillResumeAt = resumeAt;
        plan = new BackfillPlan(sink, backfillFrom, tailStart, s.sliceBlocks(), s.backfillBatchBlocks());
        backfillState = "第 " + pass + " 轮";
    }

    private void stopBackfill(String why) {
        say("⚠ 回填停止：" + why);
        backfillState = "已停止";
        plan = null;
        pending = null;
    }

    // =====================================================================
    // 公共：取块、写库、内部交易检查、金丝雀块、日汇总、打印
    // =====================================================================

    /** 取连续的块 [start, end)。 */
    private List<Block> fetch(long start, long end) {
        if (end - start == 1) {
            return List.of(client.getBlock(start).orElseThrow(() ->
                    new IncompleteDataException("数据源上还没有块 " + start)));
        }
        return client.getBlocks(start, end);
    }

    /** 写一批；库暂时不可用时等一会儿整批重写（写到一半的残留由下一次写入清掉），次数用完就停。 */
    private void write(List<BlockWithReceipts> batch) throws InterruptedException {
        Duration wait = s.storeBackoff();
        for (int attempt = 1; ; attempt++) {
            try {
                BlockSink.WriteResult r = sink.write(batch);
                transfers += r.transfers();
                if (!r.skippedFromOtherSource().isEmpty()) {
                    skippedOtherSource += r.skippedFromOtherSource().size();
                    say("⚠ 这些块库里已经由别的数据源写过，没有覆盖（同一段块不能混用两个数据源）："
                            + abbreviate(r.skippedFromOtherSource()));
                }
                return;
            } catch (StoreUnavailableException e) {
                if (attempt >= s.storeMaxAttempts()) {
                    throw new SyncStoppedException("写库连续 " + attempt + " 次失败，停下：" + e.getMessage()
                            + "。这批没写进去，修好库后重新启动会从这里接着写", e);
                }
                say(String.format("写库失败（第 %d 次），%d 秒后整批重写：%s", attempt, wait.toSeconds(), e.getMessage()));
                sleepUnlessStopped(wait);
                if (stopRequested) {
                    throw new SyncStoppedException("收到停止信号时写库还在重试：这批没写进去，下次启动会重取");
                }
                wait = wait.multipliedBy(2).compareTo(MAX_STORE_BACKOFF) > 0 ? MAX_STORE_BACKOFF : wait.multipliedBy(2);
            }
        }
    }

    private String watch(InternalTxWatch w, List<BlockWithReceipts> blocks) {
        String alarm = null;
        for (BlockWithReceipts b : blocks) {
            int internal = 0;
            for (TransactionInfo info : b.receipts()) {
                internal += info.internalTransactions().size();
            }
            String a = w.add(b.block().number(), coverage.hasInternalTx(b.block().number()), internal);
            if (a != null && alarm == null) {
                alarm = a;
            }
        }
        return alarm;
    }

    /**
     * 金丝雀块：已知有内部交易的块。取它的回执（1 次请求），一条内部交易都没有就说明数据源现在不返回内部交易了。
     * 只看「有没有」不看条数：节点开不开 vm.saveFeaturedInternalTx，条数会不同。
     */
    private void checkCanary() {
        long n = s.canaryBlock();
        List<TransactionInfo> infos;
        try {
            infos = client.getTransactionInfos(n);
        } catch (IncompleteDataException e) {
            say("⚠ 金丝雀块 " + n + " 这次取不到，下次再查：" + e.getMessage());
            return;
        }
        if (infos.isEmpty()) {
            canaryEmpty++;
            if (canaryEmpty >= CANARY_EMPTY_LIMIT) {
                throw new SyncStoppedException("金丝雀块 " + n + " 连续 " + canaryEmpty + " 次回执是空的："
                        + "数据源可能没有这段历史的回执了。确认数据源后再启动");
            }
            say("⚠ 金丝雀块 " + n + " 的回执是空的（服务商的后端节点可能没同步好），下次再查");
            return;
        }
        canaryEmpty = 0;
        int internal = infos.stream().mapToInt(i -> i.internalTransactions().size()).sum();
        if (internal == 0) {
            throw new SyncStoppedException("金丝雀块 " + n + " 有 " + infos.size() + " 条回执，却一条内部交易都没有："
                    + "数据源现在不返回内部交易了（节点没开 vm.saveInternalTx，或服务商换了后端）。"
                    + "继续写会把「没记」当成「没有」，所以停下。确认数据源后再启动");
        }
        if (canaryBaseline == null) {
            canaryBaseline = internal;
            say("金丝雀块 " + n + "：" + internal + " 条内部交易，数据源在记内部交易 ✓");
        } else if (canaryBaseline != internal) {
            say("⚠ 金丝雀块 " + n + " 的内部交易从 " + canaryBaseline + " 条变成 " + internal + " 条："
                    + "服务商可能换了后端（开不开 vm.saveFeaturedInternalTx 条数不同）。新块照常写，"
                    + "但以后重灌旧块时，内部转账的编号可能和之前写的对不上");
            canaryBaseline = internal;
        }
    }

    private void refreshRollups() {
        try {
            sink.refreshRollups();
        } catch (RuntimeException e) {
            // 日汇总随时能从明细重算，失败不影响写明细
            say("⚠ 日汇总重算失败，下次再试（不影响写明细）：" + e.getMessage());
        }
    }

    private void printStatus() {
        long elapsedNanos = Math.max(1, ticker.nanoTime() - started);
        long requests = client.requestCount() - requestsAtStart;
        StringBuilder sb = new StringBuilder();
        sb.append(String.format("跟块：已写到 %,d，最新固化 %,d，落后 %,d 块", tailNext - 1, latestSeen,
                Math.max(0, latestSeen - (tailNext - 1))));
        if (lastWrittenTimeMs > 0) {
            sb.append(String.format("（数据比现在晚 %d 秒）", Math.max(0, (ticker.currentTimeMillis() - lastWrittenTimeMs) / 1000)));
        }
        sb.append(String.format("；本次写了 %,d 块", tailBlocks));
        if (tailStuckSince >= 0) {
            sb.append(String.format("\n   ⚠ 跟块卡了 %d 秒：%s", Duration.ofNanos(ticker.nanoTime() - tailStuckSince).toSeconds(),
                    tailProblem));
        }
        if (s.backfillEnabled()) {
            sb.append(String.format("\n   回填：%s，本次写了 %,d 块", backfillState, backfillBlocks));
            if (plan != null) {
                sb.append(String.format("，这一轮还剩约 %,d 块没扫", plan.remainingBlocks()));
            }
        }
        sb.append(String.format("\n   请求：本次 %,d 次（按这个速度每天约 %,d 次）；转账 %,d 条",
                requests, (long) (requests * 86_400e9 / elapsedNanos), transfers));
        if (skippedOtherSource > 0) {
            sb.append(String.format("；%,d 块因别的数据源写过而跳过", skippedOtherSource));
        }
        sb.append("\n   内部交易：跟块 ").append(tailWatch.summary());
        if (backfillBlocks > 0) {
            sb.append("；回填 ").append(backfillWatch.summary());
        }
        say(sb.toString());
    }

    private Result finish(int code, String reason) {
        try {
            printStatus();
        } catch (RuntimeException e) {
            say("（打印进度失败：" + e + "）");
        }
        say((code == 0 ? "sync 停止：" : "✗ sync 停止：") + reason);
        return new Result(code, reason);
    }

    private void sleepUnlessStopped(Duration total) throws InterruptedException {
        long end = ticker.nanoTime() + total.toNanos();
        while (!stopRequested) {
            long left = end - ticker.nanoTime();
            if (left <= 0) {
                return;
            }
            ticker.sleep(Duration.ofNanos(Math.min(left, MAX_SLEEP.toNanos())));
        }
    }

    private void say(String line) {
        out.println("[" + TIME.format(Instant.ofEpochMilli(ticker.currentTimeMillis())) + " UTC] " + line);
    }

    private static String abbreviate(List<Long> blocks) {
        return blocks.size() <= 5 ? blocks.toString()
                : blocks.subList(0, 5) + " 等 " + blocks.size() + " 块";
    }
}
