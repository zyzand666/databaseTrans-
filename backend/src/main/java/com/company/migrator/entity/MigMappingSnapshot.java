package com.company.migrator.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import java.time.LocalDateTime;
import lombok.Data;

@Data
@TableName("migzyz_mapping_snapshot")
public class MigMappingSnapshot {
    @TableId(type = IdType.ASSIGN_ID)
    private Long id;
    private Long jobId;
    private Integer version;
    private String dslJson;
    private String changeNote;
    private String createdBy;
    private LocalDateTime createdAt;
}
