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
 * @param backfillFromBlock       回填从哪个块开始（绝对块号）；-1 = 不按块号
 * @param backfillLastBlocks      回填跟块起点之前的最近多少块（每天约 28,800 块）；-1 = 不按块数。两个都是 -1 就不回填
 * @param backfillBatchBlocks     回填一批取多少块（最多 100）。一批要 1 + 块数 次请求
 * @param sliceBlocks             回填找缺口时一次查多少块的提交记录
 * @param backfillRequestsPerDay  回填每天最多用多少次请求；0 = 不限（自建节点）
 * @param backfillRetryPause      一轮回填有失败的批时，等多久再扫下一轮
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
        long backfillFromBlock,
        long backfillLastBlocks,
        int backfillBatchBlocks,
        int sliceBlocks,
        long backfillRequestsPerDay,
        Duration backfillRetryPause,
        long canaryBlock,
        Duration canaryInterval,
        int silenceBlocks,
        int storeMaxAttempts,
        Duration storeBackoff,
        Duration statusInterval,
        Duration rollupInterval) {

    public SyncSettings {
        positive(pollInterval, "sync.tail.poll-interval-ms");
        batch(tailBatchBlocks, "sync.tail.batch-blocks");
        if (maxCatchUpBlocks < 1) {
            throw new IllegalArgumentException("sync.tail.max-catch-up-blocks 至少 1");
        }
        if (backfillFromBlock < -1) {
            throw new IllegalArgumentException("sync.backfill.from-block 只能是 -1 或块号");
        }
        if (backfillLastBlocks < -1) {
            throw new IllegalArgumentException("sync.backfill.last-blocks 只能是 -1 或块数");
        }
        if (backfillFromBlock >= 0 && backfillLastBlocks >= 0) {
            throw new IllegalArgumentException("sync.backfill.from-block 和 sync.backfill.last-blocks 只能设一个");
        }
        batch(backfillBatchBlocks, "sync.backfill.batch-blocks");
        if (sliceBlocks < 1) {
            throw new IllegalArgumentException("sync.backfill.slice-blocks 至少 1");
        }
        if (backfillRequestsPerDay < 0) {
            throw new IllegalArgumentException("sync.backfill.requests-per-day 不能是负数（0 = 不限）");
        }
        positive(backfillRetryPause, "sync.backfill.retry-pause-ms");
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
                c.getLong("sync.backfill.from-block"),
                c.getLong("sync.backfill.last-blocks"),
                c.getInt("sync.backfill.batch-blocks"),
                c.getInt("sync.backfill.slice-blocks"),
                c.getLong("sync.backfill.requests-per-day"),
                Duration.ofMillis(c.getLong("sync.backfill.retry-pause-ms")),
                c.getLong("sync.canary.block"),
                Duration.ofMillis(c.getLong("sync.canary.interval-ms")),
                c.getInt("sync.internal-tx.silence-blocks"),
                c.getInt("sync.store.max-attempts"),
                Duration.ofMillis(c.getLong("sync.store.backoff-ms")),
                Duration.ofMillis(c.getLong("sync.status.interval-ms")),
                Duration.ofMillis(c.getLong("sync.rollup.interval-ms")));
    }

    /** 命令行覆盖回填范围（--backfill-from N、--backfill-last N、--no-backfill）。 */
    public SyncSettings withBackfill(long fromBlock, long lastBlocks) {
        return new SyncSettings(pollInterval, tailBatchBlocks, maxCatchUpBlocks, fromBlock, lastBlocks,
                backfillBatchBlocks, sliceBlocks, backfillRequestsPerDay, backfillRetryPause, canaryBlock,
                canaryInterval, silenceBlocks, storeMaxAttempts, storeBackoff, statusInterval, rollupInterval);
    }

    boolean backfillEnabled() {
        return backfillFromBlock >= 0 || backfillLastBlocks >= 0;
    }

    /** 回填起点（还没按数据源的回执边界抬高）：跟块起点 tailStart 之前。 */
    long backfillStart(long tailStart) {
        return backfillFromBlock >= 0 ? backfillFromBlock : Math.max(0, tailStart - backfillLastBlocks);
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
