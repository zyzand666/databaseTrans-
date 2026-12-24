package com.company.migrator.dto;

import com.company.migrator.entity.MigMappingJob;
import java.util.ArrayList;
import java.util.List;
import lombok.Data;
import lombok.EqualsAndHashCode;

/**
 * Enriched summary view of MigMappingJob carrying backend-derived source/target/strategy/run metadata
 * so UI lists and DAG views never lose table names when jobs are renamed or avoid parsing CLOB dslJson client-side.
 */
@Data
@EqualsAndHashCode(callSuper = true)
public class MappingJobSummaryDto extends MigMappingJob {
    private String sourceSummary;
    private List<String> targetTables = new ArrayList<String>();
    private String writeModeSummary;
    private String preCleanModeSummary;
    private Boolean incrementalEnabled;
    private String lastRunStatus;
    private Long lastWriteRows;
    private Integer mappedFieldCount;
    private String configStatus; // READY | NEED_FIELDS | NEED_TARGET
    private Integer pendingReviewFieldCount;
    private Integer remarkedFieldCount;
    private int preSqlCount;
    private int postSqlCount;

    public static MappingJobSummaryDto from(MigMappingJob src) {
        MappingJobSummaryDto dto = new MappingJobSummaryDto();
        if (src == null) {
            return dto;
        }
        dto.setId(src.getId());
        dto.setProjectId(src.getProjectId());
        dto.setJobCode(src.getJobCode());
        dto.setJobName(src.getJobName());
        dto.setMappingType(src.getMappingType());
        dto.setEnabled(src.getEnabled());
        dto.setDslJson(src.getDslJson());
        dto.setDependsOnJson(src.getDependsOnJson());
        dto.setUiLayoutJson(src.getUiLayoutJson());
        dto.setVersion(src.getVersion());
        dto.setCreatedAt(src.getCreatedAt());
        dto.setUpdatedAt(src.getUpdatedAt());
        dto.setDeleted(src.getDeleted());
        return dto;
    }
}
