package com.amlproject.tron.store;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;

/**
 * 最小的 ClickHouse HTTP 客户端：执行语句、查询、按 JSONEachRow 格式批量写入。
 *
 * <p>为什么不用官方 Java 客户端：官方客户端底层也是这个 HTTP 接口；我们已经有 JDK HttpClient 和 Jackson，
 * 自己写不到 200 行，依赖少、出错时看得懂。代价是压缩、连接池调优、二进制格式这些没有，按块写入的量用不上。
 *
 * <p>每个请求都显式带上我们依赖的设置，不靠服务器默认值（默认值会随版本变：26.8 的 async_insert 默认是 1，
 * 24.8 是 0，实测见阶段 2 文档）：
 * <ul>
 *   <li>{@code wait_end_of_query=1}：等语句完全执行完才回 HTTP 状态码。不加时，结果较大的查询可能先回 200、
 *       中途出错只写在正文里，按状态码判断成败会误判。</li>
 *   <li>{@code async_insert=0}：同步写入，一条 INSERT 返回成功就是已落盘，不和别的写入合并。</li>
 *   <li>{@code input_format_skip_unknown_fields=0}：行里有表没有的字段（字段名拼错）就报错，而不是悄悄丢掉。</li>
 *   <li>{@code input_format_null_as_default=0}：往不允许空的文本列写 null 就报错，而不是悄悄换成空串。
 *       管不了数字列：往数字列写 null，开不开它都会存成 0（26.8 实测）。我们的数字字段都是 Java 基本类型，不会是 null。</li>
 *   <li>不做 INSERT 去重。多副本表（Replicated）默认开着去重，清掉残留后原样重写会被当成「已经写过」悄悄丢掉，
 *       块提交了明细却是空的。两个版本的写法不一样，而且都只认自己那个（实测）：26.x 要 {@code deduplicate_insert=disable}，
 *       只设旧的 insert_deduplicate=0 不管用；25.8 没有 deduplicate_insert，带上它整条 INSERT 报错，要用
 *       {@code insert_deduplicate=0}。所以第一次写入前查一次 system.settings，按服务器认识的那个来。</li>
 * </ul>
 *
 * <p>密码放在请求头 X-ClickHouse-Key，不进地址、不进任何异常信息和日志。
 *
 * <p>SQL 里的表名一律写成「库.表」，不靠连接上的默认库：建库语句执行时库还不存在。
 */
public final class ClickHouseClient implements AutoCloseable {

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final Pattern IDENTIFIER = Pattern.compile("[A-Za-z_][A-Za-z0-9_]*");
    private static final int MAX_ERROR_CHARS = 800;

    /**
     * @param url            如 http://localhost:8123（不能带用户名密码）
     * @param user           用户名
     * @param password       密码，可以为 null
     * @param database       数据库名，只允许字母、数字、下划线
     * @param connectTimeout 建立连接的超时
     * @param requestTimeout 单个请求的超时（删除、汇总可能较慢，要留足）
     */
    public record Settings(String url, String user, String password, String database,
                           Duration connectTimeout, Duration requestTimeout) {
        public Settings {
            URI u = URI.create(url);
            if (u.getScheme() == null || !(u.getScheme().equals("http") || u.getScheme().equals("https"))) {
                throw new IllegalArgumentException("clickhouse.url 要以 http:// 或 https:// 开头");
            }
            if (u.getUserInfo() != null) {
                throw new IllegalArgumentException("clickhouse.url 里不要写用户名和密码，请分别填 clickhouse.user 和 clickhouse.password");
            }
            if (!IDENTIFIER.matcher(database).matches()) {
                throw new IllegalArgumentException("clickhouse.database 只能用字母、数字、下划线: " + database);
            }
            url = url.endsWith("/") ? url.substring(0, url.length() - 1) : url;
        }

        @Override
        public String toString() {
            return "Settings[url=" + url + ", user=" + user + ", password=" + (password == null || password.isEmpty()
                    ? "(空)" : "***") + ", database=" + database + "]";
        }
    }

    private final Settings settings;
    private final HttpClient http;

    public ClickHouseClient(Settings settings) {
        this.settings = settings;
        this.http = HttpClient.newBuilder().connectTimeout(settings.connectTimeout()).build();
    }

    public String database() {
        return settings.database();
    }

    /** 一句话描述连到哪里，打印用（不含密码）。 */
    public String describe() {
        return settings.url() + " 库 " + settings.database() + " 用户 " + settings.user();
    }

    /** 执行不返回数据的语句（建表、删除等）。 */
    public void execute(String sql) {
        send(sql.getBytes(StandardCharsets.UTF_8), Map.of());
    }

    /** 执行轻量删除，等删除在所有副本上完成才返回（之后的写入不会被这次删除误删）。 */
    public void delete(String sql) {
        send(sql.getBytes(StandardCharsets.UTF_8), Map.of("lightweight_deletes_sync", "2"));
    }

    /** 查询，每行一个 JSON 对象。注意 UInt64 等大整数在 JSON 里是字符串，用 asLong() 读。 */
    public List<JsonNode> query(String sql) {
        String body = send((sql + "\nFORMAT JSONEachRow").getBytes(StandardCharsets.UTF_8), Map.of());
        List<JsonNode> rows = new ArrayList<>();
        for (String line : body.split("\n")) {
            if (!line.isBlank()) {
                try {
                    rows.add(MAPPER.readTree(line));
                } catch (IOException e) {
                    throw new ClickHouseException("ClickHouse 返回的不是 JSON: " + truncate(line), 0, e);
                }
            }
        }
        return rows;
    }

    /** 查一个数，查不到时返回 0。 */
    public long queryLong(String sql) {
        List<JsonNode> rows = query(sql);
        if (rows.isEmpty()) {
            return 0;
        }
        return rows.get(0).elements().next().asLong();
    }

    /**
     * 把一批行写进一张表。整批放在一条 INSERT 里：同一个分区、不超过 max_insert_block_size（约 100 万行）时，
     * 这条 INSERT 要么全部写入要么全部不写。空列表什么都不做。
     */
    public void insert(String table, List<ObjectNode> rows) {
        if (rows.isEmpty()) {
            return;
        }
        requireIdentifier(table);
        ByteArrayOutputStream body = new ByteArrayOutputStream(rows.size() * 200);
        try {
            for (ObjectNode row : rows) {
                MAPPER.writeValue(body, row);
                body.write('\n');
            }
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
        Map<String, String> params = new LinkedHashMap<>();
        params.put("query", "INSERT INTO " + settings.database() + "." + table + " FORMAT JSONEachRow");
        params.put("input_format_skip_unknown_fields", "0");
        params.put("input_format_null_as_default", "0");
        params.putAll(noInsertDeduplication());
        send(body.toByteArray(), params);
    }

    /** 关掉 INSERT 去重的设置，第一次写入时按服务器版本定下来（见类注释）。多线程同时第一次写入时可能多查一次，结果一样。 */
    private volatile Map<String, String> noInsertDeduplication;

    Map<String, String> noInsertDeduplication() {
        Map<String, String> m = noInsertDeduplication;
        if (m == null) {
            boolean newName = queryLong("SELECT count() FROM system.settings WHERE name = 'deduplicate_insert'") > 0;
            m = newName ? Map.of("deduplicate_insert", "disable") : Map.of("insert_deduplicate", "0");
            noInsertDeduplication = m;
        }
        return m;
    }

    static void requireIdentifier(String name) {
        if (!IDENTIFIER.matcher(name).matches()) {
            throw new IllegalArgumentException("表名只能用字母、数字、下划线: " + name);
        }
    }

    private String send(byte[] body, Map<String, String> extraParams) {
        Map<String, String> params = new LinkedHashMap<>();
        params.put("wait_end_of_query", "1");
        params.put("async_insert", "0");
        params.putAll(extraParams);
        StringBuilder url = new StringBuilder(settings.url()).append('/');
        char sep = '?';
        for (Map.Entry<String, String> e : params.entrySet()) {
            url.append(sep).append(e.getKey()).append('=').append(URLEncoder.encode(e.getValue(), StandardCharsets.UTF_8));
            sep = '&';
        }
        HttpRequest.Builder req = HttpRequest.newBuilder(URI.create(url.toString()))
                .timeout(settings.requestTimeout())
                .header("X-ClickHouse-User", settings.user())
                .POST(HttpRequest.BodyPublishers.ofByteArray(body));
        if (settings.password() != null && !settings.password().isEmpty()) {
            req.header("X-ClickHouse-Key", settings.password());
        }
        HttpResponse<String> resp;
        try {
            resp = http.send(req.build(), HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        } catch (IOException e) {
            throw new ClickHouseException("连不上 ClickHouse（" + settings.url() + "）: " + e, 0, e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new ClickHouseException("等待 ClickHouse 时被中断", 0, e);
        }
        if (resp.statusCode() != 200) {
            int code = resp.headers().firstValue("X-ClickHouse-Exception-Code").map(ClickHouseClient::parseIntOrZero)
                    .orElse(0);
            throw new ClickHouseException("ClickHouse 返回 HTTP " + resp.statusCode()
                    + (code == 0 ? "" : "（错误码 " + code + "）") + ": " + truncate(resp.body()), code);
        }
        return resp.body();
    }

    private static int parseIntOrZero(String s) {
        try {
            return Integer.parseInt(s.trim());
        } catch (NumberFormatException e) {
            return 0;
        }
    }

    private static String truncate(String s) {
        String t = s.strip();
        return t.length() <= MAX_ERROR_CHARS ? t : t.substring(0, MAX_ERROR_CHARS) + "…（截断）";
    }

    @Override
    public void close() {
        http.close();
    }
}
