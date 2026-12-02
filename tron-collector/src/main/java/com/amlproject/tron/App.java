package com.amlproject.tron;

import com.amlproject.tron.config.AppConfig;
import com.amlproject.tron.node.NodeClientFactory;
import com.amlproject.tron.node.TronNodeClient;
import com.amlproject.tron.probe.ProbeCommand;

import java.io.PrintStream;
import java.nio.charset.StandardCharsets;

/**
 * 命令行入口。
 *
 * <pre>
 *   java -jar target/tron-collector.jar probe                  体检：连节点、取最新固化块和回执
 *   java -jar target/tron-collector.jar probe --block 78000000 体检指定的块
 *   java -jar target/tron-collector.jar probe --scan 20        检查内部交易时扫描 20 个块（默认 10）
 * </pre>
 */
public final class App {

    private App() {
    }

    public static void main(String[] args) {
        PrintStream out = new PrintStream(System.out, true, StandardCharsets.UTF_8);
        if (args.length == 0 || "help".equals(args[0]) || "--help".equals(args[0])) {
            printUsage(out);
            return;
        }
        try {
            int code = switch (args[0]) {
                case "probe" -> runProbe(args, out);
                default -> {
                    out.println("未知命令: " + args[0]);
                    printUsage(out);
                    yield 2;
                }
            };
            System.exit(code);
        } catch (IllegalArgumentException | IllegalStateException e) {
            out.println("错误: " + e.getMessage());
            System.exit(2);
        }
    }

    private static int runProbe(String[] args, PrintStream out) {
        Long block = null;
        int scan = 10;
        for (int i = 1; i < args.length; i++) {
            switch (args[i]) {
                case "--block" -> block = parseLong(args, ++i, "--block");
                case "--scan" -> scan = (int) parseLong(args, ++i, "--scan");
                default -> throw new IllegalArgumentException("probe 不认识的参数: " + args[i]);
            }
        }
        if (scan < 1 || scan > 200) {
            throw new IllegalArgumentException("--scan 取值 1–200（每个块要 1 次请求）");
        }
        AppConfig config = AppConfig.load();
        out.println("配置: " + config.localFileStatus());
        if (config.getOptionalString("node.http.api-key") == null
                && config.getString("node.http.solidity-node-url").contains("trongrid.io")) {
            out.println("⚠ 没有配置 API Key。TronGrid 对匿名请求严格限流（实测：取回执的请求全部返回 429），");
            out.println("  体检会很慢且第 3、5 项基本会失败。请先在 config/local.properties 的 node.http.api-key= 后面填上 Key。");
        }
        try (TronNodeClient client = NodeClientFactory.create(config)) {
            boolean ok = new ProbeCommand(client, out).run(block, scan);
            return ok ? 0 : 1;
        }
    }

    private static long parseLong(String[] args, int i, String name) {
        if (i >= args.length) {
            throw new IllegalArgumentException(name + " 后面要跟一个数字");
        }
        try {
            long v = Long.parseLong(args[i]);
            if (v < 0) {
                throw new IllegalArgumentException(name + " 不能为负数");
            }
            return v;
        } catch (NumberFormatException e) {
            throw new IllegalArgumentException(name + " 后面要跟一个数字，实际是: " + args[i]);
        }
    }

    private static void printUsage(PrintStream out) {
        out.println("""
                用法: java -jar target/tron-collector.jar <命令> [参数]

                命令:
                  probe              体检：连节点，取最新固化块、回执，检查批量接口和内部交易
                    --block <块号>   指定要检查的块（默认最新固化块）
                    --scan <数量>    检查内部交易时扫描多少个块（默认 10，每个块 1 次请求）

                配置: 默认值见 src/main/resources/application.properties，
                      API Key 写在 config/local.properties（从 config/local.properties.example 复制）
                """);
    }
}
