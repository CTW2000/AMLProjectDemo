package com.amlproject.tron.store;

import com.clickhouse.client.api.Client;
import com.clickhouse.client.api.ServerException;
import com.clickhouse.client.api.command.CommandResponse;
import com.clickhouse.client.api.command.CommandSettings;
import com.clickhouse.client.api.insert.InsertResponse;
import com.clickhouse.client.api.insert.InsertSettings;
import com.clickhouse.client.api.query.QueryResponse;
import com.clickhouse.client.api.query.QuerySettings;
import com.clickhouse.data.ClickHouseFormat;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.MappingIterator;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.URI;
import java.time.Duration;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.regex.Pattern;

/**
 * 我们对 ClickHouse 的全部用法：执行语句、查询、按 JSONEachRow 格式批量写入。底层是官方 Java 客户端（client-v2），
 * 这一层只做三件事：把我们依赖的设置固定下来、把结果读成 JSON、把各种失败统一成 {@link ClickHouseException}。
 *
 * <p>官方客户端有几个默认值不合我们的写入规矩，在这里改掉了（实测见文档「依赖与表结构迁移」）：
 * <ul>
 *   <li><b>不自动重发</b>（{@code setMaxRetries(0)}）。默认在「服务器已经写完、回应在路上丢了」时会自动再发 3 次，
 *       实测一条 INSERT 写进了 4 份，客户端还是报失败。我们的重试在上一层，会先清残留再重写，不需要它代劳。</li>
 *   <li><b>读超时</b>设成配置里的请求超时。默认是 0，即永远等下去。</li>
 *   <li><b>不压缩返回结果</b>。库在本机或内网，结果都很小；压缩要加载 lz4 的本地库，JDK 25 上每次启动会打印警告。</li>
 * </ul>
 *
 * <p>每个请求都显式带上我们依赖的服务器设置，不靠服务器默认值（默认值会随版本变：26.x 的 async_insert 默认是 1，
 * 实测不显式关掉时 INSERT 就成了异步写入）：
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
 * <p>密码只交给官方客户端，放在请求头里，不进地址、不进任何异常信息和日志（实测密码错时的报错里没有密码）。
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
     * @param requestTimeout 等回应的超时（删除、汇总可能较慢，要留足）。服务器在语句执行完之前什么都不回，
     *                       所以它也就是一条语句最多执行多久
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
    private final Client client;

    public ClickHouseClient(Settings settings) {
        this.settings = settings;
        this.client = new Client.Builder()
                .addEndpoint(settings.url())
                .setUsername(settings.user())
                .setPassword(settings.password() == null ? "" : settings.password())
                .setConnectTimeout(settings.connectTimeout().toMillis(), ChronoUnit.MILLIS)
                .setSocketTimeout(settings.requestTimeout().toMillis(), ChronoUnit.MILLIS)
                .setMaxRetries(0)
                .compressServerResponse(false)
                .serverSetting("wait_end_of_query", "1")
                .serverSetting("async_insert", "0")
                .setClientName("tron-collector")
                .build();
    }

    public String database() {
        return settings.database();
    }

    /** 连接参数，给 {@link Schema} 建 Flyway 的连接用。 */
    Settings settings() {
        return settings;
    }

    /** 一句话描述连到哪里，打印用（不含密码）。 */
    public String describe() {
        return settings.url() + " 库 " + settings.database() + " 用户 " + settings.user();
    }

    /** 执行不返回数据的语句（建表、删除等）。 */
    public void execute(String sql) {
        command(sql, new CommandSettings());
    }

    /** 执行轻量删除，等删除在所有副本上完成才返回（之后的写入不会被这次删除误删）。 */
    public void delete(String sql) {
        CommandSettings s = new CommandSettings();
        s.serverSetting("lightweight_deletes_sync", "2");
        command(sql, s);
    }

    /** 查询，每行一个 JSON 对象。UInt64 等大整数可能是数字也可能是字符串，统一用 asLong() 读。 */
    public List<JsonNode> query(String sql) {
        QuerySettings s = new QuerySettings().setFormat(ClickHouseFormat.JSONEachRow);
        try (QueryResponse resp = await(client.query(sql, s));
             MappingIterator<JsonNode> it = MAPPER.readerFor(JsonNode.class).readValues(resp.getInputStream())) {
            List<JsonNode> rows = new ArrayList<>();
            while (it.hasNext()) {
                rows.add(it.next());
            }
            return rows;
        } catch (IOException e) {
            throw new ClickHouseException("读 ClickHouse 返回的数据失败: " + e.getMessage(), 0, e);
        } catch (ClickHouseException e) {
            throw e;
        } catch (RuntimeException e) {
            throw translate(e);
        } catch (Exception e) {
            // QueryResponse.close() 声明了 throws Exception
            throw new ClickHouseException("关闭 ClickHouse 查询结果失败: " + e, 0, e);
        }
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
        InsertSettings s = new InsertSettings();
        s.serverSetting("input_format_skip_unknown_fields", "0");
        s.serverSetting("input_format_null_as_default", "0");
        noInsertDeduplication().forEach(s::serverSetting);
        try (InsertResponse ignored = await(client.insert(settings.database() + "." + table,
                new ByteArrayInputStream(body.toByteArray()), ClickHouseFormat.JSONEachRow, s))) {
            // 成功：回应里没有我们要的东西
        } catch (ClickHouseException e) {
            throw e;
        } catch (RuntimeException e) {
            throw translate(e);
        }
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

    private void command(String sql, CommandSettings s) {
        try (CommandResponse ignored = await(client.execute(sql, s))) {
            // 成功：语句不返回数据
        } catch (ClickHouseException e) {
            throw e;
        } catch (RuntimeException e) {
            throw translate(e);
        } catch (Exception e) {
            throw new ClickHouseException("关闭 ClickHouse 回应失败: " + e, 0, e);
        }
    }

    /** 等官方客户端的结果。它默认在调用线程里同步执行，这里拿到的已是做完的结果或异常。 */
    private <T> T await(CompletableFuture<T> f) {
        try {
            return f.get();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new ClickHouseException("等待 ClickHouse 时被中断", 0, e);
        } catch (ExecutionException e) {
            throw translate(e.getCause());
        }
    }

    /**
     * 把官方客户端的各种失败统一成 {@link ClickHouseException}：服务器报错带上错误码，连不上、超时等没有错误码（0）。
     * 不是官方客户端抛的异常（我们自己的 bug）原样抛出，不当成「库暂时不可用」。
     */
    private RuntimeException translate(Throwable t) {
        for (Throwable c = t; c != null; c = c.getCause()) {
            if (c instanceof ServerException se) {
                return new ClickHouseException("ClickHouse 报错（错误码 " + se.getCode() + "）: "
                        + truncate(String.valueOf(se.getMessage())), se.getCode(), se);
            }
        }
        for (Throwable c = t; c != null; c = c.getCause()) {
            if (c instanceof com.clickhouse.client.api.ClickHouseException || c instanceof IOException) {
                return new ClickHouseException("连不上 ClickHouse（" + settings.url() + "）或等回应超时: " + c, 0, t);
            }
        }
        return t instanceof RuntimeException re ? re : new IllegalStateException(t);
    }

    private static String truncate(String s) {
        String t = s.strip();
        return t.length() <= MAX_ERROR_CHARS ? t : t.substring(0, MAX_ERROR_CHARS) + "…（截断）";
    }

    @Override
    public void close() {
        client.close();
    }
}
