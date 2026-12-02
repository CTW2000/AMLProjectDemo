package com.amlproject.tron.node;

import com.amlproject.tron.node.model.Block;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Deque;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 在本机起一个假的「节点」HTTP 服务，测试客户端的请求格式、Key 传递、重试和错误处理。
 * 不访问外网。
 */
class HttpTronNodeClientTest {

    /** 假节点的一次响应。retryAfterZero=true 时带 Retry-After: 0，让重试不等待，测试跑得快。 */
    record Reply(int status, String body, boolean retryAfterZero) {
        static Reply ok(String body) {
            return new Reply(200, body, false);
        }

        static Reply error(int status, String body) {
            return new Reply(status, body, true);
        }
    }

    /** 收到的一次请求。 */
    record Seen(String path, String body, String apiKey) {
    }

    private HttpServer server;
    private String baseUrl;
    private final Map<String, Deque<Reply>> replies = new ConcurrentHashMap<>();
    private final List<Seen> seen = Collections.synchronizedList(new ArrayList<>());

    @BeforeEach
    void startServer() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", this::handle);
        server.start();
        baseUrl = "http://127.0.0.1:" + server.getAddress().getPort();
    }

    @AfterEach
    void stopServer() {
        server.stop(0);
    }

    private void handle(HttpExchange ex) throws IOException {
        String path = ex.getRequestURI().getPath();
        String body = new String(ex.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
        seen.add(new Seen(path, body, ex.getRequestHeaders().getFirst("TRON-PRO-API-KEY")));
        Deque<Reply> queue = replies.get(path);
        Reply r = (queue == null || queue.isEmpty()) ? new Reply(404, "no such path", false) : queue.poll();
        if (r.retryAfterZero()) {
            ex.getResponseHeaders().add("Retry-After", "0");
        }
        byte[] bytes = r.body().getBytes(StandardCharsets.UTF_8);
        ex.sendResponseHeaders(r.status(), bytes.length);
        try (OutputStream os = ex.getResponseBody()) {
            os.write(bytes);
        }
    }

    private void reply(String path, Reply... rs) {
        replies.computeIfAbsent(path, k -> new ArrayDeque<>()).addAll(List.of(rs));
    }

    private HttpTronNodeClient client(String apiKey, int maxAttempts) {
        return new HttpTronNodeClient(new HttpTronNodeClient.Settings(
                baseUrl + "/", baseUrl, apiKey, "TRON-PRO-API-KEY",
                Duration.ofSeconds(2), Duration.ofSeconds(5), maxAttempts, 1000));
    }

    private static String fixture(String name) throws IOException {
        try (InputStream in = HttpTronNodeClientTest.class.getResourceAsStream("/fixtures/" + name)) {
            return new String(in.readAllBytes(), StandardCharsets.UTF_8);
        }
    }

    @Test
    void sendsApiKeyHeaderAndUsesSolidityEndpoint() throws IOException {
        reply("/walletsolidity/getblockbynum", Reply.ok(fixture("block-two-txs.json")));
        try (var c = client("secret-key", 3)) {
            Block b = c.getBlock(78124999).orElseThrow();
            assertEquals(78124999L, b.number());
        }
        assertEquals(1, seen.size());
        assertEquals("/walletsolidity/getblockbynum", seen.get(0).path());
        assertEquals("{\"num\":78124999}", seen.get(0).body());
        assertEquals("secret-key", seen.get(0).apiKey());
    }

    @Test
    void omitsApiKeyHeaderWhenNotConfigured() {
        reply("/walletsolidity/getnowblock", Reply.ok("{\"blockID\":\"x\",\"block_header\":{\"raw_data\":{\"number\":42}}}"));
        try (var c = client(null, 3)) {
            assertEquals(42L, c.latestSolidifiedBlockNumber());
        }
        assertNull(seen.get(0).apiKey());
    }

    @Test
    void describeNeverLeaksTheKey() {
        try (var c = client("secret-key", 3)) {
            assertFalse(c.describe().contains("secret-key"));
            assertTrue(c.describe().contains("已配置"));
        }
    }

    @Test
    void retriesAfterRateLimitThenSucceeds() {
        reply("/wallet/getnowblock",
                Reply.error(429, "{\"Error\":\"too many requests\"}"),
                Reply.error(403, "{\"success\":false,\"error\":\"The key exceeds the frequency limit\"}"),
                Reply.ok("{\"blockID\":\"x\",\"block_header\":{\"raw_data\":{\"number\":7}}}"));
        try (var c = client(null, 5)) {
            assertEquals(7L, c.latestBlockNumber());
            assertEquals(3, c.requestCount(), "两次被限流 + 一次成功");
        }
    }

    @Test
    void givesUpAfterMaxAttempts() {
        reply("/walletsolidity/getnowblock",
                Reply.error(503, "busy"), Reply.error(503, "busy"), Reply.error(503, "busy"));
        try (var c = client(null, 3)) {
            NodeException e = assertThrows(NodeException.class, c::latestSolidifiedBlockNumber);
            assertTrue(e.getMessage().contains("重试 3 次仍失败"), e.getMessage());
            assertEquals(3, c.requestCount());
        }
    }

    @Test
    void doesNotRetryNodeSideErrorOrMissingPath() {
        reply("/walletsolidity/gettransactioninfobyblocknum", Reply.ok("{\"Error\":\"NumberFormatException\"}"));
        try (var c = client(null, 5)) {
            NodeException e = assertThrows(NodeException.class, () -> c.getTransactionInfos(1));
            assertTrue(e.getMessage().contains("NumberFormatException"));
            assertEquals(1, c.requestCount(), "参数错误重试也没用，只发一次");

            // 没配置的路径返回 404
            NodeException e404 = assertThrows(NodeException.class, () -> c.getBlocks(0, 2));
            assertTrue(e404.getMessage().contains("404"));
            assertEquals(2, c.requestCount());
        }
    }

    @Test
    void retriesWhenBodyIsTruncated() {
        reply("/walletsolidity/getnowblock",
                Reply.ok("{\"blockID\":\"x\",\"block_hea"),
                Reply.ok("{\"blockID\":\"x\",\"block_header\":{\"raw_data\":{\"number\":9}}}"));
        // 第一次是 200 但 JSON 不完整，不带 Retry-After，会按 1 秒退避后重试
        try (var c = client(null, 2)) {
            assertEquals(9L, c.latestSolidifiedBlockNumber());
            assertEquals(2, c.requestCount());
        }
    }

    @Test
    void rejectsBlockWithUnexpectedNumber() {
        reply("/walletsolidity/getblockbynum",
                Reply.ok("{\"blockID\":\"x\",\"block_header\":{\"raw_data\":{\"number\":5}}}"));
        try (var c = client(null, 1)) {
            NodeException e = assertThrows(NodeException.class, () -> c.getBlock(6));
            assertTrue(e.getMessage().contains("返回了块 5"));
        }
    }

    @Test
    void missingBlockIsEmpty() {
        reply("/walletsolidity/getblockbynum", Reply.ok("{}"));
        try (var c = client(null, 1)) {
            assertTrue(c.getBlock(999_999_999L).isEmpty());
        }
    }

    @Test
    void getBlocksSortsAndValidatesRange() throws IOException {
        reply("/walletsolidity/getblockbylimitnext", Reply.ok(fixture("blocks-range.json")));
        try (var c = client(null, 1)) {
            List<Block> blocks = c.getBlocks(100, 102);
            assertEquals(List.of(100L, 101L), blocks.stream().map(Block::number).toList());
            assertEquals("{\"startNum\":100,\"endNum\":102}", seen.get(0).body());

            assertThrows(IllegalArgumentException.class, () -> c.getBlocks(5, 5));
            assertThrows(IllegalArgumentException.class, () -> c.getBlocks(0, 101));
            assertThrows(IllegalArgumentException.class, () -> c.getBlock(-1));
        }
        reply("/walletsolidity/getblockbylimitnext", Reply.ok(fixture("blocks-range.json")));
        try (var c = client(null, 1)) {
            NodeException e = assertThrows(NodeException.class, () -> c.getBlocks(100, 101));
            assertTrue(e.getMessage().contains("区间外"));
        }
    }

    @Test
    void rejectsReceiptsFromAnotherBlock() throws IOException {
        reply("/walletsolidity/gettransactioninfobyblocknum", Reply.ok(fixture("txinfos-two.json")));
        try (var c = client(null, 1)) {
            NodeException e = assertThrows(NodeException.class, () -> c.getTransactionInfos(1));
            assertTrue(e.getMessage().contains("78124999"));
        }
    }

    @Test
    void connectionFailureExplainsTheCause() {
        server.stop(0); // 端口上没人监听 → 连接被拒
        try (var c = client(null, 1)) {
            NodeException e = assertThrows(NodeException.class, c::latestSolidifiedBlockNumber);
            assertTrue(e.getMessage().contains("ConnectException"), e.getMessage());
            assertFalse(e.getMessage().endsWith("null"), "不能只打印 null: " + e.getMessage());
        }
    }

    @Test
    void describeWalksTheCauseChain() {
        String s = HttpTronNodeClient.describe(new IOException(new java.net.ConnectException()));
        assertTrue(s.startsWith("IOException"), s);
        assertTrue(s.contains("← ConnectException"), s);
    }

    @Test
    void backoffGrowsAndIsCapped() {
        long first = HttpTronNodeClient.backoff(1).toMillis();
        long third = HttpTronNodeClient.backoff(3).toMillis();
        long huge = HttpTronNodeClient.backoff(50).toMillis();
        assertTrue(first >= 1000 && first <= 1200, "第 1 次约 1 秒: " + first);
        assertTrue(third >= 4000 && third <= 4800, "第 3 次约 4 秒: " + third);
        assertTrue(huge >= 30000 && huge <= 36000, "上限约 30 秒: " + huge);
    }

    @Test
    void retryableStatusCodes() {
        for (int code : new int[]{429, 403, 500, 502, 503, 504}) {
            assertTrue(HttpTronNodeClient.isRetryable(code), "应重试 " + code);
        }
        for (int code : new int[]{400, 401, 404, 405}) {
            assertFalse(HttpTronNodeClient.isRetryable(code), "不应重试 " + code);
        }
    }
}
