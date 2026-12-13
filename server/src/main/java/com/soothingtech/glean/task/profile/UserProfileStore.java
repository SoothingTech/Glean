package com.soothingtech.glean.task.profile;

import com.soothingtech.glean.common.BizException;
import com.soothingtech.glean.common.ErrorCodes;
import com.soothingtech.glean.common.Times;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 用户信息库的本机存储：{@code data/profile/<userId>.json}。
 *
 * <p>这里只存用户主动填写的自然语言事实/偏好，以及 AI 自动提炼且可由用户锁定/编辑/删除的排程习惯，
 * 不存密码、Token 等凭据。文件不进入数据库，目录已在 .gitignore 中；读取失败时返回空库。
 */
@Component
public class UserProfileStore {

    private static final Logger log = LoggerFactory.getLogger(UserProfileStore.class);
    public static final int MAX_ENTRIES = 40;
    public static final int MAX_AI_LEARNED_HABITS = 8;
    public static final int MAX_CONTENT_LENGTH = 500;
    private static final int MAX_PROMPT_CONTEXT_CHARS = 2000;
    private static final int MAX_PROMPT_LINE_CHARS = 300;

    private final UserProfileProperties properties;
    private final ObjectMapper objectMapper;
    private final Path rootDir;
    private final boolean localEnabled;
    private final Map<String, ProfileData> cache = new ConcurrentHashMap<>();

    public UserProfileStore(UserProfileProperties properties, ObjectMapper objectMapper) {
        this.properties = properties;
        this.objectMapper = objectMapper;
        this.rootDir = Path.of(properties.getDir()).toAbsolutePath().normalize();
        this.localEnabled = properties.isLocalEnabled();
    }

    public boolean isLocalEnabled() {
        return localEnabled;
    }

    public ProfileData read(UUID userId) {
        if (!localEnabled) {
            return ProfileData.empty();
        }
        String key = cacheKey(userId);
        ProfileData cached = cache.get(key);
        if (cached != null) {
            return cached;
        }
        Path file = profileFile(userId);
        if (!Files.exists(file)) {
            ProfileData empty = ProfileData.empty();
            cache.put(key, empty);
            return empty;
        }
        try {
            JsonNode root = objectMapper.readTree(Files.readString(file, StandardCharsets.UTF_8));
            List<UserProfileEntry> entries = new ArrayList<>();
            JsonNode array = root.path("entries");
            if (array.isArray()) {
                for (JsonNode node : array) {
                    String content = node.path("content").asString("").trim();
                    if (content.isEmpty()) {
                        continue;
                    }
                    String id = node.path("id").asString("");
                    String source = UserProfileEntry.normalizeSource(node.path("source").asString(""));
                    boolean locked = node.path("locked").asBoolean(false);
                    entries.add(new UserProfileEntry(
                            id.isBlank() ? UUID.randomUUID().toString() : id,
                            UserProfileEntry.normalizeCategory(node.path("category").asString("")),
                            content,
                            parseTime(node.path("updatedAt").asString("")),
                            source,
                            locked));
                    if (entries.size() >= MAX_ENTRIES) {
                        break;
                    }
                }
            }
            boolean enabled = root.path("enabled").asBoolean(false);
            boolean userDisabled = root.has("userDisabled")
                    ? root.path("userDisabled").asBoolean(false)
                    : (!enabled && !entries.isEmpty());
            ProfileData data = new ProfileData(
                    enabled,
                    List.copyOf(entries),
                    parseTime(root.path("updatedAt").asString("")),
                    userDisabled);
            cache.put(key, data);
            return data;
        } catch (RuntimeException | IOException e) {
            // 信息库损坏时保持空库；日志不输出内容
            log.warn("用户信息库读取失败 path={} error={}", file, e.getClass().getSimpleName());
            return ProfileData.empty();
        }
    }

    public ProfileData save(UUID userId, boolean enabled, List<UserProfileEntry> entries) {
        return save(userId, enabled, entries, !enabled);
    }

    public ProfileData save(UUID userId, boolean enabled, List<UserProfileEntry> entries, boolean userDisabled) {
        if (!localEnabled) {
            throw new BizException(ErrorCodes.BAD_REQUEST, 400, "当前环境已禁用本机用户信息库");
        }
        OffsetDateTime now = OffsetDateTime.now(Times.ZONE);
        ObjectNode root = objectMapper.createObjectNode();
        root.put("version", 2);
        root.put("enabled", enabled);
        root.put("userDisabled", userDisabled);
        ArrayNode array = root.putArray("entries");
        for (UserProfileEntry entry : entries) {
            ObjectNode node = array.addObject();
            node.put("id", entry.id());
            node.put("category", UserProfileEntry.normalizeCategory(entry.category()));
            node.put("content", entry.content());
            node.put("source", UserProfileEntry.normalizeSource(entry.source()));
            node.put("locked", entry.locked());
            node.put("updatedAt", (entry.updatedAt() == null ? now : entry.updatedAt()).toString());
        }
        root.put("updatedAt", now.toString());

        Path file = profileFile(userId);
        try {
            Files.createDirectories(rootDir);
            Path temp = Files.createTempFile(rootDir, "profile-", ".tmp");
            Files.writeString(temp, objectMapper.writeValueAsString(root), StandardCharsets.UTF_8);
            try {
                Files.move(temp, file, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
            } catch (AtomicMoveNotSupportedException e) {
                Files.move(temp, file, StandardCopyOption.REPLACE_EXISTING);
            }
            restrictPermissions(file);
        } catch (IOException e) {
            throw new BizException(ErrorCodes.INTERNAL_ERROR, 500, "保存本机用户信息库失败");
        }

        ProfileData saved = new ProfileData(enabled, List.copyOf(entries), now, userDisabled);
        cache.put(cacheKey(userId), saved);
        return saved;
    }

    /**
     * 更新 AI 自动学习生成的排程习惯条目：
     * <ul>
     *   <li>严格保留所有人工条目（{@code MANUAL}）与所有已锁定条目（{@code locked == true}）</li>
     *   <li>仅替换未锁定的 {@code AI_LEARNED} 排程习惯，最多写入 8 条并去重</li>
     *   <li>若用户已显式关闭总开关（{@code userDisabled == true}），保持关闭状态不擅自打开</li>
     *   <li>若用户从未显式关闭总开关且产出有效习惯，自动启用信息库使排程习惯生效</li>
     * </ul>
     */
    public synchronized ProfileData replaceUnlockedAiHabits(UUID userId, List<String> learnedHabits) {
        if (!localEnabled) {
            return ProfileData.empty();
        }
        ProfileData current = read(userId);
        if (current.userDisabled()) {
            return current;
        }
        OffsetDateTime now = OffsetDateTime.now(Times.ZONE);
        List<UserProfileEntry> kept = new ArrayList<>();
        Set<String> lockedOrManualHabitNormalized = new LinkedHashSet<>();

        for (UserProfileEntry entry : current.entries()) {
            boolean replaceableAiHabit = entry.isScheduleHabit() && entry.isAiLearned() && !entry.locked();
            if (replaceableAiHabit) {
                continue;
            }
            kept.add(entry);
            if (entry.isScheduleHabit()) {
                lockedOrManualHabitNormalized.add(normalizeForDedupe(entry.content()));
            }
        }

        int addedAi = 0;
        Set<String> seenNew = new LinkedHashSet<>();
        if (learnedHabits != null) {
            for (String raw : learnedHabits) {
                if (addedAi >= MAX_AI_LEARNED_HABITS || kept.size() >= MAX_ENTRIES) {
                    break;
                }
                if (raw == null) {
                    continue;
                }
                String clean = raw.trim();
                if (clean.isEmpty()) {
                    continue;
                }
                if (clean.length() > MAX_CONTENT_LENGTH) {
                    clean = clean.substring(0, MAX_CONTENT_LENGTH);
                }
                String norm = normalizeForDedupe(clean);
                if (norm.isEmpty() || lockedOrManualHabitNormalized.contains(norm) || !seenNew.add(norm)) {
                    continue;
                }
                kept.add(new UserProfileEntry(
                        UUID.randomUUID().toString(),
                        UserProfileEntry.CATEGORY_SCHEDULE_HABIT,
                        clean,
                        now,
                        UserProfileEntry.SOURCE_AI_LEARNED,
                        false));
                addedAi++;
            }
        }

        boolean nextEnabled = current.enabled() || (!current.userDisabled() && !kept.isEmpty());
        return save(userId, nextEnabled, kept, false);
    }

    public void delete(UUID userId) {
        if (!localEnabled) {
            throw new BizException(ErrorCodes.BAD_REQUEST, 400, "当前环境已禁用本机用户信息库");
        }
        cache.remove(cacheKey(userId));
        try {
            Files.deleteIfExists(profileFile(userId));
        } catch (IOException e) {
            throw new BizException(ErrorCodes.INTERNAL_ERROR, 500, "清除本机用户信息库失败");
        }
    }

    /**
     * 给模型的最小上下文：只包含已启用且非空的信息。
     * 总长度与单条长度都做上限，避免把提示词撑爆。
     */
    public Optional<String> promptContext(UUID userId) {
        ProfileData data = read(userId);
        if (!data.enabled() || data.entries().isEmpty()) {
            return Optional.empty();
        }
        StringBuilder sb = new StringBuilder();
        for (UserProfileEntry entry : data.entries()) {
            String content = entry.content() == null ? "" : entry.content().trim();
            if (content.isEmpty()) {
                continue;
            }
            if (content.length() > MAX_PROMPT_LINE_CHARS) {
                content = content.substring(0, MAX_PROMPT_LINE_CHARS) + "…";
            }
            String line = "- [" + UserProfileEntry.categoryLabel(entry.category()) + "] " + content + "\n";
            if (sb.length() + line.length() > MAX_PROMPT_CONTEXT_CHARS) {
                break;
            }
            sb.append(line);
        }
        return sb.isEmpty() ? Optional.empty() : Optional.of(sb.toString());
    }

    public String displayPath(UUID userId) {
        return Path.of(properties.getDir(), cacheKey(userId) + ".json")
                .toString().replace('\\', '/');
    }

    private Path profileFile(UUID userId) {
        return rootDir.resolve(cacheKey(userId) + ".json");
    }

    private static String cacheKey(UUID userId) {
        return userId == null ? "default" : userId.toString();
    }

    private static String normalizeForDedupe(String text) {
        if (text == null) {
            return "";
        }
        return text.replaceAll("[\\s\\p{Punct}，。；：、（）()【】\\[\\]—–-]+", "").toLowerCase(Locale.ROOT);
    }

    private static OffsetDateTime parseTime(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        try {
            return Times.of(OffsetDateTime.parse(raw));
        } catch (RuntimeException e) {
            return null;
        }
    }

    private static void restrictPermissions(Path file) {
        try {
            Files.setPosixFilePermissions(file, PosixFilePermissions.fromString("rw-------"));
        } catch (UnsupportedOperationException | IOException ignored) {
            // Windows 没有 POSIX 权限
        }
        try {
            Files.setAttribute(file, "dos:hidden", true);
        } catch (UnsupportedOperationException | IOException ignored) {
            // 非 Windows 或文件系统不支持时忽略
        }
    }

    /**
     * 内存/落盘共用的数据结构。
     */
    public record ProfileData(
            boolean enabled,
            List<UserProfileEntry> entries,
            OffsetDateTime updatedAt,
            boolean userDisabled
    ) {
        public ProfileData {
            entries = entries == null ? List.of() : List.copyOf(entries);
        }

        /** 向后兼容旧 3 参构造 */
        public ProfileData(boolean enabled, List<UserProfileEntry> entries, OffsetDateTime updatedAt) {
            this(enabled, entries, updatedAt, !enabled && entries != null && !entries.isEmpty());
        }

        public static ProfileData empty() {
            return new ProfileData(false, List.of(), null, false);
        }
    }
}
