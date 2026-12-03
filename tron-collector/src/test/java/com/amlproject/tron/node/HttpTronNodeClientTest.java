package com.amlproject.tron.node;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.amlproject.tron.node.model.Block;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;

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
        return client(apiKey, maxAttempts, Duration.ofMillis(200));
    }

    private HttpTronNodeClient client(String apiKey, int maxAttempts, Duration cooldown) {
        return new HttpTronNodeClient(new HttpTronNodeClient.Settings(
                baseUrl + "/", baseUrl, apiKey, "TRON-PRO-API-KEY",
                Duration.ofSeconds(2), Duration.ofSeconds(5), maxAttempts, 1000, cooldown));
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
    void describeSaysWhenTheKeyIsInTheUrl() {
        String url = baseUrl + "/node/v1/tron/mainnet/secret-in-path";
        try (var c = new HttpTronNodeClient(new HttpTronNodeClient.Settings(url, url, null, "TRON-PRO-API-KEY",
                Duration.ofSeconds(1), Duration.ofSeconds(1), 1, 1, Duration.ZERO))) {
            assertFalse(c.describe().contains("secret-in-path"), c.describe());
            assertTrue(c.describe().contains("Key 在地址里"), c.describe());
        }
        try (var c = client(null, 1)) {
            assertTrue(c.describe().contains("API Key 未配置"), c.describe());
        }
    }

    @Test
    void unauthorizedHintMentionsKeyInUrl() {
        reply("/walletsolidity/getnowblock", Reply.error(401, "{\"error\":\"apiKey does not exist\"}"));
        try (var c = client(null, 3)) {
            NodeException e = assertThrows(NodeException.class, c::latestSolidifiedBlockNumber);
            assertTrue(e.getMessage().contains("粘贴两遍"), e.getMessage());
            assertFalse(e.getMessage().contains("403"), "401 的提示不应再说 403：" + e.getMessage());
        }
        assertEquals(1, seen.size(), "401 不应重试");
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
    void nodeSideErrorIsRetriedButMissingPathIsNot() {
        // {"Error": …} 分不清是参数错（重试没用）还是节点内部偶发异常（重试能好），按普通故障重试，用尽再报错
        reply("/walletsolidity/gettransactioninfobyblocknum", Reply.ok("{\"Error\":\"NumberFormatException\"}"),
                Reply.ok("{\"Error\":\"NumberFormatException\"}"));
        try (var c = client(null, 2)) {
            NodeException e = assertThrows(NodeException.class, () -> c.getTransactionInfos(1));
            assertTrue(e.getMessage().contains("NumberFormatException"), e.getMessage());
            assertEquals(2, c.requestCount(), "重试用尽才报错");

            // 没配置的路径返回 404：重试不会好，只发一次
            NodeException e404 = assertThrows(NodeException.class, () -> c.getBlocks(0, 2));
            assertTrue(e404.getMessage().contains("404"));
            assertEquals(3, c.requestCount());
        }
    }

    @Test
    void nodeInternalErrorIsRetriedThenSucceeds() {
        // 节点内部异常也以 200 + {"Error": …} 返回（阶段 0 实验 X1）；偶发一次不该让回填停下
        reply("/walletsolidity/getnowblock",
                Reply.ok("{\"Error\":\"class java.lang.NullPointerException : null\"}"),
                Reply.ok("{\"blockID\":\"x\",\"block_header\":{\"raw_data\":{\"number\":4}}}"));
        try (var c = client(null, 3)) {
            assertEquals(4L, c.latestSolidifiedBlockNumber());
            assertEquals(2, c.requestCount());
        }
    }

    @Test
    void unrecognizedBlockReplyIsRetriedThenAnErrorNotAMissingBlock() {
        // 200 + 看不懂的对象（不是 {}，也没有 block_header）：以前当成「节点上还没有这个块」，上层会对着它一直重试
        reply("/walletsolidity/getblockbynum",
                Reply.ok("{\"code\":\"SERVER_BUSY\"}"), Reply.ok("{\"code\":\"SERVER_BUSY\"}"));
        try (var c = client(null, 2)) {
            NodeException e = assertThrows(NodeException.class, () -> c.getBlock(5));
            assertEquals(2, c.requestCount(), "先按普通故障重试，用尽后报错");
            assertTrue(e.getMessage().contains("[code]"), "要说清返回了什么形状：" + e.getMessage());
            assertFalse(e.getMessage().contains("SERVER_BUSY"), "不带服务商写的内容：" + e.getMessage());
        }
    }

    @Test
    void busyReceiptReplyIsRetriedThenSucceeds() {
        // 同一种情况，取回执和取块用同一个规矩：以前取回执遇到一次就停下
        reply("/walletsolidity/gettransactioninfobyblocknum", Reply.ok("{\"code\":\"SERVER_BUSY\"}"), Reply.ok("[]"));
        try (var c = client(null, 3)) {
            assertTrue(c.getTransactionInfos(5).isEmpty());
            assertEquals(2, c.requestCount());
        }
    }

    @Test
    void repeated403StopsAfterOneCooldownWithKeyHint() {
        // 一直 403：第一次按限流冷却后再试一次（TronGrid 超频封 30 秒，冷却正好 30 秒），还是 403 就不是限流了，
        // 直接报 Key 或额度问题，不再把 5 次都耗完（默认配置下要 2 分钟）
        Reply forbidden = Reply.error(403, "{\"success\":false}");
        reply("/walletsolidity/getnowblock", forbidden, forbidden, forbidden, forbidden, forbidden);
        try (var c = client(null, 5)) {
            NodeException e = assertThrows(NodeException.class, c::latestSolidifiedBlockNumber);
            assertEquals(2, c.requestCount(), "403 只再试一次");
            assertTrue(e.getMessage().contains("第二次 403"), e.getMessage());
            assertTrue(e.getMessage().contains("额度"), e.getMessage());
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
    }

    @Test
    void getBlocksRejectsOutOfRangeAndDuplicates() throws IOException {
        reply("/walletsolidity/getblockbylimitnext",
                Reply.ok(fixture("blocks-range.json")),   // 100、101，但只要 [100,101)
                Reply.ok("{\"block\":[" + block(100) + "," + block(100) + "]}"));
        try (var c = client(null, 1)) {
            NodeException outOfRange = assertThrows(NodeException.class, () -> c.getBlocks(100, 101));
            assertTrue(outOfRange.getMessage().contains("区间外"), outOfRange.getMessage());
            NodeException dup = assertThrows(NodeException.class, () -> c.getBlocks(100, 102));
            assertTrue(dup.getMessage().contains("重复"), dup.getMessage());
        }
    }

    @Test
    void getBlocksReportsMissingBlocksAsIncomplete() {
        // 少给了块：不能当成「这几个块不存在」，要让调用方稍后重试
        reply("/walletsolidity/getblockbylimitnext",
                Reply.ok("{\"block\":[" + block(100) + "]}"),
                Reply.ok("{\"block\":[" + block(100) + "," + block(102) + "]}"),
                Reply.ok("{}"));
        try (var c = client(null, 1)) {
            assertThrows(IncompleteDataException.class, () -> c.getBlocks(100, 103));
            IncompleteDataException gap = assertThrows(IncompleteDataException.class, () -> c.getBlocks(100, 103));
            assertTrue(gap.getMessage().contains("缺了块 101"), gap.getMessage());
            assertThrows(IncompleteDataException.class, () -> c.getBlocks(100, 103));
        }
    }

    private static String block(long n) {
        return "{\"blockID\":\"b" + n + "\",\"block_header\":{\"raw_data\":{\"number\":" + n + "}}}";
    }

    @Test
    void unexpectedReceiptShapeIsAnErrorNotAnEmptyBlock() {
        reply("/walletsolidity/gettransactioninfobyblocknum",
                Reply.ok("{\"code\":\"SERVER_BUSY\"}"),
                Reply.ok("{}"));
        try (var c = client(null, 1)) {
            assertThrows(NodeException.class, () -> c.getTransactionInfos(5));
            assertTrue(c.getTransactionInfos(5).isEmpty(), "{} 是节点表示「没有回执」的正常写法");
        }
    }

    @Test
    void blockWithReceiptsTurnsMissingBlockIntoIncomplete() {
        reply("/walletsolidity/getblockbynum", Reply.ok("{}"));
        try (var c = client(null, 1)) {
            assertThrows(IncompleteDataException.class, () -> c.getBlockWithReceipts(5));
        }
    }

    @Test
    void rateLimitPausesBeforeRetrying() {
        // 403 且没有 Retry-After：按配置的冷却时间（这里 300ms）暂停后再试
        reply("/walletsolidity/getnowblock",
                new Reply(403, "{\"success\":false}", false),
                Reply.ok("{\"blockID\":\"x\",\"block_header\":{\"raw_data\":{\"number\":3}}}"));
        try (var c = client(null, 3, Duration.ofMillis(300))) {
            long start = System.nanoTime();
            assertEquals(3L, c.latestSolidifiedBlockNumber());
            long elapsedMs = (System.nanoTime() - start) / 1_000_000;
            assertTrue(elapsedMs >= 290, "应至少冷却 300ms，实际 " + elapsedMs);
        }
    }

    @Test
    void urlsAreRedactedWhenPrinted() {
        assertEquals("https://api.trongrid.io", HttpTronNodeClient.redact("https://api.trongrid.io"));
        assertEquals("http://10.0.0.10:8091", HttpTronNodeClient.redact("http://10.0.0.10:8091"));
        assertEquals("https://go.getblock.io/***", HttpTronNodeClient.redact("https://go.getblock.io/abc123secret"));
        assertEquals("https://x.example/***", HttpTronNodeClient.redact("https://x.example?apikey=secret"));

        var settings = new HttpTronNodeClient.Settings("https://go.getblock.io/abc123secret",
                "https://go.getblock.io/abc123secret", "k", "h", Duration.ofSeconds(1), Duration.ofSeconds(1),
                1, 1, Duration.ZERO);
        assertFalse(settings.toString().contains("abc123secret"));
        try (var c = new HttpTronNodeClient(settings)) {
            assertFalse(c.describe().contains("abc123secret"));
        }
    }

    @Test
    void badUrlsAreRejectedWithoutEchoingThem() {
        for (String bad : new String[]{"ftp://host", "not a url with secret", "https://"}) {
            IllegalArgumentException e = assertThrows(IllegalArgumentException.class, () ->
                    new HttpTronNodeClient.Settings(bad, bad, null, "h", Duration.ofSeconds(1),
                            Duration.ofSeconds(1), 1, 1, Duration.ZERO));
            assertFalse(e.getMessage().contains("secret"), e.getMessage());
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

    // ---- 确认数模式（给只提供 /wallet/* 的服务商，如 ZAN）----

    private HttpTronNodeClient confirmationsClient() {
        return new HttpTronNodeClient(new HttpTronNodeClient.Settings(
                baseUrl, baseUrl + "/unused", null, "TRON-PRO-API-KEY",
                Duration.ofSeconds(2), Duration.ofSeconds(5), 1, 1000, Duration.ofMillis(200),
                HttpTronNodeClient.Finality.CONFIRMATIONS, 20));
    }

    private static String nowBlock(long n) {
        return "{\"blockID\":\"x\",\"block_header\":{\"raw_data\":{\"number\":" + n + "}}}";
    }

    @Test
    void confirmationsModeUsesWalletEndpointsAndConfirmationDepth() throws IOException {
        reply("/wallet/getnowblock", Reply.ok(nowBlock(78125019)));
        reply("/wallet/getblockbynum", Reply.ok(fixture("block-two-txs.json")));
        try (var c = confirmationsClient()) {
            assertEquals(78124999L, c.latestSolidifiedBlockNumber(), "链头 78125019 − 20 个确认");
            assertEquals(78124999L, c.getBlock(78124999).orElseThrow().number());
            assertTrue(c.describe().contains("落后链头 20 个块"), c.describe());
        }
        assertEquals(List.of("/wallet/getnowblock", "/wallet/getblockbynum"),
                seen.stream().map(Seen::path).toList(), "不应访问 /walletsolidity，也不应多问链头");
    }

    @Test
    void latestSolidifiedBlockIsOneRequestAndKeepsTheTransactions() throws IOException {
        // 固化模式下 getnowblock 返回的就是整个块：sync 跟块时用它省掉一次 getblockbynum
        reply("/walletsolidity/getnowblock", Reply.ok(fixture("block-two-txs.json")));
        try (var c = client(null, 3)) {
            Block b = c.latestSolidifiedBlock();
            assertEquals(78124999L, b.number());
            assertEquals(2, b.transactions().size(), "交易要原样带回来，否则回执对不上");
            assertEquals(1, c.requestCount());
        }
        assertEquals(List.of("/walletsolidity/getnowblock"), seen.stream().map(Seen::path).toList());
    }

    @Test
    void anEmptyNowBlockMeansTryAgainLaterInBothModes() {
        // 服务商某台后端节点还没同步好时 getnowblock 回 {}：和确认数模式一样当「稍后再取」，不是要人看的错
        reply("/walletsolidity/getnowblock", Reply.ok("{}"));
        try (var c = client(null, 3)) {
            assertThrows(IncompleteDataException.class, c::latestSolidifiedBlock);
        }
    }

    @Test
    void aResponseThatStallsHalfwayIsCutOffByTheRequestTimeoutAndRetried() throws Exception {
        // Mac 实测：服务商发了响应头和一部分内容后停住，HttpRequest.timeout 管不到读内容这一段，sync 卡了 4 分半。
        // 这里假节点第一次只发 7 个字节就停 6 秒，请求超时是 1 秒：应该 1 秒左右放弃、重试，第二次拿到块
        String body = fixture("block-two-txs.json");
        java.util.concurrent.atomic.AtomicInteger calls = new java.util.concurrent.atomic.AtomicInteger();
        HttpServer stalling = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        stalling.setExecutor(java.util.concurrent.Executors.newCachedThreadPool());
        stalling.createContext("/", ex -> {
            ex.getRequestBody().readAllBytes();
            byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
            ex.sendResponseHeaders(200, bytes.length);
            try (OutputStream os = ex.getResponseBody()) {
                int from = 0;
                if (calls.incrementAndGet() == 1) {
                    os.write(bytes, 0, 7);
                    os.flush();
                    try {
                        Thread.sleep(6_000);
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                    }
                    from = 7;
                }
                os.write(bytes, from, bytes.length - from);
            } catch (IOException clientGaveUp) {
                // 客户端超时后断开，写不进去是预期的
            }
        });
        stalling.start();
        String url = "http://127.0.0.1:" + stalling.getAddress().getPort();
        try (var c = new HttpTronNodeClient(new HttpTronNodeClient.Settings(url + "/", url, null, "TRON-PRO-API-KEY",
                Duration.ofSeconds(1), Duration.ofSeconds(1), 3, 1000, Duration.ofMillis(200)))) {
            long t0 = System.nanoTime();
            Block b = c.getBlock(78124999).orElseThrow();
            long ms = (System.nanoTime() - t0) / 1_000_000;
            assertEquals(78124999L, b.number());
            assertEquals(2, calls.get(), "第一次超时后重试");
            assertTrue(ms < 4_500, "不能等到服务端自己断开（6 秒）: " + ms + " 毫秒");
        } finally {
            stalling.stop(0);
        }
    }

    @Test
    void confirmationsModeLatestBlockAsksTheHeadThenFetchesTheBlock() throws IOException {
        reply("/wallet/getnowblock", Reply.ok(nowBlock(78125019)));
        reply("/wallet/getblockbynum", Reply.ok(fixture("block-two-txs.json")));
        try (var c = confirmationsClient()) {
            assertEquals(78124999L, c.latestSolidifiedBlock().number(), "链头 − 20 个确认，再取那个块");
        }
        assertEquals(List.of("/wallet/getnowblock", "/wallet/getblockbynum"), seen.stream().map(Seen::path).toList());
    }

    @Test
    void confirmationsModeTreatsRecentBlocksAsNotYetAvailable() {
        reply("/wallet/getnowblock", Reply.ok(nowBlock(1000)), Reply.ok(nowBlock(1000)), Reply.ok(nowBlock(1000)));
        try (var c = confirmationsClient()) {
            assertTrue(c.getBlock(990).isEmpty(), "确认数不够的块当作「还没有」，和 /walletsolidity 一致");
            assertThrows(IncompleteDataException.class, () -> c.getTransactionInfos(981));
            assertThrows(IncompleteDataException.class, () -> c.getBlocks(975, 985));
        }
        assertTrue(seen.stream().allMatch(s -> s.path().equals("/wallet/getnowblock")),
                "只问了链头，没有去取确认数不够的块");
    }

    @Test
    void confirmationsModeDoesNotGoBackwardsOnALaggingBackend() {
        reply("/wallet/getnowblock", Reply.ok(nowBlock(1000)), Reply.ok(nowBlock(995)));
        reply("/wallet/gettransactioninfobyblocknum", Reply.ok("[]"));
        try (var c = confirmationsClient()) {
            assertEquals(980L, c.latestSolidifiedBlockNumber());
            assertEquals(980L, c.latestSolidifiedBlockNumber(), "碰到落后的后端节点，已确认的高度不倒退");
            assertTrue(c.getTransactionInfos(980).isEmpty());
        }
        assertEquals(3, seen.size(), "块 980 已知是最终的，取回执前不用再问链头");
    }

    @Test
    void rejectsTooFewConfirmations() {
        IllegalArgumentException e = assertThrows(IllegalArgumentException.class, () -> new HttpTronNodeClient.Settings(
                baseUrl, baseUrl, null, "TRON-PRO-API-KEY", Duration.ofSeconds(1), Duration.ofSeconds(1), 1, 1,
                Duration.ZERO, HttpTronNodeClient.Finality.CONFIRMATIONS, 5));
        assertTrue(e.getMessage().contains("19"), e.getMessage());
    }

    @Test
    void parsesFinalityConfigValues() {
        assertEquals(HttpTronNodeClient.Finality.CONFIRMATIONS, HttpTronNodeClient.Finality.parse(" Confirmations "));
        assertEquals(HttpTronNodeClient.Finality.SOLIDITY, HttpTronNodeClient.Finality.parse("solidity"));
        assertThrows(IllegalArgumentException.class, () -> HttpTronNodeClient.Finality.parse("wallet"));
    }

    @Test
    void notFoundHintPointsToConfirmationsMode() {
        try (var c = client(null, 3)) {
            NodeException e = assertThrows(NodeException.class, c::latestSolidifiedBlockNumber);
            assertTrue(e.getMessage().contains("node.http.finality=confirmations"), e.getMessage());
        }
        assertEquals(1, seen.size(), "404 不应重试");
    }

    // ---- 服务商在报错里回显带 Key 的地址时，Key 不能进异常信息和日志 ----
    // 实测 ZAN：请求体解析失败时回 HTTP 200 + {"status":200,"error":"param error…","path":"/node/v1/tron/mainnet/<Key>/…"}。

    private static final String KEY = "0123456789abcdef0123456789abcdef";
    private static final String KEY_PATH = "/node/v1/tron/mainnet/" + KEY;

    /** Key 写在地址路径里的客户端（ZAN 的写法）。 */
    private HttpTronNodeClient keyInPathClient(int maxAttempts) {
        String url = baseUrl + KEY_PATH;
        return new HttpTronNodeClient(new HttpTronNodeClient.Settings(url, url, null, "TRON-PRO-API-KEY",
                Duration.ofSeconds(2), Duration.ofSeconds(5), maxAttempts, 1000, Duration.ofMillis(200)));
    }

    /** ZAN 那种报错：把收到的请求路径原样放进响应。 */
    private static String zanStyleError(String path) {
        return "{\"timestamp\":\"2026-12-03T02:14:22Z\",\"status\":200,"
                + "\"error\":\"param error; failed to parse request body\",\"path\":\"" + path + "\"}";
    }

    private static ListAppender<ILoggingEvent> captureLogs() {
        ListAppender<ILoggingEvent> app = new ListAppender<>();
        app.start();
        ((Logger) LoggerFactory.getLogger(HttpTronNodeClient.class)).addAppender(app);
        return app;
    }

    private static void releaseLogs(ListAppender<ILoggingEvent> app) {
        ((Logger) LoggerFactory.getLogger(HttpTronNodeClient.class)).detachAppender(app);
    }

    private static void assertNoKey(String text) {
        assertFalse(text.contains(KEY), "Key 不应出现在这里：" + text);
        // 截断不能把 Key 切成两半、留下前一半
        assertFalse(text.contains(KEY.substring(0, 12)), "Key 的前一部分也不应出现：" + text);
    }

    @Test
    void keyEchoedInErrorBodiesIsHiddenInExceptionsAndLogs() {
        String block = KEY_PATH + "/walletsolidity/getblockbynum";
        String infos = KEY_PATH + "/walletsolidity/gettransactioninfobyblocknum";
        reply(block, Reply.error(404, "Cannot POST " + block));
        reply(infos, Reply.error(503, "{\"message\":\"upstream unavailable: " + infos + "\"}"),
                Reply.error(503, "{\"message\":\"upstream unavailable: " + infos + "\"}"));
        ListAppender<ILoggingEvent> logs = captureLogs();
        try (var c = keyInPathClient(2)) {
            NodeException notFound = assertThrows(NodeException.class, () -> c.getBlock(1));
            assertNoKey(notFound.getMessage());
            assertTrue(notFound.getMessage().contains("/walletsolidity/getblockbynum"),
                    "隐藏 Key 之后，接口名还要留着，方便排查：" + notFound.getMessage());
            NodeException busy = assertThrows(NodeException.class, () -> c.getTransactionInfos(1));
            assertNoKey(busy.getMessage());
            assertEquals(1, logs.list.size(), "503 重试前应写 1 条 WARN");
            logs.list.forEach(ev -> assertNoKey(ev.getFormattedMessage()));
        } finally {
            releaseLogs(logs);
        }
    }

    @Test
    void keyEchoedInA200ResponseIsHiddenInExceptionsAndLogs() {
        String block = KEY_PATH + "/walletsolidity/getblockbynum";
        String errorReply = "{\"Error\":\"class java.lang.IllegalArgumentException : bad path " + block + "\"}";
        reply(block, Reply.ok("Cannot POST " + block), Reply.ok("Cannot POST " + block),
                Reply.ok(errorReply), Reply.ok(errorReply));
        ListAppender<ILoggingEvent> logs = captureLogs();
        try (var c = keyInPathClient(2)) {
            NodeException notJson = assertThrows(NodeException.class, () -> c.getBlock(1));
            assertNoKey(notJson.getMessage());
            NodeException error = assertThrows(NodeException.class, () -> c.getBlock(1));
            assertNoKey(error.getMessage());
            logs.list.forEach(ev -> assertNoKey(ev.getFormattedMessage()));
        } finally {
            releaseLogs(logs);
        }
    }

    @Test
    void keyEchoedInAnUnexpectedJsonObjectIsHidden() {
        String now = KEY_PATH + "/walletsolidity/getnowblock";
        String infos = KEY_PATH + "/walletsolidity/gettransactioninfobyblocknum";
        reply(now, Reply.ok(zanStyleError(now)));
        reply(infos, Reply.ok(zanStyleError(infos)));
        try (var c = keyInPathClient(1)) {
            NodeException nowBlock = assertThrows(NodeException.class, c::latestSolidifiedBlockNumber);
            assertNoKey(nowBlock.getMessage());
            NodeException receipts = assertThrows(NodeException.class, () -> c.getTransactionInfos(1));
            assertNoKey(receipts.getMessage());
            assertTrue(receipts.getMessage().contains("[error, path, status, timestamp]"),
                    "不带内容，但要说清返回了什么形状，方便排查：" + receipts.getMessage());
        }
    }

    @Test
    void keyIsHiddenEvenWhenTheServerEscapesOrEncodesThePath() {
        String block = KEY_PATH + "/walletsolidity/getblockbynum";
        String jsonEscaped = block.replace("/", "\\/");
        String percentEncoded = block.replace("/", "%2F");
        reply(block, Reply.error(400, "{\"path\":\"" + jsonEscaped + "\"}"), Reply.error(400, "bad request: " + percentEncoded));
        try (var c = keyInPathClient(1)) {
            assertNoKey(assertThrows(NodeException.class, () -> c.getBlock(1)).getMessage());
            assertNoKey(assertThrows(NodeException.class, () -> c.getBlock(1)).getMessage());
        }
    }

    @Test
    void keyIsHiddenWhenItSitsWhereTheMessageIsCutOff() {
        String block = KEY_PATH + "/walletsolidity/getblockbynum";
        // 让 Key 正好跨过 300 字的截断处（Key 从第 286 个字开始，截断后还剩 14 个字）：
        // 先截断再隐藏的话，留下的半截 Key 匹配不上，会原样漏出去
        String padding = "x".repeat(263);
        reply(block, Reply.error(400, padding + " " + block));
        try (var c = keyInPathClient(1)) {
            assertNoKey(assertThrows(NodeException.class, () -> c.getBlock(1)).getMessage());
        }
    }

    @Test
    void headerApiKeyEchoedByTheServerIsHidden() {
        String headerKey = "a1b2c3d4-e5f6-4a7b-8c9d-0e1f2a3b4c5d";
        reply("/walletsolidity/getblockbynum", Reply.error(400, "{\"error\":\"invalid key " + headerKey + "\"}"));
        try (var c = client(headerKey, 1)) {
            NodeException e = assertThrows(NodeException.class, () -> c.getBlock(1));
            assertFalse(e.getMessage().contains(headerKey), e.getMessage());
        }
    }

    @Test
    void nodeUrlEndingWithAQuestionMarkDoesNotGarbleErrors() {
        // 地址末尾多打了一个「?」：查询串是空的。空串不能算秘密，否则 replace("", "***") 会在每个字之间插 ***，
        // 报错变得没法读（Key 本身已经先被换掉，不会泄露）
        String url = baseUrl + KEY_PATH + "?";
        try (var c = new HttpTronNodeClient(new HttpTronNodeClient.Settings(url, url, null, "TRON-PRO-API-KEY",
                Duration.ofSeconds(2), Duration.ofSeconds(5), 1, 1000, Duration.ofMillis(200)))) {
            NodeException e = assertThrows(NodeException.class, () -> c.getBlock(1));
            assertTrue(e.getMessage().contains("HTTP 404 no such path"), "报错要能读：" + e.getMessage());
        }
    }
}
