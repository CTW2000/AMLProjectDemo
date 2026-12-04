package com.amlproject.tron.store;

import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.net.URISyntaxException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** 不连库：检查迁移脚本本身守不守规矩（规矩写在 V1__init.sql 开头）。 */
class SchemaTest {

    private static final Pattern NAME = Pattern.compile("V(\\d+)__[A-Za-z0-9_]+\\.sql");

    static Path migrationDir() throws URISyntaxException {
        return Path.of(SchemaTest.class.getResource("/db/migration/clickhouse").toURI());
    }

    /** 去掉整行注释后的语句行。 */
    static List<String> codeLines(Path file) throws IOException {
        List<String> out = new ArrayList<>();
        for (String line : Files.readAllLines(file, StandardCharsets.UTF_8)) {
            if (!line.isBlank() && !line.strip().startsWith("--")) {
                out.add(line);
            }
        }
        return out;
    }

    static List<Path> migrations() throws Exception {
        try (Stream<Path> s = Files.list(migrationDir())) {
            // 按版本号排，不按文件名：文件名排序时 V10 会排在 V2 前面
            return s.sorted(java.util.Comparator.comparingInt(SchemaTest::version)).toList();
        }
    }

    static int version(Path f) {
        Matcher m = NAME.matcher(f.getFileName().toString());
        return m.matches() ? Integer.parseInt(m.group(1)) : Integer.MAX_VALUE;
    }

    @Test
    void firstVersionCreatesEveryTableIdempotentlyAndViewsLast() throws Exception {
        List<String> lines = codeLines(migrationDir().resolve("V1__init.sql"));
        int creates = 0;
        int lastSourceTable = -1;
        int firstView = Integer.MAX_VALUE;
        for (int i = 0; i < lines.size(); i++) {
            String l = lines.get(i);
            if (l.startsWith("CREATE ")) {
                creates++;
                assertTrue(l.contains(" IF NOT EXISTS ${db}."), "每条都能重复执行、都带库名占位符: " + l);
                assertFalse(l.startsWith("CREATE DATABASE"), "库由 Flyway 建，脚本里不建库");
            }
            if (l.startsWith("CREATE TABLE IF NOT EXISTS ${db}.transfers")
                    || l.startsWith("CREATE TABLE IF NOT EXISTS ${db}.address_transfers")) {
                lastSourceTable = Math.max(lastSourceTable, i);
            }
            if (l.startsWith("CREATE MATERIALIZED VIEW")) {
                firstView = Math.min(firstView, i);
            }
        }
        assertEquals(12, creates, "10 张表 + 2 个物化视图");
        assertTrue(lastSourceTable >= 0 && lastSourceTable < firstView, "物化视图的源表和目标表要先建");
    }

    @Test
    void everyTimeColumnIsPinnedToUtc() throws Exception {
        for (Path f : migrations()) {
            for (String line : codeLines(f)) {
                if (line.matches("\\s+\\w+\\s+DateTime.*") || line.matches(".*(ADD|MODIFY) COLUMN.*DateTime.*")) {
                    assertTrue(line.contains("'UTC'"), f.getFileName() + "：时间列必须写明 UTC，否则按服务器时区算日期: " + line.strip());
                }
            }
        }
    }

    /** ClickHouse 没有事务：一个文件两条语句、第二条失败时第一条留在库里。所以 V1 以后每个文件只放一条语句。 */
    @Test
    void laterVersionsAreNamedInOrderAndHoldOneStatementEach() throws Exception {
        List<Path> files = migrations();
        for (int i = 0; i < files.size(); i++) {
            String name = files.get(i).getFileName().toString();
            Matcher m = NAME.matcher(name);
            assertTrue(m.matches(), "文件名要是 V<版本>__<说明>.sql: " + name);
            int version = Integer.parseInt(m.group(1));
            assertEquals(i + 1, version, "版本号从 1 开始连续: " + name);
            if (version > 1) {
                long statements = codeLines(files.get(i)).stream().filter(l -> l.strip().endsWith(";")).count();
                assertEquals(1, statements, name + " 只能有一条语句");
            }
        }
    }

    @Test
    void databaseNameCannotInjectSql() {
        assertThrows(IllegalArgumentException.class, () -> new ClickHouseClient.Settings("http://localhost:8123",
                "default", null, "tron; DROP DATABASE x", Duration.ofSeconds(1), Duration.ofSeconds(1)));
    }
}
