package com.amlproject.tron.node;

import com.amlproject.tron.node.model.Block;
import com.amlproject.tron.node.model.TransactionInfo;
import com.fasterxml.jackson.databind.JsonNode;
import io.grpc.Grpc;
import io.grpc.InsecureChannelCredentials;
import io.grpc.ManagedChannel;
import io.grpc.Status;
import io.grpc.StatusRuntimeException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.tron.api.GrpcAPI.BlockExtention;
import org.tron.api.GrpcAPI.EmptyMessage;
import org.tron.api.GrpcAPI.NumberMessage;
import org.tron.api.GrpcAPI.TransactionInfoList;
import org.tron.api.WalletGrpc;
import org.tron.api.WalletSolidityGrpc;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Supplier;

/**
 * 通过 java-tron 的 gRPC 接口取数据（node.type=grpc），只给自建节点用。
 *
 * <p>用到的接口：
 * <ul>
 *   <li>WalletSolidity（固化端口，默认 50061）：GetNowBlock2 最新固化块、GetBlockByNum2 按块号取块、
 *       GetTransactionInfoByBlockNum 一个块的全部回执。和 HTTP 的 /walletsolidity/* 一样，只返回固化数据</li>
 *   <li>Wallet（全节点端口，默认 50051）：GetNowBlock2 最新块，只用于监控</li>
 * </ul>
 *
 * <p>收到的 protobuf 先由 {@link GrpcJson} 转成和 HTTP 接口一模一样的 JSON，再用 {@link HttpJsonParser} 解析，
 * 所以解析结果和 HTTP 版逐字段相同（切换前用 compare-sources 命令在真节点上验证）。
 *
 * <p>和 HTTP 版不同的地方：
 * <ul>
 *   <li>固化端口没有「按区间取块」的接口（HTTP 有 getblockbylimitnext），{@link #getBlocks} 一块一块取，
 *       请求数比 HTTP 多。自建节点不按请求数收费，影响不大</li>
 *   <li>节点上没有的块，节点源码里是对 null 调 onNext：客户端收到什么取决于节点的 grpc-java 版本（本机 1.86 实测是空消息，
 *       老版本可能是报错）。所以取块前先和已知的最新固化块比，比它新就当「还没到」，不去问节点，见 {@link #getBlock}；
 *       万一问到了、收到空消息，也和 HTTP 的 {} 一样当作没有</li>
 *   <li>没有 API Key、只用明文连接（自建节点在本机或内网）</li>
 * </ul>
 *
 * <p>可靠性：每次调用都有截止时间（grpc-java 默认没有，挂住的调用会让 sync 永远卡着）；节点不可用、超时、被节点限流
 * 按 1、2、4……秒退避重试，用尽抛 {@link NodeException}。所有失败都变成 {@link NodeException}，不让 gRPC 自己的异常漏出去
 * （sync 只把 NodeException 当作「节点暂时有问题」，别的异常会让整个进程退出）。线程安全：sync 回填时最多 64 个线程同时调。
 */
public final class GrpcTronNodeClient implements TronNodeClient {

    private static final Logger log = LoggerFactory.getLogger(GrpcTronNodeClient.class);

    /** gRPC 客户端的设置项。 */
    public record Settings(
            String fullNodeTarget,
            String solidityTarget,
            Duration deadline,
            int maxAttempts,
            double maxRequestsPerSecond,
            int maxInboundMessageBytes) {

        public Settings {
            fullNodeTarget = target(fullNodeTarget, "node.grpc.full-node-target");
            solidityTarget = target(solidityTarget, "node.grpc.solidity-target");
            if (deadline == null || deadline.isNegative() || deadline.isZero()) {
                throw new IllegalArgumentException("node.grpc.deadline-ms 必须大于 0");
            }
            if (maxAttempts < 1) {
                throw new IllegalArgumentException("node.grpc.max-attempts 至少为 1");
            }
            if (maxInboundMessageBytes < 4 * 1024 * 1024) {
                throw new IllegalArgumentException("node.grpc.max-inbound-message-mb 至少为 4（grpc-java 的默认值）");
            }
        }

        /** 「主机:端口」，不带 http:// 之类的前缀。 */
        private static String target(String v, String name) {
            if (v == null || v.isBlank()) {
                throw new IllegalArgumentException("缺少节点地址配置: " + name);
            }
            String t = v.trim();
            if (t.contains("://")) {
                throw new IllegalArgumentException(name + " 只写「主机:端口」，例如 127.0.0.1:50061，不要带 http:// 前缀");
            }
            int colon = t.lastIndexOf(':');
            if (colon <= 0 || colon == t.length() - 1) {
                throw new IllegalArgumentException(name + " 必须是「主机:端口」的形式，例如 127.0.0.1:50061，实际是: " + t);
            }
            try {
                int port = Integer.parseInt(t.substring(colon + 1));
                if (port < 1 || port > 65535) {
                    throw new NumberFormatException();
                }
            } catch (NumberFormatException e) {
                throw new IllegalArgumentException(name + " 的端口不对: " + t);
            }
            return t;
        }
    }

    private final Settings settings;
    private final HistoryCoverage coverage;
    private final ManagedChannel fullChannel;
    private final ManagedChannel solidityChannel;
    private final WalletGrpc.WalletBlockingStub wallet;
    private final WalletSolidityGrpc.WalletSolidityBlockingStub walletSolidity;
    private final RateLimiter rateLimiter;
    private final AtomicLong requestCount = new AtomicLong();
    /** 已知的最新固化块号；-1 = 还没问过。只会变大。 */
    private final AtomicLong knownSolidified = new AtomicLong(-1);

    public GrpcTronNodeClient(Settings settings, HistoryCoverage coverage) {
        this(settings, coverage,
                channel(settings.fullNodeTarget(), settings), channel(settings.solidityTarget(), settings));
    }

    /** 测试用：传入现成的通道（比如本进程内的假节点）。 */
    GrpcTronNodeClient(Settings settings, HistoryCoverage coverage, ManagedChannel full, ManagedChannel solidity) {
        this.settings = settings;
        this.coverage = coverage;
        this.fullChannel = full;
        this.solidityChannel = solidity;
        this.wallet = WalletGrpc.newBlockingStub(full).withMaxInboundMessageSize(settings.maxInboundMessageBytes());
        this.walletSolidity = WalletSolidityGrpc.newBlockingStub(solidity)
                .withMaxInboundMessageSize(settings.maxInboundMessageBytes());
        this.rateLimiter = new RateLimiter(settings.maxRequestsPerSecond());
    }

    private static ManagedChannel channel(String target, Settings settings) {
        // 明文：自建节点在本机或内网。通道是懒连接的，这里不会发请求
        return Grpc.newChannelBuilder(target, InsecureChannelCredentials.create())
                .maxInboundMessageSize(settings.maxInboundMessageBytes())
                .build();
    }

    @Override
    public long latestSolidifiedBlockNumber() {
        return latestSolidifiedBlock().number();
    }

    @Override
    public Block latestSolidifiedBlock() {
        BlockExtention b = call("WalletSolidity/GetNowBlock2",
                () -> stub().getNowBlock2(EmptyMessage.getDefaultInstance()));
        Block block = HttpJsonParser.parseBlock(GrpcJson.block(b))
                .orElseThrow(() -> new IncompleteDataException("GetNowBlock2 没有返回区块，稍后再取"));
        knownSolidified.accumulateAndGet(block.number(), Math::max);
        return block;
    }

    @Override
    public long latestBlockNumber() {
        BlockExtention b = call("Wallet/GetNowBlock2",
                () -> fullStub().getNowBlock2(EmptyMessage.getDefaultInstance()));
        return HttpJsonParser.parseBlock(GrpcJson.block(b))
                .orElseThrow(() -> new NodeException("Wallet/GetNowBlock2 没有返回区块"))
                .number();
    }

    /**
     * 取一个固化块。比已知的最新固化块新时先重新问一次；还是更新，就当「还没到」返回 empty（和 HTTP 版对没固化的块一样），
     * 不去问节点：节点对没有的块怎么回取决于它的 grpc-java 版本，可能是报错，那样分不清「还没到」和「出错了」。
     */
    @Override
    public Optional<Block> getBlock(long number) {
        requireNonNegative(number);
        if (number > knownSolidified.get() && number > latestSolidifiedBlockNumber()) {
            return Optional.empty();
        }
        BlockExtention b = call("WalletSolidity/GetBlockByNum2",
                () -> stub().getBlockByNum2(NumberMessage.newBuilder().setNum(number).build()));
        Optional<Block> block = HttpJsonParser.parseBlock(GrpcJson.block(b));
        block.ifPresent(x -> {
            if (x.number() != number) {
                throw new NodeException("请求块 " + number + "，节点却返回了块 " + x.number());
            }
        });
        return block;
    }

    /** 一段块 [start, end)，最多 {@link #MAX_BLOCK_RANGE} 个，按顺序一块一块取；规矩和 HTTP 版一样：缺块报「数据不全」。 */
    @Override
    public List<Block> getBlocks(long startInclusive, long endExclusive) {
        requireNonNegative(startInclusive);
        if (endExclusive <= startInclusive || endExclusive - startInclusive > MAX_BLOCK_RANGE) {
            throw new IllegalArgumentException("块区间必须满足 0 < end - start <= " + MAX_BLOCK_RANGE
                    + "，实际是 [" + startInclusive + ", " + endExclusive + ")");
        }
        List<Block> blocks = new ArrayList<>((int) (endExclusive - startInclusive));
        for (long n = startInclusive; n < endExclusive; n++) {
            long missing = n;
            blocks.add(getBlock(n).orElseThrow(() -> new IncompleteDataException("请求块区间 [" + startInclusive
                    + ", " + endExclusive + ")，节点上还没有块 " + missing + "（还没固化）")));
        }
        return blocks;
    }

    @Override
    public List<TransactionInfo> getTransactionInfos(long blockNumber) {
        requireNonNegative(blockNumber);
        TransactionInfoList list = call("WalletSolidity/GetTransactionInfoByBlockNum",
                () -> stub().getTransactionInfoByBlockNum(NumberMessage.newBuilder().setNum(blockNumber).build()));
        JsonNode json = GrpcJson.transactionInfos(list);
        List<TransactionInfo> infos = HttpJsonParser.parseTransactionInfos(json);
        for (TransactionInfo info : infos) {
            if (info.blockNumber() != blockNumber) {
                throw new NodeException("请求块 " + blockNumber + " 的回执，节点返回了块 "
                        + info.blockNumber() + " 的回执（交易 " + info.txId() + "）");
            }
        }
        return infos;
    }

    /** 节点原样返回的块和回执（protobuf），比对命令用。不核对、不解析。 */
    public record RawBlock(BlockExtention block, TransactionInfoList transactionInfos) {
    }

    /** 取一个块和它的回执的原始 protobuf，不先和最新固化块比。 */
    public RawBlock fetchRaw(long number) {
        requireNonNegative(number);
        TransactionInfoList infos = call("WalletSolidity/GetTransactionInfoByBlockNum",
                () -> stub().getTransactionInfoByBlockNum(NumberMessage.newBuilder().setNum(number).build()));
        return new RawBlock(rawBlock(number), infos);
    }

    /** 原样问节点要一个块，不先和最新固化块比（比对命令用它看节点对还没有的块怎么回）。 */
    public BlockExtention rawBlock(long number) {
        requireNonNegative(number);
        return call("WalletSolidity/GetBlockByNum2",
                () -> stub().getBlockByNum2(NumberMessage.newBuilder().setNum(number).build()));
    }

    @Override
    public HistoryCoverage historyCoverage() {
        return coverage;
    }

    @Override
    public long requestCount() {
        return requestCount.get();
    }

    @Override
    public String describe() {
        return "gRPC " + settings.solidityTarget() + "（链头: " + settings.fullNodeTarget() + "）"
                + "，最终性：节点固化（WalletSolidity 接口）"
                + (coverage.isFull() ? "" : "，历史：" + coverage.describe());
    }

    @Override
    public void close() {
        fullChannel.shutdown();
        solidityChannel.shutdown();
        try {
            if (!fullChannel.awaitTermination(5, TimeUnit.SECONDS)) {
                fullChannel.shutdownNow();
            }
            if (!solidityChannel.awaitTermination(5, TimeUnit.SECONDS)) {
                solidityChannel.shutdownNow();
            }
        } catch (InterruptedException e) {
            fullChannel.shutdownNow();
            solidityChannel.shutdownNow();
            Thread.currentThread().interrupt();
        }
    }

    /** 每次调用一个新的截止时间（截止时间是绝对时刻，不能建一次重复用）。 */
    private WalletSolidityGrpc.WalletSolidityBlockingStub stub() {
        return walletSolidity.withDeadlineAfter(settings.deadline().toMillis(), TimeUnit.MILLISECONDS);
    }

    private WalletGrpc.WalletBlockingStub fullStub() {
        return wallet.withDeadlineAfter(settings.deadline().toMillis(), TimeUnit.MILLISECONDS);
    }

    /**
     * 发一次调用；暂时性的失败按退避重试，用尽或不值得重试时抛 {@link NodeException}。
     * gRPC 的异常不往外漏：sync 只认 NodeException。
     */
    <T> T call(String method, Supplier<T> rpc) {
        String lastError = null;
        for (int attempt = 1; attempt <= settings.maxAttempts(); attempt++) {
            try {
                rateLimiter.acquire();
                requestCount.incrementAndGet();
                T reply = rpc.get();
                if (reply == null) {
                    throw new NodeException(method + " 返回了空");
                }
                return reply;
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new NodeException("等待节点响应时被中断", e);
            } catch (StatusRuntimeException e) {
                if (e.getCause() instanceof InterruptedException || Thread.currentThread().isInterrupted()) {
                    Thread.currentThread().interrupt();
                    throw new NodeException("等待节点响应时被中断", e);
                }
                lastError = describe(e.getStatus());
                if (!isRetryable(e.getStatus())) {
                    throw new NodeException(method + " 失败: " + lastError + hintFor(e.getStatus()), e);
                }
            }
            if (attempt < settings.maxAttempts()) {
                Duration delay = HttpTronNodeClient.backoff(attempt);
                log.warn("{} 第 {}/{} 次失败（{}），{} 毫秒后重试", method, attempt, settings.maxAttempts(),
                        lastError, delay.toMillis());
                sleep(delay);
            }
        }
        throw new NodeException(method + " 重试 " + settings.maxAttempts() + " 次仍失败，最后一次: " + lastError);
    }

    /**
     * 哪些状态值得重试：UNAVAILABLE = 连不上（节点重启、端口没开）；DEADLINE_EXCEEDED = 超时；
     * RESOURCE_EXHAUSTED = 节点的限流器拒绝（java-tron 的 RateLimiterInterceptor）；ABORTED = 服务端中途放弃。
     * UNKNOWN、INTERNAL 是节点代码里抛了异常（比如回执读不出来），偶发的也重试，次数用尽再报错。
     * 其余（参数不对、接口不存在、权限）重试也不会好。
     *
     * <p>RESOURCE_EXHAUSTED 也可能是我们这边：节点返回的消息超过 node.grpc.max-inbound-message-mb。
     * 再要一次还是这么大，所以认出来就不重试（认不出来时退回到重试，最多白费几次）。
     */
    static boolean isRetryable(Status status) {
        if (tooLarge(status)) {
            return false;
        }
        return switch (status.getCode()) {
            case UNAVAILABLE, DEADLINE_EXCEEDED, RESOURCE_EXHAUSTED, ABORTED, UNKNOWN, INTERNAL -> true;
            default -> false;
        };
    }

    private static String hintFor(Status status) {
        return switch (status.getCode()) {
            case UNIMPLEMENTED -> "（提示：节点没有这个接口。检查端口：固化接口在 node.grpc.solidity-target（默认 50061），"
                    + "不是全节点端口 50051）";
            default -> "";
        };
    }

    private static String describe(Status status) {
        String d = status.getDescription();
        String text = status.getCode() + (d == null ? "" : ": " + d);
        if (status.getCause() != null) {
            text += " ← " + HttpTronNodeClient.describe(status.getCause());
        }
        if (tooLarge(status)) {
            text += "（提示：节点返回的消息超过了 node.grpc.max-inbound-message-mb，调大它）";
        }
        String oneLine = text.replaceAll("\\s+", " ").trim();
        return oneLine.length() <= 300 ? oneLine : oneLine.substring(0, 300) + "…";
    }

    /** 消息超限时 grpc-java 的说法（1.86 实测）：「gRPC message exceeds maximum size 4194304: 5242945」；老版本是「larger than max」。 */
    private static boolean tooLarge(Status status) {
        String d = status.getDescription();
        return status.getCode() == Status.Code.RESOURCE_EXHAUSTED && d != null
                && (d.contains("exceeds maximum size") || d.contains("larger than max"));
    }

    private static void sleep(Duration d) {
        try {
            Thread.sleep(d);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new NodeException("重试等待时被中断", e);
        }
    }

    private static void requireNonNegative(long n) {
        if (n < 0) {
            throw new IllegalArgumentException("块号不能为负数: " + n);
        }
    }
}
