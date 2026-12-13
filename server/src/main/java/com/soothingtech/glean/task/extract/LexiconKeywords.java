package com.soothingtech.glean.task.extract;

import com.soothingtech.glean.task.domain.TaskType;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 类型到代表性关键词的映射，用于在原文中定位<b>类型证据区间</b>。
 *
 * <p><b>来源</b>：逐条对齐 {@code V3__ingest.sql:129-149} 的 {@code lexicon_entry} 预置数据
 * （word + synonyms），按 {@code task_type} 归组。评审非阻塞 3 指出此处曾与词表漂移
 * （缺丰巢/韵达/饭卡/校医院/DDL 等），现已补齐。
 *
 * <p>为什么抄一份而不直接读表：读表会让本类依赖数据库，
 * 而 {@code RuleExtractorTest} 要保持纯单测（无 Spring、无库）。
 * 词表若变更，需同步本文件——已在 {@code RuleExtractorTest} 里加了对应断言提醒。
 *
 * <p>这里只读不做判定；判定仍由 {@link com.soothingtech.glean.ingest.pipeline.RulePrefilter} 负责。
 */
final class LexiconKeywords {

    private static final Map<TaskType, List<String>> KEYWORDS = new LinkedHashMap<>();

    static {
        // 取件：V3:130-134
        KEYWORDS.put(TaskType.PICKUP, List.of(
                "取件", "取快递", "拿快递", "代取", "驿站取件", "领包裹",
                "取件码", "提货码", "取货码", "凭码",
                "菜鸟驿站", "驿站", "丰巢", "快递柜", "近邻宝", "兔喜", "妈妈驿站",
                "快递", "包裹", "快件", "韵达", "中通", "圆通", "申通", "顺丰", "京东物流",
                "领取", "领书", "领材料", "领物资", "发放"));

        // 缴费：V3:135-138
        KEYWORDS.put(TaskType.PAYMENT, List.of(
                "缴费", "交费", "付款", "充值", "续费", "补缴",
                "电费", "水费", "水电费", "网费", "宽带费", "燃气费", "暖气费",
                "校园卡", "饭卡", "一卡通", "学生卡", "门禁卡",
                "班费", "学费", "住宿费", "党费", "团费", "报名费", "医保"));

        // 预约：V3:139-142
        KEYWORDS.put(TaskType.BOOKING, List.of(
                "预约", "挂号", "抢号", "约诊", "申领",
                "体检", "校医院", "复查", "核酸", "接种", "疫苗",
                "面试", "笔试", "复试", "宣讲会", "答辩", "测评",
                "报修", "维修", "检修", "宿管报修"));

        // 归还：V3:143-145
        KEYWORDS.put(TaskType.RETURN, List.of(
                "归还", "还书", "还器材", "交还", "退还", "归位",
                "图书馆", "借阅", "到期", "续借", "超期",
                "器材", "物资", "钥匙", "工牌", "实验服", "投影仪"));

        // 约定：V3:146-149
        KEYWORDS.put(TaskType.APPOINTMENT, List.of(
                "开会", "班会", "组会", "例会", "讨论", "碰头", "研讨",
                "值日", "打扫", "查寝", "签到", "打卡", "点名",
                "提交", "上交", "截止", "DDL", "交作业", "报送", "汇总", "填表", "报名",
                "打印", "印刷", "装订", "盖章", "复印",
                "实验", "做实验", "实验课", "实验室", "上课", "补课", "调课",
                "讲座", "培训", "考试"));
    }

    private LexiconKeywords() {
    }

    /** 该类型登记的全部关键词（只读，供测试核对覆盖面） */
    static List<String> keywordsOf(TaskType type) {
        return KEYWORDS.getOrDefault(type, List.of());
    }

    /**
     * 返回该类型在文本中<b>最先出现</b>的关键词；位置相同则取更长的（避免"驿站"抢先于"菜鸟驿站"）。
     * 都没有返回 null。
     */
    static String firstMatch(String text, TaskType type) {
        String best = null;
        int bestIndex = Integer.MAX_VALUE;
        for (String keyword : KEYWORDS.getOrDefault(type, List.of())) {
            int index = text.indexOf(keyword);
            if (index < 0) {
                continue;
            }
            if (index < bestIndex
                    || (index == bestIndex && best != null && keyword.length() > best.length())) {
                bestIndex = index;
                best = keyword;
            }
        }
        return best;
    }
}