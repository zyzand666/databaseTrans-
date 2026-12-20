package com.company.migrator.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import java.time.LocalDateTime;
import lombok.Data;

@Data
@TableName("migzyz_exec_batch")
public class MigExecBatch {
    @TableId(type = IdType.ASSIGN_ID)
    private Long id;
    private Long projectId;
    private String batchNo;
    private String triggerType;
    private Long parentBatchId;
    private String selectedJobsJson;
    private String status;
    private Integer totalJobs;
    private Integer finishedJobs;
    private Long totalRead;
    private Long totalWrite;
    private Long totalDirty;
    private String idmapDir;
    private LocalDateTime startTime;
    private LocalDateTime endTime;
    private String createdBy;
    private LocalDateTime createdAt;
}
