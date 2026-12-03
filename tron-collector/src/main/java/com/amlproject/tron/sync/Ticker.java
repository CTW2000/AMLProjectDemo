package com.amlproject.tron.sync;

import java.time.Duration;

/** 时间来源。正式运行用系统时钟；测试用假时钟，sleep 只是把时间往前拨，几秒内能「跑」完几天。 */
interface Ticker {

    /** 单调递增的纳秒数，只用来算间隔。 */
    long nanoTime();

    /** 墙上时间（毫秒），只用来算「数据比现在晚多少」。 */
    long currentTimeMillis();

    void sleep(Duration d) throws InterruptedException;

    Ticker SYSTEM = new Ticker() {
        @Override
        public long nanoTime() {
            return System.nanoTime();
        }

        @Override
        public long currentTimeMillis() {
            return System.currentTimeMillis();
        }

        @Override
        public void sleep(Duration d) throws InterruptedException {
            if (!d.isNegative() && !d.isZero()) {
                Thread.sleep(d);
            }
        }
    };
}
