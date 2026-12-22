package com.company.migrator.controller;

import com.company.migrator.common.BizException;
import com.company.migrator.common.ErrorCode;
import com.company.migrator.common.Result;
import com.company.migrator.config.MetaStoreSchemaInitializer;
import com.company.migrator.datasource.DynamicDataSourceManager;
import com.company.migrator.service.MetaBackupService;
import com.company.migrator.service.MetaStoreService;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.multipart.MultipartFile;

@RestController
@RequestMapping("/api/system/meta-store")
public class MetaStoreController {
    private final MetaStoreService metaStoreService;
    private final MetaBackupService metaBackupService;

    public MetaStoreController(MetaStoreService metaStoreService, MetaBackupService metaBackupService) {
        this.metaStoreService = metaStoreService;
        this.metaBackupService = metaBackupService;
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

    // ==================== Core MetaStore Auto-Backup & Restore ====================

    @GetMapping("/backups")
    public Result<MetaBackupService.BackupOverviewVo> backupOverview() {
        return Result.ok(metaBackupService.getOverview());
    }

    @PutMapping("/backups/config")
    public Result<MetaBackupService.BackupConfig> updateBackupConfig(
            @RequestBody MetaBackupService.BackupConfig req) {
        return Result.ok(metaBackupService.updateConfig(req));
    }

    @PostMapping("/backups/trigger")
    public Result<MetaBackupService.BackupTriggerResult> triggerBackup(
            @RequestParam(required = false) String reason,
            @RequestParam(defaultValue = "true") boolean force) {
        return Result.ok(metaBackupService.createBackup("MANUAL", reason, force));
    }

    @GetMapping("/backups/{backupId}")
    public Result<MetaBackupService.BackupDetailVo> inspectBackup(@PathVariable String backupId) {
        return Result.ok(metaBackupService.inspectBackup(backupId));
    }

    @GetMapping("/backups/{backupId}/download")
    public ResponseEntity<byte[]> downloadBackup(
            @PathVariable String backupId,
            @RequestParam(defaultValue = "json") String format) {
        boolean plainJson = !"gz".equalsIgnoreCase(format);
        MetaBackupService.DownloadPayload payload = metaBackupService.downloadBackup(backupId, plainJson);
        String safeName = payload.getFileName().replaceAll("[^A-Za-z0-9._-]", "_");
        return ResponseEntity.ok()
                .header(HttpHeaders.CONTENT_DISPOSITION, "attachment; filename=\"" + safeName + "\"")
                .contentType(MediaType.parseMediaType(payload.getContentType()))
                .body(payload.getBytes());
    }

    @PostMapping("/backups/upload")
    public Result<MetaBackupService.BackupRecordVo> uploadBackup(@RequestParam("file") MultipartFile file) {
        if (file == null || file.isEmpty()) {
            throw new BizException(ErrorCode.INVALID_PARAM, "请选择要上传的备份文件 (.json / .json.gz)");
        }
        if (file.getSize() > 64L * 1024L * 1024L) {
            throw new BizException(ErrorCode.INVALID_PARAM, "备份文件超过 64MB 上限");
        }
        try {
            return Result.ok(metaBackupService.uploadBackup(file.getOriginalFilename(), file.getBytes()));
        } catch (IOException e) {
            throw new BizException(ErrorCode.ENGINE_ERR, "读取上传文件失败: " + e.getMessage(), e);
        }
    }

    @PostMapping("/backups/{backupId}/restore")
    public Result<MetaBackupService.RestoreResult> restoreBackup(
            @PathVariable String backupId,
            @RequestBody(required = false) MetaBackupService.RestoreReq req) {
        return Result.ok(metaBackupService.restoreBackup(backupId, req));
    }

    @DeleteMapping("/backups/{backupId}")
    public Result<Void> deleteBackup(@PathVariable String backupId) {
        metaBackupService.deleteBackup(backupId);
        return Result.ok();
    }
}
