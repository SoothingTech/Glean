package com.soothingtech.glean.plan.api;

import com.soothingtech.glean.account.token.AuthPrincipal;
import com.soothingtech.glean.plan.api.dto.PlanView;
import com.soothingtech.glean.plan.app.PlanService;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.List;

/**
 * 日历导出（5.7.3.7 的 `/api/v1/export/plans.ics`）。
 *
 * <p>文档把它归在视图聚合模块，但数据源就是 plan 表，先随排程模块落地；
 * 视图模块合入后可整体迁移，接口形状不变。
 *
 * <p>契约：`UID` 用 `plan.id`，重复导出幂等（客户端不会出现重复日程）。
 */
@RestController
@RequestMapping("/api/v1/export")
public class PlanExportController {

    private static final DateTimeFormatter ICS_TIME =
            DateTimeFormatter.ofPattern("yyyyMMdd'T'HHmmss'Z'");
    private static final String CRLF = "\r\n";

    private final PlanService planService;

    public PlanExportController(PlanService planService) {
        this.planService = planService;
    }

    /** 导出区间内的当前方案为 ICS；range 默认未来 30 天 */
    @GetMapping(value = "/plans.ics", produces = "text/calendar;charset=UTF-8")
    public ResponseEntity<String> exportPlans(@AuthenticationPrincipal AuthPrincipal principal,
                                              @RequestParam(value = "from", required = false) String from,
                                              @RequestParam(value = "to", required = false) String to) {
        OffsetDateTime now = OffsetDateTime.now();
        String fromRaw = from == null || from.isBlank() ? now.toString() : from;
        String toRaw = to == null || to.isBlank() ? now.plusDays(30).toString() : to;
        List<PlanView> plans = planService.range(principal.userId(), fromRaw, toRaw);

        StringBuilder ics = new StringBuilder();
        ics.append("BEGIN:VCALENDAR").append(CRLF)
                .append("VERSION:2.0").append(CRLF)
                .append("PRODID:-//Glean//Plans//CN").append(CRLF)
                .append("CALSCALE:GREGORIAN").append(CRLF);
        for (PlanView plan : plans) {
            appendEvent(ics, plan);
        }
        ics.append("END:VCALENDAR").append(CRLF);

        return ResponseEntity.ok()
                .header(HttpHeaders.CONTENT_DISPOSITION, "attachment; filename=\"plans.ics\"")
                .contentType(MediaType.parseMediaType("text/calendar;charset=UTF-8"))
                .body(ics.toString());
    }

    private static void appendEvent(StringBuilder ics, PlanView plan) {
        ics.append("BEGIN:VEVENT").append(CRLF)
                .append("UID:").append(plan.id()).append(CRLF)
                .append("DTSTAMP:").append(nowUtc()).append(CRLF)
                .append("DTSTART:").append(utc(plan.start())).append(CRLF)
                .append("DTEND:").append(utc(plan.end())).append(CRLF)
                .append("SUMMARY:").append(escape(plan.title() == null ? "未命名任务" : plan.title())).append(CRLF);
        if (plan.reason() != null && !plan.reason().isBlank()) {
            ics.append("DESCRIPTION:").append(escape(plan.reason())).append(CRLF);
        }
        ics.append("END:VEVENT").append(CRLF);
    }

    private static String utc(OffsetDateTime time) {
        return time.withOffsetSameInstant(ZoneOffset.UTC).format(ICS_TIME);
    }

    private static String nowUtc() {
        return OffsetDateTime.now(ZoneOffset.UTC).format(ICS_TIME);
    }

    /** RFC 5545：逗号、分号、反斜杠与换行需要转义 */
    private static String escape(String text) {
        return text.replace("\\", "\\\\")
                .replace(";", "\\;")
                .replace(",", "\\,")
                .replace("\r\n", "\\n")
                .replace("\n", "\\n");
    }
}