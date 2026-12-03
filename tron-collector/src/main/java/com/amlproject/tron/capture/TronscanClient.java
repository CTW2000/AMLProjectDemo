package com.amlproject.tron.capture;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.net.ProxySelector;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;

/**
 * 从 Tronscan 的公开 API 取一笔交易的解析结果，作为「独立的第二意见」来核对我们的解析。
 * Tronscan 有自己的一套解析程序，和我们的代码没有任何关系，两边结果一致才说明我们解析对了。
 *
 * <p>只用于抓测试样例，请求很少：每次间隔 1.5 秒，失败最多重试 3 次。
 */
public final class TronscanClient implements AutoCloseable {

    private static final Duration SPACING = Duration.ofMillis(1500);

    private final String baseUrl;
    private final String apiKey;
    private final HttpClient http;
    private final ObjectMapper mapper = new ObjectMapper();
    private long lastRequestNanos;

    /**
     * @param baseUrl 例如 https://apilist.tronscanapi.com
     * @param apiKey  Tronscan 的 API Key，可以为 null（不带 Key 也能少量调用）
     */
    public TronscanClient(String baseUrl, String apiKey) {
        this.baseUrl = baseUrl.endsWith("/") ? baseUrl.substring(0, baseUrl.length() - 1) : baseUrl;
        this.apiKey = apiKey;
        this.http = HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(10))
                .proxy(ProxySelector.getDefault())
                .build();
    }

    /** 取 /api/transaction-info?hash=... 的结果。 */
    public JsonNode transactionInfo(String txHash) throws IOException, InterruptedException {
        URI uri = URI.create(baseUrl + "/api/transaction-info?hash="
                + URLEncoder.encode(txHash, StandardCharsets.UTF_8));
        IOException last = null;
        for (int attempt = 1; attempt <= 3; attempt++) {
            pace();
            HttpRequest.Builder b = HttpRequest.newBuilder(uri).timeout(Duration.ofSeconds(30)).GET()
                    .header("Accept", "application/json");
            if (apiKey != null) {
                b.header("TRON-PRO-API-KEY", apiKey);
            }
            try {
                HttpResponse<byte[]> resp = http.send(b.build(), HttpResponse.BodyHandlers.ofByteArray());
                if (resp.statusCode() == 200) {
                    JsonNode node = mapper.readTree(resp.body());
                    if (node != null && node.isObject() && !node.isEmpty()) {
                        return node;
                    }
                    last = new IOException("Tronscan 返回了空结果");
                } else {
                    last = new IOException("Tronscan 返回 HTTP " + resp.statusCode());
                }
            } catch (IOException e) {
                last = e;
            }
            Thread.sleep(2000L * attempt);
        }
        throw last;
    }

    private void pace() throws InterruptedException {
        long wait = lastRequestNanos + SPACING.toNanos() - System.nanoTime();
        if (wait > 0) {
            Thread.sleep(Duration.ofNanos(wait));
        }
        lastRequestNanos = System.nanoTime();
    }

    @Override
    public void close() {
        http.close();
    }
}
