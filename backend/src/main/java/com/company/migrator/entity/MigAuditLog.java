package com.company.migrator.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableField;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import java.time.LocalDateTime;
import lombok.Data;

@Data
@TableName("migzyz_audit_log")
public class MigAuditLog {
    @TableId(type = IdType.ASSIGN_ID)
    private Long id;
    private String clientIp;
    @TableField(exist = false)
    private String operatorName;
    private String module;
    private String action;
    private String resourceName;
    private Long projectId;
    private String detailText;
    private String status;
    private String errorMsg;
    private LocalDateTime createdAt;
}
