package com.company.migrator.spi.model;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

public class RowSchema {
    private final List<String> columnNames;
    private final List<CanonicalType> columnTypes;
    private final Map<String, Integer> nameToIndex;
    private final boolean hasAliasedColumns;
    private final int[] pkIndexes;

    public RowSchema(List<String> columnNames, List<CanonicalType> columnTypes) {
        this(columnNames, columnTypes, null);
    }

    public RowSchema(List<String> columnNames, List<CanonicalType> columnTypes, List<String> pkColumnAliases) {
        this.columnNames = Collections.unmodifiableList(new ArrayList<String>(columnNames));
        this.columnTypes = Collections.unmodifiableList(new ArrayList<CanonicalType>(columnTypes));
        Map<String, Integer> map = new HashMap<String, Integer>();
        boolean aliased = false;
        for (int i = 0; i < columnNames.size(); i++) {
            String col = columnNames.get(i);
            map.put(col.toLowerCase(), i);
            int dot = col.lastIndexOf('.');
            if (dot > 0 && dot < col.length() - 1) {
                aliased = true;
                String shortName = col.substring(dot + 1).toLowerCase();
                if (!map.containsKey(shortName)) {
                    map.put(shortName, i);
                }
            }
        }
        this.nameToIndex = Collections.unmodifiableMap(map);
        this.hasAliasedColumns = aliased;
        if (pkColumnAliases != null && !pkColumnAliases.isEmpty()) {
            List<Integer> resolved = new ArrayList<Integer>(pkColumnAliases.size());
            for (String alias : pkColumnAliases) {
                if (alias != null) {
                    Integer idx = map.get(alias.trim().toLowerCase());
                    if (idx != null) {
                        resolved.add(idx);
                    }
                }
            }
            int[] arr = new int[resolved.size()];
            for (int i = 0; i < resolved.size(); i++) {
                arr[i] = resolved.get(i);
            }
            this.pkIndexes = arr;
        } else {
            this.pkIndexes = new int[0];
        }
    }

    public int[] getPkIndexes() {
        return pkIndexes;
    }

    public String extractSourcePk(RowData row) {
        if (row == null) {
            return null;
        }
        if (row.getSourcePk() != null) {
            return row.getSourcePk();
        }
        if (pkIndexes.length == 0) {
            return null;
        }
        if (pkIndexes.length == 1) {
            Object v = row.get(pkIndexes[0]);
            return String.valueOf(v);
        }
        StringBuilder sb = new StringBuilder(32);
        for (int k = 0; k < pkIndexes.length; k++) {
            if (k > 0) sb.append('|');
            sb.append(row.get(pkIndexes[k]));
        }
        return sb.toString();
    }

    public int size() {
        return columnNames.size();
    }

    public List<String> getColumnNames() {
        return columnNames;
    }

    public List<CanonicalType> getColumnTypes() {
        return columnTypes;
    }

    public Integer indexOf(String name) {
        if (name == null) {
            return null;
        }
        String key = name.trim().toLowerCase();
        Integer idx = nameToIndex.get(key);
        if (idx == null && !hasAliasedColumns) {
            int dot = key.indexOf('.');
            if (dot > 0 && dot < key.length() - 1) {
                idx = nameToIndex.get(key.substring(dot + 1));
            }
        }
        return idx;
    }
}
