package com.soothingtech.glean.plan.config;

import org.springframework.boot.context.properties.ConfigurationProperties;

import java.time.LocalTime;

/**
 * 排程作息与手动改期窗口配置。
 *
 * <p>自动排程（replan）默认保持 09:00–21:00 常规作息；
 * 手动拖拽改期（move）默认放宽至 06:00–23:30，允许用户按个人习惯安排早晚事项。
 */
@ConfigurationProperties(prefix = "glean.plan")
public class PlanProperties {

    /** 手动改期允许的最早开始时刻（含） */
    private LocalTime manualStart = LocalTime.of(6, 0);

    /** 手动改期允许的最晚结束时刻（含） */
    private LocalTime manualEnd = LocalTime.of(23, 30);

    public LocalTime getManualStart() {
        return manualStart;
    }

    public void setManualStart(LocalTime manualStart) {
        if (manualStart != null) {
            this.manualStart = manualStart;
        }
    }

    public LocalTime getManualEnd() {
        return manualEnd;
    }

    public void setManualEnd(LocalTime manualEnd) {
        if (manualEnd != null) {
            this.manualEnd = manualEnd;
        }
    }
}
