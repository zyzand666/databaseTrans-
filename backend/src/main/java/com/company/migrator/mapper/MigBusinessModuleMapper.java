package com.company.migrator.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.company.migrator.entity.MigBusinessModule;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Select;

@Mapper
public interface MigBusinessModuleMapper extends BaseMapper<MigBusinessModule> {

    @Select("SELECT COALESCE(MAX(sort_order), 0) FROM migzyz_business_module WHERE deleted = 0")
    Integer selectMaxSortOrder();
}
