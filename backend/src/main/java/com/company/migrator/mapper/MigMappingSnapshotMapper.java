package com.company.migrator.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.company.migrator.entity.MigMappingSnapshot;
import org.apache.ibatis.annotations.Mapper;

@Mapper
public interface MigMappingSnapshotMapper extends BaseMapper<MigMappingSnapshot> {}
