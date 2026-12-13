package com.soothingtech.glean.task.profile;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import tools.jackson.databind.ObjectMapper;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/** 信息库本机落盘、开关与提示词上下文裁剪。 */
class UserProfileStoreTest {

    private final ObjectMapper objectMapper = new ObjectMapper();

    @TempDir
    Path tempDir;

    @Test
    void savesEntriesAndBuildsCompactPromptContext() throws Exception {
        UserProfileStore store = store();
        UUID userId = UUID.randomUUID();

        store.save(userId, true, List.of(
                new UserProfileEntry("1", UserProfileEntry.CATEGORY_PLACE,
                        "常用取件点：南门菜鸟驿站", OffsetDateTime.now()),
                new UserProfileEntry("2", UserProfileEntry.CATEGORY_SCHEDULE,
                        "周三下午有课，不方便处理事务", OffsetDateTime.now())));

        String raw = Files.readString(tempDir.resolve(userId + ".json"), StandardCharsets.UTF_8);
        assertThat(raw).contains("南门菜鸟驿站").contains("周三下午");

        String context = store.promptContext(userId).orElseThrow();
        assertThat(context).contains("[地点] 常用取件点：南门菜鸟驿站")
                .contains("[日程] 周三下午有课");
    }

    @Test
    void disabledProfileProducesNoPromptContext() {
        UserProfileStore store = store();
        UUID userId = UUID.randomUUID();
        store.save(userId, false, List.of(new UserProfileEntry("1",
                UserProfileEntry.CATEGORY_PLACE, "南门菜鸟驿站", OffsetDateTime.now())));

        assertThat(store.promptContext(userId)).isEmpty();
        assertThat(store.read(userId).enabled()).isFalse();
    }

    @Test
    void truncatesLongEntriesInPromptContext() {
        UserProfileStore store = store();
        UUID userId = UUID.randomUUID();
        store.save(userId, true, List.of(new UserProfileEntry("1",
                UserProfileEntry.CATEGORY_OTHER, "很长的信息".repeat(200), OffsetDateTime.now())));

        String context = store.promptContext(userId).orElseThrow();
        assertThat(context.length()).isLessThan(400);
        assertThat(context).endsWith("…\n");
    }

    @Test
    void replaceUnlockedAiHabitsPreservesLockedAndManualEntriesAndRespectsUserDisabled() {
        UserProfileStore store = store();
        UUID userId = UUID.randomUUID();

        // 1. 全新用户从未显式关闭总开关：AI 首次写入排程习惯时自动生效
        UserProfileStore.ProfileData first = store.replaceUnlockedAiHabits(userId, List.of(
                "17:30–19:00 晚饭时段不排任务",
                "取件通常需要 20 分钟"));
        assertThat(first.enabled()).isTrue();
        assertThat(first.entries()).hasSize(2);
        assertThat(first.entries()).allMatch(e -> e.isScheduleHabit() && e.isAiLearned() && !e.locked());

        // 2. 用户锁定其中一条并新增一条人工条目，再次 AI 刷新时仅替换未锁定条目
        UserProfileEntry lockedAi = new UserProfileEntry(
                first.entries().get(0).id(), UserProfileEntry.CATEGORY_SCHEDULE_HABIT,
                "17:30–19:00 晚饭时段不排任务", OffsetDateTime.now(),
                UserProfileEntry.SOURCE_AI_LEARNED, true);
        UserProfileEntry manualPlace = new UserProfileEntry(
                "manual-1", UserProfileEntry.CATEGORY_PLACE,
                "常用取件点：南门菜鸟驿站", OffsetDateTime.now(),
                UserProfileEntry.SOURCE_MANUAL, false);
        store.save(userId, true, List.of(lockedAi, first.entries().get(1), manualPlace), false);

        UserProfileStore.ProfileData second = store.replaceUnlockedAiHabits(userId, List.of(
                "中心图书馆与驿站习惯课后顺路打包"));
        assertThat(second.entries()).extracting(UserProfileEntry::content)
                .containsExactlyInAnyOrder(
                        "17:30–19:00 晚饭时段不排任务",
                        "常用取件点：南门菜鸟驿站",
                        "中心图书馆与驿站习惯课后顺路打包");

        // 3. 用户显式关闭总开关后，AI 刷新绝不擅自重新打开或覆写
        store.save(userId, false, second.entries(), true);
        UserProfileStore.ProfileData afterDisabled = store.replaceUnlockedAiHabits(userId, List.of("不应覆盖"));
        assertThat(afterDisabled.enabled()).isFalse();
        assertThat(afterDisabled.entries()).extracting(UserProfileEntry::content)
                .doesNotContain("不应覆盖");
    }

    private UserProfileStore store() {
        UserProfileProperties properties = new UserProfileProperties();
        properties.setLocalEnabled(true);
        properties.setDir(tempDir.toString());
        return new UserProfileStore(properties, objectMapper);
    }
}
