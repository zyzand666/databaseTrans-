package com.company.migrator.controller;

import com.company.migrator.common.ClientIpUtil;
import com.company.migrator.common.Result;
import com.company.migrator.service.AuditLogService;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import javax.servlet.http.HttpServletRequest;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/audit-logs")
public class AuditLogController {
    private final AuditLogService auditLogService;

    public AuditLogController(AuditLogService auditLogService) {
        this.auditLogService = auditLogService;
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
        return Result.ok(Collections.singletonMap("clientIp", ClientIpUtil.resolve(request)));
    }
}
