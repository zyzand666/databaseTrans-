package com.company.migrator.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import java.time.LocalDateTime;
import lombok.Data;

@Data
@TableName("migzyz_job_watermark")
public class MigJobWatermark {
    @TableId(type = IdType.ASSIGN_ID)
    private Long id;
    private Long projectId;
    private Long jobId;
    private String jobCode;
    private String watermarkCol;
    private String watermarkType;
    private String watermarkVal;
    private Long lastBatchId;
    private LocalDateTime updatedAt;
}
