package com.amlproject.tron.sync;

/**
 * sync 主动停下。消息里写清原因和下一步。退出码分开，systemd 才能分开处理（RestartPreventExitStatus）：
 * 默认是 {@link SyncLoop#EXIT_NEEDS_HUMAN}：继续写会写出错的数据，或者配置错了重启也没用，等人看；
 * {@link #retryLater} 是暂时性的（库连不上之类），过一会儿重启就好。
 */
public class SyncStoppedException extends RuntimeException {

    private final int exitCode;

    public SyncStoppedException(String message) {
        this(message, null, SyncLoop.EXIT_NEEDS_HUMAN);
    }

    private SyncStoppedException(String message, Throwable cause, int exitCode) {
        super(message, cause);
        this.exitCode = exitCode;
    }

    /** 暂时性的：退出码 1，重启后接着跑就好。 */
    static SyncStoppedException retryLater(String message, Throwable cause) {
        return new SyncStoppedException(message, cause, SyncLoop.EXIT_RETRY);
    }

    /** 收到停止信号时停下：退出码 0。 */
    static SyncStoppedException stopRequested(String message) {
        return new SyncStoppedException(message, null, 0);
    }

    int exitCode() {
        return exitCode;
    }
}
