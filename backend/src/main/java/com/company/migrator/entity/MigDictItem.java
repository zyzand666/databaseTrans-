package com.company.migrator.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

@Data
@TableName("migzyz_dict_item")
public class MigDictItem {
    @TableId(type = IdType.ASSIGN_ID)
    private Long id;
    private Long groupId;
    private String sourceVal;
    private String targetVal;
    private Integer sortOrder;
    private String remark;
}
