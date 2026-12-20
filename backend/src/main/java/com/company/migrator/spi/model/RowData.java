package com.company.migrator.spi.model;

import java.util.LinkedHashMap;
import java.util.Map;

public class RowData {
    private final Object[] values;
    private String sourcePk;
    private String sourceRowId;

    public RowData(int columnCount) {
        this.values = new Object[columnCount];
    }

    public RowData(Object[] values) {
        this.values = values;
    }

    public Object[] getValues() {
        return values;
    }

    public Object get(int index) {
        return values[index];
    }

    public void set(int index, Object value) {
        values[index] = value;
    }

    public String getSourcePk() {
        return sourcePk;
    }

    public void setSourcePk(String sourcePk) {
        this.sourcePk = sourcePk;
    }

    public String getSourceRowId() {
        return sourceRowId;
    }

    public void setSourceRowId(String sourceRowId) {
        this.sourceRowId = sourceRowId;
    }

    public Map<String, Object> toMap(RowSchema schema) {
        Map<String, Object> map = new LinkedHashMap<String, Object>();
        for (int i = 0; i < schema.size() && i < values.length; i++) {
            map.put(schema.getColumnNames().get(i), values[i]);
        }
        return map;
    }
}
