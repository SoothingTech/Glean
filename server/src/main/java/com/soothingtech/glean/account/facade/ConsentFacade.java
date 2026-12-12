package com.soothingtech.glean.account.facade;

import com.soothingtech.glean.account.domain.AutoScheduleMode;
import com.soothingtech.glean.account.domain.ConsentLevel;

import java.time.OffsetDateTime;
import java.util.Map;
import java.util.UUID;

/**
 * 对内授权接口（5.7.3 第 161—164 行）。
 * ingest / task / remind / view 在入口处调用，授权判断只在这里，不在各模块重复写 if。
 */
public interface ConsentFacade {

    ConsentLevel currentLevel(UUID userId);

    /** 不足直接抛 E5005（403） */
    boolean atLeast(UUID userId, ConsentLevel required);

    /** 只读快照：供业务模块在冷启动或缓存未命中时读取当前授权级别与白名单范围 */
    ConsentSnapshot snapshot(UUID userId);

    /** 当前用户的自动入程档位（缺失默认 BALANCED） */
    default AutoScheduleMode autoScheduleMode(UUID userId) {
        ConsentSnapshot snap = snapshot(userId);
        return snap == null ? AutoScheduleMode.DEFAULT : AutoScheduleMode.fromScope(snap.scope());
    }

    record ConsentSnapshot(ConsentLevel level, Map<String, Object> scope, OffsetDateTime updatedAt) {
    }
}
