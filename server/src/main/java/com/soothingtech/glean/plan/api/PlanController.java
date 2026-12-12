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

    /** 单条重新排程：仅调整该条方案到下一个可用空闲时段，不干扰其他日程 */
    @PostMapping("/{id}/replan")
    public ApiResponse<PlanView> replanOne(@AuthenticationPrincipal AuthPrincipal principal,
                                           @PathVariable("id") java.util.UUID id) {
        return ApiResponse.ok(service.replanSingle(principal.userId(), id));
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

    /**
     * 严格解析 If-Match（评审 I6）：接受 `3` / `"3"` / `W/"3"`，其余一律 400。
     *
     * <p>不能用「剔掉非数字」的宽松写法：`W/"abc"` 会被剔成空串从而静默跳过版本校验。
     */
    private static Integer parseVersion(String ifMatch) {
        if (ifMatch == null || ifMatch.isBlank()) {
            return null;
        }
        String value = ifMatch.trim();
        if (value.startsWith("W/") || value.startsWith("w/")) {
            value = value.substring(2).trim();
        }
        if (value.length() >= 2 && value.startsWith("\"") && value.endsWith("\"")) {
            value = value.substring(1, value.length() - 1);
        }
        if (!value.matches("\\d{1,9}")) {
            throw new com.soothingtech.glean.common.BizException(
                    com.soothingtech.glean.common.ErrorCodes.BAD_REQUEST, 400,
                    "If-Match 需为版本号，例如 \"3\" 或 W/\"3\"");
        }
        return Integer.valueOf(value);
    }

    @GetMapping
    public ApiResponse<List<PlanView>> range(@AuthenticationPrincipal AuthPrincipal principal,
                                             @RequestParam("from") String from,
                                             @RequestParam("to") String to) {
        return ApiResponse.ok(service.range(principal.userId(), from, to));
    }
}
