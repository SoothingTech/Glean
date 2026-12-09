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
    @Transactional(readOnly = true)
    public String exportCsv(UUID userId, String status, Integer limit) {
        consentFacade.atLeast(userId, ConsentLevel.L1);
        int size = limit == null ? DEFAULT_ROWS : Math.max(1, Math.min(MAX_ROWS, limit));
        PageRequest page = PageRequest.of(0, size);
        List<Task> tasks = status == null || status.isBlank()
                ? taskRepository.findByUserIdOrderByCreatedAtDesc(userId, page)
                : taskRepository.findByUserIdAndStatusOrderByCreatedAtDesc(
                        userId, requireStatus(status), page);

        StringBuilder csv = new StringBuilder("\uFEFF").append(HEADER).append("\r\n");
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
            throw new com.soothingtech.glean.common.BizException(
                    com.soothingtech.glean.common.ErrorCodes.TASK_VALIDATION_FAILED, 400,
                    "未知的任务状态：" + raw);
        }
        return status;
    }

    /** RFC 4180：含逗号、引号、换行的字段用双引号包裹，内部引号翻倍 */
    private static String escape(String value) {
        if (value == null || value.isEmpty()) {
            return "";
        }
        boolean needQuote = value.indexOf(',') >= 0 || value.indexOf('"') >= 0
                || value.indexOf('\n') >= 0 || value.indexOf('\r') >= 0;
        String escaped = value.replace("\"", "\"\"");
        return needQuote ? "\"" + escaped + "\"" : escaped;
    }
}
