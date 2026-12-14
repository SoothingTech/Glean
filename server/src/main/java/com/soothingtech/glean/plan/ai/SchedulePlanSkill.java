package com.soothingtech.glean.plan.ai;

import com.soothingtech.glean.common.Times;
import com.soothingtech.glean.plan.app.FreeSlotCalculator;
import com.soothingtech.glean.plan.app.ScheduleHabitStatsService;
import com.soothingtech.glean.plan.config.PlanProperties;
import com.soothingtech.glean.plan.domain.SchedulePreference;
import com.soothingtech.glean.task.facade.AiJsonFacade;
import org.springframework.stereotype.Component;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.time.DayOfWeek;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/**
 * AI 智能排程 Skill（SchedulePlanSkill）：
 * 复用用户本机大模型配置（经 {@link AiJsonFacade} 屏蔽实现细节与密钥），
 * 输入确定性计算出的「可用空闲时段（S1..Sn）+ 待排弹性任务（T1..Tm）+ 固定日程/已锁定项上下文 + 两层习惯画像 + 可选对话微调上下文」，
 * 输出严格结构化排程分配方案、对话回复、显性临时约束胶囊、可选长期习惯建议、冲突说明以及每条任务的个性化 {@code ai_plan_reason}。
 */
@Component
public class SchedulePlanSkill {

    private static final String DEFAULT_PROMPT_VERSION = "schedule/v1";
    private static final int MAX_HABIT_TAGS = 4;
    private static final int MAX_HABIT_TAG_CP = 24;
    private static final int MAX_SUMMARY_CP = 200;
    private static final int MAX_REPLY_CP = 240;
    private static final int MAX_REASON_CP = 200;
    private static final int MAX_TEMP_CONSTRAINTS = 8;
    private static final int MAX_TEMP_CONSTRAINT_CP = 28;
    private static final int MAX_SUGGESTED_HABIT_CP = 50;
    private static final int MAX_CONFLICTS = 6;
    private static final int MAX_CONFLICT_CP = 100;

    private static final String FALLBACK_SYSTEM_PROMPT = """
            你是「拾零 Glean」的 AI 智能日程规划师。只输出一个合法 JSON 对象，严禁输出多余解释或 Markdown。
            字段：summary、reply、matched_habits、temp_constraints、suggested_habit、conflicts、assignments([{task_ref,slot_ref,start,end,ai_plan_reason}])、unscheduled([{task_ref,reason}])。
            严禁移动固定日程及 locked_by_user=true 的已锁定项，严禁重叠，严禁晚于 deadline 或早于 now，必须在提供的 free_slots 内分配。
            """;

    private final AiJsonFacade aiJsonFacade;
    private final PlanProperties properties;
    private final ObjectMapper objectMapper;
    private final String systemPrompt;

    public SchedulePlanSkill(AiJsonFacade aiJsonFacade,
                             PlanProperties properties,
                             ObjectMapper objectMapper) {
        this.aiJsonFacade = aiJsonFacade;
        this.properties = properties;
        this.objectMapper = objectMapper;
        this.systemPrompt = loadSystemPrompt(properties.getAi().getPromptVersion());
    }

    public boolean isReady(UUID userId) {
        return aiJsonFacade.isReady(userId);
    }

    public SchedulePlanOutcome execute(SchedulePlanInput input) {
        if (input == null) {
            return SchedulePlanOutcome.failure("EMPTY_INPUT", "缺少排程上下文", null, promptVersion(null), 0);
        }
        if (!aiJsonFacade.isReady(input.userId())) {
            return SchedulePlanOutcome.failure("NOT_CONFIGURED", "尚未启用大模型或未配置 API Key",
                    null, promptVersion(null), 0);
        }

        String userPrompt = buildUserPrompt(input);
        // 排程提示词与输出 JSON 都远大于抽取，使用 plan.ai.timeout-ms 的总预算，不与抽取共用 20s
        AiJsonFacade.AiJsonResult result = aiJsonFacade.chatJson(
                input.userId(), systemPrompt, userPrompt, properties.getAi().getTimeoutMs());
        String version = promptVersion(result.model());
        if (!result.ok() || result.json() == null) {
            return SchedulePlanOutcome.failure(
                    result.errorCode(),
                    result.errorMessage() != null ? result.errorMessage() : "大模型调用失败，已保持现有日程不变",
                    result.model(),
                    version,
                    result.elapsedMs());
        }

        SchedulePlanDraft draft = parseDraft(result.json(), result.model(), version, result.elapsedMs());
        if (draft == null) {
            return SchedulePlanOutcome.failure("INVALID_SCHEMA", "模型返回的排程方案格式不合法，已保持现有日程不变",
                    result.model(), version, result.elapsedMs());
        }
        return SchedulePlanOutcome.success(draft);
    }

    /** 组装发给模型的紧凑 JSON 上下文（package-private 便于单元测试断言上下文注入） */
    String buildUserPrompt(SchedulePlanInput input) {
        OffsetDateTime now = Times.of(input.now());
        Map<String, Object> root = new LinkedHashMap<>();
        root.put("now", now.toString());
        root.put("weekday", cnWeekday(now.getDayOfWeek()));

        Map<String, Object> horizon = new LinkedHashMap<>();
        horizon.put("from", Times.of(input.horizonFrom()).toString());
        horizon.put("to", Times.of(input.horizonTo()).toString());
        root.put("horizon", horizon);

        // Copilot 对话与微调上下文（仅在有内容时注入，保持无对话场景 Token 精简）
        if (input.refineMode()) {
            root.put("refine_mode", true);
        }
        if (input.userInstruction() != null && !input.userInstruction().isBlank()) {
            root.put("user_instruction", input.userInstruction().trim());
        }
        if (!input.activeTempConstraints().isEmpty()) {
            root.put("active_temp_constraints", input.activeTempConstraints());
        }
        if (!input.mentionedTasks().isEmpty()) {
            List<Map<String, Object>> mentionNodes = new ArrayList<>();
            for (MentionedTaskContext m : input.mentionedTasks()) {
                Map<String, Object> node = new LinkedHashMap<>();
                if (m.ref() != null && !m.ref().isBlank()) {
                    node.put("task_ref", m.ref());
                }
                node.put("title", m.title());
                node.put("kind", m.kind());
                if (m.start() != null && m.end() != null) {
                    node.put("start", Times.of(m.start()).toString());
                    node.put("end", Times.of(m.end()).toString());
                }
                mentionNodes.add(node);
            }
            root.put("mentioned_tasks", mentionNodes);
        }
        if (!input.recentDialogue().isEmpty()) {
            List<Map<String, Object>> dialNodes = new ArrayList<>();
            for (ChatTurnContext turn : input.recentDialogue()) {
                Map<String, Object> node = new LinkedHashMap<>();
                if (turn.userInstruction() != null && !turn.userInstruction().isBlank()) {
                    node.put("user", truncateCp(turn.userInstruction(), 120));
                }
                if (turn.reply() != null && !turn.reply().isBlank()) {
                    node.put("reply", truncateCp(turn.reply(), 120));
                }
                if (!node.isEmpty()) {
                    dialNodes.add(node);
                }
            }
            if (!dialNodes.isEmpty()) {
                root.put("recent_dialogue", dialNodes);
            }
        }

        SchedulePreference pref = input.preference() != null
                ? input.preference()
                : SchedulePreference.defaults(properties);
        Map<String, Object> rules = new LinkedHashMap<>();
        rules.put("active_hours", pref.activeStart() + "-" + pref.activeEnd());
        if (pref.weekendCustomEnabled()) {
            rules.put("weekend_active_hours", pref.weekendActiveStart() + "-" + pref.weekendActiveEnd());
        }
        List<String> avoidList = new ArrayList<>();
        if (pref.avoidLunch()) {
            avoidList.add(pref.lunchStart() + "-" + pref.lunchEnd() + "(午休)");
        }
        if (pref.avoidDinner()) {
            avoidList.add(pref.dinnerStart() + "-" + pref.dinnerEnd() + "(晚饭)");
        }
        for (SchedulePreference.CustomAvoidPeriod c : pref.customAvoidPeriods()) {
            if (c != null && c.enabled()) {
                String daysTag = c.daysOfWeek().isEmpty() ? "每日" : "周" + c.daysOfWeek();
                avoidList.add(c.start() + "-" + c.end() + "(" + c.label() + "," + daysTag + ")");
            }
        }
        avoidList.add(pref.activeEnd() + "-" + pref.activeStart() + "(深夜)");
        rules.put("avoid_periods", avoidList);
        rules.put("strict_avoid_periods", pref.strictAvoidInAi());
        rules.put("prefer_same_place_clustering", pref.preferSamePlaceClustering());
        rules.put("cross_place_buffer_min", pref.interBlockBufferMinutes());
        rules.put("same_place_buffer_min", pref.samePlaceBufferMinutes());
        rules.put("ddl_lead_days", List.of(pref.ddlLeadDaysMin(), pref.ddlLeadDaysMax()));
        if (pref.ddlSafetyBufferMinutes() > 0) {
            rules.put("ddl_safety_buffer_min", pref.ddlSafetyBufferMinutes());
        }
        if (pref.maxDailyElasticMinutes() > 0) {
            rules.put("max_daily_elastic_min", pref.maxDailyElasticMinutes());
        }
        rules.put("default_durations_by_type_min", pref.taskDurationsMin());
        rules.put("block_duration_bounds_min", List.of(pref.minBlockMinutes(), pref.maxBlockMinutes()));
        rules.put("slot_align_min", pref.slotAlignMinutes());
        root.put("default_rules", rules);

        // 两层习惯画像：纯代码统计层（0 Token）+ 语义层习惯规则
        Map<String, Object> habitProfile = new LinkedHashMap<>();
        Map<String, Object> statsNode = new LinkedHashMap<>();
        ScheduleHabitStatsService.ScheduleHabitStats stats = input.stats();
        if (stats != null) {
            statsNode.put("avoided_windows", stats.avoidedWindows().stream()
                    .map(w -> w.range() + "(移出" + w.count() + "次)").toList());
            statsNode.put("preferred_windows", stats.preferredWindows().stream()
                    .map(w -> w.range() + "(移入" + w.count() + "次)").toList());
            statsNode.put("avg_duration_by_type_min", stats.avgDurationByTypeMin());
            statsNode.put("avg_deadline_lead_hours", stats.avgDeadlineLeadHours());
            statsNode.put("clustered_places", stats.clusteredPlaces());
        }
        habitProfile.put("stats_summary", statsNode);
        habitProfile.put("learned_habits", input.learnedHabits());
        if (!input.generalProfileContext().isEmpty()) {
            habitProfile.put("user_profile_hints", input.generalProfileContext());
        }
        root.put("habit_profile", habitProfile);

        // 不可移动的固定日程与用户已锁定预览项上下文（用于防冲突与顺路贴靠判断）
        List<Map<String, Object>> fixedNodes = new ArrayList<>();
        for (FixedEventContext fe : input.fixedEvents()) {
            Map<String, Object> node = new LinkedHashMap<>();
            OffsetDateTime fs = Times.of(fe.start());
            OffsetDateTime feEnd = Times.of(fe.end());
            node.put("date", fs.toLocalDate().toString());
            node.put("weekday", cnWeekday(fs.getDayOfWeek()));
            node.put("start", fs.toString());
            node.put("end", feEnd.toString());
            node.put("title", fe.title());
            if (fe.place() != null) {
                node.put("place", fe.place());
            }
            if (fe.lockedByUser()) {
                node.put("locked_by_user", true);
            }
            fixedNodes.add(node);
        }
        root.put("fixed_events", fixedNodes);

        // 确定性算出的可用空闲时间段
        List<Map<String, Object>> slotNodes = new ArrayList<>();
        for (FreeSlotCalculator.FreeSlot slot : input.freeSlots()) {
            Map<String, Object> node = new LinkedHashMap<>();
            node.put("slot_ref", slot.slotRef());
            node.put("date", slot.date().toString());
            node.put("weekday", cnWeekday(slot.date().getDayOfWeek()));
            node.put("start", Times.of(slot.start()).toString());
            node.put("end", Times.of(slot.end()).toString());
            node.put("duration_min", slot.durationMinutes());
            if (slot.containsLunch()) {
                node.put("contains_lunch", true);
            }
            if (slot.containsDinner()) {
                node.put("contains_dinner", true);
            }
            slotNodes.add(node);
        }
        root.put("free_slots", slotNodes);

        // 待排弹性任务池
        List<Map<String, Object>> taskNodes = new ArrayList<>();
        for (FlexibleTaskContext task : input.flexibleTasks()) {
            Map<String, Object> node = new LinkedHashMap<>();
            node.put("task_ref", task.taskRef());
            node.put("title", task.title());
            node.put("type", task.type());
            node.put("place", task.place());
            node.put("window_start", task.windowStart() == null ? null : Times.of(task.windowStart()).toString());
            node.put("window_end", task.windowEnd() == null ? null : Times.of(task.windowEnd()).toString());
            node.put("deadline", task.deadline() == null ? null : Times.of(task.deadline()).toString());
            node.put("default_duration_min", task.defaultDurationMin());
            if (task.unlockedFromFixed()) {
                node.put("unlocked_from_fixed", true);
            }
            if (task.currentStart() != null && task.currentEnd() != null) {
                Map<String, Object> cur = new LinkedHashMap<>();
                cur.put("start", Times.of(task.currentStart()).toString());
                cur.put("end", Times.of(task.currentEnd()).toString());
                cur.put("source", task.currentSource());
                node.put("current_plan", cur);
            }
            taskNodes.add(node);
        }
        root.put("flexible_tasks", taskNodes);

        try {
            return objectMapper.writeValueAsString(root);
        } catch (RuntimeException e) {
            return "{}";
        }
    }

    SchedulePlanDraft parseDraft(JsonNode root, String model, String promptVersion, long elapsedMs) {
        if (root == null || !root.isObject()) {
            return null;
        }
        String summary = truncateCp(textAny(root, "summary", "plan_summary"), MAX_SUMMARY_CP);
        String reply = truncateCp(textAny(root, "reply", "assistant_reply", "message"), MAX_REPLY_CP);
        if (reply == null) {
            reply = summary;
        }

        List<String> habits = parseStringList(
                root.has("matched_habits") ? root.path("matched_habits") : root.path("matchedHabits"),
                MAX_HABIT_TAGS, MAX_HABIT_TAG_CP);

        boolean tempConstraintsProvided = root.has("temp_constraints") || root.has("tempConstraints");
        List<String> tempConstraints = parseStringList(
                root.has("temp_constraints") ? root.path("temp_constraints") : root.path("tempConstraints"),
                MAX_TEMP_CONSTRAINTS, MAX_TEMP_CONSTRAINT_CP);

        String suggestedHabit = truncateCp(
                textAny(root, "suggested_habit", "suggestedLongTermHabit", "suggestedHabit"),
                MAX_SUGGESTED_HABIT_CP);

        List<String> conflicts = parseStringList(
                root.has("conflicts") ? root.path("conflicts") : root.path("conflict_warnings"),
                MAX_CONFLICTS, MAX_CONFLICT_CP);

        List<RawAssignment> assignments = new ArrayList<>();
        JsonNode assignNode = root.has("assignments") ? root.path("assignments") : root.path("plans");
        if (assignNode.isArray()) {
            for (JsonNode item : assignNode) {
                if (item == null || !item.isObject()) {
                    continue;
                }
                String taskRef = textAny(item, "task_ref", "taskRef", "task_id", "taskId");
                String slotRef = textAny(item, "slot_ref", "slotRef");
                OffsetDateTime start = parseTime(textAny(item, "start", "start_at", "startAt"));
                OffsetDateTime end = parseTime(textAny(item, "end", "end_at", "endAt"));
                String reason = truncateCp(textAny(item, "ai_plan_reason", "aiPlanReason", "reason"), MAX_REASON_CP);
                if (taskRef != null) {
                    assignments.add(new RawAssignment(taskRef, slotRef, start, end, reason));
                }
            }
        }

        List<RawUnscheduled> unscheduled = new ArrayList<>();
        JsonNode unschedNode = root.path("unscheduled");
        if (unschedNode.isArray()) {
            for (JsonNode item : unschedNode) {
                if (item == null || !item.isObject()) {
                    continue;
                }
                String taskRef = textAny(item, "task_ref", "taskRef");
                String reason = truncateCp(textAny(item, "reason"), MAX_REASON_CP);
                if (taskRef != null) {
                    unscheduled.add(new RawUnscheduled(taskRef, reason));
                }
            }
        }

        if (assignments.isEmpty() && unscheduled.isEmpty() && conflicts.isEmpty()) {
            return null;
        }
        return new SchedulePlanDraft(
                summary,
                reply,
                habits,
                tempConstraints,
                tempConstraintsProvided,
                suggestedHabit,
                conflicts,
                assignments,
                unscheduled,
                model,
                promptVersion,
                elapsedMs);
    }

    private static List<String> parseStringList(JsonNode arrayNode, int maxItems, int maxCp) {
        if (arrayNode == null || !arrayNode.isArray()) {
            return List.of();
        }
        Set<String> unique = new LinkedHashSet<>();
        for (JsonNode item : arrayNode) {
            if (unique.size() >= maxItems) {
                break;
            }
            if (item != null && item.isString()) {
                String clean = truncateCp(item.asString("").trim(), maxCp);
                if (clean != null && !clean.isBlank() && !"null".equalsIgnoreCase(clean)) {
                    unique.add(clean);
                }
            }
        }
        return new ArrayList<>(unique);
    }

    private String promptVersion(String model) {
        String base = properties.getAi().getPromptVersion();
        if (base == null || base.isBlank()) {
            base = DEFAULT_PROMPT_VERSION;
        }
        return (model != null && !model.isBlank()) ? base + "@" + model : base;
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

    private static OffsetDateTime parseTime(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        String value = raw.trim();
        try {
            return Times.of(OffsetDateTime.parse(value)).withSecond(0).withNano(0);
        } catch (RuntimeException ignored) {
            // fallback to local datetime
        }
        try {
            return Times.of(LocalDateTime.parse(value).atZone(Times.ZONE).toOffsetDateTime()).withSecond(0).withNano(0);
        } catch (RuntimeException ignored) {
            return null;
        }
    }

    private static String truncateCp(String s, int maxCp) {
        if (s == null) {
            return null;
        }
        String clean = s.trim();
        if (clean.isEmpty()) {
            return null;
        }
        if (clean.codePointCount(0, clean.length()) <= maxCp) {
            return clean;
        }
        return clean.substring(0, clean.offsetByCodePoints(0, maxCp));
    }

    private static String loadSystemPrompt(String promptVersion) {
        String version = (promptVersion == null || promptVersion.isBlank())
                ? DEFAULT_PROMPT_VERSION : promptVersion.trim();
        String path = "prompts/" + version + "-system.txt";
        try (InputStream in = SchedulePlanSkill.class.getClassLoader().getResourceAsStream(path)) {
            if (in != null) {
                String text = new String(in.readAllBytes(), StandardCharsets.UTF_8).trim();
                if (!text.isEmpty()) {
                    return text;
                }
            }
        } catch (IOException ignored) {
            // fallback
        }
        return FALLBACK_SYSTEM_PROMPT;
    }

    public record FixedEventContext(
            UUID taskId,
            UUID planId,
            String title,
            String place,
            OffsetDateTime start,
            OffsetDateTime end,
            boolean lockedByUser
    ) {
        /** 兼容旧 6 参构造（默认非用户临时锁定，即系统固定日程） */
        public FixedEventContext(UUID taskId,
                                 UUID planId,
                                 String title,
                                 String place,
                                 OffsetDateTime start,
                                 OffsetDateTime end) {
            this(taskId, planId, title, place, start, end, false);
        }
    }

    public record FlexibleTaskContext(
            String taskRef,
            UUID taskId,
            String title,
            String type,
            String place,
            OffsetDateTime windowStart,
            OffsetDateTime windowEnd,
            OffsetDateTime deadline,
            int defaultDurationMin,
            OffsetDateTime currentStart,
            OffsetDateTime currentEnd,
            String currentSource,
            boolean unlockedFromFixed
    ) {
        /** 兼容旧 12 参构造（普通弹性待办） */
        public FlexibleTaskContext(String taskRef,
                                   UUID taskId,
                                   String title,
                                   String type,
                                   String place,
                                   OffsetDateTime windowStart,
                                   OffsetDateTime windowEnd,
                                   OffsetDateTime deadline,
                                   int defaultDurationMin,
                                   OffsetDateTime currentStart,
                                   OffsetDateTime currentEnd,
                                   String currentSource) {
            this(taskRef, taskId, title, type, place, windowStart, windowEnd, deadline,
                    defaultDurationMin, currentStart, currentEnd, currentSource, false);
        }
    }

    public record MentionedTaskContext(
            String ref,
            String title,
            String kind,
            OffsetDateTime start,
            OffsetDateTime end
    ) {
    }

    public record ChatTurnContext(
            String userInstruction,
            String reply
    ) {
    }

    public record SchedulePlanInput(
            UUID userId,
            OffsetDateTime now,
            OffsetDateTime horizonFrom,
            OffsetDateTime horizonTo,
            ScheduleHabitStatsService.ScheduleHabitStats stats,
            List<String> learnedHabits,
            List<String> generalProfileContext,
            List<FixedEventContext> fixedEvents,
            List<FreeSlotCalculator.FreeSlot> freeSlots,
            List<FlexibleTaskContext> flexibleTasks,
            SchedulePreference preference,
            boolean refineMode,
            String userInstruction,
            List<String> activeTempConstraints,
            List<MentionedTaskContext> mentionedTasks,
            List<ChatTurnContext> recentDialogue
    ) {
        public SchedulePlanInput {
            learnedHabits = learnedHabits == null ? List.of() : List.copyOf(learnedHabits);
            generalProfileContext = generalProfileContext == null ? List.of() : List.copyOf(generalProfileContext);
            fixedEvents = fixedEvents == null ? List.of() : List.copyOf(fixedEvents);
            freeSlots = freeSlots == null ? List.of() : List.copyOf(freeSlots);
            flexibleTasks = flexibleTasks == null ? List.of() : List.copyOf(flexibleTasks);
            activeTempConstraints = activeTempConstraints == null ? List.of() : List.copyOf(activeTempConstraints);
            mentionedTasks = mentionedTasks == null ? List.of() : List.copyOf(mentionedTasks);
            recentDialogue = recentDialogue == null ? List.of() : List.copyOf(recentDialogue);
        }

        /** 兼容旧 10 参构造（使用系统默认排程规则，无对话上下文） */
        public SchedulePlanInput(UUID userId,
                                 OffsetDateTime now,
                                 OffsetDateTime horizonFrom,
                                 OffsetDateTime horizonTo,
                                 ScheduleHabitStatsService.ScheduleHabitStats stats,
                                 List<String> learnedHabits,
                                 List<String> generalProfileContext,
                                 List<FixedEventContext> fixedEvents,
                                 List<FreeSlotCalculator.FreeSlot> freeSlots,
                                 List<FlexibleTaskContext> flexibleTasks) {
            this(userId, now, horizonFrom, horizonTo, stats, learnedHabits, generalProfileContext,
                    fixedEvents, freeSlots, flexibleTasks, null, false, null, List.of(), List.of(), List.of());
        }

        /** 兼容 V18 11 参构造（带显性偏好，无对话上下文） */
        public SchedulePlanInput(UUID userId,
                                 OffsetDateTime now,
                                 OffsetDateTime horizonFrom,
                                 OffsetDateTime horizonTo,
                                 ScheduleHabitStatsService.ScheduleHabitStats stats,
                                 List<String> learnedHabits,
                                 List<String> generalProfileContext,
                                 List<FixedEventContext> fixedEvents,
                                 List<FreeSlotCalculator.FreeSlot> freeSlots,
                                 List<FlexibleTaskContext> flexibleTasks,
                                 SchedulePreference preference) {
            this(userId, now, horizonFrom, horizonTo, stats, learnedHabits, generalProfileContext,
                    fixedEvents, freeSlots, flexibleTasks, preference, false, null, List.of(), List.of(), List.of());
        }
    }

    public record RawAssignment(
            String taskRef,
            String slotRef,
            OffsetDateTime start,
            OffsetDateTime end,
            String aiPlanReason
    ) {
    }

    public record RawUnscheduled(String taskRef, String reason) {
    }

    public record SchedulePlanDraft(
            String summary,
            String reply,
            List<String> matchedHabits,
            List<String> tempConstraints,
            boolean tempConstraintsProvided,
            String suggestedHabit,
            List<String> conflicts,
            List<RawAssignment> assignments,
            List<RawUnscheduled> unscheduled,
            String model,
            String promptVersion,
            long elapsedMs
    ) {
        public SchedulePlanDraft {
            matchedHabits = matchedHabits == null ? List.of() : List.copyOf(matchedHabits);
            tempConstraints = tempConstraints == null ? List.of() : List.copyOf(tempConstraints);
            conflicts = conflicts == null ? List.of() : List.copyOf(conflicts);
            assignments = assignments == null ? List.of() : List.copyOf(assignments);
            unscheduled = unscheduled == null ? List.of() : List.copyOf(unscheduled);
        }

        /** 兼容旧 7 参构造 */
        public SchedulePlanDraft(String summary,
                                 List<String> matchedHabits,
                                 List<RawAssignment> assignments,
                                 List<RawUnscheduled> unscheduled,
                                 String model,
                                 String promptVersion,
                                 long elapsedMs) {
            this(summary, summary, matchedHabits, List.of(), false, null, List.of(),
                    assignments, unscheduled, model, promptVersion, elapsedMs);
        }
    }

    public record SchedulePlanOutcome(
            boolean ok,
            SchedulePlanDraft draft,
            String errorCode,
            String errorMessage,
            String model,
            String promptVersion,
            long elapsedMs
    ) {
        public static SchedulePlanOutcome success(SchedulePlanDraft draft) {
            return new SchedulePlanOutcome(true, draft, null, null,
                    draft.model(), draft.promptVersion(), draft.elapsedMs());
        }

        public static SchedulePlanOutcome failure(String errorCode, String errorMessage,
                                                  String model, String promptVersion, long elapsedMs) {
            return new SchedulePlanOutcome(false, null, errorCode, errorMessage, model, promptVersion, elapsedMs);
        }
    }
}
