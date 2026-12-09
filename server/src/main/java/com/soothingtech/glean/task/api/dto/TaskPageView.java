package com.soothingtech.glean.task.api.dto;

import java.util.List;

/** 任务列表分页外壳；游标分页留到后续切片。 */
public record TaskPageView(
        List<TaskView> items,
        String nextCursor
) {
}
