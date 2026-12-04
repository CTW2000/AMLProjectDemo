package com.amlproject.tron;

import com.amlproject.tron.capture.CaptureCommand;
import com.amlproject.tron.capture.TronscanClient;
import com.amlproject.tron.config.AppConfig;
import com.amlproject.tron.extract.ParseCommand;
import com.amlproject.tron.node.GrpcTronNodeClient;
import com.amlproject.tron.node.HttpTronNodeClient;
import com.amlproject.tron.node.NodeClientFactory;
import com.amlproject.tron.node.TronNodeClient;
import com.amlproject.tron.probe.CoverageCommand;
import com.amlproject.tron.probe.ProbeCommand;
import com.amlproject.tron.address.TronAddress;
import com.amlproject.tron.store.BalanceCommand;
import com.amlproject.tron.store.ClickHouseClient;
import com.amlproject.tron.store.ClickHouseException;
import com.amlproject.tron.store.ClickHouseWriter;
import com.amlproject.tron.store.CompareSourcesCommand;
import com.amlproject.tron.store.DailyRollup;
import com.amlproject.tron.store.IngestCommand;
import com.amlproject.tron.store.RollupCommand;
import com.amlproject.tron.store.Schema;
import com.amlproject.tron.store.StoreConfig;
import com.amlproject.tron.store.TokenBalances;
import com.amlproject.tron.extract.BlockExtractor;
import com.amlproject.tron.store.RefreshCommand;
import com.amlproject.tron.store.WriterLock;
import com.amlproject.tron.sync.SyncCommand;
import picocli.CommandLine;
import picocli.CommandLine.Command;
import picocli.CommandLine.Mixin;
import picocli.CommandLine.Model.CommandSpec;
import picocli.CommandLine.Option;
import picocli.CommandLine.ParameterException;
import picocli.CommandLine.ParentCommand;
import picocli.CommandLine.Spec;

import java.io.IOException;
import java.io.OutputStreamWriter;
import java.io.PrintStream;
import java.io.PrintWriter;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Instant;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.format.DateTimeParseException;
import java.util.List;
import java.util.concurrent.Callable;

/**
 * 命令行入口。参数解析交给 picocli：子命令和参数用注解声明，数字换算、拼错的参数名、重复给的参数由它检查，
 * 帮助也由它按注解生成，所以加参数只改注解，不用再同步一份手写的帮助。
 *
 * <pre>
 *   java -jar target/tron-collector.jar                       列出所有命令
 *   java -jar target/tron-collector.jar &lt;命令&gt; --help         这个命令的参数
 *   java -jar target/tron-collector.jar probe                 体检：连节点、取最新固化块和回执
 *   java -jar target/tron-collector.jar parse --block N --count 5 --show 3
 *   java -jar target/tron-collector.jar capture --scan 20     抓真实交易样例 + Tronscan 对照数据，存进测试目录
 *   java -jar target/tron-collector.jar coverage              实测数据源的回执、内部交易从哪个块开始有
 *   java -jar target/tron-collector.jar schema                在 ClickHouse 里建库，把表结构迁移到最新版本
 *   java -jar target/tron-collector.jar ingest --count 20     取最新 20 个固化块，解析后写进 ClickHouse
 *   java -jar target/tron-collector.jar rollup                重算已写全的天的日汇总
 *   java -jar target/tron-collector.jar sync                  持续跟新块写库，空闲时按额度回填（阶段 3）
 *   java -jar target/tron-collector.jar balance --address T…  按地址查 USDT 余额（只用库里的流水，数据不全就拒绝）
 *   java -jar target/tron-collector.jar compare-sources --latest 20   同一批块用 HTTP 和 gRPC 各取一遍，逐字段比对
 * </pre>
 *
 * <p>退出码：0 成功；1 运行失败（连不上、数据不对、写文件失败）；2 参数或配置错误。
 * 取值范围这类规矩在各命令 call() 的开头检查，在读配置、连节点之前；不合规矩时抛 {@link ParameterException}，
 * 和 picocli 自己查出的参数错误一样：打印错误和用法，退出码 2。
 */
@Command(name = "tron-collector",
        description = "AML 第一层：从 TRON 节点取块，解析后写进 ClickHouse",
        synopsisSubcommandLabel = "<命令>",
        subcommands = {App.Probe.class, App.Parse.class, App.Capture.class, App.Coverage.class, App.SchemaCommand.class,
                App.Ingest.class, App.Refresh.class, App.Rollup.class, App.Sync.class, App.Balance.class,
                App.CompareSources.class, CommandLine.HelpCommand.class},
        footer = {"", "每个命令的参数: java -jar target/tron-collector.jar <命令> --help",
                "配置: 默认值在 src/main/resources/application.properties；",
                "      Key、密码写在 config/local.properties（照着 .example 复制一份）"})
public final class App implements Runnable {

    private final PrintStream out;

    @Spec
    CommandSpec spec;

    @Mixin
    HelpOption help;

    private App(PrintStream out) {
        this.out = out;
    }

    public static void main(String[] args) {
        System.exit(execute(args, new PrintStream(System.out, true, StandardCharsets.UTF_8),
                new PrintStream(System.err, true, StandardCharsets.UTF_8)));
    }

    /** 解析参数、执行命令，返回退出码。命令的输出写到 out；参数错误和运行出错的「错误: …」写到 err。 */
    static int execute(String[] args, PrintStream out, PrintStream err) {
        return commandLine(out, err).execute(args);
    }

    static CommandLine commandLine(PrintStream out, PrintStream err) {
        CommandLine cl = new CommandLine(new App(out));
        cl.setOut(new PrintWriter(new OutputStreamWriter(out, StandardCharsets.UTF_8), true));
        cl.setErr(new PrintWriter(new OutputStreamWriter(err, StandardCharsets.UTF_8), true));
        // picocli 默认把 @文件名 展开成文件里写的参数。我们用不到，关掉：免得一个以 @ 开头的值被当成文件去读
        cl.setExpandAtFiles(false);
        cl.setExecutionExceptionHandler((e, c, parsed) -> exitCode(e, err));
        cl.getSubcommands().get("help").getCommandSpec().usageMessage()
                .header("显示某个命令的用法，如 help sync");   // 命令列表里显示的是 header，没有才用 description
        cl.setUsageHelpLongOptionsMaxWidth(24);              // --backfill-from=<block> 这样的长参数和说明排在一行
        return cl;
    }

    /**
     * 命令运行中抛出的异常 → 退出码，并打印一行「错误: …」。参数错误不经过这里。
     * 不认识的异常（多半是程序的 bug）原样抛出：picocli 打印调用栈，退出码 1。
     */
    static int exitCode(Exception e, PrintStream err) throws Exception {
        switch (e) {
            case ClickHouseException ch -> {
                err.println("错误: " + ch.getMessage());
                return 1;
            }
            case IllegalArgumentException bad -> {
                err.println("错误: " + bad.getMessage());
                return 2;
            }
            case IllegalStateException bad -> {
                err.println("错误: " + bad.getMessage());
                return 2;
            }
            case IOException io -> {
                err.println("错误: 写文件或访问网络失败: " + io);
                return 1;
            }
            case InterruptedException interrupted -> {
                Thread.currentThread().interrupt();
                return 1;
            }
            default -> throw e;
        }
    }

    /** 不带命令：列出所有命令。 */
    @Override
    public void run() {
        spec.commandLine().usage(spec.commandLine().getOut());
    }

    /** 每个命令都有的 -h / --help。 */
    static final class HelpOption {
        @Option(names = {"-h", "--help"}, usageHelp = true, description = "显示这个命令的用法")
        boolean help;
    }

    /** 块号：可以写成 88000000、88_000_000 或 88,000,000；不能为负。 */
    static final class BlockNumber implements CommandLine.ITypeConverter<Long> {
        @Override
        public Long convert(String value) {
            long n;
            try {
                n = Long.parseLong(value.replace("_", "").replace(",", ""));
            } catch (NumberFormatException e) {
                throw new CommandLine.TypeConversionException("'" + value + "' 不是块号");
            }
            if (n < 0) {
                throw new CommandLine.TypeConversionException("块号不能为负数: " + value);
            }
            return n;
        }
    }

    /** 时刻：必须带时区，如 2026-12-01T00:00:00Z 或 2026-12-01T08:00:00+08:00（同一时刻）。不带时区的时间有歧义，不收。 */
    static final class TimePoint implements CommandLine.ITypeConverter<Instant> {
        @Override
        public Instant convert(String value) {
            try {
                return OffsetDateTime.parse(value).toInstant();
            } catch (DateTimeParseException e) {
                throw new CommandLine.TypeConversionException("'" + value
                        + "' 不是带时区的时间，要写成 2026-12-01T00:00:00Z 或 2026-12-01T08:00:00+08:00");
            }
        }
    }

    /** 各命令共用：输出、参数检查、读配置。 */
    abstract static class Base implements Callable<Integer> {
        @ParentCommand
        App app;

        @Spec
        CommandSpec spec;

        @Mixin
        HelpOption help;

        PrintStream out() {
            return app.out;
        }

        /** 参数不合规矩：和 picocli 查出的参数错误一样处理（打印错误和用法，退出码 2）。 */
        void require(boolean ok, String message) {
            if (!ok) {
                throw new ParameterException(spec.commandLine(), message);
            }
        }

        AppConfig loadConfig() {
            AppConfig config = AppConfig.load();
            out().println("配置: " + config.localFileStatus());
            return config;
        }
    }

    @Command(name = "probe", sortOptions = false,
            description = "体检：连节点，取最新固化块、回执，检查批量接口和内部交易")
    static final class Probe extends Base {
        @Option(names = "--block", paramLabel = "<block>", converter = BlockNumber.class,
                description = "指定要检查的块（默认最新固化块）")
        Long block;

        @Option(names = "--scan", paramLabel = "<n>", defaultValue = "10",
                description = "检查内部交易时扫描多少个块（默认 ${DEFAULT-VALUE}，最多 200，每个块 1 次请求）")
        int scan;

        @Override
        public Integer call() {
            require(scan >= 1 && scan <= 200, "--scan 取值 1–200（每个块要 1 次请求）");
            AppConfig config = loadConfig();
            if (config.getOptionalString("node.http.api-key") == null
                    && config.getString("node.http.solidity-node-url").contains("trongrid.io")) {
                out().println("⚠ 没有配置 API Key。TronGrid 对匿名请求严格限流（实测：取回执的请求全部返回 429），");
                out().println("  体检会很慢且第 3、5 项基本会失败。请先在 config/local.properties 的 node.http.api-key= 后面填上 Key。");
            }
            try (TronNodeClient client = NodeClientFactory.create(config)) {
                return new ProbeCommand(client, out()).run(block, scan) ? 0 : 1;
            }
        }
    }

    @Command(name = "parse", sortOptions = false,
            description = "解析块：打印各类转账的数量和样例，拿去 Tronscan 核对")
    static final class Parse extends Base {
        @Option(names = "--block", paramLabel = "<block>", converter = BlockNumber.class,
                description = "最后一个要解析的块（默认最新固化块）")
        Long block;

        @Option(names = "--count", paramLabel = "<n>", defaultValue = "1",
                description = "连续解析多少个块（默认 ${DEFAULT-VALUE}，最多 100）")
        int count;

        @Option(names = "--show", paramLabel = "<n>", defaultValue = "3",
                description = "每类转账打印几条样例（默认 ${DEFAULT-VALUE}）")
        int show;

        @Override
        public Integer call() {
            require(count >= 1 && count <= 100, "--count 取值 1–100（每个块要 2 次请求）");
            require(show >= 0, "--show 不能为负数");
            AppConfig config = loadConfig();
            try (TronNodeClient client = NodeClientFactory.create(config)) {
                return new ParseCommand(client, out()).run(block, count, show) ? 0 : 1;
            }
        }
    }

    @Command(name = "capture", sortOptions = false,
            description = {"抓测试样例：每种交易挑一笔，存节点原始 JSON 和 Tronscan 的解析结果。",
                    "目录里已有样例的种类会跳过，只补缺的"})
    static final class Capture extends Base {
        @Option(names = "--block", paramLabel = "<block>", converter = BlockNumber.class,
                description = "从哪个块开始往前找（默认最新固化块）")
        Long block;

        @Option(names = "--scan", paramLabel = "<n>", defaultValue = "20",
                description = "最多找多少个块（默认 ${DEFAULT-VALUE}，最多 200）")
        int scan;

        @Option(names = "--out", paramLabel = "<dir>", defaultValue = "src/test/resources/fixtures/real",
                description = "存到哪里（默认 ${DEFAULT-VALUE}）")
        Path dir;

        @Option(names = "--no-tronscan", description = "不取 Tronscan 对照数据")
        boolean noTronscan;

        @Option(names = "--per-kind", paramLabel = "<n>", defaultValue = "1",
                description = "每种交易要几笔样例（默认 ${DEFAULT-VALUE}，最多 10）")
        int perKind;

        @Option(names = "--all", description = "已有样例的种类也重新抓")
        boolean all;

        @Override
        public Integer call() throws IOException, InterruptedException {
            require(scan >= 1 && scan <= 200, "--scan 取值 1–200（每个块要 2 次请求）");
            require(perKind >= 1 && perKind <= 10, "--per-kind 取值 1–10");
            AppConfig config = loadConfig();
            try (TronNodeClient client = NodeClientFactory.create(config)) {
                if (!(client instanceof HttpTronNodeClient http)) {
                    throw new IllegalStateException("capture 只支持 HTTP 节点（node.type=http）");
                }
                TronscanClient tronscan = noTronscan ? null
                        : new TronscanClient(config.getString("tronscan.base-url"),
                                config.getOptionalString("tronscan.api-key"));
                try {
                    return new CaptureCommand(http, tronscan, out(), dir).run(block, scan, all, perKind) ? 0 : 1;
                } finally {
                    if (tronscan != null) {
                        tronscan.close();
                    }
                }
            }
        }
    }

    @Command(name = "coverage", sortOptions = false,
            description = "实测数据源的历史数据从哪个块开始完整（回执、内部交易）")
    static final class Coverage extends Base {
        @Option(names = "--from", paramLabel = "<block>", converter = BlockNumber.class, defaultValue = "0",
                description = "范围起点（默认 ${DEFAULT-VALUE}）")
        long from;

        @Option(names = "--to", paramLabel = "<block>", converter = BlockNumber.class,
                description = "范围终点（默认最新固化块）")
        Long to;

        @Option(names = "--points", paramLabel = "<n>", defaultValue = "20",
                description = "先等距抽查几个位置（默认 ${DEFAULT-VALUE}，2–100），再在「从没有到有」的两点之间二分")
        int points;

        @Override
        public Integer call() {
            require(points >= 2 && points <= 100, "--points 取值 2–100");
            require(to == null || to > from, "--to 要大于 --from");
            AppConfig config = loadConfig();
            try (TronNodeClient client = NodeClientFactory.create(config)) {
                return new CoverageCommand(client, out()).run(from, to, points) ? 0 : 1;
            }
        }
    }

    @Command(name = "schema", sortOptions = false,
            description = "建库，把表结构迁移到最新版本（已执行的版本不会再执行）")
    static final class SchemaCommand extends Base {
        @Option(names = "--repair", description = "迁移失败、人工清理之后，去掉失败记录")
        boolean repair;

        @Override
        public Integer call() throws IOException {
            AppConfig config = loadConfig();
            try (ClickHouseClient ch = new ClickHouseClient(StoreConfig.clickHouse(config))) {
                out().println("ClickHouse: " + ch.describe());
                // Flyway 在 ClickHouse 上没有锁：拿写入锁，sync、ingest 在跑时不改表，两个 schema 也不会同时迁移
                try (WriterLock lock = WriterLock.acquire(WriterLock.defaultDir(), ch.database())) {
                    if (repair) {
                        int n = Schema.repair(ch);
                        out().println(n == 0 ? "✓ 没有失败的迁移记录，不用修"
                                : "✓ 去掉了 " + n + " 条失败的迁移记录。再运行 schema，会重新执行这些版本");
                        return 0;
                    }
                    int n = Schema.apply(ch);
                    out().println(n == 0 ? "✓ 表结构已是最新，没有要执行的版本" : "✓ 执行了 " + n + " 个表结构版本");
                    return 0;
                }
            }
        }
    }

    @Command(name = "ingest", sortOptions = false,
            description = "取块、解析、写进 ClickHouse。已入库的块会跳过，可以放心重跑")
    static final class Ingest extends Base {
        @Option(names = "--block", paramLabel = "<block>", converter = BlockNumber.class,
                description = "最后一个块（默认最新固化块）")
        Long block;

        @Option(names = "--count", paramLabel = "<n>", defaultValue = "1",
                description = "一共多少个块（默认 ${DEFAULT-VALUE}，最多 10000，每个块 2 次请求）")
        int count;

        @Option(names = "--batch", paramLabel = "<n>", defaultValue = "20",
                description = "每批几个块一起写（默认 ${DEFAULT-VALUE}，最多 100）")
        int batch;

        @Option(names = "--reingest", description = "先撤销这些块已有的入库再重写（换数据源后整段重灌用）")
        boolean reingest;

        @Override
        public Integer call() throws IOException, InterruptedException {
            require(count >= 1 && count <= 10_000, "--count 取值 1–10000（每个块要 2 次请求）");
            require(batch >= 1 && batch <= 100, "--batch 取值 1–100");
            AppConfig config = loadConfig();
            try (ClickHouseClient ch = new ClickHouseClient(StoreConfig.clickHouse(config));
                 TronNodeClient client = NodeClientFactory.create(config)) {
                out().println("ClickHouse: " + ch.describe());
                if (!Schema.exists(ch)) {
                    out().println("✗ 库 " + ch.database() + " 里还没有表，请先运行 schema 命令");
                    return 1;
                }
                ClickHouseWriter writer = new ClickHouseWriter(ch, StoreConfig.sourceName(config));
                try (WriterLock lock = WriterLock.acquire(WriterLock.defaultDir(), ch.database())) {
                    return new IngestCommand(client, writer, out()).run(block, count, batch, reingest) ? 0 : 1;
                }
            }
        }
    }

    @Command(name = "refresh", sortOptions = false,
            description = {"解析规则升级后，把按旧规则写的块撤销提交、删掉旧明细，回填会按新规则重写",
                    "要先停 sync；先用 --dry-run 看看有多少",
                    "库里的块全都过时、又没给 --from/--to 时，整表清空（TRUNCATE），不按段删"})
    static final class Refresh extends Base {
        @Option(names = "--below-version", paramLabel = "<n>",
                description = "撤销解析版本低于它的块（默认当前程序的版本 ${DEFAULT-VALUE}）")
        int belowVersion = BlockExtractor.VERSION;

        @Option(names = "--from", paramLabel = "<block>", converter = BlockNumber.class, defaultValue = "0",
                description = "只看这个块号及以后的（默认 ${DEFAULT-VALUE}）")
        long from;

        @Option(names = "--to", paramLabel = "<block>", converter = BlockNumber.class,
                description = "只看这个块号及以前的（默认到库里最新的块）")
        Long to;

        @Option(names = "--dry-run", description = "只列出有多少块、哪几段，不删")
        boolean dryRun;

        @Override
        public Integer call() throws IOException {
            require(to == null || to >= from, "--to 不能小于 --from");
            AppConfig config = loadConfig();
            try (ClickHouseClient ch = new ClickHouseClient(StoreConfig.clickHouse(config))) {
                out().println("ClickHouse: " + ch.describe());
                if (!Schema.exists(ch)) {
                    out().println("✗ 库 " + ch.database() + " 里还没有表，请先运行 schema 命令");
                    return 1;
                }
                ClickHouseWriter writer = new ClickHouseWriter(ch, StoreConfig.sourceName(config));
                try (WriterLock lock = WriterLock.acquire(WriterLock.defaultDir(), ch.database())) {
                    new RefreshCommand(writer, out()).run(belowVersion, from, to, dryRun);
                    return 0;
                }
            }
        }
    }

    @Command(name = "rollup", sortOptions = false,
            description = "重算日汇总 address_daily（只算块已全部入库的天，按 UTC 划分）")
    static final class Rollup extends Base {
        @Option(names = "--day", paramLabel = "<date>", description = "只算这一天，如 2026-12-01")
        LocalDate day;

        @Option(names = "--max-days", paramLabel = "<n>", defaultValue = "31",
                description = "不指定 --day 时，一次最多算几天（默认 ${DEFAULT-VALUE}）")
        int maxDays;

        @Override
        public Integer call() throws IOException {
            require(maxDays >= 1, "--max-days 至少为 1");
            AppConfig config = loadConfig();
            try (ClickHouseClient ch = new ClickHouseClient(StoreConfig.clickHouse(config))) {
                out().println("ClickHouse: " + ch.describe());
                try (WriterLock lock = WriterLock.acquire(WriterLock.defaultDir(), ch.database())) {
                    return new RollupCommand(new DailyRollup(ch), out()).run(day, maxDays) ? 0 : 1;
                }
            }
        }
    }

    @Command(name = "sync", sortOptions = false,
            description = {"持续跟新块写库，空闲时按每日额度从新往旧补缺口",
                    "Ctrl-C 停（等这一批写完）",
                    "默认补库里已有范围内的缺口（从库里最小的块到跟块起点）"})
    static final class Sync extends Base {
        @Option(names = "--backfill-from", paramLabel = "<block>", converter = BlockNumber.class,
                description = "回填往下补到这个块（补更早的历史；覆盖配置 sync.backfill.from-block）")
        Long backfillFrom;

        @Option(names = "--no-backfill", description = "这次不回填")
        boolean noBackfill;

        @Option(names = "--dry-run", description = "只取数据、解析，不写库：检查数据源、节奏和额度")
        boolean dryRun;

        @Option(names = "--max-minutes", paramLabel = "<minutes>", description = "跑这么久后自己停")
        Long maxMinutes;

        SyncCommand.Options options() {
            require(!(noBackfill && backfillFrom != null), "--no-backfill 和 --backfill-from 只能用一个");
            require(maxMinutes == null || maxMinutes >= 1, "--max-minutes 至少 1");
            return new SyncCommand.Options(dryRun, backfillFrom == null ? -1 : backfillFrom, noBackfill, maxMinutes);
        }

        @Override
        public Integer call() throws IOException {
            return SyncCommand.run(options(), out());
        }
    }

    @Command(name = "balance", sortOptions = false,
            description = {"按地址查 USDT 余额：只用库里的流水，从 USDT 上线起缺一个块就拒绝",
                    "不给 --at/--block/--from 时查库里最新的块；--check-destroyed 做销毁对账",
                    "只读，可以和 sync 同时跑"})
    static final class Balance extends Base {
        @Option(names = "--address", paramLabel = "<addr>", description = "地址（T 开头）")
        String address;

        @Option(names = "--token", paramLabel = "<symbol>", defaultValue = "USDT",
                description = "代币（默认 ${DEFAULT-VALUE}；目前只支持 USDT）")
        String token;

        @Option(names = "--at", paramLabel = "<time>", converter = TimePoint.class,
                description = "这一刻的余额，如 2026-12-01T00:00:00Z")
        Instant at;

        @Option(names = "--block", paramLabel = "<block>", converter = BlockNumber.class,
                description = "这个块执行完之后的余额")
        Long block;

        @Option(names = "--from", paramLabel = "<date>", description = "每天收盘余额：从这天起（UTC）")
        LocalDate from;

        @Option(names = "--to", paramLabel = "<date>", description = "每天收盘余额：到这天（UTC，含）")
        LocalDate to;

        @Option(names = "--check-destroyed", description = "销毁对账：每条黑名单销毁的金额要等于算出的余额")
        boolean checkDestroyed;

        BalanceCommand.Options options() {
            // 每种代币上线前要先过对账（文档「USDT 余额历史」第 4 步），所以先只开 USDT
            require("USDT".equalsIgnoreCase(token), "目前只支持 USDT：别的代币要先逐个核实哪些余额变动不发 Transfer");
            require(address == null || TronAddress.isValidBase58(address), "--address 不是合法的 TRON 地址: " + address);
            int modes = (at != null ? 1 : 0) + (block != null ? 1 : 0) + (from != null || to != null ? 1 : 0);
            if (checkDestroyed) {
                require(modes == 0, "--check-destroyed 不能和 --at、--block、--from、--to 一起用");
            } else {
                require(address != null, "要给 --address（或者用 --check-destroyed 做销毁对账）");
                require(modes <= 1, "--at、--block、--from/--to 只能用一种");
                require((from == null) == (to == null), "--from 和 --to 要一起给");
                require(from == null || !from.isAfter(to), "--from 不能晚于 --to");
            }
            return new BalanceCommand.Options(address, at, block, from, to, checkDestroyed);
        }

        @Override
        public Integer call() {
            BalanceCommand.Options o = options();
            AppConfig config = loadConfig();
            try (ClickHouseClient ch = new ClickHouseClient(StoreConfig.clickHouse(config))) {
                out().println("ClickHouse: " + ch.describe());
                return new BalanceCommand(new TokenBalances(ch, TokenBalances.USDT), out()).run(o) ? 0 : 1;
            }
        }
    }

    @Command(name = "compare-sources", sortOptions = false,
            description = {"换传输方式前的比对：同一批块用 HTTP（node.http.*）和 gRPC（node.grpc.*）各取一遍，",
                    "逐字段比 JSON 原文、解析结果和要写库的每一行。只读，不写库。全部一致退出码 0"})
    static final class CompareSources extends Base {
        @Option(names = "--blocks", paramLabel = "<list>", split = ",",
                description = "指定块，逗号分隔，可以写区间：88000000,88000010-88000019")
        List<String> blocks;

        @Option(names = "--latest", paramLabel = "<n>", defaultValue = "0",
                description = "再加上最新的 n 个固化块")
        int latest;

        @Option(names = "--random", paramLabel = "<n>", defaultValue = "0",
                description = "再加上 n 个随机块，均匀分布在 [--from, --to]")
        int random;

        @Option(names = "--from", paramLabel = "<block>", converter = BlockNumber.class, defaultValue = "1",
                description = "随机块的下界（默认 ${DEFAULT-VALUE}）")
        long from;

        @Option(names = "--to", paramLabel = "<block>", converter = BlockNumber.class,
                description = "随机块的上界（默认两边共同的最新固化块）")
        Long to;

        @Option(names = "--seed", paramLabel = "<n>", defaultValue = "1",
                description = "随机种子，同一个种子抽到同一批块（默认 ${DEFAULT-VALUE}）")
        long seed;

        @Option(names = "--pause-ms", paramLabel = "<ms>", defaultValue = "100",
                description = "两个块之间歇多久，别和回填抢硬盘（默认 ${DEFAULT-VALUE}）")
        long pauseMs;

        @Option(names = "--save", paramLabel = "<dir>",
                description = "把两边的原始数据存到这个目录（HTTP 的 JSON、gRPC 的 protobuf），做测试样例用")
        Path save;

        @Override
        public Integer call() throws IOException, InterruptedException {
            require(latest >= 0 && latest <= 2000, "--latest 取值 0–2000");
            require(random >= 0 && random <= 2000, "--random 取值 0–2000");
            require(pauseMs >= 0 && pauseMs <= 60_000, "--pause-ms 取值 0–60000");
            require(to == null || to >= from, "--to 不能小于 --from");
            java.util.TreeSet<Long> picked = new java.util.TreeSet<>();
            for (String item : blocks == null ? List.<String>of() : blocks) {
                String[] ends = item.trim().split("-", -1);
                require(ends.length <= 2, "--blocks 里的 '" + item + "' 看不懂，写成 88000000 或 88000010-88000019");
                long a;
                long b;
                try {
                    a = new BlockNumber().convert(ends[0].trim());
                    b = ends.length == 2 ? new BlockNumber().convert(ends[1].trim()) : a;
                } catch (CommandLine.TypeConversionException e) {
                    throw new ParameterException(spec.commandLine(), "--blocks: " + e.getMessage());
                }
                require(b >= a && b - a < 2000, "--blocks 的区间 '" + item + "' 要从小到大，且不超过 2000 个块");
                for (long n = a; n <= b; n++) {
                    picked.add(n);
                }
            }
            require(!picked.isEmpty() || latest > 0 || random > 0, "至少给一个 --blocks、--latest 或 --random");
            AppConfig config = loadConfig();
            try (HttpTronNodeClient http = NodeClientFactory.http(config);
                 GrpcTronNodeClient grpc = NodeClientFactory.grpc(config)) {
                CompareSourcesCommand cmd = new CompareSourcesCommand(http, grpc, out(), save,
                        java.time.Duration.ofMillis(pauseMs));
                long head = (latest > 0 || random > 0) ? cmd.latestCommonBlock() : -1;
                for (long n = Math.max(0, head - latest + 1); latest > 0 && n <= head; n++) {
                    picked.add(n);
                }
                if (random > 0) {
                    long hi = to == null ? head : Math.min(to, head);
                    require(hi >= from, "随机块的范围是空的：--from " + from + " 大于上界 " + hi);
                    java.util.Random rnd = new java.util.Random(seed);
                    for (int i = 0; i < random; i++) {
                        picked.add(from + (long) (rnd.nextDouble() * (hi - from + 1)));
                    }
                }
                require(picked.size() <= 2000, "一次最多比 2000 个块，现在是 " + picked.size());
                return cmd.run(List.copyOf(picked)) ? 0 : 1;
            }
        }
    }
}
