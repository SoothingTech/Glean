package com.soothingtech.glean.remind.api;

import com.soothingtech.glean.account.token.AuthPrincipal;
import com.soothingtech.glean.common.ApiResponse;
import com.soothingtech.glean.remind.api.dto.ReminderView;
import com.soothingtech.glean.remind.app.ReminderService;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;
import java.util.UUID;

/** 提醒接口（5.7.3.6）。本片：查询与确认回执，投递通道留给后续切片。 */
@RestController
@RequestMapping("/api/v1/reminders")
public class ReminderController {

    private final ReminderService service;

    public ReminderController(ReminderService service) {
        this.service = service;
    }

    @GetMapping
    public ApiResponse<List<ReminderView>> list(
            @AuthenticationPrincipal AuthPrincipal principal,
            @RequestParam(value = "taskId", required = false) UUID taskId,
            @RequestParam(value = "from", required = false) String from,
            @RequestParam(value = "to", required = false) String to) {
        return ApiResponse.ok(service.list(principal.userId(), taskId, from, to));
    }

    /** 断线补发：重连后拉取「已投递但未 ack」的提醒（#49） */
    @GetMapping("/pending")
    public ApiResponse<List<ReminderView>> pending(
            @AuthenticationPrincipal AuthPrincipal principal,
            @RequestParam(value = "since", required = false) String since) {
        return ApiResponse.ok(service.pending(principal.userId(), since));
    }

    /** 延期：客户端传绝对时间 snoozeUntil，取消当前提醒并按新时刻重注册 */
    @PostMapping("/{id}/snooze")
    public ApiResponse<ReminderView> snooze(@AuthenticationPrincipal AuthPrincipal principal,
                                            @PathVariable("id") UUID id,
                                            @RequestParam("snoozeUntil") String snoozeUntil) {
        return ApiResponse.ok(service.snooze(principal.userId(), id, snoozeUntil));
    }

    @PostMapping("/{id}/ack")
    public ApiResponse<ReminderView> ack(@AuthenticationPrincipal AuthPrincipal principal,
                                         @PathVariable("id") UUID id,
                                         @RequestParam(value = "result", required = false) String result) {
        return ApiResponse.ok(service.ack(principal.userId(), id, result));
    }

    /** 全部已读：一键确认当前用户所有已送达待确认提醒 */
    @PostMapping("/ack-all")
    public ApiResponse<java.util.Map<String, Integer>> ackAll(
            @AuthenticationPrincipal AuthPrincipal principal,
            @RequestParam(value = "since", required = false) String since) {
        int count = service.ackAllPending(principal.userId(), since);
        return ApiResponse.ok(java.util.Map.of("ackedCount", count));
    }
}