package com.company.migrator.controller;

import com.company.migrator.common.Result;
import com.company.migrator.service.PreflightChaosService;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * 全库长尾雷区极值预体检（Preflight Chaos Scanner）REST API：
 * - POST /api/projects/{projectId}/chaos-scan
 * - POST /api/projects/{projectId}/chaos-scan/generate-ddl
 * - POST /api/projects/{projectId}/chaos-scan/apply-fixes
 */
@RestController
@RequestMapping("/api/projects/{projectId}/chaos-scan")
public class PreflightChaosController {

    private final PreflightChaosService preflightChaosService;

    public PreflightChaosController(PreflightChaosService preflightChaosService) {
        this.preflightChaosService = preflightChaosService;
    }

    @PostMapping
    public Result<PreflightChaosService.ChaosScanReport> runChaosScan(
            @PathVariable Long projectId,
            @RequestBody(required = false) PreflightChaosService.ChaosScanReq req) {
        return Result.ok(preflightChaosService.runChaosScan(projectId, req));
    }

    @PostMapping("/generate-ddl")
    public Result<PreflightChaosService.WidenDdlReport> generateWidenDdl(
            @PathVariable Long projectId,
            @RequestBody PreflightChaosService.WidenDdlReq req) {
        return Result.ok(preflightChaosService.generateWidenDdl(projectId, req));
    }

    @PostMapping("/apply-fixes")
    public Result<PreflightChaosService.ApplyFixesResult> applyFixes(
            @PathVariable Long projectId,
            @RequestBody PreflightChaosService.ApplyFixesReq req) {
        return Result.ok(preflightChaosService.applyQuickFixes(projectId, req));
    }
}
