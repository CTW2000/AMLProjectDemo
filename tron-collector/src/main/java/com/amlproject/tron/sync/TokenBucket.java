package com.amlproject.tron.sync;

/**
 * 回填的请求额度：令牌桶。每天最多 N 次请求，换算成每秒 N / 86400 个令牌，攒够一批的令牌才发这批请求。
 *
 * <p>为什么不按「今天已用多少次」计数：计数放内存里，进程重启就清零，一天重启几次就会超额（服务商额度按月算，
 * 回填用超了，跟新块也会被一起停掉）。令牌桶只看时间：刚启动时桶是空的，要先等够一批的时间才能发，
 * 所以不管重启多少次，回填一天也只能用约 N 次。桶最多攒一批，不会因为停过一阵就突然连发一大串。
 *
 * <p>不是线程安全的：sync 是单线程的。
 */
final class TokenBucket {

    private static final double NANOS_PER_DAY = 86_400e9;

    private final double tokensPerNano;
    private final double capacity;
    private double tokens;
    private long lastNanos;

    /**
     * @param requestsPerDay 每天最多多少次请求；0 表示不限（自建节点）
     * @param capacity       桶最多攒多少个令牌，等于最大一批的请求数
     * @param nowNanos       当前时间，桶从空开始
     */
    TokenBucket(long requestsPerDay, int capacity, long nowNanos) {
        if (requestsPerDay < 0) {
            throw new IllegalArgumentException("每天请求数不能是负数: " + requestsPerDay);
        }
        if (capacity < 1) {
            throw new IllegalArgumentException("桶容量至少 1: " + capacity);
        }
        this.tokensPerNano = requestsPerDay / NANOS_PER_DAY;
        this.capacity = capacity;
        this.tokens = 0;
        this.lastNanos = nowNanos;
    }

    boolean unlimited() {
        return tokensPerNano == 0;
    }

    /** 令牌够 n 个就扣掉并返回 true；不够返回 false，不扣。 */
    boolean tryTake(int n, long nowNanos) {
        if (unlimited()) {
            return true;
        }
        if (n > capacity) {
            throw new IllegalArgumentException("一批 " + n + " 次请求超过了桶容量 " + capacity);
        }
        refill(nowNanos);
        if (tokens + 1e-9 >= n) {
            tokens = Math.max(0, tokens - n);
            return true;
        }
        return false;
    }

    /** 还要等多少纳秒才够 n 个令牌；已经够了返回 0。 */
    long nanosUntil(int n, long nowNanos) {
        if (unlimited()) {
            return 0;
        }
        refill(nowNanos);
        double missing = n - tokens;
        return missing <= 0 ? 0 : (long) Math.ceil(missing / tokensPerNano);
    }

    private void refill(long nowNanos) {
        long elapsed = nowNanos - lastNanos;
        if (elapsed > 0) {
            tokens = Math.min(capacity, tokens + elapsed * tokensPerNano);
            lastNanos = nowNanos;
        }
    }
}
