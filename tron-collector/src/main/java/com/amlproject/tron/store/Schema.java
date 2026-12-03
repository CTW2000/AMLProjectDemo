package com.amlproject.tron.store;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

/** 建库建表：执行 resources/clickhouse/schema.sql。每条都是 IF NOT EXISTS，重复执行没有副作用。 */
public final class Schema {

    static final String RESOURCE = "/clickhouse/schema.sql";

    private Schema() {
    }

    /** 读出建表语句，把 ${db} 换成库名。整行注释去掉；语句以行尾的分号结束。 */
    static List<String> statements(String database) {
        ClickHouseClient.requireIdentifier(database);
        String text;
        try (InputStream in = Schema.class.getResourceAsStream(RESOURCE)) {
            if (in == null) {
                throw new IllegalStateException("找不到内置的 " + RESOURCE + "，jar 打包可能有问题");
            }
            text = new String(in.readAllBytes(), StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new IllegalStateException("读取 " + RESOURCE + " 失败", e);
        }
        List<String> out = new ArrayList<>();
        StringBuilder cur = new StringBuilder();
        for (String line : text.split("\n")) {
            if (line.strip().startsWith("--")) {
                continue;
            }
            cur.append(line).append('\n');
            if (line.strip().endsWith(";")) {
                String sql = cur.toString().strip();
                out.add(sql.substring(0, sql.length() - 1).replace("${db}", database));
                cur.setLength(0);
            }
        }
        if (!cur.toString().isBlank()) {
            throw new IllegalStateException(RESOURCE + " 最后一条语句没有以分号结束");
        }
        return out;
    }

    /** 建库建表，返回执行了多少条语句。 */
    public static int apply(ClickHouseClient ch) {
        List<String> sqls = statements(ch.database());
        for (String sql : sqls) {
            ch.execute(sql);
        }
        return sqls.size();
    }

    /** 表是否已经建好（看提交表 blocks 在不在）。 */
    public static boolean exists(ClickHouseClient ch) {
        return ch.queryLong("EXISTS TABLE " + ch.database() + ".blocks") == 1;
    }
}
