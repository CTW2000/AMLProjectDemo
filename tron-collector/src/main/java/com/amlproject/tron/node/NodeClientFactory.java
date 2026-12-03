package com.amlproject.tron.node;

import com.amlproject.tron.config.AppConfig;

import java.time.Duration;

/**
 * 根据配置创建 {@link TronNodeClient}。
 *
 * <p>「切换数据源只改配置」就落在这里：上层代码只调用 {@code NodeClientFactory.create(config)}，
 * 拿到的是哪个实现由 node.type 决定。以后加 gRPC 实现时，在 switch 里加一个分支即可。
 */
public final class NodeClientFactory {

    private NodeClientFactory() {
    }

    public static TronNodeClient create(AppConfig config) {
        String type = config.getString("node.type");
        return switch (type) {
            case "http" -> new HttpTronNodeClient(new HttpTronNodeClient.Settings(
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
                    new HistoryCoverage(config.getLong("node.history.receipts-from-block"),
                            config.getLong("node.history.internal-tx-from-block")));
            default -> throw new IllegalStateException("不支持的 node.type: " + type + "（目前只支持 http）");
        };
    }
}
