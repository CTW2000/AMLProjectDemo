package com.amlproject.tron.config;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class AppConfigTest {

    @TempDir
    Path dir;

    @Test
    void defaultsPointToTronGridWithoutKey() {
        AppConfig c = AppConfig.load(dir.resolve("missing.properties"), Map.of());
        assertEquals("http", c.getString("node.type"));
        assertEquals("https://api.trongrid.io", c.getString("node.http.solidity-node-url"));
        assertNull(c.getOptionalString("node.http.api-key"), "默认配置里不能有 Key");
        assertTrue(c.localFileStatus().startsWith("未找到"));
    }

    @Test
    void localFileOverridesDefaults() throws IOException {
        Path local = dir.resolve("local.properties");
        Files.writeString(local, """
                node.http.api-key=key-from-file
                node.http.solidity-node-url=http://10.0.0.10:8091
                """, StandardCharsets.UTF_8);
        AppConfig c = AppConfig.load(local, Map.of());
        assertEquals("key-from-file", c.getOptionalString("node.http.api-key"));
        assertEquals("http://10.0.0.10:8091", c.getString("node.http.solidity-node-url"));
        assertEquals("https://api.trongrid.io", c.getString("node.http.full-node-url"), "没覆盖的仍用默认值");
        assertTrue(c.localFileStatus().startsWith("已加载"));
    }

    @Test
    void environmentOverridesLocalFile() throws IOException {
        Path local = dir.resolve("local.properties");
        Files.writeString(local, "node.http.api-key=key-from-file\n", StandardCharsets.UTF_8);
        AppConfig c = AppConfig.load(local, Map.of("TRON_API_KEY", "  key-from-env  ", "TRON_SOLIDITY_NODE_URL", ""));
        assertEquals("key-from-env", c.getOptionalString("node.http.api-key"));
        assertEquals("https://api.trongrid.io", c.getString("node.http.solidity-node-url"), "空的环境变量不覆盖");
    }

    @Test
    void reportsBadNumbersClearly() throws IOException {
        Path local = dir.resolve("local.properties");
        Files.writeString(local, "node.http.max-attempts=five\n", StandardCharsets.UTF_8);
        AppConfig c = AppConfig.load(local, Map.of());
        IllegalStateException e = assertThrows(IllegalStateException.class, () -> c.getInt("node.http.max-attempts"));
        assertTrue(e.getMessage().contains("node.http.max-attempts"));
    }

    @Test
    void historyCoverageDefaultsToFullAndAcceptsUnderscores() throws IOException {
        AppConfig d = AppConfig.load(dir.resolve("missing.properties"), Map.of());
        assertEquals(0L, d.getLong("node.history.receipts-from-block"));
        assertEquals(0L, d.getLong("node.history.internal-tx-from-block"));
        Path local = dir.resolve("history.properties");
        Files.writeString(local, "node.history.internal-tx-from-block=61_639_105\n");
        assertEquals(61_639_105L, AppConfig.load(local, Map.of()).getLong("node.history.internal-tx-from-block"));
    }

    @Test
    void finalityDefaultsToSolidityAndCanBeSwitchedByEnvironment() {
        assertEquals("solidity", AppConfig.load(dir.resolve("missing.properties"), Map.of())
                .getString("node.http.finality"));
        AppConfig c = AppConfig.load(dir.resolve("missing.properties"), Map.of("TRON_FINALITY", "confirmations"));
        assertEquals("confirmations", c.getString("node.http.finality"));
        assertEquals(20, c.getInt("node.http.confirmations"));
    }
}
