package com.amlproject.tron.store;

import com.amlproject.tron.config.AppConfig;

import java.net.URI;
import java.time.Duration;

/** 从配置读 ClickHouse 连接参数，以及「数据源名」。 */
public final class StoreConfig {

    private StoreConfig() {
    }

    public static ClickHouseClient.Settings clickHouse(AppConfig config) {
        return new ClickHouseClient.Settings(
                config.getString("clickhouse.url"),
                config.getString("clickhouse.user"),
                config.getOptionalString("clickhouse.password"),
                config.getString("clickhouse.database"),
                Duration.ofMillis(config.getInt("clickhouse.connect-timeout-ms")),
                Duration.ofMillis(config.getInt("clickhouse.request-timeout-ms")));
    }

    /**
     * 数据源名 = 实际取数据的那个节点地址的主机名（加端口），如 api.zan.top、10.0.0.10:8091。写进 blocks.source。
     * 只取主机名：服务商的 Key 在地址路径里，不能进库。自动生成，不用人记得改配置；换节点地址就算换了数据源。
     */
    public static String sourceName(AppConfig config) {
        String url = "confirmations".equals(config.getString("node.http.finality"))
                ? config.getString("node.http.full-node-url")
                : config.getString("node.http.solidity-node-url");
        URI u = URI.create(url);
        if (u.getHost() == null) {
            throw new IllegalStateException("节点地址里没有主机名，无法确定数据源名");
        }
        return u.getPort() < 0 ? u.getHost() : u.getHost() + ":" + u.getPort();
    }
}
