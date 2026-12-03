package com.amlproject.tron.store;

import com.amlproject.tron.extract.BlockExtraction;
import com.amlproject.tron.extract.BlockExtractor;
import com.amlproject.tron.node.HistoryNotAvailableException;
import com.amlproject.tron.node.IncompleteDataException;
import com.amlproject.tron.node.NodeException;
import com.amlproject.tron.node.TronNodeClient;

import java.io.PrintStream;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * ingest 命令：从节点取一段块，解析，写进 ClickHouse。阶段 2 用它验证整条链路；持续跟块、大段回填是阶段 3 的事。
 *
 * <p>出错时怎么办：
 * <ul>
 *   <li>节点暂时没给全（{@link IncompleteDataException}）：这个块等一会儿重取，最多 3 次。</li>
 *   <li>数据源没有这段历史（{@link HistoryNotAvailableException}）或节点数据不对（其他 {@link NodeException}）、
 *       解析发现数据自相矛盾（IllegalStateException）：停下来，要人看。</li>
 *   <li>写 ClickHouse 失败：这一批稍等后整批重写，最多 3 次。重写前 {@link ClickHouseWriter} 会清掉上次的半截数据。</li>
 * </ul>
 * 每次请求节点都消耗服务商额度：每个块 2 次请求。
 */
public final class IngestCommand {

    static final int ATTEMPTS = 3;

    private final TronNodeClient client;
    private final ClickHouseWriter writer;
    private final PrintStream out;
    private final BlockExtractor extractor;
    private final long retryDelayMs;

    public IngestCommand(TronNodeClient client, ClickHouseWriter writer, PrintStream out) {
        this(client, writer, out, 2000);
    }

    IngestCommand(TronNodeClient client, ClickHouseWriter writer, PrintStream out, long retryDelayMs) {
        this.client = client;
        this.writer = writer;
        this.out = out;
        this.extractor = new BlockExtractor(client.historyCoverage());
        this.retryDelayMs = retryDelayMs;
    }

    /**
     * @param lastBlock 最后一个块；null 表示最新固化块
     * @param count     一共多少个块（以 lastBlock 结尾）
     * @param batchSize 每批几个块（一批一次写入）
     * @param reingest  true 时先撤销这些块的提交再重写（换数据源后整段重灌用）
     * @return 是否全部成功
     */
    public boolean run(Long lastBlock, int count, int batchSize, boolean reingest) throws InterruptedException {
        long last;
        try {
            last = lastBlock != null ? lastBlock : client.latestSolidifiedBlockNumber();
        } catch (NodeException e) {
            out.println("✗ 拿不到最新固化块号: " + e.getMessage());
            return false;
        }
        long first = Math.max(0, last - count + 1);
        out.printf("== 入库块 %,d – %,d（共 %d 个，每批 %d 个%s）==%n", first, last, last - first + 1, batchSize,
                reingest ? "，先撤销已有提交再重写" : "");
        out.println("数据源: " + client.describe());

        int written = 0;
        int skipped = 0;
        int detailRows = 0;
        for (long start = first; start <= last; start += batchSize) {
            long end = Math.min(last, start + batchSize - 1);
            List<BlockExtraction> batch = new ArrayList<>();
            for (long n = start; n <= end; n++) {
                BlockExtraction b = fetch(n);
                if (b == null) {
                    return false;
                }
                batch.add(b);
            }
            if (reingest) {
                writer.uncommit(batch.stream().map(BlockExtraction::blockNumber).toList());
            }
            ClickHouseWriter.Result r = write(batch);
            if (r == null) {
                return false;
            }
            written += r.written();
            skipped += r.skipped();
            detailRows += r.detailRows();
            out.printf("块 %,d – %,d：写入 %d 个块（%,d 行明细），跳过已入库 %d 个%s%n", start, end, r.written(),
                    r.detailRows(), r.skipped(), r.leftoversDeleted().isEmpty() ? ""
                            : "，先清掉了上次没写完的残留 " + r.leftoversDeleted());
            if (!r.skippedFromOtherSource().isEmpty()) {
                out.println("  ⚠ 跳过的块里有 " + r.skippedFromOtherSource().size() + " 个是别的数据源写的（"
                        + firstEntry(r.skippedFromOtherSource()) + "）。同一个块不能混用数据源；"
                        + "确实要换成当前数据源，加 --reingest 整段重写");
            }
        }
        out.printf("完成：写入 %d 个块、%,d 行明细，跳过已入库 %d 个。本次共发出 %d 次节点请求。%n",
                written, detailRows, skipped, client.requestCount());
        return true;
    }

    private BlockExtraction fetch(long n) throws InterruptedException {
        for (int attempt = 1; ; attempt++) {
            try {
                return extractor.extract(client.getBlockWithReceipts(n));
            } catch (IncompleteDataException e) {
                if (attempt >= ATTEMPTS) {
                    out.printf("✗ 块 %,d 试了 %d 次数据都不完整: %s%n", n, attempt, e.getMessage());
                    return null;
                }
                Thread.sleep(retryDelayMs * attempt);
            } catch (HistoryNotAvailableException e) {
                out.printf("✗ 块 %,d 这个数据源拿不到: %s%n", n, e.getMessage());
                return null;
            } catch (NodeException | IllegalStateException e) {
                out.printf("✗ 块 %,d 取数或解析失败，要人工看: %s%n", n, e.getMessage());
                return null;
            }
        }
    }

    private ClickHouseWriter.Result write(List<BlockExtraction> batch) throws InterruptedException {
        for (int attempt = 1; ; attempt++) {
            try {
                return writer.write(batch);
            } catch (ClickHouseException e) {
                if (attempt >= ATTEMPTS) {
                    out.printf("✗ 写入 ClickHouse 失败 %d 次，停止: %s%n", attempt, e.getMessage());
                    return null;
                }
                out.printf("  写入失败（第 %d 次），稍后整批重写: %s%n", attempt, e.getMessage());
                Thread.sleep(retryDelayMs * attempt);
            } catch (IllegalStateException e) {
                out.println("✗ 数据有问题，没有写入: " + e.getMessage());
                return null;
            }
        }
    }

    private static String firstEntry(Map<Long, String> m) {
        Map.Entry<Long, String> e = m.entrySet().iterator().next();
        return String.format("如块 %,d 来自 %s", e.getKey(), e.getValue());
    }
}
