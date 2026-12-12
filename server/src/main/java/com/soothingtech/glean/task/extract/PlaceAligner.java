package com.soothingtech.glean.task.extract;

import com.soothingtech.glean.task.domain.Poi;
import com.soothingtech.glean.task.domain.PoiRepository;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * 地点原文 → 本地 POI 词典对齐（#32）。
 *
 * <p><b>零外部调用</b>：只读 {@code poi} 表（用户自己的地点词典），不碰任何地图 API，
 * 也不从 ingest / external 取数。
 *
 * <p>匹配方式：把词典里每个点的正式名与别名，按长度降序在原文中做子串匹配
 * （长词优先，避免"驿站"抢占"菜鸟驿站"）。命中的不同 POI 数为 1 → 唯一；>1 → 多候选；0 → 未命中。
 *
 * <p>字典为空、该点被禁用、或查询异常时一律走"未命中"，<b>不抛异常</b>。
 */
@Component
public class PlaceAligner {

    /** 唯一命中 */
    public static final double C_PLACE_UNIQUE = 1.0;
    /** 多个候选：折半 */
    public static final double C_PLACE_AMBIGUOUS = 0.5;
    /** 未命中 */
    public static final double C_PLACE_MISS = 0.0;

    private final PoiRepository poiRepository;

    public PlaceAligner(PoiRepository poiRepository) {
        this.poiRepository = poiRepository;
    }

    /**
     * 从原文里抽取地点短语并对齐到词典。
     *
     * @param text   原文
     * @param userId 词典归属用户
     */
    public PlaceMatch align(String text, UUID userId) {
        if (text == null || text.isBlank() || userId == null) {
            return PlaceMatch.none();
        }

        List<Poi> dictionary;
        try {
            dictionary = poiRepository.findByUserIdAndEnabledTrueOrderByNameAsc(userId);
        } catch (RuntimeException e) {
            // 词典读不出来仍尝试做通用地点短语抽取，不让任务丢
            return miss(text, extractRawPhrase(text));
        }
        if (dictionary == null || dictionary.isEmpty()) {
            // 用户尚未维护个人 POI 词典时，仍对常见校园地点与线上平台做规则抽取
            return miss(text, extractRawPhrase(text));
        }

        // 收集全部候选命中（词条已在 Poi.matchTerms 里过滤掉单字）
        List<Hit> all = new ArrayList<>();
        for (Poi poi : dictionary) {
            for (String term : poi.matchTerms()) {
                int from = 0;
                while (from <= text.length() - term.length()) {
                    int index = text.indexOf(term, from);
                    if (index < 0) {
                        break;
                    }
                    all.add(new Hit(poi, index, term));
                    from = index + 1;
                }
            }
        }

        // 最长优先 + 剔除被更长命中覆盖的区间（#32 返修 B1）：
        // 「去南门取快递」中 `南门` 先占住区间，「门」这类更短命中就不会再算一次；
        // 「去校医院复查」同理只会认 `校医院`，不会再拆成 `医院`。
        all.sort((a, b) -> {
            int byLength = Integer.compare(codepointLength(b.term()), codepointLength(a.term()));
            return byLength != 0 ? byLength : Integer.compare(a.index(), b.index());
        });
        Map<UUID, Hit> hits = new LinkedHashMap<>();
        List<Hit> chosen = new ArrayList<>();
        for (Hit hit : all) {
            int start = hit.index();
            int end = start + hit.term().length();
            // 只有当更长的命中「严格包含」当前命中时才丢弃；
            // 同一区间被多个 POI 共用的词条要全部保留 —— 那正是"多候选"的来源。
            boolean covered = chosen.stream().anyMatch(c -> {
                int cs = c.index();
                int ce = cs + c.term().length();
                return cs <= start && ce >= end && (ce - cs) > (end - start);
            });
            if (covered) {
                continue;
            }
            chosen.add(hit);
            hits.putIfAbsent(hit.poi().getId(), hit);
        }

        if (hits.isEmpty()) {
            // 未命中：尽量把疑似地点短语原样留在证据里
            return miss(text, extractRawPhrase(text));
        }

        List<Hit> ordered = new ArrayList<>(hits.values());
        ordered.sort((a, b) -> Integer.compare(a.index(), b.index()));
        List<String> candidateNames = ordered.stream().map(h -> h.poi().getName()).toList();

        if (ordered.size() == 1) {
            Hit only = ordered.get(0);
            EvidenceSpan span = spanOf(text, only.term());
            Map<String, Object> evidence = new LinkedHashMap<>();
            evidence.put("text", only.term());
            evidence.put("matchedTerm", only.term());
            evidence.put("alignedName", only.poi().getName());
            evidence.put("ambiguous", false);
            evidence.put("candidates", candidateNames);
            if (only.poi().getArea() != null) {
                evidence.put("area", only.poi().getArea());
            }
            if (span != null) {
                evidence.put("span", List.of(span.start(), span.end()));
            }
            return new PlaceMatch(only.poi().getId(), only.poi().getName(), candidateNames,
                    C_PLACE_UNIQUE, evidence, PlaceMatch.MatchKind.UNIQUE);
        }

        // 多候选：不硬选，placeId 置 null
        Hit first = ordered.get(0);
        EvidenceSpan span = spanOf(text, first.term());
        Map<String, Object> evidence = new LinkedHashMap<>();
        evidence.put("text", first.term());
        evidence.put("ambiguous", true);
        evidence.put("candidates", candidateNames);
        if (span != null) {
            evidence.put("span", List.of(span.start(), span.end()));
        }
        return new PlaceMatch(null, null, candidateNames,
                C_PLACE_AMBIGUOUS, evidence, PlaceMatch.MatchKind.AMBIGUOUS);
    }

    private static PlaceMatch miss(String text, String rawPhrase) {
        if (rawPhrase == null) {
            return PlaceMatch.none();
        }
        EvidenceSpan span = spanOf(text, rawPhrase);
        Map<String, Object> evidence = new LinkedHashMap<>();
        evidence.put("text", rawPhrase);
        evidence.put("ambiguous", false);
        evidence.put("candidates", List.of());
        if (span != null) {
            evidence.put("span", List.of(span.start(), span.end()));
        }
        return new PlaceMatch(null, null, List.of(), C_PLACE_MISS, evidence, PlaceMatch.MatchKind.MISS);
    }

    /** 线上平台白名单（长词在前） */
    private static final String ONLINE_PLATFORMS =
            "超星学习通|中国大学MOOC|学习通|雨课堂|腾讯会议|企业微信|教务系统|教务网|智慧树|钉钉|飞书|微信群|QQ群|Zoom|Canvas";

    /** 介词引导：「在/去/到/从/于/通过」+ 楼宇房间号 / 教学楼编号 / 线上平台 / 校园场馆 */
    private static final List<java.util.regex.Pattern> PREP_PLACE_PATTERNS = List.of(
            // 1) 楼宇 + 房间号（如：科教南楼206教室、信息楼114、综合楼B302机房）
            java.util.regex.Pattern.compile(
                    "(?:去|到|在|从|于)([\\u4e00-\\u9fa5]{1,10}(?:教学楼|实验楼|办公楼|科研楼|综合楼|楼|馆|斋|苑|园|大厦|中心)"
                            + "[A-Za-z]?[-—]?\\d{2,4}(?:室|教室|会议室|实验室|机房|报告厅)?)"),
            // 2) 教学楼简称编号（如：教三-201、教3-105教室、第一教学楼302）
            java.util.regex.Pattern.compile(
                    "(?:去|到|在|从|于)((?:第?[一二三四五六七八九十1-9]教学楼|教[一二三四五六七八九十1-9])"
                            + "[-—]?[A-Za-z]?\\d{2,4}(?:室|教室|会议室|实验室|机房)?)"),
            // 3) 线上教学/会议平台（如：在学习通、在腾讯会议）
            java.util.regex.Pattern.compile(
                    "(?:在|去|到|上|于|通过)(" + ONLINE_PLATFORMS + ")"),
            // 4) 常见校园场馆/地点（如：去图书馆、去菜鸟驿站、在学生活动中心、去校医院）
            java.util.regex.Pattern.compile(
                    "(?:去|到|在|从|于)([\\u4e00-\\u9fa5A-Za-z0-9]{1,10}"
                            + "(?:菜鸟驿站|驿站|快递柜|丰巢|图书馆|实验室|会议室|教研室|办公室|活动中心|服务中心"
                            + "|体育馆|游泳馆|操场|田径场|校医院|医务室|食堂|超市|礼堂|报告厅"
                            + "|楼|馆|中心|门|室|厅|站|苑|园))")
    );

    /** 无介词引导的高精度独立地点（教学楼编号、楼宇+房间号、线上平台、标志性校园设施） */
    private static final List<java.util.regex.Pattern> STANDALONE_PLACE_PATTERNS = List.of(
            java.util.regex.Pattern.compile(
                    "((?:第?[一二三四五六七八九十1-9]教学楼|教[一二三四五六七八九十1-9])"
                            + "[-—]?[A-Za-z]?\\d{2,4}(?:室|教室|会议室|实验室|机房)?)"),
            java.util.regex.Pattern.compile(
                    "([\\u4e00-\\u9fa5]{2,8}(?:教学楼|实验楼|科研楼|综合楼|楼)[A-Za-z]?[-—]?\\d{2,4}"
                            + "(?:室|教室|会议室|实验室|机房|报告厅)?)"),
            java.util.regex.Pattern.compile("(" + ONLINE_PLATFORMS + ")"),
            java.util.regex.Pattern.compile("(菜鸟驿站|校医院|大学生活动中心|学生活动中心)")
    );

    /**
     * 词典没命中时，把常见校园实体地点与线上平台按句式抠出来：
     * 优先匹配介词引导短语，再匹配高精度独立地点；抠不出返回 null（宁可不填，也不瞎猜）。
     */
    static String extractRawPhrase(String text) {
        if (text == null || text.isBlank()) {
            return null;
        }
        for (java.util.regex.Pattern pattern : PREP_PLACE_PATTERNS) {
            java.util.regex.Matcher m = pattern.matcher(text);
            if (m.find()) {
                return cleanCapturedPlace(m.group(1));
            }
        }
        for (java.util.regex.Pattern pattern : STANDALONE_PLACE_PATTERNS) {
            java.util.regex.Matcher m = pattern.matcher(text);
            if (m.find()) {
                return cleanCapturedPlace(m.group(1));
            }
        }
        return null;
    }

    /** 剥离可能粘在前面的时间/动作尾字（如「今天在」「下午去」已由介词切开，再防「明天图书馆」之类无介词粘连） */
    private static String cleanCapturedPlace(String raw) {
        if (raw == null) {
            return null;
        }
        String cleaned = raw.trim()
                .replaceFirst("^(?:今天|明天|后天|今晚|明晚|明早|上午|中午|下午|晚上)", "");
        return cleaned.length() >= 2 ? cleaned : null;
    }

    static EvidenceSpan spanOf(String text, String phrase) {
        if (phrase == null || phrase.isBlank()) {
            return null;
        }
        int index = text.indexOf(phrase);
        if (index < 0) {
            return null;
        }
        try {
            int start = text.codePointCount(0, index);
            return EvidenceSpan.of(text, start, start + RuleExtractor.codePointLength(phrase));
        } catch (EvidenceOutOfRangeException e) {
            return null;
        }
    }

    private static int codepointLength(String value) {
        return value.codePointCount(0, value.length());
    }

    private record Hit(Poi poi, int index, String term) {
    }

    /** 供测试与排查：当前用户的词典规模 */
    public int dictionarySize(UUID userId) {
        return poiRepository.findByUserIdAndEnabledTrueOrderByNameAsc(userId).size();
    }

    /** 同义词归一化：去空白，用于比较别名与原文片段（保留给后续扩展） */
    static String normalize(String raw) {
        return raw == null ? "" : raw.strip().replaceAll("\\s+", "");
    }
}
