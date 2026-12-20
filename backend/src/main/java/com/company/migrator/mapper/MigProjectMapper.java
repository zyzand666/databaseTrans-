package com.company.migrator.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.company.migrator.entity.MigProject;
import java.time.LocalDateTime;
import java.util.List;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;

@Mapper
public interface MigProjectMapper extends BaseMapper<MigProject> {

    @Select("SELECT id, project_code, name, source_ds_id, source_schema, target_ds_id, target_schema, "
            + "status, remark, created_by, created_at, updated_at, deleted "
            + "FROM migzyz_project WHERE deleted = 1 ORDER BY updated_at DESC, id DESC")
    List<MigProject> selectDeletedList();

    @Select("SELECT id, project_code, name, source_ds_id, source_schema, target_ds_id, target_schema, "
            + "status, remark, created_by, created_at, updated_at, deleted "
            + "FROM migzyz_project WHERE id = #{id} AND deleted = 1")
    MigProject selectDeletedById(@Param("id") Long id);

    @Update("UPDATE migzyz_project SET deleted = 0, project_code = #{projectCode}, name = #{name}, "
            + "updated_at = #{updatedAt} WHERE id = #{id} AND deleted = 1")
    int restoreById(@Param("id") Long id,
                    @Param("projectCode") String projectCode,
                    @Param("name") String name,
                    @Param("updatedAt") LocalDateTime updatedAt);
}
