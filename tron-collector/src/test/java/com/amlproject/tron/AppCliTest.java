package com.amlproject.tron;

import com.amlproject.tron.store.BalanceCommand;
import com.amlproject.tron.store.ClickHouseException;
import com.amlproject.tron.sync.SyncCommand;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import picocli.CommandLine;
import picocli.CommandLine.ParameterException;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.time.LocalDate;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 命令行。只测到解析参数、检查参数为止，不会走到读配置、连节点、连 ClickHouse：
 * 用 execute 跑的都是参数有错或只看帮助的情况；参数正确的只 parseArgs，不执行。
 */
class AppCliTest {

    static final String ADDRESS = "TYEwQzpP3pL756LJMw99ohEmV4ATDBy3j2";

    private record Run(int code, String out, String err) {
    }

    private static Run run(String... args) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        ByteArrayOutputStream err = new ByteArrayOutputStream();
        int code = App.execute(args, new PrintStream(out, true, StandardCharsets.UTF_8),
                new PrintStream(err, true, StandardCharsets.UTF_8));
        return new Run(code, out.toString(StandardCharsets.UTF_8), err.toString(StandardCharsets.UTF_8));
    }

    /** 只解析，返回解析出的子命令对象。 */
    @SuppressWarnings("unchecked")
    private static <T> T parse(String... args) {
        CommandLine cl = App.commandLine(new PrintStream(new ByteArrayOutputStream()),
                new PrintStream(new ByteArrayOutputStream()));
        return (T) cl.parseArgs(args).subcommand().commandSpec().userObject();
    }

    @Test
    void numbersTooBigForTheOptionAreRejectedNotWrappedAround() {
        // 4294967297 = 2^32 + 1，强转 int 会变成 1，悄悄当成 --count 1 去跑
        for (String[] args : new String[][]{{"ingest", "--count", "4294967297"}, {"rollup", "--max-days", "4294967297"},
                {"capture", "--scan", "4294967306"}}) {
            Run r = run(args);
            assertEquals(2, r.code(), String.join(" ", args) + " 应当报参数错误\n" + r);
            assertFalse(r.out().contains("配置:"), "参数错误要在读配置、连库之前拦下\n" + r);
        }
    }

    @Test
    void outOfRangeValuesStopBeforeAnythingIsLoaded() {
        for (String[] args : new String[][]{{"ingest", "--count", "0"}, {"ingest", "--batch", "101"},
                {"parse", "--show", "-1"}, {"probe", "--scan", "201"}, {"capture", "--per-kind", "11"},
                {"coverage", "--points", "1"}, {"coverage", "--from", "10", "--to", "10"}, {"rollup", "--max-days", "0"},
                {"sync", "--max-minutes", "0"}, {"sync", "--no-backfill", "--backfill-from", "5"},
                {"balance"}, {"balance", "--address", "Tabc"},
                {"balance", "--address", "TYEwQzpP3pL756LJMw99ohEmV4ATDBy3j3"},
                {"balance", "--address", ADDRESS, "--at", "2026-12-01T00:00:00Z", "--block", "5"},
                {"balance", "--address", ADDRESS, "--from", "2026-12-02"},
                {"balance", "--address", ADDRESS, "--from", "2026-12-02", "--to", "2026-12-01"},
                {"balance", "--address", ADDRESS, "--block", "5", "--to", "2026-12-01"},
                {"balance", "--address", ADDRESS, "--token", "USDC"},
                {"balance", "--check-destroyed", "--block", "5"},
                {"balance", "--address", ADDRESS, "--at", "2026-12-01T08:00:00"},
                {"balance", "--address", ADDRESS, "--at", "yesterday"}}) {
            Run r = run(args);
            assertEquals(2, r.code(), String.join(" ", args) + "\n" + r);
            assertFalse(r.out().contains("配置:"), String.join(" ", args) + "\n" + r);
            assertTrue(r.err().contains("Usage:"), "参数错误要附上这个命令的用法\n" + r);
        }
    }

    @Test
    void blockNumbersMayUseSeparatorsButNotBeNegative() {
        App.Ingest ingest = parse("ingest", "--block", "88,000,000", "--count", "5");
        assertEquals(88_000_000L, ingest.block);
        assertEquals(5, ingest.count);
        App.Coverage coverage = parse("coverage", "--from", "1_000", "--to=2000");
        assertEquals(1_000L, coverage.from);
        assertEquals(2_000L, coverage.to);

        assertThrows(ParameterException.class, () -> parse("ingest", "--block", "-5"));
        assertThrows(ParameterException.class, () -> parse("sync", "--backfill-from", "88x"));
        assertThrows(ParameterException.class, () -> parse("probe", "--block", "99999999999999999999"));
    }

    @Test
    void defaultsMatchTheHelpText() {
        App.Ingest ingest = parse("ingest");
        assertNull(ingest.block);
        assertEquals(1, ingest.count);
        assertEquals(20, ingest.batch);
        assertFalse(ingest.reingest);
        App.Capture capture = parse("capture", "--no-tronscan");
        assertEquals(Path.of("src", "test", "resources", "fixtures", "real"), capture.dir);
        assertTrue(capture.noTronscan);
        App.Rollup rollup = parse("rollup", "--day", "2026-12-01");
        assertEquals(LocalDate.of(2026, 12, 1), rollup.day);
        assertEquals(31, rollup.maxDays);
        assertTrue(((App.SchemaCommand) parse("schema", "--repair")).repair);
    }

    @Test
    void syncOptions() {
        App.Sync sync = parse("sync", "--dry-run", "--backfill-from", "88,000,000", "--max-minutes", "3");
        SyncCommand.Options o = sync.options();
        assertTrue(o.dryRun());
        assertEquals(88_000_000, o.backfillFrom());
        assertEquals(3L, o.maxMinutes());

        SyncCommand.Options plain = ((App.Sync) parse("sync")).options();
        assertFalse(plain.dryRun());
        assertEquals(-1, plain.backfillFrom(), "没给 --backfill-from：用配置");
        assertFalse(plain.noBackfill());
        assertNull(plain.maxMinutes());

        assertThrows(ParameterException.class, () -> ((App.Sync) parse("sync", "--no-backfill", "--backfill-from", "5")).options());
        assertThrows(ParameterException.class, () -> parse("sync", "--backfill-last", "5"), "相对窗口已删掉，只能给绝对块号");
        assertThrows(ParameterException.class, () -> parse("sync", "--backfill-from"));
        assertThrows(ParameterException.class, () -> parse("sync", "--fast"));
    }

    @Test
    void balanceOptions() {
        App.Balance at = parse("balance", "--address", ADDRESS, "--at", "2026-12-01T08:00:00+08:00");
        BalanceCommand.Options o = at.options();
        assertEquals(ADDRESS, o.address());
        assertEquals(Instant.parse("2026-12-01T00:00:00Z"), o.at(), "带时区的时间换成 UTC 时刻");
        assertNull(o.block());

        BalanceCommand.Options block = ((App.Balance) parse("balance", "--address", ADDRESS, "--block", "88,460,767"))
                .options();
        assertEquals(88_460_767L, block.block());
        assertNull(block.at());

        BalanceCommand.Options daily = ((App.Balance) parse("balance", "--address", ADDRESS, "--token", "usdt",
                "--from", "2026-11-01", "--to=2026-11-30")).options();
        assertEquals(LocalDate.of(2026, 11, 1), daily.from());
        assertEquals(LocalDate.of(2026, 11, 30), daily.to());

        BalanceCommand.Options latest = ((App.Balance) parse("balance", "--address", ADDRESS)).options();
        assertNull(latest.at());
        assertNull(latest.block());
        assertNull(latest.from());
        assertFalse(latest.checkDestroyed());

        BalanceCommand.Options check = ((App.Balance) parse("balance", "--check-destroyed")).options();
        assertTrue(check.checkDestroyed());
        assertNull(check.address());
    }

    @Test
    void misspelledRepeatedOrStrayArgumentsAreErrors() {
        for (String[] args : new String[][]{{"ingest", "--blok", "5"}, {"ingest", "--count", "1", "--count", "2"},
                {"schema", "--repair", "now"}, {"sync", "--dry-run", "false"}, {"capture", "--out", "--all"},
                {"ingets"}}) {
            Run r = run(args);
            assertEquals(2, r.code(), String.join(" ", args) + "\n" + r);
            assertFalse(r.out().contains("配置:"), String.join(" ", args) + "\n" + r);
        }
    }

    @Test
    void argumentsStartingWithAtAreNotReadFromFiles(@TempDir Path dir) throws IOException {
        // picocli 默认把 @文件 展开成文件里的参数；关掉以后它只是一个不认识的参数
        Path file = Files.writeString(dir.resolve("args.txt"), "--help");
        Run r = run("probe", "@" + file);
        assertEquals(2, r.code(), r.toString());
        assertFalse(r.out().contains("--scan"), "不应把文件里的 --help 当参数执行\n" + r);
    }

    @Test
    void helpListsEveryCommandAndEachCommandsOptions() {
        Run top = run();
        assertEquals(0, top.code());
        for (String command : new String[]{"probe", "parse", "capture", "coverage", "schema", "ingest", "rollup",
                "sync", "balance", "help"}) {
            assertTrue(top.out().contains("  " + command + " "), "缺命令 " + command + "\n" + top.out());
        }
        assertEquals(top.out(), run("--help").out());

        Run sync = run("sync", "--help");
        assertEquals(0, sync.code());
        for (String option : new String[]{"--backfill-from", "--no-backfill", "--dry-run", "--max-minutes"}) {
            assertTrue(sync.out().contains(option), option + "\n" + sync.out());
        }
        assertTrue(run("ingest", "--help").out().contains("默认 20"), "默认值从注解填进帮助");
        assertEquals(sync.out(), run("help", "sync").out());
    }

    @Test
    void failuresWhileRunningMapToExitCodes() throws Exception {
        PrintStream err = new PrintStream(new ByteArrayOutputStream(), true, StandardCharsets.UTF_8);
        assertEquals(1, App.exitCode(new ClickHouseException("连不上", 0), err), "连不上、服务器报错：运行失败");
        assertEquals(2, App.exitCode(new IllegalArgumentException("clickhouse.url 格式不对"), err), "配置错误");
        assertEquals(2, App.exitCode(new IllegalStateException("capture 只支持 HTTP 节点"), err));
        assertEquals(1, App.exitCode(new IOException("disk full"), err));
        assertEquals(1, App.exitCode(new InterruptedException(), err));
        assertTrue(Thread.interrupted(), "要恢复中断标志（顺手清掉，免得影响别的测试）");
        RuntimeException bug = new NullPointerException("bug");
        assertSame(bug, assertThrows(NullPointerException.class, () -> App.exitCode(bug, err)),
                "程序的 bug 原样抛出，让 picocli 打印调用栈");
    }
}
