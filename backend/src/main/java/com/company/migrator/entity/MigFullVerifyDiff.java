package com.company.migrator.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import java.time.LocalDateTime;
import lombok.Data;

@Data
@TableName("migzyz_full_verify_diff")
public class MigFullVerifyDiff {
    @TableId(type = IdType.ASSIGN_ID)
    private Long id;
    private Long runId;
    private Long tableRunId;
    private Long batchId;
    private String targetTable;
    private String pkValue;
    private String diffType;
    private Integer diffColsCount;
    private String diffFieldsJson;
    private String fixStatus;
    private LocalDateTime createdAt;
}
