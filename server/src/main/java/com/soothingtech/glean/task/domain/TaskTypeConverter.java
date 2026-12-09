package com.soothingtech.glean.task.domain;

import jakarta.persistence.AttributeConverter;
import jakarta.persistence.Converter;

/** TaskType 与数据库中文值互转（落库按 db，接口一律 code）。 */
@Converter
public class TaskTypeConverter implements AttributeConverter<TaskType, String> {

    @Override
    public String convertToDatabaseColumn(TaskType attribute) {
        return attribute == null ? null : attribute.db();
    }

    @Override
    public TaskType convertToEntityAttribute(String dbData) {
        return dbData == null ? null : TaskType.fromDb(dbData);
    }
}
