package com.soothingtech.glean.ingest.api.dto;

import com.soothingtech.glean.ingest.facade.MessageFragment;

import java.util.List;

public record FragmentPageView(
        List<MessageFragment> items,
        String nextCursor
) {
}
