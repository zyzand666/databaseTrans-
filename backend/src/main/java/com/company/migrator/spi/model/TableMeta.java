package com.company.migrator.spi.model;

import java.util.ArrayList;
import java.util.List;
import lombok.Data;

@Data
public class TableMeta {
    private String schema;
    private String tableName;
    private String comment;
    private Long estimatedRows;
    private List<ColumnMeta> columns = new ArrayList<ColumnMeta>();
    private List<String> primaryKeys = new ArrayList<String>();
    private SequenceMeta autoIncrementSequence;
}
