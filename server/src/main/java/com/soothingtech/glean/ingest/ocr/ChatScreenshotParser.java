package com.soothingtech.glean.ingest.ocr;

import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 聊天截图结构化解析器：
 * 从 OCR 坐标行中识别对话内容、发言者、会话类型（群聊/私聊）以及群聊名称/私聊对象名称，
 * 并校验识别结果是否完整。
 */
@Component
public class ChatScreenshotParser {

    public static final String CHAT_GROUP = "GROUP";
    public static final String CHAT_PRIVATE = "PRIVATE";
    public static final String CHAT_UNKNOWN = "UNKNOWN";

    private static final Pattern CJK_SPACE = Pattern.compile(
            "(?<=[\\u4E00-\\u9FFF\\u3000-\\u303F\\uFF00-\\uFFEF])\\s+(?=[\\u4E00-\\u9FFF\\u3000-\\u303F\\uFF00-\\uFFEF])"
                    + "|(?<=[\\u4E00-\\u9FFF])\\s+(?=\\d)"
                    + "|(?<=\\d)\\s+(?=[\\u4E00-\\u9FFF])");
    private static final Pattern TIME_COLON_SPACE = Pattern.compile("(\\d)\\s*[：:]\\s*(\\d)");
    private static final Pattern DIGIT_HYPHEN_YI = Pattern.compile("(?<=\\d)\\s*一\\s*(?=\\d)");
    private static final Pattern GROUP_COUNT_HEADER = Pattern.compile("^(.*?)[\\(（](\\d{1,6})[\\)）]$");
    private static final Pattern STATUS_BAR = Pattern.compile(
            "^(\\d{1,2}:\\d{2}|5G|4G|3G|LTE|Wi-Fi|WLAN|HD|VoLTE|\\d{1,3}%|中国移动|中国联通|中国电信|\\d+(\\.\\d+)?[KMG]B/s)$",
            Pattern.CASE_INSENSITIVE);
    private static final Pattern TIMESTAMP_DIVIDER = Pattern.compile(
            "^((今天|昨天|前天|星期[一二三四五六日天]|周[一二三四五六日天]|\\d{4}年\\d{1,2}月\\d{1,2}日|\\d{1,2}月\\d{1,2}[日号])\\s*)?(\\d{1,2}(:\\d{2})?|上午|下午|晚上)?$");
    private static final Pattern TIMESTAMP_LIKE_PREFIX = Pattern.compile(
            "^(今天|昨天|前天|星期[一二三四五六日天]|周[一二三四五六日天]|\\d{4}[年/-]\\d{1,2}|\\d{1,2}月\\d{1,2}[日号]|\\d{1,2}[:：]\\d{2}).*");
    private static final Pattern BOTTOM_INPUT_NOISE = Pattern.compile(
            "^(按住\\s*说话|发送|输入消息.*|说点什么.*|语音|表情|\\+)$");
    private static final Pattern INLINE_SPEAKER = Pattern.compile("^([^:：\\s]{1,16})\\s*[:：]\\s*(.+)$");
    private static final Set<String> NON_SPEAKER_KEYS = Set.of(
            "取件码", "提货码", "取货码", "时间", "地点", "地址", "截止", "日期", "费用", "金额", "电话", "手机", "提示", "备注", "通知", "温馨提示", "http", "https"
    );

    public ScreenshotOcrResult parse(int index, String filename, long sizeBytes, OcrDocument doc) {
        if (doc == null || doc.error() != null && doc.lines().isEmpty()) {
            String errHint = doc != null && doc.error() != null ? doc.error() : "未识别到图片内容";
            return incompleteEmpty(index, filename, sizeBytes, List.of(errHint));
        }

        List<OcrBoxedLine> sorted = doc.lines().stream()
                .map(l -> new OcrBoxedLine(cleanOcrLine(l.text()), l.x(), l.y(), l.width(), l.height()))
                .filter(l -> !l.text().isBlank())
                .sorted(Comparator.comparingInt(OcrBoxedLine::y).thenComparingInt(OcrBoxedLine::x))
                .toList();

        if (sorted.isEmpty()) {
            return incompleteEmpty(index, filename, sizeBytes, List.of("未从图片中识别到有效文字内容"));
        }

        int imgW = doc.imageWidth() > 0 ? doc.imageWidth() : 1080;
        int imgH = doc.imageHeight() > 0 ? doc.imageHeight() : 1920;

        // 过滤顶部系统状态栏和底部输入框噪声
        List<OcrBoxedLine> contentLines = new ArrayList<>();
        for (OcrBoxedLine line : sorted) {
            if (isStatusBarNoise(line, imgH) || isBottomBarNoise(line, imgH)) {
                continue;
            }
            contentLines.add(line);
        }
        if (contentLines.isEmpty()) {
            return incompleteEmpty(index, filename, sizeBytes, List.of("未识别到有效的聊天或文本内容"));
        }

        String rawText = String.join("\n", contentLines.stream().map(OcrBoxedLine::text).toList());

        // 1. 提取顶部标题栏（群聊名称 / 私聊对象名称）
        String chatType = CHAT_UNKNOWN;
        String conversationName = null;
        List<OcrBoxedLine> bodyLines = new ArrayList<>();

        HeaderDetection header = detectHeader(contentLines, imgW, imgH);
        if (header != null) {
            conversationName = header.conversationName;
            chatType = header.chatType;
        }
        for (OcrBoxedLine line : contentLines) {
            if (header != null && header.consumedLines.contains(line)) {
                continue;
            }
            if (line.y() < 0.06 * imgH && isPureUiChrome(line.text())) {
                continue;
            }
            bodyLines.add(line);
        }

        // 2. 过滤正文中居中的时间分隔条与 UI/二维码噪声
        double roughMedianH = chatMedianHeight(bodyLines);
        List<OcrBoxedLine> chatLines = bodyLines.stream()
                .filter(l -> !isTimestampLine(l, imgW, roughMedianH))
                .filter(l -> !isPureUiChrome(l.text()))
                .toList();

        if (chatLines.isEmpty()) {
            List<String> missing = new ArrayList<>();
            missing.add("对话内容");
            if (CHAT_UNKNOWN.equals(chatType)) missing.add("群聊/私聊类型");
            if (conversationName == null || conversationName.isBlank()) missing.add("群聊名称或私聊对象名称");
            missing.add("发言者");
            return new ScreenshotOcrResult(
                    index, filename, sizeBytes, true, false,
                    chatType, chatTypeLabel(chatType), conversationName, null, List.of(),
                    "", rawText, List.of(), missing, rawText);
        }

        // 3. 解析消息气泡与发言者
        double medianH = medianHeight(chatLines);
        List<ScreenshotOcrResult.ChatTurn> turns = extractTurns(chatLines, imgW, medianH);

        // 若群聊/私聊尚未由标题确定，通过正文中的发言者标记辅助判断
        boolean hasExplicitLeftSpeaker = turns.stream()
                .anyMatch(t -> "LEFT".equals(t.side()) && t.speaker() != null && !t.speaker().isBlank());
        if (CHAT_UNKNOWN.equals(chatType)) {
            if (hasExplicitLeftSpeaker) {
                chatType = CHAT_GROUP;
            } else if (conversationName != null && !conversationName.isBlank() && !turns.isEmpty()) {
                chatType = CHAT_PRIVATE;
            }
        }

        // 若判定为私聊且左侧气泡未单独印出昵称，则默认发言者为私聊对象名称
        if (CHAT_PRIVATE.equals(chatType) && conversationName != null && !conversationName.isBlank()) {
            String contactName = conversationName;
            turns = turns.stream()
                    .map(t -> ("LEFT".equals(t.side()) && (t.speaker() == null || t.speaker().isBlank()))
                            ? new ScreenshotOcrResult.ChatTurn(contactName, t.content(), t.side())
                            : t)
                    .toList();
        }

        Set<String> speakerSet = new LinkedHashSet<>();
        for (ScreenshotOcrResult.ChatTurn turn : turns) {
            if (turn.speaker() != null && !turn.speaker().isBlank()) {
                speakerSet.add(turn.speaker());
            }
        }
        List<String> speakers = List.copyOf(speakerSet);
        String primarySpeaker = speakers.stream()
                .filter(s -> !"我".equals(s))
                .findFirst()
                .orElse(speakers.isEmpty() ? null : speakers.get(0));

        String dialogueContent = formatDialogueContent(turns);
        if (dialogueContent.isBlank()) {
            dialogueContent = String.join("\n", chatLines.stream().map(OcrBoxedLine::text).toList());
        }

        // 4. 完整性判定
        List<String> missingFields = new ArrayList<>();
        if (dialogueContent.isBlank() || dialogueContent.length() < 2) {
            missingFields.add("对话内容");
        }
        if (CHAT_UNKNOWN.equals(chatType)) {
            missingFields.add("群聊/私聊类型");
        }
        if (conversationName == null || conversationName.isBlank()) {
            missingFields.add("群聊名称或私聊对象名称");
        }
        if (primarySpeaker == null || primarySpeaker.isBlank()) {
            missingFields.add("发言者");
        }
        boolean complete = missingFields.isEmpty();

        StringBuilder summary = new StringBuilder();
        if (!CHAT_UNKNOWN.equals(chatType)) {
            summary.append('[').append(chatTypeLabel(chatType));
            if (conversationName != null && !conversationName.isBlank()) {
                summary.append(':').append(conversationName);
            }
            summary.append("] ");
        }
        summary.append(dialogueContent);

        return new ScreenshotOcrResult(
                index,
                filename,
                sizeBytes,
                true,
                complete,
                chatType,
                chatTypeLabel(chatType),
                conversationName,
                primarySpeaker,
                speakers,
                dialogueContent,
                rawText,
                turns,
                missingFields,
                summary.toString().trim());
    }

    private HeaderDetection detectHeader(List<OcrBoxedLine> lines, int imgW, int imgH) {
        List<OcrBoxedLine> candidates = lines.stream()
                .filter(l -> l.y() >= 0.03 * imgH && l.y() <= 0.125 * imgH)
                .filter(l -> !isPureUiChrome(l.text()))
                .filter(l -> !STATUS_BAR.matcher(l.text()).matches())
                .toList();
        if (candidates.isEmpty()) {
            return null;
        }

        // 若存在桌面端左侧会话栏（x < 22% 宽度），优先取右侧聊天主区域的顶部标题
        List<OcrBoxedLine> rightPane = candidates.stream()
                .filter(l -> l.x() >= 0.18 * imgW)
                .toList();
        List<OcrBoxedLine> pool = rightPane.isEmpty() ? candidates : rightPane;

        OcrBoxedLine best = null;
        String bestName = null;
        String bestType = CHAT_UNKNOWN;

        for (OcrBoxedLine line : pool) {
            String cleaned = stripHeaderIcons(line.text());
            if (cleaned.isBlank() || cleaned.length() > 32) {
                continue;
            }
            if (TIMESTAMP_DIVIDER.matcher(cleaned).matches()) {
                continue;
            }
            Matcher groupMatcher = GROUP_COUNT_HEADER.matcher(cleaned);
            if (groupMatcher.matches()) {
                best = line;
                bestName = groupMatcher.group(1).trim();
                bestType = CHAT_GROUP;
                break;
            }
            if (cleaned.contains("群") && cleaned.length() <= 24) {
                best = line;
                bestName = cleaned;
                bestType = CHAT_GROUP;
                break;
            }
            // 普通昵称/联系人名称（排除明显带句号/逗号的聊天句子）
            if (best == null && !cleaned.matches(".*[，。！？!?].*") && cleaned.length() <= 22) {
                best = line;
                bestName = cleaned;
                bestType = CHAT_UNKNOWN;
            }
        }

        if (best == null || bestName == null || bestName.isBlank()) {
            return null;
        }
        return new HeaderDetection(bestName, bestType, Set.of(best));
    }

    private List<ScreenshotOcrResult.ChatTurn> extractTurns(List<OcrBoxedLine> lines, int imgW, double medianH) {
        List<ScreenshotOcrResult.ChatTurn> turns = new ArrayList<>();
        String pendingSpeaker = null;
        int pendingSpeakerBottomY = -1;

        String currentSpeaker = null;
        String currentSide = "LEFT";
        StringBuilder currentContent = new StringBuilder();
        int lastBottomY = -1;

        for (int i = 0; i < lines.size(); i++) {
            OcrBoxedLine line = lines.get(i);
            String text = line.text();

            // 检查纯文本对话格式 "发言者: 内容"
            Matcher inline = INLINE_SPEAKER.matcher(text);
            if (inline.matches()
                    && !NON_SPEAKER_KEYS.contains(inline.group(1).toLowerCase())
                    && !isInvalidSpeakerName(inline.group(1))) {
                flushTurn(turns, currentSpeaker, currentContent, currentSide);
                currentSpeaker = inline.group(1).trim();
                currentSide = "我".equals(currentSpeaker) ? "RIGHT" : "LEFT";
                currentContent.append(inline.group(2).trim());
                lastBottomY = line.y() + line.height();
                pendingSpeaker = null;
                continue;
            }

            boolean isRightAligned = line.x() > 0.36 * imgW && (line.x() + line.width()) > 0.72 * imgW;
            boolean looksLikeSpeakerLabel = !isRightAligned
                    && line.x() < 0.45 * imgW
                    && isLikelySpeakerLabel(line, i + 1 < lines.size() ? lines.get(i + 1) : null, medianH);

            if (looksLikeSpeakerLabel) {
                flushTurn(turns, currentSpeaker, currentContent, currentSide);
                pendingSpeaker = stripSpeakerDecorations(text);
                pendingSpeakerBottomY = line.y() + line.height();
                lastBottomY = pendingSpeakerBottomY;
                continue;
            }

            String lineSide = isRightAligned ? "RIGHT" : "LEFT";
            String lineSpeaker = isRightAligned ? "我" : null;
            if (!isRightAligned && pendingSpeaker != null && (line.y() - pendingSpeakerBottomY) <= medianH * 3.0) {
                lineSpeaker = pendingSpeaker;
                pendingSpeaker = null;
            }

            boolean sameBlock = currentContent.length() > 0
                    && currentSide.equals(lineSide)
                    && (lineSpeaker == null || lineSpeaker.equals(currentSpeaker))
                    && (line.y() - lastBottomY) <= medianH * 1.6;

            if (sameBlock) {
                currentContent.append(needsSpaceJoin(currentContent, text) ? " " : "").append(text);
            } else {
                flushTurn(turns, currentSpeaker, currentContent, currentSide);
                currentSide = lineSide;
                currentSpeaker = lineSpeaker;
                currentContent.append(text);
            }
            lastBottomY = line.y() + line.height();
        }
        flushTurn(turns, currentSpeaker, currentContent, currentSide);

        // 若开头未出现气泡而直接把“昵称”误判成孤立 pendingSpeaker，补回正文
        if (turns.isEmpty() && pendingSpeaker != null) {
            turns.add(new ScreenshotOcrResult.ChatTurn(null, pendingSpeaker, "LEFT"));
        }
        return turns;
    }

    private boolean isLikelySpeakerLabel(OcrBoxedLine line, OcrBoxedLine nextLine, double medianH) {
        if (nextLine == null) {
            return false;
        }
        String text = line.text();
        if (text.length() > 18 || text.matches(".*[，。！？!?].*") || isInvalidSpeakerName(text)) {
            return false;
        }
        int gap = nextLine.y() - (line.y() + line.height());
        if (gap < 0 || gap > medianH * 2.8) {
            return false;
        }
        // 昵称标签字号通常略小于气泡内正文，或者紧贴在下一行更宽的正文上方
        boolean smallerHeight = line.height() <= medianH * 0.88;
        boolean shorterAboveBubble = text.length() <= 12 && nextLine.width() > line.width() * 1.15;
        return smallerHeight || shorterAboveBubble;
    }

    private static boolean isInvalidSpeakerName(String text) {
        if (text == null || text.isBlank()) {
            return true;
        }
        String t = text.trim();
        // 排除时间戳（昨天16、昨天16:38、今天10:00、14:20 等）
        if (TIMESTAMP_DIVIDER.matcher(t).matches() || TIMESTAMP_LIKE_PREFIX.matcher(t).matches()) {
            return true;
        }
        // 排除纯数字/零串/二维码/符号噪声（如 000000 000）
        if (!t.matches(".*[\\u4E00-\\u9FFFa-zA-Z].*") || t.matches(".*0{4,}.*")) {
            return true;
        }
        return t.contains("二维码") || t.contains("扫一扫") || t.contains("长按识别");
    }

    private static void flushTurn(List<ScreenshotOcrResult.ChatTurn> turns,
                                  String speaker,
                                  StringBuilder content,
                                  String side) {
        if (content.length() > 0) {
            turns.add(new ScreenshotOcrResult.ChatTurn(speaker, content.toString().trim(), side));
            content.setLength(0);
        }
    }

    private static String formatDialogueContent(List<ScreenshotOcrResult.ChatTurn> turns) {
        if (turns.isEmpty()) {
            return "";
        }
        if (turns.size() == 1) {
            return turns.get(0).content();
        }
        List<String> formatted = new ArrayList<>(turns.size());
        for (ScreenshotOcrResult.ChatTurn turn : turns) {
            if (turn.speaker() != null && !turn.speaker().isBlank()) {
                formatted.add(turn.speaker() + "：" + turn.content());
            } else {
                formatted.add(turn.content());
            }
        }
        return String.join("\n", formatted);
    }

    static String cleanOcrLine(String raw) {
        if (raw == null) {
            return "";
        }
        String s = raw.trim();
        s = CJK_SPACE.matcher(s).replaceAll("");
        s = TIME_COLON_SPACE.matcher(s).replaceAll("$1:$2");
        s = DIGIT_HYPHEN_YI.matcher(s).replaceAll("-");
        s = s.replaceAll("\\s*（\\s*(\\d+)\\s*）", "($1)");
        s = s.replace('％', '%');
        s = s.replaceAll("\\s{2,}", " ").trim();
        return s;
    }

    private static String stripHeaderIcons(String text) {
        String s = text.replaceAll("^[<‹←く〈«\\s]+", "")
                .replaceAll("[>›»…·•≡ⓘQ\\s]+$", "")
                .trim();
        return s;
    }

    private static String stripSpeakerDecorations(String text) {
        return text.replaceAll("^\\[.*?\\]\\s*", "").trim();
    }

    private static boolean isStatusBarNoise(OcrBoxedLine line, int imgH) {
        return line.y() < 0.05 * imgH && STATUS_BAR.matcher(line.text()).matches();
    }

    private static boolean isBottomBarNoise(OcrBoxedLine line, int imgH) {
        return line.y() > 0.87 * imgH && BOTTOM_INPUT_NOISE.matcher(line.text()).matches();
    }

    private static boolean isTimestampLine(OcrBoxedLine line, int imgW, double medianH) {
        String text = line.text();
        if (!TIMESTAMP_DIVIDER.matcher(text).matches()) {
            return false;
        }
        double centerX = line.x() + line.width() / 2.0;
        boolean nearCenter = Math.abs(centerX - imgW / 2.0) < imgW * 0.28;
        boolean smallerOrShort = line.height() <= medianH * 0.95 || text.matches(".*\\d{1,2}:\\d{2}.*");
        return nearCenter || smallerOrShort;
    }

    private static boolean isPureUiChrome(String text) {
        return text.matches("^[<‹←>›…·•+×\\-=_|]+$")
                || text.matches("^[0oO.\\s·•\\-]{4,}$")
                || text.equals("以下为新消息")
                || text.equals("以上是历史消息");
    }

    private static double chatMedianHeight(List<OcrBoxedLine> lines) {
        return lines.isEmpty() ? 32.0 : medianHeight(lines);
    }

    private static double medianHeight(List<OcrBoxedLine> lines) {
        List<Integer> heights = lines.stream().map(OcrBoxedLine::height).sorted().toList();
        return heights.get(heights.size() / 2);
    }

    private static boolean needsSpaceJoin(CharSequence prev, String next) {
        if (prev.isEmpty() || next.isEmpty()) return false;
        char last = prev.charAt(prev.length() - 1);
        char first = next.charAt(0);
        return last < 128 && first < 128;
    }

    public static String chatTypeLabel(String chatType) {
        if (CHAT_GROUP.equals(chatType)) return "群聊";
        if (CHAT_PRIVATE.equals(chatType)) return "私聊";
        return "未识别";
    }

    private static ScreenshotOcrResult incompleteEmpty(int index, String filename, long sizeBytes, List<String> missing) {
        return new ScreenshotOcrResult(
                index, filename, sizeBytes, false, false,
                CHAT_UNKNOWN, "未识别", null, null, List.of(),
                "", "", List.of(), missing, "");
    }

    private record HeaderDetection(String conversationName, String chatType, Set<OcrBoxedLine> consumedLines) {
    }
}
