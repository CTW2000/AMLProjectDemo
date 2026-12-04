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
import java.net.http.HttpTimeoutException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Predicate;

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
 * <p>有的服务商只提供 /wallet/* 接口（ZAN 的文档只列了 /wallet/*，实测 /walletsolidity/* 也能用）。这时用 {@link Finality#CONFIRMATIONS} 模式：
 * 同名接口改走 /wallet/，并且只认比链头落后至少 N 个块（默认 20）的块，更新的块一律当作「还没到」。
 * 这样上层代码看到的行为和固化模式一样。
 *
 * <p>可靠性处理：
 * <ul>
 *   <li>限速：不超过配置的每秒请求数</li>
 *   <li>被限流（429/403）：所有线程一起冷却（默认 30 秒，服务端给了 Retry-After 就按它的）。
 *       403 只再试一次：冷却过后还是 403，就不是限流，而是 Key 失效或额度用完，直接报错</li>
 *   <li>网络错误、服务端 5xx：按 1、2、4……秒指数退避重试</li>
 *   <li>HTTP 200 但内容不对（{"Error": …}，或不是这个接口该有的形状）：和 5xx 一样重试，用尽再报错</li>
 *   <li>数据不完整（批量取块少了块）：抛 {@link IncompleteDataException}，由调用方稍后重试</li>
 * </ul>
 */
public final class HttpTronNodeClient implements TronNodeClient {

    private static final Logger log = LoggerFactory.getLogger(HttpTronNodeClient.class);
    private static final Duration BASE_BACKOFF = Duration.ofSeconds(1);
    private static final Duration MAX_BACKOFF = Duration.ofSeconds(30);

    /** TRON 一个块要再被后面约 19 个块确认才固化，确认数模式不允许设得比这更少。 */
    public static final int MIN_CONFIRMATIONS = 19;

    /** 怎么判断一个块已经「定下来、不会再变」。 */
    public enum Finality {
        /** 用 /walletsolidity/*：由节点保证只返回已固化的块。自建节点、TronGrid、Chainstack 都支持。 */
        SOLIDITY,
        /** 用 /wallet/*，只认比链头落后至少 confirmations 个块的块。给只提供 /wallet/* 的服务商（如 ZAN）用。 */
        CONFIRMATIONS;

        /** 解析配置值 solidity / confirmations。 */
        public static Finality parse(String value) {
            String v = value == null ? "" : value.trim().toLowerCase(java.util.Locale.ROOT);
            return switch (v) {
                case "solidity" -> SOLIDITY;
                case "confirmations" -> CONFIRMATIONS;
                default -> throw new IllegalArgumentException(
                        "node.http.finality 只能是 solidity 或 confirmations，实际是: " + value);
            };
        }
    }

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
            Duration rateLimitCooldown,
            Finality finality,
            int confirmations) {

        public Settings {
            fullNodeUrl = normalizeUrl(fullNodeUrl, "full-node-url");
            solidityNodeUrl = normalizeUrl(solidityNodeUrl, "solidity-node-url");
            if (maxAttempts < 1) {
                throw new IllegalArgumentException("max-attempts 至少为 1");
            }
            if (rateLimitCooldown == null || rateLimitCooldown.isNegative()) {
                throw new IllegalArgumentException("rate-limit-cooldown 不能为负数");
            }
            if (finality == null) {
                throw new IllegalArgumentException("缺少 finality 配置");
            }
            if (confirmations < MIN_CONFIRMATIONS) {
                throw new IllegalArgumentException("confirmations 不能少于 " + MIN_CONFIRMATIONS
                        + "（TRON 固化需要的确认数），实际是 " + confirmations);
            }
        }

        /** 固化模式（默认）。 */
        public Settings(String fullNodeUrl, String solidityNodeUrl, String apiKey, String apiKeyHeader,
                        Duration connectTimeout, Duration requestTimeout, int maxAttempts,
                        double maxRequestsPerSecond, Duration rateLimitCooldown) {
            this(fullNodeUrl, solidityNodeUrl, apiKey, apiKeyHeader, connectTimeout, requestTimeout, maxAttempts,
                    maxRequestsPerSecond, rateLimitCooldown, Finality.SOLIDITY, 20);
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
                    + ", apiKey=" + (apiKey == null ? "未配置" : "已配置") + ", finality=" + finality
                    + (finality == Finality.CONFIRMATIONS ? "(" + confirmations + ")" : "") + "]";
        }
    }

    private final Settings settings;
    private final HttpClient http;
    private final ObjectMapper mapper = new ObjectMapper();
    private final RateLimiter rateLimiter;
    private final AtomicLong requestCount = new AtomicLong();
    /** 取块和回执用的地址和接口前缀：固化模式是 solidity 地址 + /walletsolidity，确认数模式是全节点地址 + /wallet。 */
    private final String dataUrl;
    private final String dataPrefix;
    /** 确认数模式下，目前已知的最高「已最终」块号；-1 表示还没查过。 */
    private final AtomicLong knownFinalBlock = new AtomicLong(-1);
    private final HistoryCoverage coverage;
    /** 节点地址里、请求头里的秘密（Key），服务商的报错文字进异常信息和日志之前要先抹掉。见 {@link #safe}。 */
    private final List<String> secrets;

    public HttpTronNodeClient(Settings settings) {
        this(settings, HistoryCoverage.FULL);
    }

    /** @param coverage 这个数据源的历史从哪个块开始完整（配置 node.history.*） */
    public HttpTronNodeClient(Settings settings, HistoryCoverage coverage) {
        this.settings = settings;
        this.coverage = coverage;
        this.secrets = secretsIn(settings);
        boolean bySolidity = settings.finality() == Finality.SOLIDITY;
        this.dataUrl = bySolidity ? settings.solidityNodeUrl() : settings.fullNodeUrl();
        this.dataPrefix = bySolidity ? "/walletsolidity" : "/wallet";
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
        if (settings.finality() == Finality.CONFIRMATIONS) {
            long finalBlock = Math.max(0, latestBlockNumber() - settings.confirmations());
            // 服务商背后是多台节点，链头高度会略有差异；已经确认过的高度不会因为碰到一台落后的节点而倒退
            return knownFinalBlock.accumulateAndGet(finalBlock, Math::max);
        }
        return latestSolidifiedBlock().number();
    }

    /** 固化模式下 getnowblock 返回的就是整个最新固化块（含交易），一次请求拿到块号和块。 */
    @Override
    public Block latestSolidifiedBlock() {
        if (settings.finality() == Finality.CONFIRMATIONS) {
            return TronNodeClient.super.latestSolidifiedBlock();
        }
        JsonNode node = post(settings.solidityNodeUrl(), "/walletsolidity/getnowblock", "{}",
                HttpJsonParser::isBlockOrEmpty);
        // {} 多半是服务商背后某台节点还没同步好：和确认数模式一样当「稍后再取」，sync 每 3 秒调一次，不能因为它停下
        return HttpJsonParser.parseBlock(node)
                .orElseThrow(() -> new IncompleteDataException("getnowblock 没有返回区块（服务商后端节点可能还没同步好），稍后再取"));
    }

    /**
     * 确认数模式下，块 n 是否已经足够「老」、可以当作最终数据。固化模式下总是 true（由 /walletsolidity 接口保证）。
     * 先用缓存的高度判断，不够再去问一次链头，避免每取一个块都多发一次请求。
     */
    private boolean isFinal(long n) {
        if (settings.finality() == Finality.SOLIDITY) {
            return true;
        }
        return n <= knownFinalBlock.get() || n <= latestSolidifiedBlockNumber();
    }

    private String notFinalMessage(long n) {
        return "块 " + n + " 还没有达到 " + settings.confirmations() + " 个确认（目前已最终的块到 "
                + knownFinalBlock.get() + "），稍后再取";
    }

    @Override
    public long latestBlockNumber() {
        JsonNode node = post(settings.fullNodeUrl(), "/wallet/getnowblock", "{}", HttpJsonParser::isBlockOrEmpty);
        return HttpJsonParser.parseBlock(node)
                .orElseThrow(() -> new NodeException("getnowblock 没有返回区块: " + safe(node.toString())))
                .number();
    }

    @Override
    public Optional<Block> getBlock(long number) {
        requireNonNegative(number);
        if (!isFinal(number)) {
            // 和 /walletsolidity 对未固化块的表现一致：当作「节点上还没有」
            return Optional.empty();
        }
        JsonNode node = post(dataUrl, dataPrefix + "/getblockbynum",
                "{\"num\":" + number + "}", HttpJsonParser::isBlockOrEmpty);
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
        if (!isFinal(endExclusive - 1)) {
            throw new IncompleteDataException(notFinalMessage(endExclusive - 1));
        }
        JsonNode node = post(dataUrl, dataPrefix + "/getblockbylimitnext",
                "{\"startNum\":" + startInclusive + ",\"endNum\":" + endExclusive + "}",
                HttpJsonParser::isBlockListOrEmpty);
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
        if (!isFinal(blockNumber)) {
            throw new IncompleteDataException(notFinalMessage(blockNumber));
        }
        JsonNode node = post(dataUrl, dataPrefix + "/gettransactioninfobyblocknum",
                "{\"num\":" + blockNumber + "}", HttpJsonParser::isTransactionInfoListOrEmpty);
        List<TransactionInfo> infos = HttpJsonParser.parseTransactionInfos(node);
        for (TransactionInfo info : infos) {
            if (info.blockNumber() != blockNumber) {
                throw new NodeException("请求块 " + blockNumber + " 的回执，节点返回了块 "
                        + info.blockNumber() + " 的回执（交易 " + info.txId() + "）");
            }
        }
        return infos;
    }

    /** 节点原样返回的块和回执 JSON，加上解析、核对后的结果。capture 命令用它抓测试样例。 */
    public record RawBlock(JsonNode blockJson, JsonNode transactionInfosJson, BlockWithReceipts parsed) {
    }

    /**
     * 取一个块和它的回执，同时保留原始 JSON。和 {@link #getBlockWithReceipts} 一样会核对回执和交易一一对应。
     */
    public RawBlock fetchRaw(long number) {
        requireNonNegative(number);
        if (!isFinal(number)) {
            throw new IncompleteDataException(notFinalMessage(number));
        }
        JsonNode blockJson = post(dataUrl, dataPrefix + "/getblockbynum", "{\"num\":" + number + "}",
                HttpJsonParser::isBlockOrEmpty);
        Block block = HttpJsonParser.parseBlock(blockJson)
                .orElseThrow(() -> new IncompleteDataException("节点上还没有块 " + number));
        if (block.number() != number) {
            throw new NodeException("请求块 " + number + "，节点却返回了块 " + block.number());
        }
        JsonNode infosJson = post(dataUrl, dataPrefix + "/gettransactioninfobyblocknum", "{\"num\":" + number + "}",
                HttpJsonParser::isTransactionInfoListOrEmpty);
        return new RawBlock(blockJson, infosJson,
                BlockWithReceipts.of(block, HttpJsonParser.parseTransactionInfos(infosJson), coverage));
    }

    /** 节点原样返回的块和回执 JSON，没解析。 */
    public record RawJson(JsonNode blockJson, JsonNode transactionInfosJson) {
    }

    /**
     * 只取块和回执的原始 JSON，不解析、不核对。compare-sources 用它先比原文：解析失败也不能挡住原文的比对。
     */
    public RawJson fetchRawJson(long number) {
        requireNonNegative(number);
        JsonNode blockJson = post(dataUrl, dataPrefix + "/getblockbynum", "{\"num\":" + number + "}",
                HttpJsonParser::isBlockOrEmpty);
        JsonNode infosJson = post(dataUrl, dataPrefix + "/gettransactioninfobyblocknum", "{\"num\":" + number + "}",
                HttpJsonParser::isTransactionInfoListOrEmpty);
        return new RawJson(blockJson, infosJson);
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
        String finality = settings.finality() == Finality.SOLIDITY
                ? "最终性：节点固化（/walletsolidity 接口）"
                : "最终性：落后链头 " + settings.confirmations() + " 个块（/wallet 接口）";
        return "HTTP " + redact(dataUrl)
                + (dataUrl.equals(settings.fullNodeUrl()) ? "" : "（链头: " + redact(settings.fullNodeUrl()) + "）")
                + "，" + finality
                + "，" + keyStatus()
                + (coverage.isFull() ? "" : "，历史：" + coverage.describe());
    }

    /** Key 的状态。有的服务商（TronGrid）把 Key 放在请求头，有的（ZAN、Chainstack）放在地址里。 */
    private String keyStatus() {
        if (settings.apiKey() != null) {
            return "API Key 已配置（请求头）";
        }
        return redact(dataUrl).endsWith("/***") ? "Key 在地址里（已隐藏）" : "API Key 未配置";
    }

    @Override
    public void close() {
        http.close();
    }

    /**
     * 发一个 POST 请求并解析 JSON；失败时重试，重试用尽抛 {@link NodeException}。
     *
     * @param expected 这个接口正常返回的形状（见 {@link HttpJsonParser} 里的 is… 方法）。HTTP 200 但形状不对时
     *                 按故障重试，不交给解析：否则看不懂的报错对象会被当成「节点上还没有这个块」
     */
    JsonNode post(String baseUrl, String path, String jsonBody, Predicate<JsonNode> expected) {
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
        boolean forbiddenBefore = false;
        for (int attempt = 1; attempt <= settings.maxAttempts(); attempt++) {
            Duration retryAfter = null;
            boolean rateLimited = false;
            try {
                rateLimiter.acquire();
                requestCount.incrementAndGet();
                HttpResponse<byte[]> resp = sendWithin(request, settings.requestTimeout());
                int code = resp.statusCode();
                String bodyText = new String(resp.body(), StandardCharsets.UTF_8);
                if (code == 200) {
                    JsonNode node;
                    try {
                        node = mapper.readTree(resp.body());
                    } catch (IOException e) {
                        // 200 但不是合法 JSON：多半是响应被截断，值得重试
                        throw new IOException("响应不是合法 JSON: " + safe(bodyText), e);
                    }
                    if (node == null || node.isMissingNode()) {
                        throw new IOException("响应为空");
                    }
                    if (node.isObject() && node.has("Error")) {
                        // java-tron 参数错了回 200 + {"Error": …}，节点内部出异常（实测空指针）也这样回。分不清是哪种，
                        // 就按普通故障重试：参数错误多等几秒，偶发的内部异常却不会让回填停下
                        throw new IOException("节点返回错误: " + safe(node.path("Error").asText()));
                    }
                    if (!expected.test(node)) {
                        // 200 但不是这个接口该有的形状（如 {"code":"SERVER_BUSY"}、服务商自己的报错对象）。
                        // 只说形状、不带内容：内容来自服务商，可能回显了带 Key 的请求地址
                        throw new IOException("返回了意外的格式: " + HttpJsonParser.shapeOf(node));
                    }
                    return node;
                }
                lastError = "HTTP " + code + " " + safe(bodyText);
                if (!isRetryable(code)) {
                    throw new NodeException(path + " 请求失败: " + lastError + hintFor(code));
                }
                if (code == 403) {
                    if (forbiddenBefore) {
                        // 第一次 403 已经冷却过（TronGrid 超频封 30 秒，默认冷却也是 30 秒），再 403 就不是限流了
                        throw new NodeException(path + " 冷却后第二次 403，不像是限流: " + lastError + hintFor(403));
                    }
                    forbiddenBefore = true;
                }
                rateLimited = code == 429 || code == 403;
                retryAfter = parseRetryAfter(resp);
            } catch (IOException e) {
                lastError = safe(describe(e));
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
     * 发请求并读完响应内容，整个过程最多 limit。
     *
     * <p>为什么不直接用 {@code http.send}：{@link HttpRequest.Builder#timeout} 只管到收到响应头为止，读响应内容不在里面。
     * Mac 上实测（2026-12-03）：服务商发了一半内容后停住，sync 整个卡了 4 分半，直到对方断开。
     * 这里给整次请求一个总时限，超时就取消这次请求、按网络错误重试。
     *
     * <p>代价：响应很大、网又慢时也会超时（一批 100 块约 50 MB）。sync 每批默认 20 块（约 10 MB），
     * 网慢时调大 node.http.request-timeout-ms 或调小批大小。
     */
    private HttpResponse<byte[]> sendWithin(HttpRequest request, Duration limit) throws IOException, InterruptedException {
        CompletableFuture<HttpResponse<byte[]>> f = http.sendAsync(request, HttpResponse.BodyHandlers.ofByteArray());
        try {
            return f.get(limit.toMillis(), TimeUnit.MILLISECONDS);
        } catch (TimeoutException e) {
            f.cancel(true);
            throw new HttpTimeoutException("整次请求（含读完响应内容）超过 " + limit.toMillis() + " 毫秒");
        } catch (InterruptedException e) {
            f.cancel(true);
            throw e;
        } catch (ExecutionException e) {
            Throwable cause = e.getCause();
            if (cause instanceof IOException io) {
                throw io;
            }
            if (cause instanceof RuntimeException re) {
                throw re;
            }
            if (cause instanceof Error err) {
                throw err;
            }
            throw new IOException(cause);
        }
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
            case 401 -> "（提示：401 表示服务商不认这个 Key。Key 在地址里的服务商（如 ZAN），检查地址是否完整、"
                    + "有没有把前缀粘贴两遍、末尾有没有多余的 /jsonrpc；请检查 config/local.properties）";
            case 403 -> "（提示：403 可能是触发限流被临时封禁，也可能是 API Key 无效、没带上或额度用完，"
                    + "请检查 config/local.properties 和服务商控制台的额度）";
            case 404 -> "（提示：接口路径不存在，检查节点地址是否正确、服务商是否支持这个接口。"
                    + "如果服务商只提供 /wallet/* 接口（如 ZAN），在 config/local.properties 里加一行 "
                    + "node.http.finality=confirmations）";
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
     * 服务商响应里的文字（报错内容、响应体、网络异常信息）要拼进异常信息或日志时，一律经过这里：
     * 先把 {@link #secrets} 换成 {@code ***}，再压成一行、截断。顺序不能反：先截断的话，跨过截断处的 Key
     * 只剩半截，匹配不上，会原样漏出去。
     *
     * <p>为什么需要：有的服务商（实测 ZAN）报错时把收到的请求路径原样放进响应，而 Key 就写在路径里。
     * {@link #redact} 只管我们自己打印的地址，管不到服务商回显的。
     */
    private String safe(String serverText) {
        String t = serverText == null ? "" : serverText;
        for (String secret : secrets) {
            t = t.replace(secret, "***");
        }
        return snippet(t);
    }

    /**
     * 哪些字符串算秘密：两个节点地址的路径和参数整段；其中长度至少 16 的单段（Key 一般是 32 位以上，
     * 单独列出来，是为了服务商把路径转义成 {@code \/} 或编码成 {@code %2F} 时也能认出来）；请求头里的 API Key。
     * 长的排在前面，先整段替换，再替换单段。
     */
    static List<String> secretsIn(Settings settings) {
        Set<String> found = new HashSet<>();
        for (String url : List.of(settings.fullNodeUrl(), settings.solidityNodeUrl())) {
            URI u = URI.create(url);
            String path = u.getRawPath() == null ? "" : u.getRawPath();
            if (!path.isEmpty() && !path.equals("/")) {
                found.add(path);
            }
            if (u.getRawQuery() != null) {
                found.add(u.getRawQuery());
            }
            String parts = path + "&" + (u.getRawQuery() == null ? "" : u.getRawQuery());
            for (String part : parts.split("[/&=]")) {
                if (part.length() >= 16) {
                    found.add(part);
                }
            }
        }
        if (settings.apiKey() != null && !settings.apiKey().isBlank()) {
            found.add(settings.apiKey());
        }
        // 地址以「?」结尾时查询串是空串；空串替换会在每个字之间插 ***，报错就没法读了
        found.removeIf(String::isEmpty);
        List<String> sorted = new ArrayList<>(found);
        sorted.sort(Comparator.comparingInt(String::length).reversed());
        return List.copyOf(sorted);
    }

    /**
     * 把异常链拼成一句话（不截断，由 {@link #safe} 统一隐藏 Key 后再截断）。JDK 的网络异常经常 getMessage() 为 null
     * （例如 ConnectException），真正的原因（域名解析失败、连接被拒、代理拒绝）藏在 cause 里。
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
                sb.append(": ").append(t.getMessage());
            }
        }
        return sb.toString();
    }

    private static String snippet(String s) {
        if (s == null) {
            return "";
        }
        String oneLine = s.replaceAll("\\s+", " ").trim();
        return oneLine.length() <= 300 ? oneLine : oneLine.substring(0, 300) + "…";
    }
}
