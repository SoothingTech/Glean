package com.soothingtech.glean.account.facade;

import java.util.Map;
import java.util.UUID;

/**
 * 跨模块审计入口。任务中心等业务模块只通过本门面写审计，
 * 不直接依赖 account 的 app/domain（见 ArchitectureTest）。
 */
public interface AuditFacade {

    void record(UUID userId, String action, Map<String, Object> payload);
}
