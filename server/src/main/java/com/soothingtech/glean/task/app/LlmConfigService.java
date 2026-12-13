package com.soothingtech.glean.task.app;

import com.soothingtech.glean.account.facade.AuditFacade;
import com.soothingtech.glean.task.llm.LlmConfigStore;
import com.soothingtech.glean.task.llm.LlmConfigUpdate;
import com.soothingtech.glean.task.llm.LlmConfigView;
import com.soothingtech.glean.task.llm.LlmTestResult;
import org.springframework.stereotype.Service;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;

/**
 * 大模型管理：读写本机配置、测试连接并写审计。
 *
 * <p>审计只记录供应商、地址、模型与开关，不记录 API Key。
 */
@Service
public class LlmConfigService {

    public static final String ACTION_UPDATE = "llm.config.update";
    public static final String ACTION_DELETE = "llm.config.delete";

    private final LlmConfigStore store;
    private final AuditFacade audit;

    public LlmConfigService(LlmConfigStore store, AuditFacade audit) {
        this.store = store;
        this.audit = audit;
    }

    public LlmConfigView view(UUID userId) {
        return store.view(userId);
    }

    public LlmConfigView save(UUID userId, LlmConfigUpdate update) {
        LlmConfigView view = store.save(userId, update);
        audit.record(userId, ACTION_UPDATE, auditPayload(view));
        return view;
    }

    public LlmConfigView delete(UUID userId) {
        LlmConfigView before = store.view(userId);
        LlmConfigView after = store.delete(userId);
        audit.record(userId, ACTION_DELETE, auditPayload(before));
        return after;
    }

    public LlmTestResult test(UUID userId, LlmConfigUpdate update) {
        return store.test(userId, update);
    }

    private static Map<String, Object> auditPayload(LlmConfigView view) {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("enabled", view.enabled());
        payload.put("provider", view.provider());
        payload.put("baseUrl", view.baseUrl());
        payload.put("model", view.model());
        payload.put("hasApiKey", view.hasApiKey());
        payload.put("source", view.source());
        return payload;
    }
}
