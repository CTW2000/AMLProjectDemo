package com.amlproject.tron.node;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.DynamicTest;
import org.junit.jupiter.api.TestFactory;
import org.tron.api.GrpcAPI.BlockExtention;
import org.tron.api.GrpcAPI.TransactionInfoList;

import java.io.IOException;
import java.io.InputStream;
import java.net.URISyntaxException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;
import java.util.zip.GZIPInputStream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;

/**
 * 真节点上存下来的同一个块的两份原始数据（compare-sources --save，在服务器 10.1.101.182 的 java-tron 4.8.2.4 上取的）：
 * HTTP 8091 返回的 JSON 和 gRPC 50061 返回的 protobuf。离开节点也能证明 GrpcJson 转出的 JSON 和 HTTP 逐字相同，
 * 换依赖版本、重新复制 .proto 之后跑这个就知道有没有变。
 *
 * <p>每个块 4 个文件，在 src/test/resources/fixtures/grpc：http-block-N.json.gz、http-txinfos-N.json.gz、
 * grpc-block-N.pb.gz、grpc-txinfos-N.pb.gz。
 */
class GrpcRealFixturesTest {

    private static final ObjectMapper M = new ObjectMapper();
    private static final Pattern BLOCK_FILE = Pattern.compile("grpc-block-(\\d+)\\.pb\\.gz");

    @TestFactory
    Stream<DynamicTest> grpcJsonMatchesTheNodesHttpJsonByteForByte() throws IOException, URISyntaxException {
        Path dir = Path.of(GrpcRealFixturesTest.class.getResource("/fixtures/grpc").toURI());
        List<Long> blocks;
        try (Stream<Path> files = Files.list(dir)) {
            blocks = files.map(p -> BLOCK_FILE.matcher(p.getFileName().toString()))
                    .filter(Matcher::matches).map(m -> Long.parseLong(m.group(1))).sorted().toList();
        }
        assertFalse(blocks.isEmpty(), "fixtures/grpc 里没有样例");
        return blocks.stream().map(n -> DynamicTest.dynamicTest("块 " + n, () -> check(dir, n)));
    }

    private static void check(Path dir, long n) throws IOException {
        BlockExtention block = BlockExtention.parseFrom(gunzip(dir.resolve("grpc-block-" + n + ".pb.gz")));
        TransactionInfoList infos = TransactionInfoList.parseFrom(gunzip(dir.resolve("grpc-txinfos-" + n + ".pb.gz")));
        ObjectNode httpBlock = (ObjectNode) M.readTree(gunzip(dir.resolve("http-block-" + n + ".json.gz")));
        JsonNode httpInfos = M.readTree(gunzip(dir.resolve("http-txinfos-" + n + ".json.gz")));
        // 和 compare-sources 一样：HTTP 才有的 contract_address 不比；块号 ≤ 0 时 HTTP 回 {}，gRPC 回 []
        for (JsonNode tx : httpBlock.path("transactions")) {
            ((ObjectNode) tx).remove(GrpcJson.HTTP_ONLY_TX_FIELD);
        }
        String httpInfosText = httpInfos.isObject() && httpInfos.isEmpty() ? "[]" : httpInfos.toString();

        JsonNode grpcBlock = GrpcJson.block(block);
        JsonNode grpcInfos = GrpcJson.transactionInfos(infos);
        assertEquals(httpBlock.toString(), grpcBlock.toString(), "块 " + n + " 的 JSON（含字段顺序）");
        assertEquals(httpInfosText, grpcInfos.toString(), "块 " + n + " 的回执 JSON");
        assertEquals(HttpJsonParser.parseBlock(httpBlock), HttpJsonParser.parseBlock(grpcBlock), "解析出的块");
        assertEquals(HttpJsonParser.parseTransactionInfos(httpInfos), HttpJsonParser.parseTransactionInfos(grpcInfos),
                "解析出的回执");
    }

    private static byte[] gunzip(Path p) throws IOException {
        try (InputStream in = new GZIPInputStream(Files.newInputStream(p))) {
            return in.readAllBytes();
        }
    }
}
