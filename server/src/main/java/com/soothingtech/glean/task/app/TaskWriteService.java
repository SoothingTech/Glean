package com.soothingtech.glean.task.app;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.soothingtech.glean.account.domain.ConsentLevel;
import com.soothingtech.glean.account.facade.ConsentFacade;
import com.soothingtech.glean.common.BizException;
import com.soothingtech.glean.common.ErrorCodes;
import com.soothingtech.glean.task.api.dto.TaskDetailView;
import com.soothingtech.glean.task.api.dto.UpdateTaskRequest;
import com.soothingtech.glean.task.domain.Task;
import com.soothingtech.glean.task.domain.TaskRepository;
import com.soothingtech.glean.task.domain.TaskRevision;
import com.soothingtech.glean.task.domain.TaskRevisionRepository;
import com.soothingtech.glean.task.domain.TaskStatus;
import com.soothingtech.glean.task.domain.TaskType;
import com.soothingtech.glean.task.facade.TaskConfirmedEvent;
import com.soothingtech.glean.task.facade.TaskLifecycleFeedbackEvent;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.data.domain.PageRequest;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Duration;
import java.time.OffsetDateTime;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;

/**
 * 任务写路径（#34）：编辑、确认、完成、取消、撤销。
 *
 * <p>约定：
 * <ul>
 *   <li>所有写操作都要求 L1 授权（与读侧一致，入口处校验）</li>
 *   <li>携带 {@code If-Match} 版本号；不一致抛 E5003，避免静默覆盖</li>
 *   <li>状态迁移只能走 {@link Task#changeStatus(TaskStatus)}，非法迁移抛 E2006</li>
 *   <li>每次写入都落一条 {@code task_revision}，撤销据此回滚</li>
 * </ul>
 */
@Service
public class TaskWriteService {

    private static final Logger log = LoggerFactory.getLogger(TaskWriteService.class);

    /** 撤销时间窗（5.7.3.4：5 分钟内有效） */
    private static final Duration UNDO_WINDOW = Duration.ofMinutes(5);
    private static final int TITLE_MAX = 60;
    private static final int SENDER_LABEL_MAX = 64;
    private static final int PLACE_TEXT_MAX = 120;
    private static final int NOTE_MAX = 500;

    private final TaskRepository taskRepository;
    private final TaskRevisionRepository revisionRepository;
    private final TaskQueryService queryService;
    private final ConsentFacade consentFacade;
    private final ApplicationEventPublisher eventPublisher;
    /** TaskClosed 事件发布（5.4.2）；发布失败只告警，不影响写入 */
    private final org.springframework.data.redis.core.StringRedisTemplate redis;
    private final String taskClosedStreamKey;
    private final long taskClosedMaxLen;

    public TaskWriteService(TaskRepository taskRepository,
                            TaskRevisionRepository revisionRepository,
                            TaskQueryService queryService,
                            ConsentFacade consentFacade,
                            ApplicationEventPublisher eventPublisher,
                            org.springframework.data.redis.core.StringRedisTemplate redis,
                            @org.springframework.beans.factory.annotation.Value(
                                    "${glean.events.task-closed-key:glean:events:task_closed}")
                            String taskClosedStreamKey,
                            @org.springframework.beans.factory.annotation.Value(
                                    "${glean.events.stream-maxlen:100000}")
                            long taskClosedMaxLen) {
        this.taskRepository = taskRepository;
        this.revisionRepository = revisionRepository;
        this.queryService = queryService;
        this.consentFacade = consentFacade;
        this.eventPublisher = eventPublisher;
        this.redis = redis;
        this.taskClosedStreamKey = taskClosedStreamKey;
        this.taskClosedMaxLen = taskClosedMaxLen;
    }

    @Transactional
    public TaskDetailView update(UUID userId, UUID taskId, Integer expectedVersion, UpdateTaskRequest request) {
        requireWritable(userId);
        Task task = load(userId, taskId);
        checkVersion(task, expectedVersion);
        Map<String, Object> before = snapshot(task);

        if (request.clear() != null) {
            for (String field : request.clear()) {
                if (field == null) {
                    continue;
                }
                switch (field.trim()) {
                    case "windowStart" -> task.setWindowStart(null);
                    case "windowEnd" -> task.setWindowEnd(null);
                    case "deadline" -> task.setDeadline(null);
                    case "senderLabel" -> task.setSenderLabel(null);
                    case "placeText" -> task.setPlaceText(null);
                    case "note" -> task.setNote(null);
                    default -> {
                        // 忽略未知清空字段，避免向前兼容问题
                    }
                }
            }
        }
        if (request.title() != null) {
            String title = request.title().trim();
            if (title.isEmpty() || title.length() > TITLE_MAX) {
                throw new BizException(ErrorCodes.TASK_VALIDATION_FAILED, 400,
                        "标题长度需在 1.." + TITLE_MAX + " 之间");
            }
            task.setTitle(title);
        }
        if (request.type() != null) {
            task.setType(parseType(request.type()));
        }
        if (request.windowStart() != null) {
            task.setWindowStart(request.windowStart());
        }
        if (request.windowEnd() != null) {
            task.setWindowEnd(request.windowEnd());
        }
        if (request.deadline() != null) {
            task.setDeadline(request.deadline());
        }
        if (request.placeId() != null) {
            task.setPlaceId(request.placeId());
        }
        if (request.senderLabel() != null) {
            String val = request.senderLabel().trim();
            if (val.length() > SENDER_LABEL_MAX) {
                throw new BizException(ErrorCodes.TASK_VALIDATION_FAILED, 400,
                        "发件人身份长度不能超过 " + SENDER_LABEL_MAX);
            }
            task.setSenderLabel(val.isEmpty() ? null : val);
        }
        if (request.placeText() != null) {
            String val = request.placeText().trim();
            if (val.length() > PLACE_TEXT_MAX) {
                throw new BizException(ErrorCodes.TASK_VALIDATION_FAILED, 400,
                        "地点长度不能超过 " + PLACE_TEXT_MAX);
            }
            task.setPlaceText(val.isEmpty() ? null : val);
        }
        if (request.note() != null) {
            String val = request.note().trim();
            if (val.length() > NOTE_MAX) {
                throw new BizException(ErrorCodes.TASK_VALIDATION_FAILED, 400,
                        "备注长度不能超过 " + NOTE_MAX);
            }
            task.setNote(val.isEmpty() ? null : val);
        }

        ensureWindowOrder(task);
        // saveAndFlush：@Version 必须在写 task_revision 之前自增，
        // 否则修订记录会与建任务时的 version=0 撞唯一键 (task_id, version)
        Task saved = taskRepository.saveAndFlush(task);
        record(saved, TaskRevision.ACTION_UPDATED, before);
        boolean windowTouched = request.windowStart() != null || request.windowEnd() != null
                || (request.clear() != null && (request.clear().contains("windowStart")
                        || request.clear().contains("windowEnd")));
        if (windowTouched
                && saved.getWindowStart() != null
                && (saved.getStatus() == TaskStatus.CONFIRMED || saved.getStatus() == TaskStatus.SCHEDULED)) {
            eventPublisher.publishEvent(new TaskConfirmedEvent(userId, saved.getId()));
        }
        return queryService.detail(userId, taskId);
    }

    @Transactional
    public TaskDetailView confirm(UUID userId, UUID taskId, Integer expectedVersion) {
        return transition(userId, taskId, expectedVersion, TaskStatus.CONFIRMED,
                TaskRevision.ACTION_CONFIRMED);
    }

    @Transactional
    public TaskDetailView done(UUID userId, UUID taskId, Integer expectedVersion) {
        return transition(userId, taskId, expectedVersion, TaskStatus.DONE,
                TaskRevision.ACTION_DONE);
    }

    @Transactional
    public TaskDetailView cancel(UUID userId, UUID taskId, Integer expectedVersion) {
        return transition(userId, taskId, expectedVersion, TaskStatus.CANCELLED,
                TaskRevision.ACTION_CANCELLED);
    }

    /**
     * 撤回至收件箱 / 恢复已忽略事项：CONFIRMED / SCHEDULED / CANCELLED → PENDING_CONFIRM。
     * 属于受控回滚，不经正向状态机表；若原状态已入程，同步发布 TaskClosed 释放排程与提醒。
     */
    @Transactional
    public TaskDetailView reopen(UUID userId, UUID taskId, Integer expectedVersion) {
        requireWritable(userId);
        Task task = load(userId, taskId);
        checkVersion(task, expectedVersion);

        TaskStatus current = task.getStatus();
        if (current == TaskStatus.PENDING_CONFIRM) {
            return queryService.detail(userId, taskId);
        }
        if (current != TaskStatus.CONFIRMED
                && current != TaskStatus.SCHEDULED
                && current != TaskStatus.CANCELLED) {
            throw new BizException(ErrorCodes.TASK_ILLEGAL_TRANSITION, 409,
                    "当前状态（" + current.label() + "）不支持撤回或恢复至收件箱");
        }

        Map<String, Object> before = snapshot(task);
        task.restoreStatus(TaskStatus.PENDING_CONFIRM);
        Task saved = taskRepository.saveAndFlush(task);
        record(saved, TaskRevision.ACTION_REOPENED, before);
        if (current == TaskStatus.CONFIRMED || current == TaskStatus.SCHEDULED) {
            eventPublisher.publishEvent(new TaskLifecycleFeedbackEvent(
                    userId,
                    saved.getId(),
                    TaskLifecycleFeedbackEvent.ACTION_REOPEN_INBOX,
                    saved.getType() == null ? null : saved.getType().code(),
                    saved.getTitle(),
                    saved.getPlaceText(),
                    saved.getDeadline(),
                    OffsetDateTime.now()));
            publishTaskClosedAfterCommit(userId, taskId, TaskStatus.PENDING_CONFIRM);
        }
        return queryService.detail(userId, taskId);
    }

    /**
     * 撤销最近一次写入：时间窗内把状态还原到修订记录里的 before。
     * 已撤销过（最后一次就是 UNDONE）或超时都拒绝，避免连锁回滚。
     */
    @Transactional
    public TaskDetailView undo(UUID userId, UUID taskId) {
        requireWritable(userId);
        Task task = load(userId, taskId);
        java.util.List<TaskRevision> recent = revisionRepository
                .findByTaskIdOrderByVersionDesc(taskId, PageRequest.of(0, 2));
        if (recent.isEmpty()) {
            throw new BizException(ErrorCodes.TASK_UNDO_EXPIRED, 409, "没有可撤销的变更");
        }
        TaskRevision last = recent.get(0);
        // 若确认入程后系统紧接着自动追加了 system:plan -> SCHEDULED 派生修订，穿透回滚到触发该入程的原始动作
        if ("SCHEDULED".equals(last.getAction())
                && "system:plan".equals(last.getActor())
                && recent.size() > 1) {
            last = recent.get(1);
        }

        if (TaskRevision.ACTION_UNDONE.equals(last.getAction())) {
            throw new BizException(ErrorCodes.TASK_UNDO_EXPIRED, 409, "最近一次变更已被撤销");
        }
        if (last.getCreatedAt() == null
                || last.getCreatedAt().plus(UNDO_WINDOW).isBefore(OffsetDateTime.now())) {
            throw new BizException(ErrorCodes.TASK_UNDO_EXPIRED, 409, "撤销窗口已过（5 分钟）");
        }

        TaskStatus previous = TaskStatus.fromCode(String.valueOf(last.getBefore().get("status")));
        if (previous == null) {
            throw new BizException(ErrorCodes.TASK_UNDO_EXPIRED, 409, "该变更不可撤销");
        }

        TaskStatus current = task.getStatus();
        Map<String, Object> before = snapshot(task);
        task.restoreStatus(previous);
        Task saved = taskRepository.saveAndFlush(task);
        record(saved, TaskRevision.ACTION_UNDONE, before);
        if ((current == TaskStatus.CONFIRMED || current == TaskStatus.SCHEDULED)
                && previous != TaskStatus.CONFIRMED
                && previous != TaskStatus.SCHEDULED) {
            publishTaskClosedAfterCommit(userId, taskId, previous);
        }
        if ((current == TaskStatus.DONE || current == TaskStatus.PENDING_CONFIRM)
                && (previous == TaskStatus.CONFIRMED || previous == TaskStatus.SCHEDULED)) {
            eventPublisher.publishEvent(new TaskLifecycleFeedbackEvent(
                    userId,
                    saved.getId(),
                    TaskLifecycleFeedbackEvent.ACTION_UNDO_REVERT,
                    saved.getType() == null ? null : saved.getType().code(),
                    saved.getTitle(),
                    saved.getPlaceText(),
                    saved.getDeadline(),
                    OffsetDateTime.now()));
        }
        return queryService.detail(userId, taskId);
    }

    private TaskDetailView transition(UUID userId, UUID taskId, Integer expectedVersion,
                                       TaskStatus target, String action) {
        requireWritable(userId);
        Task task = load(userId, taskId);
        checkVersion(task, expectedVersion);

        // 同状态（或确认时已进入 SCHEDULED）幂等：重复确认/完成不报错，也不写修订
        if (task.getStatus() == target
                || (target == TaskStatus.CONFIRMED && task.getStatus() == TaskStatus.SCHEDULED)) {
            if (target == TaskStatus.CONFIRMED && task.getStatus() == TaskStatus.CONFIRMED) {
                eventPublisher.publishEvent(new TaskConfirmedEvent(userId, task.getId()));
            }
            return queryService.detail(userId, taskId);
        }

        Map<String, Object> before = snapshot(task);
        task.changeStatus(target);   // 非法迁移抛 E2006
        Task saved = taskRepository.saveAndFlush(task);
        record(saved, action, before);
        if (target == TaskStatus.CONFIRMED) {
            eventPublisher.publishEvent(new TaskConfirmedEvent(userId, saved.getId()));
        } else if (target == TaskStatus.DONE || target == TaskStatus.CANCELLED) {
            if (target == TaskStatus.DONE) {
                eventPublisher.publishEvent(new TaskLifecycleFeedbackEvent(
                        userId,
                        saved.getId(),
                        TaskLifecycleFeedbackEvent.ACTION_TASK_DONE,
                        saved.getType() == null ? null : saved.getType().code(),
                        saved.getTitle(),
                        saved.getPlaceText(),
                        saved.getDeadline(),
                        OffsetDateTime.now()));
            }
            publishTaskClosedAfterCommit(userId, taskId, target);
        }
        return queryService.detail(userId, taskId);
    }

    /**
     * 发布 TaskClosed（5.4.2）：plan/remind 订阅后立刻释放时段、注销提醒。
     *
     * <p>事务提交后才发，避免回滚的任务也把事件发出去；发送失败只告警——
     * 排程侧还有「重排时对账」兜底，事件丢失不会造成永久残留。
     */
    private void publishTaskClosedAfterCommit(UUID userId, UUID taskId, TaskStatus status) {
        Runnable publish = () -> {
            try {
                java.util.Map<String, String> payload = new java.util.LinkedHashMap<>();
                payload.put("eventId", java.util.UUID.randomUUID().toString());
                payload.put("eventType", "TaskClosed");
                payload.put("taskId", taskId.toString());
                payload.put("userId", userId.toString());
                payload.put("status", status.code());
                payload.put("closedAt", OffsetDateTime.now().toString());
                redis.opsForStream().add(
                        org.springframework.data.redis.connection.stream.StreamRecords
                                .mapBacked(payload).withStreamKey(taskClosedStreamKey));
                // 裁剪单独 try：裁剪失败不能让「事件已发出」变成「发送失败」（否则会重复 XADD）
                if (taskClosedMaxLen > 0) {
                    try {
                        redis.opsForStream().trim(taskClosedStreamKey, taskClosedMaxLen, true);
                    } catch (RuntimeException trimError) {
                        log.debug("TaskClosed 流裁剪失败（不影响发送）: {}", trimError.getMessage());
                    }
                }
            } catch (RuntimeException e) {
                log.warn("发布 TaskClosed 失败 taskId={}: {}", taskId, e.getMessage());
            }
        };
        if (org.springframework.transaction.support.TransactionSynchronizationManager.isSynchronizationActive()) {
            org.springframework.transaction.support.TransactionSynchronizationManager.registerSynchronization(
                    new org.springframework.transaction.support.TransactionSynchronization() {
                        @Override
                        public void afterCommit() {
                            publish.run();
                        }
                    });
        } else {
            publish.run();
        }
    }

    private Task load(UUID userId, UUID taskId) {
        return taskRepository.findByIdAndUserId(taskId, userId)
                .orElseThrow(() -> new BizException(ErrorCodes.TASK_NOT_FOUND, 404, "任务不存在或无权访问"));
    }

    private void checkVersion(Task task, Integer expectedVersion) {
        if (expectedVersion != null && expectedVersion != task.getVersion()) {
            throw new BizException(ErrorCodes.VERSION_CONFLICT, 409,
                    "版本冲突：期望 " + expectedVersion + "，实际 " + task.getVersion());
        }
    }

    private static TaskType parseType(String raw) {
        try {
            return TaskType.fromCode(raw.trim().toUpperCase(java.util.Locale.ROOT));
        } catch (RuntimeException e) {
            throw new BizException(ErrorCodes.TASK_VALIDATION_FAILED, 400, "未知任务类型：" + raw);
        }
    }

    private static void ensureWindowOrder(Task task) {
        if (task.getWindowStart() != null && task.getWindowEnd() != null
                && task.getWindowEnd().isBefore(task.getWindowStart())) {
            throw new BizException(ErrorCodes.TASK_VALIDATION_FAILED, 400, "结束时间不能早于开始时间");
        }
    }

    private void record(Task task, String action, Map<String, Object> before) {
        revisionRepository.save(new TaskRevision(
                task.getId(), task.getVersion(), action, before, snapshot(task), null));
    }

    private static Map<String, Object> snapshot(Task task) {
        Map<String, Object> map = new LinkedHashMap<>();
        map.put("status", task.getStatus().code());
        map.put("title", task.getTitle());
        map.put("type", task.getType() == null ? null : task.getType().code());
        map.put("version", task.getVersion());
        map.put("windowStart", task.getWindowStart() == null ? null : task.getWindowStart().toString());
        map.put("windowEnd", task.getWindowEnd() == null ? null : task.getWindowEnd().toString());
        map.put("deadline", task.getDeadline() == null ? null : task.getDeadline().toString());
        map.put("senderLabel", task.getSenderLabel());
        map.put("placeText", task.getPlaceText());
        map.put("note", task.getNote());
        return map;
    }

    private void requireWritable(UUID userId) {
        consentFacade.atLeast(userId, ConsentLevel.L1);
    }
}
