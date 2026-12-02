package com.amlproject.tron.node;

import java.time.Duration;

/**
 * 最简单的限速器：保证相邻两次请求之间至少间隔 1/qps 秒。
 *
 * <p>为什么需要：服务商按 Key 限制每秒请求数，超了会返回 429/403 并临时封禁。
 * 自己先把速度压在限额以下，比撞墙后再重试更省额度、更稳定。多线程同时调用也安全。
 */
final class RateLimiter {

    private final long intervalNanos;
    private long nextFreeAt = System.nanoTime();

    RateLimiter(double permitsPerSecond) {
        if (!(permitsPerSecond > 0)) {
            throw new IllegalArgumentException("每秒请求数必须大于 0，实际是 " + permitsPerSecond);
        }
        this.intervalNanos = (long) (1_000_000_000L / permitsPerSecond);
    }

    /** 预约下一个请求时间槽，返回还需要等待的纳秒数。 */
    synchronized long reserve() {
        long now = System.nanoTime();
        long slot = Math.max(now, nextFreeAt);
        nextFreeAt = slot + intervalNanos;
        return slot - now;
    }

    /**
     * 被服务商限流后调用：从现在起 duration 内不发任何请求。所有线程共用同一个限速器，
     * 所以会一起冷却，而不是各自继续往封禁期里撞。
     */
    synchronized void pauseFor(Duration duration) {
        long until = System.nanoTime() + duration.toNanos();
        if (until - nextFreeAt > 0) {
            nextFreeAt = until;
        }
    }

    /** 等到允许发下一个请求为止。 */
    void acquire() throws InterruptedException {
        long waitNanos = reserve();
        if (waitNanos > 0) {
            Thread.sleep(Duration.ofNanos(waitNanos));
        }
    }
}
