package com.soothingtech.glean.plan.api.dto;

import java.time.OffsetDateTime;
import java.util.UUID;

/** 排程方案视图（5.7.3.5 GET /plans）。reason 在 #44 落地前为模板生成的一句话。 */
public record PlanView(
        UUID id,
        UUID taskId,
        String title,
        OffsetDateTime start,
        OffsetDateTime end,
        String reason,
        String solver,
        int version
) {
}
