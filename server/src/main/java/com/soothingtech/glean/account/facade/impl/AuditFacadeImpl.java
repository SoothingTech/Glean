package com.soothingtech.glean.account.facade.impl;

import com.soothingtech.glean.account.app.AuditService;
import com.soothingtech.glean.account.facade.AuditFacade;
import org.springframework.stereotype.Service;

import java.util.Map;
import java.util.UUID;

@Service
public class AuditFacadeImpl implements AuditFacade {

    private final AuditService auditService;

    public AuditFacadeImpl(AuditService auditService) {
        this.auditService = auditService;
    }

    @Override
    public void record(UUID userId, String action, Map<String, Object> payload) {
        auditService.record(userId, action, payload);
    }
}
