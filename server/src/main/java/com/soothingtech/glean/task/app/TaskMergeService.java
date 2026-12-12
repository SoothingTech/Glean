package com.soothingtech.glean.task.app;

import com.soothingtech.glean.account.domain.AutoScheduleMode;
import com.soothingtech.glean.common.Times;
import com.soothingtech.glean.task.domain.Task;
import com.soothingtech.glean.task.domain.TaskMergedSource;
import com.soothingtech.glean.task.domain.TaskMergedSourceRepository;
import com.soothingtech.glean.task.domain.TaskRepository;
import com.soothingtech.glean.task.domain.TaskRevision;
import com.soothingtech.glean.task.domain.TaskRevisionRepository;
import com.soothingtech.glean.task.domain.TaskStatus;
import com.soothingtech.glean.task.domain.TaskType;
import com.soothingtech.glean.task.extract.Draft;
import com.soothingtech.glean.task.extract.TimePrecision;
import com.soothingtech.glean.task.triage.TriagePolicy;
import com.soothingtech.glean.task.triage.TriageReasons;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.data.domain.PageRequest;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Pattern;

/**
 * 多渠道重复消息去重合并（P6）：
 * 在新建任务前检查同用户近 48 小时内的未终态任务，经中文文本降噪提取核心事件后比对；
 * 命中同一事件时直接挂载到主任务、补齐缺失/更精确的时间与地点，并重算分流状态与拦截原因。
 */
@Service
public class TaskMergeService {

    private static final Logger log = LoggerFactory.getLogger(TaskMergeService.class);
    private static final int LOOKBACK_HOURS = 48;
    private static final int CANDIDATE_SCAN_LIMIT = 100;
    private static final int PLACE_TEXT_MAX = 120;
    private static final double OVERLAP_THRESHOLD = 0.65;
    private static final double JACCARD_THRESHOLD = 0.50;

    private static final List<TaskStatus> ACTIVE_STATUSES = List.of(
            TaskStatus.CANDIDATE,
            TaskStatus.PENDING_CONFIRM,
            TaskStatus.CONFIRMED,
            TaskStatus.SCHEDULED);

    // ==================== 中文降噪正则（相似度计算前剥离前缀/时间/地点/客套词） ====================

    /** 发件人或通知头前缀，如「班长提醒：」「任胜兵：」「[群聊] 助教:」（排除 20:00 这类时刻冒号） */
    private static final Pattern SENDER_PREFIX = Pattern.compile(
            "^(?:\\[[^\\]]{1,12}\\]\\s*)?[^：:\\s]{1,15}(?<!\\d)[：:](?!\\d)\\s*");

    /** @提及，如「@全体成员」「@所有人」 */
    private static final Pattern AT_MENTION = Pattern.compile(
            "@(?:全体成员|所有人|[\\u4e00-\\u9fa5A-Za-z0-9_-]{1,16})\\s*");

    /** 常见日期 + 时段 + 时刻 + 截止后缀组合（如「明晚20:00前」「明天下午3点半之前」「下周五前」） */
    private static final Pattern TIME_PHRASE = Pattern.compile(
            "(?:(?:下下|下|本|这)?(?:周|星期|礼拜)[一二三四五六日天1-7](?:内)?"
                    + "|\\d{4}[-/年]\\d{1,2}[-/月]\\d{1,2}[日号]?"
                    + "|\\d{1,2}月\\d{1,2}[日号]"
                    + "|(?:下个?|本|这个?)?月底"
                    + "|(?:下下|下|本|这)?周末"
                    + "|(?:本周|这周|下周)内?"
                    + "|大后天|后天|明天|明日|今天|今日|今晚|明早|明晚|今早)"
                    + "\\s*(?:凌晨|早上|早晨|上午|中午|下午|傍晚|晚上|夜里)?"
                    + "\\s*(?:\\d{1,2}[:：]\\d{2}|(?:\\d{1,2}|[零一二三四五六七八九十两]{1,3})\\s*[点时](?:半|\\d{1,2}分)?)?"
                    + "\\s*(?:之前|以前|截止到?|截至|最迟|最晚|前)?");

    /** 独立时刻短语（如「下午14:00前」「20:00前」「三点前」） */
    private static final Pattern CLOCK_PHRASE = Pattern.compile(
            "(?:凌晨|早上|早晨|上午|中午|下午|傍晚|晚上|夜里)?"
                    + "\\s*(?:\\d{1,2}[:：]\\d{2}|(?:\\d{1,2}|[零一二三四五六七八九十两]{1,3})\\s*[点时](?:半|\\d{1,2}分)?)"
                    + "\\s*(?:之前|以前|截止到?|截至|最迟|最晚|前)?");

    /** 介词引导的线上平台或校园实体地点（如「在学习通」「去科教南楼206教室」「在信息楼114」） */
    private static final Pattern PLACE_PHRASE = Pattern.compile(
            "(?:在|去|到|从|于|通过)"
                    + "(?:超星学习通|中国大学MOOC|学习通|雨课堂|腾讯会议|企业微信|教务系统|教务网|智慧树|钉钉|飞书|微信群|QQ群|Zoom|Canvas"
                    + "|(?:第?[一二三四五六七八九十1-9]教学楼|教[一二三四五六七八九十1-9])[-—]?[A-Za-z]?\\d{2,4}(?:室|教室|会议室|实验室|机房)?"
                    + "|[\\u4e00-\\u9fa5]{1,10}(?:教学楼|实验楼|办公楼|科研楼|综合楼|楼|馆|斋|苑|园|大厦|中心)[A-Za-z]?[-—]?\\d{2,4}(?:室|教室|会议室|实验室|机房|报告厅)?"
                    + "|[\\u4e00-\\u9fa5A-Za-z0-9]{1,10}(?:菜鸟驿站|驿站|快递柜|丰巢|图书馆|实验室|会议室|教研室|办公室|活动中心|服务中心|体育馆|游泳馆|校医院|医务室|食堂|礼堂|报告厅))"
                    + "(?:上|里|内|中)?");

    /** 高频客套词、提醒词与语气助词 */
    private static final Pattern FILLER_WORDS = Pattern.compile(
            "(?:请各位同学|各位同学|全体同学|同学们|请大家|大家好|大家记得|大家务必|大家"
                    + "|温馨提示|重要通知|紧急通知|通知一下|提醒一下|麻烦大家|麻烦"
                    + "|别忘了|别忘|记得|务必|需要|请于|请在|请"
                    + "|尽快|及时|按时|抓紧时间|抓紧|顺便|提醒|通知|一下|把)");

    /** 同义动作前缀归一表 */
    private static final List<ActionRule> ACTION_RULES = List.of(
            new ActionRule("SUBMIT", "交", Pattern.compile("^(提交|上交|递交|报送|补交|交)")),
            new ActionRule("PICKUP", "取", Pattern.compile("^(领取|代取|取件|拿取|取|拿|领)")),
            new ActionRule("PAY", "缴", Pattern.compile("^(缴纳|交纳|支付|充值|续费|补缴|缴|付)")),
            new ActionRule("RETURN", "还", Pattern.compile("^(归还|交还|退还|还)")),
            new ActionRule("MEET", "开", Pattern.compile("^(参加|出席|召开|举行|开)"))
    );

    private final TaskRepository taskRepository;
    private final TaskMergedSourceRepository mergedSourceRepository;
    private final TaskRevisionRepository revisionRepository;
    private final TriagePolicy triagePolicy;

    public TaskMergeService(TaskRepository taskRepository,
                            TaskMergedSourceRepository mergedSourceRepository,
                            TaskRevisionRepository revisionRepository,
                            TriagePolicy triagePolicy) {
        this.taskRepository = taskRepository;
        this.mergedSourceRepository = mergedSourceRepository;
        this.revisionRepository = revisionRepository;
        this.triagePolicy = triagePolicy;
    }

    public boolean alreadyMerged(UUID messageId) {
        return messageId != null && mergedSourceRepository.existsByMessageId(messageId);
    }

    /**
     * 尝试把新消息合并挂载到同用户已有的相似任务上。
     */
    public Optional<Task> tryMerge(UUID userId,
                                   UUID messageId,
                                   TaskType type,
                                   String title,
                                   Draft draft,
                                   double incomingConfidence,
                                   AutoScheduleMode mode) {
        if (userId == null || messageId == null || type == null || isFallbackTitle(title)) {
            return Optional.empty();
        }
        OffsetDateTime cutoff = OffsetDateTime.now().minusHours(LOOKBACK_HOURS);
        List<Task> candidates = taskRepository.findByUserIdAndStatusInOrderByCreatedAtDesc(
                userId, ACTIVE_STATUSES, PageRequest.of(0, CANDIDATE_SCAN_LIMIT));

        Task best = null;
        double bestScore = 0.0;
        for (Task existing : candidates) {
            if (existing.getCreatedAt() != null && existing.getCreatedAt().isBefore(cutoff)) {
                continue;
            }
            if (isFallbackTitle(existing.getTitle())) {
                continue;
            }
            if (!timesCompatible(existing, draft)) {
                continue;
            }
            if (!placesCompatible(existing, draft)) {
                continue;
            }
            double score = titleSimilarity(existing.getTitle(), title);
            if (!typesCompatible(existing.getType(), type, score)) {
                continue;
            }
            if (score > bestScore && isTitleMatch(existing.getTitle(), title, score)) {
                bestScore = score;
                best = existing;
            }
        }

        if (best == null) {
            return Optional.empty();
        }

        try {
            mergedSourceRepository.saveAndFlush(new TaskMergedSource(best.getId(), messageId));
        } catch (DataIntegrityViolationException e) {
            log.debug("合并来源唯一索引拦下重复消息 messageId={}", messageId);
            throw new DuplicateTaskException(String.valueOf(messageId), e);
        }

        if (enrichAndRefreshTriage(best, draft, incomingConfidence, mode)) {
            taskRepository.saveAndFlush(best);
        }
        log.info("多渠道重复消息已挂载至已有任务 taskId={} messageId={} score={}",
                best.getId(), messageId, String.format(Locale.ROOT, "%.2f", bestScore));
        return Optional.of(best);
    }

    /**
     * 中文标题降噪：剥离发件人前缀、@提及、时间短语、地点短语与客套提醒词，提取核心事件短语。
     * 若剥离地点后仅剩 ≤2 字的泛化词（如「上课」「开会」），保留地点以免合并不同地点的课/会。
     */
    static String extractCoreEvent(String raw) {
        if (raw == null || raw.isBlank()) {
            return "";
        }
        String s = raw.trim();
        s = SENDER_PREFIX.matcher(s).replaceFirst("");
        s = AT_MENTION.matcher(s).replaceAll("");
        s = TIME_PHRASE.matcher(s).replaceAll("");
        s = CLOCK_PHRASE.matcher(s).replaceAll("");

        String withoutPlace = PLACE_PHRASE.matcher(s).replaceAll("");
        String cleanedWithoutPlace = stripPunctuation(FILLER_WORDS.matcher(withoutPlace).replaceAll(""));
        if (codePointLength(cleanedWithoutPlace) >= 3) {
            return cleanedWithoutPlace;
        }
        String cleanedWithPlace = stripPunctuation(FILLER_WORDS.matcher(s).replaceAll(""));
        return cleanedWithPlace.isEmpty() ? stripPunctuation(raw) : cleanedWithPlace;
    }

    /**
     * 时间兼容规则：
     * 双方均有时间时，要求同日或时间区间重叠；
     * 任一方时间缺失时不阻断合并（支持后发消息补全前发消息缺失的时间）。
     */
    static boolean timesCompatible(Task existing, Draft incoming) {
        boolean existingHasTime = hasAnyTime(existing);
        boolean incomingHasTime = hasAnyTime(incoming);
        if (!existingHasTime || !incomingHasTime) {
            return true;
        }
        LocalDate d1 = anchorDate(existing.getWindowStart(), existing.getWindowEnd(), existing.getDeadline());
        LocalDate d2 = anchorDate(incoming.windowStart(), incoming.windowEnd(), incoming.deadline());
        if (d1 != null && d1.equals(d2)) {
            return true;
        }
        OffsetDateTime[] i1 = intervalOf(existing.getWindowStart(), existing.getWindowEnd(), existing.getDeadline());
        OffsetDateTime[] i2 = intervalOf(incoming.windowStart(), incoming.windowEnd(), incoming.deadline());
        return i1 != null && i2 != null && i1[0].isBefore(i2[1]) && i2[0].isBefore(i1[1]);
    }

    /** 地点兼容规则：任一方缺失不阻断；双方均有明确地点时要求相互包含或一致 */
    static boolean placesCompatible(Task existing, Draft incoming) {
        String p1 = normalizePlaceForCompare(existing.getPlaceText());
        String p2 = incoming == null ? "" : normalizePlaceForCompare(
                incoming.placeName() != null ? incoming.placeName()
                        : (incoming.placeMatch() == null ? null : incoming.placeMatch().rawText()));
        if (p1.isEmpty() || p2.isEmpty()) {
            return true;
        }
        return p1.contains(p2) || p2.contains(p1);
    }

    private static boolean typesCompatible(TaskType existingType, TaskType incomingType, double titleScore) {
        if (existingType == incomingType) {
            return true;
        }
        // APPOINTMENT（「约定」）是规则初筛的通用兜底分类，当核心事件高度吻合时允许与细分类型合并
        if (existingType == TaskType.APPOINTMENT || incomingType == TaskType.APPOINTMENT) {
            return titleScore >= 0.80;
        }
        return false;
    }

    /**
     * 标题相似度：先做中文降噪与同义动作归一，再结合：
     * 1) 核心事件相等 / 同动作核心宾语后缀包含（如「交实验报告」与「提交操作系统实验报告」）；
     * 2) 字符 bigram Jaccard 与较短串 Overlap Coefficient；
     * 3) 最长公共连续子串（LCS ≥ 4 字且无修饰冲突）。
     */
    static double titleSimilarity(String aRaw, String bRaw) {
        String coreA = extractCoreEvent(aRaw);
        String coreB = extractCoreEvent(bRaw);
        if (coreA.isEmpty() || coreB.isEmpty()) {
            return 0.0;
        }
        if (coreA.equals(coreB)) {
            return 1.0;
        }

        ParsedEvent evA = parseActionAndObject(coreA);
        ParsedEvent evB = parseActionAndObject(coreB);
        if (evA.canonical().equals(evB.canonical()) && codePointLength(evA.canonical()) >= 2) {
            return 1.0;
        }

        // 同动作（或一方无显式动作前缀）+ 较短核心宾语被较长宾语完整包含（如「实验报告」⊂「操作系统实验报告」）
        boolean actionCompatible = (evA.actionGroup() != null && evA.actionGroup().equals(evB.actionGroup()))
                || evA.actionGroup() == null
                || evB.actionGroup() == null;
        if (actionCompatible && !evA.object().isEmpty() && !evB.object().isEmpty()) {
            String shortObj = codePointLength(evA.object()) <= codePointLength(evB.object())
                    ? evA.object() : evB.object();
            String longObj = shortObj.equals(evA.object()) ? evB.object() : evA.object();
            int shortLen = codePointLength(shortObj);
            if ((shortLen >= 2 && longObj.endsWith(shortObj))
                    || (shortLen >= 3 && longObj.contains(shortObj))) {
                return 0.90;
            }
        }

        double gramScore = bigramScore(evA.canonical(), evB.canonical());
        int lcs = longestCommonSubstringCodePoints(evA.canonical(), evB.canonical());
        if (lcs >= 4 && gramScore >= 0.55) {
            return Math.max(gramScore, 0.80);
        }
        return gramScore;
    }

    static boolean isTitleMatch(String aRaw, String bRaw, double score) {
        if (score >= OVERLAP_THRESHOLD) {
            return true;
        }
        String coreA = parseActionAndObject(extractCoreEvent(aRaw)).canonical();
        String coreB = parseActionAndObject(extractCoreEvent(bRaw)).canonical();
        if (coreA.isEmpty() || coreB.isEmpty()) {
            return false;
        }
        Set<String> setA = bigrams(coreA);
        Set<String> setB = bigrams(coreB);
        if (setA.isEmpty() || setB.isEmpty()) {
            return false;
        }
        int intersection = 0;
        for (String gram : setA) {
            if (setB.contains(gram)) {
                intersection++;
            }
        }
        int union = setA.size() + setB.size() - intersection;
        double jaccard = union == 0 ? 0.0 : (double) intersection / union;
        return jaccard >= JACCARD_THRESHOLD;
    }

    /**
     * 补齐主任务缺失/粗粒度字段（绝不覆盖用户手动编辑过的非空字段），
     * 并在要素补全后重算分流状态（如 CANDIDATE → PENDING_CONFIRM）及刷新 triageReasons。
     */
    private boolean enrichAndRefreshTriage(Task target,
                                           Draft incoming,
                                           double incomingConfidence,
                                           AutoScheduleMode mode) {
        if (incoming == null) {
            return false;
        }
        boolean userEdited = revisionRepository.existsByTaskIdAndAction(
                target.getId(), TaskRevision.ACTION_UPDATED);
        boolean changed = false;

        // 1. 时间补全或精度升级（如「明天」DAY 粗粒度 → 「明晚20:00前」MINUTE 精确截止时间）
        boolean targetHasTime = hasAnyTime(target);
        boolean incomingHasTime = hasAnyTime(incoming);
        int targetRank = targetHasTime ? precisionRank(target.getTimePrecision()) : 0;
        int incomingRank = incomingHasTime ? precisionRank(incoming.timePrecision().code()) : 0;
        boolean upgradeCoarseTime = !userEdited
                && incomingHasTime
                && (incomingRank > targetRank
                        || (incomingRank == targetRank
                                && target.getDeadline() == null
                                && incoming.deadline() != null));
        if ((!targetHasTime && incomingHasTime) || upgradeCoarseTime) {
            target.setWindowStart(incoming.windowStart());
            target.setWindowEnd(incoming.windowEnd());
            target.setDeadline(incoming.deadline());
            if (incoming.timePrecision() != null && !incoming.timePrecision().isUnknown()) {
                target.setTimePrecision(incoming.timePrecision().code());
            }
            changed = true;
        }

        // 2. 地点补全（主任务无 POI 且无地点文本时写入）
        boolean targetHasPlace = target.getPlaceId() != null
                || (target.getPlaceText() != null && !target.getPlaceText().isBlank());
        if (!targetHasPlace) {
            if (incoming.placeId() != null) {
                target.setPlaceId(incoming.placeId());
                changed = true;
            } else if (incoming.placeMatch() != null && incoming.placeMatch().rawText() != null) {
                String rawPlace = incoming.placeMatch().rawText();
                target.setPlaceText(rawPlace.length() <= PLACE_TEXT_MAX
                        ? rawPlace
                        : rawPlace.substring(0, PLACE_TEXT_MAX));
                changed = true;
            }
        }

        // 3. 置信度提升与分流状态/拦截原因刷新
        double currentConf = target.getConfidence() == null ? 0.0 : target.getConfidence().doubleValue();
        double mergedConf = Math.max(currentConf, Double.isNaN(incomingConfidence) ? 0.0 : incomingConfidence);
        if (mergedConf > currentConf + 0.005) {
            target.setConfidence(BigDecimal.valueOf(mergedConf).setScale(2, RoundingMode.HALF_UP));
            changed = true;
        }

        if (target.getStatus() == TaskStatus.CANDIDATE || target.getStatus() == TaskStatus.PENDING_CONFIRM) {
            boolean nowHasTime = hasAnyTime(target);
            String prec = target.getTimePrecision();
            boolean preciseTime = nowHasTime && !"RANGE".equalsIgnoreCase(prec);
            boolean timeDefaulted = nowHasTime && "DAY".equalsIgnoreCase(prec) && target.getDeadline() != null;
            boolean titleRecognized = !isFallbackTitle(target.getTitle()) && target.getDegradedReason() == null;

            TriagePolicy.Decision refreshed = triagePolicy.decide(
                    mergedConf,
                    nowHasTime,
                    preciseTime,
                    timeDefaulted,
                    titleRecognized,
                    false,
                    false,
                    mode);

            // 原本因缺时间/低置信落在「候选」的任务，补全要素后自动升级为「待确认」
            if (target.getStatus() == TaskStatus.CANDIDATE
                    && (refreshed.status() == TaskStatus.PENDING_CONFIRM
                            || refreshed.status() == TaskStatus.CONFIRMED)) {
                target.changeStatus(TaskStatus.PENDING_CONFIRM);
                changed = true;
            }

            // 刷新拦截原因（移除已解决的 TIME_MISSING / TIME_VAGUE 等）
            List<String> nextReasons = new ArrayList<>(refreshed.reasons());
            if (nextReasons.isEmpty() && target.getStatus() == TaskStatus.PENDING_CONFIRM) {
                nextReasons.add(TriageReasons.MERGED_ENRICHED);
            }
            Map<String, Object> nextEvidence = target.getEvidence() == null
                    ? new LinkedHashMap<>()
                    : new LinkedHashMap<>(target.getEvidence());
            if (!nextReasons.equals(nextEvidence.get("triageReasons"))) {
                nextEvidence.put("triageReasons", nextReasons);
                if (nowHasTime && prec != null) {
                    nextEvidence.put("timePrecision", prec);
                }
                target.setEvidence(nextEvidence);
                changed = true;
            }
        }
        return changed;
    }

    private static int precisionRank(String precisionCode) {
        if (precisionCode == null) {
            return 0;
        }
        return switch (precisionCode.toUpperCase(Locale.ROOT)) {
            case "MINUTE" -> 4;
            case "HOUR" -> 3;
            case "DAY" -> 2;
            case "RANGE" -> 1;
            default -> 0;
        };
    }

    private static boolean hasAnyTime(Task task) {
        return task.getWindowStart() != null || task.getWindowEnd() != null || task.getDeadline() != null;
    }

    private static boolean hasAnyTime(Draft draft) {
        return draft != null
                && draft.timePrecision() != null
                && !draft.timePrecision().isUnknown()
                && (draft.windowStart() != null || draft.windowEnd() != null || draft.deadline() != null);
    }

    private static ParsedEvent parseActionAndObject(String core) {
        for (ActionRule rule : ACTION_RULES) {
            java.util.regex.Matcher m = rule.pattern().matcher(core);
            if (m.find()) {
                String obj = core.substring(m.end());
                if (!obj.isEmpty()) {
                    return new ParsedEvent(rule.group(), obj, rule.canonicalVerb() + obj);
                }
            }
        }
        return new ParsedEvent(null, core, core);
    }

    private static double bigramScore(String a, String b) {
        Set<String> setA = bigrams(a);
        Set<String> setB = bigrams(b);
        if (setA.isEmpty() || setB.isEmpty()) {
            return 0.0;
        }
        int intersection = 0;
        for (String gram : setA) {
            if (setB.contains(gram)) {
                intersection++;
            }
        }
        int union = setA.size() + setB.size() - intersection;
        double jaccard = union == 0 ? 0.0 : (double) intersection / union;
        int minSize = Math.min(setA.size(), setB.size());
        double overlap = minSize < 2 ? 0.0 : (double) intersection / minSize;
        return Math.max(jaccard, overlap);
    }

    private static int longestCommonSubstringCodePoints(String a, String b) {
        int[] cpA = a.codePoints().toArray();
        int[] cpB = b.codePoints().toArray();
        int max = 0;
        int[] prev = new int[cpB.length + 1];
        for (int i = 1; i <= cpA.length; i++) {
            int[] curr = new int[cpB.length + 1];
            for (int j = 1; j <= cpB.length; j++) {
                if (cpA[i - 1] == cpB[j - 1]) {
                    curr[j] = prev[j - 1] + 1;
                    if (curr[j] > max) {
                        max = curr[j];
                    }
                }
            }
            prev = curr;
        }
        return max;
    }

    private static boolean isFallbackTitle(String title) {
        return title == null || title.isBlank() || TaskSkeletonService.FALLBACK_TITLE.equals(title.trim());
    }

    private static String stripPunctuation(String raw) {
        if (raw == null) {
            return "";
        }
        return raw.toLowerCase(Locale.ROOT)
                .replaceAll("[\\p{Punct}\\p{IsPunctuation}\\s]+", "");
    }

    private static String normalizePlaceForCompare(String raw) {
        if (raw == null) {
            return "";
        }
        return stripPunctuation(raw).replaceAll("(教室|室)$", "");
    }

    private static int codePointLength(String s) {
        return s == null ? 0 : s.codePointCount(0, s.length());
    }

    private static Set<String> bigrams(String s) {
        Set<String> grams = new HashSet<>();
        int[] cps = s.codePoints().toArray();
        for (int i = 0; i < cps.length - 1; i++) {
            grams.add(new String(cps, i, 2));
        }
        return grams;
    }

    private static LocalDate anchorDate(OffsetDateTime start, OffsetDateTime end, OffsetDateTime deadline) {
        OffsetDateTime ref = start != null ? start : (deadline != null ? deadline : end);
        return ref == null ? null : Times.of(ref).toLocalDate();
    }

    private static OffsetDateTime[] intervalOf(OffsetDateTime start, OffsetDateTime end, OffsetDateTime deadline) {
        if (start != null && end != null && end.isAfter(start)) {
            return new OffsetDateTime[]{start, end};
        }
        if (start != null) {
            return new OffsetDateTime[]{start, start.plusMinutes(30)};
        }
        if (deadline != null) {
            return new OffsetDateTime[]{deadline.minusMinutes(30), deadline};
        }
        return null;
    }

    private record ActionRule(String group, String canonicalVerb, Pattern pattern) {
    }

    private record ParsedEvent(String actionGroup, String object, String canonical) {
    }
}
