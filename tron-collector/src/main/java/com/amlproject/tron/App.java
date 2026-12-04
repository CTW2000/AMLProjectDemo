package com.amlproject.tron;

import com.amlproject.tron.capture.CaptureCommand;
import com.amlproject.tron.capture.TronscanClient;
import com.amlproject.tron.config.AppConfig;
import com.amlproject.tron.extract.ParseCommand;
import com.amlproject.tron.node.HttpTronNodeClient;
import com.amlproject.tron.node.NodeClientFactory;
import com.amlproject.tron.node.TronNodeClient;
import com.amlproject.tron.probe.CoverageCommand;
import com.amlproject.tron.probe.ProbeCommand;
import com.amlproject.tron.store.ClickHouseClient;
import com.amlproject.tron.store.ClickHouseWriter;
import com.amlproject.tron.store.DailyRollup;
import com.amlproject.tron.store.IngestCommand;
import com.amlproject.tron.store.RollupCommand;
import com.amlproject.tron.store.Schema;
import com.amlproject.tron.store.StoreConfig;
import com.amlproject.tron.store.WriterLock;
import com.amlproject.tron.sync.SyncCommand;

import java.io.PrintStream;
import java.nio.charset.StandardCharsets;

/**
 * 命令行入口。
 *
 * <pre>
 *   java -jar target/tron-collector.jar probe                  体检：连节点、取最新固化块和回执
 *   java -jar target/tron-collector.jar probe --block 78000000 体检指定的块
 *   java -jar target/tron-collector.jar probe --scan 20        检查内部交易时扫描 20 个块（默认 10）
 *   java -jar target/tron-collector.jar parse                  解析最新固化块，打印转账统计和样例
 *   java -jar target/tron-collector.jar parse --block N --count 5 --show 3
 *   java -jar target/tron-collector.jar capture --scan 20      抓真实交易样例 + Tronscan 对照数据，存进测试目录
 *   java -jar target/tron-collector.jar coverage               实测数据源的回执、内部交易从哪个块开始有
 *   java -jar target/tron-collector.jar schema                 在 ClickHouse 里建库，把表结构迁移到最新版本
 *   java -jar target/tron-collector.jar ingest --count 20      取最新 20 个固化块，解析后写进 ClickHouse
 *   java -jar target/tron-collector.jar rollup                 重算已写全的天的日汇总
 *   java -jar target/tron-collector.jar sync                   持续跟新块写库，空闲时按额度回填（阶段 3）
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
                case "parse" -> runParse(args, out);
                case "capture" -> runCapture(args, out);
                case "coverage" -> runCoverage(args, out);
                case "schema" -> runSchema(args, out);
                case "ingest" -> runIngest(args, out);
                case "rollup" -> runRollup(args, out);
                case "sync" -> SyncCommand.run(args, out);
                default -> {
                    out.println("未知命令: " + args[0]);
                    printUsage(out);
                    yield 2;
                }
            };
            System.exit(code);
        } catch (com.amlproject.tron.store.ClickHouseException e) {
            out.println("错误: " + e.getMessage());
            System.exit(1);
        } catch (IllegalArgumentException | IllegalStateException e) {
            out.println("错误: " + e.getMessage());
            System.exit(2);
        } catch (java.io.IOException e) {
            out.println("错误: 写文件或访问网络失败: " + e);
            System.exit(1);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            System.exit(1);
        }
    }

    private static int runParse(String[] args, PrintStream out) {
        Long block = null;
        int count = 1;
        int show = 3;
        for (int i = 1; i < args.length; i++) {
            switch (args[i]) {
                case "--block" -> block = parseLong(args, ++i, "--block");
                case "--count" -> count = (int) parseLong(args, ++i, "--count");
                case "--show" -> show = (int) parseLong(args, ++i, "--show");
                default -> throw new IllegalArgumentException("parse 不认识的参数: " + args[i]);
            }
        }
        if (count < 1 || count > 100) {
            throw new IllegalArgumentException("--count 取值 1–100（每个块要 2 次请求）");
        }
        AppConfig config = AppConfig.load();
        out.println("配置: " + config.localFileStatus());
        try (TronNodeClient client = NodeClientFactory.create(config)) {
            return new ParseCommand(client, out).run(block, count, show) ? 0 : 1;
        }
    }

    private static int runCapture(String[] args, PrintStream out) throws java.io.IOException, InterruptedException {
        Long block = null;
        int scan = 20;
        boolean withTronscan = true;
        boolean all = false;
        int perKind = 1;
        java.nio.file.Path dir = java.nio.file.Path.of("src", "test", "resources", "fixtures", "real");
        for (int i = 1; i < args.length; i++) {
            switch (args[i]) {
                case "--block" -> block = parseLong(args, ++i, "--block");
                case "--scan" -> scan = (int) parseLong(args, ++i, "--scan");
                case "--out" -> {
                    if (++i >= args.length) {
                        throw new IllegalArgumentException("--out 后面要跟一个目录");
                    }
                    dir = java.nio.file.Path.of(args[i]);
                }
                case "--no-tronscan" -> withTronscan = false;
                case "--all" -> all = true;
                case "--per-kind" -> perKind = (int) parseLong(args, ++i, "--per-kind");
                default -> throw new IllegalArgumentException("capture 不认识的参数: " + args[i]);
            }
        }
        if (scan < 1 || scan > 200) {
            throw new IllegalArgumentException("--scan 取值 1–200（每个块要 2 次请求）");
        }
        if (perKind < 1 || perKind > 10) {
            throw new IllegalArgumentException("--per-kind 取值 1–10");
        }
        AppConfig config = AppConfig.load();
        out.println("配置: " + config.localFileStatus());
        try (TronNodeClient client = NodeClientFactory.create(config)) {
            if (!(client instanceof HttpTronNodeClient http)) {
                throw new IllegalStateException("capture 只支持 HTTP 节点（node.type=http）");
            }
            TronscanClient tronscan = withTronscan
                    ? new TronscanClient(config.getString("tronscan.base-url"),
                            config.getOptionalString("tronscan.api-key"))
                    : null;
            try {
                return new CaptureCommand(http, tronscan, out, dir).run(block, scan, all, perKind) ? 0 : 1;
            } finally {
                if (tronscan != null) {
                    tronscan.close();
                }
            }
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

    private static int runCoverage(String[] args, PrintStream out) {
        long from = 0;
        Long to = null;
        int points = 20;
        for (int i = 1; i < args.length; i++) {
            switch (args[i]) {
                case "--from" -> from = parseLong(args, ++i, "--from");
                case "--to" -> to = parseLong(args, ++i, "--to");
                case "--points" -> points = (int) parseLong(args, ++i, "--points");
                default -> throw new IllegalArgumentException("coverage 不认识的参数: " + args[i]);
            }
        }
        if (points < 2 || points > 100) {
            throw new IllegalArgumentException("--points 取值 2–100");
        }
        if (to != null && to <= from) {
            throw new IllegalArgumentException("--to 要大于 --from");
        }
        AppConfig config = AppConfig.load();
        out.println("配置: " + config.localFileStatus());
        try (TronNodeClient client = NodeClientFactory.create(config)) {
            return new CoverageCommand(client, out).run(from, to, points) ? 0 : 1;
        }
    }

    private static int runSchema(String[] args, PrintStream out) throws java.io.IOException {
        boolean repair = args.length == 2 && "--repair".equals(args[1]);
        if (args.length > 1 && !repair) {
            throw new IllegalArgumentException("schema 只认 --repair 一个参数");
        }
        AppConfig config = AppConfig.load();
        out.println("配置: " + config.localFileStatus());
        try (ClickHouseClient ch = new ClickHouseClient(StoreConfig.clickHouse(config))) {
            out.println("ClickHouse: " + ch.describe());
            // Flyway 在 ClickHouse 上没有锁：拿写入锁，sync、ingest 在跑时不改表，两个 schema 也不会同时迁移
            try (WriterLock lock = WriterLock.acquire(WriterLock.defaultDir(), ch.database())) {
                if (repair) {
                    int n = Schema.repair(ch);
                    out.println("✓ 去掉了 " + n + " 条失败的迁移记录。再运行 schema，会重新执行这些版本");
                    return 0;
                }
                int n = Schema.apply(ch);
                out.println(n == 0 ? "✓ 表结构已是最新，没有要执行的版本" : "✓ 执行了 " + n + " 个表结构版本");
                return 0;
            }
        }
    }

    private static int runIngest(String[] args, PrintStream out) throws InterruptedException, java.io.IOException {
        Long block = null;
        int count = 1;
        int batch = 20;
        boolean reingest = false;
        for (int i = 1; i < args.length; i++) {
            switch (args[i]) {
                case "--block" -> block = parseLong(args, ++i, "--block");
                case "--count" -> count = (int) parseLong(args, ++i, "--count");
                case "--batch" -> batch = (int) parseLong(args, ++i, "--batch");
                case "--reingest" -> reingest = true;
                default -> throw new IllegalArgumentException("ingest 不认识的参数: " + args[i]);
            }
        }
        if (count < 1 || count > 10_000) {
            throw new IllegalArgumentException("--count 取值 1–10000（每个块要 2 次请求）");
        }
        if (batch < 1 || batch > 100) {
            throw new IllegalArgumentException("--batch 取值 1–100");
        }
        AppConfig config = AppConfig.load();
        out.println("配置: " + config.localFileStatus());
        try (ClickHouseClient ch = new ClickHouseClient(StoreConfig.clickHouse(config));
             TronNodeClient client = NodeClientFactory.create(config)) {
            out.println("ClickHouse: " + ch.describe());
            if (!Schema.exists(ch)) {
                out.println("✗ 库 " + ch.database() + " 里还没有表，请先运行 schema 命令");
                return 1;
            }
            ClickHouseWriter writer = new ClickHouseWriter(ch, StoreConfig.sourceName(config));
            try (WriterLock lock = WriterLock.acquire(WriterLock.defaultDir(), ch.database())) {
                return new IngestCommand(client, writer, out).run(block, count, batch, reingest) ? 0 : 1;
            }
        }
    }

    private static int runRollup(String[] args, PrintStream out) throws java.io.IOException {
        java.time.LocalDate day = null;
        int maxDays = 31;
        for (int i = 1; i < args.length; i++) {
            switch (args[i]) {
                case "--day" -> {
                    if (++i >= args.length) {
                        throw new IllegalArgumentException("--day 后面要跟日期，如 2026-12-01");
                    }
                    try {
                        day = java.time.LocalDate.parse(args[i]);
                    } catch (java.time.format.DateTimeParseException e) {
                        throw new IllegalArgumentException("--day 的格式是 2026-12-01，实际是: " + args[i]);
                    }
                }
                case "--max-days" -> maxDays = (int) parseLong(args, ++i, "--max-days");
                default -> throw new IllegalArgumentException("rollup 不认识的参数: " + args[i]);
            }
        }
        if (maxDays < 1) {
            throw new IllegalArgumentException("--max-days 至少为 1");
        }
        AppConfig config = AppConfig.load();
        out.println("配置: " + config.localFileStatus());
        try (ClickHouseClient ch = new ClickHouseClient(StoreConfig.clickHouse(config))) {
            out.println("ClickHouse: " + ch.describe());
            try (WriterLock lock = WriterLock.acquire(WriterLock.defaultDir(), ch.database())) {
                return new RollupCommand(new DailyRollup(ch), out).run(day, maxDays) ? 0 : 1;
            }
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

                  parse              解析块：打印各类转账的数量和样例，拿去 Tronscan 核对
                    --block <块号>   最后一个要解析的块（默认最新固化块）
                    --count <数量>   连续解析多少个块（默认 1，最多 100）
                    --show <数量>    每类转账打印几条样例（默认 3）
                  capture            抓测试样例：每种交易挑一笔，存节点原始 JSON 和 Tronscan 的解析结果。
                                     目录里已有样例的种类会跳过，只补缺的
                    --block <块号>   从哪个块开始往前找（默认最新固化块）
                    --scan <数量>    最多找多少个块（默认 20）
                    --out <目录>     存到哪里（默认 src/test/resources/fixtures/real）
                    --no-tronscan    不取 Tronscan 对照数据
                    --per-kind <数量> 每种交易要几笔样例（默认 1，最多 10）
                    --all            已有样例的种类也重新抓
                  coverage           实测数据源的历史数据从哪个块开始完整（回执、内部交易）
                    --from <块号>    范围起点（默认 0）
                    --to <块号>      范围终点（默认最新固化块）
                    --points <数量>  先等距抽查几个位置（默认 20），再在「从没有到有」的两点之间二分

                  schema             建库，把表结构迁移到最新版本（已执行的版本不会再执行）
                  schema --repair    迁移失败、人工清理之后，去掉失败记录
                  ingest             取块、解析、写进 ClickHouse。已入库的块会跳过，可以放心重跑
                    --block <块号>   最后一个块（默认最新固化块）
                    --count <数量>   一共多少个块（默认 1，最多 10000，每个块 2 次请求）
                    --batch <数量>   每批几个块一起写（默认 20）
                    --reingest       先撤销这些块已有的入库再重写（换数据源后整段重灌用）
                  rollup             重算日汇总 address_daily（只算块已全部入库的天，按 UTC 划分）
                    --day <日期>     只算这一天，如 2026-12-01
                    --max-days <数量> 不指定 --day 时，一次最多算几天（默认 31）
                  sync               持续跟新块写库，空闲时按每日额度从新往旧补缺口。Ctrl-C 停（等这一批写完）
                                     默认补库里已有范围内的缺口（从库里最小的块到跟块起点）
                    --backfill-from <块号>  回填往下补到这个块（补更早的历史）
                    --no-backfill    这次不回填
                    --dry-run        只取数据、解析，不写库：检查数据源、节奏和额度
                    --max-minutes <分钟>  跑这么久后自己停

                配置: 默认值见 src/main/resources/application.properties，
                      API Key、ClickHouse 密码写在 config/local.properties（从 config/local.properties.example 复制）
                """);
    }
}
