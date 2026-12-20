package com.company.migrator.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import java.time.LocalDateTime;
import lombok.Data;

@Data
@TableName("migzyz_dirty_record")
public class MigDirtyRecord {
    @TableId(type = IdType.ASSIGN_ID)
    private Long id;
    private Long batchId;
    private Long jobRunId;
    private Long shardId;
    private String targetTable;
    private String sourcePk;
    private String sourceRowJson;
    private String transformedRowJson;
    private String stage;
    private String errorType;
    private String errorMsg;
    private String fixStatus;
    private String fixedRowJson;
    private LocalDateTime createdAt;
}
