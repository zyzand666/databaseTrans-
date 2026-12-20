package com.company.migrator.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import java.time.LocalDateTime;
import lombok.Data;

@Data
@TableName("migzyz_ddl_history")
public class MigDdlHistory {
    @TableId(type = IdType.ASSIGN_ID)
    private Long id;
    private Long projectId;
    private String sourceTable;
    private String targetTable;
    private String ddlType;
    private String ddlSql;
    private String status;
    private String errorMsg;
    private String clientIp;
    private LocalDateTime executedAt;
}
