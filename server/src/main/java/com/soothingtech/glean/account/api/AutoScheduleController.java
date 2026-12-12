package com.soothingtech.glean.account.api;

import com.soothingtech.glean.account.api.dto.AutoScheduleView;
import com.soothingtech.glean.account.api.dto.UpdateAutoScheduleRequest;
import com.soothingtech.glean.account.app.ConsentService;
import com.soothingtech.glean.account.token.AuthPrincipal;
import com.soothingtech.glean.common.ApiResponse;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * 自动入程档位端点：与权限控制页共用 {@code consent.scope.autoScheduleMode}。
 * 收件箱顶部浮层与权限控制页均读写此处，保证两页实时一致。
 */
@RestController
@RequestMapping("/api/v1/consent/auto-schedule")
public class AutoScheduleController {

    private final ConsentService consentService;

    public AutoScheduleController(ConsentService consentService) {
        this.consentService = consentService;
    }

    @GetMapping
    public ApiResponse<AutoScheduleView> current(@AuthenticationPrincipal AuthPrincipal principal) {
        return ApiResponse.ok(consentService.autoScheduleView(principal.userId()));
    }

    @PutMapping
    public ApiResponse<AutoScheduleView> update(
            @AuthenticationPrincipal AuthPrincipal principal,
            @RequestBody UpdateAutoScheduleRequest request) {
        return ApiResponse.ok(consentService.updateAutoScheduleMode(principal.userId(), request.toMode()));
    }
}
