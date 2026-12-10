package com.soothingtech.glean.ingest.api;

import org.springframework.stereotype.Component;

import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * 机器人反向 WebSocket 的存活会话表。
 *
 * <p>用途只有一个：让「最后一个会话断开」才把来源置为未连接，
 * 避免客户端快速重连时旧会话的 close 把新会话顶掉。
 *
 * <p>注册与注销都用 {@code compute} 在同一个原子操作里完成，
 * 不会出现「判空之后、删 map 之前被新会话插入」导致新会话被孤儿化的问题。
 */
@Component
public class LiveSessionRegistry {

    private final ConcurrentMap<UUID, Set<String>> sessions = new ConcurrentHashMap<>();

    /** @return 该用户的第一个存活会话返回 true */
    public boolean register(UUID userId, String sessionId) {
        if (userId == null || sessionId == null) {
            return false;
        }
        Set<String> current = sessions.compute(userId, (key, existing) -> {
            Set<String> set = existing == null ? ConcurrentHashMap.newKeySet() : existing;
            set.add(sessionId);
            return set;
        });
        return current.size() == 1;
    }

    /** @return 该用户名下已无存活会话返回 true */
    public boolean unregister(UUID userId, String sessionId) {
        if (userId == null || sessionId == null) {
            return false;
        }
        AtomicBoolean lastOne = new AtomicBoolean(false);
        sessions.computeIfPresent(userId, (key, set) -> {
            set.remove(sessionId);
            if (set.isEmpty()) {
                lastOne.set(true);
                return null;   // 原子移除映射
            }
            return set;
        });
        return lastOne.get();
    }

    /** 仅供测试与诊断 */
    int liveSessionCount(UUID userId) {
        Set<String> set = sessions.get(userId);
        return set == null ? 0 : set.size();
    }
}
