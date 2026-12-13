package com.soothingtech.glean.task.facade.impl;

import com.soothingtech.glean.account.facade.AuditFacade;
import com.soothingtech.glean.task.facade.UserProfileFacade;
import com.soothingtech.glean.task.llm.LlmConfigStore;
import com.soothingtech.glean.task.profile.UserProfileEntry;
import com.soothingtech.glean.task.profile.UserProfileStore;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

@Service
public class UserProfileFacadeImpl implements UserProfileFacade {

    public static final String ACTION_HABIT_LEARNED = "profile.schedule_habit.learned";

    private final UserProfileStore store;
    private final LlmConfigStore llmConfigStore;
    private final AuditFacade audit;

    public UserProfileFacadeImpl(UserProfileStore store,
                                 LlmConfigStore llmConfigStore,
                                 AuditFacade audit) {
        this.store = store;
        this.llmConfigStore = llmConfigStore;
        this.audit = audit;
    }

    @Override
    public ScheduleProfileSnapshot readForScheduling(UUID userId) {
        UserProfileStore.ProfileData data = store.read(userId);
        boolean llmAvailable = llmConfigStore.resolve(userId).isActive();
        boolean effectiveEnabled = data.enabled() && llmAvailable;

        List<HabitItem> habits = new ArrayList<>();
        List<HabitItem> general = new ArrayList<>();
        for (UserProfileEntry entry : data.entries()) {
            HabitItem item = toHabitItem(entry);
            if (entry.isScheduleHabit()) {
                habits.add(item);
            } else {
                general.add(item);
            }
        }
        return new ScheduleProfileSnapshot(effectiveEnabled, data.userDisabled(), habits, general);
    }

    @Override
    public ReplaceHabitsResult replaceUnlockedAiHabits(UUID userId, List<String> learnedHabits) {
        if (!store.isLocalEnabled()) {
            return new ReplaceHabitsResult(false, false, List.of());
        }
        UserProfileStore.ProfileData before = store.read(userId);
        if (before.userDisabled()) {
            return new ReplaceHabitsResult(false, true, extractHabits(before));
        }
        UserProfileStore.ProfileData after = store.replaceUnlockedAiHabits(userId, learnedHabits);
        List<HabitItem> habits = extractHabits(after);
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("enabled", after.enabled());
        payload.put("habitCount", habits.size());
        payload.put("entryCount", after.entries().size());
        // 遵守隐私纪律：审计只记条数与开关，不记具体习惯文本
        audit.record(userId, ACTION_HABIT_LEARNED, payload);
        return new ReplaceHabitsResult(true, false, habits);
    }

    private static List<HabitItem> extractHabits(UserProfileStore.ProfileData data) {
        return data.entries().stream()
                .filter(UserProfileEntry::isScheduleHabit)
                .map(UserProfileFacadeImpl::toHabitItem)
                .toList();
    }

    private static HabitItem toHabitItem(UserProfileEntry entry) {
        return new HabitItem(
                entry.id(),
                entry.category(),
                entry.content(),
                entry.source(),
                entry.locked());
    }
}
