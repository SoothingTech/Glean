package com.soothingtech.glean.task.app;

import com.soothingtech.glean.common.BizException;
import com.soothingtech.glean.common.ErrorCodes;
import com.soothingtech.glean.task.api.dto.BatchTaskRequest;
import com.soothingtech.glean.task.api.dto.BatchTaskResponse;
import com.soothingtech.glean.task.api.dto.BatchTaskResultView;
import com.soothingtech.glean.task.api.dto.UpdateTaskRequest;
import com.soothingtech.glean.account.domain.ConsentLevel;
import com.soothingtech.glean.account.facade.ConsentFacade;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Service;
import tools.jackson.databind.ObjectMapper;

import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.UUID;

/**
 * 批量操作（5.7.3.3）：确认 / 忽略 / 改期，上限 50 条。
 *
 * <p>语义：**逐条独立事务、部分成功**。某条非法（状态流转不合法、已被别人改过）
 * 只影响它自己，返回该条的失败码；整体不因为一条失败而回滚——批量场景下
 * 前端更需要「哪些成功、哪些失败、为什么」。
 *
 * <p>幂等：带 {@code Idempotency-Key} 时用 Redis 记住首次响应 24h，
 * 重试用同一个 key 直接回放，避免重复执行（重试是批量接口的常态）。
 */
@Service
public class TaskBatchService {

    private static final Logger log = LoggerFactory.getLogger(TaskBatchService.class);

    /** 文档约定：一次最多 50 条 */
    static final int MAX_BATCH = 50;
    private static final String IDEM_PREFIX = "task:batch:idem:";
    private static final String LOCK_PREFIX = "task:batch:lock:";
    private static final Duration IDEM_TTL = Duration.ofHours(24);
    /** 处理锁只覆盖一次请求的时间；拿不到说明另一个请求正在跑同一个 key */
    private static final Duration LOCK_TTL = Duration.ofSeconds(30);

    private final TaskWriteService writeService;
    private final ConsentFacade consentFacade;
    private final StringRedisTemplate redis;
    private final ObjectMapper objectMapper;

    public TaskBatchService(TaskWriteService writeService,
                            ConsentFacade consentFacade,
                            StringRedisTemplate redis,
                            ObjectMapper objectMapper) {
        this.writeService = writeService;
        this.consentFacade = consentFacade;
        this.redis = redis;
        this.objectMapper = objectMapper;
    }

    public BatchTaskResponse execute(UUID userId, BatchTaskRequest request, String idempotencyKey) {
        consentFacade.atLeast(userId, ConsentLevel.L1);
        String action = normalizeAction(request.action());
        List<UUID> taskIds = distinct(request.taskIds());
        if (taskIds.isEmpty()) {
            throw new BizException(ErrorCodes.BAD_REQUEST, 400, "taskIds 不能为空");
        }
        if (taskIds.size() > MAX_BATCH) {
            throw new BizException(ErrorCodes.BAD_REQUEST, 400, "一次最多 " + MAX_BATCH + " 条");
        }
        if ("RESCHEDULE".equals(action) && request.windowStart() == null && request.deadline() == null) {
            throw new BizException(ErrorCodes.TASK_VALIDATION_FAILED, 400, "改期需要 windowStart 或 deadline");
        }

        // 幂等键必须与载荷绑定：同一个 key 换 action/任务，属于误用，不能静默回放旧结果
        String fingerprint = fingerprint(action, taskIds, request);
        String idemKey = idempotencyKey == null || idempotencyKey.isBlank()
                ? null : IDEM_PREFIX + userId + ":" + idempotencyKey.trim();
        CachedBatch cached = readCached(idemKey);
        if (cached != null) {
            if (!fingerprint.equals(cached.fingerprint())) {
                throw new BizException(ErrorCodes.IDEMPOTENT_CONFLICT, 409,
                        "Idempotency-Key 已被另一个请求使用，请换一个 key");
            }
            return new BatchTaskResponse(cached.action(), cached.successCount(),
                    cached.failedCount(), cached.results());
        }

        // 缓存不是锁：并发重试时两个请求都可能读到空缓存并各自执行一遍。
        // 用一个短 TTL 的 SETNX 锁把同一 key 的并发请求挡在门外。
        String lockKey = idemKey == null ? null : LOCK_PREFIX + idemKey;
        boolean locked = acquireLock(lockKey);
        try {
            return executeLocked(userId, request, action, taskIds, fingerprint, idemKey);
        } finally {
            releaseLock(lockKey, locked);
        }
    }

    private boolean acquireLock(String lockKey) {
        if (lockKey == null) {
            return false;
        }
        try {
            Boolean acquired = redis.opsForValue().setIfAbsent(lockKey, "1", LOCK_TTL);
            if (!Boolean.TRUE.equals(acquired)) {
                throw new BizException(ErrorCodes.IDEMPOTENT_CONFLICT, 409,
                        "相同幂等键的请求正在处理中，请稍后重试");
            }
            return true;
        } catch (BizException e) {
            throw e;
        } catch (RuntimeException e) {
            // Redis 异常时不阻断业务：宁可可能重复执行，也不要整批失败
            log.warn("批量幂等锁获取失败，降级为无锁: {}", e.getMessage());
            return false;
        }
    }

    private void releaseLock(String lockKey, boolean locked) {
        if (lockKey == null || !locked) {
            return;
        }
        try {
            redis.delete(lockKey);
        } catch (RuntimeException e) {
            log.debug("释放批量幂等锁失败（会随 TTL 过期）: {}", e.getMessage());
        }
    }

    private BatchTaskResponse executeLocked(UUID userId,
                                            BatchTaskRequest request,
                                            String action,
                                            List<UUID> taskIds,
                                            String fingerprint,
                                            String idemKey) {

        List<BatchTaskResultView> results = new ArrayList<>(taskIds.size());
        int success = 0;
        for (UUID taskId : taskIds) {
            try {
                apply(userId, taskId, action, request);
                results.add(new BatchTaskResultView(taskId, true, null, null));
                success++;
            } catch (BizException e) {
                results.add(new BatchTaskResultView(taskId, false, e.getCode(), e.getMessage()));
            } catch (RuntimeException e) {
                // 只记日志，不回传异常类名/消息：那属于内部细节（评审要求）
                log.warn("批量操作单条失败 taskId={} action={}", taskId, action, e);
                results.add(new BatchTaskResultView(taskId, false, ErrorCodes.INTERNAL_ERROR,
                        "服务内部错误，请稍后重试"));
            }
        }
        BatchTaskResponse response = new BatchTaskResponse(action, success, taskIds.size() - success, results);
        writeCached(idemKey, fingerprint, response);
        return response;
    }

    private void apply(UUID userId, UUID taskId, String action, BatchTaskRequest request) {
        switch (action) {
            case "CONFIRM" -> writeService.confirm(userId, taskId, null);
            case "CANCEL" -> writeService.cancel(userId, taskId, null);
            case "RESCHEDULE" -> writeService.update(userId, taskId, null,
                    new UpdateTaskRequest(null, null, request.windowStart(), request.windowEnd(),
                            request.deadline(), null));
            default -> throw new BizException(ErrorCodes.BAD_REQUEST, 400, "不支持的 action：" + action);
        }
    }

    private static String normalizeAction(String raw) {
        if (raw == null || raw.isBlank()) {
            throw new BizException(ErrorCodes.BAD_REQUEST, 400, "action 不能为空");
        }
        String action = raw.trim().toUpperCase();
        if (!action.equals("CONFIRM") && !action.equals("CANCEL") && !action.equals("RESCHEDULE")) {
            throw new BizException(ErrorCodes.BAD_REQUEST, 400,
                    "不支持的 action：" + raw + "（可选 CONFIRM/CANCEL/RESCHEDULE）");
        }
        return action;
    }

    private static List<UUID> distinct(List<UUID> ids) {
        if (ids == null) {
            return List.of();
        }
        return new ArrayList<>(new LinkedHashSet<>(ids.stream().filter(java.util.Objects::nonNull).toList()));
    }

    /**
     * 载荷指纹：同一个 Idempotency-Key 换了 action / 任务 / 时间，必须识别为误用而不是回放。
     * 用排序后的 id 串，保证顺序不同但集合相同的请求视为同一载荷。
     */
    private static String fingerprint(String action, List<UUID> taskIds, BatchTaskRequest request) {
        StringBuilder sb = new StringBuilder(action).append('|');
        taskIds.stream().map(UUID::toString).sorted().forEach(id -> sb.append(id).append(','));
        sb.append('|').append(request.windowStart()).append('|')
                .append(request.windowEnd()).append('|').append(request.deadline());
        try {
            byte[] digest = java.security.MessageDigest.getInstance("SHA-256")
                    .digest(sb.toString().getBytes(java.nio.charset.StandardCharsets.UTF_8));
            StringBuilder hex = new StringBuilder();
            for (int i = 0; i < 8; i++) {
                hex.append(String.format("%02x", digest[i]));
            }
            return hex.toString();
        } catch (java.security.NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 不可用", e);
        }
    }

    private CachedBatch readCached(String key) {
        if (key == null) {
            return null;
        }
        try {
            String raw = redis.opsForValue().get(key);
            if (raw == null) {
                return null;
            }
            return objectMapper.readValue(raw, CachedBatch.class);
        } catch (RuntimeException e) {
            // 缓存损坏/格式变更：当作没有缓存，重新执行，不能因此 500
            log.warn("批量幂等缓存读取失败，按无缓存处理: {}", e.getMessage());
            return null;
        }
    }

    private void writeCached(String key, String fingerprint, BatchTaskResponse response) {
        if (key == null) {
            return;
        }
        try {
            CachedBatch payload = new CachedBatch(
                    fingerprint, response.action(), response.successCount(),
                    response.failedCount(), response.results());
            redis.opsForValue().set(key, objectMapper.writeValueAsString(payload), IDEM_TTL);
        } catch (RuntimeException e) {
            log.warn("写入批量幂等缓存失败: {}", e.getMessage());
        }
    }

    /**
     * 幂等缓存内容。**必须带 fingerprint 与 action**：
     * 前者防止「同 key 换载荷」被静默回放，后者保证回放响应的 action 是首次执行的动作
     * （否则能把「确认」的结果标成 CANCEL）。
     */
    private record CachedBatch(
            String fingerprint,
            String action,
            int successCount,
            int failedCount,
            List<BatchTaskResultView> results) {
    }
}