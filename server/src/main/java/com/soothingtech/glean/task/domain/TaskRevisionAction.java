package com.soothingtech.glean.task.domain;

/**
 * 任务修订动作（{@code task_revision.action} 的取值契约）。
 *
 * <p>为什么要有枚举：{@code action} 曾是裸字符串、无 CHECK、不在 {@code enums.json} 里，
 * 前端与导出脚本只能靠约定猜（评审 P76-3）。这里固定取值，只增不改。
 *
 * <p>数据库列仍是 {@code varchar(32)}；CHECK 约束待与下一次迁移一起加（避免插号）。
 */
public enum TaskRevisionAction {

    CREATED("CREATED", "创建"),
    UPDATED("UPDATED", "编辑"),
    CONFIRMED("CONFIRMED", "确认"),
    SCHEDULED("SCHEDULED", "排程"),
    DONE("DONE", "完成"),
    CANCELLED("CANCELLED", "取消"),
    UNDONE("UNDONE", "撤销"),
    REOPENED("REOPENED", "撤回/恢复"),
    AI_OPTIMIZED("AI_OPTIMIZED", "AI 优化"),
    AI_RESTORED("AI_RESTORED", "还原原文");

    private final String code;
    private final String label;

    TaskRevisionAction(String code, String label) {
        this.code = code;
        this.label = label;
    }

    public String code() {
        return code;
    }

    public String label() {
        return label;
    }

    /** 由 code 反查；未知返回 null（不做猜测） */
    public static TaskRevisionAction fromCode(String code) {
        if (code == null) {
            return null;
        }
        for (TaskRevisionAction action : values()) {
            if (action.code.equals(code)) {
                return action;
            }
        }
        return null;
    }
}
