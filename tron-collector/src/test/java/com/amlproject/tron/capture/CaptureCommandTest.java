package com.amlproject.tron.capture;

import com.amlproject.tron.node.HttpTronNodeClient;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.PrintStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** 用本机假节点 + 假 Tronscan 测试 capture：挑样例、写文件、取对照数据。 */
class CaptureCommandTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private HttpServer server;
    private String baseUrl;

    @TempDir
    Path dir;

    @BeforeEach
    void start() throws IOException {
        Map<String, String> routes = Map.of(
                "/walletsolidity/getblockbynum", fixture("block-two-txs.json"),
                "/walletsolidity/gettransactioninfobyblocknum", fixture("txinfos-two.json"),
                "/api/transaction-info", "{\"hash\":\"from-fake-tronscan\"}");
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", ex -> {
            ex.getRequestBody().readAllBytes();
            String body = routes.getOrDefault(ex.getRequestURI().getPath(), "{}");
            byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
            ex.sendResponseHeaders(200, bytes.length);
            try (OutputStream os = ex.getResponseBody()) {
                os.write(bytes);
            }
        });
        server.start();
        baseUrl = "http://127.0.0.1:" + server.getAddress().getPort();
    }

    @AfterEach
    void stop() {
        server.stop(0);
    }

    private static String fixture(String name) throws IOException {
        try (InputStream in = CaptureCommandTest.class.getResourceAsStream("/fixtures/" + name)) {
            return new String(in.readAllBytes(), StandardCharsets.UTF_8);
        }
    }

    @Test
    void picksOneTransactionPerKindAndWritesFixturesWithTronscanResults() throws Exception {
        ByteArrayOutputStream buf = new ByteArrayOutputStream();
        try (var node = new HttpTronNodeClient(new HttpTronNodeClient.Settings(baseUrl, baseUrl, null,
                "TRON-PRO-API-KEY", Duration.ofSeconds(2), Duration.ofSeconds(5), 1, 1000, Duration.ZERO));
             var tronscan = new TronscanClient(baseUrl, null)) {
            boolean ok = new CaptureCommand(node, tronscan, new PrintStream(buf, true, StandardCharsets.UTF_8), dir)
                    .run(78124999L, 1, false);
            assertTrue(ok, buf.toString(StandardCharsets.UTF_8));
        }
        String out = buf.toString(StandardCharsets.UTF_8);
        assertTrue(out.contains("TRX 转账"), out);
        assertTrue(out.contains("失败交易"), out);

        JsonNode manifest = MAPPER.readTree(dir.resolve("manifest-78124999.json").toFile());
        assertEquals(2, manifest.size());
        assertEquals("TRX 转账", manifest.get(0).path("labels").get(0).asText());
        assertEquals("失败交易", manifest.get(1).path("labels").get(0).asText());

        JsonNode block = MAPPER.readTree(dir.resolve("block-78124999.json").toFile());
        assertEquals(2, block.path("transactions").size());
        assertEquals(78124999L, block.path("block_header").path("raw_data").path("number").asLong());
        assertEquals(2, MAPPER.readTree(dir.resolve("txinfos-78124999.json").toFile()).size());

        JsonNode tronscan = MAPPER.readTree(dir.resolve("tronscan-78124999.json").toFile());
        String firstTx = manifest.get(0).path("tx").asText();
        assertEquals("from-fake-tronscan", tronscan.path(firstTx).path("hash").asText());
        assertTrue(Files.exists(dir.resolve("block-78124999.json")));
    }

    @Test
    void secondRunOnlyLooksForKindsThatStillHaveNoSample() throws Exception {
        String first = capture(false);
        assertTrue(first.contains("TRX 转账"), first);

        String second = capture(false);
        assertTrue(second.contains("已有样例（"), second);
        String wanted = wantedLine(second);
        assertFalse(wanted.contains("TRX 转账"), wanted);
        assertFalse(wanted.contains("失败交易"), wanted);
        assertTrue(wanted.contains("USDT 转账=1"), wanted);

        String forced = capture(true);
        assertFalse(forced.contains("已有样例（"), forced);
        assertTrue(forced.contains("挑了 2 笔"), forced);
    }

    @Test
    void perKindAsksForMoreSamplesOfKindsThatAlreadyHaveSome() throws Exception {
        capture(false);
        String wanted = wantedLine(capture(false, 3));
        assertTrue(wanted.contains("TRX 转账=2"), "已有 1 笔，要 3 笔，还差 2 笔: " + wanted);
        assertTrue(wanted.contains("USDT 转账=3"), wanted);
    }

    private static String wantedLine(String out) {
        return out.lines().filter(l -> l.startsWith("这次要找")).findFirst().orElseThrow(() -> new AssertionError(out));
    }

    private String capture(boolean all) throws Exception {
        return capture(all, 1);
    }

    private String capture(boolean all, int perKind) throws Exception {
        ByteArrayOutputStream buf = new ByteArrayOutputStream();
        try (var node = new HttpTronNodeClient(new HttpTronNodeClient.Settings(baseUrl, baseUrl, null,
                "TRON-PRO-API-KEY", Duration.ofSeconds(2), Duration.ofSeconds(5), 1, 1000, Duration.ZERO));
             var tronscan = new TronscanClient(baseUrl, null)) {
            new CaptureCommand(node, tronscan, new PrintStream(buf, true, StandardCharsets.UTF_8), dir)
                    .run(78124999L, 1, all, perKind);
        }
        return buf.toString(StandardCharsets.UTF_8);
    }
}
