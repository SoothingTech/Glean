package com.soothingtech.glean.plan.facade.impl;

import com.soothingtech.glean.common.Times;
import com.soothingtech.glean.plan.app.FreeSlotCalculator;
import com.soothingtech.glean.plan.app.SchedulePreferenceService;
import com.soothingtech.glean.plan.domain.Plan;
import com.soothingtech.glean.plan.domain.PlanRepository;
import com.soothingtech.glean.plan.domain.SchedulePreference;
import com.soothingtech.glean.plan.facade.PlanConflictView;
import com.soothingtech.glean.plan.facade.PlanQueryFacade;
import com.soothingtech.glean.plan.facade.PlanTimeView;
import com.soothingtech.glean.plan.facade.SuggestedSlotView;
import com.soothingtech.glean.task.facade.TaskQueryFacade;
import com.soothingtech.glean.task.facade.TaskView;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Duration;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.OffsetDateTime;
import java.time.format.DateTimeFormatter;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

/**
 * 排程读侧门面实现：基于 plan 当前版本（superseded_by IS NULL）精确计算日程冲突与空闲替代时段。
 */
@Service
public class PlanQueryFacadeImpl implements PlanQueryFacade {

    private static final Duration MIN_DURATION = Duration.ofMinutes(30);
    private static final Duration MAX_DURATION = Duration.ofHours(4);
    private static final int SEARCH_DAYS = 3;
    private static final DateTimeFormatter HH_MM = DateTimeFormatter.ofPattern("HH:mm");
    private static final DateTimeFormatter MM_DD = DateTimeFormatter.ofPattern("MM-dd");

    private final PlanRepository planRepository;
    private final TaskQueryFacade taskQueryFacade;
    private final SchedulePreferenceService preferenceService;
    private final FreeSlotCalculator freeSlotCalculator;

    public PlanQueryFacadeImpl(PlanRepository planRepository,
                               TaskQueryFacade taskQueryFacade,
                               SchedulePreferenceService preferenceService,
                               FreeSlotCalculator freeSlotCalculator) {
        this.planRepository = planRepository;
        this.taskQueryFacade = taskQueryFacade;
        this.preferenceService = preferenceService;
        this.freeSlotCalculator = freeSlotCalculator;
    }

    @Override
    @Transactional(readOnly = true)
    public List<PlanConflictView> conflicts(UUID userId,
                                            OffsetDateTime start,
                                            OffsetDateTime end,
                                            UUID excludeTaskId) {
        if (userId == null || start == null || end == null || !end.isAfter(start)) {
            return List.of();
        }
        List<Plan> overlapping = planRepository
                .findByUserIdAndSupersededByIsNullAndStartAtLessThanAndEndAtGreaterThanOrderByStartAtAsc(
                        userId, end, start);
        List<PlanConflictView> result = new ArrayList<>();
        for (Plan plan : overlapping) {
            if (excludeTaskId != null && excludeTaskId.equals(plan.getTaskId())) {
                continue;
            }
            String title = taskQueryFacade.byId(userId, plan.getTaskId())
                    .map(TaskView::title)
                    .orElse("已有日程");
            result.add(new PlanConflictView(
                    plan.getId(),
                    plan.getTaskId(),
                    title,
                    Times.of(plan.getStartAt()),
                    Times.of(plan.getEndAt())));
        }
        return result;
    }

    @Override
    @Transactional(readOnly = true)
    public List<SuggestedSlotView> suggestSlots(UUID userId,
                                                OffsetDateTime desiredStart,
                                                OffsetDateTime desiredEnd,
                                                UUID excludeTaskId,
                                                int maxSuggestions) {
        if (userId == null || desiredStart == null || maxSuggestions <= 0) {
            return List.of();
        }
        OffsetDateTime startZoned = Times.of(desiredStart);
        OffsetDateTime endZoned = desiredEnd != null && desiredEnd.isAfter(desiredStart)
                ? Times.of(desiredEnd)
                : startZoned.plus(MIN_DURATION);
        Duration duration = Duration.between(startZoned, endZoned);
        if (duration.compareTo(MIN_DURATION) < 0) {
            duration = MIN_DURATION;
        } else if (duration.compareTo(MAX_DURATION) > 0) {
            duration = MAX_DURATION;
        }

        SchedulePreference pref = preferenceService.loadEffective(userId);
        int stepMinutes = pref.slotAlignMinutes();
        LocalDate baseDay = startZoned.toLocalDate();
        OffsetDateTime rangeFrom = atTime(baseDay, LocalTime.MIN);
        OffsetDateTime rangeTo = atTime(baseDay.plusDays(SEARCH_DAYS + 1L), LocalTime.MIN);

        List<Interval> busy = new ArrayList<>();
        for (Plan plan : planRepository
                .findByUserIdAndSupersededByIsNullAndStartAtLessThanAndEndAtGreaterThanOrderByStartAtAsc(
                        userId, rangeTo, rangeFrom)) {
            if (excludeTaskId != null && excludeTaskId.equals(plan.getTaskId())) {
                continue;
            }
            busy.add(new Interval(Times.of(plan.getStartAt()), Times.of(plan.getEndAt())));
        }

        OffsetDateTime now = OffsetDateTime.now(Times.ZONE).truncatedTo(ChronoUnit.MINUTES);
        OffsetDateTime earliest = startZoned.isAfter(now) ? startZoned : now;
        LocalDate today = now.toLocalDate();

        List<SuggestedSlotView> suggestions = new ArrayList<>(maxSuggestions);
        for (int dayOffset = 0; dayOffset < SEARCH_DAYS && suggestions.size() < maxSuggestions; dayOffset++) {
            LocalDate day = baseDay.plusDays(dayOffset);
            List<FreeSlotCalculator.TimeInterval> bands = freeSlotCalculator.buildDailyActiveBands(day, true, pref);
            for (FreeSlotCalculator.TimeInterval band : bands) {
                if (suggestions.size() >= maxSuggestions) {
                    break;
                }
                OffsetDateTime workStart = band.start();
                OffsetDateTime workEnd = band.end();
                OffsetDateTime cursor = dayOffset == 0 && earliest.isAfter(workStart)
                        ? ceilToStep(earliest, stepMinutes)
                        : workStart;

                while (!cursor.plus(duration).isAfter(workEnd) && suggestions.size() < maxSuggestions) {
                    OffsetDateTime slotEnd = cursor.plus(duration);
                    Interval blocker = firstOverlap(cursor, slotEnd, busy);
                    if (blocker == null) {
                        suggestions.add(new SuggestedSlotView(
                                cursor,
                                slotEnd,
                                formatLabel(cursor, slotEnd, today)));
                        cursor = ceilToStep(slotEnd, stepMinutes);
                    } else {
                        cursor = ceilToStep(blocker.end(), stepMinutes);
                    }
                }
            }
        }
        return suggestions;
    }

    @Override
    @Transactional(readOnly = true)
    public java.util.Map<UUID, PlanTimeView> byIds(UUID userId, java.util.Collection<UUID> planIds) {
        if (userId == null || planIds == null || planIds.isEmpty()) {
            return java.util.Map.of();
        }
        java.util.Map<UUID, PlanTimeView> result = new java.util.LinkedHashMap<>();
        for (Plan plan : planRepository.findAllById(planIds)) {
            if (userId.equals(plan.getUserId())) {
                result.put(plan.getId(), new PlanTimeView(
                        plan.getId(),
                        plan.getTaskId(),
                        Times.of(plan.getStartAt()),
                        Times.of(plan.getEndAt())));
            }
        }
        return result;
    }

    @Override
    @Transactional(readOnly = true)
    public java.util.Map<UUID, PlanTimeView> currentByTaskIds(UUID userId, java.util.Collection<UUID> taskIds) {
        if (userId == null || taskIds == null || taskIds.isEmpty()) {
            return java.util.Map.of();
        }
        java.util.Map<UUID, PlanTimeView> result = new java.util.LinkedHashMap<>();
        for (Plan plan : planRepository.findByUserIdAndTaskIdInAndSupersededByIsNull(userId, taskIds)) {
            result.put(plan.getTaskId(), new PlanTimeView(
                    plan.getId(),
                    plan.getTaskId(),
                    Times.of(plan.getStartAt()),
                    Times.of(plan.getEndAt())));
        }
        return result;
    }

    private static Interval firstOverlap(OffsetDateTime start, OffsetDateTime end, List<Interval> busy) {
        for (Interval interval : busy) {
            if (start.isBefore(interval.end()) && interval.start().isBefore(end)) {
                return interval;
            }
        }
        return null;
    }

    private static OffsetDateTime atTime(LocalDate day, LocalTime time) {
        return Times.of(LocalDateTime.of(day, time).atZone(Times.ZONE).toOffsetDateTime());
    }

    private static OffsetDateTime ceilToStep(OffsetDateTime time, int stepMinutes) {
        int step = stepMinutes <= 5 ? 5 : 15;
        OffsetDateTime truncated = time.truncatedTo(ChronoUnit.MINUTES);
        int minute = truncated.getMinute();
        int rem = minute % step;
        if (rem == 0) {
            return truncated;
        }
        return truncated.plusMinutes(step - rem);
    }

    private static String formatLabel(OffsetDateTime start, OffsetDateTime end, LocalDate today) {
        LocalDate day = start.toLocalDate();
        long diff = ChronoUnit.DAYS.between(today, day);
        String dayPrefix;
        if (diff == 0) {
            dayPrefix = "今天";
        } else if (diff == 1) {
            dayPrefix = "明天";
        } else if (diff == 2) {
            dayPrefix = "后天";
        } else {
            dayPrefix = day.format(MM_DD);
        }
        return dayPrefix + " " + start.format(HH_MM) + "–" + end.format(HH_MM);
    }

    private record Interval(OffsetDateTime start, OffsetDateTime end) {
    }
}
