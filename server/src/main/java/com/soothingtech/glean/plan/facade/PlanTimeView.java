package com.soothingtech.glean.plan.facade;

import java.time.OffsetDateTime;
import java.util.UUID;

/** 供提醒等下游模块只读消费的排程时间摘要（不暴露 plan 内部仓储实体）。 */
public record PlanTimeView(
        UUID id,
        UUID taskId,
        OffsetDateTime start,
        OffsetDateTime end
) {
}
