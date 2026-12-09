package com.soothingtech.glean.plan.api;

import com.soothingtech.glean.account.token.AuthPrincipal;
import com.soothingtech.glean.common.ApiResponse;
import com.soothingtech.glean.plan.api.dto.PlanView;
import com.soothingtech.glean.plan.app.PlanService;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;

/** 排程接口（5.7.3.5）。本片是骨架：重排 + 区间查询，求解器为贪心。 */
@RestController
@RequestMapping("/api/v1/plans")
public class PlanController {

    private final PlanService service;

    public PlanController(PlanService service) {
        this.service = service;
    }

    @PostMapping("/replan")
    public ApiResponse<List<PlanView>> replan(@AuthenticationPrincipal AuthPrincipal principal) {
        return ApiResponse.ok(service.replan(principal.userId()));
    }

    /** 改期：If-Match 携带版本号，冲突返回 E5003 */
    @PostMapping("/{id}/move")
    public ApiResponse<PlanView> move(@AuthenticationPrincipal AuthPrincipal principal,
                                      @PathVariable("id") java.util.UUID id,
                                      @RequestHeader(value = "If-Match", required = false) String ifMatch,
                                      @RequestParam("start") String start,
                                      @RequestParam("end") String end) {
        return ApiResponse.ok(service.move(principal.userId(), id, parseVersion(ifMatch), start, end));
    }

    private static Integer parseVersion(String ifMatch) {
        if (ifMatch == null || ifMatch.isBlank()) {
            return null;
        }
        String digits = ifMatch.replaceAll("[^0-9]", "");
        return digits.isEmpty() ? null : Integer.valueOf(digits);
    }

    @GetMapping
    public ApiResponse<List<PlanView>> range(@AuthenticationPrincipal AuthPrincipal principal,
                                             @RequestParam("from") String from,
                                             @RequestParam("to") String to) {
        return ApiResponse.ok(service.range(principal.userId(), from, to));
    }
}
