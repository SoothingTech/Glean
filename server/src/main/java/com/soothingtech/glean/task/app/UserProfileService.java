package com.soothingtech.glean.task.app;

import com.soothingtech.glean.account.facade.AuditFacade;
import com.soothingtech.glean.common.BizException;
import com.soothingtech.glean.common.ErrorCodes;
import com.soothingtech.glean.common.Times;
import com.soothingtech.glean.task.llm.LlmConfigStore;
import com.soothingtech.glean.task.profile.UserProfileEntry;
import com.soothingtech.glean.task.profile.UserProfileStore;
import com.soothingtech.glean.task.profile.UserProfileUpdate;
import com.soothingtech.glean.task.profile.UserProfileView;
import org.springframework.stereotype.Service;

import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/**
 * 用户信息库：本机存储、按用户隔离，只有大模型启用后才允许打开。
 *
 * <p>信息库不写数据库，也不进审计 payload（审计只记条数与开关），
 * 抽取时由 {@code OpenAiCompatibleExtractionGateway} 通过 {@link UserProfileStore#promptContext} 读取。
 */
@Service
public class UserProfileService {

    public static final String ACTION_UPDATE = "profile.update";
    public static final String ACTION_DELETE = "profile.delete";

    private final UserProfileStore store;
    private final LlmConfigStore llmConfigStore;
    private final AuditFacade audit;

    public UserProfileService(UserProfileStore store,
                              LlmConfigStore llmConfigStore,
                              AuditFacade audit) {
        this.store = store;
        this.llmConfigStore = llmConfigStore;
        this.audit = audit;
    }

    public UserProfileView view(UUID userId) {
        UserProfileStore.ProfileData data = store.read(userId);
        boolean available = llmActive(userId);
        return new UserProfileView(
                // 大模型关闭时信息库不生效（文件仍保留，重新启用后恢复）
                data.enabled() && available,
                available,
                data.entries(),
                store.displayPath(userId),
                data.updatedAt());
    }

    public UserProfileView save(UUID userId, UserProfileUpdate update) {
        if (update == null) {
            throw badRequest("请求体不能为空");
        }
        UserProfileStore.ProfileData current = store.read(userId);
        boolean enabled = update.enabled() != null ? update.enabled() : current.enabled();
        if (enabled && !llmActive(userId)) {
            throw badRequest("请先启用大模型抽取，再启用用户信息库");
        }

        List<UserProfileEntry> entries = update.entries() == null
                ? current.entries()
                : normalize(update.entries(), current.entries());
        if (enabled && entries.isEmpty()) {
            throw badRequest("启用用户信息库时至少填写一条信息");
        }

        boolean userDisabled = !enabled;
        UserProfileStore.ProfileData saved = store.save(userId, enabled, entries, userDisabled);
        audit.record(userId, ACTION_UPDATE, auditPayload(saved, llmActive(userId)));
        return view(userId);
    }

    public UserProfileView delete(UUID userId) {
        UserProfileStore.ProfileData current = store.read(userId);
        store.delete(userId);
        audit.record(userId, ACTION_DELETE, auditPayload(current, llmActive(userId)));
        return view(userId);
    }

    private boolean llmActive(UUID userId) {
        return llmConfigStore.resolve(userId).isActive();
    }

    private static List<UserProfileEntry> normalize(List<UserProfileUpdate.Entry> raw,
                                                    List<UserProfileEntry> existingEntries) {
        if (raw == null || raw.isEmpty()) {
            return List.of();
        }
        if (raw.size() > UserProfileStore.MAX_ENTRIES) {
            throw badRequest("用户信息库最多保存 " + UserProfileStore.MAX_ENTRIES + " 条");
        }
        Map<String, UserProfileEntry> existingById = new LinkedHashMap<>();
        if (existingEntries != null) {
            for (UserProfileEntry existing : existingEntries) {
                if (existing != null && existing.id() != null) {
                    existingById.put(existing.id(), existing);
                }
            }
        }
        OffsetDateTime now = OffsetDateTime.now(Times.ZONE);
        List<UserProfileEntry> entries = new ArrayList<>();
        Set<String> ids = new HashSet<>();
        for (UserProfileUpdate.Entry item : raw) {
            if (item == null) {
                continue;
            }
            String content = item.content() == null ? "" : item.content().trim();
            if (content.isEmpty()) {
                continue;
            }
            if (content.length() > UserProfileStore.MAX_CONTENT_LENGTH) {
                content = content.substring(0, UserProfileStore.MAX_CONTENT_LENGTH);
            }
            String id = item.id() == null ? "" : item.id().trim();
            if (id.isEmpty() || !ids.add(id)) {
                id = UUID.randomUUID().toString();
                ids.add(id);
            }
            UserProfileEntry prev = existingById.get(id);
            String source = item.source() != null
                    ? UserProfileEntry.normalizeSource(item.source())
                    : (prev != null ? prev.source() : UserProfileEntry.SOURCE_MANUAL);
            boolean locked;
            if (item.locked() != null) {
                locked = item.locked();
            } else if (prev != null && prev.isAiLearned() && !content.equals(prev.content())) {
                // 用户手动编辑 AI 自动学习的习惯时，自动锁定防止被下一次 AI 提炼覆盖
                locked = true;
            } else {
                locked = prev != null && prev.locked();
            }
            entries.add(new UserProfileEntry(
                    id,
                    UserProfileEntry.normalizeCategory(item.category()),
                    content,
                    now,
                    source,
                    locked));
        }
        return List.copyOf(entries);
    }

    private static Map<String, Object> auditPayload(UserProfileStore.ProfileData data, boolean available) {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("enabled", data.enabled());
        payload.put("entryCount", data.entries().size());
        payload.put("llmAvailable", available);
        // 注意：不记录信息库内容，避免个人资料进入审计
        return payload;
    }

    private static BizException badRequest(String message) {
        return new BizException(ErrorCodes.BAD_REQUEST, 400, message);
    }
}
