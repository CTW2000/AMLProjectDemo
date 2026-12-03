package com.amlproject.tron.sync;

import com.amlproject.tron.extract.BlockExtraction;
import com.amlproject.tron.extract.BlockExtractor;
import com.amlproject.tron.node.BlockWithReceipts;
import com.amlproject.tron.node.HistoryCoverage;

import java.util.List;
import java.util.OptionalLong;
import java.util.SortedSet;
import java.util.TreeSet;

/**
 * sync --dry-run 用：照常取数据、解析成转账，但不写库。用来在没有 ClickHouse 的机器上检查
 * 数据源、跟块节奏、额度消耗和解析是否正常。已处理的块只记在内存里，进程退出就忘了，所以每次都从最新块开始跟。
 * 内存没有上限（每块一个 Long），只适合跑几小时验证，不适合不限额回填几千万块。
 */
public final class DryRunSink implements BlockSink {

    private final BlockExtractor extractor;
    private final TreeSet<Long> done = new TreeSet<>();

    public DryRunSink(HistoryCoverage coverage) {
        this.extractor = new BlockExtractor(coverage);
    }

    @Override
    public WriteResult write(List<BlockWithReceipts> blocks) {
        long transfers = 0;
        for (BlockWithReceipts b : blocks) {
            BlockExtraction e = extractor.extract(b);
            transfers += e.transfers().size();
        }
        for (BlockWithReceipts b : blocks) {
            done.add(b.block().number());
        }
        return new WriteResult(List.of(), transfers);
    }

    @Override
    public SortedSet<Long> committed(long fromInclusive, long toExclusive) {
        return new TreeSet<>(done.subSet(fromInclusive, toExclusive));
    }

    @Override
    public OptionalLong maxCommitted() {
        return done.isEmpty() ? OptionalLong.empty() : OptionalLong.of(done.last());
    }

    @Override
    public OptionalLong minCommitted() {
        return done.isEmpty() ? OptionalLong.empty() : OptionalLong.of(done.first());
    }

    @Override
    public void refreshRollups() {
        // 不写库，没有汇总
    }

    @Override
    public String describe() {
        return "--dry-run：只取数据、解析，不写库";
    }
}
