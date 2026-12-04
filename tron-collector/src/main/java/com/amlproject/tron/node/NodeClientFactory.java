package com.amlproject.tron.node;

import com.amlproject.tron.config.AppConfig;

import java.time.Duration;

/**
 * 根据配置创建 {@link TronNodeClient}。
 *
 * <p>「切换数据源只改配置」就落在这里：上层代码只调用 {@code NodeClientFactory.create(config)}，
 * 拿到的是哪个实现由 node.type 决定：http（服务商或自建节点的 HTTP 接口）、grpc（自建节点的 gRPC 接口）。
 */
public final class NodeClientFactory {

    private NodeClientFactory() {
    }

    public static TronNodeClient create(AppConfig config) {
        String type = config.getString("node.type");
        return switch (type) {
            case "http" -> http(config);
            case "grpc" -> grpc(config);
            default -> throw new IllegalStateException("不支持的 node.type: " + type + "（只支持 http、grpc）");
        };
    }

    /** 不管 node.type，按 node.http.* 建 HTTP 客户端（compare-sources 两条路都要）。 */
    public static HttpTronNodeClient http(AppConfig config) {
        return new HttpTronNodeClient(new HttpTronNodeClient.Settings(
                config.getString("node.http.full-node-url"),
                config.getString("node.http.solidity-node-url"),
                config.getOptionalString("node.http.api-key"),
                config.getString("node.http.api-key-header"),
                Duration.ofMillis(config.getInt("node.http.connect-timeout-ms")),
                Duration.ofMillis(config.getInt("node.http.request-timeout-ms")),
                config.getInt("node.http.max-attempts"),
                config.getDouble("node.http.max-requests-per-second"),
                Duration.ofMillis(config.getInt("node.http.rate-limit-cooldown-ms")),
                HttpTronNodeClient.Finality.parse(config.getString("node.http.finality")),
                config.getInt("node.http.confirmations")),
                coverage(config));
    }

    /** 不管 node.type，按 node.grpc.* 建 gRPC 客户端。 */
    public static GrpcTronNodeClient grpc(AppConfig config) {
        return new GrpcTronNodeClient(new GrpcTronNodeClient.Settings(
                config.getString("node.grpc.full-node-target"),
                config.getString("node.grpc.solidity-target"),
                Duration.ofMillis(config.getInt("node.grpc.deadline-ms")),
                config.getInt("node.grpc.max-attempts"),
                config.getDouble("node.grpc.max-requests-per-second"),
                Math.multiplyExact(config.getInt("node.grpc.max-inbound-message-mb"), 1024 * 1024)),
                coverage(config));
    }

    private static HistoryCoverage coverage(AppConfig config) {
        return new HistoryCoverage(config.getLong("node.history.receipts-from-block"),
                config.getLong("node.history.internal-tx-from-block"));
    }
}
