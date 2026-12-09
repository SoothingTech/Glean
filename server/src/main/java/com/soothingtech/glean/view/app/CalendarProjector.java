package com.soothingtech.glean.view.app;

import com.soothingtech.glean.common.BizException;
import com.soothingtech.glean.common.ErrorCodes;
import com.soothingtech.glean.common.Times;
import com.soothingtech.glean.task.facade.TaskQueryFacade;
import com.soothingtech.glean.task.facade.TaskView;
import com.soothingtech.glean.view.api.dto.CalendarItemView;
import com.soothingtech.glean.view.api.dto.ViewRange;
import com.soothingtech.glean.view.api.dto.ViewShell;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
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
 * <p>区间语义为左闭右开：<b>点事件（起止相同）落在 from 上也算命中</b>；
 * 非退化区间要求 start &lt; to 且 end &gt; from。
 */
@Service
public class CalendarProjector {

    private static final Logger log = LoggerFactory.getLogger(CalendarProjector.class);

    /** 可在日历上展示的状态：终态（完成/取消/过期）不进日历 */
    private static final List<String> ACTIVE_STATUSES =
            List.of("CANDIDATE", "PENDING_CONFIRM", "CONFIRMED", "SCHEDULED");

    /**
     * 门面 query 的上限是 100（TaskQueryService.MAX_LIMIT），这里必须与之一致，
     * 否则超出部分会被静默截断——此前写 200 是无效值。
     */
    private static final int QUERY_LIMIT = 100;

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
            List<TaskView> bucket = taskQueryFacade.query(userId, status, QUERY_LIMIT);
            if (bucket.size() >= QUERY_LIMIT) {
                // 门面上限被顶满：超出部分不可见，至少留一条可观测信号
                log.warn("日历投影命中门面上限 status={} limit={}，该状态更早的任务未纳入", status, QUERY_LIMIT);
            }
            for (TaskView task : bucket) {
                unique.putIfAbsent(task.id(), task);
            }
        }

        List<CalendarItemView> items = unique.values().stream()
                .map(CalendarProjector::intervalOf)
                .filter(interval -> interval != null && interval.overlaps(from, to))
                .sorted(Comparator.comparing(Interval::start, Comparator.naturalOrder())
                        .thenComparing(Interval::taskId))
                .map(CalendarProjector::toItem)
                .toList();

        ViewRange range = new ViewRange(Times.of(from).toString(), Times.of(to).toString());
        return new ViewShell<>("calendar", range, items, null);
    }

    /** 统一计算可见区间：有窗口用窗口；只有截止时间则退化为点事件 */
    private static Interval intervalOf(TaskView task) {
        OffsetDateTime start = task.windowStart() != null ? task.windowStart() : task.deadline();
        if (start == null) {
            return null;
        }
        OffsetDateTime end = task.windowEnd() != null
                ? task.windowEnd()
                : (task.deadline() != null ? task.deadline() : start);
        if (end.isBefore(start)) {
            end = start;   // 防御：窗口与截止时间倒挂时归一为点事件
        }
        return new Interval(task, start, end);
    }

    private static CalendarItemView toItem(Interval interval) {
        TaskView task = interval.task();
        return new CalendarItemView(
                task.id(),
                task.title(),
                task.type(),
                task.status(),
                interval.start(),
                interval.end(),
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

    private record Interval(TaskView task, OffsetDateTime start, OffsetDateTime end) {

        /** 左闭右开；点事件（start == end）按点判断，落在 from 上也算命中 */
        boolean overlaps(OffsetDateTime from, OffsetDateTime to) {
            if (!end.isAfter(start)) {
                return !start.isBefore(from) && start.isBefore(to);
            }
            return start.isBefore(to) && end.isAfter(from);
        }

        UUID taskId() {
            return task.id();
        }
    }
}
