package com.company.migrator.spi.model;

import lombok.AllArgsConstructor;
import lombok.Data;
import lombok.NoArgsConstructor;

@Data
@NoArgsConstructor
@AllArgsConstructor
public class TableSummary {
    private String schema;
    private String tableName;
    private String tableType;
    private String comment;
    private Long estimatedRows;
}
