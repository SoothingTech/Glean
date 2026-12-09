package com.soothingtech.glean.task.extract;

import com.soothingtech.glean.ingest.pipeline.RulePrefilter;
import com.soothingtech.glean.task.domain.TaskType;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 规则抽取（#30）：判类型 + 生成标题 + 记录字段级证据区间。含 PR #56 评审返修。
 *
 * <p>类型判定<b>只读复用</b> ingest 的 {@link RulePrefilter}（已加载 {@code lexicon_entry} 的 Aho-Corasick Trie），
 * 不修改 ingest 任何代码，也不直接查 {@code lexicon_entry} 表。
 *
 * <p>关键约定：
 * <ul>
 *   <li>证据区间以 <b>Unicode 码位</b>计，左闭右开，必须落在原文内；越界抛 {@link EvidenceOutOfRangeException}（→ E2002）</li>
 *   <li>未命中词典时返回 {@link Draft#degraded(String, Map)}，<b>不抛异常</b>，交由接入层降级落库</li>
 *   <li>标题只允许是原文的<b>连续片段</b>；只有<b>真的被截断</b>才降低 {@code c_title}（B2）</li>
 *   <li>判出类型但找不到证据区间时，{@code c_type} 压到 {@code c_typeEvidenceMissing} 以下（B1）</li>
 * </ul>
 *
 * <p>阈值均来自配置（评审非阻塞 4），构造函数同时提供默认值版本，便于纯单测直接 {@code new}。
 */
@Component
public class RuleExtractor {

    /** 标题上限，与 {@code task.title varchar(60)} 一致 */
    static final int TITLE_MAX = 60;

    /** 类型由词典唯一命中时的置信度 */
    static final double C_TYPE_EXACT = 1.0;
    /** 类型只能靠正则/同义词等"建议"命中时的置信度 */
    static final double C_TYPE_SUGGESTED = 0.6;
    /** 判出类型但没有任何证据区间时的置信度（B1：必须显著低于 0.6） */
    static final double C_TYPE_EVIDENCE_MISSING = 0.3;
    /** 标题为原文完整连续片段 */
    static final double C_TITLE_EXACT = 1.0;
    /** 标题确实被截断到 {@link #TITLE_MAX} */
    static final double C_TITLE_TRUNCATED = 0.5;

    /** 词典"唯一命中"判定阈值，可通过 {@code glean.task.extract.exact-score} 配置（非阻塞 4） */
    static final double DEFAULT_EXACT_SCORE = 0.85;

    private static final Logger log = LoggerFactory.getLogger(RuleExtractor.class);

    private final RulePrefilter rulePrefilter;
    private final TimeExpressionParser timeParser;
    private final PlaceAligner placeAligner;
    private final double exactScore;

    /** 纯单测/默认构造：阈值取 {@link #DEFAULT_EXACT_SCORE}，不做时间解析与地点对齐 */
    public RuleExtractor(RulePrefilter rulePrefilter) {
        this(rulePrefilter, null, null, DEFAULT_EXACT_SCORE);
    }

    /** 纯单测：指定阈值，不做时间解析与地点对齐 */
    public RuleExtractor(RulePrefilter rulePrefilter, double exactScore) {
        this(rulePrefilter, null, null, exactScore);
    }

    /** 纯单测：只带时间解析（不带地点对齐） */
    public RuleExtractor(RulePrefilter rulePrefilter, TimeExpressionParser timeParser) {
        this(rulePrefilter, timeParser, null, DEFAULT_EXACT_SCORE);
    }

    /** Spring 注入用：多个构造函数时必须显式标注，否则 Spring 找不到"默认构造函数"而启动失败 */
    @Autowired
    public RuleExtractor(RulePrefilter rulePrefilter,
                         TimeExpressionParser timeParser,
                         PlaceAligner placeAligner,
                         @Value("${glean.task.extract.exact-score:0.85}") double exactScore) {
        this.rulePrefilter = rulePrefilter;
        this.timeParser = timeParser;
        this.placeAligner = placeAligner;
        this.exactScore = exactScore;
    }

    /** 原文的全部码位数（emoji 等代理对按 1 计） */
    public static int codePointLength(String text) {
        return text == null ? 0 : text.codePointCount(0, text.length());
    }

    /**
     * 抽取一条文本。任何"识别不出"的情况都走降级而不是抛异常；
     * 只有证据区间越界（即代码自身算错）才抛 {@link EvidenceOutOfRangeException}。
     */
    /** 不带基准时间与用户：只做类型/标题，时间一律 UNKNOWN，地点一律未命中 */
    public Draft extract(String text) {
        return extract(text, null, null);
    }

    /** 不带用户：地点无法对齐（没有词典归属），一律未命中 */
    public Draft extract(String text, java.time.OffsetDateTime capturedAt) {
        return extract(text, capturedAt, null);
    }

    /**
     * 抽取一条文本，时间以 {@code capturedAt} 为基准（#31）。
     * 任何"识别不出"的情况都走降级而不是抛异常。
     */
    public Draft extract(String text, java.time.OffsetDateTime capturedAt, java.util.UUID userId) {
        Map<String, EvidenceSpan> evidence = new LinkedHashMap<>();
        if (text == null || text.isBlank()) {
            return Draft.degraded("EMPTY_TEXT", evidence);
        }

        TimeRange time = parseTimeSafely(text, capturedAt);
        PlaceMatch place = alignPlaceSafely(text, userId);

        RulePrefilter.PrefilterResult result;
        try {
            result = rulePrefilter.evaluate(text);
        } catch (RuntimeException e) {
            // B5：主抽取路径不得静默吞异常——保留栈，便于定位
            log.warn("规则初筛执行失败，降级为无类型 textLength={}", codePointLength(text), e);
            return Draft.degraded("PREFILTER_UNAVAILABLE", evidence, time, place);
        }

        TaskType type = resolveType(text, result.suggestedType(), evidence);
        if (type == null) {
            // 未命中词典：不猜类型、不编标题（时间与地点仍可保留）
            return Draft.degraded("LEXICON_MISS", evidence, time, place);
        }

        // B1：判出类型但找不到证据区间时，不能仍然给满分
        boolean typeEvidenceMissing = !evidence.containsKey("type");
        double cType;
        if (typeEvidenceMissing) {
            cType = C_TYPE_EVIDENCE_MISSING;
        } else if (result.score() >= exactScore) {
            cType = C_TYPE_EXACT;
        } else {
            cType = C_TYPE_SUGGESTED;
        }

        Map<String, Double> parts = new LinkedHashMap<>();
        parts.put("c_type", cType);

        TitleResult title = buildTitle(text, evidence);
        if (title == null) {
            parts.put("c_title", 0.0);
            return new Draft(type, null, evidence, parts, "TITLE_UNAVAILABLE",
                    typeEvidenceMissing, time.windowStart(), time.windowEnd(), time.deadline(), time.precision(),
                    place.placeId(), place.name(), place);
        }
        // B2：只用真实的"是否被截断"判断，不再拿长度差猜
        parts.put("c_title", title.truncated() ? C_TITLE_TRUNCATED : C_TITLE_EXACT);

        Draft draft = new Draft(type, title.text(), evidence, parts, null,
                typeEvidenceMissing, null, null, null, TimePrecision.UNKNOWN, null, null, PlaceMatch.none());
        return draft.withTime(time, null).withPlace(place);
    }

    /** 地点对齐失败绝不导致任务丢失：一律按"未命中"处理 */
    private PlaceMatch alignPlaceSafely(String text, java.util.UUID userId) {
        if (placeAligner == null || userId == null) {
            return PlaceMatch.none();
        }
        try {
            return placeAligner.align(text, userId);
        } catch (RuntimeException e) {
            return PlaceMatch.none();
        }
    }

    /** 时间解析失败绝不导致任务丢失：一律按"说不清"处理 */
    private TimeRange parseTimeSafely(String text, java.time.OffsetDateTime capturedAt) {
        if (timeParser == null || capturedAt == null) {
            return TimeRange.unknown(null);
        }
        try {
            return timeParser.parse(text, capturedAt);
        } catch (RuntimeException e) {
            return TimeRange.unknown(null);
        }
    }

    /**
     * 由 {@code suggestedType}（中文 db 值）解析枚举，并在原文中定位对应证据区间。
     * 找不到中文键时尝试按英文 code 解析（便于测试与上游口径变化）。
     */
    private TaskType resolveType(String text, String suggestedType, Map<String, EvidenceSpan> evidence) {
        if (suggestedType == null || suggestedType.isBlank()) {
            return null;
        }
        TaskType type = TaskType.fromDbValue(suggestedType);
        if (type == null) {
            type = TaskType.fromCode(suggestedType);
        }
        if (type == null) {
            return null;
        }
        EvidenceSpan span = locateTypeKeyword(text, type);
        if (span != null) {
            evidence.put("type", span);
        }
        return type;
    }

    /** 在原文中找该类型的代表性关键词，作为类型的证据区间 */
    private EvidenceSpan locateTypeKeyword(String text, TaskType type) {
        String keyword = LexiconKeywords.firstMatch(text, type);
        if (keyword == null) {
            return null;
        }
        int start = text.indexOf(keyword);
        if (start < 0) {
            return null;
        }
        int cpStart = text.codePointCount(0, start);
        int cpEnd = cpStart + codePointLength(keyword);
        return EvidenceSpan.of(text, cpStart, cpEnd);
    }

    /** 标题结果的内部载体：正文 + 是否<b>真的</b>被截断（B2） */
    record TitleResult(String text, boolean truncated) {
    }

    /**
     * 标题：取原文第一个句读/换行之前的连续片段，去首尾空白；超过 {@link #TITLE_MAX} 码位则截断。
     * 返回 {@code null} 表示原文只含空白，无可截取内容。
     */
    private TitleResult buildTitle(String text, Map<String, EvidenceSpan> evidence) {
        String stripped = text.strip();
        if (stripped.isEmpty()) {
            return null;
        }
        int[] points = stripped.codePoints().toArray();
        int endIndex = points.length;
        for (int i = 0; i < points.length; i++) {
            if (points[i] == '\n' || points[i] == '\r' || "。！？；…!?;".indexOf(points[i]) >= 0) {
                endIndex = i;
                break;
            }
        }
        if (endIndex == 0) {
            endIndex = points.length;
        }

        int leadTrim = 0;
        while (leadTrim < endIndex && Character.isWhitespace(points[leadTrim])) {
            leadTrim++;
        }
        int tailTrim = endIndex;
        while (tailTrim > leadTrim && Character.isWhitespace(points[tailTrim - 1])) {
            tailTrim--;
        }
        if (tailTrim <= leadTrim) {
            return null;
        }

        int strippedStart = text.indexOf(stripped);
        int cpOffsetOfStripped = strippedStart <= 0 ? 0 : codePointLength(text.substring(0, strippedStart));
        int cpStart = cpOffsetOfStripped + leadTrim;
        int cpEnd = cpOffsetOfStripped + tailTrim;

        boolean truncated = cpEnd - cpStart > TITLE_MAX;
        int effectiveEnd = truncated ? cpStart + TITLE_MAX : cpEnd;

        EvidenceSpan span = EvidenceSpan.of(text, cpStart, effectiveEnd);
        evidence.put("title", span);
        return new TitleResult(span.text(), truncated);
    }
}