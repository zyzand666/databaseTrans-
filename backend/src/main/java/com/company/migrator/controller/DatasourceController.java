package com.company.migrator.controller;

import com.company.migrator.common.Result;
import com.company.migrator.datasource.DynamicDataSourceManager;
import com.company.migrator.entity.MigDatasource;
import com.company.migrator.service.AuditLogService;
import com.company.migrator.service.DatasourceService;
import com.company.migrator.service.MetadataService;
import com.company.migrator.spi.model.TableMeta;
import com.company.migrator.spi.model.TableSummary;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import lombok.Data;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/datasources")
public class DatasourceController {
    private final DatasourceService datasourceService;
    private final MetadataService metadataService;
    private final AuditLogService auditLogService;

    public DatasourceController(DatasourceService datasourceService,
                                MetadataService metadataService,
                                AuditLogService auditLogService) {
        this.datasourceService = datasourceService;
        this.metadataService = metadataService;
        this.auditLogService = auditLogService;
    }

    @GetMapping
    public Result<List<MigDatasource>> list() {
        return Result.ok(datasourceService.listAll());
    }

    @PostMapping
    public Result<MigDatasource> create(@RequestBody DatasourceService.DatasourceUpsertReq req) {
        MigDatasource ds = datasourceService.create(req);
        auditLogService.recordSuccess("DATASOURCE", "CREATE", ds.getName(), null,
                String.format("新建数据源 [%s] %s (%s)", ds.getRole(), ds.getDbType(),
                        DatasourceService.maskJdbcUrl(ds.getJdbcUrl())));
        return Result.ok(ds);
    }

    @PutMapping("/{id}")
    public Result<MigDatasource> update(@PathVariable Long id,
                                        @RequestBody DatasourceService.DatasourceUpsertReq req) {
        MigDatasource updated = datasourceService.update(id, req);
        metadataService.evictDatasourceCache(id);
        auditLogService.recordSuccess("DATASOURCE", "UPDATE", updated.getName(), null,
                String.format("更新数据源 #%d [%s] %s", id, updated.getRole(), updated.getDbType()));
        return Result.ok(updated);
    }

    @DeleteMapping("/{id}")
    public Result<Void> delete(@PathVariable Long id) {
        datasourceService.delete(id);
        metadataService.evictDatasourceCache(id);
        auditLogService.recordSuccess("DATASOURCE", "DELETE", "datasource#" + id, null,
                "删除数据源 ID=" + id);
        return Result.ok();
    }

    @PostMapping("/test")
    public Result<DynamicDataSourceManager.TestConnectionResult> test(
            @RequestBody DatasourceService.DatasourceUpsertReq req) {
        return Result.ok(datasourceService.test(req));
    }

    @GetMapping("/{id}/schemas")
    public Result<List<String>> listSchemas(@PathVariable Long id,
                                            @RequestParam(defaultValue = "false") boolean refresh) {
        return Result.ok(metadataService.listSchemas(id, refresh));
    }

    @GetMapping("/{id}/tables")
    public Result<List<TableSummary>> listTables(@PathVariable Long id,
                                                 @RequestParam(required = false) String schema,
                                                 @RequestParam(defaultValue = "false") boolean refresh) {
        return Result.ok(metadataService.listTables(id, schema, refresh));
    }

    @GetMapping("/{id}/tables/{table}")
    public Result<TableMeta> inspectTable(@PathVariable Long id,
                                          @PathVariable String table,
                                          @RequestParam(required = false) String schema,
                                          @RequestParam(defaultValue = "false") boolean refresh) {
        return Result.ok(metadataService.inspectTable(id, schema, table, refresh));
    }

    @PostMapping("/{id}/tables/inspect-batch")
    public Result<Map<String, TableMeta>> inspectTablesBatch(
            @PathVariable Long id,
            @RequestBody(required = false) InspectBatchReq req) {
        boolean refresh = req != null && Boolean.TRUE.equals(req.getRefresh());
        String schema = req != null ? req.getSchema() : null;
        List<String> tables = req != null && req.getTables() != null
                ? req.getTables() : Collections.<String>emptyList();
        return Result.ok(metadataService.inspectTablesBatch(id, schema, tables, refresh));
    }

    @Data
    public static class InspectBatchReq {
        private String schema;
        private List<String> tables = new ArrayList<String>();
        private Boolean refresh = false;
    }
}
