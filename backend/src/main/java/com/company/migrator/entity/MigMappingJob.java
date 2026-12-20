package com.company.migrator.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableLogic;
import com.baomidou.mybatisplus.annotation.TableName;
import java.time.LocalDateTime;
import lombok.Data;

@Data
@TableName("migzyz_mapping_job")
public class MigMappingJob {
    @TableId(type = IdType.ASSIGN_ID)
    private Long id;
    private Long projectId;
    private String jobCode;
    private String jobName;
    private String mappingType;
    private Integer enabled;
    private String dslJson;
    private String dependsOnJson;
    private String uiLayoutJson;
    private Integer version;
    private LocalDateTime createdAt;
    private LocalDateTime updatedAt;
    @TableLogic
    private Integer deleted;
}
