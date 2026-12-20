package com.company.migrator.spi.model;

import java.util.Map;
import lombok.Data;
import lombok.NoArgsConstructor;

@Data
@NoArgsConstructor
public class TargetRow {
    private String sourcePk;
    private Map<String, Object> sourceRowSnapshot;
    private transient RowData lazySourceRow;
    private transient RowSchema lazySourceSchema;
    private Object[] values;

    public TargetRow(String sourcePk, Map<String, Object> sourceRowSnapshot, Object[] values) {
        this.sourcePk = sourcePk;
        this.sourceRowSnapshot = sourceRowSnapshot;
        this.values = values;
    }

    public TargetRow(String sourcePk, RowData lazySourceRow, RowSchema lazySourceSchema, Object[] values) {
        this.sourcePk = sourcePk;
        this.lazySourceRow = lazySourceRow;
        this.lazySourceSchema = lazySourceSchema;
        this.values = values;
    }

    public String getSourcePk() {
        if (sourcePk == null && lazySourceRow != null && lazySourceSchema != null) {
            sourcePk = lazySourceSchema.extractSourcePk(lazySourceRow);
        }
        return sourcePk;
    }

    public Map<String, Object> getSourceRowSnapshot() {
        if (sourceRowSnapshot == null && lazySourceRow != null && lazySourceSchema != null) {
            sourceRowSnapshot = lazySourceRow.toMap(lazySourceSchema);
        }
        return sourceRowSnapshot;
    }
}
