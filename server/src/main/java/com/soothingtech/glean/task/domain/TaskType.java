package com.soothingtech.glean.task.domain;

/** 任务类型：接口用 code，数据库存 db（中文），与 docs/contract/enums.json 保持一致。 */
public enum TaskType {

    PICKUP("取件"),
    PAYMENT("缴费"),
    BOOKING("预约"),
    RETURN("归还"),
    APPOINTMENT("约定");

    private final String db;

    TaskType(String db) {
        this.db = db;
    }

    public String code() {
        return name();
    }

    public String db() {
        return db;
    }

    public static TaskType fromDb(String db) {
        if (db == null || db.isBlank()) {
            return null;
        }
        for (TaskType type : values()) {
            if (type.db.equals(db)) {
                return type;
            }
        }
        throw new IllegalArgumentException("未知任务类型: " + db);
    }
}
