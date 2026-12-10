package com.soothingtech.glean.task.app;

import com.soothingtech.glean.account.domain.ConsentLevel;
import com.soothingtech.glean.account.facade.ConsentFacade;
import com.soothingtech.glean.common.Times;
import com.soothingtech.glean.task.domain.Task;
import com.soothingtech.glean.task.domain.TaskRepository;
import com.soothingtech.glean.task.domain.TaskStatus;
import org.springframework.data.domain.PageRequest;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;
import java.util.UUID;

/**
 * 任务 CSV 导出（5.7.3.7）。
 *
 * <p><b>列顺序冻结</b>：`id,taskId,title,type,status,deadline,placeId,confidence,updatedAt`；
 * `type`/`status` 导出的是 {@code code}（如 `PICKUP`/`CONFIRMED`），中文展示文案不进导出契约。
 *
 * <p><b>`id` 与 `taskId` 的口径</b>：文档冻结的表头里两列都存在（源自视图行的行 id 与任务 id）。
 * 任务导出没有独立的行 id，两列**同值**（都写任务 id）；保留 `taskId` 是为了让按表头名解析的
 * 导出脚本与视图导出共用一套列名。
 */
@Service
public class TaskExportService {

    /** 导出上限：防止一次拉全表 */
    static final int MAX_ROWS = 5000;
    static final int DEFAULT_ROWS = 1000;

    private static final String HEADER = "id,taskId,title,type,status,deadline,placeId,confidence,updatedAt";

    private final TaskRepository taskRepository;
    private final ConsentFacade consentFacade;

    public TaskExportService(TaskRepository taskRepository, ConsentFacade consentFacade) {
        this.taskRepository = taskRepository;
        this.consentFacade = consentFacade;
    }

    /** @param status 可选，按状态精确过滤（接口用 code，如 CONFIRMED） */
    public String exportCsv(UUID userId, String status, Integer limit) {
        return exportCsv(userId, status, limit, true);
    }

    /**
     * @param withBom 是否输出 UTF-8 BOM。Excel 需要 BOM 才能正确识别中文；
     *                脚本解析（Python csv / pandas）建议 `?bom=false`，否则首列名会带 \uFEFF
     */
    @Transactional(readOnly = true)
    public String exportCsv(UUID userId, String status, Integer limit, boolean withBom) {
        consentFacade.atLeast(userId, ConsentLevel.L1);
        // 与 /tasks 语义一致：null 或 <=0 都取默认值；超上限封顶
        int size = limit == null || limit <= 0 ? DEFAULT_ROWS : Math.min(MAX_ROWS, limit);
        TaskStatus statusFilter = status == null || status.isBlank() ? null : requireStatus(status);
        // 排序带 id 次级键：同毫秒创建的记录顺序稳定，导出可复现
        PageRequest page = PageRequest.of(0, size,
                org.springframework.data.domain.Sort.by(
                        org.springframework.data.domain.Sort.Order.desc("createdAt"),
                        org.springframework.data.domain.Sort.Order.desc("id")));
        org.springframework.data.jpa.domain.Specification<Task> spec = (root, query, cb) -> {
            java.util.List<jakarta.persistence.criteria.Predicate> predicates = new java.util.ArrayList<>();
            predicates.add(cb.equal(root.get("userId"), userId));
            if (statusFilter != null) {
                predicates.add(cb.equal(root.get("status"), statusFilter));
            }
            return cb.and(predicates.toArray(jakarta.persistence.criteria.Predicate[]::new));
        };
        List<Task> tasks = taskRepository.findAll(spec, page).getContent();

        StringBuilder csv = new StringBuilder();
        if (withBom) {
            csv.append('\uFEFF');
        }
        csv.append(HEADER).append("\r\n");
        for (Task task : tasks) {
            csv.append(escape(task.getId().toString())).append(',')
                    .append(escape(task.getId().toString())).append(',')
                    .append(escape(task.getTitle())).append(',')
                    .append(escape(task.getType() == null ? "" : task.getType().code())).append(',')
                    .append(escape(task.getStatus().code())).append(',')
                    .append(escape(task.getDeadline() == null ? "" : Times.of(task.getDeadline()).toString())).append(',')
                    .append(escape(task.getPlaceId() == null ? "" : task.getPlaceId().toString())).append(',')
                    .append(escape(task.getConfidence() == null ? "" : task.getConfidence().toPlainString())).append(',')
                    .append(escape(task.getUpdatedAt() == null ? "" : Times.of(task.getUpdatedAt()).toString()))
                    .append("\r\n");
        }
        return csv.toString();
    }

    private static TaskStatus requireStatus(String raw) {
        TaskStatus status = TaskStatus.fromCode(raw.trim());
        if (status == null) {
            // 与 /tasks?status=BOGUS 保持一致：参数非法走公共段 E9001，不用任务段的 E2003
            throw new com.soothingtech.glean.common.BizException(
                    com.soothingtech.glean.common.ErrorCodes.BAD_REQUEST, 400,
                    "未知的任务状态：" + raw);
        }
        return status;
    }

    /**
     * RFC 4180 转义 + CSV 公式注入防护。
     *
     * <p>以 `=` `+` `-` `@` `\t` `\r` 开头的单元格会被 Excel/WPS 当公式执行（OWASP CSV Injection），
     * 这里统一前置单引号 `'`，再按需加双引号包裹。
     */
    private static String escape(String value) {
        if (value == null || value.isEmpty()) {
            return "";
        }
        String safe = needsFormulaGuard(value) ? "'" + value : value;
        boolean needQuote = safe.indexOf(',') >= 0 || safe.indexOf('"') >= 0
                || safe.indexOf('\n') >= 0 || safe.indexOf('\r') >= 0;
        String escaped = safe.replace("\"", "\"\"");
        return needQuote ? "\"" + escaped + "\"" : escaped;
    }

    private static boolean needsFormulaGuard(String value) {
        char first = value.charAt(0);
        return first == '=' || first == '+' || first == '-' || first == '@'
                || first == '\t' || first == '\r';
    }
}