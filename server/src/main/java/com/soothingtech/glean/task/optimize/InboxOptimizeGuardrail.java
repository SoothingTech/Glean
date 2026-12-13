package com.soothingtech.glean.task.optimize;

import com.soothingtech.glean.common.Times;
import com.soothingtech.glean.task.config.TriageProperties;
import com.soothingtech.glean.task.domain.Task;
import com.soothingtech.glean.task.domain.TaskType;
import com.soothingtech.glean.task.extract.PlaceAligner;
import com.soothingtech.glean.task.extract.PlaceMatch;
import com.soothingtech.glean.task.extract.TimePrecision;
import com.soothingtech.glean.task.triage.ConfidenceCalculator;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 后端确定性硬校验护栏（抹平不同大模型质量差距）。
 *
 * <p>大模型返回 {@link OptimizeDraft} 后，必须通过本层校验与修补才允许落库：
 * <ol>
 *   <li><b>权限边界（只读字段）</b>：绝不输出或修改原始消息、来源渠道、发件人身份（{@code senderLabel}）</li>
 *   <li><b>关键凭证防丢失</b>：用确定性正则从原文抽取取件码、会议号、密码、订单号、链接；AI 若丢失则强制追加至备注</li>
 *   <li><b>字段级“只增不减”保护</b>：规则已精准提取出合法时间/地点/备注时，AI 返回 null 或非法值一律拒绝覆盖</li>
 *   <li><b>格式红线与降级</b>：标题为空/占位/超长回退规则标题；分类越界回退默认分类；信息库补全置信度强制 ≤ 0.60</li>
 * </ol>
 */
@Component
public class InboxOptimizeGuardrail {

    static final int TITLE_MAX_CP = 60;
    static final int PLACE_MAX_CP = 120;
    static final int NOTE_MAX_CP = 500;
    static final int REASON_MAX_CP = 200;
    private static final double PROFILE_CONFIDENCE_CAP = 0.60;
    private static final int MAX_CREDENTIALS = 8;

    private static final String FALLBACK_TITLE = "待识别任务";
    private static final String DEFAULT_OPTIMIZE_REASON = "已精修待办标题与关键要素";

    // ==================== 关键凭证确定性提取正则 ====================

    /** 显式标注的取件码 / 提货码 / 核销码 */
    private static final Pattern PICKUP_CODE_LABELED = Pattern.compile(
            "(?:取件码|提货码|取货码|核销码|取餐码|取件号|凭码)[：:\\s#为是]*([A-Za-z0-9][A-Za-z0-9-]{2,15})");

    /** 菜鸟驿站/快递柜常见三段货架码（如 5-2-4088、12-3-1024；排除 4 位年份日期 2026-12-13） */
    private static final Pattern SHELF_CODE = Pattern.compile(
            "(?<![A-Za-z0-9-])(\\d{1,2}-\\d{1,2}-\\d{3,6})(?![A-Za-z0-9-])");

    /** 腾讯会议 / Zoom 等会议号与房间号 */
    private static final Pattern MEETING_ID = Pattern.compile(
            "(?:腾讯会议号?|会议号|房间号|会议\\s*ID|Meeting\\s*ID)[：:\\s#为是]*(\\d{3}[-\\s]?\\d{3}[-\\s]?\\d{3,4})");

    /** 入会密码 / 提取码 / 验证码 / 口令 */
    private static final Pattern ACCESS_CODE = Pattern.compile(
            "(?:入会密码|会议密码|房间密码|提取码|验证码|口令|密码)[：:\\s#为是]*([A-Za-z0-9]{4,12})");

    /** 预约号 / 排队号 / 订单号 / 凭证号 */
    private static final Pattern ORDER_CODE = Pattern.compile(
            "(?:预约号|排队号|挂号单号|订单号|快递单号|运单号|凭证号)[：:\\s#为是]*([A-Za-z0-9-]{4,24})");

    /** 线上会议 / 表单 / 提交链接 */
    private static final Pattern URL_PATTERN = Pattern.compile(
            "(https?://[^\\s\\u4e00-\\u9fa5，。！？；、）】》\"']+)");

    private final PlaceAligner placeAligner;
    private final TriageProperties triageProperties;

    public InboxOptimizeGuardrail(PlaceAligner placeAligner, TriageProperties triageProperties) {
        this.placeAligner = placeAligner;
        this.triageProperties = triageProperties;
    }

    /**
     * 对大模型输出草案执行全套确定性硬校验，产出可直接写回 {@link Task} 的安全结果。
     */
    public GuardedResult validate(Task existing,
                                  OptimizeDraft draft,
                                  List<String> allSourceTexts,
                                  OffsetDateTime capturedAt) {
        List<String> flags = new ArrayList<>();
        OffsetDateTime basis = capturedAt != null ? Times.of(capturedAt) : OffsetDateTime.now(Times.ZONE);

        // 1. 标题格式红线：为空 / 占位词 / 超过 60 码位则回退规则标题
        String finalTitle = resolveTitle(existing, draft, flags);

        // 2. 分类枚举红线：不在 TaskType 五类内则保留原分类或兜底 APPOINTMENT
        TaskType finalType = resolveType(existing, draft, flags);

        // 3. 时间字段级“只增不减” + 日程/截止互斥归一化 + 合法性防幻觉校验
        ResolvedTime finalTime = resolveTime(existing, draft, basis, flags);

        // 4. 地点字段级“只增不减” + POI 重新对齐
        ResolvedPlace finalPlace = resolvePlace(existing, draft, flags);

        // 5. 备注“只增不减” + 关键凭证防丢失强补全
        String finalNote = resolveNoteWithCredentials(
                existing, draft, allSourceTexts, finalTitle, finalPlace.placeText(), flags);

        // 6. 置信度重算 + 用户信息库补全字段强制 ≤ 0.60 上限
        Map<String, Double> parts = resolveConfidenceParts(existing, draft, finalTime, finalPlace, flags);
        double confidenceTotal = ConfidenceCalculator.calculate(parts, triageProperties.getWeights());

        // 7. 优化理由清洗与长度红线
        String reason = cleanReason(draft.optimizeReason());

        return new GuardedResult(
                finalTitle,
                finalType,
                finalTime.windowStart(),
                finalTime.windowEnd(),
                finalTime.deadline(),
                finalTime.precision(),
                finalPlace.placeId(),
                finalPlace.placeName(),
                finalPlace.placeText(),
                finalNote,
                parts,
                confidenceTotal,
                reason,
                List.copyOf(flags));
    }

    /** 从原文列表抽取关键凭证（去重、最多保留前 8 组）；同时供策略层判断是否有未抽离凭证 */
    public static List<Credential> extractCredentials(List<String> sourceTexts) {
        if (sourceTexts == null || sourceTexts.isEmpty()) {
            return List.of();
        }
        Map<String, Credential> unique = new LinkedHashMap<>();
        for (String text : sourceTexts) {
            if (text == null || text.isBlank()) {
                continue;
            }
            collectMatches(text, PICKUP_CODE_LABELED, "取件码", unique);
            collectMatches(text, SHELF_CODE, "取件码", unique);
            collectMatches(text, MEETING_ID, "会议号", unique);
            collectMatches(text, ACCESS_CODE, "密码", unique);
            collectMatches(text, ORDER_CODE, "单号", unique);
            collectMatches(text, URL_PATTERN, "链接", unique);
        }
        return new ArrayList<>(unique.values());
    }

    /** 检查给定原文是否含关键凭证且备注中尚未收纳 */
    public static boolean hasUnextractedCredential(String sourceText, String existingNote) {
        if (sourceText == null || sourceText.isBlank()) {
            return false;
        }
        List<Credential> creds = extractCredentials(List.of(sourceText));
        if (creds.isEmpty()) {
            return false;
        }
        String normNote = normalizeForContains(existingNote);
        for (Credential c : creds) {
            if (!normNote.contains(normalizeForContains(c.value()))) {
                return true;
            }
        }
        return false;
    }

    private static void collectMatches(String text, Pattern pattern, String label,
                                       Map<String, Credential> unique) {
        if (unique.size() >= MAX_CREDENTIALS) {
            return;
        }
        Matcher m = pattern.matcher(text);
        while (m.find() && unique.size() < MAX_CREDENTIALS) {
            String value = m.group(1);
            if (value == null) {
                continue;
            }
            String clean = value.trim();
            if (clean.isEmpty()) {
                continue;
            }
            String key = normalizeForContains(clean);
            if (key.length() < 3) {
                continue;
            }
            unique.putIfAbsent(key, new Credential(label, clean));
        }
    }

    private String resolveTitle(Task existing, OptimizeDraft draft, List<String> flags) {
        String candidate = draft.title() == null ? null : draft.title().trim();
        boolean invalid = candidate == null
                || candidate.isEmpty()
                || FALLBACK_TITLE.equals(candidate)
                || "null".equalsIgnoreCase(candidate)
                || "无".equals(candidate)
                || codePointLength(candidate) > TITLE_MAX_CP;
        if (invalid) {
            flags.add("TITLE_FALLBACK");
            String fallback = existing.getTitle();
            return (fallback == null || fallback.isBlank()) ? FALLBACK_TITLE : truncateCp(fallback.trim(), TITLE_MAX_CP);
        }
        return candidate;
    }

    private TaskType resolveType(Task existing, OptimizeDraft draft, List<String> flags) {
        if (draft.category() != null) {
            return draft.category();
        }
        flags.add("CATEGORY_FALLBACK");
        return existing.getType() != null ? existing.getType() : TaskType.APPOINTMENT;
    }

    private ResolvedTime resolveTime(Task existing, OptimizeDraft draft, OffsetDateTime basis, List<String> flags) {
        boolean existingHasTime = hasAnyTime(existing);
        TimePrecision existingPrecision = TimePrecision.fromCode(existing.getTimePrecision());
        ResolvedTime existingTime = new ResolvedTime(
                existing.getWindowStart(),
                existing.getWindowEnd(),
                existing.getDeadline(),
                existingHasTime ? existingPrecision : TimePrecision.UNKNOWN);

        // AI 输出时间归一化与合法性校验
        ResolvedTime aiTime = normalizeAndValidateAiTime(draft, basis);

        if (aiTime == null) {
            // AI 返回无时间或非法时间：若规则已有合法时间，坚决保护不覆盖
            if (existingHasTime) {
                flags.add(draft.hasAnyTime() ? "TIME_INVALID_PROTECTED" : "TIME_NULL_PROTECTED");
                return existingTime;
            }
            return new ResolvedTime(null, null, null, TimePrecision.UNKNOWN);
        }

        // 规则已精准提取出 MINUTE/HOUR，而 AI 退化为 RANGE 时，拒绝降级覆盖
        if (existingHasTime
                && (existingPrecision == TimePrecision.MINUTE || existingPrecision == TimePrecision.HOUR)
                && aiTime.precision() == TimePrecision.RANGE) {
            flags.add("TIME_PRECISION_PROTECTED");
            return existingTime;
        }
        return aiTime;
    }

    private ResolvedTime normalizeAndValidateAiTime(OptimizeDraft draft, OffsetDateTime basis) {
        if (draft.taskForm() == OptimizeDraft.TaskForm.UNSET || !draft.hasAnyTime()) {
            return null;
        }
        TimePrecision precision = draft.timePrecision() == null ? TimePrecision.UNKNOWN : draft.timePrecision();

        if (draft.taskForm() == OptimizeDraft.TaskForm.SCHEDULE) {
            OffsetDateTime start = draft.windowStart() != null ? draft.windowStart() : draft.deadline();
            if (start == null || !isPlausibleTimestamp(start, basis)) {
                return null;
            }
            OffsetDateTime end = draft.windowEnd();
            if (end != null) {
                if (end.isBefore(start) || !isPlausibleTimestamp(end, basis)) {
                    return null;
                }
                long maxHours = precision == TimePrecision.RANGE ? 24L * 31L : 24L;
                if (Duration.between(start, end).toHours() > maxHours) {
                    return null;
                }
            } else {
                end = start.plusMinutes(30);
            }
            TimePrecision effectivePrecision = precision.isUnknown() ? TimePrecision.MINUTE : precision;
            return new ResolvedTime(Times.of(start), Times.of(end), null, effectivePrecision);
        }

        // DEADLINE
        OffsetDateTime deadline = draft.deadline() != null
                ? draft.deadline()
                : (draft.windowEnd() != null ? draft.windowEnd() : draft.windowStart());
        if (deadline == null || !isPlausibleTimestamp(deadline, basis)) {
            return null;
        }
        TimePrecision effectivePrecision = precision.isUnknown() ? TimePrecision.MINUTE : precision;
        return new ResolvedTime(null, null, Times.of(deadline), effectivePrecision);
    }

    /** 合理时间窗校验：防止弱模型幻觉出过往年份（如 2023）或多年以后 */
    private static boolean isPlausibleTimestamp(OffsetDateTime target, OffsetDateTime basis) {
        if (target == null || basis == null) {
            return false;
        }
        OffsetDateTime minAllowed = basis.minusDays(2);
        OffsetDateTime maxAllowed = basis.plusDays(366);
        return !target.isBefore(minAllowed) && !target.isAfter(maxAllowed);
    }

    private ResolvedPlace resolvePlace(Task existing, OptimizeDraft draft, List<String> flags) {
        String existingPlaceText = blankToNull(existing.getPlaceText());
        String existingAlignedName = extractAlignedName(existing.getEvidence());
        boolean existingHasPlace = existing.getPlaceId() != null || existingPlaceText != null;

        String aiPlace = blankToNull(draft.place());
        if (aiPlace == null) {
            if (existingHasPlace) {
                flags.add("PLACE_PROTECTED");
                return new ResolvedPlace(existing.getPlaceId(), existingAlignedName, existingPlaceText);
            }
            return new ResolvedPlace(null, null, null);
        }

        String truncatedPlace = truncateCp(aiPlace, PLACE_MAX_CP);
        PlaceMatch match = placeAligner == null
                ? PlaceMatch.none()
                : placeAligner.align(truncatedPlace, existing.getUserId());
        if (match != null && match.aligned() && match.placeId() != null) {
            return new ResolvedPlace(match.placeId(), match.name(), truncatedPlace);
        }
        if (existing.getPlaceId() != null && existingAlignedName != null
                && truncatedPlace.contains(existingAlignedName)) {
            return new ResolvedPlace(existing.getPlaceId(), existingAlignedName, truncatedPlace);
        }
        return new ResolvedPlace(null, null, truncatedPlace);
    }

    private String resolveNoteWithCredentials(Task existing,
                                              OptimizeDraft draft,
                                              List<String> allSourceTexts,
                                              String finalTitle,
                                              String finalPlaceText,
                                              List<String> flags) {
        String baseNote = blankToNull(draft.note());
        if (baseNote == null && blankToNull(existing.getNote()) != null) {
            baseNote = existing.getNote().trim();
            flags.add("NOTE_PROTECTED");
        }

        List<Credential> credentials = extractCredentials(allSourceTexts);
        if (credentials.isEmpty()) {
            return baseNote == null ? null : truncateCp(baseNote, NOTE_MAX_CP);
        }

        String combinedNormalized = normalizeForContains(
                (finalTitle == null ? "" : finalTitle)
                        + " " + (baseNote == null ? "" : baseNote)
                        + " " + (finalPlaceText == null ? "" : finalPlaceText));

        List<String> missing = new ArrayList<>();
        for (Credential cred : credentials) {
            if (!combinedNormalized.contains(normalizeForContains(cred.value()))) {
                missing.add(cred.label() + " " + cred.value());
            }
        }

        if (missing.isEmpty()) {
            return baseNote == null ? null : truncateCp(baseNote, NOTE_MAX_CP);
        }

        flags.add("CREDENTIAL_APPENDED");
        String suffix = "原文凭证：" + String.join("；", missing);
        if (baseNote == null) {
            return truncateCp(suffix, NOTE_MAX_CP);
        }
        String joined = baseNote + "；" + suffix;
        if (codePointLength(joined) <= NOTE_MAX_CP) {
            return joined;
        }
        // 超长时优先裁剪正文备注，确保补回的原文凭证完整保留
        int suffixLen = codePointLength(suffix);
        if (suffixLen >= NOTE_MAX_CP) {
            return truncateCp(suffix, NOTE_MAX_CP);
        }
        int allowedBase = Math.max(0, NOTE_MAX_CP - suffixLen - 1);
        if (allowedBase == 0) {
            return suffix;
        }
        return truncateCp(baseNote, allowedBase) + "；" + suffix;
    }

    private Map<String, Double> resolveConfidenceParts(Task existing,
                                                       OptimizeDraft draft,
                                                       ResolvedTime finalTime,
                                                       ResolvedPlace finalPlace,
                                                       List<String> flags) {
        Map<String, Double> parts = new LinkedHashMap<>();
        Map<String, Double> existingParts = readExistingParts(existing.getEvidence());
        double defaultFallback = draft.overallConfidence() != null ? draft.overallConfidence() : 0.85;

        double cType = firstValid(draft.confidenceParts().get("c_type"), existingParts.get("c_type"), defaultFallback);
        double cTitle = firstValid(draft.confidenceParts().get("c_title"), existingParts.get("c_title"), defaultFallback);
        parts.put("c_type", clamp(cType));
        parts.put("c_title", clamp(cTitle));

        if (finalTime.hasTime()) {
            double timeDefault = precisionDefaultConfidence(finalTime.precision());
            double cTime = firstValid(draft.confidenceParts().get("c_time"), existingParts.get("c_time"), timeDefault);
            parts.put("c_time", clamp(cTime));
        }

        if (finalPlace.hasPlace()) {
            double cPlace = firstValid(draft.confidenceParts().get("c_place"), existingParts.get("c_place"), 0.80);
            parts.put("c_place", clamp(cPlace));
        }

        // 凡声明借助用户信息库补全的字段，后端强制置信度上限 <= 0.60
        if (draft.inferredFromProfile() != null && !draft.inferredFromProfile().isEmpty()) {
            Set<String> inferred = new LinkedHashSet<>(draft.inferredFromProfile());
            boolean capped = false;
            capped |= capPartIfInferred(parts, inferred, "title", "c_title");
            capped |= capPartIfInferred(parts, inferred, "time", "c_time");
            capped |= capPartIfInferred(parts, inferred, "place", "c_place");
            if (capped) {
                flags.add("PROFILE_CONFIDENCE_CAPPED");
            }
        }
        return parts;
    }

    private static boolean capPartIfInferred(Map<String, Double> parts, Set<String> inferred,
                                             String field, String partKey) {
        if (!inferred.contains(field)) {
            return false;
        }
        Double current = parts.get(partKey);
        if (current != null && current > PROFILE_CONFIDENCE_CAP) {
            parts.put(partKey, PROFILE_CONFIDENCE_CAP);
            return true;
        }
        return false;
    }

    private static Map<String, Double> readExistingParts(Map<String, Object> evidence) {
        Map<String, Double> out = new LinkedHashMap<>();
        if (evidence == null) {
            return out;
        }
        Object raw = evidence.get("confidenceParts");
        if (raw instanceof Map<?, ?> map) {
            map.forEach((k, v) -> {
                if (k != null && v instanceof Number n && !Double.isNaN(n.doubleValue())) {
                    out.put(String.valueOf(k), n.doubleValue());
                }
            });
        }
        return out;
    }

    private static String extractAlignedName(Map<String, Object> evidence) {
        if (evidence == null) {
            return null;
        }
        Object placeObj = evidence.get("place");
        if (placeObj instanceof Map<?, ?> map) {
            Object name = map.get("alignedName");
            return name == null ? null : blankToNull(String.valueOf(name));
        }
        return null;
    }

    private static double precisionDefaultConfidence(TimePrecision precision) {
        if (precision == null) {
            return 0.75;
        }
        return switch (precision) {
            case MINUTE -> 0.95;
            case HOUR -> 0.90;
            case DAY -> 0.80;
            case RANGE -> 0.60;
            case UNKNOWN -> 0.0;
        };
    }

    private static double firstValid(Double a, Double b, double fallback) {
        if (a != null && !a.isNaN() && !a.isInfinite() && a > 0.0) {
            return a;
        }
        if (b != null && !b.isNaN() && !b.isInfinite() && b > 0.0) {
            return b;
        }
        return fallback;
    }

    private static boolean hasAnyTime(Task task) {
        return task.getWindowStart() != null || task.getWindowEnd() != null || task.getDeadline() != null;
    }

    private static String cleanReason(String raw) {
        String clean = blankToNull(raw);
        if (clean == null) {
            return DEFAULT_OPTIMIZE_REASON;
        }
        return truncateCp(clean, REASON_MAX_CP);
    }

    private static String normalizeForContains(String raw) {
        if (raw == null) {
            return "";
        }
        return raw.replaceAll("[\\s\\-—_]+", "").toLowerCase(Locale.ROOT);
    }

    private static String blankToNull(String raw) {
        if (raw == null) {
            return null;
        }
        String s = raw.trim();
        return s.isEmpty() ? null : s;
    }

    private static double clamp(double value) {
        return Math.max(0.0, Math.min(1.0, value));
    }

    private static int codePointLength(String s) {
        return s == null ? 0 : s.codePointCount(0, s.length());
    }

    private static String truncateCp(String s, int maxCodePoints) {
        if (s == null) {
            return null;
        }
        int len = codePointLength(s);
        if (len <= maxCodePoints) {
            return s;
        }
        return s.substring(0, s.offsetByCodePoints(0, Math.max(1, maxCodePoints)));
    }

    public record Credential(String label, String value) {
    }

    private record ResolvedTime(
            OffsetDateTime windowStart,
            OffsetDateTime windowEnd,
            OffsetDateTime deadline,
            TimePrecision precision
    ) {
        boolean hasTime() {
            return precision != null && !precision.isUnknown()
                    && (windowStart != null || windowEnd != null || deadline != null);
        }
    }

    private record ResolvedPlace(UUID placeId, String placeName, String placeText) {
        boolean hasPlace() {
            return placeId != null || (placeText != null && !placeText.isBlank());
        }
    }

    /** 护栏输出的安全写回载体（不包含任何只读字段） */
    public record GuardedResult(
            String title,
            TaskType type,
            OffsetDateTime windowStart,
            OffsetDateTime windowEnd,
            OffsetDateTime deadline,
            TimePrecision timePrecision,
            UUID placeId,
            String placeName,
            String placeText,
            String note,
            Map<String, Double> confidenceParts,
            double confidenceTotal,
            String optimizeReason,
            List<String> guardrailFlags
    ) {
        public boolean hasTime() {
            return timePrecision != null && !timePrecision.isUnknown()
                    && (windowStart != null || windowEnd != null || deadline != null);
        }
    }
}
