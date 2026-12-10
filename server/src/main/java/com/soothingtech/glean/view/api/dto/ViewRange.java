package com.soothingtech.glean.view.api.dto;

/** 视图实际计算所用的区间（服务端归一后的时区），供客户端画表头与自查。 */
public record ViewRange(
        String from,
        String to
) {
}
