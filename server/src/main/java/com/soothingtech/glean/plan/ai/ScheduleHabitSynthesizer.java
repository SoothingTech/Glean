package com.soothingtech.glean.plan.ai;

import com.soothingtech.glean.account.domain.ConsentLevel;
import com.soothingtech.glean.account.facade.ConsentFacade;
import com.soothingtech.glean.common.BizException;
import com.soothingtech.glean.common.ErrorCodes;
import com.soothingtech.glean.common.Times;
import com.soothingtech.glean.plan.app.ScheduleHabitStatsService;
import com.soothingtech.glean.plan.config.PlanProperties;
import com.soothingtech.glean.plan.domain.ScheduleFeedbackLog;
import com.soothingtech.glean.plan.domain.ScheduleFeedbackLogRepository;
import com.soothingtech.glean.task.facade.AiJsonFacade;
import com.soothingtech.glean.task.facade.UserProfileFacade;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.data.domain.PageRequest;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executor;

/**
 * 习惯记忆语义层（低频轻量 AI 总结）：
 * 每累计 N 条未总结有效纠偏日志（默认 8 条）或由用户手动触发「刷新排程习惯」时，
 * 调用大模型将统计摘要与零散改期日志提炼为 5~8 条简洁中文习惯，并受控写入 {@code UserProfileStore}。
 */
@Service
public class ScheduleHabitSynthesizer {

    private static final Logger log = LoggerFactory.getLogger(ScheduleHabitSynthesizer.class);
    private static final String DEFAULT_HABIT_PROMPT_VERSION = "schedule/habit-v1";
    private static final int MAX_HABIT_LINES = 8;
    private static final int MAX_HABIT_LINE_CHARS = 60;
    private static final int MAX_LOGS_FOR_LLM = 30;
    private static final DateTimeFormatter MM_DD_HH_MM = DateTimeFormatter.ofPattern("MM-dd HH:mm");

    private static final String FALLBACK_PROMPT = """
            你是「拾零」的排程习惯提炼器。只输出一个合法 JSON 对象：
            {"habits":["10~55字中文习惯规则，最多8条"],"summary":"一句话总结"}。
            严禁重复或违背 locked_habits，样本不足时严禁编造。
            """;

    private final ScheduleFeedbackLogRepository feedbackRepository;
    private final ScheduleHabitStatsService statsService;
    private final AiJsonFacade aiJsonFacade;
    private final UserProfileFacade userProfileFacade;
    private final ConsentFacade consentFacade;
    private final PlanProperties properties;
    private final ObjectMapper objectMapper;
    private final TransactionTemplate transactionTemplate;
    private final Executor scheduleHabitExecutor;
    private final String systemPrompt;

    private final Map<UUID, Instant> lastAutoTriggerAt = new ConcurrentHashMap<>();
    private final Set<UUID> inFlightUsers = ConcurrentHashMap.newKeySet();

    public ScheduleHabitSynthesizer(ScheduleFeedbackLogRepository feedbackRepository,
                                    ScheduleHabitStatsService statsService,
                                    AiJsonFacade aiJsonFacade,
                                    UserProfileFacade userProfileFacade,
                                    ConsentFacade consentFacade,
                                    PlanProperties properties,
                                    ObjectMapper objectMapper,
                                    TransactionTemplate transactionTemplate,
                                    @Qualifier("scheduleHabitExecutor") Executor scheduleHabitExecutor) {
        this.feedbackRepository = feedbackRepository;
        this.statsService = statsService;
        this.aiJsonFacade = aiJsonFacade;
        this.userProfileFacade = userProfileFacade;
        this.consentFacade = consentFacade;
        this.properties = properties;
        this.objectMapper = objectMapper;
        this.transactionTemplate = transactionTemplate;
        this.scheduleHabitExecutor = scheduleHabitExecutor;
        this.systemPrompt = loadPrompt(properties.getAi().getHabitPromptVersion());
    }

    /** 累计达到阈值时低频异步触发（绝不阻塞用户拖拽改期 HTTP 响应） */
    public void maybeTriggerAsync(UUID userId) {
        if (userId == null || !properties.getAi().isHabitAutoEnabled()) {
            return;
        }
        if (!aiJsonFacade.isReady(userId)) {
            return;
        }
        UserProfileFacade.ScheduleProfileSnapshot profile = userProfileFacade.readForScheduling(userId);
        if (profile.userDisabled()) {
            return;
        }
        int threshold = Math.max(1, properties.getAi().getHabitTriggerThreshold());
        long unsummarized = feedbackRepository.countByUserIdAndSummarizedFalse(userId);
        if (unsummarized < threshold) {
            return;
        }
        int cooldownMin = Math.max(0, properties.getAi().getHabitCooldownMinutes());
        Instant now = Instant.now();
        Instant last = lastAutoTriggerAt.get(userId);
        if (last != null && Duration.between(last, now).toMinutes() < cooldownMin) {
            return;
        }
        if (!inFlightUsers.add(userId)) {
            return;
        }
        lastAutoTriggerAt.put(userId, now);
        try {
            scheduleHabitExecutor.execute(() -> {
                try {
                    synthesizeInternal(userId, false);
                } catch (RuntimeException e) {
                    log.warn("后台自动提炼排程习惯失败 userId={} error={}", userId, e.getClass().getSimpleName());
                } finally {
                    inFlightUsers.remove(userId);
                }
            });
        } catch (RuntimeException e) {
            inFlightUsers.remove(userId);
            log.warn("提交排程习惯异步提炼失败 userId={}: {}", userId, e.getMessage());
        }
    }

    /** 用户手动触发「刷新排程习惯」 */
    public HabitRefreshResult refreshManual(UUID userId) {
        consentFacade.atLeast(userId, ConsentLevel.L1);
        if (!aiJsonFacade.isReady(userId)) {
            throw new BizException(ErrorCodes.TASK_LLM_NOT_CONFIGURED, 400,
                    "尚未启用大模型或未配置 API Key，请前往「权限控制 → 大模型管理」配置");
        }
        return synthesizeInternal(userId, true);
    }

    /** 查询统计层摘要与当前已学习习惯概况 */
    public HabitOverview overview(UUID userId) {
        consentFacade.atLeast(userId, ConsentLevel.L1);
        ScheduleHabitStatsService.ScheduleHabitStats stats = statsService.compute(userId);
        UserProfileFacade.ScheduleProfileSnapshot profile = userProfileFacade.readForScheduling(userId);
        return new HabitOverview(
                aiJsonFacade.isReady(userId),
                profile.enabled(),
                profile.userDisabled(),
                properties.getAi().getHabitTriggerThreshold(),
                stats,
                profile.scheduleHabits());
    }

    HabitRefreshResult synthesizeInternal(UUID userId, boolean manual) {
        // 1. 短读事务获取统计摘要与近期反馈日志
        SynthesisContext ctx = transactionTemplate.execute(s -> loadContext(userId));
        if (ctx == null) {
            return new HabitRefreshResult(false, false, 0, "暂无排程反馈记录",
                    List.of(), ScheduleHabitStatsService.ScheduleHabitStats.empty(0, 0));
        }
        if (ctx.profile().userDisabled()) {
            return new HabitRefreshResult(false, true, 0,
                    "用户信息库已关闭，请先开启用户信息库后再刷新排程习惯",
                    ctx.profile().scheduleHabits(), ctx.stats());
        }
        if (ctx.logs().isEmpty()) {
            return new HabitRefreshResult(false, false, 0,
                    "暂无足够的改期或完成记录，请先在日历中使用后再提炼习惯",
                    ctx.profile().scheduleHabits(), ctx.stats());
        }

        // 2. 事务外调用大模型提炼 5~8 条简洁中文习惯
        String userPrompt = buildUserPrompt(ctx);
        AiJsonFacade.AiJsonResult aiResult = aiJsonFacade.chatJson(
                userId, systemPrompt, userPrompt, properties.getAi().getTimeoutMs());
        if (!aiResult.ok() || aiResult.json() == null) {
            if (manual) {
                throw new BizException(ErrorCodes.PLAN_AI_FAILED, 502,
                        aiResult.errorMessage() != null ? aiResult.errorMessage() : "排程习惯提炼失败，请稍后重试");
            }
            return new HabitRefreshResult(false, false, 0,
                    aiResult.errorMessage(), ctx.profile().scheduleHabits(), ctx.stats());
        }

        ParsedHabits parsed = parseResponse(aiResult.json());
        if (parsed.habits().isEmpty()) {
            if (manual) {
                return new HabitRefreshResult(false, false, 0,
                        parsed.summary() != null ? parsed.summary() : "当前反馈规律尚不明显，暂未生成新习惯",
                        ctx.profile().scheduleHabits(), ctx.stats());
            }
            return new HabitRefreshResult(false, false, 0, null, ctx.profile().scheduleHabits(), ctx.stats());
        }

        // 3. 回写 UserProfileStore（严格保护已锁定与人工条目）并标记日志已总结
        UserProfileFacade.ReplaceHabitsResult replaced =
                userProfileFacade.replaceUnlockedAiHabits(userId, parsed.habits());
        if (replaced.updated() && !ctx.unsummarizedIds().isEmpty()) {
            transactionTemplate.executeWithoutResult(s -> {
                List<ScheduleFeedbackLog> rows = feedbackRepository.findAllById(ctx.unsummarizedIds());
                for (ScheduleFeedbackLog row : rows) {
                    row.markSummarized();
                }
                feedbackRepository.saveAll(rows);
            });
        }

        ScheduleHabitStatsService.ScheduleHabitStats refreshedStats = statsService.compute(userId);
        String summary = parsed.summary() != null && !parsed.summary().isBlank()
                ? parsed.summary()
                : "已提炼 " + parsed.habits().size() + " 条排程习惯并同步至用户信息库";
        return new HabitRefreshResult(
                replaced.updated(),
                replaced.skippedByUserDisabled(),
                parsed.habits().size(),
                summary,
                replaced.scheduleHabits(),
                refreshedStats);
    }

    private SynthesisContext loadContext(UUID userId) {
        ScheduleHabitStatsService.ScheduleHabitStats stats = statsService.compute(userId);
        List<ScheduleFeedbackLog> unsummarized = feedbackRepository
                .findByUserIdAndSummarizedFalseOrderByCreatedAtDesc(userId, PageRequest.of(0, MAX_LOGS_FOR_LLM));
        List<ScheduleFeedbackLog> recent = unsummarized.size() >= MAX_LOGS_FOR_LLM
                ? unsummarized
                : feedbackRepository.findByUserIdAndCreatedAtAfterOrderByCreatedAtDesc(
                        userId, OffsetDateTime.now(Times.ZONE).minusDays(60), PageRequest.of(0, MAX_LOGS_FOR_LLM));

        List<UUID> unsummarizedIds = unsummarized.stream().map(ScheduleFeedbackLog::getId).toList();
        UserProfileFacade.ScheduleProfileSnapshot profile = userProfileFacade.readForScheduling(userId);
        return new SynthesisContext(stats, recent, unsummarizedIds, profile);
    }

    String buildUserPrompt(SynthesisContext ctx) {
        Map<String, Object> payload = new LinkedHashMap<>();

        Map<String, Object> statsNode = new LinkedHashMap<>();
        statsNode.put("avoided_windows", ctx.stats().avoidedWindows().stream()
                .map(w -> w.range() + "(移出" + w.count() + "次)").toList());
        statsNode.put("preferred_windows", ctx.stats().preferredWindows().stream()
                .map(w -> w.range() + "(移入" + w.count() + "次)").toList());
        statsNode.put("avg_duration_by_type_min", ctx.stats().avgDurationByTypeMin());
        statsNode.put("avg_deadline_lead_hours", ctx.stats().avgDeadlineLeadHours());
        statsNode.put("clustered_places", ctx.stats().clusteredPlaces());
        payload.put("stats", statsNode);

        List<String> lockedHabits = ctx.profile().scheduleHabits().stream()
                .filter(h -> h.locked() || !"AI_LEARNED".equals(h.source()))
                .map(UserProfileFacade.HabitItem::content)
                .toList();
        payload.put("locked_habits", lockedHabits);

        List<Map<String, Object>> logNodes = new ArrayList<>();
        for (ScheduleFeedbackLog row : ctx.logs()) {
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("action", row.getActionType());
            item.put("type", row.getTaskType());
            if (row.getPlaceText() != null) {
                item.put("place", row.getPlaceText());
            }
            if (row.getBeforeStart() != null && row.getBeforeEnd() != null) {
                item.put("before", formatRange(row.getBeforeStart(), row.getBeforeEnd()));
            }
            if (row.getAfterStart() != null && row.getAfterEnd() != null) {
                item.put("after", formatRange(row.getAfterStart(), row.getAfterEnd()));
            }
            if (row.getBeforeDurationMin() != null && row.getAfterDurationMin() != null
                    && !row.getBeforeDurationMin().equals(row.getAfterDurationMin())) {
                item.put("duration_change_min", row.getBeforeDurationMin() + "->" + row.getAfterDurationMin());
            }
            if (row.getDeadlineLeadMinutes() != null) {
                item.put("deadline_lead_hours", Math.round(row.getDeadlineLeadMinutes() / 60.0));
            }
            logNodes.add(item);
        }
        payload.put("recent_logs", logNodes);

        try {
            return objectMapper.writeValueAsString(payload);
        } catch (RuntimeException e) {
            return "{}";
        }
    }

    static ParsedHabits parseResponse(JsonNode root) {
        if (root == null || !root.isObject()) {
            return new ParsedHabits(List.of(), null);
        }
        Set<String> unique = new LinkedHashSet<>();
        JsonNode arr = root.path("habits");
        if (arr.isArray()) {
            for (JsonNode item : arr) {
                if (unique.size() >= MAX_HABIT_LINES) {
                    break;
                }
                if (item != null && item.isString()) {
                    String clean = item.asString("").trim();
                    if (clean.length() >= 4) {
                        if (clean.codePointCount(0, clean.length()) > MAX_HABIT_LINE_CHARS) {
                            clean = clean.substring(0, clean.offsetByCodePoints(0, MAX_HABIT_LINE_CHARS));
                        }
                        unique.add(clean);
                    }
                }
            }
        }
        String summary = root.path("summary").isString() ? root.path("summary").asString("").trim() : null;
        if (summary != null && summary.isEmpty()) {
            summary = null;
        }
        return new ParsedHabits(new ArrayList<>(unique), summary);
    }

    private static String formatRange(OffsetDateTime start, OffsetDateTime end) {
        OffsetDateTime s = Times.of(start);
        OffsetDateTime e = Times.of(end);
        return s.format(MM_DD_HH_MM) + "-" + String.format("%02d:%02d", e.getHour(), e.getMinute());
    }

    private static String loadPrompt(String promptVersion) {
        String version = (promptVersion == null || promptVersion.isBlank())
                ? DEFAULT_HABIT_PROMPT_VERSION : promptVersion.trim();
        String path = "prompts/" + version + "-system.txt";
        try (InputStream in = ScheduleHabitSynthesizer.class.getClassLoader().getResourceAsStream(path)) {
            if (in != null) {
                String text = new String(in.readAllBytes(), StandardCharsets.UTF_8).trim();
                if (!text.isEmpty()) {
                    return text;
                }
            }
        } catch (IOException ignored) {
            // fallback below
        }
        return FALLBACK_PROMPT;
    }

    record SynthesisContext(
            ScheduleHabitStatsService.ScheduleHabitStats stats,
            List<ScheduleFeedbackLog> logs,
            List<UUID> unsummarizedIds,
            UserProfileFacade.ScheduleProfileSnapshot profile
    ) {
    }

    record ParsedHabits(List<String> habits, String summary) {
    }

    public record HabitOverview(
            boolean llmReady,
            boolean profileEnabled,
            boolean profileUserDisabled,
            int triggerThreshold,
            ScheduleHabitStatsService.ScheduleHabitStats stats,
            List<UserProfileFacade.HabitItem> learnedHabits
    ) {
    }

    public record HabitRefreshResult(
            boolean updated,
            boolean skippedByUserDisabled,
            int learnedCount,
            String summary,
            List<UserProfileFacade.HabitItem> scheduleHabits,
            ScheduleHabitStatsService.ScheduleHabitStats stats
    ) {
    }
}
