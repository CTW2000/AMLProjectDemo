package com.amlproject.tron.store;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 同一个库同时只能有一个写入进程。两个写入者同时写同一个块，一个清残留后崩溃、另一个照常提交，
 * 会留下「已提交、明细却是空的」块，而且之后永远被跳过（阶段 2 文档第 5 节的实验）。
 */
class WriterLockTest {

    @Test
    void secondWriterInTheSameProcessIsRefused(@TempDir Path dir) throws Exception {
        try (WriterLock first = WriterLock.acquire(dir, "tron")) {
            IllegalStateException e = assertThrows(IllegalStateException.class, () -> WriterLock.acquire(dir, "tron"));
            assertTrue(e.getMessage().contains("tron"), e.getMessage());
        }
        WriterLock.acquire(dir, "tron").close();   // 放开以后可以再拿
    }

    @Test
    void differentDatabasesDoNotBlockEachOther(@TempDir Path dir) throws Exception {
        try (WriterLock a = WriterLock.acquire(dir, "tron"); WriterLock b = WriterLock.acquire(dir, "tron_test")) {
            assertTrue(a != b);
        }
    }

    /** 另一个进程拿着锁时被拒绝；那个进程被强行杀掉后（模拟崩溃），锁由操作系统放开，不会留下死锁。 */
    @Test
    void lockHeldByAnotherProcessIsRefusedAndFreedWhenItDies(@TempDir Path dir) throws Exception {
        String java = Path.of(System.getProperty("java.home"), "bin", "java").toString();
        Process child = new ProcessBuilder(java, "-cp", System.getProperty("java.class.path"),
                HoldLock.class.getName(), dir.toString(), "tron").redirectErrorStream(true).start();
        try {
            BufferedReader r = new BufferedReader(new InputStreamReader(child.getInputStream(), StandardCharsets.UTF_8));
            StringBuilder seen = new StringBuilder();
            String line;
            while ((line = r.readLine()) != null && !line.equals("LOCKED")) {
                seen.append(line).append('\n');   // 跳过 JVM 自己打印的提示行
            }
            assertEquals("LOCKED", line, "子进程没拿到锁，它的输出：\n" + seen);
            assertThrows(IllegalStateException.class, () -> WriterLock.acquire(dir, "tron"));
        } finally {
            child.destroyForcibly();
            assertTrue(child.waitFor(10, TimeUnit.SECONDS));
        }
        WriterLock.acquire(dir, "tron").close();
    }

    /** 子进程：拿锁，打印 LOCKED，然后一直等着被杀。 */
    public static final class HoldLock {
        public static void main(String[] args) throws Exception {
            WriterLock lock = WriterLock.acquire(Path.of(args[0]), args[1]);
            System.out.println("LOCKED");
            System.out.flush();
            Thread.sleep(60_000);
            lock.close();
        }
    }
}
