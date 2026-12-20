package com.company.migrator.spi.model;

import lombok.Data;

@Data
public class ColumnMeta {
    private String name;
    private String nativeType;
    private int jdbcType;
    private CanonicalType canonicalType;
    private int length;
    private int charLength;
    private String charUsed; // B (BYTE) or C (CHAR) for Oracle
    private int precision;
    private int scale;
    private boolean nullable;
    private boolean primaryKey;
    private boolean autoIncrement;
    private String defaultValue;
    private String comment;
}
