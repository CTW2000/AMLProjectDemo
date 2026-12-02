package com.amlproject.tron.node;

import com.amlproject.tron.node.model.Block;
import com.amlproject.tron.node.model.TransactionInfo;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.net.ProxySelector;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.atomic.AtomicLong;

/**
 * 通过 java-tron 官方 HTTP 接口取数据。TronGrid 等服务商和自建节点都提供这套接口，
 * 所以从服务商切到自建节点只需改配置里的地址。
 *
 * <p>用到的接口（都是 POST + JSON）：
 * <ul>
 *   <li>/walletsolidity/getnowblock：最新固化块</li>
 *   <li>/walletsolidity/getblockbynum：按块号取一个块</li>
 *   <li>/walletsolidity/getblockbylimitnext：取一段块，最多 100 个</li>
 *   <li>/walletsolidity/gettransactioninfobyblocknum：一个块里全部交易的回执</li>
 *   <li>/wallet/getnowblock：最新块（未固化），仅用于监控</li>
 * </ul>
 * /walletsolidity/ 开头的接口只返回固化数据，这是「只入库固化块」原则在取数这一步的保证。
 *
 * <p>可靠性处理：限速（不超过服务商 QPS）、超时、遇到限流/网络错误/服务端错误时按指数退避重试。
 */
public final class HttpTronNodeClient implements TronNodeClient {

    private static final Logger log = LoggerFactory.getLogger(HttpTronNodeClient.class);
    private static final Duration BASE_BACKOFF = Duration.ofSeconds(1);
    private static final Duration MAX_BACKOFF = Duration.ofSeconds(30);

    /** HTTP 客户端的设置项。 */
    public record Settings(
            String fullNodeUrl,
            String solidityNodeUrl,
            String apiKey,
            String apiKeyHeader,
            Duration connectTimeout,
            Duration requestTimeout,
            int maxAttempts,
            double maxRequestsPerSecond) {

        public Settings {
            fullNodeUrl = stripTrailingSlash(require(fullNodeUrl, "full-node-url"));
            solidityNodeUrl = stripTrailingSlash(require(solidityNodeUrl, "solidity-node-url"));
            if (maxAttempts < 1) {
                throw new IllegalArgumentException("max-attempts 至少为 1");
            }
        }

        private static String require(String v, String name) {
            if (v == null || v.isBlank()) {
                throw new IllegalArgumentException("缺少节点地址配置: " + name);
            }
            return v.trim();
        }

        private static String stripTrailingSlash(String url) {
            return url.endsWith("/") ? url.substring(0, url.length() - 1) : url;
        }

        /** 打印用：故意不包含 API Key。 */
        @Override
        public String toString() {
            return "Settings[fullNodeUrl=" + fullNodeUrl + ", solidityNodeUrl=" + solidityNodeUrl
                    + ", apiKey=" + (apiKey == null ? "未配置" : "已配置") + "]";
        }
    }

    private final Settings settings;
    private final HttpClient http;
    private final ObjectMapper mapper = new ObjectMapper();
    private final RateLimiter rateLimiter;
    private final AtomicLong requestCount = new AtomicLong();

    public HttpTronNodeClient(Settings settings) {
        this.settings = settings;
        this.rateLimiter = new RateLimiter(settings.maxRequestsPerSecond());
        this.http = HttpClient.newBuilder()
                .connectTimeout(settings.connectTimeout())
                // 遵守 JVM 的代理设置（-Dhttps.proxyHost=… 或 -Djava.net.useSystemProxies=true），
                // 不设置时直连。JDK HttpClient 默认是不走任何代理的，所以要显式指定。
                .proxy(ProxySelector.getDefault())
                .build();
    }

    @Override
    public long latestSolidifiedBlockNumber() {
        JsonNode node = post(settings.solidityNodeUrl(), "/walletsolidity/getnowblock", "{}");
        return HttpJsonParser.parseBlock(node)
                .orElseThrow(() -> new NodeException("getnowblock 没有返回区块: " + snippet(node.toString())))
                .number();
    }

    @Override
    public long latestBlockNumber() {
        JsonNode node = post(settings.fullNodeUrl(), "/wallet/getnowblock", "{}");
        return HttpJsonParser.parseBlock(node)
                .orElseThrow(() -> new NodeException("getnowblock 没有返回区块: " + snippet(node.toString())))
                .number();
    }

    @Override
    public Optional<Block> getBlock(long number) {
        requireNonNegative(number);
        JsonNode node = post(settings.solidityNodeUrl(), "/walletsolidity/getblockbynum",
                "{\"num\":" + number + "}");
        Optional<Block> block = HttpJsonParser.parseBlock(node);
        block.ifPresent(b -> {
            if (b.number() != number) {
                throw new NodeException("请求块 " + number + "，节点却返回了块 " + b.number());
            }
        });
        return block;
    }

    @Override
    public List<Block> getBlocks(long startInclusive, long endExclusive) {
        requireNonNegative(startInclusive);
        if (endExclusive <= startInclusive || endExclusive - startInclusive > MAX_BLOCK_RANGE) {
            throw new IllegalArgumentException("块区间必须满足 0 < end - start <= " + MAX_BLOCK_RANGE
                    + "，实际是 [" + startInclusive + ", " + endExclusive + ")");
        }
        JsonNode node = post(settings.solidityNodeUrl(), "/walletsolidity/getblockbylimitnext",
                "{\"startNum\":" + startInclusive + ",\"endNum\":" + endExclusive + "}");
        List<Block> blocks = HttpJsonParser.parseBlockList(node);
        for (Block b : blocks) {
            if (b.number() < startInclusive || b.number() >= endExclusive) {
                throw new NodeException("请求块区间 [" + startInclusive + ", " + endExclusive
                        + ")，节点返回了区间外的块 " + b.number());
            }
        }
        return blocks.stream().sorted(java.util.Comparator.comparingLong(Block::number)).toList();
    }

    @Override
    public List<TransactionInfo> getTransactionInfos(long blockNumber) {
        requireNonNegative(blockNumber);
        JsonNode node = post(settings.solidityNodeUrl(), "/walletsolidity/gettransactioninfobyblocknum",
                "{\"num\":" + blockNumber + "}");
        List<TransactionInfo> infos = HttpJsonParser.parseTransactionInfos(node);
        for (TransactionInfo info : infos) {
            if (info.blockNumber() != blockNumber) {
                throw new NodeException("请求块 " + blockNumber + " 的回执，节点返回了块 "
                        + info.blockNumber() + " 的回执（交易 " + info.txId() + "）");
            }
        }
        return infos;
    }

    @Override
    public long requestCount() {
        return requestCount.get();
    }

    @Override
    public String describe() {
        return "HTTP " + settings.solidityNodeUrl()
                + (settings.fullNodeUrl().equals(settings.solidityNodeUrl()) ? "" : "（链头: " + settings.fullNodeUrl() + "）")
                + "，API Key " + (settings.apiKey() == null ? "未配置" : "已配置");
    }

    @Override
    public void close() {
        http.close();
    }

    /**
     * 发一个 POST 请求并解析 JSON；失败时按指数退避重试，重试用尽抛 {@link NodeException}。
     */
    JsonNode post(String baseUrl, String path, String jsonBody) {
        URI uri = URI.create(baseUrl + path);
        HttpRequest.Builder builder = HttpRequest.newBuilder(uri)
                .timeout(settings.requestTimeout())
                .header("Content-Type", "application/json")
                .header("Accept", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(jsonBody, StandardCharsets.UTF_8));
        if (settings.apiKey() != null) {
            builder.header(settings.apiKeyHeader(), settings.apiKey());
        }
        HttpRequest request = builder.build();

        String lastError = null;
        for (int attempt = 1; attempt <= settings.maxAttempts(); attempt++) {
            Duration retryAfter = null;
            try {
                rateLimiter.acquire();
                requestCount.incrementAndGet();
                HttpResponse<byte[]> resp = http.send(request, HttpResponse.BodyHandlers.ofByteArray());
                int code = resp.statusCode();
                String bodyText = new String(resp.body(), StandardCharsets.UTF_8);
                if (code == 200) {
                    JsonNode node;
                    try {
                        node = mapper.readTree(resp.body());
                    } catch (IOException e) {
                        // 200 但不是合法 JSON：多半是响应被截断，值得重试
                        throw new IOException("响应不是合法 JSON: " + snippet(bodyText), e);
                    }
                    if (node == null) {
                        throw new IOException("响应为空");
                    }
                    if (node.isObject() && node.has("Error")) {
                        // java-tron 对参数错误会返回 200 + {"Error": "..."}，重试没有意义
                        throw new NodeException(path + " 返回错误: " + snippet(node.path("Error").asText()));
                    }
                    return node;
                }
                lastError = "HTTP " + code + " " + snippet(bodyText);
                if (!isRetryable(code)) {
                    throw new NodeException(path + " 请求失败: " + lastError + hintFor(code));
                }
                retryAfter = parseRetryAfter(resp);
            } catch (IOException e) {
                lastError = describe(e);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new NodeException("等待节点响应时被中断", e);
            }

            if (attempt < settings.maxAttempts()) {
                Duration delay = retryAfter != null ? retryAfter : backoff(attempt);
                log.warn("{} 第 {}/{} 次失败（{}），{} 毫秒后重试", path, attempt, settings.maxAttempts(),
                        lastError, delay.toMillis());
                sleep(delay);
            }
        }
        throw new NodeException(path + " 重试 " + settings.maxAttempts() + " 次仍失败，最后一次: " + lastError
                + (lastError != null && lastError.startsWith("HTTP 403") ? hintFor(403) : ""));
    }

    /** 429=请求太频繁；403=TronGrid 限流后的临时封禁（也可能是 Key 无效）；5xx=服务端临时故障。 */
    static boolean isRetryable(int code) {
        return code == 429 || code == 403 || code == 500 || code == 502 || code == 503 || code == 504;
    }

    private static String hintFor(int code) {
        return switch (code) {
            case 401, 403 -> "（提示：403 可能是触发限流被临时封禁，也可能是 API Key 无效或没带上，请检查 config/local.properties）";
            case 404 -> "（提示：接口路径不存在，检查节点地址是否正确、服务商是否支持这个接口）";
            default -> "";
        };
    }

    /** 第 n 次失败后的等待时间：1s、2s、4s……最长 30s，再加最多 20% 的随机抖动，避免多个进程同时重试。 */
    static Duration backoff(int attempt) {
        long base = BASE_BACKOFF.toMillis() << Math.min(attempt - 1, 10);
        long capped = Math.min(base, MAX_BACKOFF.toMillis());
        long jitter = (long) (capped * 0.2 * ThreadLocalRandom.current().nextDouble());
        return Duration.ofMillis(capped + jitter);
    }

    private static Duration parseRetryAfter(HttpResponse<?> resp) {
        return resp.headers().firstValue("Retry-After").map(v -> {
            try {
                long seconds = Long.parseLong(v.trim());
                return Duration.ofSeconds(Math.max(0, Math.min(seconds, MAX_BACKOFF.toSeconds())));
            } catch (NumberFormatException e) {
                return null;
            }
        }).orElse(null);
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

    /**
     * 把异常链拼成一句话。JDK 的网络异常经常 getMessage() 为 null（例如 ConnectException），
     * 真正的原因（域名解析失败、连接被拒、代理拒绝）藏在 cause 里。
     */
    static String describe(Throwable e) {
        StringBuilder sb = new StringBuilder();
        Throwable t = e;
        for (int depth = 0; t != null && depth < 5; depth++, t = t.getCause()) {
            if (depth > 0) {
                sb.append(" ← ");
            }
            sb.append(t.getClass().getSimpleName());
            if (t.getMessage() != null) {
                sb.append(": ").append(snippet(t.getMessage()));
            }
        }
        return sb.toString();
    }

    static String snippet(String s) {
        if (s == null) {
            return "";
        }
        String oneLine = s.replaceAll("\\s+", " ").trim();
        return oneLine.length() <= 300 ? oneLine : oneLine.substring(0, 300) + "…";
    }
}
