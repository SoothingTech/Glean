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

    private UserProfileStore store() {
        UserProfileProperties properties = new UserProfileProperties();
        properties.setLocalEnabled(true);
        properties.setDir(tempDir.toString());
        return new UserProfileStore(properties, objectMapper);
    }
}
