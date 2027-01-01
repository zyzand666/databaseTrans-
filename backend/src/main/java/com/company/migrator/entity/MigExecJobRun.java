package com.company.migrator.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import java.time.LocalDateTime;
import lombok.Data;

@Data
@TableName("migzyz_exec_job_run")
public class MigExecJobRun {
    @TableId(type = IdType.ASSIGN_ID)
    private Long id;
    private Long batchId;
    private Long jobId;
    private String jobCode;
    private String dslSnapshotJson;
    private String status;
    private Integer totalShards;
    private Integer finishedShards;
    private Long readRows;
    private Long writeRows;
    private Long dirtyRows;
    private Double avgTps;
    private String seqSyncStatus;
    private String postSqlStatus;
    private String postSqlReportJson;
    private String profileJson;
    private String errorMsg;
    private LocalDateTime startTime;
    private LocalDateTime endTime;
}
