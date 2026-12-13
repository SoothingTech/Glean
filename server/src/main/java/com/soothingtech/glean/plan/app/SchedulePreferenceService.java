package com.soothingtech.glean.plan.app;

import com.soothingtech.glean.account.domain.ConsentLevel;
import com.soothingtech.glean.account.facade.ConsentFacade;
import com.soothingtech.glean.common.BizException;
import com.soothingtech.glean.common.ErrorCodes;
import com.soothingtech.glean.common.Times;
import com.soothingtech.glean.plan.config.PlanProperties;
import com.soothingtech.glean.plan.domain.SchedulePreference;
import com.soothingtech.glean.plan.domain.SchedulePreferenceEntity;
import com.soothingtech.glean.plan.domain.SchedulePreferenceRepository;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.ObjectMapper;

import java.time.LocalTime;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

/**
 * 用户显性排程设定服务：读取（自动与 PlanProperties 默认值合并）、校验落库、一键恢复默认。
 * 完全独立于大模型开关，未配置 AI 时也可自由设定并驱动快速规则排程。
 */
@Service
public class SchedulePreferenceService {

    private static final LocalTime MIN_ACTIVE_START = LocalTime.of(5, 0);
    private static final LocalTime MAX_ACTIVE_END = LocalTime.of(23, 45);
    private static final int MAX_LABEL_CP = 24;

    private final SchedulePreferenceRepository repository;
    private final PlanProperties planProperties;
    private final ConsentFacade consentFacade;
    private final ObjectMapper objectMapper;

    public SchedulePreferenceService(SchedulePreferenceRepository repository,
                                     PlanProperties planProperties,
                                     ConsentFacade consentFacade,
                                     ObjectMapper objectMapper) {
        this.repository = repository;
        this.planProperties = planProperties;
        this.consentFacade = consentFacade;
        this.objectMapper = objectMapper;
    }

    /** 内部读取（供排程引擎、空闲槽、AI Prompt 与护栏作为单一配置源） */
    @Transactional(readOnly = true)
    public SchedulePreference loadEffective(UUID userId) {
        SchedulePreference defaults = SchedulePreference.defaults(planProperties);
        if (userId == null) {
            return defaults;
        }
        return repository.findById(userId)
                .map(entity -> mergeWithDefaults(entity.getPreferences(), defaults))
                .orElse(defaults);
    }

    /** 对外接口视图：包含当前生效设定与系统默认值 */
    @Transactional(readOnly = true)
    public PreferenceView view(UUID userId) {
        consentFacade.atLeast(userId, ConsentLevel.L1);
        SchedulePreference defaults = SchedulePreference.defaults(planProperties);
        Optional<SchedulePreferenceEntity> entityOpt = repository.findById(userId);
        if (entityOpt.isEmpty()) {
            return new PreferenceView(defaults, defaults, false, 0, null);
        }
        SchedulePreferenceEntity entity = entityOpt.get();
        SchedulePreference effective = mergeWithDefaults(entity.getPreferences(), defaults);
        return new PreferenceView(effective, defaults, true, entity.getVersion(), Times.of(entity.getUpdatedAt()));
    }

    /** 校验并保存用户的显性排程设定 */
    @Transactional
    public PreferenceView save(UUID userId, SchedulePreference rawInput) {
        consentFacade.atLeast(userId, ConsentLevel.L1);
        if (rawInput == null) {
            throw new BizException(ErrorCodes.BAD_REQUEST, 400, "排程设定不能为空");
        }
        SchedulePreference defaults = SchedulePreference.defaults(planProperties);
        SchedulePreference normalized = validateAndNormalize(rawInput, defaults);
        Map<String, Object> map = objectMapper.convertValue(normalized, new TypeReference<>() {
        });

        SchedulePreferenceEntity entity = repository.findById(userId).orElse(null);
        if (entity == null) {
            entity = repository.saveAndFlush(new SchedulePreferenceEntity(userId, map));
        } else {
            entity.update(map);
            entity = repository.saveAndFlush(entity);
        }
        return new PreferenceView(normalized, defaults, true, entity.getVersion(), Times.of(entity.getUpdatedAt()));
    }

    /** 一键恢复默认设定 */
    @Transactional
    public PreferenceView reset(UUID userId) {
        consentFacade.atLeast(userId, ConsentLevel.L1);
        repository.findById(userId).ifPresent(repository::delete);
        SchedulePreference defaults = SchedulePreference.defaults(planProperties);
        return new PreferenceView(defaults, defaults, false, 0, null);
    }

    private SchedulePreference validateAndNormalize(SchedulePreference in, SchedulePreference defaults) {
        LocalTime activeStart = parseStrictTime(in.activeStart(), "每日可排开始时间", defaults.activeStart());
        LocalTime activeEnd = parseStrictTime(in.activeEnd(), "每日可排结束时间", defaults.activeEnd());
        if (activeStart.isBefore(MIN_ACTIVE_START) || activeEnd.isAfter(MAX_ACTIVE_END)) {
            throw bad("每日可排作息需在 05:00–23:45 之间");
        }
        if (!activeEnd.isAfter(activeStart.plusMinutes(59))) {
            throw bad("每日可排结束时间须至少晚于开始时间 1 小时");
        }

        LocalTime wkStart = parseStrictTime(in.weekendActiveStart(), "周末开始时间", defaults.weekendActiveStart());
        LocalTime wkEnd = parseStrictTime(in.weekendActiveEnd(), "周末结束时间", defaults.weekendActiveEnd());
        if (in.weekendCustomEnabled()) {
            if (wkStart.isBefore(MIN_ACTIVE_START) || wkEnd.isAfter(MAX_ACTIVE_END)) {
                throw bad("周末可排作息需在 05:00–23:45 之间");
            }
            if (!wkEnd.isAfter(wkStart.plusMinutes(59))) {
                throw bad("周末可排结束时间须至少晚于开始时间 1 小时");
            }
        }

        LocalTime lunchStart = parseStrictTime(in.lunchStart(), "午休开始时间", defaults.lunchStart());
        LocalTime lunchEnd = parseStrictTime(in.lunchEnd(), "午休结束时间", defaults.lunchEnd());
        if (in.avoidLunch() && !lunchEnd.isAfter(lunchStart)) {
            throw bad("午休结束时间必须晚于开始时间");
        }

        LocalTime dinnerStart = parseStrictTime(in.dinnerStart(), "晚饭开始时间", defaults.dinnerStart());
        LocalTime dinnerEnd = parseStrictTime(in.dinnerEnd(), "晚饭结束时间", defaults.dinnerEnd());
        if (in.avoidDinner() && !dinnerEnd.isAfter(dinnerStart)) {
            throw bad("晚饭结束时间必须晚于开始时间");
        }

        List<SchedulePreference.CustomAvoidPeriod> customPeriods = normalizeCustomAvoidPeriods(in.customAvoidPeriods());

        int interBuffer = clampRange(in.interBlockBufferMinutes(), 0, 60, "跨地点缓冲间隙");
        int sameBuffer = clampRange(in.samePlaceBufferMinutes(), 0, 30, "同地点连续间隙");
        int minFallbackBuf = Math.min(interBuffer, clampRange(in.minFallbackBufferMinutes(), 0, 30, "窄窗退避缓冲"));

        int ddlMin = clampRange(in.ddlLeadDaysMin(), 0, 7, "DDL 最小提前天数");
        int ddlMax = clampRange(in.ddlLeadDaysMax(), 0, 14, "DDL 最大提前天数");
        if (ddlMax < ddlMin) {
            throw bad("DDL 最大提前天数不能小于最小提前天数");
        }
        int ddlSafety = clampRange(in.ddlSafetyBufferMinutes(), 0, 240, "截止前安全余量");

        int maxDailyElastic = in.maxDailyElasticMinutes() <= 0
                ? 0
                : clampRange(in.maxDailyElasticMinutes(), 30, 720, "单日弹性负荷上限");

        int minBlock = clampRange(in.minBlockMinutes(), 5, 60, "单块最小时长");
        int maxBlock = clampRange(in.maxBlockMinutes(), 30, 240, "单块最大时长");
        if (maxBlock < minBlock) {
            throw bad("单块最大时长不能小于最小时长");
        }

        Map<String, Integer> durations = new LinkedHashMap<>(defaults.taskDurationsMin());
        if (in.taskDurationsMin() != null) {
            for (String type : SchedulePreference.KNOWN_TASK_TYPES) {
                Integer val = in.taskDurationsMin().get(type);
                if (val != null) {
                    int checked = clampRange(val, 5, 240, type + " 默认时长");
                    durations.put(type, Math.max(minBlock, Math.min(maxBlock, checked)));
                }
            }
        }

        int farDdlHours = clampRange(in.farDdlThresholdHours(), 12, 168, "远期 DDL 阈值");
        int floatingDays = clampRange(in.floatingSpreadDays(), 1, 14, "无 DDL 分散天数");
        int slotAlign = (in.slotAlignMinutes() == 5) ? 5 : 15;

        return new SchedulePreference(
                SchedulePreference.HH_MM.format(activeStart),
                SchedulePreference.HH_MM.format(activeEnd),
                in.weekendCustomEnabled(),
                SchedulePreference.HH_MM.format(wkStart),
                SchedulePreference.HH_MM.format(wkEnd),
                in.avoidLunch(),
                SchedulePreference.HH_MM.format(lunchStart),
                SchedulePreference.HH_MM.format(lunchEnd),
                in.avoidDinner(),
                SchedulePreference.HH_MM.format(dinnerStart),
                SchedulePreference.HH_MM.format(dinnerEnd),
                customPeriods,
                in.preferSamePlaceClustering(),
                interBuffer,
                sameBuffer,
                ddlMin,
                ddlMax,
                ddlSafety,
                maxDailyElastic,
                durations,
                farDdlHours,
                floatingDays,
                slotAlign,
                minBlock,
                maxBlock,
                minFallbackBuf,
                in.allowExplicitWindowOverride(),
                in.strictAvoidInAi()
        );
    }

    private List<SchedulePreference.CustomAvoidPeriod> normalizeCustomAvoidPeriods(
            List<SchedulePreference.CustomAvoidPeriod> rawList) {
        if (rawList == null || rawList.isEmpty()) {
            return List.of();
        }
        if (rawList.size() > SchedulePreference.MAX_CUSTOM_AVOID_PERIODS) {
            throw bad("自定义避让时段最多添加 " + SchedulePreference.MAX_CUSTOM_AVOID_PERIODS + " 条");
        }
        List<SchedulePreference.CustomAvoidPeriod> normalized = new ArrayList<>();
        for (SchedulePreference.CustomAvoidPeriod item : rawList) {
            if (item == null) {
                continue;
            }
            LocalTime s = parseStrictTime(item.start(), "自定义避让开始时间", null);
            LocalTime e = parseStrictTime(item.end(), "自定义避让结束时间", null);
            if (!e.isAfter(s)) {
                throw bad("自定义避让段「" + (item.label() == null ? "" : item.label()) + "」结束时间必须晚于开始时间");
            }
            String label = item.label() == null ? "自定义避让" : item.label().trim();
            if (label.isEmpty()) {
                label = "自定义避让";
            } else if (label.codePointCount(0, label.length()) > MAX_LABEL_CP) {
                label = label.substring(0, label.offsetByCodePoints(0, MAX_LABEL_CP));
            }
            String id = (item.id() == null || item.id().isBlank()) ? UUID.randomUUID().toString() : item.id().trim();
            Set<Integer> dows = new LinkedHashSet<>();
            if (item.daysOfWeek() != null) {
                for (Integer d : item.daysOfWeek()) {
                    if (d != null && d >= 1 && d <= 7) {
                        dows.add(d);
                    }
                }
            }
            normalized.add(new SchedulePreference.CustomAvoidPeriod(
                    id,
                    label,
                    SchedulePreference.HH_MM.format(s),
                    SchedulePreference.HH_MM.format(e),
                    new ArrayList<>(dows),
                    item.enabled()));
        }
        return normalized;
    }

    private SchedulePreference mergeWithDefaults(Map<String, Object> raw, SchedulePreference defaults) {
        if (raw == null || raw.isEmpty()) {
            return defaults;
        }
        try {
            Map<String, Object> base = objectMapper.convertValue(defaults, new TypeReference<>() {
            });
            for (Map.Entry<String, Object> entry : raw.entrySet()) {
                if (entry.getValue() != null) {
                    base.put(entry.getKey(), entry.getValue());
                }
            }
            SchedulePreference parsed = objectMapper.convertValue(base, SchedulePreference.class);
            // 兜底合并缺失的 taskDurationsMin 键
            Map<String, Integer> mergedDurations = new LinkedHashMap<>(defaults.taskDurationsMin());
            if (parsed.taskDurationsMin() != null) {
                for (String key : SchedulePreference.KNOWN_TASK_TYPES) {
                    Integer v = parsed.taskDurationsMin().get(key);
                    if (v != null && v >= 5 && v <= 240) {
                        mergedDurations.put(key, v);
                    }
                }
            }
            return new SchedulePreference(
                    parsed.activeStart(),
                    parsed.activeEnd(),
                    parsed.weekendCustomEnabled(),
                    parsed.weekendActiveStart(),
                    parsed.weekendActiveEnd(),
                    parsed.avoidLunch(),
                    parsed.lunchStart(),
                    parsed.lunchEnd(),
                    parsed.avoidDinner(),
                    parsed.dinnerStart(),
                    parsed.dinnerEnd(),
                    parsed.customAvoidPeriods(),
                    parsed.preferSamePlaceClustering(),
                    parsed.interBlockBufferMinutes(),
                    parsed.samePlaceBufferMinutes(),
                    parsed.ddlLeadDaysMin(),
                    parsed.ddlLeadDaysMax(),
                    parsed.ddlSafetyBufferMinutes(),
                    parsed.maxDailyElasticMinutes(),
                    mergedDurations,
                    parsed.farDdlThresholdHours(),
                    parsed.floatingSpreadDays(),
                    parsed.slotAlignMinutes(),
                    parsed.minBlockMinutes(),
                    parsed.maxBlockMinutes(),
                    parsed.minFallbackBufferMinutes(),
                    parsed.allowExplicitWindowOverride(),
                    parsed.strictAvoidInAi());
        } catch (RuntimeException e) {
            return defaults;
        }
    }

    private static LocalTime parseStrictTime(String raw, String field, String fallback) {
        String text = (raw == null || raw.isBlank()) ? fallback : raw.trim();
        if (text == null || text.isBlank()) {
            throw bad(field + "不能为空");
        }
        try {
            return LocalTime.parse(text, SchedulePreference.HH_MM);
        } catch (RuntimeException e) {
            throw bad(field + "格式需为 HH:mm，当前为：" + text);
        }
    }

    private static int clampRange(int value, int min, int max, String label) {
        if (value < min || value > max) {
            throw bad(label + "需在 " + min + "–" + max + " 之间");
        }
        return value;
    }

    private static BizException bad(String message) {
        return new BizException(ErrorCodes.BAD_REQUEST, 400, message);
    }

    public record PreferenceView(
            SchedulePreference preference,
            SchedulePreference defaults,
            boolean customized,
            int version,
            OffsetDateTime updatedAt
    ) {
    }
}
