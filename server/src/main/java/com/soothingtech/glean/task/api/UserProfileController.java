package com.soothingtech.glean.task.api;

import com.soothingtech.glean.account.token.AuthPrincipal;
import com.soothingtech.glean.common.ApiResponse;
import com.soothingtech.glean.task.app.UserProfileService;
import com.soothingtech.glean.task.profile.UserProfileUpdate;
import com.soothingtech.glean.task.profile.UserProfileView;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * 用户信息库（权限控制页）。
 *
 * <p>按用户保存在本机；只有大模型启用后才允许打开。
 */
@RestController
@RequestMapping("/api/v1/profile")
public class UserProfileController {

    private final UserProfileService service;

    public UserProfileController(UserProfileService service) {
        this.service = service;
    }

    @GetMapping
    public ApiResponse<UserProfileView> current(@AuthenticationPrincipal AuthPrincipal principal) {
        return ApiResponse.ok(service.view(principal.userId()));
    }

    @PutMapping
    public ApiResponse<UserProfileView> save(@AuthenticationPrincipal AuthPrincipal principal,
                                             @RequestBody UserProfileUpdate update) {
        return ApiResponse.ok(service.save(principal.userId(), update));
    }

    @DeleteMapping
    public ApiResponse<UserProfileView> delete(@AuthenticationPrincipal AuthPrincipal principal) {
        return ApiResponse.ok(service.delete(principal.userId()));
    }
}
