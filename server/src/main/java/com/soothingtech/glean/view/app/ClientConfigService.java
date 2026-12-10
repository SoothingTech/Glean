package com.soothingtech.glean.view.app;

import com.soothingtech.glean.view.api.dto.ClientConfigView;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.ApplicationContext;
import org.springframework.stereotype.Service;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.OffsetDateTime;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 组装客户端配置（5.9）。
 *
 * <p><b>当前实现边界</b>：动态配置层（`config_item` 表 + Redis pub/sub 热更新）尚未建设，
 * 这里下发的是「环境变量/配置 > 代码默认值」两层合成的结果；默认值与 5.9 的表格一致。
 * 一旦动态层落地，只需把这里的 {@code defaults} 换成读库，`version` 语义不变。
 *
 * <p>`version` 取内容哈希：只有值真的变了才变，客户端据此判断是否需要刷新缓存。
 */
@Service
public class ClientConfigService {

    private final int maxAttachmentMb;
    private final int maxAudioMb;
    private final double autoConfirmThreshold;
    private final double cardThreshold;
    private final long llmTimeoutMs;
    private final int planBufferMinutes;
    private final int planMaxTasksPerDay;
    private final double walkSpeedMps;
    private final int remindMaxPerTaskPerDay;
    private final String quietHours;
    private final ApplicationContext context;

    public ClientConfigService(
            @Value("${glean.ingest.max-attachment-mb:10}") int maxAttachmentMb,
            @Value("${glean.ingest.max-audio-mb:20}") int maxAudioMb,
            @Value("${glean.extract.auto-confirm-threshold:0.85}") double autoConfirmThreshold,
            @Value("${glean.extract.card-threshold:0.60}") double cardThreshold,
            @Value("${glean.extract.llm-timeout-ms:2000}") long llmTimeoutMs,
            @Value("${glean.plan.buffer-minutes:10}") int planBufferMinutes,
            @Value("${glean.plan.max-tasks-per-day:30}") int planMaxTasksPerDay,
            @Value("${glean.plan.walk-speed-mps:1.2}") double walkSpeedMps,
            @Value("${glean.remind.max-per-task-per-day:2}") int remindMaxPerTaskPerDay,
            @Value("${glean.remind.quiet-hours:23:00-07:00}") String quietHours,
            ApplicationContext context) {
        this.maxAttachmentMb = maxAttachmentMb;
        this.maxAudioMb = maxAudioMb;
        this.autoConfirmThreshold = autoConfirmThreshold;
        this.cardThreshold = cardThreshold;
        this.llmTimeoutMs = llmTimeoutMs;
        this.planBufferMinutes = planBufferMinutes;
        this.planMaxTasksPerDay = planMaxTasksPerDay;
        this.walkSpeedMps = walkSpeedMps;
        this.remindMaxPerTaskPerDay = remindMaxPerTaskPerDay;
        this.quietHours = quietHours;
        this.context = context;
    }

    public ClientConfigView current() {
        Map<String, Object> limits = new LinkedHashMap<>();
        limits.put("maxAttachmentMb", maxAttachmentMb);
        limits.put("maxAudioMb", maxAudioMb);
        limits.put("tasksPageMaxLimit", 100);
        limits.put("exportTasksMaxRows", 5000);
        limits.put("batchMaxItems", 50);

        Map<String, Object> thresholds = new LinkedHashMap<>();
        thresholds.put("autoConfirm", autoConfirmThreshold);
        thresholds.put("cardConfirm", cardThreshold);
        thresholds.put("llmTimeoutMs", llmTimeoutMs);

        Map<String, Object> plan = new LinkedHashMap<>();
        plan.put("bufferMinutes", planBufferMinutes);
        plan.put("maxTasksPerDay", planMaxTasksPerDay);
        plan.put("walkSpeedMps", walkSpeedMps);

        Map<String, Object> remind = new LinkedHashMap<>();
        remind.put("maxPerTaskPerDay", remindMaxPerTaskPerDay);
        remind.put("quietHours", quietHours);

        Map<String, Boolean> features = new LinkedHashMap<>();
        // 只报「本构建真的有」的能力：按容器里是否存在对应 bean 判断，
        // 这样合并/裁剪模块时开关自动跟着走，不会写死成谎言
        features.put("batchTasks", hasBean("taskBatchService"));
        features.put("taskRevisions", hasBean("taskRevisionRepository"));
        features.put("csvExport", hasBean("taskExportController"));
        features.put("icsExport", hasBean("planExportController"));
        features.put("syncChanges", hasBean("syncController"));
        features.put("calendarView", hasBean("calendarProjector"));
        features.put("llmExtraction", hasBean("extractionGateway"));

        ClientConfigView view = new ClientConfigView(null, OffsetDateTime.now(),
                features, limits, thresholds, plan, remind);
        return new ClientConfigView(versionOf(view), view.generatedAt(),
                features, limits, thresholds, plan, remind);
    }

    private boolean hasBean(String name) {
        try {
            return context.containsBean(name);
        } catch (RuntimeException e) {
            return false;
        }
    }

    /** 内容哈希作为版本：值不变则版本稳定，客户端可安全缓存 */
    static String versionOf(ClientConfigView view) {
        StringBuilder sb = new StringBuilder();
        view.features().forEach((k, v) -> sb.append(k).append('=').append(v).append(';'));
        view.limits().forEach((k, v) -> sb.append(k).append('=').append(v).append(';'));
        view.thresholds().forEach((k, v) -> sb.append(k).append('=').append(v).append(';'));
        view.plan().forEach((k, v) -> sb.append(k).append('=').append(v).append(';'));
        view.remind().forEach((k, v) -> sb.append(k).append('=').append(v).append(';'));
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256")
                    .digest(sb.toString().getBytes(StandardCharsets.UTF_8));
            StringBuilder hex = new StringBuilder();
            for (int i = 0; i < 8; i++) {   // 8 字节足够区分
                hex.append(String.format("%02x", digest[i]));
            }
            return hex.toString();
        } catch (java.security.NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 不可用", e);
        }
    }
}