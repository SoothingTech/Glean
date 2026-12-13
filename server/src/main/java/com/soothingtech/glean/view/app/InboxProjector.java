package com.soothingtech.glean.view.app;

import com.soothingtech.glean.common.Times;
import com.soothingtech.glean.ingest.facade.MessageFragment;
import com.soothingtech.glean.ingest.facade.MessageQueryFacade;
import com.soothingtech.glean.plan.facade.PlanConflictView;
import com.soothingtech.glean.plan.facade.PlanQueryFacade;
import com.soothingtech.glean.plan.facade.SuggestedSlotView;
import com.soothingtech.glean.task.facade.TaskQueryFacade;
import com.soothingtech.glean.task.facade.TaskView;
import com.soothingtech.glean.view.api.dto.InboxItemView;
import com.soothingtech.glean.view.api.dto.InboxMergedSourceView;
import com.soothingtech.glean.view.api.dto.InboxSourceView;
import com.soothingtech.glean.view.api.dto.ViewShell;
import org.springframework.stereotype.Service;

import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;

/**
 * 收件箱投影（#50 + P2/P4/P6）。kind 取 {@code ViewKind.card}——
 * 设计 5.3.6 中「卡片 = 收件箱（CANDIDATE/PENDING_CONFIRM）」，与冻结枚举一致。
 *
 * <p>视图层只读：通过各模块门面聚合任务、消息原文、多渠道合并来源及精确日程冲突，不触碰仓储。
 */
@Service
public class InboxProjector {

    /** 收件箱默认包含两档：待确认（需拍板）与候选（静默） */
    private static final List<String> DEFAULT_STATUSES = List.of("PENDING_CONFIRM", "CANDIDATE");

    private static final int DEFAULT_LIMIT = 20;
    private static final int MAX_LIMIT = 100;
    private static final int MAX_SUGGESTIONS = 2;

    private final TaskQueryFacade taskQueryFacade;
    private final MessageQueryFacade messageQueryFacade;
    private final PlanQueryFacade planQueryFacade;

    public InboxProjector(TaskQueryFacade taskQueryFacade,
                          MessageQueryFacade messageQueryFacade,
                          PlanQueryFacade planQueryFacade) {
        this.taskQueryFacade = taskQueryFacade;
        this.messageQueryFacade = messageQueryFacade;
        this.planQueryFacade = planQueryFacade;
    }

    public ViewShell<InboxItemView> inbox(UUID userId, String status, Integer limit) {
        int size = limit == null || limit <= 0 ? DEFAULT_LIMIT : Math.min(limit, MAX_LIMIT);
        List<TaskView> tasks = queryTasks(userId, status, size);

        // 批量查多渠道合并来源 messageId
        List<UUID> taskIds = tasks.stream().map(TaskView::id).toList();
        Map<UUID, List<UUID>> mergedMap = taskQueryFacade.mergedMessageIds(taskIds);

        // 一次批量取所有原始与合并消息片段，避免 1+N
        Set<UUID> allMessageIds = new LinkedHashSet<>();
        for (TaskView task : tasks) {
            if (task.sourceMessageId() != null) {
                allMessageIds.add(task.sourceMessageId());
            }
            List<UUID> extra = mergedMap.get(task.id());
            if (extra != null) {
                allMessageIds.addAll(extra);
            }
        }
        Map<UUID, MessageFragment> fragments = messageQueryFacade.byIds(userId, allMessageIds);

        List<InboxItemView> items = tasks.stream()
                .map(task -> toItem(userId, task, fragments, mergedMap.getOrDefault(task.id(), List.of())))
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

    private InboxItemView toItem(UUID userId,
                                 TaskView task,
                                 Map<UUID, MessageFragment> fragments,
                                 List<UUID> extraMessageIds) {
        MessageFragment primaryFragment = task.sourceMessageId() == null ? null : fragments.get(task.sourceMessageId());
        String sourceText = primaryFragment == null ? null : primaryFragment.text();
        String sender = primaryFragment == null ? null : blankToNull(primaryFragment.senderId());
        InboxSourceView source = buildSource(primaryFragment, task.evidence());

        // P4：仅对有时间区间的日程（非纯截止时间点的截止任务）做精确日程冲突预警与顺延时段推荐
        List<PlanConflictView> conflicts = List.of();
        List<SuggestedSlotView> suggestions = List.of();
        if (isScheduleWithRange(task)) {
            OffsetDateTime start = task.windowStart();
            OffsetDateTime end = task.windowEnd() != null && task.windowEnd().isAfter(start)
                    ? task.windowEnd()
                    : start.plusMinutes(30);
            conflicts = planQueryFacade.conflicts(userId, start, end, task.id());
            if (!conflicts.isEmpty()) {
                suggestions = planQueryFacade.suggestSlots(userId, start, end, task.id(), MAX_SUGGESTIONS);
            }
        }

        List<String> reasons = resolveReasons(task, !conflicts.isEmpty());

        // P6：mergedSources 包含主任务最初的原始消息 + 后续挂载的重复消息
        List<InboxMergedSourceView> mergedSources = buildMergedSources(
                task.sourceMessageId(), primaryFragment, extraMessageIds, fragments);
        int mergedCount = mergedSources.isEmpty()
                ? (extraMessageIds.isEmpty() ? 1 : 1 + extraMessageIds.size())
                : mergedSources.size();

        String effectivePlaceText = firstNonBlank(task.placeText(), extractEvidencePlaceText(task.evidence()));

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
                task.createdAt(),
                task.typeLabel(),
                task.timePrecision(),
                task.degradedReason(),
                task.placeName(),
                effectivePlaceText,
                sender,
                task.senderLabel(),
                task.note(),
                source,
                reasons,
                conflicts,
                suggestions,
                mergedCount,
                mergedSources,
                task.aiOptimizeStatus() == null ? "NONE" : task.aiOptimizeStatus(),
                task.aiOptimizeReason(),
                task.canRestoreOriginal());
    }

    /** 仅对有时间区间的日程（windowStart 非空，非纯 deadline 截止任务）做冲突检测 */
    private static boolean isScheduleWithRange(TaskView task) {
        return task.windowStart() != null;
    }

    private static String extractEvidencePlaceText(Map<String, Object> evidence) {
        if (evidence == null) {
            return null;
        }
        Object placeNode = evidence.get("place");
        if (placeNode instanceof Map<?, ?> placeMap) {
            return asString(placeMap.get("text"));
        }
        return null;
    }

    private static List<InboxMergedSourceView> buildMergedSources(UUID primaryMsgId,
                                                                   MessageFragment primaryFragment,
                                                                   List<UUID> extraMsgIds,
                                                                   Map<UUID, MessageFragment> fragments) {
        List<InboxMergedSourceView> out = new ArrayList<>();
        if (primaryFragment != null) {
            out.add(toMergedSource(primaryFragment, true));
        } else if (primaryMsgId != null && !extraMsgIds.isEmpty()) {
            out.add(new InboxMergedSourceView(primaryMsgId, true, null, null, null, null));
        }
        for (UUID msgId : extraMsgIds) {
            if (Objects.equals(msgId, primaryMsgId)) {
                continue;
            }
            MessageFragment frag = fragments.get(msgId);
            if (frag != null) {
                out.add(toMergedSource(frag, false));
            }
        }
        return out;
    }

    private static InboxMergedSourceView toMergedSource(MessageFragment fragment, boolean primary) {
        return new InboxMergedSourceView(
                fragment.id(),
                primary,
                blankToNull(fragment.senderId()),
                fragment.text(),
                buildSource(fragment, null),
                Times.of(fragment.capturedAt()));
    }

    private static InboxSourceView buildSource(MessageFragment fragment, Map<String, Object> evidence) {
        if (fragment == null) {
            String fallbackType = evidence == null ? null : asString(evidence.get("sourceType"));
            if (fallbackType == null) {
                return null;
            }
            return new InboxSourceView(fallbackType, null, null, null, null);
        }
        Map<String, Object> meta = fragment.metadata() == null ? Map.of() : fragment.metadata();
        String sourceType = fragment.sourceId() == null ? null : fragment.sourceId().code();
        String channelLabel = fragment.sourceId() == null ? null : fragment.sourceId().label();
        String conversation = firstNonBlank(
                asString(meta.get("conversationName")),
                asString(meta.get("groupName")),
                fragment.conversationId());
        String appName = asString(meta.get("appName"));
        return new InboxSourceView(
                sourceType,
                channelLabel,
                conversation,
                appName,
                Times.of(fragment.capturedAt()));
    }

    private static List<String> resolveReasons(TaskView task, boolean hasPlanConflict) {
        Map<String, Object> evidence = task.evidence() == null ? Map.of() : task.evidence();
        Set<String> result = new LinkedHashSet<>();
        if (hasPlanConflict) {
            result.add("CONFLICT");
        }

        Object stored = evidence.get("triageReasons");
        if (stored instanceof Collection<?> raw && !raw.isEmpty()) {
            for (Object item : raw) {
                String code = asString(item);
                if (code != null) {
                    result.add(code);
                }
            }
            if (!result.isEmpty()) {
                return new ArrayList<>(result);
            }
        }

        boolean hasTime = task.deadline() != null || task.windowStart() != null || task.windowEnd() != null;
        String precision = firstNonBlank(task.timePrecision(), asString(evidence.get("timePrecision")));
        boolean degraded = task.degradedReason() != null || Boolean.TRUE.equals(evidence.get("degraded"));

        if (!hasTime) {
            result.add("TIME_MISSING");
        } else if ("RANGE".equalsIgnoreCase(precision)) {
            result.add("TIME_VAGUE");
        } else if ("DAY".equalsIgnoreCase(precision)) {
            result.add("TIME_DEFAULTED");
        }

        if (degraded || "待识别任务".equals(task.title())) {
            result.add("TITLE_UNRECOGNIZED");
        }

        Object placeObj = evidence.get("place");
        if (placeObj instanceof Map<?, ?> placeMap) {
            Object candidates = placeMap.get("candidates");
            if (candidates instanceof Collection<?> list && list.size() > 1 && task.placeId() == null) {
                result.add("PLACE_AMBIGUOUS");
            }
        }

        if (result.isEmpty()) {
            result.add("LOW_CONFIDENCE");
        }
        return new ArrayList<>(result);
    }

    private static String asString(Object value) {
        if (value == null) {
            return null;
        }
        String text = String.valueOf(value).trim();
        return text.isEmpty() ? null : text;
    }

    private static String blankToNull(String value) {
        if (value == null) {
            return null;
        }
        String trimmed = value.trim();
        return trimmed.isEmpty() ? null : trimmed;
    }

    private static String firstNonBlank(String... values) {
        for (String v : values) {
            String clean = blankToNull(v);
            if (clean != null) {
                return clean;
            }
        }
        return null;
    }
}
