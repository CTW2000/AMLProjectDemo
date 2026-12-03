package com.amlproject.tron.store;

import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.channels.OverlappingFileLockException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;

/**
 * 同一个库同时只允许一个写入进程（ingest、rollup，以及阶段 3 的 sync）。
 *
 * <p>为什么需要：{@link ClickHouseWriter} 的「先清残留、再写明细、最后提交」只在单个写入者下成立。
 * 两个进程同时写同一个块时，B 清残留会删掉 A 刚写的明细；如果 B 随后崩溃、A 照常提交，
 * 这个块就成了「已提交、明细却是空的」，之后永远被跳过（实验见阶段 2 文档第 5 节）。
 *
 * <p>做法：锁本机的一个文件（每个库一个）。进程退出或被杀时操作系统自动放锁，不会留下死锁。
 * <b>只防同一台机器上的进程</b>；两台机器写同一个库防不住，要靠部署约定。
 */
public final class WriterLock implements AutoCloseable {

    private final Path path;
    private final FileChannel channel;
    private final FileLock lock;

    private WriterLock(Path path, FileChannel channel, FileLock lock) {
        this.path = path;
        this.channel = channel;
        this.lock = lock;
    }

    /** 默认放锁文件的目录：~/.tron-collector */
    public static Path defaultDir() {
        return Path.of(System.getProperty("user.home"), ".tron-collector");
    }

    /**
     * 拿这个库的写入锁，拿不到立即失败，不等待。
     *
     * @throws IllegalStateException 已经有别的进程（或本进程的另一处）拿着
     */
    public static WriterLock acquire(Path dir, String database) throws IOException {
        Files.createDirectories(dir);
        Path path = dir.resolve("writer-" + database + ".lock");
        FileChannel channel = FileChannel.open(path, StandardOpenOption.CREATE, StandardOpenOption.WRITE);
        FileLock lock;
        try {
            lock = channel.tryLock();
        } catch (OverlappingFileLockException e) {
            lock = null;   // 同一个 JVM 里已经拿过
        } catch (IOException | RuntimeException e) {
            channel.close();
            throw e;
        }
        if (lock == null) {
            channel.close();
            throw new IllegalStateException("库 " + database + " 已经有一个写入进程在跑（锁文件 " + path
                    + "）。同一个库同时只能有一个进程写，否则会留下明细不全的块；等它结束再运行");
        }
        return new WriterLock(path, channel, lock);
    }

    public Path path() {
        return path;
    }

    @Override
    public void close() throws IOException {
        try {
            lock.release();
        } finally {
            channel.close();
        }
    }
}
