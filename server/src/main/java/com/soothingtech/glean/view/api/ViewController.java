package com.soothingtech.glean.view.api;

import com.soothingtech.glean.account.token.AuthPrincipal;
import com.soothingtech.glean.common.ApiResponse;
import com.soothingtech.glean.view.api.dto.CalendarItemView;
import com.soothingtech.glean.view.api.dto.InboxItemView;
import com.soothingtech.glean.view.api.dto.ViewShell;
import com.soothingtech.glean.view.app.CalendarProjector;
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
    private final CalendarProjector calendarProjector;

    public ViewController(InboxProjector inboxProjector, CalendarProjector calendarProjector) {
        this.inboxProjector = inboxProjector;
        this.calendarProjector = calendarProjector;
    }

    @GetMapping("/inbox")
    public ApiResponse<ViewShell<InboxItemView>> inbox(
            @AuthenticationPrincipal AuthPrincipal principal,
            @RequestParam(value = "status", required = false) String status,
            @RequestParam(value = "limit", required = false) Integer limit) {
        return ApiResponse.ok(inboxProjector.inbox(principal.userId(), status, limit));
    }

    /** 日历投影：区间为左闭右开，时间参数为 ISO-8601 */
    @GetMapping("/calendar")
    public ApiResponse<ViewShell<CalendarItemView>> calendar(
            @AuthenticationPrincipal AuthPrincipal principal,
            @RequestParam("from") String from,
            @RequestParam("to") String to) {
        return ApiResponse.ok(calendarProjector.calendar(principal.userId(), from, to));
    }
}