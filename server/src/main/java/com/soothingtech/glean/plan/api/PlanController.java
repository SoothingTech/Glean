package com.soothingtech.glean.plan.api;

import com.soothingtech.glean.account.token.AuthPrincipal;
import com.soothingtech.glean.common.ApiResponse;
import com.soothingtech.glean.plan.ai.ScheduleHabitSynthesizer;
import com.soothingtech.glean.plan.api.dto.AiPlanDtos;
import com.soothingtech.glean.plan.api.dto.PlanView;
import com.soothingtech.glean.plan.app.AiScheduleService;
import com.soothingtech.glean.plan.app.PlanService;
import com.soothingtech.glean.plan.app.SchedulePreferenceService;
import com.soothingtech.glean.plan.domain.ScheduleBatchSnapshot;
import com.soothingtech.glean.plan.domain.SchedulePreference;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;
import java.util.UUID;

/** 排程接口（5.7.3.5 + V17 AI 智能排程 + V18 显性排程设定与统一预览/应用/撤回工作台）。 */
@RestController
@RequestMapping("/api/v1/plans")
public class PlanController {

    private final PlanService service;
    private final AiScheduleService aiScheduleService;
    private final ScheduleHabitSynthesizer habitSynthesizer;
    private final SchedulePreferenceService preferenceService;

    public PlanController(PlanService service,
                          AiScheduleService aiScheduleService,
                          ScheduleHabitSynthesizer habitSynthesizer,
                          SchedulePreferenceService preferenceService) {
        this.service = service;
        this.aiScheduleService = aiScheduleService;
        this.habitSynthesizer = habitSynthesizer;
        this.preferenceService = preferenceService;
    }

    // ---------- V18 显性排程设定（独立于大模型，同时驱动规则排程与 AI 排程） ----------

    /** 查询当前用户的显性排程设定与系统默认值 */
    @GetMapping("/preferences")
    public ApiResponse<SchedulePreferenceService.PreferenceView> getPreferences(
            @AuthenticationPrincipal AuthPrincipal principal) {
        return ApiResponse.ok(preferenceService.view(principal.userId()));
    }

    /** 保存当前用户的显性排程设定 */
    @PutMapping("/preferences")
    public ApiResponse<SchedulePreferenceService.PreferenceView> savePreferences(
            @AuthenticationPrincipal AuthPrincipal principal,
            @RequestBody SchedulePreference body) {
        return ApiResponse.ok(preferenceService.save(principal.userId(), body));
    }

    /** 一键恢复系统默认排程设定 */
    @PostMapping("/preferences/reset")
    public ApiResponse<SchedulePreferenceService.PreferenceView> resetPreferences(
            @AuthenticationPrincipal AuthPrincipal principal) {
        return ApiResponse.ok(preferenceService.reset(principal.userId()));
    }

    // ---------- V18 日程安排工作台统一端点（规则 0 Token / AI 通用） ----------

    /** 查询指定时间范围内的待排池（弹性待办、已锁定固定日程、大模型就绪态、最近可撤回批次） */
    @GetMapping("/arrange/pool")
    public ApiResponse<AiPlanDtos.ArrangePoolResponse> arrangePool(
            @AuthenticationPrincipal AuthPrincipal principal,
            @RequestParam(value = "from", required = false) String from,
            @RequestParam(value = "to", required = false) String to) {
        return ApiResponse.ok(aiScheduleService.arrangePool(principal.userId(), from, to));
    }

    /** 统一 Diff 预览（不落库）：mode 默认 RULE（0 Token），支持 AI 与生成前自然语言诉求、支持临时排除任务与临时解锁固定日程 */
    @PostMapping("/preview")
    public ApiResponse<AiPlanDtos.PreviewResponse> preview(
            @AuthenticationPrincipal AuthPrincipal principal,
            @RequestBody(required = false) AiPlanDtos.PreviewRequest request) {
        return ApiResponse.ok(aiScheduleService.preview(
                principal.userId(),
                request == null ? ScheduleBatchSnapshot.MODE_RULE : request.mode(),
                request == null ? null : request.from(),
                request == null ? null : request.to(),
                request == null ? List.of() : request.excludedTaskIds(),
                request == null ? null : request.instruction(),
                request == null ? List.of() : request.mentionedTaskIds(),
                request == null ? List.of() : request.unlockedFixedTaskIds()));
    }

    /** AI 智能排程多轮对话微调（基于 Redis 预览会话，支持逐批锁定、临时约束标签与 @任务引用） */
    @PostMapping("/preview/refine")
    public ApiResponse<AiPlanDtos.PreviewResponse> refinePreview(
            @AuthenticationPrincipal AuthPrincipal principal,
            @RequestBody AiPlanDtos.RefinePreviewRequest request) {
        return ApiResponse.ok(aiScheduleService.refine(principal.userId(), request));
    }

    /** 统一事务应用预览方案（自动记录批次快照，支持一键撤回） */
    @PostMapping("/apply")
    public ApiResponse<AiPlanDtos.ApplyResponse> apply(
            @AuthenticationPrincipal AuthPrincipal principal,
            @RequestBody AiPlanDtos.ApplyRequest request) {
        return ApiResponse.ok(aiScheduleService.apply(
                principal.userId(),
                request == null ? null : request.previewId()));
    }

    /** 查询最近一次可撤回的排程批次元信息（规则/AI 通用） */
    @GetMapping("/rollback/latest")
    public ApiResponse<AiPlanDtos.RollbackStatusView> latestRollback(
            @AuthenticationPrincipal AuthPrincipal principal) {
        return ApiResponse.ok(aiScheduleService.latestRollback(principal.userId()));
    }

    /** 一键撤回上次排程（规则/AI 通用） */
    @PostMapping("/rollback")
    public ApiResponse<AiPlanDtos.RollbackResponse> rollback(
            @AuthenticationPrincipal AuthPrincipal principal,
            @RequestBody(required = false) AiPlanDtos.RollbackRequest request) {
        return ApiResponse.ok(aiScheduleService.rollback(
                principal.userId(),
                request == null ? null : request.batchId()));
    }

    // ---------- 经典排程操作与 V17 兼容端点 ----------

    /** 快速规则排程（确定性 0 Token，直接生效） */
    @PostMapping("/replan")
    public ApiResponse<List<PlanView>> replan(
            @AuthenticationPrincipal AuthPrincipal principal,
            @RequestParam(value = "from", required = false) String from,
            @RequestParam(value = "to", required = false) String to) {
        return ApiResponse.ok(service.replan(principal.userId(), from, to));
    }

    /** 单条重新排程：仅调整该条方案到下一个可用空闲时段，不干扰其他日程 */
    @PostMapping("/{id}/replan")
    public ApiResponse<PlanView> replanOne(@AuthenticationPrincipal AuthPrincipal principal,
                                           @PathVariable("id") UUID id) {
        return ApiResponse.ok(service.replanSingle(principal.userId(), id));
    }

    /** 改期 / 调时长：If-Match 携带版本号，冲突返回 E5003；可选携带 feedbackSource 记录隐性习惯反馈 */
    @PostMapping("/{id}/move")
    public ApiResponse<PlanView> move(@AuthenticationPrincipal AuthPrincipal principal,
                                      @PathVariable("id") UUID id,
                                      @RequestHeader(value = "If-Match", required = false) String ifMatch,
                                      @RequestParam("start") String start,
                                      @RequestParam("end") String end,
                                      @RequestParam(value = "feedbackSource", required = false) String feedbackSource) {
        return ApiResponse.ok(service.move(principal.userId(), id, parseVersion(ifMatch), start, end, feedbackSource));
    }

    /** 兼容 V17：AI 智能排程预览 */
    @PostMapping("/ai-preview")
    public ApiResponse<AiPlanDtos.PreviewResponse> aiPreview(
            @AuthenticationPrincipal AuthPrincipal principal,
            @RequestBody(required = false) AiPlanDtos.PreviewRequest request) {
        return ApiResponse.ok(aiScheduleService.preview(
                principal.userId(),
                ScheduleBatchSnapshot.MODE_AI,
                request == null ? null : request.from(),
                request == null ? null : request.to(),
                request == null ? List.of() : request.excludedTaskIds(),
                request == null ? null : request.instruction(),
                request == null ? List.of() : request.mentionedTaskIds(),
                request == null ? List.of() : request.unlockedFixedTaskIds()));
    }

    /** 兼容 V17：应用 AI 排程方案 */
    @PostMapping("/ai-apply")
    public ApiResponse<AiPlanDtos.ApplyResponse> aiApply(
            @AuthenticationPrincipal AuthPrincipal principal,
            @RequestBody AiPlanDtos.ApplyRequest request) {
        return ApiResponse.ok(aiScheduleService.apply(
                principal.userId(),
                request == null ? null : request.previewId()));
    }

    /** 兼容 V17：查询最近一次可撤回批次 */
    @GetMapping("/ai-rollback/latest")
    public ApiResponse<AiPlanDtos.RollbackStatusView> latestAiRollback(
            @AuthenticationPrincipal AuthPrincipal principal) {
        return ApiResponse.ok(aiScheduleService.latestRollback(principal.userId()));
    }

    /** 兼容 V17：一键撤回上次排程 */
    @PostMapping("/ai-rollback")
    public ApiResponse<AiPlanDtos.RollbackResponse> aiRollback(
            @AuthenticationPrincipal AuthPrincipal principal,
            @RequestBody(required = false) AiPlanDtos.RollbackRequest request) {
        return ApiResponse.ok(aiScheduleService.rollback(
                principal.userId(),
                request == null ? null : request.batchId()));
    }

    /** 查询排程习惯统计摘要与当前已学习习惯概况 */
    @GetMapping("/habits")
    public ApiResponse<ScheduleHabitSynthesizer.HabitOverview> habits(
            @AuthenticationPrincipal AuthPrincipal principal) {
        return ApiResponse.ok(habitSynthesizer.overview(principal.userId()));
    }

    /** 手动触发一次轻量 AI 排程习惯提炼，结果受控同步至用户信息库 */
    @PostMapping("/habits/refresh")
    public ApiResponse<ScheduleHabitSynthesizer.HabitRefreshResult> refreshHabits(
            @AuthenticationPrincipal AuthPrincipal principal) {
        return ApiResponse.ok(habitSynthesizer.refreshManual(principal.userId()));
    }

    /**
     * 严格解析 If-Match（评审 I6）：接受 `3` / `"3"` / `W/"3"`，其余一律 400。
     */
    private static Integer parseVersion(String ifMatch) {
        if (ifMatch == null || ifMatch.isBlank()) {
            return null;
        }
        String value = ifMatch.trim();
        if (value.startsWith("W/") || value.startsWith("w/")) {
            value = value.substring(2).trim();
        }
        if (value.length() >= 2 && value.startsWith("\"") && value.endsWith("\"")) {
            value = value.substring(1, value.length() - 1);
        }
        if (!value.matches("\\d{1,9}")) {
            throw new com.soothingtech.glean.common.BizException(
                    com.soothingtech.glean.common.ErrorCodes.BAD_REQUEST, 400,
                    "If-Match 需为版本号，例如 \"3\" 或 W/\"3\"");
        }
        return Integer.valueOf(value);
    }

    @GetMapping
    public ApiResponse<List<PlanView>> range(@AuthenticationPrincipal AuthPrincipal principal,
                                             @RequestParam("from") String from,
                                             @RequestParam("to") String to) {
        return ApiResponse.ok(service.range(principal.userId(), from, to));
    }
}
