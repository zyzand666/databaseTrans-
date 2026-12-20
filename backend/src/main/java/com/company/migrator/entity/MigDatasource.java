package com.company.migrator.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableLogic;
import com.baomidou.mybatisplus.annotation.TableName;
import java.time.LocalDateTime;
import lombok.Data;

@Data
@TableName("migzyz_datasource")
public class MigDatasource {
    @TableId(type = IdType.ASSIGN_ID)
    private Long id;
    private String name;
    private String role;
    private String dbType;
    private String host;
    private Integer port;
    private String databaseName;
    private String defaultSchema;
    private String jdbcUrl;
    private String driverClass;
    private String driverJar;
    private String username;
    private String passwordEnc;
    private String extParamsJson;
    private String lastTestStatus;
    private LocalDateTime lastTestTime;
    private String remark;
    private String createdBy;
    private LocalDateTime createdAt;
    private LocalDateTime updatedAt;
    @TableLogic
    private Integer deleted;
}
