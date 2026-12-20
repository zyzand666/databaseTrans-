package com.company.migrator.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import java.time.LocalDateTime;
import lombok.Data;

@Data
@TableName("migzyz_verify_report")
public class MigVerifyReport {
    @TableId(type = IdType.ASSIGN_ID)
    private Long id;
    private Long batchId;
    private Long jobRunId;
    private String targetTable;
    private String verifyType;
    private String columnName;
    private String sourceVal;
    private String targetVal;
    private String diffVal;
    private Integer passed;
    private String detailJson;
    private LocalDateTime verifiedAt;
}
