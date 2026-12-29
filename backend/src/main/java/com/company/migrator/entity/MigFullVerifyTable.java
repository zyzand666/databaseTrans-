package com.company.migrator.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import java.time.LocalDateTime;
import lombok.Data;

@Data
@TableName("migzyz_full_verify_table")
public class MigFullVerifyTable {
    @TableId(type = IdType.ASSIGN_ID)
    private Long id;
    private Long runId;
    private Long batchId;
    private Long jobRunId;
    private String jobCode;
    private String targetTable;
    private String strategy;
    private String status;
    private Integer shardTotal;
    private Integer shardDone;
    private Long sourceRows;
    private Long targetRows;
    private Long checkedRows;
    private Long missingRows;
    private Long extraRows;
    private Long mismatchRows;
    private Integer storedDiffCount;
    private String skippedColsJson;
    private Long elapsedMs;
    private String errorMsg;
    private LocalDateTime startTime;
    private LocalDateTime endTime;
}
