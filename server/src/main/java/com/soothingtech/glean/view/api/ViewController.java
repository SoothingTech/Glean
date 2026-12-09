package com.soothingtech.glean.view.api;

import com.soothingtech.glean.account.token.AuthPrincipal;
import com.soothingtech.glean.common.ApiResponse;
import com.soothingtech.glean.view.api.dto.InboxItemView;
import com.soothingtech.glean.view.api.dto.ViewShell;
import com.soothingtech.glean.view.app.InboxProjector;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/** 视图聚合端点（5.7.3.5）。本片只做收件箱投影，全部只读。 */
@RestController
@RequestMapping("/api/v1/views")
public class ViewController {

    private final InboxProjector inboxProjector;

    public ViewController(InboxProjector inboxProjector) {
        this.inboxProjector = inboxProjector;
    }

    @GetMapping("/inbox")
    public ApiResponse<ViewShell<InboxItemView>> inbox(
            @AuthenticationPrincipal AuthPrincipal principal,
            @RequestParam(value = "status", required = false) String status,
            @RequestParam(value = "limit", required = false) Integer limit) {
        return ApiResponse.ok(inboxProjector.inbox(principal.userId(), status, limit));
    }
}
