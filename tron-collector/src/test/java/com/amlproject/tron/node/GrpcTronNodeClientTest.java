package com.amlproject.tron.node;

import com.amlproject.tron.node.model.Block;
import com.amlproject.tron.node.model.TransactionInfo;
import com.google.protobuf.ByteString;
import io.grpc.Grpc;
import io.grpc.InsecureServerCredentials;
import io.grpc.Server;
import io.grpc.Status;
import io.grpc.stub.StreamObserver;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.tron.api.GrpcAPI.BlockExtention;
import org.tron.api.GrpcAPI.EmptyMessage;
import org.tron.api.GrpcAPI.NumberMessage;
import org.tron.api.GrpcAPI.TransactionInfoList;
import org.tron.api.WalletGrpc;
import org.tron.api.WalletSolidityGrpc;
import org.tron.protos.Protocol;

import java.io.IOException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedDeque;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 在本机起一个假的 java-tron gRPC 节点（真的 Netty 服务，走网络），测客户端的超时、重试、报错和并发。
 * 每个接口可以预先排好「这次怎么回」：正常回、回错误状态、不回（等客户端超时）、学节点对没有的块 onNext(null)。
 */
class GrpcTronNodeClientTest {

    /** 假节点的一次回应。 */
    sealed interface Reply {
    }

    record Ok(Object message) implements Reply {
    }

    record Fail(Status status) implements Reply {
    }

    /** 不回应，让客户端等到截止时间。 */
    record Hang() implements Reply {
    }

    /** 学 java-tron：块不存在时 block2Extention 返回 null，再 onNext(null)。 */
    record NullReply() implements Reply {
    }

    private final Map<String, Deque<Reply>> replies = new ConcurrentHashMap<>();
    private final Map<String, AtomicInteger> calls = new ConcurrentHashMap<>();
    private Server server;
    private GrpcTronNodeClient client;
    private long head = 100;

    private void reply(String method, Reply... r) {
        replies.computeIfAbsent(method, k -> new ConcurrentLinkedDeque<>()).addAll(List.of(r));
    }

    private int calls(String method) {
        return calls.getOrDefault(method, new AtomicInteger()).get();
    }

    @SuppressWarnings("unchecked")
    private <T> void answer(String method, StreamObserver<T> obs, java.util.function.Supplier<T> normal) {
        calls.computeIfAbsent(method, k -> new AtomicInteger()).incrementAndGet();
        Deque<Reply> q = replies.get(method);
        Reply r = q == null ? null : q.poll();
        switch (r) {
            case null -> {
                obs.onNext(normal.get());
                obs.onCompleted();
            }
            case Ok ok -> {
                obs.onNext((T) ok.message());
                obs.onCompleted();
            }
            case Fail f -> obs.onError(f.status().asRuntimeException());
            case Hang h -> { }
            case NullReply n -> {
                obs.onNext(null);
                obs.onCompleted();
            }
        }
    }

    static BlockExtention block(long n) {
        return BlockExtention.newBuilder()
                .setBlockHeader(Protocol.BlockHeader.newBuilder().setRawData(Protocol.BlockHeader.raw.newBuilder()
                        .setNumber(n).setTimestamp(1_764_000_000_000L + n * 3000)))
                .setBlockid(ByteString.copyFrom(new byte[32]))
                .build();
    }

    static TransactionInfoList infos(long n, int count, int padBytes) {
        TransactionInfoList.Builder b = TransactionInfoList.newBuilder();
        for (int i = 0; i < count; i++) {
            b.addTransactionInfo(Protocol.TransactionInfo.newBuilder()
                    .setId(ByteString.copyFrom(new byte[]{(byte) i}))
                    .setBlockNumber(n)
                    .addContractResult(ByteString.copyFrom(new byte[padBytes])));
        }
        return b.build();
    }

    @BeforeEach
    void start() throws IOException {
        WalletSolidityGrpc.WalletSolidityImplBase solidity = new WalletSolidityGrpc.WalletSolidityImplBase() {
            @Override
            public void getNowBlock2(EmptyMessage request, StreamObserver<BlockExtention> obs) {
                answer("solidity/GetNowBlock2", obs, () -> block(head));
            }

            @Override
            public void getBlockByNum2(NumberMessage request, StreamObserver<BlockExtention> obs) {
                answer("solidity/GetBlockByNum2", obs, () -> request.getNum() <= head ? block(request.getNum()) : null);
            }

            @Override
            public void getTransactionInfoByBlockNum(NumberMessage request, StreamObserver<TransactionInfoList> obs) {
                answer("solidity/GetTransactionInfoByBlockNum", obs, () -> infos(request.getNum(), 2, 0));
            }
        };
        WalletGrpc.WalletImplBase full = new WalletGrpc.WalletImplBase() {
            @Override
            public void getNowBlock2(EmptyMessage request, StreamObserver<BlockExtention> obs) {
                answer("full/GetNowBlock2", obs, () -> block(head + 19));
            }
        };
        server = Grpc.newServerBuilderForPort(0, InsecureServerCredentials.create())
                .addService(solidity).addService(full).build().start();
        client = client(Duration.ofSeconds(5), 3, 64);
    }

    private GrpcTronNodeClient client(Duration deadline, int attempts, int maxMb) {
        String target = "127.0.0.1:" + server.getPort();
        return new GrpcTronNodeClient(new GrpcTronNodeClient.Settings(target, target, deadline, attempts, 1000,
                maxMb * 1024 * 1024), HistoryCoverage.FULL);
    }

    @AfterEach
    void stop() throws InterruptedException {
        client.close();
        server.shutdownNow().awaitTermination(5, TimeUnit.SECONDS);
    }

    @Test
    void readsHeadsBlocksAndReceipts() {
        assertEquals(100, client.latestSolidifiedBlockNumber());
        assertEquals(119, client.latestBlockNumber());
        Block b = client.getBlock(42).orElseThrow();
        assertEquals(42, b.number());
        List<TransactionInfo> infos = client.getTransactionInfos(42);
        assertEquals(2, infos.size());
        assertEquals(42, infos.get(0).blockNumber());
        assertTrue(client.describe().startsWith("gRPC 127.0.0.1:"));
    }

    @Test
    void blockNewerThanTheSolidifiedHeadIsEmptyWithoutAskingForIt() {
        // 节点对没有的块会报错（不是返回空），所以根本不去问
        assertEquals(Optional.empty(), client.getBlock(101));
        assertEquals(0, calls("solidity/GetBlockByNum2"));
        assertEquals(1, calls("solidity/GetNowBlock2"), "先重新问一次最新固化块");
        head = 101;
        assertEquals(101, client.getBlock(101).orElseThrow().number());
    }

    @Test
    void blocksComeInOrderAndAMissingOneIsIncompleteData() {
        List<Block> blocks = client.getBlocks(90, 101);
        assertEquals(11, blocks.size());
        for (int i = 0; i < blocks.size(); i++) {
            assertEquals(90 + i, blocks.get(i).number());
        }
        assertThrows(IncompleteDataException.class, () -> client.getBlocks(95, 102));
        assertThrows(IllegalArgumentException.class, () -> client.getBlocks(0, 101));
    }

    @Test
    void transientFailuresAreRetried() {
        reply("solidity/GetTransactionInfoByBlockNum", new Fail(Status.UNAVAILABLE), new Fail(Status.RESOURCE_EXHAUSTED));
        assertEquals(2, client.getTransactionInfos(7).size());
        assertEquals(3, calls("solidity/GetTransactionInfoByBlockNum"));
        assertEquals(3, client.requestCount(), "重试也算请求");
    }

    @Test
    void retriesRunOutAsNodeException() {
        reply("solidity/GetTransactionInfoByBlockNum",
                new Fail(Status.UNAVAILABLE), new Fail(Status.UNAVAILABLE), new Fail(Status.UNAVAILABLE));
        NodeException e = assertThrows(NodeException.class, () -> client.getTransactionInfos(7));
        assertTrue(e.getMessage().contains("重试 3 次仍失败"), e.getMessage());
    }

    @Test
    void hopelessFailuresAreNotRetried() {
        reply("solidity/GetTransactionInfoByBlockNum", new Fail(Status.INVALID_ARGUMENT.withDescription("bad")));
        NodeException e = assertThrows(NodeException.class, () -> client.getTransactionInfos(7));
        assertEquals(1, calls("solidity/GetTransactionInfoByBlockNum"));
        assertTrue(e.getMessage().contains("INVALID_ARGUMENT: bad"), e.getMessage());
    }

    @Test
    void aHungCallEndsAtTheDeadline() {
        client.close();
        client = client(Duration.ofMillis(200), 2, 64);
        reply("solidity/GetTransactionInfoByBlockNum", new Hang(), new Hang());
        long t0 = System.nanoTime();
        NodeException e = assertThrows(NodeException.class, () -> client.getTransactionInfos(7));
        long ms = (System.nanoTime() - t0) / 1_000_000;
        assertTrue(e.getMessage().contains("DEADLINE_EXCEEDED"), e.getMessage());
        assertTrue(ms < 5_000, "两次 200 毫秒的截止时间加一次约 1 秒的退避，实际 " + ms + " 毫秒");
    }

    @Test
    void whatTheNodeSendsForAMissingBlockMeansNoBlockLikeHttp() {
        // 节点对没有的块 onNext(null)：grpc-java 1.86 的服务端实际发出一个空消息。和 HTTP 的 {} 一样当作「没有这个块」，
        // 不能解析成块 0（改之前报的是「请求块 50，节点却返回了块 0」）
        reply("solidity/GetBlockByNum2", new NullReply());
        assertEquals(Optional.empty(), client.getBlock(50));
        assertEquals(1, calls("solidity/GetBlockByNum2"));
        reply("solidity/GetBlockByNum2", new NullReply());
        assertThrows(IncompleteDataException.class, () -> client.getBlockWithReceipts(50));
    }

    @Test
    void receiptsOfAnotherBlockAreRejected() {
        reply("solidity/GetTransactionInfoByBlockNum", new Ok(infos(8, 1, 0)));
        NodeException e = assertThrows(NodeException.class, () -> client.getTransactionInfos(7));
        assertTrue(e.getMessage().contains("节点返回了块 8 的回执"), e.getMessage());
    }

    @Test
    void responsesLargerThanTheLimitFailWithAHint() {
        client.close();
        client = client(Duration.ofSeconds(5), 3, 4);
        TransactionInfoList big = infos(7, 5, 1024 * 1024); // 约 5 MB，超过 4 MB
        reply("solidity/GetTransactionInfoByBlockNum", new Ok(big));
        NodeException e = assertThrows(NodeException.class, () -> client.getTransactionInfos(7));
        assertTrue(e.getMessage().contains("RESOURCE_EXHAUSTED"), e.getMessage());
        assertTrue(e.getMessage().contains("max-inbound-message-mb"), e.getMessage());
        // 再要一次还是这么大：不重试，免得节点每次都重读、重发这条大消息
        assertEquals(1, client.requestCount(), "超限不重试");

        client.close();
        client = client(Duration.ofSeconds(5), 1, 64);
        reply("solidity/GetTransactionInfoByBlockNum", new Ok(big));
        assertEquals(5, client.getTransactionInfos(7).size(), "默认 64 MB 放得下");
    }

    @Test
    void getBlocksAndReceiptsAtTheSameTimeFromManyThreads() throws Exception {
        // sync 回填（5f188d7 起）：一批的 getBlocks 和每块的 getTransactionInfos 一起交给同一个虚拟线程池。
        // 共享 channel / stub、原子计数器；getBlocks 严格返回 [start, end) 按块号排好，sync 按块号把块和回执配对
        int batches = 4;
        int size = 20; // 块 1–80，都不比固化块 100 新
        client.latestSolidifiedBlockNumber(); // 先知道最新固化块，下面的请求数才确定
        try (ExecutorService pool = Executors.newVirtualThreadPerTaskExecutor()) {
            List<Future<List<Block>>> blockFutures = new ArrayList<>();
            List<Future<List<TransactionInfo>>> infoFutures = new ArrayList<>();
            for (int b = 0; b < batches; b++) {
                long start = 1 + (long) b * size;
                blockFutures.add(pool.submit(() -> client.getBlocks(start, start + size)));
                for (long n = start; n < start + size; n++) {
                    long num = n;
                    infoFutures.add(pool.submit(() -> client.getTransactionInfos(num)));
                }
            }
            for (int b = 0; b < batches; b++) {
                List<Block> got = blockFutures.get(b).get();
                assertEquals(size, got.size());
                for (int i = 0; i < size; i++) {
                    assertEquals(1 + (long) b * size + i, got.get(i).number(), "按块号排好、不多不少");
                }
            }
            for (int i = 0; i < infoFutures.size(); i++) {
                assertEquals(1 + i, infoFutures.get(i).get().get(0).blockNumber());
            }
        }
        assertEquals(1 + 2L * batches * size, client.requestCount(), "每块一次取块、一次取回执，原子计数不丢");
    }

    @Test
    void manyThreadsAtOnce() throws Exception {
        // sync 回填最多 64 个虚拟线程同时取回执
        try (ExecutorService pool = Executors.newVirtualThreadPerTaskExecutor()) {
            List<Future<List<TransactionInfo>>> fs = new ArrayList<>();
            for (int i = 0; i < 64; i++) {
                long n = i;
                fs.add(pool.submit(() -> client.getTransactionInfos(n)));
            }
            for (int i = 0; i < 64; i++) {
                assertEquals(i, fs.get(i).get().get(0).blockNumber());
            }
        }
        assertEquals(64, client.requestCount());
    }

    @Test
    void interruptBecomesNodeExceptionAndKeepsTheFlag() throws Exception {
        reply("solidity/GetTransactionInfoByBlockNum", new Hang());
        CountDownLatch started = new CountDownLatch(1);
        Throwable[] caught = new Throwable[1];
        boolean[] flag = new boolean[1];
        Thread t = Thread.ofVirtual().start(() -> {
            started.countDown();
            try {
                client.getTransactionInfos(7);
            } catch (Throwable e) {
                caught[0] = e;
                flag[0] = Thread.currentThread().isInterrupted();
            }
        });
        started.await();
        Thread.sleep(200);
        t.interrupt();
        t.join(5_000);
        NodeException e = assertInstanceOf(NodeException.class, caught[0]);
        assertTrue(e.getMessage().contains("中断"), e.getMessage());
        assertTrue(flag[0], "中断标记要留着，上层才知道要停");
        assertEquals(1, calls("solidity/GetTransactionInfoByBlockNum"), "被中断不重试");
    }

    @Test
    void settingsRejectUrlsAndMissingPorts() {
        assertThrows(IllegalArgumentException.class, () -> new GrpcTronNodeClient.Settings(
                "http://127.0.0.1:50051", "127.0.0.1:50061", Duration.ofSeconds(1), 1, 1, 64 << 20));
        assertThrows(IllegalArgumentException.class, () -> new GrpcTronNodeClient.Settings(
                "127.0.0.1:50051", "127.0.0.1", Duration.ofSeconds(1), 1, 1, 64 << 20));
        assertThrows(IllegalArgumentException.class, () -> new GrpcTronNodeClient.Settings(
                "127.0.0.1:50051", "127.0.0.1:50061", Duration.ZERO, 1, 1, 64 << 20));
        assertThrows(IllegalArgumentException.class, () -> new GrpcTronNodeClient.Settings(
                "127.0.0.1:50051", "127.0.0.1:50061", Duration.ofSeconds(1), 1, 1, 1 << 20));
    }
}
