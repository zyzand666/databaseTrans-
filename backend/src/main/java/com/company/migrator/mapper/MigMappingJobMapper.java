package com.company.migrator.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.company.migrator.entity.MigMappingJob;
import java.time.LocalDateTime;
import java.util.List;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;

@Mapper
public interface MigMappingJobMapper extends BaseMapper<MigMappingJob> {

    @Select("SELECT id, project_id, job_code, job_name, mapping_type, enabled, version, "
            + "created_at, updated_at, deleted "
            + "FROM migzyz_mapping_job WHERE project_id = #{projectId} AND deleted = 1 "
            + "ORDER BY updated_at DESC, id DESC")
    List<MigMappingJob> selectDeletedSummaryByProject(@Param("projectId") Long projectId);

    @Select("SELECT id, project_id, job_code, job_name, mapping_type, enabled, version, "
            + "created_at, updated_at, deleted "
            + "FROM migzyz_mapping_job WHERE id = #{id} AND deleted = 1")
    MigMappingJob selectDeletedById(@Param("id") Long id);

    @Update("UPDATE migzyz_mapping_job SET deleted = 0, job_code = #{jobCode}, job_name = #{jobName}, "
            + "updated_at = #{updatedAt} WHERE id = #{id} AND deleted = 1")
    int restoreById(@Param("id") Long id,
                    @Param("jobCode") String jobCode,
                    @Param("jobName") String jobName,
                    @Param("updatedAt") LocalDateTime updatedAt);
}
