package com.amlproject.tron.store;

import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class SchemaTest {

    @Test
    void schemaFileSplitsIntoIdempotentStatements() {
        List<String> sqls = Schema.statements("tron");
        assertEquals(13, sqls.size(), "1 个库 + 10 张表 + 2 个物化视图");
        for (String sql : sqls) {
            assertTrue(sql.startsWith("CREATE ") && sql.contains(" IF NOT EXISTS "), "每条都能重复执行: " + sql);
            assertFalse(sql.contains("${db}"));
            assertFalse(sql.endsWith(";"));
        }
        assertTrue(sqls.get(0).equals("CREATE DATABASE IF NOT EXISTS tron"));
        int lastTable = 0;
        int firstView = Integer.MAX_VALUE;
        for (int i = 0; i < sqls.size(); i++) {
            if (sqls.get(i).contains("CREATE TABLE IF NOT EXISTS tron.transfers") 
                    || sqls.get(i).contains("CREATE TABLE IF NOT EXISTS tron.address_transfers")) {
                lastTable = Math.max(lastTable, i);
            }
            if (sqls.get(i).startsWith("CREATE MATERIALIZED VIEW")) {
                firstView = Math.min(firstView, i);
            }
        }
        assertTrue(lastTable < firstView, "物化视图的源表和目标表要先建");
    }

    @Test
    void databaseNameCannotInjectSql() {
        assertThrows(IllegalArgumentException.class, () -> Schema.statements("tron; DROP DATABASE x"));
    }

    @Test
    void everyTimeColumnIsPinnedToUtc() {
        for (String sql : Schema.statements("tron")) {
            for (String line : sql.split("\n")) {
                if (line.matches("\\s+\\w+\\s+DateTime.*")) {
                    assertTrue(line.contains("'UTC'"), "时间列必须写明 UTC，否则按服务器时区算日期: " + line.strip());
                }
            }
        }
    }
}
