package com.soothingtech.glean.task.api;

import com.soothingtech.glean.account.token.AuthPrincipal;
import com.soothingtech.glean.common.ApiResponse;
import com.soothingtech.glean.task.api.dto.BatchOptimizeRequest;
import com.soothingtech.glean.task.api.dto.BatchOptimizeResponse;
import com.soothingtech.glean.task.api.dto.BatchTaskRequest;
import com.soothingtech.glean.task.api.dto.BatchTaskResponse;
import com.soothingtech.glean.task.api.dto.TaskDetailView;
import com.soothingtech.glean.task.api.dto.TaskOptimizeActionView;
import com.soothingtech.glean.task.api.dto.TaskPageView;
import com.soothingtech.glean.task.api.dto.UpdateTaskRequest;
import com.soothingtech.glean.task.app.InboxOptimizeService;
import com.soothingtech.glean.task.app.TaskBatchService;
import com.soothingtech.glean.task.app.TaskQueryService;
import com.soothingtech.glean.task.app.TaskWriteService;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.UUID;

/**
 * 任务中心读侧端点（5.7.3.4）。
 * 本片只做 #29 骨架的 GET 列表与详情；写侧 8 端点属 #34。
 * 安全配置已 anyRequest().authenticated()，无需另加白名单。
 */
@RestController
@RequestMapping("/api/v1/tasks")
public class TaskController {

    private final TaskQueryService service;
    private final TaskWriteService writeService;
    private final TaskBatchService batchService;
    private final InboxOptimizeService optimizeService;

    public TaskController(TaskQueryService service,
                          TaskWriteService writeService,
                          TaskBatchService batchService,
                          InboxOptimizeService optimizeService) {
        this.service = service;
        this.writeService = writeService;
        this.batchService = batchService;
        this.optimizeService = optimizeService;
    }

    /** 任务列表（游标分页） */
    @GetMapping
    public ApiResponse<TaskPageView> list(
            @AuthenticationPrincipal AuthPrincipal principal,
            @RequestParam(value = "status", required = false) String status,
            @RequestParam(value = "type", required = false) String type,
            @RequestParam(value = "cursor", required = false) String cursor,
            @RequestParam(value = "limit", required = false) Integer limit) {
        return ApiResponse.ok(service.list(principal.userId(), status, type, cursor, limit));
    }

    /** 修订历史（F09 溯源）：按版本倒序，limit 默认 20、上限 50 */
    @GetMapping("/{id}/revisions")
    public ApiResponse<java.util.List<com.soothingtech.glean.task.api.dto.TaskRevisionView>> revisions(
            @AuthenticationPrincipal AuthPrincipal principal,
            @PathVariable("id") UUID id,
            @RequestParam(value = "limit", required = false) Integer limit,
            @RequestParam(value = "before", required = false) Integer before) {
        return ApiResponse.ok(service.revisions(principal.userId(), id, limit, before));
    }

    /** 任务详情，含 source.text 原文 */
    @GetMapping("/{id}")
    public ApiResponse<TaskDetailView> detail(
            @AuthenticationPrincipal AuthPrincipal principal,
            @PathVariable("id") UUID id) {
        return ApiResponse.ok(service.detail(principal.userId(), id));
    }
  
    /**
     * 批量确认 / 忽略 / 改期（5.7.3.3，≤50 条）。
     * 逐条独立事务、部分成功；带 \`Idempotency-Key\` 时首次响应缓存 24h。
     */
    @PostMapping("/batch")
    public ApiResponse<BatchTaskResponse> batch(
            @AuthenticationPrincipal AuthPrincipal principal,
            @RequestHeader(value = "Idempotency-Key", required = false) String idempotencyKey,
            @RequestBody BatchTaskRequest request) {
        return ApiResponse.ok(batchService.execute(principal.userId(), request, idempotencyKey));
    }

    // ===== 写路径（#34）：编辑 / 确认 / 完成 / 取消 / 撤销 =====

    /** 编辑字段；If-Match 携带版本号，冲突返回 E5003 */
    @PatchMapping("/{id}")
    public ApiResponse<TaskDetailView> update(
            @AuthenticationPrincipal AuthPrincipal principal,
            @PathVariable("id") UUID id,
            @RequestHeader(value = "If-Match", required = false) String ifMatch,
            @RequestBody UpdateTaskRequest request) {
        writeService.update(principal.userId(), id, parseVersion(ifMatch), request);
        return ApiResponse.ok(service.detail(principal.userId(), id));
    }

    @PostMapping("/{id}/confirm")
    public ApiResponse<TaskDetailView> confirm(
            @AuthenticationPrincipal AuthPrincipal principal,
            @PathVariable("id") UUID id,
            @RequestHeader(value = "If-Match", required = false) String ifMatch) {
        writeService.confirm(principal.userId(), id, parseVersion(ifMatch));
        return ApiResponse.ok(service.detail(principal.userId(), id));
    }

    @PostMapping("/{id}/done")
    public ApiResponse<TaskDetailView> done(
            @AuthenticationPrincipal AuthPrincipal principal,
            @PathVariable("id") UUID id,
            @RequestHeader(value = "If-Match", required = false) String ifMatch) {
        return ApiResponse.ok(writeService.done(principal.userId(), id, parseVersion(ifMatch)));
    }

    @PostMapping("/{id}/cancel")
    public ApiResponse<TaskDetailView> cancel(
            @AuthenticationPrincipal AuthPrincipal principal,
            @PathVariable("id") UUID id,
            @RequestHeader(value = "If-Match", required = false) String ifMatch) {
        return ApiResponse.ok(writeService.cancel(principal.userId(), id, parseVersion(ifMatch)));
    }

    /** 撤销最近一次写入（5 分钟内有效） */
    @PostMapping("/{id}/undo")
    public ApiResponse<TaskDetailView> undo(
            @AuthenticationPrincipal AuthPrincipal principal,
            @PathVariable("id") UUID id) {
        return ApiResponse.ok(writeService.undo(principal.userId(), id));
    }

    /** 撤回自动入程或恢复已忽略事项至收件箱（PENDING_CONFIRM） */
    @PostMapping("/{id}/reopen")
    public ApiResponse<TaskDetailView> reopen(
            @AuthenticationPrincipal AuthPrincipal principal,
            @PathVariable("id") UUID id,
            @RequestHeader(value = "If-Match", required = false) String ifMatch) {
        return ApiResponse.ok(writeService.reopen(principal.userId(), id, parseVersion(ifMatch)));
    }

    // ===== 待办信箱 AI 优化：单条触发 / 批量触发 / 一键还原原文 =====

    /** 单条手动 AI 优化：校验本地模型配置并原子置 PENDING，异步执行不阻塞其他卡片 */
    @PostMapping("/{id}/ai-optimize")
    public ApiResponse<TaskOptimizeActionView> aiOptimize(
            @AuthenticationPrincipal AuthPrincipal principal,
            @PathVariable("id") UUID id,
            @RequestHeader(value = "If-Match", required = false) String ifMatch) {
        return ApiResponse.ok(optimizeService.triggerManual(principal.userId(), id, parseVersion(ifMatch)));
    }

    /** 批量手动 AI 优化：自动跳过已优化/优化中条目，后台按用户并发限流消费 */
    @PostMapping("/batch/ai-optimize")
    public ApiResponse<BatchOptimizeResponse> batchAiOptimize(
            @AuthenticationPrincipal AuthPrincipal principal,
            @RequestBody(required = false) BatchOptimizeRequest request) {
        return ApiResponse.ok(optimizeService.triggerBatchManual(
                principal.userId(), request == null ? java.util.List.of() : request.taskIds()));
    }

    /** 一键还原原文：从 raw_snapshot 恢复规则抽取字段并重置 AI 优化状态为 NONE */
    @PostMapping("/{id}/ai-restore")
    public ApiResponse<TaskDetailView> aiRestore(
            @AuthenticationPrincipal AuthPrincipal principal,
            @PathVariable("id") UUID id,
            @RequestHeader(value = "If-Match", required = false) String ifMatch) {
        return ApiResponse.ok(optimizeService.restoreOriginal(principal.userId(), id, parseVersion(ifMatch)));
    }

    /** 解析 If-Match：支持 3、"3"、W/"3"；无法解析返回 null（按无版本处理） */
    private static Integer parseVersion(String ifMatch) {
        if (ifMatch == null || ifMatch.isBlank()) {
            return null;
        }
        String digits = ifMatch.replaceAll("[^0-9]", "");
        return digits.isEmpty() ? null : Integer.valueOf(digits);
    }
}
