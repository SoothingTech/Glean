package com.soothingtech.glean.task.facade.impl;

import com.soothingtech.glean.task.domain.Task;
import com.soothingtech.glean.task.domain.TaskRepository;
import com.soothingtech.glean.task.domain.TaskRevision;
import com.soothingtech.glean.task.domain.TaskRevisionRepository;
import com.soothingtech.glean.task.domain.TaskStatus;
import com.soothingtech.glean.task.facade.TaskStatusFacade;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

/** {@link TaskStatusFacade} 实现：状态迁移仍由 {@link TaskStatus#canTransitionTo} 判定，并留修订。 */
@Service
public class TaskStatusFacadeImpl implements TaskStatusFacade {

    private final TaskRepository taskRepository;
    private final TaskRevisionRepository revisionRepository;

    public TaskStatusFacadeImpl(TaskRepository taskRepository, TaskRevisionRepository revisionRepository) {
        this.taskRepository = taskRepository;
        this.revisionRepository = revisionRepository;
    }

    @Override
    @Transactional
    public int markScheduled(UUID userId, Collection<UUID> taskIds) {
        if (taskIds == null || taskIds.isEmpty()) {
            return 0;
        }
        int changed = 0;
        for (UUID taskId : taskIds) {
            Optional<Task> found = taskRepository.findByIdAndUserId(taskId, userId);
            if (found.isEmpty()) {
                continue;
            }
            Task task = found.get();
            if (task.getStatus() == TaskStatus.SCHEDULED) {
                continue;
            }
            if (task.getStatus() != TaskStatus.CONFIRMED) {
                // 只有已确认的任务能被排程；其它状态（候选/待确认/终态）一律不动
                continue;
            }
            Map<String, Object> before = new LinkedHashMap<>();
            before.put("status", task.getStatus().code());
            task.changeStatus(TaskStatus.SCHEDULED);
            Task saved = taskRepository.saveAndFlush(task);
            Map<String, Object> after = new LinkedHashMap<>();
            after.put("status", saved.getStatus().code());
            // action 列无 CHECK 约束（V5__task.sql:44），这里用系统动作名；
            // 与 #67 的 ACTION_* 常量对齐留待两分支合并时统一
            revisionRepository.save(new TaskRevision(saved.getId(), saved.getVersion(),
                    "SCHEDULED", before, after, "system:plan"));
            changed++;
        }
        return changed;
    }

    @Override
    @Transactional
    public int restoreConfirmed(UUID userId, Collection<UUID> taskIds) {
        if (taskIds == null || taskIds.isEmpty()) {
            return 0;
        }
        int changed = 0;
        for (UUID taskId : taskIds) {
            Optional<Task> found = taskRepository.findByIdAndUserId(taskId, userId);
            if (found.isEmpty()) {
                continue;
            }
            Task task = found.get();
            if (task.getStatus() != TaskStatus.SCHEDULED) {
                continue;
            }
            Map<String, Object> before = new LinkedHashMap<>();
            before.put("status", task.getStatus().code());
            task.restoreStatus(TaskStatus.CONFIRMED);
            Task saved = taskRepository.saveAndFlush(task);
            Map<String, Object> after = new LinkedHashMap<>();
            after.put("status", saved.getStatus().code());
            revisionRepository.save(new TaskRevision(saved.getId(), saved.getVersion(),
                    TaskRevision.ACTION_UNDONE, before, after, "system:plan-rollback"));
            changed++;
        }
        return changed;
    }
}
