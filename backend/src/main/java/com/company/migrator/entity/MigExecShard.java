package com.company.migrator.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import java.time.LocalDateTime;
import lombok.Data;

@Data
@TableName("migzyz_exec_shard")
public class MigExecShard {
    @TableId(type = IdType.ASSIGN_ID)
    private Long id;
    private Long batchId;
    private Long jobRunId;
    private Integer shardIndex;
    private String splitStrategy;
    private String splitRangeJson;
    private String idBlockJson;
    private String status;
    private Long readRows;
    private Long writeRows;
    private Long dirtyRows;
    private Integer retryCount;
    private String profileJson;
    private String errorMsg;
    private LocalDateTime startTime;
    private LocalDateTime endTime;
}
