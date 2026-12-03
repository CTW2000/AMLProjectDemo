package com.amlproject.tron.config;

import java.io.IOException;
import java.io.InputStream;
import java.io.Reader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.Properties;

/**
 * 程序配置。
 *
 * <p>按以下顺序叠加，后面的覆盖前面的：
 * <ol>
 *   <li>jar 内置的 application.properties（默认值，提交到 Git）</li>
 *   <li>本地文件 config/local.properties（不提交，API Key 放这里）</li>
 *   <li>环境变量（见 {@link #ENV_OVERRIDES}）</li>
 * </ol>
 *
 * <p>这样做的好处：默认值有人审查、可追溯；密钥只存在运行它的那台机器上。
 */
public final class AppConfig {

    /** 默认的本地配置文件位置（相对于运行程序时所在的目录）。 */
    public static final Path DEFAULT_LOCAL_FILE = Path.of("config", "local.properties");

    /** 环境变量名 → 配置项名。部署到服务器或 Docker 时常用环境变量传参。 */
    static final Map<String, String> ENV_OVERRIDES = Map.of(
            "TRON_API_KEY", "node.http.api-key",
            "TRON_FULL_NODE_URL", "node.http.full-node-url",
            "TRON_SOLIDITY_NODE_URL", "node.http.solidity-node-url",
            "TRON_NODE_TYPE", "node.type",
            "TRON_FINALITY", "node.http.finality",
            "CLICKHOUSE_URL", "clickhouse.url",
            "CLICKHOUSE_USER", "clickhouse.user",
            "CLICKHOUSE_PASSWORD", "clickhouse.password",
            "CLICKHOUSE_DATABASE", "clickhouse.database");

    private final Properties props;
    private final String localFileStatus;

    private AppConfig(Properties props, String localFileStatus) {
        this.props = props;
        this.localFileStatus = localFileStatus;
    }

    /** 用默认位置加载配置。 */
    public static AppConfig load() {
        return load(DEFAULT_LOCAL_FILE, System.getenv());
    }

    /** 可指定本地文件和环境变量（测试用）。 */
    public static AppConfig load(Path localFile, Map<String, String> env) {
        Properties props = new Properties();
        try (InputStream in = AppConfig.class.getResourceAsStream("/application.properties")) {
            if (in == null) {
                throw new IllegalStateException("找不到内置的 application.properties，jar 打包可能有问题");
            }
            props.load(new java.io.InputStreamReader(in, StandardCharsets.UTF_8));
        } catch (IOException e) {
            throw new IllegalStateException("读取内置配置失败", e);
        }

        String localStatus;
        if (localFile != null && Files.isRegularFile(localFile)) {
            try (Reader r = Files.newBufferedReader(localFile, StandardCharsets.UTF_8)) {
                Properties local = new Properties();
                local.load(r);
                props.putAll(local);
                localStatus = "已加载 " + localFile.toAbsolutePath().normalize();
            } catch (IOException e) {
                throw new IllegalStateException("读取本地配置失败: " + localFile, e);
            }
        } else {
            localStatus = "未找到 " + (localFile == null ? "(未指定)" : localFile.toAbsolutePath().normalize())
                    + "，只使用默认配置";
        }

        for (Map.Entry<String, String> e : ENV_OVERRIDES.entrySet()) {
            String v = env.get(e.getKey());
            if (v != null && !v.isBlank()) {
                props.setProperty(e.getValue(), v.trim());
            }
        }
        return new AppConfig(props, localStatus);
    }

    public String localFileStatus() {
        return localFileStatus;
    }

    public String getString(String key) {
        String v = props.getProperty(key);
        if (v == null) {
            throw new IllegalStateException("缺少配置项: " + key);
        }
        return v.trim();
    }

    /** 读字符串，空串视为没有。 */
    public String getOptionalString(String key) {
        String v = props.getProperty(key);
        return (v == null || v.isBlank()) ? null : v.trim();
    }

    public int getInt(String key) {
        String v = getString(key);
        try {
            return Integer.parseInt(v);
        } catch (NumberFormatException e) {
            throw new IllegalStateException("配置项 " + key + " 应为整数，实际是: " + v, e);
        }
    }

    public long getLong(String key) {
        String v = getString(key);
        try {
            return Long.parseLong(v.replace("_", ""));
        } catch (NumberFormatException e) {
            throw new IllegalStateException("配置项 " + key + " 应为整数，实际是: " + v, e);
        }
    }

    public double getDouble(String key) {
        String v = getString(key);
        try {
            return Double.parseDouble(v);
        } catch (NumberFormatException e) {
            throw new IllegalStateException("配置项 " + key + " 应为数字，实际是: " + v, e);
        }
    }
}
