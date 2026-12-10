package com.soothingtech.glean.view.api;

import com.soothingtech.glean.common.ApiResponse;
import com.soothingtech.glean.view.api.dto.ClientConfigView;
import com.soothingtech.glean.view.app.ClientConfigService;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * 客户端配置与特性开关（5.9 / 5.7.3.7）。
 *
 * <p>归属视图聚合（文档明确）；需要登录，但**不查同意级别**——它只是能力与上限，
 * 不含用户数据。
 */
@RestController
@RequestMapping("/api/v1/config")
public class ClientConfigController {

    private final ClientConfigService service;

    public ClientConfigController(ClientConfigService service) {
        this.service = service;
    }

    @GetMapping("/client")
    public ApiResponse<ClientConfigView> client() {
        return ApiResponse.ok(service.current());
    }
}
