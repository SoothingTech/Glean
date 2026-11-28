package com.soothingtech.glean.ingest.pipeline;

import com.soothingtech.glean.ingest.domain.SourceType;
import org.springframework.stereotype.Component;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.Locale;
import java.util.regex.Pattern;

/**
 * 文本清洗、发送者脱敏、归一化与 v1 指纹计算。
 *
 * <p>归一化严格遵守 5.12.2 规定顺序：
 * 全角转半角 → 去零宽字符 → 合并空白 → 去表情 → 数字与英文小写化。
 *
 * <p>指纹算法冻结为 v1（5.7.3.3 第 265 行）：
 * "fp:v1:" + hex(sha256(join('\u0001', source_id, sender_id, 归一化文本)))。
 */
@Component
public class TextNormalizer {

    public static final int MAX_TEXT_CODE_POINTS = 500;
    private static final int MAX_SENDER_LENGTH = 64;

    private static final Pattern CN_PHONE = Pattern.compile("(?<!\\d)(1[3-9]\\d)\\d{4}(\\d{4})(?!\\d)");
    private static final Pattern CN_ID_CARD = Pattern.compile("(?<!\\d)(\\d{4})\\d{10}(\\d{3}[\\dXx])(?!\\d)");
    private static final Pattern WHITESPACE = Pattern.compile("\\s+");

    public SanitizedText sanitizeAndTruncate(String rawText) {
        if (rawText == null) {
            return new SanitizedText("", false);
        }
        String cleaned = rawText.replace("\u0000", "").trim();
        int totalCodePoints = cleaned.codePointCount(0, cleaned.length());
        if (totalCodePoints <= MAX_TEXT_CODE_POINTS) {
            return new SanitizedText(cleaned, false);
        }
        int endIndex = cleaned.offsetByCodePoints(0, MAX_TEXT_CODE_POINTS);
        return new SanitizedText(cleaned.substring(0, endIndex), true);
    }

    public String maskSender(String rawSender) {
        if (rawSender == null || rawSender.isBlank()) {
            return null;
        }
        String masked = rawSender.replace("\u0000", "").trim();
        masked = CN_PHONE.matcher(masked).replaceAll("$1****$2");
        masked = CN_ID_CARD.matcher(masked).replaceAll("$1**********$2");
        if (masked.length() > MAX_SENDER_LENGTH) {
            masked = masked.substring(0, MAX_SENDER_LENGTH);
        }
        return masked;
    }

    /**
     * 5.12.2 规定顺序：
     * 1. 全角转半角
     * 2. 去零宽字符
     * 3. 合并空白
     * 4. 去表情
     * 5. 数字与英文小写化
     */
    public String normalizeForFingerprint(String text) {
        if (text == null || text.isEmpty()) {
            return "";
        }
        String step1 = fullWidthToHalfWidth(text);
        String step2 = removeZeroWidth(step1);
        String step3 = WHITESPACE.matcher(step2).replaceAll(" ").trim();
        String step4 = removeEmojis(step3);
        String step5 = step4.toLowerCase(Locale.ROOT);
        return WHITESPACE.matcher(step5).replaceAll(" ").trim();
    }

    public String fingerprintV1(SourceType sourceId, String maskedSender, String normalizedText) {
        String source = sourceId == null ? "" : sourceId.code();
        String sender = maskedSender == null ? "" : maskedSender;
        String text = normalizedText == null ? "" : normalizedText;
        String payload = source + "\u0001" + sender + "\u0001" + text;
        return "fp:v1:" + sha256Hex(payload);
    }

    private static String fullWidthToHalfWidth(String input) {
        StringBuilder sb = new StringBuilder(input.length());
        for (int i = 0; i < input.length(); i++) {
            char c = input.charAt(i);
            if (c == '\u3000') {
                sb.append(' ');
            } else if (c >= '\uFF01' && c <= '\uFF5E') {
                sb.append((char) (c - 0xFEE0));
            } else {
                sb.append(c);
            }
        }
        return sb.toString();
    }

    private static String removeZeroWidth(String input) {
        StringBuilder sb = new StringBuilder(input.length());
        for (int i = 0; i < input.length(); i++) {
            char c = input.charAt(i);
            if ((c >= '\u200B' && c <= '\u200F')
                    || (c >= '\u202A' && c <= '\u202E')
                    || c == '\u2060'
                    || c == '\uFEFF'
                    || c == '\u00AD') {
                continue;
            }
            sb.append(c);
        }
        return sb.toString();
    }

    private static String removeEmojis(String input) {
        StringBuilder sb = new StringBuilder(input.length());
        input.codePoints().forEach(cp -> {
            if (!isEmojiCodePoint(cp)) {
                sb.appendCodePoint(cp);
            }
        });
        return sb.toString();
    }

    private static boolean isEmojiCodePoint(int cp) {
        return (cp >= 0x1F000 && cp <= 0x1FAFF)
                || (cp >= 0x2600 && cp <= 0x27BF)
                || (cp >= 0x2300 && cp <= 0x23FF)
                || (cp >= 0x2B00 && cp <= 0x2BFF)
                || (cp >= 0xFE00 && cp <= 0xFE0F)
                || cp == 0x20E3;
    }

    public static String sha256Hex(String input) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            byte[] hash = digest.digest(input.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(hash);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 不可用", e);
        }
    }

    public record SanitizedText(String text, boolean truncated) {
    }
}
