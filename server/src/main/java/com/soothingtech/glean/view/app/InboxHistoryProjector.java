package com.soothingtech.glean.view.app;

import com.soothingtech.glean.common.Times;
import com.soothingtech.glean.ingest.facade.MessageFragment;
import com.soothingtech.glean.ingest.facade.MessageQueryFacade;
import com.soothingtech.glean.task.facade.TaskHistoryEntry;
import com.soothingtech.glean.task.facade.TaskQueryFacade;
import com.soothingtech.glean.view.api.dto.InboxHistoryItemView;
import com.soothingtech.glean.view.api.dto.InboxSourceView;
import com.soothingtech.glean.view.api.dto.ViewShell;
import org.springframework.stereotype.Service;

import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;

/**
 * 收件箱历史记录只读投影（P5）：
 * <ul>
 *   <li>{@code kind=AUTO}：最近自动入程记录（支持撤回至收件箱或从日程移除）</li>
 *   <li>{@code kind=HANDLED}：7 天内人工已确认/已忽略记录（支持恢复至收件箱）</li>
 * </ul>
 */
@Service
public class InboxHistoryProjector {

    private static final int DEFAULT_DAYS = 7;
    private static final int MAX_DAYS = 30;
    private static final int DEFAULT_LIMIT = 50;
    private static final int MAX_LIMIT = 100;

    private final TaskQueryFacade taskQueryFacade;
    private final MessageQueryFacade messageQueryFacade;

    public InboxHistoryProjector(TaskQueryFacade taskQueryFacade, MessageQueryFacade messageQueryFacade) {
        this.taskQueryFacade = taskQueryFacade;
        this.messageQueryFacade = messageQueryFacade;
    }

    public ViewShell<InboxHistoryItemView> history(UUID userId, String kindRaw, Integer days, Integer limit) {
        String kind = normalizeKind(kindRaw);
        int windowDays = days == null || days <= 0 ? DEFAULT_DAYS : Math.min(days, MAX_DAYS);
        int size = limit == null || limit <= 0 ? DEFAULT_LIMIT : Math.min(limit, MAX_LIMIT);

        List<TaskHistoryEntry> entries = taskQueryFacade.history(userId, kind, windowDays, size);
        List<UUID> msgIds = entries.stream()
                .map(TaskHistoryEntry::sourceMessageId)
                .filter(Objects::nonNull)
                .distinct()
                .toList();
        Map<UUID, MessageFragment> fragments = messageQueryFacade.byIds(userId, msgIds);

        List<InboxHistoryItemView> items = entries.stream()
                .map(entry -> toView(entry, fragments))
                .toList();
        return new ViewShell<>("history", null, items, null);
    }

    private static String normalizeKind(String raw) {
        if (raw == null || raw.isBlank()) {
            return "AUTO";
        }
        String upper = raw.trim().toUpperCase(Locale.ROOT);
        return "HANDLED".equals(upper) ? "HANDLED" : "AUTO";
    }

    private static InboxHistoryItemView toView(TaskHistoryEntry entry, Map<UUID, MessageFragment> fragments) {
        MessageFragment fragment = entry.sourceMessageId() == null ? null : fragments.get(entry.sourceMessageId());
        String sourceText = fragment == null ? null : fragment.text();
        InboxSourceView source = buildSource(fragment);
        return new InboxHistoryItemView(
                entry.taskId(),
                entry.title(),
                entry.type(),
                entry.typeLabel(),
                entry.currentStatus(),
                entry.currentStatusLabel(),
                entry.historyKind(),
                entry.action(),
                entry.actionAt(),
                entry.windowStart(),
                entry.windowEnd(),
                entry.deadline(),
                sourceText,
                source,
                entry.version(),
                entry.canReopen(),
                entry.canRemoveFromPlan());
    }

    private static InboxSourceView buildSource(MessageFragment fragment) {
        if (fragment == null) {
            return null;
        }
        Map<String, Object> meta = fragment.metadata() == null ? Map.of() : fragment.metadata();
        String sourceType = fragment.sourceId() == null ? null : fragment.sourceId().code();
        String channelLabel = fragment.sourceId() == null ? null : fragment.sourceId().label();
        String conversation = firstNonBlank(
                asString(meta.get("conversationName")),
                asString(meta.get("groupName")),
                fragment.conversationId());
        String appName = asString(meta.get("appName"));
        return new InboxSourceView(sourceType, channelLabel, conversation, appName, Times.of(fragment.capturedAt()));
    }

    private static String asString(Object value) {
        if (value == null) {
            return null;
        }
        String s = String.valueOf(value).trim();
        return s.isEmpty() ? null : s;
    }

    private static String firstNonBlank(String... values) {
        for (String v : values) {
            if (v != null && !v.isBlank()) {
                return v.trim();
            }
        }
        return null;
    }
}
