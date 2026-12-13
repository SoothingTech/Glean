package com.soothingtech.glean.task.facade;

import java.util.List;
import java.util.UUID;

/**
 * 跨模块用户信息库门面：供排程模块读取排程习惯与受控回写 AI 自动学习条目。
 */
public interface UserProfileFacade {

    /** 读取排程所需的用户信息库与习惯快照 */
    ScheduleProfileSnapshot readForScheduling(UUID userId);

    /**
     * 替换未锁定的 AI 自动学习排程习惯（严格保护人工条目与已锁定条目；尊重用户显式关闭总开关）。
     */
    ReplaceHabitsResult replaceUnlockedAiHabits(UUID userId, List<String> learnedHabits);

    record HabitItem(
            String id,
            String category,
            String content,
            String source,
            boolean locked
    ) {
    }

    record ScheduleProfileSnapshot(
            boolean enabled,
            boolean userDisabled,
            List<HabitItem> scheduleHabits,
            List<HabitItem> generalContext
    ) {
        public ScheduleProfileSnapshot {
            scheduleHabits = scheduleHabits == null ? List.of() : List.copyOf(scheduleHabits);
            generalContext = generalContext == null ? List.of() : List.copyOf(generalContext);
        }
    }

    record ReplaceHabitsResult(
            boolean updated,
            boolean skippedByUserDisabled,
            List<HabitItem> scheduleHabits
    ) {
        public ReplaceHabitsResult {
            scheduleHabits = scheduleHabits == null ? List.of() : List.copyOf(scheduleHabits);
        }
    }
}
