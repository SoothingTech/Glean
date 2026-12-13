package com.soothingtech.glean.plan.app;

import com.soothingtech.glean.common.Times;
import com.soothingtech.glean.plan.domain.ScheduleFeedbackLog;
import com.soothingtech.glean.plan.domain.ScheduleFeedbackLogRepository;
import org.springframework.data.domain.PageRequest;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Duration;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;

/**
 * 习惯记忆统计层（纯代码聚合，0 Token）：
 * 实时计算用户的避让时段、偏好时段、各任务类型平均实际耗时、同地点聚集偏好及 DDL 提前完成量。
 */
@Service
public class ScheduleHabitStatsService {

    private static final int LOOKBACK_DAYS = 60;
    private static final int MAX_SCAN_ROWS = 200;
    private static final int BUCKET_MINUTES = 30;
    private static final int BUCKET_COUNT = (24 * 60) / BUCKET_MINUTES; // 48 个半小时桶

    private final ScheduleFeedbackLogRepository feedbackRepository;

    public ScheduleHabitStatsService(ScheduleFeedbackLogRepository feedbackRepository) {
        this.feedbackRepository = feedbackRepository;
    }

    @Transactional(readOnly = true)
    public ScheduleHabitStats compute(UUID userId) {
        OffsetDateTime since = OffsetDateTime.now(Times.ZONE).minusDays(LOOKBACK_DAYS);
        List<ScheduleFeedbackLog> logs = feedbackRepository
                .findByUserIdAndCreatedAtAfterOrderByCreatedAtDesc(userId, since, PageRequest.of(0, MAX_SCAN_ROWS));
        long total = feedbackRepository.countByUserId(userId);
        long unsummarized = feedbackRepository.countByUserIdAndSummarizedFalse(userId);
        return aggregate(logs, total, unsummarized);
    }

    /** 纯函数聚合（公开 package-private 便于零依赖单元测试） */
    public static ScheduleHabitStats aggregate(List<ScheduleFeedbackLog> logs,
                                               long totalFeedbackCount,
                                               long unsummarizedCount) {
        if (logs == null || logs.isEmpty()) {
            return ScheduleHabitStats.empty(totalFeedbackCount, unsummarizedCount);
        }

        int[] movedOut = new int[BUCKET_COUNT];
        int[] movedIn = new int[BUCKET_COUNT];
        Map<String, List<Integer>> durationsByType = new LinkedHashMap<>();
        List<Integer> doneLeadMinutes = new ArrayList<>();
        Map<String, List<ScheduleFeedbackLog>> movedByPlaceDay = new HashMap<>();

        for (ScheduleFeedbackLog row : logs) {
            String action = row.getActionType();
            if (ScheduleFeedbackLog.ACTION_DRAG_MOVE.equals(action)
                    || ScheduleFeedbackLog.ACTION_QUICK_NUDGE.equals(action)) {
                if (row.getBeforeStart() != null && row.getBeforeEnd() != null) {
                    markBuckets(movedOut, row.getBeforeStart(), row.getBeforeEnd());
                }
                if (row.getAfterStart() != null && row.getAfterEnd() != null) {
                    markBuckets(movedIn, row.getAfterStart(), row.getAfterEnd());
                    if (row.getPlaceText() != null && !row.getPlaceText().isBlank()) {
                        LocalDate day = Times.of(row.getAfterStart()).toLocalDate();
                        String key = normalizePlace(row.getPlaceText()) + "|" + day;
                        movedByPlaceDay.computeIfAbsent(key, k -> new ArrayList<>()).add(row);
                    }
                }
                if (row.getTaskType() != null && row.getAfterDurationMin() != null && row.getAfterDurationMin() >= 5) {
                    durationsByType.computeIfAbsent(row.getTaskType(), k -> new ArrayList<>())
                            .add(row.getAfterDurationMin());
                }
            } else if (ScheduleFeedbackLog.ACTION_RESIZE_DURATION.equals(action)) {
                if (row.getTaskType() != null && row.getAfterDurationMin() != null && row.getAfterDurationMin() >= 5) {
                    // 显式拉时长信号权重更高：计入两次拉近中位数
                    List<Integer> bucket = durationsByType.computeIfAbsent(row.getTaskType(), k -> new ArrayList<>());
                    bucket.add(row.getAfterDurationMin());
                    bucket.add(row.getAfterDurationMin());
                }
            } else if (ScheduleFeedbackLog.ACTION_REOPEN_INBOX.equals(action)) {
                if (row.getBeforeStart() != null && row.getBeforeEnd() != null) {
                    markBuckets(movedOut, row.getBeforeStart(), row.getBeforeEnd());
                }
            } else if (ScheduleFeedbackLog.ACTION_TASK_DONE.equals(action)) {
                if (row.getDeadlineLeadMinutes() != null && row.getDeadlineLeadMinutes() >= 0) {
                    doneLeadMinutes.add(row.getDeadlineLeadMinutes());
                }
            }
        }

        List<WindowPreference> avoided = extractMergedWindows(movedOut, movedIn, 2);
        List<WindowPreference> preferred = extractMergedWindows(movedIn, movedOut, 2);

        Map<String, Integer> avgDurationByType = new LinkedHashMap<>();
        durationsByType.forEach((type, vals) -> {
            if (vals.size() >= 2) {
                int median = median(vals);
                int rounded = Math.max(5, Math.min(240, ((median + 2) / 5) * 5));
                avgDurationByType.put(type, rounded);
            }
        });

        Integer avgLeadHours = null;
        if (!doneLeadMinutes.isEmpty()) {
            int medianMin = median(doneLeadMinutes);
            avgLeadHours = Math.max(0, Math.min(336, (int) Math.round(medianMin / 60.0)));
        }

        Map<String, Integer> placeClusterHits = new LinkedHashMap<>();
        for (List<ScheduleFeedbackLog> group : movedByPlaceDay.values()) {
            if (group.size() < 2) {
                continue;
            }
            group.sort(Comparator.comparing(ScheduleFeedbackLog::getAfterStart));
            for (int i = 1; i < group.size(); i++) {
                OffsetDateTime prevEnd = Times.of(group.get(i - 1).getAfterEnd());
                OffsetDateTime curStart = Times.of(group.get(i).getAfterStart());
                long gapMin = Duration.between(prevEnd, curStart).toMinutes();
                if (gapMin >= -5 && gapMin <= 25) {
                    String displayPlace = group.get(i).getPlaceText().trim();
                    placeClusterHits.merge(displayPlace, 1, Integer::sum);
                }
            }
        }
        List<String> clusteredPlaces = placeClusterHits.entrySet().stream()
                .sorted(Map.Entry.<String, Integer>comparingByValue().reversed())
                .limit(5)
                .map(Map.Entry::getKey)
                .toList();

        return new ScheduleHabitStats(
                avoided,
                preferred,
                avgDurationByType,
                avgLeadHours,
                clusteredPlaces,
                totalFeedbackCount,
                unsummarizedCount);
    }

    private static void markBuckets(int[] counts, OffsetDateTime start, OffsetDateTime end) {
        OffsetDateTime s = Times.of(start);
        OffsetDateTime e = Times.of(end);
        int startMin = s.getHour() * 60 + s.getMinute();
        int endMin = e.toLocalDate().equals(s.toLocalDate())
                ? e.getHour() * 60 + e.getMinute()
                : 24 * 60;
        if (endMin <= startMin) {
            endMin = Math.min(24 * 60, startMin + 15);
        }
        int first = Math.max(0, Math.min(BUCKET_COUNT - 1, startMin / BUCKET_MINUTES));
        int last = Math.max(first, Math.min(BUCKET_COUNT - 1, (endMin - 1) / BUCKET_MINUTES));
        for (int b = first; b <= last; b++) {
            counts[b]++;
        }
    }

    private static List<WindowPreference> extractMergedWindows(int[] primary, int[] opposite, int minHits) {
        List<WindowPreference> merged = new ArrayList<>();
        int i = 0;
        while (i < BUCKET_COUNT) {
            if (primary[i] >= minHits && primary[i] > opposite[i]) {
                int startBucket = i;
                int peak = primary[i];
                while (i + 1 < BUCKET_COUNT && primary[i + 1] >= minHits && primary[i + 1] > opposite[i + 1]) {
                    i++;
                    peak = Math.max(peak, primary[i]);
                }
                int endBucketExclusive = i + 1;
                String range = formatHm(startBucket * BUCKET_MINUTES) + "-" + formatHm(endBucketExclusive * BUCKET_MINUTES);
                merged.add(new WindowPreference(range, peak));
            }
            i++;
        }
        merged.sort(Comparator.comparingInt(WindowPreference::count).reversed());
        return merged.size() > 5 ? merged.subList(0, 5) : merged;
    }

    private static String formatHm(int totalMinutes) {
        int clamped = Math.max(0, Math.min(24 * 60, totalMinutes));
        int h = clamped / 60;
        int m = clamped % 60;
        return String.format("%02d:%02d", h, m);
    }

    private static int median(List<Integer> values) {
        List<Integer> sorted = new ArrayList<>(values);
        Collections.sort(sorted);
        int n = sorted.size();
        if (n % 2 == 1) {
            return sorted.get(n / 2);
        }
        return (sorted.get(n / 2 - 1) + sorted.get(n / 2)) / 2;
    }

    private static String normalizePlace(String raw) {
        return raw.replaceAll("[\\s·•,，。；;()（）【】\\[\\]-]+", "").toLowerCase(Locale.ROOT);
    }

    public record WindowPreference(String range, int count) {
    }

    public record ScheduleHabitStats(
            List<WindowPreference> avoidedWindows,
            List<WindowPreference> preferredWindows,
            Map<String, Integer> avgDurationByTypeMin,
            Integer avgDeadlineLeadHours,
            List<String> clusteredPlaces,
            long totalFeedbackCount,
            long unsummarizedCount
    ) {
        public ScheduleHabitStats {
            avoidedWindows = avoidedWindows == null ? List.of() : List.copyOf(avoidedWindows);
            preferredWindows = preferredWindows == null ? List.of() : List.copyOf(preferredWindows);
            avgDurationByTypeMin = avgDurationByTypeMin == null
                    ? Map.of() : Collections.unmodifiableMap(new LinkedHashMap<>(avgDurationByTypeMin));
            clusteredPlaces = clusteredPlaces == null ? List.of() : List.copyOf(clusteredPlaces);
        }

        public boolean hasAnySignal() {
            return !avoidedWindows.isEmpty()
                    || !preferredWindows.isEmpty()
                    || !avgDurationByTypeMin.isEmpty()
                    || avgDeadlineLeadHours != null
                    || !clusteredPlaces.isEmpty();
        }

        public static ScheduleHabitStats empty(long total, long unsummarized) {
            return new ScheduleHabitStats(List.of(), List.of(), Map.of(), null, List.of(), total, unsummarized);
        }
    }
}
