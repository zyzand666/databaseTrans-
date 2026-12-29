package com.company.migrator.controller;

import com.company.migrator.common.ClientIpUtil;
import com.company.migrator.common.Result;
import com.company.migrator.service.AuditLogService;
import com.company.migrator.service.AuditOperatorDirectoryService;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import javax.servlet.http.HttpServletRequest;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/audit-logs")
public class AuditLogController {
    private final AuditLogService auditLogService;
    private final AuditOperatorDirectoryService operatorDirectoryService;

    public AuditLogController(AuditLogService auditLogService,
                              AuditOperatorDirectoryService operatorDirectoryService) {
        this.auditLogService = auditLogService;
        this.operatorDirectoryService = operatorDirectoryService;
    }

    @GetMapping("/page")
    public Result<AuditLogService.AuditPageResult> page(
            @RequestParam(required = false) String clientIp,
            @RequestParam(required = false) String module,
            @RequestParam(required = false) String action,
            @RequestParam(required = false) String status,
            @RequestParam(required = false) String keyword,
            @RequestParam(required = false) String startTime,
            @RequestParam(required = false) String endTime,
            @RequestParam(defaultValue = "1") int page,
            @RequestParam(defaultValue = "20") int pageSize) {
        return Result.ok(auditLogService.pageLogs(
                clientIp, module, action, status, keyword, startTime, endTime, page, pageSize));
    }

    @GetMapping("/actions")
    public Result<List<String>> actions(@RequestParam(required = false) String module) {
        return Result.ok(auditLogService.listDistinctActions(module));
    }

    @GetMapping("/client-ip")
    public Result<Map<String, String>> clientIp(HttpServletRequest request) {
        String ip = ClientIpUtil.resolve(request);
        String name = operatorDirectoryService.resolveName(ip);
        Map<String, String> payload = new LinkedHashMap<String, String>();
        payload.put("clientIp", ip);
        if (name != null) {
            payload.put("operatorName", name);
        }
        return Result.ok(payload);
    }

    @GetMapping("/operators")
    public Result<AuditOperatorDirectoryService.DirectoryView> listOperators() {
        return Result.ok(operatorDirectoryService.getDirectoryView());
    }

    @PostMapping("/operators")
    public Result<AuditOperatorDirectoryService.DirectoryView> upsertOperator(
            @RequestBody AuditOperatorDirectoryService.UpsertRequest req) {
        AuditOperatorDirectoryService.DirectoryView view = operatorDirectoryService.upsert(
                req != null ? req.getIp() : null,
                req != null ? req.getName() : null);
        auditLogService.recordSuccess(
                "SYSTEM",
                "UPDATE_IP_DIRECTORY",
                req != null ? req.getIp() : "audit-ip-directory",
                null,
                "更新人员 IP 映射: " + (req != null ? req.getName() : "") + " <-> " + (req != null ? req.getIp() : ""));
        return Result.ok(view);
    }

    @DeleteMapping("/operators")
    public Result<AuditOperatorDirectoryService.DirectoryView> deleteOperator(@RequestParam String ip) {
        String oldName = operatorDirectoryService.resolveName(ip);
        AuditOperatorDirectoryService.DirectoryView view = operatorDirectoryService.deleteByIp(ip);
        auditLogService.recordSuccess(
                "SYSTEM",
                "UPDATE_IP_DIRECTORY",
                ip,
                null,
                "删除人员 IP 映射: " + (oldName != null ? oldName + " <-> " : "") + ip);
        return Result.ok(view);
    }

    @PostMapping("/operators/import-text")
    public Result<AuditOperatorDirectoryService.ImportResult> importOperatorsText(
            @RequestBody AuditOperatorDirectoryService.ImportTextRequest req) {
        String mode = req != null && req.getMode() != null ? req.getMode() : "MERGE";
        AuditOperatorDirectoryService.ImportResult res = operatorDirectoryService.importFromText(
                req != null ? req.getText() : null,
                mode);
        auditLogService.recordSuccess(
                "SYSTEM",
                "UPDATE_IP_DIRECTORY",
                "audit-ip-directory",
                null,
                "批量导入人员 IP 映射 (模式=" + mode + ", 识别=" + res.getParsedCount()
                        + ", 新增=" + res.getAddedCount() + ", 更新=" + res.getUpdatedCount() + ")");
        return Result.ok(res);
    }

    @PostMapping("/operators/reset")
    public Result<AuditOperatorDirectoryService.DirectoryView> resetOperators() {
        AuditOperatorDirectoryService.DirectoryView view = operatorDirectoryService.resetToDefaults();
        auditLogService.recordSuccess(
                "SYSTEM",
                "RESET_IP_DIRECTORY",
                "audit-ip-directory",
                null,
                "恢复内置默认人员 IP 映射 (" + view.getTotalCount() + " 人)");
        return Result.ok(view);
    }
}
