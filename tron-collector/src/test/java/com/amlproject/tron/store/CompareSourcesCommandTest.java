package com.amlproject.tron.store;

import com.amlproject.tron.node.GrpcJson;
import com.amlproject.tron.node.GrpcTronNodeClient;
import com.amlproject.tron.node.HistoryCoverage;
import com.amlproject.tron.node.HttpTronNodeClient;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.google.protobuf.Any;
import com.google.protobuf.ByteString;
import com.sun.net.httpserver.HttpServer;
import io.grpc.Grpc;
import io.grpc.InsecureServerCredentials;
import io.grpc.Server;
import io.grpc.stub.StreamObserver;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.tron.api.GrpcAPI.BlockExtention;
import org.tron.api.GrpcAPI.EmptyMessage;
import org.tron.api.GrpcAPI.NumberMessage;
import org.tron.api.GrpcAPI.TransactionExtention;
import org.tron.api.GrpcAPI.TransactionInfoList;
import org.tron.api.WalletGrpc;
import org.tron.api.WalletSolidityGrpc;
import org.tron.protos.Protocol;
import org.tron.protos.contract.BalanceContract;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.io.PrintStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.HexFormat;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.function.UnaryOperator;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 比对命令自己会不会漏报：假节点同时提供 HTTP 和 gRPC。HTTP 那边的 JSON 由 gRPC 的数据转出来（两边一致），
 * 再故意改一点（字段顺序、一个金额、回执少一条），看命令能不能查出来、说清在哪。
 * GrpcJson 本身对不对，要靠真节点上的比对和 GrpcJsonTest。
 */
class CompareSourcesCommandTest {

    private static final long HEAD = 50;
    private static final HexFormat HEX = HexFormat.of();
    private Server grpcServer;
    private HttpServer httpServer;
    private UnaryOperator<String> tamperBlock = s -> s;
    private UnaryOperator<String> tamperInfos = s -> s;
    /** 两边都没有回执（比如节点缺回执历史）。 */
    private boolean noReceipts;
    /** 两边都没有的块。 */
    private java.util.Set<Long> missing = java.util.Set.of();

    static BlockExtention block(long n) {
        Protocol.Transaction tx = Protocol.Transaction.newBuilder()
                .setRawData(Protocol.Transaction.raw.newBuilder().addContract(Protocol.Transaction.Contract.newBuilder()
                        .setType(Protocol.Transaction.Contract.ContractType.TransferContract)
                        .setParameter(Any.pack(BalanceContract.TransferContract.newBuilder()
                                .setOwnerAddress(ByteString.copyFrom(HEX.parseHex("41" + "aa".repeat(20))))
                                .setToAddress(ByteString.copyFrom(HEX.parseHex("41" + "bb".repeat(20))))
                                .setAmount(1000 + n).build())))
                        .setData(ByteString.copyFromUtf8("memo-" + n)))
                .addRet(Protocol.Transaction.Result.newBuilder()
                        .setContractRet(Protocol.Transaction.Result.contractResult.SUCCESS))
                .build();
        return BlockExtention.newBuilder()
                .setBlockHeader(Protocol.BlockHeader.newBuilder().setRawData(Protocol.BlockHeader.raw.newBuilder()
                        .setNumber(n).setTimestamp(1_764_000_000_000L + n * 3000)
                        // 父块哈希要有：没有的话映射成行时两边都报同样的错，以前会被当成「一致」（审查 P2）
                        .setParentHash(ByteString.copyFrom(HEX.parseHex(String.format("%064x", n - 1))))
                        .setWitnessAddress(ByteString.copyFrom(HEX.parseHex("41" + "cc".repeat(20))))))
                .setBlockid(ByteString.copyFrom(new byte[32]))
                .addTransactions(TransactionExtention.newBuilder().setTransaction(tx)
                        .setTxid(ByteString.copyFrom(HEX.parseHex(String.format("%064x", n)))))
                .build();
    }

    static TransactionInfoList infos(long n) {
        return TransactionInfoList.newBuilder().addTransactionInfo(Protocol.TransactionInfo.newBuilder()
                .setId(ByteString.copyFrom(HEX.parseHex(String.format("%064x", n))))
                .setBlockNumber(n).setBlockTimeStamp(1_764_000_000_000L + n * 3000).setFee(100_000)
                .addLog(Protocol.TransactionInfo.Log.newBuilder().setAddress(ByteString.copyFrom(new byte[20]))
                        .addTopics(ByteString.copyFrom(HEX.parseHex(
                                "8c5be1e5ebec7d5bd14f71427d1e84f3dd0314c0f7b2291e5b200ac8c7c3b925")))
                        .setData(ByteString.copyFrom(HEX.parseHex(String.format("%064x", n)))))).build();
    }

    @BeforeEach
    void start() throws IOException {
        grpcServer = Grpc.newServerBuilderForPort(0, InsecureServerCredentials.create())
                .addService(new WalletSolidityGrpc.WalletSolidityImplBase() {
                    @Override
                    public void getNowBlock2(EmptyMessage r, StreamObserver<BlockExtention> o) {
                        o.onNext(block(HEAD));
                        o.onCompleted();
                    }

                    @Override
                    public void getBlockByNum2(NumberMessage r, StreamObserver<BlockExtention> o) {
                        o.onNext(r.getNum() <= HEAD && !missing.contains(r.getNum())
                                ? block(r.getNum()) : BlockExtention.getDefaultInstance());
                        o.onCompleted();
                    }

                    @Override
                    public void getTransactionInfoByBlockNum(NumberMessage r, StreamObserver<TransactionInfoList> o) {
                        o.onNext(noReceipts ? TransactionInfoList.getDefaultInstance() : infos(r.getNum()));
                        o.onCompleted();
                    }
                })
                .addService(new WalletGrpc.WalletImplBase() {
                    @Override
                    public void getNowBlock2(EmptyMessage r, StreamObserver<BlockExtention> o) {
                        o.onNext(block(HEAD + 19));
                        o.onCompleted();
                    }
                })
                .build().start();

        httpServer = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        ObjectMapper m = new ObjectMapper();
        httpServer.createContext("/", ex -> {
            String body = new String(ex.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            long num = body.contains("num") ? m.readTree(body).path("num").asLong() : -1;
            String path = ex.getRequestURI().getPath();
            String reply = switch (path) {
                case "/walletsolidity/getnowblock" -> GrpcJson.block(block(HEAD)).toString();
                case "/wallet/getnowblock" -> GrpcJson.block(block(HEAD + 19)).toString();
                case "/walletsolidity/getblockbynum" ->
                        missing.contains(num) ? "{}" : tamperBlock.apply(GrpcJson.block(block(num)).toString());
                case "/walletsolidity/gettransactioninfobyblocknum" ->
                        noReceipts ? "[]" : tamperInfos.apply(GrpcJson.transactionInfos(infos(num)).toString());
                default -> "{}";
            };
            byte[] bytes = reply.getBytes(StandardCharsets.UTF_8);
            ex.sendResponseHeaders(200, bytes.length);
            try (OutputStream os = ex.getResponseBody()) {
                os.write(bytes);
            }
        });
        httpServer.start();
    }

    @AfterEach
    void stop() throws InterruptedException {
        httpServer.stop(0);
        grpcServer.shutdownNow().awaitTermination(5, TimeUnit.SECONDS);
    }

    private String run(List<Long> blocks, boolean expectSame) throws Exception {
        String url = "http://127.0.0.1:" + httpServer.getAddress().getPort();
        String target = "127.0.0.1:" + grpcServer.getPort();
        ByteArrayOutputStream buf = new ByteArrayOutputStream();
        try (HttpTronNodeClient http = new HttpTronNodeClient(new HttpTronNodeClient.Settings(url, url, null,
                "X-Key", Duration.ofSeconds(5), Duration.ofSeconds(5), 1, 1000, Duration.ZERO), HistoryCoverage.FULL);
             GrpcTronNodeClient grpc = new GrpcTronNodeClient(new GrpcTronNodeClient.Settings(target, target,
                     Duration.ofSeconds(5), 1, 1000, 64 << 20), HistoryCoverage.FULL)) {
            boolean same = new CompareSourcesCommand(http, grpc, new PrintStream(buf, true, StandardCharsets.UTF_8),
                    null, Duration.ZERO).run(blocks);
            String out = buf.toString(StandardCharsets.UTF_8);
            if (expectSame) {
                assertTrue(same, out);
            } else {
                assertFalse(same, out);
            }
            return out;
        }
    }

    @Test
    void identicalSourcesPass() throws Exception {
        String out = run(List.of(1L, 2L, 50L), true);
        assertTrue(out.contains("3 个块完全一致"), out);
        assertTrue(out.contains("TransferContract=3"), out);
        assertTrue(out.contains("空消息"), "记下节点对还没有的块怎么回：" + out);
        assertTrue(out.contains("带备注（raw_data.data）的交易 3 笔；事件日志 Transfer 0、Approval 3、其它 0 条"), out);
    }

    @Test
    void fieldOrderInsideTheContractParameterIsADifference() throws Exception {
        // 原样入库的参数文本受顺序影响：内容一样、顺序不同也必须报出来
        tamperBlock = s -> {
            try {
                ObjectNode b = (ObjectNode) new ObjectMapper().readTree(s);
                ObjectNode v = (ObjectNode) b.at("/transactions/0/raw_data/contract/0/parameter/value");
                var amount = v.remove("amount");
                var owner = v.remove("owner_address");
                v.set("amount", amount);
                v.set("owner_address", owner);
                return b.toString();
            } catch (IOException e) {
                throw new RuntimeException(e);
            }
        };
        String out = run(List.of(7L), false);
        assertTrue(out.contains("$.transactions[0].raw_data.contract[0].parameter.value 的字段（按顺序）不同"), out);
    }

    @Test
    void aDifferentAmountIsFoundAndLocated() throws Exception {
        tamperBlock = s -> s.replace("\"amount\":1007", "\"amount\":1008");
        String out = run(List.of(7L), false);
        assertTrue(out.contains("value.amount：HTTP 1008，gRPC 1007"), out);
    }

    @Test
    void aDifferentMemoIsFoundEvenThoughTheParserDoesNotReadItYet() throws Exception {
        // 备注和非 Transfer 事件是第二层要存的；解析器还没读它们时，靠 JSON 原文比对兜住
        String memo7 = HEX.formatHex("memo-7".getBytes(StandardCharsets.UTF_8));
        String memo8 = HEX.formatHex("memo-8".getBytes(StandardCharsets.UTF_8));
        tamperBlock = s -> s.replace(memo7, memo8);
        String out = run(List.of(7L), false);
        assertTrue(out.contains("raw_data.data：HTTP \"" + memo8 + "\"，gRPC \"" + memo7 + "\""), out);
    }

    @Test
    void aDifferentEventTopicIsFound() throws Exception {
        tamperInfos = s -> s.replace("8c5be1e5", "8c5be1e6");
        String out = run(List.of(7L), false);
        assertTrue(out.contains("回执 JSON 不同：$[0].log[0].topics[0]"), out);
    }

    @Test
    void aMissingReceiptIsFound() throws Exception {
        tamperInfos = s -> "[]";
        String out = run(List.of(7L), false);
        assertTrue(out.contains("回执 JSON 不同：$ 长度不同：HTTP 0，gRPC 1"), out);
    }

    @Test
    void aLaterFailureOnBothSidesDoesNotHideADifferenceInTheBlock() throws Exception {
        // 两边都没有回执 → 两边都在核对时报同样的错；块里的金额不一样，不能被这个同样的错盖住
        noReceipts = true;
        tamperBlock = s -> s.replace("\"amount\":1007", "\"amount\":9999");
        String out = run(List.of(7L), false);
        assertTrue(out.contains("value.amount：HTTP 9999，gRPC 1007"), out);
    }

    @Test
    void identicalTextButTheSameParseFailureIsNotAProof() throws Exception {
        noReceipts = true;
        String out = run(List.of(7L, 8L), false);
        assertTrue(out.contains("0 个块完全一致，2 个原文一致、两边解析同样失败"), out);
        assertTrue(out.contains("什么也没证明"), out);
    }

    @Test
    void blocksNobodyHasProveNothing() throws Exception {
        missing = java.util.Set.of(7L, 8L);
        String out = run(List.of(7L, 8L), false);
        assertTrue(out.contains("节点上还没有块 7"), out);
        assertTrue(out.contains("什么也没证明"), out);
        // 有一个真比上了，缺的块只是单独列出来
        missing = java.util.Set.of(8L);
        out = run(List.of(7L, 8L), true);
        assertTrue(out.contains("1 个块完全一致，1 个原文一致、两边解析同样失败"), out);
    }

    @Test
    void blocksNewerThanTheHeadAreRefused() throws Exception {
        String out = run(List.of(HEAD + 1), false);
        assertTrue(out.contains("比最新固化块还新"), out);
    }
}
