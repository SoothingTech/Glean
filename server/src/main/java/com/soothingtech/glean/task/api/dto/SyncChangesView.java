package com.soothingtech.glean.task.api.dto;

import java.time.OffsetDateTime;
import java.util.List;

/**
 * 增量变更集响应（5.7.3.7）：游标分页，`nextCursor` 为空表示没有更多。
 *
 * @param serverTs 服务端时间，便于客户端校准（不作为游标）
 */
public record SyncChangesView(
        List<SyncChangeView> items,
        String nextCursor,
        OffsetDateTime serverTs
) {
}
