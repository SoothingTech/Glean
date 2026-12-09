package com.soothingtech.glean.task.api;

import com.soothingtech.glean.account.token.AuthPrincipal;
import com.soothingtech.glean.task.app.TaskExportService;
import org.springframework.http.HttpHeaders;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * 任务导出（5.7.3.7）：`GET /api/v1/export/tasks.csv`。
 *
 * <p>列顺序冻结，`type`/`status` 导出 code；CSV 带 UTF-8 BOM，便于 Excel 直接打开中文。
 */
@RestController
@RequestMapping("/api/v1/export")
public class TaskExportController {

    private final TaskExportService exportService;

    public TaskExportController(TaskExportService exportService) {
        this.exportService = exportService;
    }

    @GetMapping(value = "/tasks.csv", produces = "text/csv;charset=UTF-8")
    public ResponseEntity<String> exportTasks(@AuthenticationPrincipal AuthPrincipal principal,
                                              @RequestParam(value = "status", required = false) String status,
                                              @RequestParam(value = "limit", required = false) Integer limit) {
        String csv = exportService.exportCsv(principal.userId(), status, limit);
        return ResponseEntity.ok()
                .header(HttpHeaders.CONTENT_DISPOSITION, "attachment; filename=\"tasks.csv\"")
                .body(csv);
    }
}
