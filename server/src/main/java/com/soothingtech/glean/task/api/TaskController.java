package com.soothingtech.glean.task.api;

import com.soothingtech.glean.account.token.AuthPrincipal;
import com.soothingtech.glean.common.ApiResponse;
import com.soothingtech.glean.task.api.dto.TaskPageView;
import com.soothingtech.glean.task.api.dto.TaskView;
import com.soothingtech.glean.task.app.TaskService;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.UUID;

/** 任务中心接口（5.7.3 任务端点）。本切片只读：列表与详情。 */
@RestController
@RequestMapping("/api/v1/tasks")
public class TaskController {

    private final TaskService service;

    public TaskController(TaskService service) {
        this.service = service;
    }

    @GetMapping
    public ApiResponse<TaskPageView> list(@AuthenticationPrincipal AuthPrincipal principal,
                                          @RequestParam(value = "status", required = false) String status,
                                          @RequestParam(value = "limit", required = false) Integer limit) {
        return ApiResponse.ok(service.list(principal.userId(), status, limit));
    }

    @GetMapping("/{id}")
    public ApiResponse<TaskView> detail(@AuthenticationPrincipal AuthPrincipal principal,
                                        @PathVariable("id") UUID id) {
        return ApiResponse.ok(service.detail(principal.userId(), id));
    }
}
