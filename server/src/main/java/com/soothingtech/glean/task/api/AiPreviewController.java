package com.soothingtech.glean.task.api;

import com.soothingtech.glean.account.token.AuthPrincipal;
import com.soothingtech.glean.common.ApiResponse;
import com.soothingtech.glean.task.api.dto.AiPreviewRequest;
import com.soothingtech.glean.task.api.dto.AiPreviewView;
import com.soothingtech.glean.task.app.AiPreviewService;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * 「AI 处理」预览端点：同步抽取但不落库。
 */
@RestController
@RequestMapping("/api/v1/ai")
public class AiPreviewController {

    private final AiPreviewService service;

    public AiPreviewController(AiPreviewService service) {
        this.service = service;
    }

    @PostMapping("/preview")
    public ApiResponse<AiPreviewView> preview(@AuthenticationPrincipal AuthPrincipal principal,
                                              @RequestBody AiPreviewRequest request) {
        return ApiResponse.ok(service.preview(principal.userId(), request));
    }
}
