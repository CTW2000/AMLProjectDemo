package com.amlproject.tron.node;

import com.amlproject.tron.node.model.Block;
import com.amlproject.tron.node.model.TransactionInfo;

import java.util.List;
import java.util.Optional;

/**
 * 「从 TRON 节点取数据」的统一接口。
 *
 * <p>采集程序的其他部分只依赖这个接口，不关心数据来自哪里：
 * <ul>
 *   <li>现在：{@link HttpTronNodeClient} 调用第三方服务商（目前用 ZAN）的 HTTP 接口</li>
 *   <li>以后：同一个 HTTP 实现改配置指向自建节点；或新增一个 gRPC 实现</li>
 * </ul>
 * 切换数据源只改配置，不改解析、入库等上层代码。
 *
 * <p>约定：本接口只返回<b>固化块</b>（已被足够多超级代表确认、不会被撤销的块）的数据，
 * 所以上层不需要处理链重组。
 */
public interface TronNodeClient extends AutoCloseable {

    /** 最新固化块的块号。采集只处理到这个块为止。 */
    long latestSolidifiedBlockNumber();

    /**
     * 最新固化块本身（含全部交易）。sync 跟新块时每次轮询都调它。
     *
     * <p>默认实现先查块号、再取块，要 2 次请求。HTTP 固化模式下 getnowblock 本来就返回整个块，
     * {@link HttpTronNodeClient} 覆盖成 1 次请求：跟块时每个新块省一次请求（每天约 2.9 万次）。
     */
    default Block latestSolidifiedBlock() {
        long n = latestSolidifiedBlockNumber();
        return getBlock(n).orElseThrow(() ->
                new IncompleteDataException("节点说最新固化块是 " + n + "，取这个块却没有（服务商后端节点高度不一致），稍后再取"));
    }

    /**
     * 最新块（还没固化）的块号。只用于监控「固化块落后链头多少」，不能用来入库，
     * 因为未固化的块在链重组时可能被撤销。
     */
    long latestBlockNumber();

    /** 取一个固化块（包含块里的全部交易）。块还不存在或还没固化时返回 empty。 */
    Optional<Block> getBlock(long number);

    /**
     * 一次取一段连续的固化块：[startInclusive, endExclusive)，最多 {@link #MAX_BLOCK_RANGE} 个。
     * 比逐个取省请求次数，回填时用。
     */
    List<Block> getBlocks(long startInclusive, long endExclusive);

    /** 取一个块里全部交易的回执（执行结果、手续费、事件日志、内部交易）。 */
    List<TransactionInfo> getTransactionInfos(long blockNumber);

    /**
     * 取一个块和它的全部回执，并核对两者是否一致（回执数 = 交易数，交易哈希一一对应）。
     * 采集入库只应使用这个方法：它把「节点上还没有这个块」「回执缺了几条」这类情况变成
     * {@link IncompleteDataException}，而不是静默当成空块；已知数据源没有这段历史时抛 {@link HistoryNotAvailableException}。
     */
    default BlockWithReceipts getBlockWithReceipts(long number) {
        Block block = getBlock(number).orElseThrow(() ->
                new IncompleteDataException("节点上还没有块 " + number + "（可能还没固化，或服务商后端节点高度不一致）"));
        return BlockWithReceipts.of(block, getTransactionInfos(number), historyCoverage());
    }

    /** 这个数据源的历史从哪个块开始完整（来自配置 node.history.*，用 coverage 命令实测）。 */
    default HistoryCoverage historyCoverage() {
        return HistoryCoverage.FULL;
    }

    /** 到目前为止发出的 HTTP/gRPC 请求次数（含重试），用来估算服务商额度消耗。 */
    long requestCount();

    /** 一句话描述数据源，打印日志用（不得包含 API Key）。 */
    String describe();

    /** java-tron 的 getblockbylimitnext 接口一次最多返回 100 个块。 */
    int MAX_BLOCK_RANGE = 100;

    @Override
    void close();
}
