package com.soothingtech.glean.task.app;

import com.soothingtech.glean.common.BizException;
import com.soothingtech.glean.common.ErrorCodes;
import com.soothingtech.glean.ingest.facade.MessageFragment;
import com.soothingtech.glean.ingest.facade.MessageQueryFacade;
import com.soothingtech.glean.task.api.dto.TaskPageView;
import com.soothingtech.glean.task.api.dto.TaskView;
import com.soothingtech.glean.task.domain.TaskEntity;
import com.soothingtech.glean.task.domain.TaskRepository;
import com.soothingtech.glean.task.domain.TaskStatus;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.data.domain.PageRequest;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.OffsetDateTime;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

/**
 * 任务中心最小骨架：片段 → 任务（字段原样搬运），并提供列表与详情。
 * 抽取、归一化、置信度分流在后续切片实现。
 */
@Service
public class TaskService {

    private static final int DEFAULT_LIMIT = 20;
    private static final int MAX_LIMIT = 100;

    private final TaskRepository repository;
    private final MessageQueryFacade messageQueryFacade;

    public TaskService(TaskRepository repository, MessageQueryFacade messageQueryFacade) {
        this.repository = repository;
        this.messageQueryFacade = messageQueryFacade;
    }

    /**
     * 由片段创建任务；同一片段只建一次（应用层先查，数据库唯一约束兜底）。
     */
    @Transactional
    public UUID createFromFragment(UUID userId, UUID fragmentId, String text, OffsetDateTime capturedAt) {
        Optional<TaskEntity> existing = repository.findByFragmentId(fragmentId);
        if (existing.isPresent()) {
            return existing.get().getId();
        }
        // 事件可能来自已删除的用户/片段（重放场景）：先确认片段仍属于该用户，
        // 否则外键会失败，事件变成堵在队列里的毒丸
        boolean fragmentOwnedByUser = messageQueryFacade.byId(fragmentId)
                .filter(fragment -> fragment.userId() != null && fragment.userId().equals(userId))
                .isPresent();
        if (!fragmentOwnedByUser) {
            return null;
        }
        TaskEntity task = TaskEntity.skeleton(userId, fragmentId, text, capturedAt);
        try {
            return repository.saveAndFlush(task).getId();
        } catch (DataIntegrityViolationException duplicate) {
            return repository.findByFragmentId(fragmentId)
                    .map(TaskEntity::getId)
                    .orElseThrow(() -> duplicate);
        }
    }

    @Transactional(readOnly = true)
    public TaskPageView list(UUID userId, String status, Integer limit) {
        int size = limit == null || limit <= 0 ? DEFAULT_LIMIT : Math.min(limit, MAX_LIMIT);
        PageRequest page = PageRequest.of(0, size);
        TaskStatus parsed = TaskStatus.parse(status);
        List<TaskEntity> tasks = parsed == null
                ? repository.findByUserIdOrderByCreatedAtDescIdDesc(userId, page)
                : repository.findByUserIdAndStatusOrderByCreatedAtDescIdDesc(userId, parsed, page);
        List<TaskView> items = tasks.stream().map(task -> toView(task, false)).toList();
        return new TaskPageView(items, null);
    }

    @Transactional(readOnly = true)
    public TaskView detail(UUID userId, UUID taskId) {
        TaskEntity task = repository.findByIdAndUserId(taskId, userId)
                .orElseThrow(() -> new BizException(ErrorCodes.FORBIDDEN, 404, "任务不存在"));
        return toView(task, true);
    }

    private TaskView toView(TaskEntity task, boolean includeSource) {
        String sourceText = null;
        if (includeSource) {
            sourceText = messageQueryFacade.byId(task.getFragmentId())
                    .filter(fragment -> sameUser(fragment, task.getUserId()))
                    .map(MessageFragment::text)
                    .orElse(null);
        }
        return new TaskView(
                task.getId(),
                task.getFragmentId(),
                task.getType() == null ? null : task.getType().code(),
                task.getStatus().code(),
                task.getTitle(),
                task.getWindowStart(),
                task.getWindowEnd(),
                task.getDeadline(),
                task.getTimePrecision(),
                task.getPlaceRaw(),
                task.getPlacePoi(),
                task.getConfidence(),
                task.getEvidence(),
                task.getVersion(),
                task.getCreatedAt(),
                sourceText);
    }

    private static boolean sameUser(MessageFragment fragment, UUID userId) {
        return fragment != null && userId != null && userId.equals(fragment.userId());
    }
}
