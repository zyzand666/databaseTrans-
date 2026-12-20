package com.company.migrator.controller;

import com.company.migrator.common.Result;
import com.company.migrator.config.MetaStoreSchemaInitializer;
import com.company.migrator.datasource.DynamicDataSourceManager;
import com.company.migrator.service.MetaStoreService;
import java.nio.charset.StandardCharsets;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/system/meta-store")
public class MetaStoreController {
    private final MetaStoreService metaStoreService;

    public MetaStoreController(MetaStoreService metaStoreService) {
        this.metaStoreService = metaStoreService;
    }

    @GetMapping
    public Result<MetaStoreService.MetaStoreStatusVo> status() {
        return Result.ok(metaStoreService.getStatus());
    }

    @PostMapping("/test")
    public Result<DynamicDataSourceManager.TestConnectionResult> test(
            @RequestBody MetaStoreService.MetaStoreSwitchReq req) {
        return Result.ok(metaStoreService.testTarget(req));
    }

    @PostMapping("/switch")
    public Result<MetaStoreService.MetaStoreSwitchResult> migrateAndSwitch(
            @RequestBody MetaStoreService.MetaStoreSwitchReq req) {
        return Result.ok(metaStoreService.migrateAndSwitch(req));
    }

    @GetMapping("/ddl")
    public Result<MetaStoreService.MetaStoreDdlVo> previewDdl(
            @RequestParam(defaultValue = "DM8") String dbType,
            @RequestParam(required = false) String schema) {
        String safeSchema = MetaStoreSchemaInitializer.sanitizeSchema(schema);
        return Result.ok(metaStoreService.generateDdl(dbType, safeSchema));
    }

    @GetMapping("/ddl/download")
    public ResponseEntity<byte[]> downloadDdl(
            @RequestParam(defaultValue = "DM8") String dbType,
            @RequestParam(required = false) String schema) {
        String safeSchema = MetaStoreSchemaInitializer.sanitizeSchema(schema);
        MetaStoreService.MetaStoreDdlVo ddl = metaStoreService.generateDdl(dbType, safeSchema);
        byte[] bytes = ddl.getSql().getBytes(StandardCharsets.UTF_8);
        String safeFileName = ddl.getFileName() != null
                ? ddl.getFileName().replaceAll("[^A-Za-z0-9._-]", "_")
                : "migzyz_init.sql";
        return ResponseEntity.ok()
                .header(HttpHeaders.CONTENT_DISPOSITION, "attachment; filename=\"" + safeFileName + "\"")
                .contentType(MediaType.parseMediaType("application/sql;charset=UTF-8"))
                .body(bytes);
    }
}
