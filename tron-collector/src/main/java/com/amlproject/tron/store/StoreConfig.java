package com.amlproject.tron.store;

import com.amlproject.tron.config.AppConfig;
import com.amlproject.tron.node.HttpTronNodeClient.Finality;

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
     * 数据源名 = 实际取数据的那个节点地址的主机名（加端口），如 api.zan.top、10.0.0.10:8091、127.0.0.1:50061。写进 blocks.source。
     * 只取主机名：服务商的 Key 在地址路径里，不能进库。自动生成，不用人记得改配置；换节点地址就算换了数据源。
     *
     * <p>选哪个地址必须和取数客户端完全一致（同一个 {@link Finality#parse}，不分大小写），否则数据从一个节点取、标签写另一个。
     * gRPC 取块和回执走固化端口，所以是 node.grpc.solidity-target（用户 2026-12-04 定的：按地址记）。
     * 同一台节点从 HTTP 换成 gRPC，名字会从 主机:8091 变成 主机:50061；这是同一台节点的两种接口，
     * 切换前用 compare-sources 证明两边数据逐字段一致。
     * 只认识 http、grpc：以后加了别的 node.type，要在这里加对应分支，不然直接报错，不会悄悄标错。
     * 它只是标签，不是身份校验：同一个主机换了节点程序、或者主机换了别名，它都分辨不出。
     */
    public static String sourceName(AppConfig config) {
        String type = config.getString("node.type");
        if ("grpc".equals(type)) {
            // 已经在 GrpcTronNodeClient.Settings 里校验过是「主机:端口」；这里同样去掉首尾空白
            return config.getString("node.grpc.solidity-target").trim();
        }
        if (!"http".equals(type)) {
            throw new IllegalStateException("不知道 node.type=" + type + " 的数据源名怎么取，请在 StoreConfig.sourceName 里补上");
        }
        String url = Finality.parse(config.getString("node.http.finality")) == Finality.CONFIRMATIONS
                ? config.getString("node.http.full-node-url")
                : config.getString("node.http.solidity-node-url");
        URI u = URI.create(url);
        if (u.getHost() == null) {
            throw new IllegalStateException("节点地址里没有主机名，无法确定数据源名");
        }
        return u.getPort() < 0 ? u.getHost() : u.getHost() + ":" + u.getPort();
    }
}
