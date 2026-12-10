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
    private static final Duration IDEM_TTL = Duration.ofHours(24);

    private final TaskWriteService writeService;
    private final ConsentFacade consentFacade;
    private final StringRedisTemplate redis;

    public TaskBatchService(TaskWriteService writeService,
                            ConsentFacade consentFacade,
                            StringRedisTemplate redis) {
        this.writeService = writeService;
        this.consentFacade = consentFacade;
        this.redis = redis;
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

        String idemKey = idempotencyKey == null || idempotencyKey.isBlank()
                ? null : IDEM_PREFIX + userId + ":" + idempotencyKey.trim();
        String cached = readCached(idemKey);
        if (cached != null) {
            return parseCached(action, cached);
        }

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
                log.warn("批量操作单条失败 taskId={} action={}", taskId, action, e);
                results.add(new BatchTaskResultView(taskId, false, ErrorCodes.INTERNAL_ERROR,
                        "内部错误：" + e.getClass().getSimpleName()));
            }
        }
        BatchTaskResponse response = new BatchTaskResponse(action, success, taskIds.size() - success, results);
        writeCached(idemKey, response);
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

    private String readCached(String key) {
        if (key == null) {
            return null;
        }
        try {
            return redis.opsForValue().get(key);
        } catch (RuntimeException e) {
            log.warn("读取批量幂等缓存失败: {}", e.getMessage());
            return null;
        }
    }

    private void writeCached(String key, BatchTaskResponse response) {
        if (key == null) {
            return;
        }
        try {
            redis.opsForValue().set(key, serialize(response), IDEM_TTL);
        } catch (RuntimeException e) {
            log.warn("写入批量幂等缓存失败: {}", e.getMessage());
        }
    }

    /** 缓存里只存最小信息：逐条 ok/code + 汇总，避免序列化整对象 */
    private static String serialize(BatchTaskResponse response) {
        StringBuilder sb = new StringBuilder();
        sb.append(response.action()).append('|').append(response.successCount()).append('|')
                .append(response.failedCount());
        for (BatchTaskResultView r : response.results()) {
            sb.append('|').append(r.taskId()).append(',').append(r.ok() ? "1" : "0")
                    .append(',').append(r.code() == null ? "" : r.code());
        }
        return sb.toString();
    }

    private static BatchTaskResponse parseCached(String action, String cached) {
        String[] parts = cached.split("\\|", -1);
        int success = Integer.parseInt(parts[1]);
        int failed = Integer.parseInt(parts[2]);
        List<BatchTaskResultView> results = new ArrayList<>();
        for (int i = 3; i < parts.length; i++) {
            String[] item = parts[i].split(",", -1);
            boolean ok = "1".equals(item[1]);
            results.add(new BatchTaskResultView(UUID.fromString(item[0]), ok,
                    ok || item[2].isEmpty() ? null : item[2], null));
        }
        return new BatchTaskResponse(action, success, failed, results);
    }
}