package com.soothingtech.glean.view.app;

import com.soothingtech.glean.common.BizException;
import com.soothingtech.glean.common.ErrorCodes;
import com.soothingtech.glean.task.facade.TaskQueryFacade;
import com.soothingtech.glean.task.facade.TaskView;
import com.soothingtech.glean.view.api.dto.CalendarItemView;
import com.soothingtech.glean.view.api.dto.ViewShell;
import org.springframework.stereotype.Service;

import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * 日历投影（#52）：把有时间的任务投影到 [from, to) 区间上。
 *
 * <p>区间语义为左闭右开：结束时间恰好等于 from 的任务不出现，
 * 跨越区间边界（start &lt; to 且 end &gt; from）的任务出现。
 */
@Service
public class CalendarProjector {

    /** 可在日历上展示的状态：终态（完成/取消/过期）不进日历 */
    private static final List<String> ACTIVE_STATUSES =
            List.of("CANDIDATE", "PENDING_CONFIRM", "CONFIRMED", "SCHEDULED");

    /** 门面暂不支持按时间窗查询，先按状态取一页再在投影层过滤 */
    private static final int QUERY_LIMIT = 200;

    private final TaskQueryFacade taskQueryFacade;

    public CalendarProjector(TaskQueryFacade taskQueryFacade) {
        this.taskQueryFacade = taskQueryFacade;
    }

    public ViewShell<CalendarItemView> calendar(UUID userId, String fromRaw, String toRaw) {
        OffsetDateTime from = parse(fromRaw, "from");
        OffsetDateTime to = parse(toRaw, "to");
        if (!to.isAfter(from)) {
            throw new BizException(ErrorCodes.BAD_REQUEST, 400, "区间需满足 to > from");
        }

        Map<UUID, TaskView> unique = new LinkedHashMap<>();
        for (String status : ACTIVE_STATUSES) {
            for (TaskView task : taskQueryFacade.query(userId, status, QUERY_LIMIT)) {
                unique.putIfAbsent(task.id(), task);
            }
        }

        List<CalendarItemView> items = unique.values().stream()
                .filter(task -> overlaps(task, from, to))
                .map(CalendarProjector::toItem)
                .sorted(Comparator.comparing(CalendarItemView::start,
                        Comparator.nullsLast(Comparator.naturalOrder())))
                .toList();
        return new ViewShell<>("calendar", items, null);
    }

    /** 有窗口用窗口，没有窗口但有关键截止时间则按截止时间占位 */
    private static boolean overlaps(TaskView task, OffsetDateTime from, OffsetDateTime to) {
        OffsetDateTime start = task.windowStart() != null ? task.windowStart() : task.deadline();
        if (start == null) {
            return false;
        }
        OffsetDateTime end = task.windowEnd() != null ? task.windowEnd()
                : (task.deadline() != null ? task.deadline() : start);
        return start.isBefore(to) && end.isAfter(from);
    }

    private static CalendarItemView toItem(TaskView task) {
        OffsetDateTime start = task.windowStart() != null ? task.windowStart() : task.deadline();
        OffsetDateTime end = task.windowEnd() != null ? task.windowEnd()
                : (task.deadline() != null ? task.deadline() : start);
        return new CalendarItemView(
                task.id(),
                task.title(),
                task.type(),
                task.status(),
                start,
                end,
                task.deadline(),
                task.confidence(),
                null);
    }

    private static OffsetDateTime parse(String raw, String field) {
        if (raw == null || raw.isBlank()) {
            throw new BizException(ErrorCodes.BAD_REQUEST, 400, field + " 不能为空");
        }
        try {
            return OffsetDateTime.parse(raw.trim());
        } catch (RuntimeException e) {
            throw new BizException(ErrorCodes.BAD_REQUEST, 400, field + " 需为 ISO-8601 时间");
        }
    }
}
