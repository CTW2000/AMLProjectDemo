package com.amlproject.tron.store;

import com.amlproject.tron.config.AppConfig;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;

/** 数据源名写进 blocks.source 的每一行，而且永远留在库里，所以服务商的 Key 绝不能混进去。 */
class StoreConfigTest {

    @TempDir
    Path dir;

    private AppConfig config(String properties) throws IOException {
        Path local = dir.resolve("local.properties");
        Files.writeString(local, properties, StandardCharsets.UTF_8);
        return AppConfig.load(local, Map.of());
    }

    @Test
    void keyInThePathNeverReachesTheSourceName() throws IOException {
        // 有的服务商把 Key 放在地址路径里（见 local.properties.example）
        AppConfig c = config("""
                node.http.finality=confirmations
                node.http.full-node-url=https://api.zan.top/node/v1/tron/mainnet/secret-key-123
                node.http.solidity-node-url=https://api.zan.top/node/v1/tron/mainnet/secret-key-123
                """);
        String name = StoreConfig.sourceName(c);
        assertEquals("api.zan.top", name);
        assertFalse(name.contains("secret"), "Key 进了数据源名");
    }

    @Test
    void portIsKeptAndTheNodeFollowsFinality() throws IOException {
        String urls = """
                node.http.full-node-url=http://10.0.0.10:8090
                node.http.solidity-node-url=http://10.0.0.10:8091
                """;
        assertEquals("10.0.0.10:8091", StoreConfig.sourceName(config(urls + "node.http.finality=solidity\n")));
        assertEquals("10.0.0.10:8090", StoreConfig.sourceName(config(urls + "node.http.finality=confirmations\n")));
        // 取数客户端不分大小写（Finality.parse），这里也要一样，否则数据从 8090 取、标签却写 8091
        assertEquals("10.0.0.10:8090", StoreConfig.sourceName(config(urls + "node.http.finality=Confirmations\n")));
    }

    @Test
    void grpcIsNamedByTheSolidityTarget() throws IOException {
        // 用户 2026-12-04 定的：按地址记。取块和回执走固化端口，所以是 solidity-target，不是 full-node-target
        AppConfig c = config("""
                node.type=grpc
                node.grpc.full-node-target=10.0.0.10:50051
                node.grpc.solidity-target= 10.0.0.10:50061\s
                """);
        assertEquals("10.0.0.10:50061", StoreConfig.sourceName(c));
    }

    @Test
    void refusesWhatItCannotName() throws IOException {
        assertThrows(IllegalStateException.class, () -> StoreConfig.sourceName(config("node.type=kafka\n")));
        assertThrows(IllegalArgumentException.class,
                () -> StoreConfig.sourceName(config("node.http.finality=fast\n")));
    }
}
