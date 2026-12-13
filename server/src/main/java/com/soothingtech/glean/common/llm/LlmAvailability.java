package com.soothingtech.glean.common.llm;

import java.util.UUID;

/**
 * 只读的“该用户是否已启用大模型”能力查询。
 *
 * <p>放在 common 是为了让 ingest 能在规则初筛未命中时决定是否继续投递事件，
 * 同时不反向依赖 task 模块（ArchitectureTest 禁止 ingest → task）。
 * 真实实现由 task 模块的 {@code LlmConfigStore} 提供。
 */
public interface LlmAvailability {

    boolean isActive(UUID userId);
}
