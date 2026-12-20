package com.company.migrator.spi.model;

import java.util.LinkedHashMap;
import java.util.Map;
import lombok.Data;

@Data
public class ShardSpec {
    private int shardIndex;
    private String strategy; // ORACLE_ROWID / PK_RANGE / SINGLE_STREAM
    private String splitTableAlias;
    private String splitColumn;
    private String lowerBound;
    private String upperBound;
    private boolean includeUpper;
    private Map<String, Object> extra = new LinkedHashMap<String, Object>();
}
