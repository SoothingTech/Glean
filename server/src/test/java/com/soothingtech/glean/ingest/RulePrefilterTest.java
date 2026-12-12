package com.soothingtech.glean.ingest;

import com.soothingtech.glean.ingest.config.IngestProperties;
import com.soothingtech.glean.ingest.domain.LexiconEntryEntity;
import com.soothingtech.glean.ingest.domain.LexiconEntryRepository;
import com.soothingtech.glean.ingest.pipeline.RulePrefilter;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class RulePrefilterTest {

    private RulePrefilter prefilter;

    @BeforeEach
    void setUp() {
        LexiconEntryRepository repo = mock(LexiconEntryRepository.class);
        LexiconEntryEntity e1 = createEntry("取件", List.of("取快递", "菜鸟驿站", "取件码"), "取件", "1.00");
        LexiconEntryEntity e2 = createEntry("电费", List.of("水费", "缴费"), "缴费", "0.95");
        LexiconEntryEntity e3 = createEntry("图书馆", List.of("还书", "归还"), "归还", "0.90");
        when(repo.findByEnabledTrueOrderByWeightDescWordAsc()).thenReturn(List.of(e1, e2, e3));

        IngestProperties props = new IngestProperties();
        prefilter = new RulePrefilter(repo, props);
        prefilter.reload();
    }

    @Test
    void matchesLexiconAndRegexSignals() {
        RulePrefilter.PrefilterResult pickup = prefilter.evaluate("周五下午三点前到菜鸟驿站取快递，取件码 8-2-1234");
        assertThat(pickup.hit()).isTrue();
        assertThat(pickup.matchedKeywords()).contains("菜鸟驿站", "取快递", "取件码");
        assertThat(pickup.suggestedType()).isEqualTo("取件");

        RulePrefilter.PrefilterResult payment = prefilter.evaluate("本周五前交宿舍电费 50 元");
        assertThat(payment.hit()).isTrue();
        assertThat(payment.suggestedType()).isEqualTo("缴费");

        RulePrefilter.PrefilterResult lab = prefilter.evaluate("今晚科教楼308做实验。");
        assertThat(lab.hit()).isTrue();
        assertThat(lab.suggestedType()).isEqualTo("约定");
    }

    @Test
    void dropsChitChatNoise() {
        RulePrefilter.PrefilterResult chat = prefilter.evaluate("哈哈哈哈今天天气真不错");
        assertThat(chat.hit()).isFalse();
        assertThat(chat.matchedKeywords()).isEmpty();
    }

    @Test
    void bypassesWhenDisabledOverrideSet() {
        prefilter.setEnabledOverride(false);
        RulePrefilter.PrefilterResult result = prefilter.evaluate("哈哈哈哈");
        assertThat(result.hit()).isTrue();
        assertThat(result.matchedKeywords()).contains("PREFILTER_DISABLED");
    }

    private static LexiconEntryEntity createEntry(String word, List<String> synonyms, String type, String weight) {
        LexiconEntryEntity entity = mock(LexiconEntryEntity.class);
        when(entity.getId()).thenReturn(UUID.randomUUID());
        when(entity.getWord()).thenReturn(word);
        when(entity.getSynonyms()).thenReturn(synonyms);
        when(entity.getTaskType()).thenReturn(type);
        when(entity.getWeight()).thenReturn(new BigDecimal(weight));
        when(entity.isEnabled()).thenReturn(true);
        return entity;
    }
}
