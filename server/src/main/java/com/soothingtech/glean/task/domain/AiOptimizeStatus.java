package com.soothingtech.glean.task.domain;

/**
 * 待办 AI 优化状态（docs/contract/enums.json: AiOptimizeStatus）。
 *
 * <ul>
 *   <li>{@link #NONE}：尚未优化（或已一键还原原文）</li>
 *   <li>{@link #PENDING}：异步优化执行中</li>
 *   <li>{@link #DONE}：已完成 AI 优化（幂等终态，切模式/刷新不重复触发）</li>
 *   <li>{@link #FAILED}：优化失败已降级保留原数据，可手动重试</li>
 * </ul>
 */
public enum AiOptimizeStatus {

    NONE("未优化"),
    PENDING("优化中"),
    DONE("已优化"),
    FAILED("优化失败");

    private final String label;

    AiOptimizeStatus(String label) {
        this.label = label;
    }

    public String code() {
        return name();
    }

    public String label() {
        return label;
    }

    public static AiOptimizeStatus fromCode(String raw) {
        if (raw == null || raw.isBlank()) {
            return NONE;
        }
        for (AiOptimizeStatus status : values()) {
            if (status.name().equalsIgnoreCase(raw.trim())) {
                return status;
            }
        }
        return NONE;
    }
}
