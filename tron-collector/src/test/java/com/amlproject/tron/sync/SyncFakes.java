package com.amlproject.tron.sync;

import com.amlproject.tron.node.BlockWithReceipts;
import com.amlproject.tron.node.HistoryCoverage;
import com.amlproject.tron.node.IncompleteDataException;
import com.amlproject.tron.node.NodeException;
import com.amlproject.tron.node.TronNodeClient;
import com.amlproject.tron.node.model.Block;
import com.amlproject.tron.node.model.Transaction;
import com.amlproject.tron.node.model.TransactionInfo;
import com.amlproject.tron.node.model.contract.TransferContract;
import com.amlproject.tron.node.model.contract.TriggerSmartContract;

import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.Set;
import java.util.SortedSet;
import java.util.TreeSet;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.LongPredicate;
import java.util.function.LongUnaryOperator;

/** sync 测试用的假时钟、假链、假库。 */
final class SyncFakes {

    private SyncFakes() {
    }

    /** 假时钟：sleep 只把时间往前拨，几秒能「跑」完几天。 */
    static final class FakeTicker implements Ticker {
        /** volatile：并行回填时取块的线程也会读它（测用时的钩子还会拨它）。 */
        volatile long nanos = 1_000_000_000_000L;
        final long wallStartMs = 1_764_720_000_000L; // 2025-12-03 00:00 UTC

        @Override
        public long nanoTime() {
            return nanos;
        }

        @Override
        public long currentTimeMillis() {
            return wallStartMs + (nanos - 1_000_000_000_000L) / 1_000_000;
        }

        @Override
        public void sleep(Duration d) {
            nanos += Math.max(1, d.toNanos());
        }

        void advance(Duration d) {
            nanos += d.toNanos();
        }
    }

    /**
     * 假链：时间每过 3 秒长出一个固化块。每块两笔交易，第二笔带一条内部交易（可以按块号关掉）。
     * 记下每次请求，方便算「每块花了几次请求」「回填花了几次请求」。
     */
    static final class FakeChain implements TronNodeClient {
        final FakeTicker ticker;
        final long heightAtStart;
        final long startNanos;
        HistoryCoverage coverage = HistoryCoverage.FULL;
        /** 现实：这个块号以下的块没有内部交易（数据源没记）。 */
        long noInternalBelow = 0;
        /** 现实：从这个块号起没有内部交易（数据源不记了）。 */
        long noInternalFrom = Long.MAX_VALUE;
        /** 现实：这个块号以下的块取回执是空的（数据源没有回执）。 */
        long noReceiptsBelow = 0;
        /** 块号 → 还要返回几次「回执不全」。 */
        final Map<Long, Integer> incompleteTimes = new HashMap<>();
        /** 这些块的回执永远不全。 */
        final Set<Long> alwaysIncomplete = new HashSet<>();
        /** 下一次任何请求抛这个异常。 */
        RuntimeException failNext;
        /** 服务商故障：假链创建后第 [outageFrom, outageUntil) 这段时间里，任何请求都抛 NodeException（像重试用完的 502）。 */
        Duration outageFrom;
        Duration outageUntil;
        /** 这些块的回执永远抛 NodeException（服务商老历史的脏数据：回执里混入别的块之类）。 */
        final Set<Long> nodeErrorReceipts = new HashSet<>();
        /** 金丝雀块的回执：null = 正常（带内部交易）。 */
        List<TransactionInfo> canaryReceipts;
        /** 从第二次查金丝雀块起改用这个回执（null = 不变）。 */
        List<TransactionInfo> canaryReceiptsLater;
        long canaryBlock = -1;
        int canaryCalls;

        long requests;
        /** 取回执的块号，按请求顺序。 */
        final List<Long> receiptRequests = new ArrayList<>();
        int nowBlockCalls;
        int getBlockCalls;
        int getBlocksCalls;
        /** 判断一个块号算不算「回填」，统计回填花的请求。 */
        LongPredicate isBackfill = n -> false;
        long backfillRequests;
        /** 每次回填请求时，假链创建后过了几秒。 */
        final List<Long> backfillRequestSeconds = new ArrayList<>();

        FakeChain(FakeTicker ticker, long heightAtStart) {
            this.ticker = ticker;
            this.heightAtStart = heightAtStart;
            this.startNanos = ticker.nanoTime();
        }

        /**
         * 节点落后多少块，参数是假链创建后过了几秒。块时间按块号算、不变，所以落后 N 块 = 最新固化块比现在早 3N 秒。
         * 让它在一段时间里每秒多落后 1/3 块，就是「节点卡住不长块」；再减回来，就是追上来了。
         */
        LongUnaryOperator behindBlocksAt = seconds -> 0;

        long latest() {
            long since = ticker.nanoTime() - startNanos;
            return heightAtStart + since / 3_000_000_000L - behindBlocksAt.applyAsLong(since / 1_000_000_000L);
        }

        /** 块时间的间隔：默认和真链一样 3 秒；测日汇总时调大，几百个块就能跨好几天。 */
        long blockSpacingMs = 3000;

        long blockTimeMs(long n) {
            return ticker.wallStartMs + (n - heightAtStart) * blockSpacingMs;
        }

        static String hash(long n) {
            return String.format("%064x", n);
        }

        static String txId(long n, char which) {
            return String.format("%063x", n) + which;
        }

        Block block(long n) {
            return new Block(n, hash(n), hash(n - 1), blockTimeMs(n), "41a2726afbecbd8e936000ed684cef5e2f5cf43008",
                    List.of(new Transaction(txId(n, 'a'), 0, "SUCCESS", new TransferContract(
                                    "41f44c6939d38b42e0ecee6c2ae0aef4468167a771",
                                    "4160076f9fa39ed01a0ead2b129835558de4cdc7cc", 1_000_000)),
                            new Transaction(txId(n, 'b'), 1, "SUCCESS", new TriggerSmartContract(
                                    "41f44c6939d38b42e0ecee6c2ae0aef4468167a771",
                                    "41a614f803b6fd780986a42c78ec9c7f77e6ded13c", "a9059cbb", 0, 0, 0))));
        }

        static List<TransactionInfo> receipts(long n, boolean withInternal) {
            List<TransactionInfo.InternalTransaction> internals = withInternal
                    ? List.of(new TransactionInfo.InternalTransaction("i" + n, "41a614f803b6fd780986a42c78ec9c7f77e6ded13c",
                    "4160076f9fa39ed01a0ead2b129835558de4cdc7cc", List.of(new TransactionInfo.CallValue(5, null)), "call", false))
                    : List.of();
            return List.of(
                    new TransactionInfo(txId(n, 'a'), n, 0, 0, false, null, null, List.of(), List.of()),
                    new TransactionInfo(txId(n, 'b'), n, 0, 100, false, "SUCCESS", null, List.of(), internals));
        }

        private synchronized void count(long blockNumber) {
            requests++;
            if (isBackfill.test(blockNumber)) {
                backfillRequests++;
                backfillRequestSeconds.add((ticker.nanoTime() - startNanos) / 1_000_000_000L);
            }
            if (failNext != null) {
                RuntimeException e = failNext;
                failNext = null;
                throw e;
            }
            long since = ticker.nanoTime() - startNanos;
            if (outageFrom != null && since >= outageFrom.toNanos() && since < outageUntil.toNanos()) {
                throw new NodeException("模拟：服务商 HTTP 502，重试 5 次仍失败");
            }
        }

        @Override
        public long latestSolidifiedBlockNumber() {
            count(-1);
            return latest();
        }

        @Override
        public Block latestSolidifiedBlock() {
            count(-1);
            nowBlockCalls++;
            return block(latest());
        }

        @Override
        public long latestBlockNumber() {
            count(-1);
            return latest() + 19;
        }

        @Override
        public Optional<Block> getBlock(long n) {
            count(n);
            getBlockCalls++;
            return n <= latest() ? Optional.of(block(n)) : Optional.empty();
        }

        /** 回填取块时在里面停多久（真实时间，毫秒），让它和回执请求真的叠在一起；0 = 不停。 */
        volatile long blocksSleepMs;
        /** 回填取块时把假时钟往前拨多少（测「每批用时」）；null = 不拨。 */
        volatile Duration blocksFakeTime;
        /** 回填取回执时把假时钟往前拨多少；只在一个一个取时用（并行时几个线程一起拨，结果不确定）。 */
        volatile Duration receiptsFakeTime;
        /** 接下来几次回填取块抛 NodeException（像重试用完的 502）。 */
        int backfillBlocksFailures;
        /** 回填取块失败过的区间 [start, end)，按顺序。 */
        final List<long[]> failedBlockRanges = new ArrayList<>();
        final AtomicInteger blocksInFlight = new AtomicInteger();
        /** 所有取块、取回执请求合计，同时在路上最多有过几个。 */
        final AtomicInteger requestsInFlight = new AtomicInteger();
        final AtomicInteger maxRequestsInFlight = new AtomicInteger();
        /** 回填取回执时，同时有取块请求在路上的次数（> 0 说明取块和取回执是一起发的）。 */
        final AtomicInteger receiptsWhileBlocksInFlight = new AtomicInteger();

        @Override
        public List<Block> getBlocks(long start, long end) {
            if (end - start < 1 || end - start > MAX_BLOCK_RANGE) {
                throw new IllegalArgumentException("bad range");
            }
            maxRequestsInFlight.accumulateAndGet(requestsInFlight.incrementAndGet(), Math::max);
            blocksInFlight.incrementAndGet();
            try {
                if (isBackfill.test(start)) {
                    pause(blocksSleepMs);
                    Duration t = blocksFakeTime;
                    if (t != null) {
                        ticker.advance(t);
                    }
                }
                return blocksLocked(start, end);
            } finally {
                blocksInFlight.decrementAndGet();
                requestsInFlight.decrementAndGet();
            }
        }

        private synchronized List<Block> blocksLocked(long start, long end) {
            count(start);
            getBlocksCalls++;
            if (backfillBlocksFailures > 0 && isBackfill.test(start)) {
                backfillBlocksFailures--;
                failedBlockRanges.add(new long[]{start, end});
                throw new NodeException("模拟：取块 [" + start + ", " + end + ") 时 HTTP 502，重试 5 次仍失败");
            }
            if (end - 1 > latest()) {
                throw new IncompleteDataException("块 " + (end - 1) + " 还没固化");
            }
            List<Block> list = new ArrayList<>();
            for (long n = start; n < end; n++) {
                list.add(block(n));
            }
            return list;
        }

        private static void pause(long ms) {
            if (ms <= 0) {
                return;
            }
            try {
                Thread.sleep(ms);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException(e);
            }
        }

        /** 取回执时在里面停多久（真实时间，毫秒），让并行的请求真的叠在一起；0 = 不停。 */
        volatile long receiptsSleepMs;
        final AtomicInteger receiptsInFlight = new AtomicInteger();
        /** 同时在路上的回执请求最多有过几个。 */
        final AtomicInteger maxReceiptsInFlight = new AtomicInteger();
        /** 取回执的线程（看并行是不是真的在别的线程上跑）。 */
        final Set<String> receiptThreads = ConcurrentHashMap.newKeySet();

        /** 回填会从几个线程同时调这里：计数和账本在锁里改，停顿在锁外，才能叠在一起。 */
        @Override
        public List<TransactionInfo> getTransactionInfos(long n) {
            maxReceiptsInFlight.accumulateAndGet(receiptsInFlight.incrementAndGet(), Math::max);
            maxRequestsInFlight.accumulateAndGet(requestsInFlight.incrementAndGet(), Math::max);
            receiptThreads.add(Thread.currentThread().toString());
            if (isBackfill.test(n) && blocksInFlight.get() > 0) {
                receiptsWhileBlocksInFlight.incrementAndGet();
            }
            try {
                if (isBackfill.test(n)) {
                    pause(receiptsSleepMs);
                    Duration t = receiptsFakeTime;
                    if (t != null) {
                        ticker.advance(t);
                    }
                }
                return receiptsLocked(n);
            } finally {
                receiptsInFlight.decrementAndGet();
                requestsInFlight.decrementAndGet();
            }
        }

        private synchronized List<TransactionInfo> receiptsLocked(long n) {
            count(n);
            if (n == canaryBlock) {
                canaryCalls++;
                if (canaryCalls >= 2 && canaryReceiptsLater != null) {
                    return canaryReceiptsLater;
                }
                if (canaryReceipts != null) {
                    return canaryReceipts;
                }
            }
            receiptRequests.add(n);
            if (nodeErrorReceipts.contains(n)) {
                throw new NodeException("模拟：块 " + n + " 的回执里混入了别的块的回执");
            }
            if (n < noReceiptsBelow || alwaysIncomplete.contains(n)) {
                return List.of();
            }
            Integer left = incompleteTimes.get(n);
            if (left != null && left > 0) {
                incompleteTimes.put(n, left - 1);
                return List.of();
            }
            return receipts(n, n >= noInternalBelow && n < noInternalFrom);
        }

        @Override
        public HistoryCoverage historyCoverage() {
            return coverage;
        }

        @Override
        public long requestCount() {
            return requests;
        }

        @Override
        public String describe() {
            return "假链";
        }

        @Override
        public void close() {
        }
    }

    /** 假库：记下每个块写了几次（核心约定：每块只写一次），可以模拟库暂时不可用。 */
    static final class FakeSink implements BlockSink {
        final TreeSet<Long> committed = new TreeSet<>();
        final Map<Long, Integer> writes = new HashMap<>();
        /** 每次 write 的块号区间，按顺序。 */
        final List<long[]> batches = new ArrayList<>();
        /** 接下来几次 write 抛「库不可用」。 */
        int unavailableTimes;
        /** 库里这些块是别的数据源写的。 */
        final Set<Long> otherSource = new HashSet<>();
        int rollups;
        RuntimeException rollupFailure;
        int committedQueries;
        /** 接下来几次 committed() 抛「库不可用」。 */
        int committedFailures;
        /** 写到这些块时抛 IllegalStateException（解析器没见过的数据之类，不是库的问题）。 */
        final Set<Long> poison = new HashSet<>();
        /** 每次 write 开头调一下（测「每批用时」时拨假时钟）。 */
        Runnable onWrite = () -> {
        };

        @Override
        public WriteResult write(List<BlockWithReceipts> blocks) {
            onWrite.run();
            if (unavailableTimes > 0) {
                unavailableTimes--;
                throw new StoreUnavailableException("模拟：ClickHouse 连不上", null);
            }
            for (BlockWithReceipts b : blocks) {
                if (poison.contains(b.block().number())) {
                    throw new IllegalStateException("模拟：块 " + b.block().number() + " 里有解析器没见过的交易形状");
                }
            }
            long prev = -1;
            List<Long> skipped = new ArrayList<>();
            for (BlockWithReceipts b : blocks) {
                long n = b.block().number();
                if (n <= prev) {
                    throw new IllegalArgumentException("块号要递增: " + n);
                }
                prev = n;
                if (otherSource.contains(n)) {
                    skipped.add(n);
                    committed.add(n);
                    continue;
                }
                writes.merge(n, 1, Integer::sum);
                committed.add(n);
            }
            batches.add(new long[]{blocks.get(0).block().number(), blocks.get(blocks.size() - 1).block().number()});
            return new WriteResult(skipped, blocks.size());
        }

        @Override
        public SortedSet<Long> committed(long fromInclusive, long toExclusive) {
            committedQueries++;
            if (committedFailures > 0) {
                committedFailures--;
                throw new StoreUnavailableException("模拟：查提交记录时 ClickHouse 连不上", null);
            }
            return new TreeSet<>(committed.subSet(fromInclusive, toExclusive));
        }

        @Override
        public OptionalLong maxCommitted() {
            return committed.isEmpty() ? OptionalLong.empty() : OptionalLong.of(committed.last());
        }

        @Override
        public OptionalLong minCommitted() {
            return committed.isEmpty() ? OptionalLong.empty() : OptionalLong.of(committed.first());
        }

        @Override
        public void refreshRollups() {
            rollups++;
            if (rollupFailure != null) {
                throw rollupFailure;
            }
        }

        @Override
        public String describe() {
            return "假库";
        }

        void commitRange(long from, long toExclusive) {
            for (long n = from; n < toExclusive; n++) {
                committed.add(n);
            }
        }

        /** 被写了不止一次的块。 */
        List<Long> writtenTwice() {
            return writes.entrySet().stream().filter(e -> e.getValue() > 1).map(Map.Entry::getKey).sorted().toList();
        }

        /** [from, to) 里没提交的块。 */
        List<Long> gaps(long from, long toExclusive) {
            List<Long> g = new ArrayList<>();
            for (long n = from; n < toExclusive; n++) {
                if (!committed.contains(n)) {
                    g.add(n);
                }
            }
            return g;
        }
    }
}
