package com.soothingtech.glean.task.profile;

import com.soothingtech.glean.account.facade.AuditFacade;
import com.soothingtech.glean.common.BizException;
import com.soothingtech.glean.task.app.UserProfileService;
import com.soothingtech.glean.task.config.ExtractionProperties;
import com.soothingtech.glean.task.llm.LlmConfigStore;
import com.soothingtech.glean.task.llm.LlmConnectionTester;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import tools.jackson.databind.ObjectMapper;

import java.nio.file.Path;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** 信息库的“大模型未启用不能开启”门禁与审计。 */
class UserProfileServiceTest {

    private final ObjectMapper objectMapper = new ObjectMapper();

    @TempDir
    Path tempDir;

    @Test
    void rejectsEnablingProfileWhenLlmIsNotActive() {
        ExtractionProperties llmProperties = new ExtractionProperties();
        llmProperties.setEnabled(false);
        llmProperties.setLocalConfigEnabled(false);
        UserProfileService service = service(llmProperties, new ArrayList<>());

        assertThatThrownBy(() -> service.save(UUID.randomUUID(), new UserProfileUpdate(
                true, List.of(new UserProfileUpdate.Entry(
                        "1", UserProfileEntry.CATEGORY_PLACE, "南门菜鸟驿站")))))
                .isInstanceOf(BizException.class)
                .hasMessageContaining("大模型");
    }

    @Test
    void allowsProfileAfterLlmBecomesActiveAndAuditsWithoutContent() {
        ExtractionProperties llmProperties = new ExtractionProperties();
        llmProperties.setEnabled(false);
        llmProperties.setLocalConfigEnabled(false);
        List<String> auditActions = new ArrayList<>();
        UserProfileService service = service(llmProperties, auditActions);
        UUID userId = UUID.randomUUID();

        llmProperties.setEnabled(true);
        llmProperties.setBaseUrl("https://api.example.com/v1");
        llmProperties.setModel("test-model");

        UserProfileView view = service.save(userId, new UserProfileUpdate(
                true, List.of(new UserProfileUpdate.Entry(
                        "1", UserProfileEntry.CATEGORY_PLACE, "南门菜鸟驿站"))));

        assertThat(view.available()).isTrue();
        assertThat(view.enabled()).isTrue();
        assertThat(view.entries()).hasSize(1);
        assertThat(auditActions).containsExactly(UserProfileService.ACTION_UPDATE);
    }

    private UserProfileService service(ExtractionProperties llmProperties, List<String> auditActions) {
        UserProfileProperties profileProperties = new UserProfileProperties();
        profileProperties.setLocalEnabled(true);
        profileProperties.setDir(tempDir.toString());
        UserProfileStore profileStore = new UserProfileStore(profileProperties, objectMapper);

        LlmConfigStore llmStore = new LlmConfigStore(llmProperties, objectMapper,
                new LlmConnectionTester(llmProperties, objectMapper));
        AuditFacade audit = (userId, action, payload) -> {
            auditActions.add(action);
            assertThat(payload).doesNotContainKey("entries");
        };
        return new UserProfileService(profileStore, llmStore, audit);
    }
}
