package com.soothingtech.glean.view.api;

import com.soothingtech.glean.account.facade.ConsentFacade;
import com.soothingtech.glean.account.domain.ConsentLevel;
import com.soothingtech.glean.account.token.AuthPrincipal;
import com.soothingtech.glean.common.ApiResponse;
import com.soothingtech.glean.view.api.dto.CalendarItemView;
import com.soothingtech.glean.view.api.dto.InboxHistoryItemView;
import com.soothingtech.glean.view.api.dto.InboxItemView;
import com.soothingtech.glean.view.api.dto.ViewShell;
import com.soothingtech.glean.view.app.CalendarProjector;
import com.soothingtech.glean.view.app.InboxHistoryProjector;
import com.soothingtech.glean.view.app.InboxProjector;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.UUID;

/**
 * 视图聚合端点（5.7.3.7）。全部只读。
 *
 * <p>授权门禁按 {@code ConsentFacade} 的契约在<b>入口处</b>统一校验：
 * 读侧同样需要 L1，与 {@code /api/v1/tasks} 保持一致，避免出现绕过任务中心门禁的读取路径。
 */
@RestController
@RequestMapping("/api/v1/views")
public class ViewController {

    private final InboxProjector inboxProjector;
    private final InboxHistoryProjector inboxHistoryProjector;
    private final CalendarProjector calendarProjector;
    private final ConsentFacade consentFacade;

    public ViewController(InboxProjector inboxProjector,
                          InboxHistoryProjector inboxHistoryProjector,
                          CalendarProjector calendarProjector,
                          ConsentFacade consentFacade) {
        this.inboxProjector = inboxProjector;
        this.inboxHistoryProjector = inboxHistoryProjector;
        this.calendarProjector = calendarProjector;
        this.consentFacade = consentFacade;
    }

    @GetMapping("/inbox")
    public ApiResponse<ViewShell<InboxItemView>> inbox(
            @AuthenticationPrincipal AuthPrincipal principal,
            @RequestParam(value = "status", required = false) String status,
            @RequestParam(value = "limit", required = false) Integer limit) {
        requireReadable(principal.userId());
        return ApiResponse.ok(inboxProjector.inbox(principal.userId(), status, limit));
    }

    /** 收件箱历史记录：kind=AUTO（最近自动入程）或 HANDLED（7 天内已确认/已忽略） */
    @GetMapping("/inbox/history")
    public ApiResponse<ViewShell<InboxHistoryItemView>> inboxHistory(
            @AuthenticationPrincipal AuthPrincipal principal,
            @RequestParam(value = "kind", required = false) String kind,
            @RequestParam(value = "days", required = false) Integer days,
            @RequestParam(value = "limit", required = false) Integer limit) {
        requireReadable(principal.userId());
        return ApiResponse.ok(inboxHistoryProjector.history(principal.userId(), kind, days, limit));
    }

    /** 日历投影：区间为左闭右开，时间参数为 ISO-8601 */
    @GetMapping("/calendar")
    public ApiResponse<ViewShell<CalendarItemView>> calendar(
            @AuthenticationPrincipal AuthPrincipal principal,
            @RequestParam("from") String from,
            @RequestParam("to") String to) {
        requireReadable(principal.userId());
        return ApiResponse.ok(calendarProjector.calendar(principal.userId(), from, to));
    }

    private void requireReadable(UUID userId) {
        consentFacade.atLeast(userId, ConsentLevel.L1);
    }
}
