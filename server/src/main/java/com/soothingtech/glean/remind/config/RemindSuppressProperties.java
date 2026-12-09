package com.soothingtech.glean.remind.config;

import org.springframework.boot.context.properties.ConfigurationProperties;

import java.time.LocalTime;

/**
 * 提醒抑制规则（#48，概要设计 5.3.5「不过度打扰」）。
 *
 * <p>三条规则：免打扰时段只做日历标记不发通知；每个任务每天最多推 N 次；同一任务短时间去重。
 * 阈值全部走配置（5.7.3.6 要求「抑制规则参数全部来自配置，不得写死」）。
 */
@ConfigurationProperties(prefix = "glean.remind.suppress")
public class RemindSuppressProperties {

    /** 免打扰开始（含） */
    private LocalTime quietStart = LocalTime.of(23, 0);

    /** 免打扰结束（不含）；跨零点表示 23:00–次日 07:00 */
    private LocalTime quietEnd = LocalTime.of(7, 0);

    /** 每任务每日最多投递次数 */
    private int maxPerTaskPerDay = 3;

    /** 同一任务的去重窗口（分钟） */
    private int dedupeMinutes = 60;

    public LocalTime getQuietStart() {
        return quietStart;
    }

    public void setQuietStart(LocalTime quietStart) {
        this.quietStart = quietStart;
    }

    public LocalTime getQuietEnd() {
        return quietEnd;
    }

    public void setQuietEnd(LocalTime quietEnd) {
        this.quietEnd = quietEnd;
    }

    public int getMaxPerTaskPerDay() {
        return maxPerTaskPerDay;
    }

    public void setMaxPerTaskPerDay(int maxPerTaskPerDay) {
        this.maxPerTaskPerDay = maxPerTaskPerDay;
    }

    public int getDedupeMinutes() {
        return dedupeMinutes;
    }

    public void setDedupeMinutes(int dedupeMinutes) {
        this.dedupeMinutes = dedupeMinutes;
    }
}
