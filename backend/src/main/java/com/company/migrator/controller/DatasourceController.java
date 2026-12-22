package com.company.migrator.controller;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.company.migrator.common.Result;
import com.company.migrator.datasource.DynamicDataSourceManager;
import com.company.migrator.entity.MigDatasource;
import com.company.migrator.entity.MigProject;
import com.company.migrator.mapper.MigProjectMapper;
import com.company.migrator.service.AuditLogService;
import com.company.migrator.service.DatasourceService;
import com.company.migrator.service.ImplicitFkDiscoveryService;
import com.company.migrator.service.LineageService;
import com.company.migrator.service.MetadataService;
import com.company.migrator.spi.model.TableMeta;
import com.company.migrator.spi.model.TableSummary;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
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
    private static final DateTimeFormatter REFRESH_TIME_FMT = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");

    private final DatasourceService datasourceService;
    private final MetadataService metadataService;
    private final AuditLogService auditLogService;
    private final MigProjectMapper projectMapper;
    private final LineageService lineageService;
    private final ImplicitFkDiscoveryService implicitFkDiscoveryService;

    public DatasourceController(DatasourceService datasourceService,
                                MetadataService metadataService,
                                AuditLogService auditLogService,
                                MigProjectMapper projectMapper,
                                LineageService lineageService,
                                ImplicitFkDiscoveryService implicitFkDiscoveryService) {
        this.datasourceService = datasourceService;
        this.metadataService = metadataService;
        this.auditLogService = auditLogService;
        this.projectMapper = projectMapper;
        this.lineageService = lineageService;
        this.implicitFkDiscoveryService = implicitFkDiscoveryService;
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

    @PostMapping("/{id}/refresh-cache")
    public Result<MetadataService.CacheRefreshResult> refreshCache(@PathVariable Long id) {
        MigDatasource ds = datasourceService.getEntityRaw(id);
        int evictedMeta = metadataService.evictDatasourceCache(id);
        List<MigProject> relatedProjects = projectMapper.selectList(
                new LambdaQueryWrapper<MigProject>()
                        .select(MigProject::getId)
                        .eq(MigProject::getSourceDsId, id)
                        .or()
                        .eq(MigProject::getTargetDsId, id));
        int evictedDerivedProjects = 0;
        if (relatedProjects != null) {
            for (MigProject p : relatedProjects) {
                if (p == null || p.getId() == null) {
                    continue;
                }
                boolean lineageEvicted = lineageService.evictProjectCache(p.getId());
                int fkEvicted = implicitFkDiscoveryService.evictProjectCache(p.getId());
                if (lineageEvicted || fkEvicted > 0) {
                    evictedDerivedProjects++;
                }
            }
        }
        MetadataService.CacheRefreshResult res = new MetadataService.CacheRefreshResult();
        res.setDatasourceId(ds.getId());
        res.setDatasourceName(ds.getName());
        res.setEvictedMetadataCount(evictedMeta);
        res.setEvictedDerivedProjects(evictedDerivedProjects);
        res.setRefreshedAt(LocalDateTime.now().format(REFRESH_TIME_FMT));

        auditLogService.recordSuccess("DATASOURCE", "REFRESH_CACHE", ds.getName(), null,
                String.format("刷新数据源 #%d (%s) 元数据缓存：清理元数据条目 %d 条，联动清理派生缓存项目 %d 个",
                        id, ds.getName(), evictedMeta, evictedDerivedProjects));
        return Result.ok(res);
    }

    @PostMapping("/refresh-cache-all")
    public Result<MetadataService.CacheRefreshResult> refreshCacheAll() {
        int evictedMeta = metadataService.evictAllCaches();
        Set<Long> evictedProjectIds = new HashSet<Long>();
        evictedProjectIds.addAll(lineageService.evictAllProjectIds());
        evictedProjectIds.addAll(implicitFkDiscoveryService.evictAllProjectIds());
        int evictedDerivedProjects = evictedProjectIds.size();

        MetadataService.CacheRefreshResult res = new MetadataService.CacheRefreshResult();
        res.setDatasourceId(null);
        res.setDatasourceName("全部数据源");
        res.setEvictedMetadataCount(evictedMeta);
        res.setEvictedDerivedProjects(evictedDerivedProjects);
        res.setRefreshedAt(LocalDateTime.now().format(REFRESH_TIME_FMT));

        auditLogService.recordSuccess("DATASOURCE", "REFRESH_CACHE_ALL", "全部数据源", null,
                String.format("刷新全部数据源元数据缓存：清理元数据条目 %d 条，联动清理派生缓存项目 %d 个",
                        evictedMeta, evictedDerivedProjects));
        return Result.ok(res);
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
