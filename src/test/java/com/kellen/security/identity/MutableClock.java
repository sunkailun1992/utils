package com.kellen.security.identity;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;

/**
 * 测试用时钟：手动拨动，模拟时间流逝与 Mac 休眠后时间跳变。
 */
public final class MutableClock extends Clock {

    private volatile Instant now;

    /**
     * @param start 起始时刻
     */
    public MutableClock(Instant start) {
        this.now = start;
    }

    /**
     * @param duration 往后拨动的时长
     */
    public void advance(Duration duration) {
        now = now.plus(duration);
    }

    /**
     * @param instant 拨到这个时刻
     */
    public void set(Instant instant) {
        now = instant;
    }

    @Override
    public Instant instant() {
        return now;
    }

    @Override
    public ZoneId getZone() {
        return ZoneOffset.UTC;
    }

    @Override
    public Clock withZone(ZoneId zone) {
        return this;
    }
}
