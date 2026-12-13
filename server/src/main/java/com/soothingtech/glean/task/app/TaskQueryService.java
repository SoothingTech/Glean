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
import com.soothingtech.glean.task.api.dto.SyncChangeView;
import com.soothingtech.glean.task.api.dto.SyncChangesView;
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
import java.util.LinkedHashMap;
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
    /** 增量同步默认/上限条数 */
    private static final int DEFAULT_SYNC_LIMIT = 100;
    private static final int MAX_SYNC_LIMIT = 200;
    /** 修订历史默认返回条数与上限 */
    private static final int DEFAULT_REVISION_LIMIT = 20;
    private static final int MAX_REVISION_LIMIT = 50;

    private final TaskRepository taskRepository;
    private final com.soothingtech.glean.task.domain.TaskRevisionRepository revisionRepository;
    private final com.soothingtech.glean.task.domain.TaskMergedSourceRepository mergedSourceRepository;
    private final MessageQueryFacade messageQueryFacade;
    private final ConsentFacade consentFacade;

    public TaskQueryService(TaskRepository taskRepository,
                            com.soothingtech.glean.task.domain.TaskRevisionRepository revisionRepository,
                            com.soothingtech.glean.task.domain.TaskMergedSourceRepository mergedSourceRepository,
                            MessageQueryFacade messageQueryFacade,
                            ConsentFacade consentFacade) {
        this.taskRepository = taskRepository;
        this.revisionRepository = revisionRepository;
        this.mergedSourceRepository = mergedSourceRepository;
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
                Times.of(task.getUpdatedAt()),
                task.getPlaceText(),
                task.getSenderLabel(),
                task.getNote(),
                task.getAiOptimizeStatus().code(),
                task.getAiOptimizeReason(),
                task.hasRawSnapshot());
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
    public Map<UUID, TaskView> byIds(UUID userId, java.util.Collection<UUID> taskIds) {
        if (userId == null || taskIds == null || taskIds.isEmpty()) {
            return Map.of();
        }
        Map<UUID, TaskView> result = new LinkedHashMap<>();
        for (Task task : taskRepository.findAllById(taskIds)) {
            if (userId.equals(task.getUserId())) {
                result.put(task.getId(), toView(task));
            }
        }
        return result;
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
        copyConfidence(stored, flat, "aiOptimizeTrace");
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
/**
     * 增量变更集（5.7.3.7 `/sync/changes`）：客户端重连后按游标拉取。
     *
     * <p>游标格式 `<updatedAt ISO>_<id>`，顺序按 (updatedAt DESC, id DESC)；
     * 同一时刻的多条用 id 作次级键，服务端在内存里再裁一次，避免边界重复。
     *
     * <p>已知限制：只覆盖 task（plan/reminder/view 的变更后续接），且**不含删除墓碑**——
     * 客户端需以全量刷新兜底。
     */
    @Transactional(readOnly = true)
    public SyncChangesView changes(UUID userId, String sinceRaw, Integer limit) {
        consentFacade.atLeast(userId, ConsentLevel.L1);
        int size = limit == null ? DEFAULT_SYNC_LIMIT : Math.max(1, Math.min(MAX_SYNC_LIMIT, limit));

        SyncCursor cursor = parseSyncCursor(sinceRaw);
        // 多取 2 条：游标指向的那条可能也在结果里，且要判断"还有没有下一页"
        int fetchSize = size + 2;
        List<Task> fetched = cursor == null
                ? taskRepository.findByUserIdOrderByUpdatedAtDescIdDesc(userId, PageRequest.of(0, fetchSize))
                : taskRepository.findByUserIdAndUpdatedAtLessThanEqualOrderByUpdatedAtDescIdDesc(
                        userId, cursor.updatedAt(), PageRequest.of(0, fetchSize));

        List<Task> filtered = new ArrayList<>();
        for (Task task : fetched) {
            if (cursor == null || afterCursor(task, cursor)) {
                filtered.add(task);
            }
        }
        boolean hasMore = filtered.size() > size;
        List<Task> page = filtered.size() > size ? filtered.subList(0, size) : filtered;
        String nextCursor = page.isEmpty() ? null : toCursor(page.get(page.size() - 1));

        List<SyncChangeView> items = page.stream()
                .map(task -> new SyncChangeView("task", task.getId(), task.getStatus().code(),
                        task.getVersion(), Times.of(task.getUpdatedAt())))
                .toList();
        return new SyncChangesView(items, hasMore ? nextCursor : null, OffsetDateTime.now());
    }

    /** 游标之后：updatedAt 更早，或同一时刻 id 更小（DESC 排序） */
    private static boolean afterCursor(Task task, SyncCursor cursor) {
        OffsetDateTime updatedAt = Times.of(task.getUpdatedAt());
        if (updatedAt.isBefore(cursor.updatedAt())) {
            return true;
        }
        return updatedAt.isEqual(cursor.updatedAt()) && task.getId().compareTo(cursor.id()) < 0;
    }

    private static String toCursor(Task task) {
        return Times.of(task.getUpdatedAt()) + "_" + task.getId();
    }

    private static SyncCursor parseSyncCursor(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        int split = raw.lastIndexOf('_');
        if (split <= 0 || split == raw.length() - 1) {
            throw new BizException(ErrorCodes.BAD_REQUEST, 400, "since 游标格式应为 <时间>_<id>");
        }
        try {
            return new SyncCursor(OffsetDateTime.parse(raw.substring(0, split)),
                    UUID.fromString(raw.substring(split + 1)));
        } catch (RuntimeException e) {
            throw new BizException(ErrorCodes.BAD_REQUEST, 400, "since 游标格式应为 <时间>_<id>");
        }
    }

    /** 增量同步游标（与列表的 Cursor 区分开） */
    private record SyncCursor(OffsetDateTime updatedAt, UUID id) {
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
            java.util.List.of("status", "title", "deadline", "type", "windowStart", "windowEnd",
                    "placeText", "note");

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
        Map<String, Object> meta = fragment.metadata() == null ? Map.of() : fragment.metadata();
        String conversationName = firstNonBlank(
                asString(meta.get("conversationName")),
                asString(meta.get("groupName")),
                fragment.conversationId());
        return new TaskSourceView(
                fragment.id(),
                fragment.text(),
                Times.of(fragment.capturedAt()),
                fragment.conversationId(),
                fragment.sourceId() == null ? null : fragment.sourceId().code(),
                fragment.sourceId() == null ? null : fragment.sourceId().label(),
                conversationName,
                asString(meta.get("appName")),
                asString(fragment.senderId()));
    }

    private static String asString(Object value) {
        if (value == null) {
            return null;
        }
        String text = String.valueOf(value).trim();
        return text.isEmpty() ? null : text;
    }

    private static String firstNonBlank(String... values) {
        for (String v : values) {
            String clean = asString(v);
            if (clean != null) {
                return clean;
            }
        }
        return null;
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
                Times.of(task.getUpdatedAt()),
                task.getAiOptimizeStatus().code(),
                task.getAiOptimizeReason(),
                task.hasRawSnapshot());
    }

    private static TaskView toView(Task task) {
        return new TaskView(
                task.getId(),
                task.getUserId(),
                task.getSourceMessageId(),
                task.getTitle(),
                task.getType() == null ? null : task.getType().code(),
                task.getType() == null ? null : task.getType().label(),
                Times.of(task.getWindowStart()),
                Times.of(task.getWindowEnd()),
                Times.of(task.getDeadline()),
                task.getPlaceId(),
                placeNameOf(task),
                task.getPlaceText(),
                task.getSenderLabel(),
                task.getNote(),
                task.getTimePrecision(),
                task.getConfidence() == null ? 0.0 : task.getConfidence().doubleValue(),
                task.getStatus().code(),
                task.getEvidence() == null ? Map.of() : task.getEvidence(),
                task.getDegradedReason(),
                task.getVersion(),
                Times.of(task.getCreatedAt()),
                Times.of(task.getUpdatedAt()),
                task.getAiOptimizeStatus().code(),
                task.getAiOptimizeReason(),
                task.hasRawSnapshot());
    }

    @Override
    @Transactional(readOnly = true)
    public List<com.soothingtech.glean.task.facade.TaskHistoryEntry> history(
            UUID userId, String kind, int days, int limit) {
        int safeDays = Math.max(1, Math.min(days, 30));
        int safeLimit = Math.max(1, Math.min(limit, MAX_LIMIT));
        boolean isAuto = "AUTO".equalsIgnoreCase(kind);
        List<String> actions = isAuto
                ? List.of(
                        com.soothingtech.glean.task.domain.TaskRevision.ACTION_CREATED,
                        com.soothingtech.glean.task.domain.TaskRevision.ACTION_AI_OPTIMIZED)
                : List.of(
                        com.soothingtech.glean.task.domain.TaskRevision.ACTION_CONFIRMED,
                        com.soothingtech.glean.task.domain.TaskRevision.ACTION_CANCELLED);

        OffsetDateTime since = OffsetDateTime.now().minusDays(safeDays);
        List<com.soothingtech.glean.task.domain.TaskRevision> revs = revisionRepository.findUserRevisionsSince(
                userId, actions, since, PageRequest.of(0, safeLimit * 3));

        // 每个任务只保留最近一次符合口径的记录，严格区分系统自动入程与人工已处理
        Map<UUID, com.soothingtech.glean.task.domain.TaskRevision> latestByTask = new LinkedHashMap<>();
        for (com.soothingtech.glean.task.domain.TaskRevision rev : revs) {
            if (latestByTask.containsKey(rev.getTaskId())) {
                continue;
            }
            if (isAuto) {
                boolean bySystem = "system:ingest".equals(rev.getActor())
                        || InboxOptimizeService.ACTOR_SYSTEM_AI.equals(rev.getActor());
                Object afterStatus = rev.getAfter() == null ? null : rev.getAfter().get("status");
                if (!bySystem || !TaskStatus.CONFIRMED.code().equals(String.valueOf(afterStatus))) {
                    continue;
                }
            } else {
                if ("system:ingest".equals(rev.getActor())
                        || InboxOptimizeService.ACTOR_SYSTEM_AI.equals(rev.getActor())) {
                    continue;
                }
            }
            latestByTask.put(rev.getTaskId(), rev);
            if (latestByTask.size() >= safeLimit) {
                break;
            }
        }
        if (latestByTask.isEmpty()) {
            return List.of();
        }

        Map<UUID, Task> taskMap = new LinkedHashMap<>();
        for (Task t : taskRepository.findAllById(latestByTask.keySet())) {
            if (userId.equals(t.getUserId())) {
                taskMap.put(t.getId(), t);
            }
        }

        List<com.soothingtech.glean.task.facade.TaskHistoryEntry> out = new ArrayList<>();
        for (Map.Entry<UUID, com.soothingtech.glean.task.domain.TaskRevision> entry : latestByTask.entrySet()) {
            Task task = taskMap.get(entry.getKey());
            if (task == null) {
                continue;
            }
            com.soothingtech.glean.task.domain.TaskRevision rev = entry.getValue();
            TaskStatus cur = task.getStatus();
            boolean canReopen = cur == TaskStatus.CONFIRMED
                    || cur == TaskStatus.SCHEDULED
                    || cur == TaskStatus.CANCELLED;
            boolean canRemoveFromPlan = cur == TaskStatus.CONFIRMED
                    || cur == TaskStatus.SCHEDULED;
            out.add(new com.soothingtech.glean.task.facade.TaskHistoryEntry(
                    task.getId(),
                    task.getTitle(),
                    task.getType() == null ? null : task.getType().code(),
                    task.getType() == null ? null : task.getType().label(),
                    cur.code(),
                    cur.label(),
                    isAuto ? "AUTO" : "HANDLED",
                    rev.getAction(),
                    Times.of(rev.getCreatedAt()),
                    Times.of(task.getWindowStart()),
                    Times.of(task.getWindowEnd()),
                    Times.of(task.getDeadline()),
                    task.getSourceMessageId(),
                    task.getVersion(),
                    canReopen,
                    canRemoveFromPlan));
        }
        return out;
    }

    @Override
    @Transactional(readOnly = true)
    public Map<UUID, List<UUID>> mergedMessageIds(java.util.Collection<UUID> taskIds) {
        if (taskIds == null || taskIds.isEmpty()) {
            return Map.of();
        }
        Map<UUID, List<UUID>> grouped = new LinkedHashMap<>();
        for (com.soothingtech.glean.task.domain.TaskMergedSource row :
                mergedSourceRepository.findByTaskIdInOrderByMergedAtAsc(taskIds)) {
            grouped.computeIfAbsent(row.getTaskId(), k -> new ArrayList<>()).add(row.getMessageId());
        }
        return grouped;
    }

    private record Cursor(OffsetDateTime time, UUID id) {
    }
}