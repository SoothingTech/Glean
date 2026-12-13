package com.soothingtech.glean.task.optimize;

import com.soothingtech.glean.common.Times;
import com.soothingtech.glean.task.config.InboxOptimizeProperties;
import com.soothingtech.glean.task.domain.TaskType;
import com.soothingtech.glean.task.extract.TimePrecision;
import com.soothingtech.glean.task.llm.LlmConfig;
import com.soothingtech.glean.task.llm.LlmConfigStore;
import com.soothingtech.glean.task.llm.OpenAiJsonClient;
import com.soothingtech.glean.task.profile.UserProfileStore;
import org.springframework.stereotype.Component;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.time.DayOfWeek;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;

/**
 * 内置待办优化 Skill（InboxOptimizeSkill）。
 *
 * <p>负责：
 * <ol>
 *   <li>动态拼装上下文（当前精确时间与星期、消息捕获时间与星期、系统分类枚举、用户信息库摘要、只读来源背景、规则基线与多渠道原文）</li>
 *   <li>以强契约 System Prompt + 5 组 Few-Shot 样例调用用户本地大模型配置</li>
 *   <li>对输出 JSON 做键名与枚举容错解析，产出 {@link OptimizeDraft} 交给后端硬校验护栏</li>
 * </ol>
 */
@Component
public class InboxOptimizeSkill {

    private static final String DEFAULT_PROMPT_VERSION = "optimize/v1";

    private static final String FALLBACK_SYSTEM_PROMPT = """
            你是「拾零」的待办精修器。只输出一个合法 JSON 对象，严禁输出解释或 Markdown。
            字段：title、task_form(SCHEDULE/DEADLINE/UNSET)、category(PICKUP/PAYMENT/BOOKING/RETURN/APPOINTMENT)、
            window_start、window_end、deadline、time_precision(MINUTE/HOUR/DAY/RANGE/UNKNOWN)、
            place、note、confidence({overall,type,title,time,place})、inferred_from_profile、optimize_reason。
            缺失字段必须填 null，严禁编造。
            """;

    private final LlmConfigStore configStore;
    private final UserProfileStore profileStore;
    private final OpenAiJsonClient jsonClient;
    private final InboxOptimizeProperties properties;
    private final ObjectMapper objectMapper;
    private final String systemPrompt;

    public InboxOptimizeSkill(LlmConfigStore configStore,
                              UserProfileStore profileStore,
                              OpenAiJsonClient jsonClient,
                              InboxOptimizeProperties properties,
                              ObjectMapper objectMapper) {
        this.configStore = configStore;
        this.profileStore = profileStore;
        this.jsonClient = jsonClient;
        this.properties = properties;
        this.objectMapper = objectMapper;
        this.systemPrompt = loadSystemPrompt(properties.getPromptVersion());
    }

    /** 当前用户本地大模型配置是否已启用且就绪（含云端 API Key 检查） */
    public boolean isReady(UUID userId) {
        return configStore.resolve(userId).isReadyForOptimize();
    }

    public OptimizeOutcome execute(OptimizeInput input) {
        if (input == null) {
            return OptimizeOutcome.failure("EMPTY_INPUT", "缺少待优化上下文", null, promptVersion(null), 0);
        }
        LlmConfig config = configStore.resolve(input.userId());
        if (!config.isReadyForOptimize()) {
            return OptimizeOutcome.failure("NOT_CONFIGURED", "尚未启用大模型或未配置 API Key",
                    config.model(), promptVersion(config), 0);
        }

        String userPrompt = buildUserPrompt(input);
        OpenAiJsonClient.CompletionResult result = jsonClient.chatJson(config, systemPrompt, userPrompt);
        String version = promptVersion(config);
        if (!result.ok() || result.json() == null) {
            return OptimizeOutcome.failure(result.errorCode(), result.errorMessage(),
                    result.model(), version, result.elapsedMs());
        }

        OptimizeDraft draft = parseDraft(result.json(), result.model(), version, result.elapsedMs());
        if (draft == null || !draft.hasUsefulField()) {
            return OptimizeOutcome.failure("EMPTY_RESULT", "模型未返回有效优化字段，已保留规则结果",
                    result.model(), version, result.elapsedMs());
        }
        return OptimizeOutcome.success(draft);
    }

    /** 动态组装单次请求的 User Prompt（公开 package-private 便于单测校验上下文注入） */
    String buildUserPrompt(OptimizeInput input) {
        OffsetDateTime now = input.now() == null ? OffsetDateTime.now(Times.ZONE) : Times.of(input.now());
        OffsetDateTime captured = input.capturedAt() == null ? now : Times.of(input.capturedAt());

        StringBuilder sb = new StringBuilder();
        sb.append("当前时间：").append(now).append("（").append(cnWeekday(now.getDayOfWeek()))
                .append("，Asia/Shanghai）\n");
        sb.append("消息捕获时间：").append(captured).append("（").append(cnWeekday(captured.getDayOfWeek()))
                .append("，Asia/Shanghai）\n");
        sb.append("系统分类枚举：").append(categorySpec()).append("\n");

        profileStore.promptContext(input.userId()).ifPresent(profile -> sb
                .append("用户信息库（仅用于补全，补全字段需写入 inferred_from_profile 且置信度 ≤ 0.60）：\n")
                .append(profile));

        sb.append("只读来源背景：").append(formatReadOnlyContext(input)).append("\n");
        sb.append("规则引擎基线：").append(formatBaselineJson(input.ruleBaseline())).append("\n");
        sb.append("待优化原始消息：\n").append(formatSourcePayload(input));
        return sb.toString();
    }

    OptimizeDraft parseDraft(JsonNode root, String model, String promptVersion, long elapsedMs) {
        if (root == null || !root.isObject()) {
            return null;
        }
        String title = textAny(root, "title");
        OptimizeDraft.TaskForm taskForm = OptimizeDraft.TaskForm.parse(textAny(root, "task_form", "taskForm"));
        TaskType category = parseCategory(textAny(root, "category", "type"));

        OffsetDateTime windowStart = parseTime(textAny(root, "window_start", "windowStart"));
        OffsetDateTime windowEnd = parseTime(textAny(root, "window_end", "windowEnd"));
        OffsetDateTime deadline = parseTime(textAny(root, "deadline"));
        TimePrecision precision = TimePrecision.fromCode(textAny(root, "time_precision", "timePrecision"));

        // 若模型漏填 task_form，按时间列保守推断
        if (taskForm == null) {
            if (deadline != null && windowStart == null && windowEnd == null) {
                taskForm = OptimizeDraft.TaskForm.DEADLINE;
            } else if (windowStart != null || windowEnd != null) {
                taskForm = OptimizeDraft.TaskForm.SCHEDULE;
            } else if (deadline != null) {
                taskForm = OptimizeDraft.TaskForm.DEADLINE;
            } else {
                taskForm = OptimizeDraft.TaskForm.UNSET;
            }
        }
        if (precision.isUnknown() && (windowStart != null || windowEnd != null || deadline != null)) {
            precision = inferPrecision(windowStart != null ? windowStart : deadline);
        }

        String place = textAny(root, "place", "place_text", "placeText", "placeName");
        String note = textAny(root, "note", "notes", "remark");
        String optimizeReason = textAny(root, "optimize_reason", "optimizeReason", "reason");

        JsonNode confNode = root.path("confidence");
        Double overall = null;
        Map<String, Double> parts = new LinkedHashMap<>();
        if (confNode.isNumber()) {
            overall = clamp(confNode.asDouble());
        } else if (confNode.isObject()) {
            overall = numberOrNull(confNode, "overall");
            putPart(parts, "c_type", numberOrNull(confNode, "type", "category"));
            putPart(parts, "c_title", numberOrNull(confNode, "title"));
            putPart(parts, "c_time", numberOrNull(confNode, "time"));
            putPart(parts, "c_place", numberOrNull(confNode, "place"));
        }

        Set<String> inferred = parseInferredFields(root);

        return new OptimizeDraft(
                title,
                taskForm,
                category,
                windowStart,
                windowEnd,
                deadline,
                precision,
                place,
                note,
                overall,
                parts,
                inferred,
                optimizeReason,
                model,
                promptVersion,
                elapsedMs);
    }

    private String formatReadOnlyContext(OptimizeInput input) {
        if (input.mergedSources().size() > 1) {
            String channels = input.mergedSources().stream()
                    .map(OptimizeInput.SourceSnippet::channelLabel)
                    .filter(s -> s != null && !s.isBlank())
                    .distinct()
                    .collect(Collectors.joining(" / "));
            return "合并自 " + input.mergedSources().size() + " 条来源"
                    + (channels.isEmpty() ? "" : "（" + channels + "）");
        }
        String channel = blankFallback(input.channelLabel(), "未知渠道");
        String conv = blankFallback(input.conversation(), "未标注会话");
        String sender = blankFallback(input.senderDisplay(), "未标注发件人");
        return channel + " / " + conv + " / 发件人：" + sender;
    }

    private String formatBaselineJson(OptimizeInput.RuleBaseline baseline) {
        if (baseline == null) {
            return "{}";
        }
        Map<String, Object> node = new LinkedHashMap<>();
        node.put("title", baseline.title());
        node.put("category", baseline.type() == null ? null : baseline.type().code());
        node.put("task_form", baseline.taskForm());
        node.put("window_start", baseline.windowStart() == null ? null : Times.of(baseline.windowStart()).toString());
        node.put("window_end", baseline.windowEnd() == null ? null : Times.of(baseline.windowEnd()).toString());
        node.put("deadline", baseline.deadline() == null ? null : Times.of(baseline.deadline()).toString());
        node.put("time_precision", baseline.timePrecision() == null ? "UNKNOWN" : baseline.timePrecision());
        node.put("place", baseline.placeText());
        node.put("note", baseline.note());
        node.put("confidence", baseline.confidence());
        try {
            return objectMapper.writeValueAsString(node);
        } catch (RuntimeException e) {
            return "{}";
        }
    }

    private String formatSourcePayload(OptimizeInput input) {
        int maxChars = Math.max(200, properties.getMaxInputChars());
        if (input.mergedSources().size() > 1) {
            StringBuilder sb = new StringBuilder();
            int idx = 1;
            for (OptimizeInput.SourceSnippet src : input.mergedSources()) {
                if (src == null || src.text() == null || src.text().isBlank()) {
                    continue;
                }
                if (!sb.isEmpty()) {
                    sb.append("\n");
                }
                sb.append("[来源").append(idx++).append(" · ")
                        .append(blankFallback(src.channelLabel(), "消息"));
                if (src.capturedAt() != null) {
                    sb.append(" · ").append(Times.of(src.capturedAt()));
                }
                sb.append("] ").append(src.text().trim());
            }
            if (!sb.isEmpty()) {
                return truncateCodePoints(sb.toString(), maxChars);
            }
        }
        String text = input.primarySourceText() == null ? "" : input.primarySourceText().trim();
        return truncateCodePoints(text, maxChars);
    }

    private String promptVersion(LlmConfig config) {
        String base = properties.getPromptVersion() == null || properties.getPromptVersion().isBlank()
                ? DEFAULT_PROMPT_VERSION : properties.getPromptVersion().trim();
        if (config != null && config.model() != null && !config.model().isBlank()) {
            return base + "@" + config.model();
        }
        return base;
    }

    private static String categorySpec() {
        return Arrays.stream(TaskType.values())
                .map(t -> t.code() + "(" + t.label() + ")")
                .collect(Collectors.joining(" / "));
    }

    private static String cnWeekday(DayOfWeek day) {
        return switch (day) {
            case MONDAY -> "星期一";
            case TUESDAY -> "星期二";
            case WEDNESDAY -> "星期三";
            case THURSDAY -> "星期四";
            case FRIDAY -> "星期五";
            case SATURDAY -> "星期六";
            case SUNDAY -> "星期日";
        };
    }

    private static Set<String> parseInferredFields(JsonNode root) {
        JsonNode node = root.has("inferred_from_profile")
                ? root.path("inferred_from_profile")
                : root.path("inferredFromProfile");
        if (!node.isArray()) {
            return Set.of();
        }
        Set<String> result = new LinkedHashSet<>();
        for (JsonNode item : node) {
            if (item != null && item.isString()) {
                String v = item.asString("").trim().toLowerCase(Locale.ROOT);
                if (!v.isEmpty()) {
                    result.add(v);
                }
            }
        }
        return result;
    }

    private static TaskType parseCategory(String raw) {
        if (raw == null) {
            return null;
        }
        TaskType byCode = TaskType.fromCode(raw);
        return byCode != null ? byCode : TaskType.fromDbValue(raw);
    }

    private static String textAny(JsonNode root, String... keys) {
        for (String key : keys) {
            JsonNode node = root.path(key);
            if (node != null && !node.isMissingNode() && !node.isNull() && node.isString()) {
                String value = node.asString("").trim();
                if (!value.isEmpty() && !"null".equalsIgnoreCase(value)) {
                    return value;
                }
            }
        }
        return null;
    }

    private static Double numberOrNull(JsonNode root, String... keys) {
        for (String key : keys) {
            JsonNode node = root.path(key);
            if (node != null && node.isNumber()) {
                return clamp(node.asDouble());
            }
        }
        return null;
    }

    private static void putPart(Map<String, Double> parts, String key, Double value) {
        if (value != null && !value.isNaN() && !value.isInfinite()) {
            parts.put(key, clamp(value));
        }
    }

    private static double clamp(double value) {
        return Math.max(0.0, Math.min(1.0, value));
    }

    private static OffsetDateTime parseTime(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        String value = raw.trim();
        try {
            return Times.of(OffsetDateTime.parse(value));
        } catch (RuntimeException ignored) {
            // 继续尝试本地日期时间
        }
        try {
            return Times.of(LocalDateTime.parse(value).atZone(Times.ZONE).toOffsetDateTime());
        } catch (RuntimeException ignored) {
            // 继续尝试纯日期
        }
        try {
            return Times.of(LocalDate.parse(value).atStartOfDay(Times.ZONE).toOffsetDateTime());
        } catch (RuntimeException ignored) {
            return null;
        }
    }

    private static TimePrecision inferPrecision(OffsetDateTime ref) {
        if (ref == null) {
            return TimePrecision.UNKNOWN;
        }
        if (ref.getHour() == 0 && ref.getMinute() == 0 && ref.getSecond() == 0) {
            return TimePrecision.DAY;
        }
        if (ref.getMinute() == 0 && ref.getSecond() == 0) {
            return TimePrecision.HOUR;
        }
        return TimePrecision.MINUTE;
    }

    private static String blankFallback(String value, String fallback) {
        return value == null || value.isBlank() ? fallback : value.trim();
    }

    private static String truncateCodePoints(String text, int maxCodePoints) {
        if (text == null) {
            return "";
        }
        int count = text.codePointCount(0, text.length());
        if (count <= maxCodePoints) {
            return text;
        }
        return text.substring(0, text.offsetByCodePoints(0, Math.max(1, maxCodePoints)));
    }

    private static String loadSystemPrompt(String promptVersion) {
        String version = (promptVersion == null || promptVersion.isBlank())
                ? DEFAULT_PROMPT_VERSION : promptVersion.trim();
        String prompt = readResource("prompts/" + version + "-system.txt");
        if (prompt == null && !DEFAULT_PROMPT_VERSION.equals(version)) {
            prompt = readResource("prompts/" + DEFAULT_PROMPT_VERSION + "-system.txt");
        }
        return prompt != null ? prompt : FALLBACK_SYSTEM_PROMPT;
    }

    private static String readResource(String path) {
        try (InputStream in = InboxOptimizeSkill.class.getClassLoader().getResourceAsStream(path)) {
            if (in == null) {
                return null;
            }
            String content = new String(in.readAllBytes(), StandardCharsets.UTF_8).trim();
            return content.isEmpty() ? null : content;
        } catch (IOException e) {
            return null;
        }
    }

    public record OptimizeOutcome(
            boolean ok,
            OptimizeDraft draft,
            String failureCode,
            String failureMessage,
            String model,
            String promptVersion,
            long elapsedMs
    ) {
        public static OptimizeOutcome success(OptimizeDraft draft) {
            return new OptimizeOutcome(true, draft, null, null,
                    draft.model(), draft.promptVersion(), draft.elapsedMs());
        }

        public static OptimizeOutcome failure(String failureCode,
                                              String failureMessage,
                                              String model,
                                              String promptVersion,
                                              long elapsedMs) {
            return new OptimizeOutcome(false, null, failureCode, failureMessage,
                    model, promptVersion, elapsedMs);
        }
    }
}
