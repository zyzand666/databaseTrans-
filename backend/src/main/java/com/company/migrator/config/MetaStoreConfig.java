package com.company.migrator.config;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import lombok.Data;

/**
 * 持久化于 ${migrator.work-dir}/meta-store.json 的系统管控库连接配置。
 * 支持默认内嵌 H2，也支持外部 DM8 / openGauss / PostgreSQL / MySQL / Oracle。
 */
@Data
@JsonIgnoreProperties(ignoreUnknown = true)
public class MetaStoreConfig {
    /** EMBEDDED_H2 | EXTERNAL_DB */
    private String storageType = "EMBEDDED_H2";
    /** H2 | DM8 | OPENGAUSS | POSTGRESQL | MYSQL | ORACLE */
    private String dbType = "H2";
    private String host;
    private Integer port;
    private String databaseName;
    private String schema;
    private String jdbcUrl;
    private String driverClass;
    private String driverJar;
    private String username;
    /** 明文密码仅用于前端提交，落盘时清空并写入 passwordEnc */
    private String password;
    private String passwordEnc;
    /** 可选：SSH 隧道配置 JSON（与 MigDatasource.extParamsJson 同构） */
    private String extParamsJson;
    private String tablePrefix = "MIGZYZ_";
    private String updatedAt;
}
