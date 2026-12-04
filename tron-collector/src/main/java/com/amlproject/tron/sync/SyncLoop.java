package com.amlproject.tron.sync;

import com.amlproject.tron.node.BlockWithReceipts;
import com.amlproject.tron.node.HistoryCoverage;
import com.amlproject.tron.node.IncompleteDataException;
import com.amlproject.tron.node.NodeException;
import com.amlproject.tron.node.TronNodeClient;
import com.amlproject.tron.node.model.Block;
import com.amlproject.tron.node.model.TransactionInfo;

import java.io.IOException;
import java.io.PrintStream;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

/**
 * 阶段 3：持续跟新块，空闲时按额度回填历史。单线程，一个循环里轮流做这几件事：
 *
 * <ol>
 *   <li><b>跟新块</b>（优先）：每隔 poll-interval 问一次最新固化块，把 [已写到的下一块, 最新块] 取回来写库。
 *       落后时一批一批不等待连着取，直到追上。</li>
 *   <li><b>回填</b>（空闲时）：在 [回填下界, 跟块起点) 里从新往旧找没提交的块，一批批补。回填下界是库里最小的块
 *       （或 --backfill-from，取小的），所以库里已有范围内的缺口（停机、追块上限、手动 ingest 留下的）一定会补上。
 *       每批先从令牌桶里拿够「1 + 块数」个令牌（每天最多 N 次请求），拿不够就等。
 *       节点自己在追块时（最新固化块比现在晚超过 max-node-lag）不回填，让节点先追，见 {@link #nodeBehind}；
 *       和节点追块一起跑时改看硬盘压力，硬盘成了瓶颈就停，见 {@link #ioBusy}。
 *       取块和取回执可以几个请求同时发（parallel-requests），见 {@link #fetchTogether}。</li>
 *   <li><b>检查</b>：每小时取一次金丝雀块的回执，确认数据源还在记内部交易；跟块、回填时顺手数内部交易，
 *       连续 N 块都没有就报警。</li>
 *   <li><b>日汇总</b>：启动后马上、之后每小时重算一次已经完整的 UTC 天。</li>
 * </ol>
 *
 * <p>为什么跟块和回填不重叠：跟块只写 ≥ 跟块起点的块，回填只写 &lt; 跟块起点的块，同一个块不会有两个写入者。
 * 跟块起点每次启动重新算（库里已提交的最大块号 + 1），不用另外存。
 *
 * <p>出错怎么办：
 * <ul>
 *   <li>节点出错（{@link NodeException} 及其子类：数据源暂时没有这块、回执不全、服务商故障重试用完、返回了看不懂的数据）：
 *       跟块停在这块，越等越久地再试（最长每分钟一次），绝不跳过、不退出，状态行里一直报「跟块卡了」；
 *       回填把这一批记成失败，下一轮再补，连续几批失败就暂停一会儿。服务商的故障会自己好，常驻进程不该因此退出</li>
 *   <li>回填写库时数据或程序出错（解析器没见过的交易之类）：重试也一样，只停回填，跟块照常</li>
 *   <li>写库重试用完、内部交易检查不过、配置错误：整个 sync 停下，退出码 1</li>
 * </ul>
 * 启动时连不上节点或库也直接退出：一开始就不对，多半是配置问题，早报早改。
 *
 * <p>不是线程安全的；{@link #requestStop()} 可以从别的线程（Ctrl-C）调用。
 */
public final class SyncLoop {

    private static final DateTimeFormatter TIME = DateTimeFormatter.ofPattern("MM-dd HH:mm:ss").withZone(ZoneOffset.UTC);
    private static final Duration MAX_SLEEP = Duration.ofSeconds(1);
    private static final Duration MAX_STORE_BACKOFF = Duration.ofMinutes(1);
    /** 跟块卡住时，再试的间隔越拉越长，最长这么久。 */
    static final Duration MAX_STUCK_POLL = Duration.ofMinutes(1);
    /**
     * 回填连续几批一个块都没取到就暂停 retry-pause 再试。服务商故障时不用把整轮都试一遍；回执边界配低了
     * （比如 ZAN 漏配 2,447,391）时，白费的请求也被限在「每 5 分钟 5 批」，约是回填额度的三分之一，日志每次都会提醒。
     */
    static final int BACKFILL_FAILED_BATCH_LIMIT = 5;

    /** 暂时性的问题（节点或库暂时连不上、写库重试用完、没想到的程序错误）：过一会儿重启接着跑就好，不会写出错的数据。 */
    public static final int EXIT_RETRY = 1;
    /**
     * 要人看：继续写会写出错的数据（数据源不记内部交易了），或者配置错了重启也没用。
     * 服务器上 systemd 对这个退出码不自动重启（RestartPreventExitStatus=3），免得每次重启再写一段坏数据才又报警。
     */
    public static final int EXIT_NEEDS_HUMAN = 3;

    /** @param exitCode 0 = 正常停下（到时间或收到停止信号），{@link #EXIT_RETRY}，{@link #EXIT_NEEDS_HUMAN} */
    public record Result(int exitCode, String reason) {
    }

    private final TronNodeClient client;
    private final BlockSink sink;
    private final SyncSettings s;
    private final Ticker ticker;
    private final PrintStream out;
    private final HistoryCoverage coverage;
    private final IoPressure io;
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
    /** 上次轮询时，节点的最新固化块比现在晚多少毫秒；-1 = 不知道（还没问过，或者上次问出错了）。 */
    private long nodeLagMs = -1;
    private boolean pausedForNode;
    private long pausedForNodeSince;
    /** 回填并行取块、取回执的线程；parallel-requests = 1 时没有（一个一个取，和原来一样）。 */
    private ExecutorService receiptPool;
    // 回填用时（上次状态行以来，只算写进去的批）：批数、块数、取块、块和回执都到、写库，看瓶颈在哪一步
    private int timedBatches;
    private long timedBlocks;
    private long blocksNanos;
    private long fetchNanos;
    private long writeNanos;
    // 硬盘压力：上次读到的值（-1 = 读不到）、暂停状态、暂停过几次、一共停了多久
    private double ioPressure = -1;
    private String ioProblem;
    private boolean pausedForIo;
    private long pausedForIoSince;
    private long ioPausedNanos;
    private int ioPauses;
    private boolean ioPauseLogged;

    // ---- 其他 ----
    private long started;
    private long requestsAtStart;
    private long transfers;
    private long skippedOtherSource;
    private long nextPollAt;
    private long nextStatusAt;
    private long nextCanaryAt;
    private long nextRollupAt;

    public SyncLoop(TronNodeClient client, BlockSink sink, SyncSettings settings, PrintStream out) {
        this(client, sink, settings, out, Ticker.SYSTEM);
    }

    SyncLoop(TronNodeClient client, BlockSink sink, SyncSettings settings, PrintStream out, Ticker ticker) {
        this(client, sink, settings, out, ticker, IoPressure.file(settings.ioPressureFile()));
    }

    SyncLoop(TronNodeClient client, BlockSink sink, SyncSettings settings, PrintStream out, Ticker ticker,
             IoPressure io) {
        this.client = client;
        this.sink = sink;
        this.s = settings;
        this.out = out;
        this.ticker = ticker;
        this.coverage = client.historyCoverage();
        this.io = io;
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
                    boolean waitBeforeNext = tailStep();
                    long t = ticker.nanoTime();
                    nextPollAt = waitBeforeNext ? t + pollDelay(t) : t;
                    continue;
                }
                if (backfillReady(now)) {
                    backfillStep();
                    continue;
                }
                // 最多睡 1 秒就回来看一眼：状态、汇总、金丝雀、回填令牌、截止时间晚 1 秒以内无所谓；只有轮询按点来。
                // 按「还差多久」比，不按绝对时刻比：nanoTime 的起点是任意的（可以是负数）
                ticker.sleep(Duration.ofNanos(Math.max(0, Math.min(MAX_SLEEP.toNanos(), nextPollAt - now))));
            }
            return finish(0, "收到停止信号");
        } catch (SyncStoppedException e) {
            return finish(e.exitCode(), e.getMessage());
        } catch (NodeException e) {
            // 只会来自启动阶段：运行中的节点错误跟块、回填各自处理
            return finish(EXIT_RETRY, "启动时节点出错（检查节点地址、Key、网络）：" + e.getMessage());
        } catch (StoreUnavailableException e) {
            return finish(EXIT_RETRY, "库连不上：" + e.getMessage());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return finish(EXIT_RETRY, "被中断");
        } catch (RuntimeException e) {
            e.printStackTrace(out);
            // 没想到的错误按暂时性的算：提交记录最后写，这批没写完的块不会被当成写好了，重启只是从这块重来
            return finish(EXIT_RETRY, "意外错误（数据或程序问题），需要人看：" + e);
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
        // 日汇总启动后马上算一次：等满一个间隔的话，每重启一次 address_daily 就晚一小时。只算没算过或变了的天，没有就很快
        nextRollupAt = now;
        long latest = client.latestSolidifiedBlockNumber();
        latestSeen = latest;
        if (s.canaryBlock() >= 0) {
            if (!coverage.hasInternalTx(s.canaryBlock())) {
                throw new SyncStoppedException("配置错误：金丝雀块 " + s.canaryBlock() + " 在数据源的内部交易边界之前（"
                        + coverage.describe() + "），查它没有意义。sync.canary.block 要选边界之后、已知有内部交易的块");
            }
            if (s.canaryBlock() > latest) {
                throw new SyncStoppedException(String.format("配置错误：金丝雀块 %,d 比数据源的最新固化块 %,d 还新（写错了？）。"
                        + "sync.canary.block 要选已知有内部交易的老块", s.canaryBlock(), latest));
            }
            checkCanary();
            nextCanaryAt = ticker.nanoTime() + s.canaryInterval().toNanos();
        } else {
            say("金丝雀块检查：关闭（sync.canary.block = -1）");
        }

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
                            + "跟块从最新的 %,d 开始，中间的缺口由回填按额度补%s",
                    max.getAsLong(), latest - max.getAsLong(), s.maxCatchUpBlocks(), latest,
                    s.backfill() ? "" : "。这次关了回填（--no-backfill），下次不加这个参数启动就会补"));
        } else {
            tailNext = max.getAsLong() + 1;
            say(String.format("从块 %,d 接着跟（落后 %,d 块）", tailNext, latest - max.getAsLong()));
        }
        tailStart = tailNext;
        nextPollAt = ticker.nanoTime();

        if (!s.backfill()) {
            say("回填：关闭（--no-backfill）");
            return;
        }
        // 回填下界 = 库里最小的块（和 --backfill-from 取小的）：库里已有范围内的缺口一定在回填范围里，
        // 不管它是停机、追块上限还是手动 ingest 留下的，也不管重启多少次
        OptionalLong min = sink.minCommitted();
        long wanted;
        if (s.backfillFromBlock() >= 0) {
            wanted = min.isPresent() ? Math.min(s.backfillFromBlock(), min.getAsLong()) : s.backfillFromBlock();
        } else if (min.isPresent()) {
            wanted = min.getAsLong();
        } else {
            say("回填：库是空的，没有要补的缺口（要补更早的历史，用 --backfill-from 块号）");
            backfillState = "没有要补的";
            return;
        }
        // 0 号块（创世块）的交易是初始分配，没有回执；回执边界之前的块数据源拿不到。从两者之后开始
        backfillFrom = Math.max(wanted, Math.max(1, coverage.receiptsFromBlock()));
        if (backfillFrom != wanted) {
            say(String.format("回填下界从 %,d 抬到 %,d（创世块没有回执；%s）", wanted, backfillFrom, coverage.describe()));
        }
        if (backfillFrom >= tailStart) {
            say(String.format("回填：范围是空的（下界 %,d ≥ 跟块起点 %,d）", backfillFrom, tailStart));
            backfillState = "范围是空的";
            return;
        }
        budget = new TokenBucket(s.backfillRequestsPerDay(), s.backfillBatchBlocks() + 1, ticker.nanoTime());
        if (s.backfillMaxIoPressure() > 0) {
            say(String.format("回填看硬盘压力：%s 里 full avg10 超过 %.1f%% 暂停，回到 %.1f%% 以内再继续",
                    s.ioPressureFile(), s.backfillMaxIoPressure(), s.backfillMaxIoPressure() / 2));
            // 启动时读不到不退出，和运行中一样只停回填：节点服务停着时它的 cgroup 目录不在，退出的话 systemd 重试几次
            // 就放弃，跟块也跟着停。路径写错（或者不是 Linux）会在下面这行和每分钟的状态行里一直说
            try {
                ioPressure = io.fullAvg10();
                say(String.format("  现在 %.1f%%", ioPressure));
            } catch (IOException e) {
                ioProblem = e.getMessage();
                say("⚠ 读不到硬盘压力：" + e.getMessage() + "。回填先暂停，读到了再继续；跟新块照常。"
                        + "路径写错就改 sync.backfill.io-pressure-file，不看硬盘压力就把 sync.backfill.max-io-pressure 设成 0"
                        + "（只有 Linux 有这个数）");
            }
        }
        if (s.backfillParallelRequests() > 1) {
            receiptPool = Executors.newFixedThreadPool(s.backfillParallelRequests(),
                    Thread.ofVirtual().name("backfill-receipts-", 0).factory());
            say("回填同时发 " + s.backfillParallelRequests() + " 个请求（取块和取回执合计，sync.backfill.parallel-requests）");
        }
        newPass(ticker.nanoTime());
        long size = tailStart - backfillFrom;
        long perDay = Math.max(1, blocksPerDay());
        say(String.format("回填：[%,d, %,d)，共 %,d 块（下界是%s），只补里面没提交的块，从新往旧；%s；%s", backfillFrom, tailStart,
                size, s.backfillFromBlock() >= 0 && s.backfillFromBlock() == wanted ? " --backfill-from" : "库里最小的块",
                budget.unlimited() ? "请求不限额" : String.format("每天最多 %,d 次请求（约 %,d 块；这段全缺的话要约 %,d 天）",
                        s.backfillRequestsPerDay(), perDay, (size + perDay - 1) / perDay),
                s.backfillMaxNodeLag().isZero() ? "不看节点落后多少（sync.backfill.max-node-lag-ms = 0）"
                        : "节点落后超过 " + human(s.backfillMaxNodeLag().toMillis()) + "时暂停，让节点先追块"));
    }

    private long blocksPerDay() {
        long perBatch = s.backfillBatchBlocks() + 1L;
        return s.backfillRequestsPerDay() / perBatch * s.backfillBatchBlocks();
    }

    // =====================================================================
    // 跟新块
    // =====================================================================

    /** @return true = 已经追上或卡住了，等一会儿再问；false = 还落后，马上接着取 */
    private boolean tailStep() throws InterruptedException {
        Block latestBlock;
        try {
            latestBlock = client.latestSolidifiedBlock();
        } catch (NodeException e) {
            nodeLagMs = -1;
            tailProblem(e);
            return true;
        }
        // 本机时钟比块时间慢时会算出负数，当 0（节点不可能领先现在）
        nodeLagMs = Math.max(0, ticker.currentTimeMillis() - latestBlock.timestampMs());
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
        } catch (NodeException e) {
            tailProblem(e);
            return true;
        }
        List<BlockWithReceipts> ready = new ArrayList<>();
        NodeException stuckAt = null;
        for (Block b : blocks) {
            try {
                ready.add(BlockWithReceipts.of(b, client.getTransactionInfos(b.number()), coverage));
            } catch (NodeException e) {
                // 只写到这块之前：跟块绝不跳过块，下次轮询从这块重取
                stuckAt = e;
                break;
            }
        }
        if (!ready.isEmpty()) {
            write(ready);
            BlockWithReceipts lastReady = ready.get(ready.size() - 1);
            tailNext = lastReady.block().number() + 1;
            lastWrittenTimeMs = lastReady.block().timestampMs();
            tailBlocks += ready.size();
            if (tailStuckSince >= 0) {
                say(String.format("跟块恢复：块 %,d 起写进去了（卡了 %d 秒）", ready.get(0).block().number(),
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
        }
        if (stuckAt != null || ready.isEmpty()) {
            if (stuckAt != null) {
                tailProblem(stuckAt);
            }
            return true;
        }
        return ready.get(ready.size() - 1).block().number() == latest;
    }

    private void tailProblem(NodeException e) {
        if (tailStuckSince < 0) {
            tailStuckSince = ticker.nanoTime();
        }
        tailProblem = e.getMessage();
    }

    /**
     * 下次轮询前等多久。正常是 poll-interval；卡住时等「已经卡了多久」（3、3、6、12……秒），最长 1 分钟：
     * 服务商出故障时少打扰它、少烧额度，故障一好最多 1 分钟就能接上。不另外记状态，只看卡住的起点。
     */
    private long pollDelay(long now) {
        long poll = s.pollInterval().toNanos();
        if (tailStuckSince < 0) {
            return poll;
        }
        return Math.min(Math.max(poll, MAX_STUCK_POLL.toNanos()), Math.max(poll, now - tailStuckSince));
    }

    // =====================================================================
    // 回填
    // =====================================================================

    private boolean backfillReady(long now) {
        if (plan == null || now - backfillResumeAt < 0 || nodeBehind(now) || ioBusy(now)) {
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

    /**
     * 节点追块优先：上次轮询时节点的最新固化块比现在晚超过上限，或者上次没问到（节点出错），就不回填；
     * 回到上限的一半以内才继续。回填取的老块也是节点从它的硬盘上读出来的，节点落后时再加这份读压力，它追得更慢；
     * 节点出错时不知道它怎么了，也先不加压。门槛一高一低，落后在上限附近来回晃时不会一会儿停一会儿开。
     * 只在状态变化时打一行日志；暂停期间令牌桶最多攒一批，继续时不会连发。
     */
    private boolean nodeBehind(long now) {
        long limit = s.backfillMaxNodeLag().toMillis();
        if (limit == 0) {
            return false;
        }
        boolean behind = nodeLagMs < 0 || nodeLagMs > (pausedForNode ? limit / 2 : limit);
        if (behind && !pausedForNode) {
            pausedForNode = true;
            pausedForNodeSince = now;
            say("回填暂停：" + nodeLagText() + "（上限 " + human(limit) + "，sync.backfill.max-node-lag-ms）。"
                    + "节点追块优先，回到 " + human(limit / 2) + "以内再继续；跟新块照常");
        } else if (!behind && pausedForNode) {
            pausedForNode = false;
            say("回填继续：节点落后回到 " + human(nodeLagMs) + "（暂停了 "
                    + human(Duration.ofNanos(now - pausedForNodeSince).toMillis()) + "）");
        }
        return behind;
    }

    /**
     * 和节点追块一起跑时的刹车：硬盘压力（PSI full avg10）超过上限就不回填，回到一半以内才继续；读不到也不回填
     * （没有刹车时不跑，启动时读不到也一样），跟块不受影响。full 高 = 所有没闲着的任务同时卡在等硬盘，硬盘成了瓶颈，节点追块也在等。
     * 压力随回填一开一停来回变，暂停开开停停是正常的：只在第一次暂停时打一行日志，之后的次数和时长记在状态行里。
     * 每次要发一批之前读一次（读 /proc 很便宜，内核每 2 秒更新一次）。
     */
    private boolean ioBusy(long now) {
        double limit = s.backfillMaxIoPressure();
        if (limit <= 0) {
            return false;
        }
        try {
            ioPressure = io.fullAvg10();
            ioProblem = null;
        } catch (IOException e) {
            if (ioProblem == null) {
                say("⚠ 读不到硬盘压力（" + s.ioPressureFile() + "）：" + e.getMessage()
                        + "。回填暂停，读到了再继续（没有刹车时不跑）；跟新块照常");
            }
            ioPressure = -1;
            ioProblem = e.getMessage();
        }
        boolean busy = ioPressure < 0 || ioPressure > (pausedForIo ? limit / 2 : limit);
        if (busy && !pausedForIo) {
            pausedForIo = true;
            pausedForIoSince = now;
            ioPauses++;
            if (!ioPauseLogged && ioPressure >= 0) {
                ioPauseLogged = true;
                say(String.format("回填第一次因为硬盘压力暂停：full avg10 = %.1f%%，超过上限 %.1f%%（sync.backfill.max-io-pressure），"
                        + "回到 %.1f%% 以内再继续。之后每次暂停只记在状态行里", ioPressure, limit, limit / 2));
            }
        } else if (!busy && pausedForIo) {
            pausedForIo = false;
            ioPausedNanos += now - pausedForIoSince;
        }
        return busy;
    }

    private String nodeLagText() {
        return nodeLagMs < 0 ? "上次没问到节点的最新固化块，不知道它落后多少"
                : "节点的最新固化块比现在晚 " + human(nodeLagMs);
    }

    /** 给人看的时长：10.0 天、3.5 小时、10 分钟、10 分 3 秒、40 秒。一小时以内到秒，免得「晚 10 分钟，超过上限 10 分钟」。 */
    static String human(long ms) {
        if (ms >= 86_400_000L) {
            return String.format("%.1f 天", ms / 86_400_000.0);
        }
        if (ms >= 3_600_000L) {
            return String.format("%.1f 小时", ms / 3_600_000.0);
        }
        long sec = ms / 1_000;
        if (sec < 60) {
            return sec + " 秒";
        }
        return sec % 60 == 0 ? sec / 60 + " 分钟" : sec / 60 + " 分 " + sec % 60 + " 秒";
    }

    /** 取一批块要几次请求：一个块用 getblockbynum，多个块用 getblockbylimitnext；再加每块一次回执。 */
    private static int cost(BackfillPlan.Range r) {
        return 1 + r.size();
    }

    private void backfillStep() throws InterruptedException {
        BackfillPlan.Range r = pending;
        pending = null;
        long t0 = ticker.nanoTime();
        Fetched f;
        try {
            f = receiptPool == null ? fetchInTurn(r) : fetchTogether(r);
        } catch (NodeException e) {
            // 取块失败：这一批一个块都没有，下一轮再补
            passFailed += r.size();
            lastBackfillProblem = "块 " + r + "：" + e.getMessage();
            batchFailed();
            return;
        }
        List<BlockWithReceipts> ready = f.ready();
        if (ready.isEmpty()) {
            batchFailed();
            return;
        }
        failedBatchesInARow = 0;
        long t1 = ticker.nanoTime();
        try {
            write(ready);
        } catch (SyncStoppedException e) {
            throw e;
        } catch (RuntimeException e) {
            // 数据或程序问题（解析器没见过的交易形状之类）：重试也一样，停回填；跟块写的是别的块，不受影响
            e.printStackTrace(out);
            stopBackfill(String.format("写块 %,d – %,d 时出错（数据或程序问题，要人看）：%s。跟新块不受影响",
                    ready.get(0).block().number(), ready.get(ready.size() - 1).block().number(), e));
            return;
        }
        passWritten += ready.size();
        backfillBlocks += ready.size();
        timedBatches++;
        timedBlocks += ready.size();
        blocksNanos += f.blocksAt() - t0;
        fetchNanos += t1 - t0;
        writeNanos += ticker.nanoTime() - t1;
        String alarm = watch(backfillWatch, ready);
        if (alarm != null) {
            stopBackfill("回填时 " + alarm + "。最可能是配置漏了数据源的内部交易边界（node.history.internal-tx-from-block，"
                    + "ZAN 是 61,639,105）；如果是很早的历史（2019 年以前合约很少），也可能是正常现象，调大或关掉 "
                    + "sync.internal-tx.silence-blocks。这些块已经写进库，配好边界后要整段重灌。跟新块不受影响");
        }
    }

    /** 一批取回来的块（取不到回执的块已经记成失败、不在里面），和取块那一步做完的时刻（看用时）。 */
    private record Fetched(List<BlockWithReceipts> ready, long blocksAt) {
    }

    /**
     * parallel-requests = 1：先取块，再一块一块取回执。某块的回执取不到只记失败、下一轮再补，同一批的其他块照写。
     *
     * @throws NodeException 取块失败（整批下一轮再补）
     */
    private Fetched fetchInTurn(BackfillPlan.Range r) {
        List<Block> blocks = fetch(r.start(), r.end());
        long blocksAt = ticker.nanoTime();
        List<BlockWithReceipts> ready = new ArrayList<>();
        for (Block b : blocks) {
            try {
                ready.add(BlockWithReceipts.of(b, client.getTransactionInfos(b.number()), coverage));
            } catch (NodeException e) {
                receiptsFailed(e);
            }
        }
        return new Fetched(ready, blocksAt);
    }

    /**
     * parallel-requests > 1：取块和这批每块的回执一起交给线程池，同一时刻在节点上的请求合计不超过 parallel-requests。
     * 回执只要块号、不用等块，所以不必先等取块：服务器上一批 100 块的取块（getblockbylimitnext，约 35 MB）要 1.3–1.5 秒，
     * 原来这段时间回执一个都没在取。取块最慢，最先交出去，池子先跑它。
     *
     * <p>出错和一个一个取时一样：取块失败整批下一轮再补，还排着队的回执请求取消（已经在路上的结果扔掉，不白发一整批）；
     * 某块的回执取不到（或和块对不上）只记失败，同一批的其他块照写；节点错误以外的异常（程序问题）照旧往上抛。
     * 结果按块号顺序。
     *
     * @throws NodeException 取块失败
     */
    private Fetched fetchTogether(BackfillPlan.Range r) throws InterruptedException {
        Future<List<Block>> blocksF = receiptPool.submit(() -> fetch(r.start(), r.end()));
        List<Future<List<TransactionInfo>>> infos = new ArrayList<>(r.size());
        for (long n = r.start(); n < r.end(); n++) {
            long number = n;
            infos.add(receiptPool.submit(() -> client.getTransactionInfos(number)));
        }
        List<Block> blocks;
        try {
            blocks = result(blocksF);
        } catch (RuntimeException | Error e) {
            infos.forEach(f -> f.cancel(false));
            throw e;
        }
        long blocksAt = ticker.nanoTime();
        List<BlockWithReceipts> ready = new ArrayList<>();
        for (Block b : blocks) {
            long i = b.number() - r.start();
            if (i < 0 || i >= infos.size()) {
                throw new IllegalStateException("取块 " + r + " 返回了区间外的块 " + b.number() + "（违反 getBlocks 的约定）");
            }
            try {
                ready.add(BlockWithReceipts.of(b, result(infos.get((int) i)), coverage));
            } catch (NodeException e) {
                receiptsFailed(e);
            }
        }
        return new Fetched(ready, blocksAt);
    }

    /** 等线程池里的一个请求做完，把它抛的异常原样抛出来（NodeException 留给调用方记失败，其他的是程序问题）。 */
    private static <T> T result(Future<T> f) throws InterruptedException {
        try {
            return f.get();
        } catch (ExecutionException e) {
            switch (e.getCause()) {
                case RuntimeException re -> throw re;
                case Error er -> throw er;
                default -> throw new IllegalStateException(e.getCause());
            }
        }
    }

    /** 这一块下一轮再试；同一批的其他块照写。 */
    private void receiptsFailed(NodeException e) {
        passFailed++;
        lastBackfillProblem = e.getMessage();
    }

    /** 连续几批一个块都没取到：暂停一会儿再试（不是永久停）。 */
    private void batchFailed() {
        failedBatchesInARow++;
        if (failedBatchesInARow >= BACKFILL_FAILED_BATCH_LIMIT) {
            say(String.format("⚠ 回填连续 %d 批一个块都没取到（最后一次：%s），暂停 %d 秒再试。"
                            + "一直这样的话，可能是数据源故障，也可能是回执边界配低了（node.history.receipts-from-block，"
                            + "用 coverage 命令实测）。跟新块不受影响",
                    failedBatchesInARow, lastBackfillProblem, s.backfillRetryPause().toSeconds()));
            failedBatchesInARow = 0;
            backfillResumeAt = ticker.nanoTime() + s.backfillRetryPause().toNanos();
        }
    }

    private void endPass(long now) {
        if (passWritten == 0 && passFailed == 0) {
            say(String.format("回填完成：[%,d, %,d) 全部已提交（第 %d 轮核对没有缺口）", backfillFrom, tailStart, pass));
            backfillState = "完成";
            plan = null;
            return;
        }
        if (passFailed > 0) {
            say(String.format("回填第 %d 轮：写了 %,d 块，%,d 块暂时取不到（最后一次：%s），%d 秒后再扫一轮",
                    pass, passWritten, passFailed, lastBackfillProblem, s.backfillRetryPause().toSeconds()));
        }
        newPass(passFailed > 0 ? now + s.backfillRetryPause().toNanos() : now);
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

    /** 回填停到进程退出（下次启动再试）。原因留在状态里，之后每分钟的状态行都会带上。 */
    private void stopBackfill(String why) {
        say("⚠ 回填停止：" + why);
        backfillState = "已停止（" + why + "）";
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
                    throw SyncStoppedException.retryLater("写库连续 " + attempt + " 次失败，停下：" + e.getMessage()
                            + "。这批没写进去，修好库后重新启动会从这里接着写", e);
                }
                say(String.format("写库失败（第 %d 次），%d 秒后整批重写：%s", attempt, wait.toSeconds(), e.getMessage()));
                sleepUnlessStopped(wait);
                if (stopRequested) {
                    throw SyncStoppedException.stopRequested("收到停止信号时写库还在重试：这批没写进去，下次启动会重取");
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
     * 金丝雀块：已知有内部交易的块。取它的块和回执（2 次请求），核对回执齐全后，一条内部交易都没有就说明数据源现在
     * 不返回内部交易了，停下。取不到、回执不全只是「这次查不了」，下次再查：这时不会有错的数据写进库。
     * 只看「有没有」不看条数：节点开不开 vm.saveFeaturedInternalTx，条数会不同（条数打在日志里，变了人能看到）。
     */
    private void checkCanary() {
        long n = s.canaryBlock();
        BlockWithReceipts b;
        try {
            Block block = client.getBlock(n).orElseThrow(() -> new IncompleteDataException("数据源上没有块 " + n));
            b = BlockWithReceipts.of(block, client.getTransactionInfos(n), coverage);
        } catch (NodeException e) {
            say("⚠ 金丝雀块 " + n + " 这次取不到，下次再查：" + e.getMessage());
            return;
        }
        int internal = 0;
        for (TransactionInfo info : b.receipts()) {
            internal += info.internalTransactions().size();
        }
        if (internal == 0) {
            throw new SyncStoppedException("金丝雀块 " + n + " 的 " + b.receipts().size() + " 条回执齐全，却一条内部交易都没有："
                    + "数据源现在不返回内部交易了（节点没开 vm.saveInternalTx，或服务商换了后端）。"
                    + "继续写会把「没记」当成「没有」，所以停下。确认数据源后再启动");
        }
        say("金丝雀块 " + n + "：" + internal + " 条内部交易，数据源在记内部交易 ✓");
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
        if (s.backfill()) {
            sb.append(String.format("\n   回填：%s，本次写了 %,d 块", backfillState, backfillBlocks));
            if (plan != null && pausedForNode) {
                sb.append("，暂停中（").append(nodeLagText()).append("，回到 ")
                        .append(human(s.backfillMaxNodeLag().toMillis() / 2)).append("以内再继续）");
            }
            if (plan != null) {
                sb.append(String.format("，这一轮还剩约 %,d 块没扫", plan.remainingBlocks()));
            }
            if (timedBatches > 0) {
                sb.append(String.format("\n   回填每批平均（最近 %,d 批，共 %,d 块）：取块 %.2f 秒，块和回执都到 %.2f 秒，写库 %.2f 秒",
                        timedBatches, timedBlocks, blocksNanos / 1e9 / timedBatches, fetchNanos / 1e9 / timedBatches,
                        writeNanos / 1e9 / timedBatches));
                timedBatches = 0;
                timedBlocks = 0;
                blocksNanos = 0;
                fetchNanos = 0;
                writeNanos = 0;
            }
            if (plan != null && s.backfillMaxIoPressure() > 0) {
                long paused = ioPausedNanos + (pausedForIo ? ticker.nanoTime() - pausedForIoSince : 0);
                sb.append(String.format("\n   硬盘压力 %s（上限 %.1f%%）%s；因硬盘压力暂停过 %d 次，共 %s",
                        ioPressure < 0 ? "读不到：" + ioProblem : String.format("%.1f%%", ioPressure),
                        s.backfillMaxIoPressure(), pausedForIo ? "，暂停中" : "", ioPauses,
                        human(Duration.ofNanos(paused).toMillis())));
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
        if (receiptPool != null) {
            receiptPool.shutdownNow();
        }
        try {
            printStatus();
        } catch (RuntimeException e) {
            say("（打印进度失败：" + e + "）");
        }
        say((code == 0 ? "sync 停止：" : code == EXIT_NEEDS_HUMAN ? "✗ sync 停止（退出码 3，要人看）：" : "✗ sync 停止：") + reason);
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
