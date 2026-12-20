package com.company.migrator.spi.model;

import lombok.Data;

@Data
public class SourceSplitRequest {
    private String schema;
    private String table;
    private String alias;
    private String splitColumn;
    private String preferredStrategy; // AUTO / ORACLE_ROWID / PK_RANGE / SINGLE_STREAM
    private int shardCount;
    private String whereClause;
}
