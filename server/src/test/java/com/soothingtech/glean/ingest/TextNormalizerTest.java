package com.soothingtech.glean.ingest;

import com.soothingtech.glean.ingest.domain.SourceType;
import com.soothingtech.glean.ingest.pipeline.TextNormalizer;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class TextNormalizerTest {

    private final TextNormalizer normalizer = new TextNormalizer();

    @Test
    void normalizeFollowsExact5122Order() {
        String a = "　【菜鸟驿站】\u200B取件码：８－２－１２３４   DDL周五 📦 ";
        String b = "【菜鸟驿站】取件码:8-2-1234 ddl周五";

        String normA = normalizer.normalizeForFingerprint(a);
        String normB = normalizer.normalizeForFingerprint(b);

        assertThat(normA).isEqualTo(normB);
        assertThat(normA).contains("菜鸟驿站");
        assertThat(normA).doesNotContain("📦");
        assertThat(normA).doesNotContain("\u200B");
    }

    @Test
    void fingerprintV1UsesSeparatorAndFixedPrefix() {
        String fp1 = normalizer.fingerprintV1(SourceType.MANUAL, "ab", "c");
        String fp2 = normalizer.fingerprintV1(SourceType.MANUAL, "a", "bc");

        assertThat(fp1).startsWith("fp:v1:").hasSize(70);
        assertThat(fp2).startsWith("fp:v1:").hasSize(70);
        assertThat(fp1).isNotEqualTo(fp2);
    }

    @Test
    void masksPhoneAndIdCardAndTruncatesAt500CodePoints() {
        assertThat(normalizer.maskSender("13800001234")).isEqualTo("138****1234");
        assertThat(normalizer.maskSender("110101200001011234")).isEqualTo("1101**********1234");

        String longText = "取".repeat(520);
        TextNormalizer.SanitizedText result = normalizer.sanitizeAndTruncate(longText);
        assertThat(result.truncated()).isTrue();
        assertThat(result.text().codePointCount(0, result.text().length())).isEqualTo(500);
    }
}
