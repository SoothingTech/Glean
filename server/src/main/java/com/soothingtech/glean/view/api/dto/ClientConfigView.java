package com.soothingtech.glean.view.api.dto;

import java.time.OffsetDateTime;
import java.util.Map;

/**
 * 客户端配置与特性开关（5.9 / 5.7.3.7 `GET /api/v1/config/client`）。
 *
 * <p>设计意图：客户端本地缓存这份配置，用 `version` 判断是否需要刷新——
 * 配置没变就一直是同一个 version，避免每次启动都全量拉取。
 *
 * @param version     配置版本（内容哈希；内容不变则稳定）
 * @param generatedAt 本次响应生成时间（调试用）
 * @param features    特性开关（本构建实际具备的能力，不是规划）
 * @param limits      各类上限
 * @param thresholds  三档分流阈值与抽取相关参数
 * @param plan        排程相关（缓冲、每日上限、步行速度）
 * @param remind      提醒相关（频次上限、免打扰）
 */
public record ClientConfigView(
        String version,
        OffsetDateTime generatedAt,
        Map<String, Boolean> features,
        Map<String, Object> limits,
        Map<String, Object> thresholds,
        Map<String, Object> plan,
        Map<String, Object> remind) {
}
