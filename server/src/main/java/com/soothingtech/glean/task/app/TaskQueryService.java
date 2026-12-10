package com.soothingtech.glean.task.app;

import com.soothingtech.glean.account.domain.ConsentLevel;
import com.soothingtech.glean.account.facade.ConsentFacade;
import com.soothingtech.glean.common.BizException;
import com.soothingtech.glean.common.ErrorCodes;
import com.soothingtech.glean.common.Times;
import com.soothingtech.glean.ingest.facade.MessageFragment;
import com.soothingtech.glean.ingest.facade.MessageQueryFacade;
import com.soothingtech.glean.task.api.dto.TaskDetailView;
import com.soothingtech.glean.task.api.dto.TaskListItemView;
import com.soothingtech.glean.task.api.dto.TaskPageView;
import com.soothingtech.glean.task.api.dto.TaskRevisionView;
import com.soothingtech.glean.task.api.dto.TaskSourceView;
import com.soothingtech.glean.task.domain.Task;
import com.soothingtech.glean.task.domain.TaskRepository;
import com.soothingtech.glean.task.domain.TaskStatus;
import com.soothingtech.glean.task.domain.TaskType;
import com.soothingtech.glean.task.facade.TaskQueryFacade;
import com.soothingtech.glean.task.facade.TaskView;
import jakarta.persistence.criteria.Predicate;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Sort;
import org.springframework.data.jpa.domain.Specification;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.OffsetDateTime;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

/**
 * 任务只读查询：游标分页列表 + 详情（含来源原文），同时实现对 view 的 {@link TaskQueryFacade}。
 *
 * <p>游标格式与 ingest 保持一致：{@code <ISO时间>_<UUID>}，按 (createdAt DESC, id DESC) 翻页。
 */
@Service
public class TaskQueryService implements TaskQueryFacade {

    private static final int DEFAULT_LIMIT = 20;
    private static final int MAX_LIMIT = 100;
    /** 修订历史默认返回条数与上限 */
    private static final int DEFAULT_REVISION_LIMIT = 20;
    private static final int MAX_REVISION_LIMIT = 50;

    private final TaskRepository taskRepository;
    private final com.soothingtech.glean.task.domain.TaskRevisionRepository revisionRepository;
    private final MessageQueryFacade messageQueryFacade;
    private final ConsentFacade consentFacade;

    public TaskQueryService(TaskRepository taskRepository,
                            com.soothingtech.glean.task.domain.TaskRevisionRepository revisionRepository,
                            MessageQueryFacade messageQueryFacade,
                            ConsentFacade consentFacade) {
        this.taskRepository = taskRepository;
        this.revisionRepository = revisionRepository;
        this.messageQueryFacade = messageQueryFacade;
        this.consentFacade = consentFacade;
    }

    @Transactional(readOnly = true)
    public TaskPageView list(UUID userId, String statusRaw, String typeRaw, String cursor, Integer limit) {
        requireReadable(userId);
        TaskStatus status = statusRaw == null || statusRaw.isBlank() ? null : parseStatus(statusRaw);
        TaskType type = typeRaw == null || typeRaw.isBlank() ? null : parseType(typeRaw);
        int size = limit == null || limit <= 0 ? DEFAULT_LIMIT : Math.min(limit, MAX_LIMIT);

        Cursor parsed = parseCursor(cursor);
        Specification<Task> spec = (root, query, cb) -> {
            List<Predicate> predicates = new ArrayList<>();
            predicates.add(cb.equal(root.get("userId"), userId));
            if (status != null) {
                predicates.add(cb.equal(root.get("status"), status));
            }
            if (type != null) {
                predicates.add(cb.equal(root.get("typeDb"), type.dbValue()));
            }
            if (parsed != null) {
                predicates.add(cb.or(
                        cb.lessThan(root.get("createdAt"), parsed.time()),
                        cb.and(
                                cb.equal(root.get("createdAt"), parsed.time()),
                                cb.lessThan(root.get("id"), parsed.id()))));
            }
            return cb.and(predicates.toArray(Predicate[]::new));
        };

        PageRequest pageRequest = PageRequest.of(0, size + 1,
                Sort.by(Sort.Order.desc("createdAt"), Sort.Order.desc("id")));
        List<Task> rows = taskRepository.findAll(spec, pageRequest).getContent();
        boolean hasMore = rows.size() > size;
        List<Task> page = hasMore ? rows.subList(0, size) : rows;

        List<TaskListItemView> items = page.stream().map(TaskQueryService::toListItem).toList();
        String nextCursor = null;
        if (hasMore && !page.isEmpty()) {
            Task last = page.get(page.size() - 1);
            nextCursor = last.getCreatedAt() + "_" + last.getId();
        }
        return new TaskPageView(items, nextCursor);
    }

    @Transactional(readOnly = true)
    public TaskDetailView detail(UUID userId, UUID taskId) {
        requireReadable(userId);
        Task task = taskRepository.findByIdAndUserId(taskId, userId)
                .orElseThrow(() -> new BizException(ErrorCodes.TASK_NOT_FOUND, 404, "任务不存在或无权访问"));
        MessageFragment fragment = messageQueryFacade.byId(task.getSourceMessageId()).orElse(null);
        return new TaskDetailView(
                task.getId(),
                task.getTitle(),
                task.getType() == null ? null : task.getType().code(),
                task.getType() == null ? null : task.getType().label(),
                Times.of(task.getWindowStart()),
                Times.of(task.getWindowEnd()),
                Times.of(task.getDeadline()),
                task.getPlaceId(),
                placeNameOf(task),
                task.getConfidence(),
                task.getStatus().code(),
                task.getStatus().label(),
                task.getTimePrecision(),
                flattenEvidence(task.getEvidence()),
                task.getSourceMessageId(),
                toSource(fragment),
                task.getDegradedReason(),
                task.getVersion(),
                Times.of(task.getCreatedAt()),
                Times.of(task.getUpdatedAt()));
    }

    @Override
    @Transactional(readOnly = true)
    public Optional<TaskView> byId(UUID userId, UUID taskId) {
        if (userId == null || taskId == null) {
            return Optional.empty();
        }
        return taskRepository.findByIdAndUserId(taskId, userId).map(TaskQueryService::toView);
    }

    @Override
    @Transactional(readOnly = true)
    public List<TaskView> query(UUID userId, String status, int limit) {
        if (userId == null) {
            return List.of();
        }
        int size = limit <= 0 ? DEFAULT_LIMIT : Math.min(limit, MAX_LIMIT);
        TaskStatus parsed = status == null || status.isBlank() ? null : parseStatus(status);
        Specification<Task> spec = (root, query, cb) -> {
            List<Predicate> predicates = new ArrayList<>();
            predicates.add(cb.equal(root.get("userId"), userId));
            if (parsed != null) {
                predicates.add(cb.equal(root.get("status"), parsed));
            }
            return cb.and(predicates.toArray(Predicate[]::new));
        };
        return taskRepository.findAll(spec, PageRequest.of(0, size,
                        Sort.by(Sort.Order.desc("createdAt"), Sort.Order.desc("id"))))
                .getContent()
                .stream()
                .map(TaskQueryService::toView)
                .toList();
    }

    /** 授权判断只走 ConsentFacade，不足由它抛 E5005（403，与 ingest 一致） */
    private void requireReadable(UUID userId) {
        consentFacade.atLeast(userId, ConsentLevel.L1);
    }

    private static TaskStatus parseStatus(String raw) {
        TaskStatus status = TaskStatus.fromCode(raw);
        if (status == null) {
            throw new BizException(ErrorCodes.BAD_REQUEST, 400, "status 只能是 CANDIDATE/PENDING_CONFIRM/CONFIRMED/SCHEDULED/DONE/CANCELLED/EXPIRED");
        }
        return status;
    }

    private static TaskType parseType(String raw) {
        TaskType type = TaskType.fromCode(raw);
        if (type == null) {
            throw new BizException(ErrorCodes.BAD_REQUEST, 400, "type 只能是 PICKUP/PAYMENT/BOOKING/RETURN/APPOINTMENT");
        }
        return type;
    }

    private static Cursor parseCursor(String cursor) {
        if (cursor == null || cursor.isBlank()) {
            return null;
        }
        String value = cursor.trim();
        int sep = value.lastIndexOf('_');
        if (sep <= 0 || sep == value.length() - 1) {
            throw new BizException(ErrorCodes.BAD_REQUEST, 400, "cursor 格式应为 <ISO时间>_<UUID>");
        }
        try {
            return new Cursor(OffsetDateTime.parse(value.substring(0, sep)),
                    UUID.fromString(value.substring(sep + 1)));
        } catch (DateTimeParseException | IllegalArgumentException e) {
            throw new BizException(ErrorCodes.BAD_REQUEST, 400, "cursor 不是合法的时间或编号");
        }
    }

    /**
     * B6：把库里带信封的 evidence 投影成 5.7.3:301 的扁平映射。
     *
     * <p>库内结构：{@code {sourceType, fingerprint, evidence:{type:{span,text},...}, confidenceParts, degraded, degradedReason}}
     * <p>出参结构：{@code {type:{span,text}, title:{span,text}, typeEvidenceMissing:true, ...}}
     *
     * <p>只做投影，<b>不改库、不改文档</b>——jsonb 一旦有生产数据，改形状就要迁移。
     */
    @SuppressWarnings("unchecked")
    static Map<String, Object> flattenEvidence(Map<String, Object> stored) {
        Map<String, Object> flat = new java.util.LinkedHashMap<>();
        if (stored == null || stored.isEmpty()) {
            return flat;
        }
        Object inner = stored.get("evidence");
        if (inner instanceof Map<?, ?> spans) {
            spans.forEach((field, node) -> flat.put(String.valueOf(field), node));
        }
        // #33：置信度明细也要能被解释，否则前端只看到一个数字
        copyConfidence(stored, flat, "confidenceTotal");
        copyConfidence(stored, flat, "confidenceParts");
        copyConfidence(stored, flat, "confidencePartsUsed");
        copyConfidence(stored, flat, "confidenceExplain");
        if (Boolean.TRUE.equals(stored.get("degraded"))) {
            flat.put("degraded", true);
            Object reason = stored.get("degradedReason");
            if (reason != null) {
                flat.put("degradedReason", reason);
            }
        }
        return flat;
    }

    /** 地点名从 task.evidence.place 取（#32 对齐结果），没有则返回 null */
    @SuppressWarnings("unchecked")
    private static String placeNameOf(Task task) {
        if (task.getPlaceId() == null || task.getEvidence() == null) {
            return null;
        }
        Object place = task.getEvidence().get("place");
        if (place instanceof Map<?, ?> map) {
            Object name = map.get("alignedName");
            return name == null ? null : String.valueOf(name);
        }
        return null;
    }

    /**
     * 任务修订历史（F09 溯源）：按版本号倒序，最近的变更在前。
     *
     * @param limit 1..50，默认 20
     */
    @Transactional(readOnly = true)
    public List<TaskRevisionView> revisions(UUID userId, UUID taskId, Integer limit, Integer beforeVersion) {
        consentFacade.atLeast(userId, ConsentLevel.L1);
        taskRepository.findByIdAndUserId(taskId, userId)
                .orElseThrow(() -> new BizException(ErrorCodes.TASK_NOT_FOUND, 404, "任务不存在或无权访问"));
        // 与 /tasks 一致：null 或 <=0 取默认值，超上限封顶
        int size = limit == null || limit <= 0 ? DEFAULT_REVISION_LIMIT : Math.min(MAX_REVISION_LIMIT, limit);
        List<com.soothingtech.glean.task.domain.TaskRevision> rows = beforeVersion == null
                ? revisionRepository.findByTaskIdOrderByVersionDesc(taskId, PageRequest.of(0, size))
                : revisionRepository.findByTaskIdAndVersionLessThanOrderByVersionDesc(
                        taskId, beforeVersion, PageRequest.of(0, size));
        return rows
                .stream()
                .map(revision -> new TaskRevisionView(
                        revision.getId(),
                        revision.getTaskId(),
                        revision.getVersion(),
                        revision.getAction(),
                        projectRevisionFields(revision.getBefore()),
                        projectRevisionFields(revision.getAfter()),
                        revision.getActor(),
                        Times.of(revision.getCreatedAt())))
                .toList();
    }

    /** 修订快照允许对外暴露的字段（只增不改，按需扩展） */
    private static final java.util.List<String> REVISION_WHITELIST =
            java.util.List.of("status", "title", "deadline", "type", "windowStart", "windowEnd");

    /**
     * 修订快照只透出白名单字段：jsonb 将来可能写入 evidence/原文等敏感内容，
     * 原样透传会在接口层泄露（评审 P76-1）。
     */
    private static Map<String, Object> projectRevisionFields(Map<String, Object> raw) {
        if (raw == null || raw.isEmpty()) {
            return Map.of();
        }
        Map<String, Object> projected = new java.util.LinkedHashMap<>();
        for (String key : REVISION_WHITELIST) {
            if (raw.containsKey(key)) {
                projected.put(key, raw.get(key));
            }
        }
        return projected;
    }

    /** #33：置信度明细也要能被解释，否则前端只看到一个数字 */
    private static void copyConfidence(Map<String, Object> stored, Map<String, Object> flat, String key) {
        Object value = stored.get(key);
        if (value != null) {
            flat.put(key, value);
        }
    }

    private static TaskSourceView toSource(MessageFragment fragment) {
        if (fragment == null) {
            return null;
        }
        return new TaskSourceView(
                fragment.id(),
                fragment.text(),
                Times.of(fragment.capturedAt()),
                fragment.conversationId(),
                fragment.sourceId() == null ? null : fragment.sourceId().code());
    }

    private static TaskListItemView toListItem(Task task) {
        return new TaskListItemView(
                task.getId(),
                task.getTitle(),
                task.getType() == null ? null : task.getType().code(),
                task.getType() == null ? null : task.getType().label(),
                Times.of(task.getWindowStart()),
                Times.of(task.getWindowEnd()),
                Times.of(task.getDeadline()),
                task.getPlaceId(),
                placeNameOf(task),
                task.getConfidence(),
                task.getStatus().code(),
                task.getStatus().label(),
                task.getTimePrecision(),
                task.getDegradedReason(),
                task.getVersion(),
                task.getSourceMessageId(),
                Times.of(task.getCreatedAt()),
                Times.of(task.getUpdatedAt()));
    }

    private static TaskView toView(Task task) {
        return new TaskView(
                task.getId(),
                task.getUserId(),
                task.getSourceMessageId(),
                task.getTitle(),
                task.getType() == null ? null : task.getType().code(),
                Times.of(task.getWindowStart()),
                Times.of(task.getWindowEnd()),
                Times.of(task.getDeadline()),
                task.getPlaceId(),
                placeNameOf(task),
                task.getConfidence() == null ? 0.0 : task.getConfidence().doubleValue(),
                task.getStatus().code(),
                task.getEvidence() == null ? Map.of() : task.getEvidence(),
                task.getDegradedReason(),
                task.getVersion(),
                Times.of(task.getCreatedAt()),
                Times.of(task.getUpdatedAt()));
    }

    private record Cursor(OffsetDateTime time, UUID id) {
    }
}