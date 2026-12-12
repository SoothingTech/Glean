package com.soothingtech.glean.task.triage;

/**
 * 分流拦截原因编码常量（落库到 {@code task.evidence.triageReasons}，前端映射为人话标签）。
 */
public final class TriageReasons {

    public static final String TIME_DEFAULTED = "TIME_DEFAULTED";
    public static final String TIME_MISSING = "TIME_MISSING";
    public static final String TIME_VAGUE = "TIME_VAGUE";
    public static final String LOW_CONFIDENCE = "LOW_CONFIDENCE";
    public static final String TITLE_UNRECOGNIZED = "TITLE_UNRECOGNIZED";
    public static final String PLACE_AMBIGUOUS = "PLACE_AMBIGUOUS";
    public static final String CONFLICT = "CONFLICT";
    public static final String MODE_MANUAL = "MODE_MANUAL";
    public static final String MERGED_ENRICHED = "MERGED_ENRICHED";

    private TriageReasons() {
    }
}
