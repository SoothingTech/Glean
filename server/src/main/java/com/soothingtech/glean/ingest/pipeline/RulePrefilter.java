package com.soothingtech.glean.ingest.pipeline;

import com.soothingtech.glean.ingest.config.IngestProperties;
import com.soothingtech.glean.ingest.domain.LexiconEntryEntity;
import com.soothingtech.glean.ingest.domain.LexiconEntryRepository;
import jakarta.annotation.PostConstruct;
import org.springframework.stereotype.Component;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Queue;
import java.util.Set;
import java.util.concurrent.atomic.AtomicReference;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 规则初筛器（5.3.2：词典 Trie + 正则，命中即放行）。
 * 使用 Aho-Corasick 自动机在 O(n) 内匹配校园与生活词典，并配合正则识别取件码、时间+动作、缴费等特征。
 */
@Component
public class RulePrefilter {

    private static final List<NamedPattern> PATTERNS = List.of(
            new NamedPattern("取件码格式", "取件", Pattern.compile(
                    "(取件码|提货码|取货码|凭码)\\s*[:：]?\\s*[A-Za-z0-9-]{2,20}|\\b\\d{1,2}-\\d{1,2}-\\d{3,6}\\b")),
            new NamedPattern("缴费金额表达", "缴费", Pattern.compile(
                    "(缴|交|付|充|续|补).{0,8}?(\\d+(\\.\\d{1,2})?\\s*元|费)")),
            new NamedPattern("时间与待办动作", "约定", Pattern.compile(
                    "(今天|明天|后天|大后天|周[一二三四五六日天]|星期[一二三四五六日天]|下周[一二三四五六日天]|今晚|明早|明晚|\\d{1,2}[:：]\\d{2}|\\d{1,2}点半?|\\d{1,2}月\\d{1,2}[日号]|截止|到期|之前|前).{0,18}?(取|拿|交|缴|付|还|约|去|到|办|送|领|提交|报名|开会|体检|面试|打卡|值日|打印|报修)")),
            new NamedPattern("行动提示+截止词", "约定", Pattern.compile(
                    "(记得|别忘了?|务必|请于|请在|截止到?).{0,16}?(取|拿|交|缴|付|还|约|去|办|送|领|提交|报名|确认|填写|上传)")),
            new NamedPattern("实验/上课安排", "约定", Pattern.compile(
                    "(做实验|实验课|去实验室|实验室|上课|补课|调课|讲座|培训|考试)"))
    );

    private final LexiconEntryRepository lexiconRepository;
    private final IngestProperties properties;
    private final AtomicReference<TrieNode> rootRef = new AtomicReference<>(new TrieNode());
    private volatile Boolean enabledOverride = null;

    public RulePrefilter(LexiconEntryRepository lexiconRepository, IngestProperties properties) {
        this.lexiconRepository = lexiconRepository;
        this.properties = properties;
    }

    @PostConstruct
    public void reload() {
        List<LexiconEntryEntity> entries = lexiconRepository.findByEnabledTrueOrderByWeightDescWordAsc();
        TrieNode root = new TrieNode();
        for (LexiconEntryEntity entry : entries) {
            double weight = entry.getWeight() == null ? 1.0 : entry.getWeight().doubleValue();
            insertWord(root, entry.getWord(), entry.getTaskType(), weight);
            if (entry.getSynonyms() != null) {
                for (String syn : entry.getSynonyms()) {
                    insertWord(root, syn, entry.getTaskType(), weight);
                }
            }
        }
        buildFailureLinks(root);
        rootRef.set(root);
    }

    public boolean isEnabled() {
        return enabledOverride != null ? enabledOverride : properties.isPrefilterEnabled();
    }

    public void setEnabledOverride(Boolean enabled) {
        this.enabledOverride = enabled;
    }

    public PrefilterResult evaluate(String text) {
        if (!isEnabled()) {
            return new PrefilterResult(true, List.of("PREFILTER_DISABLED"), null, 1.0);
        }
        if (text == null || text.isBlank()) {
            return new PrefilterResult(false, List.of(), null, 0.0);
        }

        String normalized = text.toLowerCase(Locale.ROOT);
        Set<String> matched = new LinkedHashSet<>();
        String topType = null;
        double topWeight = 0.0;

        // 1. Aho-Corasick Trie 扫描
        TrieNode node = rootRef.get();
        for (int i = 0; i < normalized.length(); i++) {
            char c = normalized.charAt(i);
            while (node != null && !node.children.containsKey(c)) {
                node = node.fail;
            }
            node = node == null ? rootRef.get() : node.children.get(c);
            for (TrieMatch hit : node.outputs) {
                matched.add(hit.keyword);
                if (hit.weight > topWeight) {
                    topWeight = hit.weight;
                    topType = hit.taskType;
                }
            }
        }

        // 2. 正则规则补充
        for (NamedPattern np : PATTERNS) {
            Matcher matcher = np.pattern.matcher(text);
            if (matcher.find()) {
                matched.add(np.name);
                if (topType == null) {
                    topType = np.suggestedType;
                }
                if (topWeight < 0.85) {
                    topWeight = 0.85;
                }
            }
        }

        boolean hit = !matched.isEmpty();
        return new PrefilterResult(hit, List.copyOf(matched), topType, topWeight);
    }

    private void insertWord(TrieNode root, String rawWord, String taskType, double weight) {
        if (rawWord == null || rawWord.isBlank()) {
            return;
        }
        String word = rawWord.trim().toLowerCase(Locale.ROOT);
        TrieNode current = root;
        for (int i = 0; i < word.length(); i++) {
            current = current.children.computeIfAbsent(word.charAt(i), k -> new TrieNode());
        }
        current.outputs.add(new TrieMatch(rawWord.trim(), taskType, weight));
    }

    private void buildFailureLinks(TrieNode root) {
        Queue<TrieNode> queue = new ArrayDeque<>();
        for (TrieNode child : root.children.values()) {
            child.fail = root;
            queue.add(child);
        }
        while (!queue.isEmpty()) {
            TrieNode current = queue.poll();
            for (Map.Entry<Character, TrieNode> entry : current.children.entrySet()) {
                char c = entry.getKey();
                TrieNode next = entry.getValue();
                TrieNode fail = current.fail;
                while (fail != null && !fail.children.containsKey(c)) {
                    fail = fail.fail;
                }
                next.fail = fail == null ? root : fail.children.get(c);
                next.outputs.addAll(next.fail.outputs);
                queue.add(next);
            }
        }
    }

    private static final class TrieNode {
        final Map<Character, TrieNode> children = new LinkedHashMap<>();
        final List<TrieMatch> outputs = new ArrayList<>();
        TrieNode fail;
    }

    private record TrieMatch(String keyword, String taskType, double weight) {
    }

    private record NamedPattern(String name, String suggestedType, Pattern pattern) {
    }

    public record PrefilterResult(boolean hit, List<String> matchedKeywords, String suggestedType, double score) {
    }
}
