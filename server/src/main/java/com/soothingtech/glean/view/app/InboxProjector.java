package com.soothingtech.glean.view.app;

import com.soothingtech.glean.ingest.facade.MessageFragment;
import com.soothingtech.glean.ingest.facade.MessageQueryFacade;
import com.soothingtech.glean.task.facade.TaskQueryFacade;
import com.soothingtech.glean.task.facade.TaskView;
import com.soothingtech.glean.view.api.dto.InboxItemView;
import com.soothingtech.glean.view.api.dto.ViewShell;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;

/**
 * 收件箱投影（#50）。kind 取 {@code ViewKind.card}——
 * 设计 5.3.6 中「卡片 = 收件箱（CANDIDATE/PENDING_CONFIRM）」，与冻结枚举一致。
 *
 * <p>视图层只读：不修改任何状态，写操作一律回到任务中心。
 */
@Service
public class InboxProjector {

    /** 收件箱默认包含两档：待确认（需拍板）与候选（静默） */
    private static final List<String> DEFAULT_STATUSES = List.of("PENDING_CONFIRM", "CANDIDATE");

    private static final int DEFAULT_LIMIT = 20;
    private static final int MAX_LIMIT = 100;

    private final TaskQueryFacade taskQueryFacade;
    private final MessageQueryFacade messageQueryFacade;

    public InboxProjector(TaskQueryFacade taskQueryFacade, MessageQueryFacade messageQueryFacade) {
        this.taskQueryFacade = taskQueryFacade;
        this.messageQueryFacade = messageQueryFacade;
    }

    public ViewShell<InboxItemView> inbox(UUID userId, String status, Integer limit) {
        int size = limit == null || limit <= 0 ? DEFAULT_LIMIT : Math.min(limit, MAX_LIMIT);
        List<TaskView> tasks = queryTasks(userId, status, size);

        // 批量取原文，避免 1+N（此前每条任务一次 findById，各自开事务）
        List<UUID> messageIds = tasks.stream()
                .map(TaskView::sourceMessageId)
                .filter(java.util.Objects::nonNull)
                .toList();
        Map<UUID, MessageFragment> fragments = messageQueryFacade.byIds(userId, messageIds);

        List<InboxItemView> items = tasks.stream()
                .map(task -> toItem(task, fragments))
                .toList();
        return new ViewShell<>("card", null, items, null);
    }

    private List<TaskView> queryTasks(UUID userId, String status, int size) {
        if (status != null && !status.isBlank()) {
            return taskQueryFacade.query(userId, status.trim().toUpperCase(Locale.ROOT), size);
        }
        List<TaskView> merged = new ArrayList<>();
        for (String candidate : DEFAULT_STATUSES) {
            merged.addAll(taskQueryFacade.query(userId, candidate, size));
        }
        // 与门面同序：createdAt DESC, id DESC
        merged.sort(Comparator.comparing(TaskView::createdAt,
                        Comparator.nullsLast(Comparator.reverseOrder()))
                .thenComparing(TaskView::id, Comparator.reverseOrder()));
        return merged.size() > size ? merged.subList(0, size) : merged;
    }

    private InboxItemView toItem(TaskView task, Map<UUID, MessageFragment> fragments) {
        MessageFragment fragment = task.sourceMessageId() == null ? null : fragments.get(task.sourceMessageId());
        String sourceText = fragment == null ? null : fragment.text();
        return new InboxItemView(
                task.id(),
                task.title(),
                task.type(),
                task.status(),
                task.confidence(),
                task.windowStart(),
                task.windowEnd(),
                task.deadline(),
                task.evidence(),
                sourceText,
                task.version(),
                task.createdAt());
    }
}
