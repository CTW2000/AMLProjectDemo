package com.amlproject.tron.sync;

import com.amlproject.tron.config.AppConfig;
import com.amlproject.tron.node.NodeClientFactory;
import com.amlproject.tron.node.TronNodeClient;

import java.io.PrintStream;
import java.time.Duration;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

/**
 * sync 命令：持续跟新块，空闲时按额度回填。Ctrl-C 会等当前这一批写完再退出。
 *
 * <pre>
 *   sync                          跟新块；空闲时按额度补库里已有范围内的缺口（从库里最小的块到跟块起点）
 *   sync --backfill-from 88000000 回填往下补到 88,000,000（覆盖配置 sync.backfill.from-block）
 *   sync --no-backfill            这次不回填
 *   sync --dry-run                只取数据、解析，不写库（检查数据源、节奏、额度用）
 *   sync --max-minutes 10         跑 10 分钟后自己停（验证用）
 * </pre>
 */
public final class SyncCommand {

    /** 命令行参数解析后的选项。 */
    record Options(boolean dryRun, long backfillFrom, boolean noBackfill, Long maxMinutes) {
    }

    static Options parse(String[] args) {
        boolean dryRun = false;
        boolean noBackfill = false;
        long from = -1;
        Long maxMinutes = null;
        for (int i = 1; i < args.length; i++) {
            switch (args[i]) {
                case "--dry-run" -> dryRun = true;
                case "--no-backfill" -> noBackfill = true;
                case "--backfill-from" -> from = number(args, ++i, "--backfill-from");
                case "--max-minutes" -> maxMinutes = number(args, ++i, "--max-minutes");
                default -> throw new IllegalArgumentException("sync 不认识的参数: " + args[i]);
            }
        }
        if (noBackfill && from >= 0) {
            throw new IllegalArgumentException("--no-backfill 和 --backfill-from 只能用一个");
        }
        if (maxMinutes != null && maxMinutes < 1) {
            throw new IllegalArgumentException("--max-minutes 至少 1");
        }
        return new Options(dryRun, from, noBackfill, maxMinutes);
    }

    static SyncSettings apply(SyncSettings s, Options o) {
        if (o.noBackfill()) {
            return s.withBackfill(false, s.backfillFromBlock());
        }
        if (o.backfillFrom() >= 0) {
            return s.withBackfill(true, o.backfillFrom());
        }
        return s;
    }

    public static int run(String[] args, PrintStream out) throws java.io.IOException {
        Options o = parse(args);
        AppConfig config = AppConfig.load();
        out.println("配置: " + config.localFileStatus());
        SyncSettings settings = apply(SyncSettings.from(config), o);
        try (TronNodeClient client = NodeClientFactory.create(config)) {
            BlockSink sink = o.dryRun() ? new DryRunSink(client.historyCoverage())
                    : ClickHouseSink.open(config, client.historyCoverage(), out);
            try {
                return runLoop(new SyncLoop(client, sink, settings, out), o.maxMinutes(), out);
            } finally {
                if (sink instanceof AutoCloseable c) {
                    try {
                        c.close();
                    } catch (Exception e) {
                        out.println("关闭写库连接时出错（数据已经写完，不影响）: " + e);
                    }
                }
            }
        }
    }

    /** 跑循环；Ctrl-C 时让循环在这一批做完后停下，最多等 2 分钟（写库重试的等待最长 1 分钟）。 */
    static int runLoop(SyncLoop loop, Long maxMinutes, PrintStream out) {
        CountDownLatch done = new CountDownLatch(1);
        Thread hook = new Thread(() -> {
            out.println("收到 Ctrl-C：等这一批写完再停……");
            loop.requestStop();
            try {
                if (!done.await(2, TimeUnit.MINUTES)) {
                    out.println("等了 2 分钟还没停下，强制退出（写到一半的块下次启动会清掉重写）");
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }, "sync-shutdown");
        Runtime.getRuntime().addShutdownHook(hook);
        try {
            SyncLoop.Result r = loop.run(maxMinutes == null ? null : Duration.ofMinutes(maxMinutes));
            return r.exitCode();
        } finally {
            done.countDown();
            try {
                Runtime.getRuntime().removeShutdownHook(hook);
            } catch (IllegalStateException alreadyShuttingDown) {
                // Ctrl-C 触发的退出：钩子已经在跑，不用管
            }
        }
    }

    private static long number(String[] args, int i, String name) {
        if (i >= args.length) {
            throw new IllegalArgumentException(name + " 后面要跟一个数字");
        }
        try {
            long v = Long.parseLong(args[i].replace("_", "").replace(",", ""));
            if (v < 0) {
                throw new IllegalArgumentException(name + " 不能为负数");
            }
            return v;
        } catch (NumberFormatException e) {
            throw new IllegalArgumentException(name + " 后面要跟一个数字，实际是: " + args[i]);
        }
    }
}
