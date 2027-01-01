package com.company.migrator.common;

public final class ErrorCode {
    private ErrorCode() {}

    public static final int INVALID_PARAM = 40001;
    public static final int DSL_INVALID = 40002;
    public static final int NOT_FOUND = 40401;
    public static final int VERSION_CONFLICT = 40901;
    public static final int DATASOURCE_CONN_ERR = 50010;
    public static final int DRIVER_LOAD_ERR = 50020;
    public static final int DAG_CYCLE_ERR = 50030;
    public static final int ENGINE_ERR = 50040;
    public static final int INTERNAL_ERR = 50000;
}
