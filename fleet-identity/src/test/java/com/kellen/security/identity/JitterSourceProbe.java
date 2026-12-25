package com.kellen.security.identity;

/**
 * 在子进程里取一次续期抖动的随机源，给 {@link RenewalScheduleTest} 用。
 */
final class JitterSourceProbe {

    private JitterSourceProbe() {
    }

    public static void main(String[] args) {
        double value = RenewalSchedule.jitterSource().nextDouble();
        if (value < 0.0 || value >= 1.0) {
            throw new IllegalStateException("out of range");
        }
        System.out.println("jitter ok");
    }
}
