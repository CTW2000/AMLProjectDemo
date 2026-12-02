package com.amlproject.tron.node;

import org.junit.jupiter.api.Test;

import java.time.Duration;

import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class RateLimiterTest {

    @Test
    void spacesRequestsEvenly() throws InterruptedException {
        RateLimiter limiter = new RateLimiter(20); // 每 50ms 一个
        long start = System.nanoTime();
        for (int i = 0; i < 6; i++) {
            limiter.acquire();
        }
        long elapsedMs = (System.nanoTime() - start) / 1_000_000;
        // 第 1 个立即放行，后 5 个各间隔 50ms
        assertTrue(elapsedMs >= 240, "6 个请求在 20 QPS 下至少要 250ms，实际 " + elapsedMs);
    }

    @Test
    void pauseHoldsBackEveryone() throws InterruptedException {
        RateLimiter limiter = new RateLimiter(1000);
        limiter.pauseFor(Duration.ofMillis(200));
        long start = System.nanoTime();
        Thread other = new Thread(() -> {
            try {
                limiter.acquire();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        });
        other.start();
        limiter.acquire();
        other.join();
        long elapsedMs = (System.nanoTime() - start) / 1_000_000;
        assertTrue(elapsedMs >= 190, "暂停期间两个线程都要等，实际 " + elapsedMs);
    }

    @Test
    void shorterPauseDoesNotShortenALongerOne() {
        RateLimiter limiter = new RateLimiter(1000);
        limiter.pauseFor(Duration.ofMillis(300));
        limiter.pauseFor(Duration.ofMillis(10));
        assertTrue(limiter.reserve() > Duration.ofMillis(250).toNanos());
    }

    @Test
    void rejectsNonPositiveRate() {
        assertThrows(IllegalArgumentException.class, () -> new RateLimiter(0));
        assertThrows(IllegalArgumentException.class, () -> new RateLimiter(Double.NaN));
    }
}
