package com.soothingtech.glean.plan.config;

import org.springframework.boot.context.properties.ConfigurationProperties;

import java.time.LocalTime;

/**
 * 排程作息、避让时段、缓冲间隙、手动改期与 AI 智能排程配置。
 */
@ConfigurationProperties(prefix = "glean.plan")
public class PlanProperties {

    /** 手动改期允许的最早开始时刻（含） */
    private LocalTime manualStart = LocalTime.of(6, 0);

    /** 手动改期允许的最晚结束时刻（含） */
    private LocalTime manualEnd = LocalTime.of(23, 30);

    /** 自动排程默认活跃起止（避开深夜 22:00–08:00） */
    private LocalTime activeStart = LocalTime.of(8, 0);
    private LocalTime activeEnd = LocalTime.of(22, 0);

    /** 默认午休避让时段 */
    private LocalTime lunchStart = LocalTime.of(12, 0);
    private LocalTime lunchEnd = LocalTime.of(13, 30);

    /** 默认晚饭避让时段 */
    private LocalTime dinnerStart = LocalTime.of(17, 30);
    private LocalTime dinnerEnd = LocalTime.of(19, 0);

    /** 不同地点或不同类型之间的缓冲间隙（分钟，10–15 区间默认 15） */
    private int interBlockBufferMinutes = 15;

    /** 同地点相邻块之间的衔接间隙（分钟） */
    private int samePlaceBufferMinutes = 5;

    private Ai ai = new Ai();

    public static class Ai {
        /** AI 排程主提示词版本 */
        private String promptVersion = "schedule/v1";

        /** 排程习惯语义提炼提示词版本 */
        private String habitPromptVersion = "schedule/habit-v1";

        /** 预览草案在 Redis 中的有效期（分钟） */
        private int previewTtlMinutes = 30;

        /** 自动触发语义层习惯提炼的未总结有效反馈条数阈值 */
        private int habitTriggerThreshold = 8;

        /** 自动触发语义层习惯提炼的最小冷却时间（分钟） */
        private int habitCooldownMinutes = 10;

        /** 是否允许后台自动触发语义层习惯提炼（测试可关闭） */
        private boolean habitAutoEnabled = true;

        /**
         * AI 排程/习惯提炼单次调用的总时长预算（毫秒，含内部截断重试）。
         *
         * <p>与抽取/收件箱优化的 {@code glean.task.extract.timeout-ms}（默认 20s）分开：
         * 排程提示词和输出 JSON 都更大，20s 会稳定超时，因此这里给足预算。
         * 前端 AI 模式超时必须大于该值（见 {@code web/src/api/plans.ts}）。
         */
        private long timeoutMs = 90000;

        public String getPromptVersion() {
            return promptVersion;
        }

        public void setPromptVersion(String promptVersion) {
            if (promptVersion != null && !promptVersion.isBlank()) {
                this.promptVersion = promptVersion.trim();
            }
        }

        public String getHabitPromptVersion() {
            return habitPromptVersion;
        }

        public void setHabitPromptVersion(String habitPromptVersion) {
            if (habitPromptVersion != null && !habitPromptVersion.isBlank()) {
                this.habitPromptVersion = habitPromptVersion.trim();
            }
        }

        public int getPreviewTtlMinutes() {
            return previewTtlMinutes;
        }

        public void setPreviewTtlMinutes(int previewTtlMinutes) {
            if (previewTtlMinutes > 0) {
                this.previewTtlMinutes = previewTtlMinutes;
            }
        }

        public int getHabitTriggerThreshold() {
            return habitTriggerThreshold;
        }

        public void setHabitTriggerThreshold(int habitTriggerThreshold) {
            if (habitTriggerThreshold > 0) {
                this.habitTriggerThreshold = habitTriggerThreshold;
            }
        }

        public int getHabitCooldownMinutes() {
            return habitCooldownMinutes;
        }

        public void setHabitCooldownMinutes(int habitCooldownMinutes) {
            if (habitCooldownMinutes >= 0) {
                this.habitCooldownMinutes = habitCooldownMinutes;
            }
        }

        public boolean isHabitAutoEnabled() {
            return habitAutoEnabled;
        }

        public void setHabitAutoEnabled(boolean habitAutoEnabled) {
            this.habitAutoEnabled = habitAutoEnabled;
        }

        public long getTimeoutMs() {
            return timeoutMs;
        }

        public void setTimeoutMs(long timeoutMs) {
            if (timeoutMs >= 1000) {
                this.timeoutMs = timeoutMs;
            }
        }
    }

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

    public LocalTime getActiveStart() {
        return activeStart;
    }

    public void setActiveStart(LocalTime activeStart) {
        if (activeStart != null) {
            this.activeStart = activeStart;
        }
    }

    public LocalTime getActiveEnd() {
        return activeEnd;
    }

    public void setActiveEnd(LocalTime activeEnd) {
        if (activeEnd != null) {
            this.activeEnd = activeEnd;
        }
    }

    public LocalTime getLunchStart() {
        return lunchStart;
    }

    public void setLunchStart(LocalTime lunchStart) {
        if (lunchStart != null) {
            this.lunchStart = lunchStart;
        }
    }

    public LocalTime getLunchEnd() {
        return lunchEnd;
    }

    public void setLunchEnd(LocalTime lunchEnd) {
        if (lunchEnd != null) {
            this.lunchEnd = lunchEnd;
        }
    }

    public LocalTime getDinnerStart() {
        return dinnerStart;
    }

    public void setDinnerStart(LocalTime dinnerStart) {
        if (dinnerStart != null) {
            this.dinnerStart = dinnerStart;
        }
    }

    public LocalTime getDinnerEnd() {
        return dinnerEnd;
    }

    public void setDinnerEnd(LocalTime dinnerEnd) {
        if (dinnerEnd != null) {
            this.dinnerEnd = dinnerEnd;
        }
    }

    public int getInterBlockBufferMinutes() {
        return interBlockBufferMinutes;
    }

    public void setInterBlockBufferMinutes(int interBlockBufferMinutes) {
        if (interBlockBufferMinutes >= 0) {
            this.interBlockBufferMinutes = interBlockBufferMinutes;
        }
    }

    public int getSamePlaceBufferMinutes() {
        return samePlaceBufferMinutes;
    }

    public void setSamePlaceBufferMinutes(int samePlaceBufferMinutes) {
        if (samePlaceBufferMinutes >= 0) {
            this.samePlaceBufferMinutes = samePlaceBufferMinutes;
        }
    }

    public Ai getAi() {
        return ai;
    }

    public void setAi(Ai ai) {
        if (ai != null) {
            this.ai = ai;
        }
    }
}
