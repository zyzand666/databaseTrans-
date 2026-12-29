package com.company.migrator.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import java.time.LocalDateTime;
import lombok.Data;

@Data
@TableName("migzyz_full_verify_run")
public class MigFullVerifyRun {
    @TableId(type = IdType.ASSIGN_ID)
    private Long id;
    private Long projectId;
    private Long batchId;
    private String batchNo;
    private String scopeMode;
    private String status;
    private String yieldOnMigration;
    private String pauseReason;
    private Integer pauseCount;
    private Long pausedDurationMs;
    private String clientIp;
    private Integer tableTotal;
    private Integer tableDone;
    private Integer tablePassed;
    private Integer tableDiff;
    private Integer tableFailed;
    private Long totalSourceRows;
    private Long totalTargetRows;
    private Long checkedRows;
    private Long diffRows;
    private String configJson;
    private String errorMsg;
    private LocalDateTime startTime;
    private LocalDateTime endTime;
    private LocalDateTime createdAt;
}
