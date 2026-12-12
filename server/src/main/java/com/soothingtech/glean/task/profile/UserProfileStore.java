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
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 用户信息库的本机存储：{@code data/profile/<userId>.json}。
 *
 * <p>这里只存用户主动填写的自然语言事实/偏好，不存密码、Token 等凭据。
 * 文件不进入数据库，目录已在 .gitignore 中；读取失败时返回空库，不影响抽取链路。
 */
@Component
public class UserProfileStore {

    private static final Logger log = LoggerFactory.getLogger(UserProfileStore.class);
    public static final int MAX_ENTRIES = 30;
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
                    entries.add(new UserProfileEntry(
                            id.isBlank() ? UUID.randomUUID().toString() : id,
                            UserProfileEntry.normalizeCategory(node.path("category").asString("")),
                            content,
                            parseTime(node.path("updatedAt").asString(""))));
                    if (entries.size() >= MAX_ENTRIES) {
                        break;
                    }
                }
            }
            ProfileData data = new ProfileData(
                    root.path("enabled").asBoolean(false),
                    List.copyOf(entries),
                    parseTime(root.path("updatedAt").asString("")));
            cache.put(key, data);
            return data;
        } catch (RuntimeException | IOException e) {
            // 信息库损坏时保持空库；日志不输出内容
            log.warn("用户信息库读取失败 path={} error={}", file, e.getClass().getSimpleName());
            return ProfileData.empty();
        }
    }

    public ProfileData save(UUID userId, boolean enabled, List<UserProfileEntry> entries) {
        if (!localEnabled) {
            throw new BizException(ErrorCodes.BAD_REQUEST, 400, "当前环境已禁用本机用户信息库");
        }
        OffsetDateTime now = OffsetDateTime.now(Times.ZONE);
        ObjectNode root = objectMapper.createObjectNode();
        root.put("version", 1);
        root.put("enabled", enabled);
        ArrayNode array = root.putArray("entries");
        for (UserProfileEntry entry : entries) {
            ObjectNode node = array.addObject();
            node.put("id", entry.id());
            node.put("category", UserProfileEntry.normalizeCategory(entry.category()));
            node.put("content", entry.content());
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

        ProfileData saved = new ProfileData(enabled, List.copyOf(entries), now);
        cache.put(cacheKey(userId), saved);
        return saved;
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
            OffsetDateTime updatedAt
    ) {
        public ProfileData {
            entries = entries == null ? List.of() : List.copyOf(entries);
        }

        public static ProfileData empty() {
            return new ProfileData(false, List.of(), null);
        }
    }
}
