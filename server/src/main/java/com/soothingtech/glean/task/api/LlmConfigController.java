package com.soothingtech.glean.task.api;

import com.soothingtech.glean.account.token.AuthPrincipal;
import com.soothingtech.glean.common.ApiResponse;
import com.soothingtech.glean.task.app.LlmConfigService;
import com.soothingtech.glean.task.llm.LlmConfigUpdate;
import com.soothingtech.glean.task.llm.LlmConfigView;
import com.soothingtech.glean.task.llm.LlmTestResult;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * 大模型管理（权限控制页）。
 *
 * <p>配置按用户隔离，保存在本机 {@code data/llm/<userId>.json}；接口永远不返回明文 Key。
 */
@RestController
@RequestMapping("/api/v1/llm")
public class LlmConfigController {

    private final LlmConfigService service;

    public LlmConfigController(LlmConfigService service) {
        this.service = service;
    }

    @GetMapping("/config")
    public ApiResponse<LlmConfigView> current(@AuthenticationPrincipal AuthPrincipal principal) {
        return ApiResponse.ok(service.view(principal.userId()));
    }

    @PutMapping("/config")
    public ApiResponse<LlmConfigView> save(@AuthenticationPrincipal AuthPrincipal principal,
                                           @RequestBody LlmConfigUpdate update) {
        return ApiResponse.ok(service.save(principal.userId(), update));
    }

    @DeleteMapping("/config")
    public ApiResponse<LlmConfigView> delete(@AuthenticationPrincipal AuthPrincipal principal) {
        return ApiResponse.ok(service.delete(principal.userId()));
    }

    @PostMapping("/test")
    public ApiResponse<LlmTestResult> test(@AuthenticationPrincipal AuthPrincipal principal,
                                           @RequestBody LlmConfigUpdate update) {
        return ApiResponse.ok(service.test(principal.userId(), update));
    }
}
