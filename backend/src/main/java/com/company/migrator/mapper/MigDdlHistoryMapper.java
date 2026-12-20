package com.company.migrator.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.company.migrator.entity.MigDdlHistory;
import org.apache.ibatis.annotations.Mapper;

@Mapper
public interface MigDdlHistoryMapper extends BaseMapper<MigDdlHistory> {
}
