package com.soothingtech.glean.task.extract;

import com.soothingtech.glean.task.domain.Poi;
import com.soothingtech.glean.task.domain.PoiRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;

import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * #32 地点对齐三档单测：唯一命中 / 多候选 / 未命中。
 *
 * <p>用本测试自己插入的固定假字典（每个方法一个独立 userId），不依赖任何真实 POI 数据，
 * 也不做任何外部地图调用。
 */
@SpringBootTest
@ActiveProfiles("test")
class PlaceAlignerTest {

    @Autowired
    private PlaceAligner placeAligner;

    @Autowired
    private PoiRepository poiRepository;

    @Autowired
    private JdbcTemplate jdbcTemplate;

    private UUID userId;

    @BeforeEach
    void setUpUser() {
        // 不再 assumeTrue 跳过：环境缺失必须让测试失败（与 #29 返修 T1 一致）
        assertThat(com.soothingtech.glean.task.TestDataSourceConfig.resolveUrl())
                .endsWith("/" + com.soothingtech.glean.task.TestDataSourceConfig.TARGET_DATABASE);
        userId = UUID.randomUUID();
        // poi.user_id 有外键，先造一个最小 app_user
        jdbcTemplate.update("INSERT INTO app_user (id, phone, created_at, updated_at) VALUES (?, ?, now(), now())",
                userId, "199" + String.format("%08d", Math.abs(userId.hashCode()) % 100_000_000));
    }

    private Poi poi(String name, List<String> aliases, boolean enabled) {
        return poiRepository.save(new Poi(userId, name, aliases, "南校区", enabled));
    }

    // ---------------- 唯一命中 ----------------

    @Test
    void uniqueHitByAliasIsHighConfidence() {
        Poi st = poi("菜鸟驿站（南门）", List.of("菜鸟驿站", "门口驿站"), true);

        PlaceMatch match = placeAligner.align("周六下午去菜鸟驿站取快递", userId);

        assertThat(match.kind()).isEqualTo(PlaceMatch.MatchKind.UNIQUE);
        assertThat(match.placeId()).isEqualTo(st.getId());
        assertThat(match.name()).isEqualTo("菜鸟驿站（南门）");
        assertThat(match.confidence()).isGreaterThanOrEqualTo(0.85);
        assertThat(match.evidence()).containsEntry("ambiguous", false);
        assertThat(match.evidence().get("span")).isNotNull();
    }

    @Test
    void longTermWinsOverShortAliasOfSamePoi() {
        Poi st = poi("菜鸟驿站（南门）", List.of("驿站", "菜鸟驿站"), true);

        PlaceMatch match = placeAligner.align("去菜鸟驿站拿包裹", userId);

        assertThat(match.kind()).isEqualTo(PlaceMatch.MatchKind.UNIQUE);
        assertThat(match.evidence()).containsEntry("matchedTerm", "菜鸟驿站");
    }

    // ---------------- 多候选 ----------------

    @Test
    void multipleCandidatesAreNotGuessed() {
        poi("一号快递柜", List.of("快递柜"), true);
        poi("二号快递柜", List.of("快递柜"), true);

        PlaceMatch match = placeAligner.align("明天去快递柜取件", userId);

        assertThat(match.kind()).isEqualTo(PlaceMatch.MatchKind.AMBIGUOUS);
        assertThat(match.placeId()).as("多候选绝不硬选").isNull();
        assertThat(match.name()).isNull();
        assertThat(match.confidence()).isLessThanOrEqualTo(0.5);
        assertThat(match.candidates()).containsExactlyInAnyOrder("一号快递柜", "二号快递柜");
        assertThat(match.evidence()).containsEntry("ambiguous", true);
        assertThat(match.evidence().get("candidates")).isInstanceOf(List.class);
    }

    // ---------------- 未命中 ----------------

    @Test
    void missKeepsRawPlaceText() {
        poi("菜鸟驿站（南门）", List.of("菜鸟驿站"), true);

        PlaceMatch match = placeAligner.align("明天去图书馆取快递", userId);

        assertThat(match.kind()).isEqualTo(PlaceMatch.MatchKind.MISS);
        assertThat(match.placeId()).isNull();
        assertThat(match.confidence()).isLessThanOrEqualTo(0.4);
        assertThat(match.evidence().get("text")).isEqualTo("图书馆");
    }

    @Test
    void emptyDictionaryIsMissNotError() {
        PlaceMatch match = placeAligner.align("明天去图书馆取快递", userId);

        assertThat(match.kind()).isEqualTo(PlaceMatch.MatchKind.MISS);
        assertThat(match.placeId()).isNull();
    }

    @Test
    void disabledPoiIsNotMatched() {
        poi("菜鸟驿站（南门）", List.of("菜鸟驿站"), false);

        PlaceMatch match = placeAligner.align("去菜鸟驿站取件", userId);

        assertThat(match.kind()).isEqualTo(PlaceMatch.MatchKind.MISS);
        assertThat(match.placeId()).isNull();
    }

    @Test
    void nullAndBlankInputsDoNotThrow() {
        assertThat(placeAligner.align(null, userId).kind()).isEqualTo(PlaceMatch.MatchKind.MISS);
        assertThat(placeAligner.align("   ", userId).kind()).isEqualTo(PlaceMatch.MatchKind.MISS);
        assertThat(placeAligner.align("去菜鸟驿站", null).kind()).isEqualTo(PlaceMatch.MatchKind.MISS);
    }

    @Test
    void noPlacePhraseAtAllIsMiss() {
        poi("菜鸟驿站（南门）", List.of("菜鸟驿站"), true);

        PlaceMatch match = placeAligner.align("明天交班费 20 元", userId);

        assertThat(match.kind()).isEqualTo(PlaceMatch.MatchKind.MISS);
        assertThat(match.placeId()).isNull();
    }

    @Test
    void evidenceSpanMatchesOriginalText() {
        poi("菜鸟驿站（南门）", List.of("菜鸟驿站"), true);
        String text = "周六下午去菜鸟驿站取快递";

        PlaceMatch match = placeAligner.align(text, userId);
        @SuppressWarnings("unchecked")
        List<Integer> span = (List<Integer>) match.evidence().get("span");

        assertThat(EvidenceSpan.substringByCodePoint(text, span.get(0), span.get(1)))
                .isEqualTo(match.evidence().get("matchedTerm"));
    }

    @Test
    void dictionaryIsPerUser() {
        poi("菜鸟驿站（南门）", List.of("菜鸟驿站"), true);
        UUID other = UUID.randomUUID();
        jdbcTemplate.update("INSERT INTO app_user (id, phone, created_at, updated_at) VALUES (?, ?, now(), now())",
                other, "198" + String.format("%08d", Math.abs(other.hashCode()) % 100_000_000));

        assertThat(placeAligner.align("去菜鸟驿站取件", other).kind()).isEqualTo(PlaceMatch.MatchKind.MISS);
    }

    // ---------------- 返修 B1：单字词条不得无差别命中 ----------------

    @Test
    void b1SingleCharNameIsRejectedByDatabaseConstraint() {
        // V8 把 ck_poi_name_len 下界收到 2。测试方法没有外层事务，
        // 直接插入违反约束会让连接进入 aborted 状态，因此改为读 pg_constraint 验证约束定义。
        String definition = jdbcTemplate.queryForObject(
                "SELECT pg_get_constraintdef(oid) FROM pg_constraint "
                        + "WHERE conname = 'ck_poi_name_len' AND conrelid = 'poi'::regclass",
                String.class);

        assertThat(definition).isNotNull();
        assertThat(definition).contains("2");
        assertThat(definition).doesNotContain("BETWEEN 1 AND");
    }

    @Test
    void b1SingleCharTermInLegacyRowIsIgnored() {
        // 兼容 V8 之前遗留的 1 字数据：直接构造一个含单字名、单字别名的实体绕过仓储校验，
        // 只验证「对齐器自己也会过滤」这一层（不再依赖改表约束，避免影响同库其它用例）。
        Poi legacy = new Poi(userId, "菜鸟驿站", List.of("门", "驿"), "南校区", true);
        poiRepository.save(legacy);

        assertThat(legacy.matchTerms()).doesNotContain("门", "驿");
        assertThat(legacy.matchTerms()).containsExactly("菜鸟驿站");

        PlaceMatch match = placeAligner.align("明天去南门取快递", userId);
        assertThat(match.kind()).as("遗留单字词条不得命中「南门」").isEqualTo(PlaceMatch.MatchKind.MISS);
    }

    @Test
    void b1SingleCharAliasIsFilteredOut() {
        // 名字合规，但别名里残留单字
        poi("菜鸟驿站（南门）", List.of("门"), true);

        PlaceMatch match = placeAligner.align("明天去南门取快递", userId);

        assertThat(match.kind()).as("单字别名也要过滤").isEqualTo(PlaceMatch.MatchKind.MISS);
        assertThat(match.placeId()).isNull();
    }

    @Test
    void b1LongestTermWinsOverShorterSubstring() {
        // 评审探针：词典含「医院」「校医院」，原文「去校医院复查」
        poi("医院", List.of(), true);
        Poi school = poi("校医院", List.of(), true);

        PlaceMatch match = placeAligner.align("去校医院复查", userId);

        assertThat(match.kind()).isEqualTo(PlaceMatch.MatchKind.UNIQUE);
        assertThat(match.name()).as("最长优先，应命中校医院而不是医院").isEqualTo("校医院");
        assertThat(match.placeId()).isEqualTo(school.getId());
        assertThat(match.evidence()).containsEntry("matchedTerm", "校医院");
    }

    @Test
    void b1SingleCharInsideLargerWordDoesNotMatch() {
        // 词典含「菜鸟驿站（南门）」及其别名，原文含「南门」但不应因词内单字误命中
        poi("菜鸟驿站（南门）", List.of("菜鸟驿站"), true);

        PlaceMatch match = placeAligner.align("去南门取快递", userId);

        assertThat(match.kind()).as("「南门」里的字不应被当成驿站名字命中").isEqualTo(PlaceMatch.MatchKind.MISS);
        assertThat(match.placeId()).isNull();
    }

    @Test
    void b1MatchTermsDropsShortTermsButKeepsLongOnes() {
        Poi p = new Poi(userId, "菜鸟驿站", List.of("门", "驿站", "菜鸟"), "南校区", true);

        assertThat(p.matchTerms()).contains("菜鸟驿站", "驿站", "菜鸟");
        assertThat(p.matchTerms()).doesNotContain("门");
    }

    @Test
    void b1TwoCharNameStillMatchesNormally() {
        poi("南门", List.of(), true);

        PlaceMatch match = placeAligner.align("明天去南门取快递", userId);

        assertThat(match.kind()).isEqualTo(PlaceMatch.MatchKind.UNIQUE);
        assertThat(match.name()).isEqualTo("南门");
    }

    @Test
    void poiAliasesRoundTripThroughJsonb() {
        Poi saved = poi("三食堂", List.of("三食", "第三食堂"), true);
        Poi reloaded = poiRepository.findById(saved.getId()).orElseThrow();

        assertThat(reloaded.getAliases()).containsExactly("三食", "第三食堂");
        assertThat(reloaded.matchTerms()).first().isEqualTo("第三食堂"); // 最长优先
        assertThat(Map.of("name", reloaded.getName())).containsEntry("name", "三食堂");
    }

    @Test
    void extractsCommonCampusBuildingsClassroomsAndOnlinePlatformsWithoutPoiDictionary() {
        // 即使当前用户没有任何自定义 POI 词条，也应抽取常见校园楼宇教室与线上平台
        PlaceMatch m1 = placeAligner.align("任胜兵：今天去科教南楼206教室上课", userId);
        assertThat(m1.rawText()).isEqualTo("科教南楼206教室");

        PlaceMatch m2 = placeAligner.align("通知：明天中午12:40在信息楼114开会", userId);
        assertThat(m2.rawText()).isEqualTo("信息楼114");

        PlaceMatch m3 = placeAligner.align("请各位同学明晚20:00前在学习通提交操作系统实验报告", userId);
        assertThat(m3.rawText()).isEqualTo("学习通");

        PlaceMatch m4 = placeAligner.align("周三下午在教三-201参加答辩", userId);
        assertThat(m4.rawText()).isEqualTo("教三-201");

        PlaceMatch m5 = placeAligner.align("今晚19:30腾讯会议讨论大作业", userId);
        assertThat(m5.rawText()).isEqualTo("腾讯会议");
    }
}