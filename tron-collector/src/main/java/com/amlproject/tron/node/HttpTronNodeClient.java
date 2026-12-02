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
import java.util.Comparator;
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
 * <p>可靠性处理：
 * <ul>
 *   <li>限速：不超过配置的每秒请求数</li>
 *   <li>被限流（429/403）：所有线程一起冷却（默认 30 秒，服务端给了 Retry-After 就按它的）</li>
 *   <li>网络错误、服务端 5xx：按 1、2、4……秒指数退避重试</li>
 *   <li>数据不完整（批量取块少了块）：抛 {@link IncompleteDataException}，由调用方稍后重试</li>
 * </ul>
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
            double maxRequestsPerSecond,
            Duration rateLimitCooldown) {

        public Settings {
            fullNodeUrl = normalizeUrl(fullNodeUrl, "full-node-url");
            solidityNodeUrl = normalizeUrl(solidityNodeUrl, "solidity-node-url");
            if (maxAttempts < 1) {
                throw new IllegalArgumentException("max-attempts 至少为 1");
            }
            if (rateLimitCooldown == null || rateLimitCooldown.isNegative()) {
                throw new IllegalArgumentException("rate-limit-cooldown 不能为负数");
            }
        }

        private static String normalizeUrl(String v, String name) {
            if (v == null || v.isBlank()) {
                throw new IllegalArgumentException("缺少节点地址配置: " + name);
            }
            String url = v.trim();
            if (url.endsWith("/")) {
                url = url.substring(0, url.length() - 1);
            }
            try {
                URI u = new URI(url);
                if (u.getScheme() == null || u.getHost() == null
                        || !(u.getScheme().equals("http") || u.getScheme().equals("https"))) {
                    throw new IllegalArgumentException("节点地址 " + name + " 必须是 http(s)://主机[:端口] 的形式");
                }
            } catch (java.net.URISyntaxException e) {
                // 不打印原值：有的服务商把 Key 放在 URL 里
                throw new IllegalArgumentException("节点地址 " + name + " 格式不对（为避免泄露 Key，不打印原值）");
            }
            return url;
        }

        /** 打印用：不包含 API Key，地址只保留协议和主机。 */
        @Override
        public String toString() {
            return "Settings[fullNodeUrl=" + redact(fullNodeUrl) + ", solidityNodeUrl=" + redact(solidityNodeUrl)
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
        List<Block> blocks = HttpJsonParser.parseBlockList(node).stream()
                .sorted(Comparator.comparingLong(Block::number))
                .toList();
        // 必须不多不少、一个不重复：排序后块号恰好是 start, start+1, ..., end-1
        String range = "[" + startInclusive + ", " + endExclusive + ")";
        for (int i = 0; i < blocks.size(); i++) {
            long actual = blocks.get(i).number();
            long expected = startInclusive + i;
            if (actual < startInclusive || actual >= endExclusive) {
                throw new NodeException("请求块区间 " + range + "，节点返回了区间外的块 " + actual);
            }
            if (actual < expected) {
                throw new NodeException("请求块区间 " + range + "，节点重复返回了块 " + actual);
            }
            if (actual > expected) {
                throw new IncompleteDataException("请求块区间 " + range + "，节点缺了块 " + expected);
            }
        }
        if (blocks.size() != endExclusive - startInclusive) {
            throw new IncompleteDataException("请求块区间 [" + startInclusive + ", " + endExclusive + ") 共 "
                    + (endExclusive - startInclusive) + " 个块，节点只返回了 " + blocks.size() + " 个");
        }
        return blocks;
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
        return "HTTP " + redact(settings.solidityNodeUrl())
                + (settings.fullNodeUrl().equals(settings.solidityNodeUrl())
                        ? "" : "（链头: " + redact(settings.fullNodeUrl()) + "）")
                + "，API Key " + (settings.apiKey() == null ? "未配置" : "已配置");
    }

    @Override
    public void close() {
        http.close();
    }

    /**
     * 发一个 POST 请求并解析 JSON；失败时重试，重试用尽抛 {@link NodeException}。
     */
    JsonNode post(String baseUrl, String path, String jsonBody) {
        HttpRequest.Builder builder = HttpRequest.newBuilder(URI.create(baseUrl + path))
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
            boolean rateLimited = false;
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
                    if (node == null || node.isMissingNode()) {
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
                rateLimited = code == 429 || code == 403;
                retryAfter = parseRetryAfter(resp);
            } catch (IOException e) {
                lastError = describe(e);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new NodeException("等待节点响应时被中断", e);
            }

            if (attempt < settings.maxAttempts()) {
                if (rateLimited) {
                    // 被限流：让所有线程一起停下来冷却，而不是各自继续往封禁期里撞
                    Duration cooldown = retryAfter != null ? retryAfter : settings.rateLimitCooldown();
                    rateLimiter.pauseFor(cooldown);
                    log.warn("{} 第 {}/{} 次被限流（{}），全部请求暂停 {} 秒后重试{}", path, attempt,
                            settings.maxAttempts(), lastError, cooldown.toSeconds(),
                            lastError.startsWith("HTTP 403") ? hintFor(403) : "");
                } else {
                    Duration delay = retryAfter != null ? retryAfter : backoff(attempt);
                    log.warn("{} 第 {}/{} 次失败（{}），{} 毫秒后重试", path, attempt, settings.maxAttempts(),
                            lastError, delay.toMillis());
                    sleep(delay);
                }
            }
        }
        throw new NodeException(path + " 重试 " + settings.maxAttempts() + " 次仍失败，最后一次: " + lastError
                + (lastError != null && lastError.startsWith("HTTP 403") ? hintFor(403) : ""));
    }

    /**
     * 哪些 HTTP 状态码值得重试：429=请求太频繁；403=TronGrid 限流后的临时封禁（也可能是 Key 无效）；
     * 500/502/503/504=服务端或网关临时故障。其他（400、401、404 等）重试也不会好。
     */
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
                return Duration.ofSeconds(Math.max(0, Math.min(seconds, MAX_BACKOFF.toSeconds() * 4)));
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
     * 打印地址时只保留「协议://主机:端口」。有的服务商（如 GetBlock、QuickNode）把 Key 放在 URL 路径或参数里，
     * 原样打印就会把 Key 写进日志。
     */
    static String redact(String url) {
        try {
            URI u = new URI(url);
            String hostPort = u.getHost() + (u.getPort() >= 0 ? ":" + u.getPort() : "");
            boolean hasMore = (u.getRawPath() != null && !u.getRawPath().isEmpty() && !u.getRawPath().equals("/"))
                    || u.getRawQuery() != null;
            return u.getScheme() + "://" + hostPort + (hasMore ? "/***" : "");
        } catch (java.net.URISyntaxException | RuntimeException e) {
            return "(地址已隐藏)";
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
