package com.soothingtech.glean.task.api;

import com.soothingtech.glean.account.token.AuthPrincipal;
import com.soothingtech.glean.common.ApiResponse;
import com.soothingtech.glean.task.api.dto.SyncChangesView;
import com.soothingtech.glean.task.app.TaskQueryService;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * 增量变更集（5.7.3.7）：`GET /api/v1/sync/changes?since=&limit=`。
 *
 * <p>文档把该端点归在视图聚合模块，但现阶段数据源只有 task，先在任务模块落地；
 * 视图模块合入后可迁移，路径与响应形状不变。
 */
@RestController
@RequestMapping("/api/v1/sync")
public class SyncController {

    private final TaskQueryService service;

    public SyncController(TaskQueryService service) {
        this.service = service;
    }

    /** `since` 形如 `2026-12-10T04:00:00+08:00_<uuid>`，为空表示首屏 */
    @GetMapping("/changes")
    public ApiResponse<SyncChangesView> changes(
            @AuthenticationPrincipal AuthPrincipal principal,
            @RequestParam(value = "since", required = false) String since,
            @RequestParam(value = "limit", required = false) Integer limit) {
        return ApiResponse.ok(service.changes(principal.userId(), since, limit));
    }
}
