package com.amlproject.tron.store;

import org.flywaydb.core.Flyway;
import org.flywaydb.core.api.FlywayException;

import java.util.Map;

/**
 * 建库、改表结构：用 Flyway 执行 resources/db/migration/clickhouse 下的版本脚本（V1__init.sql、V2__…），
 * 执行过哪些记在库里的 flyway_schema_history 表，已执行的版本不会再执行，改了已执行的脚本会被拒绝。
 *
 * <p>ClickHouse 上 Flyway 有两个限制（实测，见文档「依赖与表结构迁移」），由我们的规矩兜住：
 * <ul>
 *   <li>没有事务：一个脚本里第二条语句失败时，第一条的改动留在库里，这一版被记成失败，之后拒绝迁移，
 *       要人工清掉半完成的改动再 {@link #repair}。所以新脚本一个文件只放一条语句。</li>
 *   <li>没有锁：两个进程同时迁移同一个库，两边都会把每一版执行一遍。所以只由 schema 命令迁移，
 *       它先拿 {@link WriterLock}（和 sync、ingest 同一把锁）。</li>
 * </ul>
 */
public final class Schema {

    static final String LOCATION = "classpath:db/migration/clickhouse";

    private Schema() {
    }

    /** 把库迁移到最新版本（库不存在时先建库），返回这次执行了几个版本；已是最新时返回 0。 */
    public static int apply(ClickHouseClient ch) {
        return apply(ch, LOCATION);
    }

    static int apply(ClickHouseClient ch, String location) {
        try {
            return flyway(ch.settings(), location).migrate().migrationsExecuted;
        } catch (FlywayException e) {
            throw new IllegalStateException("表结构迁移失败: " + e.getMessage(), e);
        }
    }

    /**
     * 迁移失败后，人工清掉半完成的改动，再用它把失败的版本从记录里去掉，下次 {@link #apply} 会重新执行这一版。
     * 它也会把「已执行脚本的校验和」改成现在文件的：不要拿它掩盖改过已执行的脚本。返回去掉了几条失败记录。
     */
    public static int repair(ClickHouseClient ch) {
        return repair(ch, LOCATION);
    }

    static int repair(ClickHouseClient ch, String location) {
        try {
            return flyway(ch.settings(), location).repair().migrationsRemoved.size();
        } catch (FlywayException e) {
            throw new IllegalStateException("修复迁移记录失败: " + e.getMessage(), e);
        }
    }

    /** 表是否已经建好（看提交表 blocks 在不在）。 */
    public static boolean exists(ClickHouseClient ch) {
        return ch.queryLong("EXISTS TABLE " + ch.database() + ".blocks") == 1;
    }

    private static Flyway flyway(ClickHouseClient.Settings s, String location) {
        return Flyway.configure()
                // Flyway 走 JDBC。ClickHouse 的 JDBC 驱动底层也是官方客户端，同样关掉自动重发（见 ClickHouseClient）；
                // 它往 flyway_schema_history 记版本也是 INSERT，26.x 上不显式关掉就成了异步写入（实测），同样关掉
                .dataSource("jdbc:clickhouse:" + s.url(), s.user(), s.password() == null ? "" : s.password())
                .jdbcProperties(Map.of("retry", "0",
                        "socket_timeout", String.valueOf(s.requestTimeout().toMillis()),
                        "connection_timeout", String.valueOf(s.connectTimeout().toMillis()),
                        "clickhouse_setting_async_insert", "0"))
                .schemas(s.database())                   // 库名由 Settings 校验过：只有字母、数字、下划线
                .placeholders(Map.of("db", s.database()))
                .locations(location)
                .failOnMissingLocations(true)
                .load();
    }
}
