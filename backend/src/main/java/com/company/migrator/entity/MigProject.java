package com.company.migrator.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableField;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableLogic;
import com.baomidou.mybatisplus.annotation.TableName;
import java.time.LocalDateTime;
import lombok.Data;

@Data
@TableName("migzyz_project")
public class MigProject {
    @TableId(type = IdType.ASSIGN_ID)
    private Long id;
    private String projectCode;
    private String name;
    private Long moduleId;
    private Integer sortOrder;
    private Long sourceDsId;
    private String sourceSchema;
    private Long targetDsId;
    private String targetSchema;
    private String globalConfigJson;
    private String status;
    private String remark;
    private String createdBy;
    private LocalDateTime createdAt;
    private LocalDateTime updatedAt;
    @TableLogic
    private Integer deleted;
    @TableField(exist = false)
    private Boolean clearModule;
}
