package com.amlproject.tron.sync;

import com.amlproject.tron.config.AppConfig;
import com.amlproject.tron.node.TronNodeClient;

import java.time.Duration;

/**
 * sync 命令的参数，来自配置 sync.*（默认值和说明见 application.properties）。
 *
 * @param pollInterval            跟块时多久问一次最新固化块
 * @param tailBatchBlocks         跟块落后时一批取多少块（最多 100）
 * @param maxCatchUpBlocks        启动时库里最新的块落后超过这么多，跟块就从最新块开始，中间的缺口交给回填（受额度限制）
 * @param backfill                回不回填（命令行 --no-backfill 关掉）
 * @param backfillFromBlock       回填往下补到哪个块（绝对块号）；-1 = 只补库里最小的块以上的缺口。
 *                                下界取它和库里最小的块里较小的那个，所以库里已有范围内的缺口总会补上
 * @param backfillBatchBlocks     回填一批取多少块（最多 100）。一批要 1 + 块数 次请求
 * @param sliceBlocks             回填找缺口时一次查多少块的提交记录
 * @param backfillRequestsPerDay  回填每天最多用多少次请求；0 = 不限（自建节点）
 * @param backfillRetryPause      一轮回填有失败的批时，等多久再扫下一轮
 * @param backfillMaxNodeLag      节点的最新固化块比现在晚超过这么久就暂停回填，回到一半以内再继续；0 = 不检查
 * @param backfillMaxIoPressure   硬盘压力（PSI full avg10，0–100）超过这个百分比就暂停回填，回到一半以内再继续；0 = 不检查
 * @param ioPressureFile          从哪个文件读硬盘压力：整台机器的 /proc/pressure/io，或者某个 cgroup 的 io.pressure
 * @param backfillParallelRequests 回填时同时有几个取回执的请求在节点上（1 = 一个一个取）
 * @param canaryBlock             金丝雀块：已知有内部交易的块，定期取它的回执确认数据源还在记；-1 = 不检查
 * @param canaryInterval          金丝雀块多久查一次
 * @param silenceBlocks           连续多少个块没有内部交易就报警；0 = 不检查
 * @param storeMaxAttempts        写库失败（库暂时不可用）最多试几次，用完就停
 * @param storeBackoff            写库重试的第一次等待，之后翻倍，最多 1 分钟
 * @param statusInterval          多久打印一次进度
 * @param rollupInterval          多久重算一次日汇总
 */
public record SyncSettings(
        Duration pollInterval,
        int tailBatchBlocks,
        long maxCatchUpBlocks,
        boolean backfill,
        long backfillFromBlock,
        int backfillBatchBlocks,
        int sliceBlocks,
        long backfillRequestsPerDay,
        Duration backfillRetryPause,
        Duration backfillMaxNodeLag,
        double backfillMaxIoPressure,
        String ioPressureFile,
        int backfillParallelRequests,
        long canaryBlock,
        Duration canaryInterval,
        int silenceBlocks,
        int storeMaxAttempts,
        Duration storeBackoff,
        Duration statusInterval,
        Duration rollupInterval) {

    /** 回填同时在节点上的请求（取块和取回执合计）最多这么多：再多节点也是排队，只会占着连接。 */
    public static final int MAX_PARALLEL_REQUESTS = 64;

    public SyncSettings {
        positive(pollInterval, "sync.tail.poll-interval-ms");
        batch(tailBatchBlocks, "sync.tail.batch-blocks");
        if (maxCatchUpBlocks < 1) {
            throw new IllegalArgumentException("sync.tail.max-catch-up-blocks 至少 1");
        }
        if (backfillFromBlock < -1) {
            throw new IllegalArgumentException("sync.backfill.from-block 只能是 -1 或块号");
        }
        batch(backfillBatchBlocks, "sync.backfill.batch-blocks");
        if (sliceBlocks < 1) {
            throw new IllegalArgumentException("sync.backfill.slice-blocks 至少 1");
        }
        if (backfillRequestsPerDay < 0) {
            throw new IllegalArgumentException("sync.backfill.requests-per-day 不能是负数（0 = 不限）");
        }
        positive(backfillRetryPause, "sync.backfill.retry-pause-ms");
        if (backfillMaxNodeLag == null || backfillMaxNodeLag.isNegative()) {
            throw new IllegalArgumentException("sync.backfill.max-node-lag-ms 不能是负数（0 = 不检查）");
        }
        if (!(backfillMaxIoPressure >= 0 && backfillMaxIoPressure < 100)) {
            throw new IllegalArgumentException("sync.backfill.max-io-pressure 取值 0–100（百分比，0 = 不检查），实际是 "
                    + backfillMaxIoPressure);
        }
        if (backfillMaxIoPressure > 0 && (ioPressureFile == null || ioPressureFile.isBlank())) {
            throw new IllegalArgumentException("设了 sync.backfill.max-io-pressure，就要设 sync.backfill.io-pressure-file");
        }
        if (backfillParallelRequests < 1 || backfillParallelRequests > MAX_PARALLEL_REQUESTS) {
            throw new IllegalArgumentException("sync.backfill.parallel-requests 取值 1–" + MAX_PARALLEL_REQUESTS
                    + "，实际是 " + backfillParallelRequests);
        }
        if (canaryBlock < -1) {
            throw new IllegalArgumentException("sync.canary.block 只能是 -1（不检查）或块号");
        }
        positive(canaryInterval, "sync.canary.interval-ms");
        if (silenceBlocks < 0) {
            throw new IllegalArgumentException("sync.internal-tx.silence-blocks 不能是负数（0 = 不检查）");
        }
        if (storeMaxAttempts < 1) {
            throw new IllegalArgumentException("sync.store.max-attempts 至少 1");
        }
        positive(storeBackoff, "sync.store.backoff-ms");
        positive(statusInterval, "sync.status.interval-ms");
        positive(rollupInterval, "sync.rollup.interval-ms");
    }

    public static SyncSettings from(AppConfig c) {
        return new SyncSettings(
                Duration.ofMillis(c.getLong("sync.tail.poll-interval-ms")),
                c.getInt("sync.tail.batch-blocks"),
                c.getLong("sync.tail.max-catch-up-blocks"),
                true,
                c.getLong("sync.backfill.from-block"),
                c.getInt("sync.backfill.batch-blocks"),
                c.getInt("sync.backfill.slice-blocks"),
                c.getLong("sync.backfill.requests-per-day"),
                Duration.ofMillis(c.getLong("sync.backfill.retry-pause-ms")),
                Duration.ofMillis(c.getLong("sync.backfill.max-node-lag-ms")),
                c.getDouble("sync.backfill.max-io-pressure"),
                c.getString("sync.backfill.io-pressure-file"),
                c.getInt("sync.backfill.parallel-requests"),
                c.getLong("sync.canary.block"),
                Duration.ofMillis(c.getLong("sync.canary.interval-ms")),
                c.getInt("sync.internal-tx.silence-blocks"),
                c.getInt("sync.store.max-attempts"),
                Duration.ofMillis(c.getLong("sync.store.backoff-ms")),
                Duration.ofMillis(c.getLong("sync.status.interval-ms")),
                Duration.ofMillis(c.getLong("sync.rollup.interval-ms")));
    }

    /** 命令行覆盖回填（--no-backfill、--backfill-from N）。 */
    public SyncSettings withBackfill(boolean on, long fromBlock) {
        return new SyncSettings(pollInterval, tailBatchBlocks, maxCatchUpBlocks, on, fromBlock,
                backfillBatchBlocks, sliceBlocks, backfillRequestsPerDay, backfillRetryPause, backfillMaxNodeLag, backfillMaxIoPressure, ioPressureFile,
                backfillParallelRequests, canaryBlock,
                canaryInterval, silenceBlocks, storeMaxAttempts, storeBackoff, statusInterval, rollupInterval);
    }

    private static void positive(Duration d, String name) {
        if (d == null || d.isNegative() || d.isZero()) {
            throw new IllegalArgumentException(name + " 必须大于 0");
        }
    }

    private static void batch(int n, String name) {
        if (n < 1 || n > TronNodeClient.MAX_BLOCK_RANGE) {
            throw new IllegalArgumentException(name + " 取值 1–" + TronNodeClient.MAX_BLOCK_RANGE + "，实际是 " + n);
        }
    }
}
