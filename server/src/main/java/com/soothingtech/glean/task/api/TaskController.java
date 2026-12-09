package com.soothingtech.glean.task.api;

import com.soothingtech.glean.account.token.AuthPrincipal;
import com.soothingtech.glean.common.ApiResponse;
import com.soothingtech.glean.task.api.dto.TaskDetailView;
import com.soothingtech.glean.task.api.dto.TaskPageView;
import com.soothingtech.glean.task.app.TaskQueryService;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.GetMapping;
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

    public TaskController(TaskQueryService service) {
        this.service = service;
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
}