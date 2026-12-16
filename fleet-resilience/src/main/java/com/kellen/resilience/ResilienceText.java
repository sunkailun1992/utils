package com.kellen.resilience;

import com.kellen.resilience.ResilienceSettings.Limits;
import com.kellen.resilience.ResilienceSettings.WindowType;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Duration;
import java.util.Locale;
import java.util.Map;

/**
 * 写进日志的文字：生效的阈值、失败率和时长。出了问题要说得清当前生效的是哪一组阈值。
 */
final class ResilienceText {

    private ResilienceText() {
    }

    /**
     * 整组配置的说明，启动和换配置时记 INFO。
     *
     * @param settings 配置
     * @return 例如“档位 enforce；全局：按次数统计最近 10 次，至少 5 次才判断，失败率 50% 及以上打开 10s，调用方每个目标并发 50；
     *         提供方每个进程并发 32”，单独设置的目标按名字排序列在后面
     */
    static String describe(ResilienceSettings settings) {
        if (settings.mode() == ResilienceMode.OFF) {
            return "档位 off，熔断不统计、不拒绝，并发不设上限";
        }
        StringBuilder text = new StringBuilder("档位 ").append(settings.mode().name().toLowerCase(Locale.ROOT))
                .append("；全局：").append(limits(settings.defaults()))
                .append("；提供方每个进程并发 ").append(settings.maxConcurrentRequests());
        settings.targets().entrySet().stream()
                .sorted(Map.Entry.comparingByKey())
                .forEach(target -> text.append("；目标 ").append(target.getKey()).append("：").append(limits(target.getValue())));
        return text.toString();
    }

    /**
     * 失败率。
     *
     * @param rate Resilience4j 给的百分数，样本不足时是负数
     * @return 最多一位小数，例如 {@code 50%}、{@code 33.3%}；样本不足时是“样本不足”
     */
    static String percent(float rate) {
        if (!(rate >= 0)) {
            return "样本不足";
        }
        return new BigDecimal(Float.toString(rate)).setScale(1, RoundingMode.HALF_UP).stripTrailingZeros().toPlainString() + "%";
    }

    /**
     * 时长，写法与配置相同。
     *
     * @param value 时长
     * @return 整分钟写 {@code 10m}，整秒写 {@code 10s}，其余写毫秒 {@code 200ms}
     */
    static String duration(Duration value) {
        long millis = value.toMillis();
        if (millis % 1000 != 0) {
            return millis + "ms";
        }
        long seconds = millis / 1000;
        if (seconds != 0 && seconds % 60 == 0) {
            return seconds / 60 + "m";
        }
        return seconds + "s";
    }

    private static String limits(Limits limits) {
        String window = limits.windowType() == WindowType.COUNT
                ? "按次数统计最近 " + limits.windowSize() + " 次"
                : "按时间统计最近 " + limits.windowSize() + " 秒";
        return window + "，至少 " + limits.minimumCalls() + " 次才判断，失败率 " + percent(limits.failureRate()) + " 及以上打开 "
                + duration(limits.openDuration()) + "，调用方每个目标并发 " + limits.maxConcurrentCalls();
    }
}
