package com.company.migrator.controller;

import com.company.migrator.common.Result;
import com.company.migrator.service.ImplicitFkDiscoveryService;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * REST endpoints for Implicit Foreign Key Discovery, DAG dependency auto-completion,
 * and Orphan Data Radar scanning.
 */
@RestController
@RequestMapping("/api/projects/{projectId}/implicit-fk")
public class ImplicitFkController {

    private final ImplicitFkDiscoveryService implicitFkDiscoveryService;

    public ImplicitFkController(ImplicitFkDiscoveryService implicitFkDiscoveryService) {
        this.implicitFkDiscoveryService = implicitFkDiscoveryService;
    }

    @PostMapping("/discover")
    public Result<ImplicitFkDiscoveryService.DiscoverResponse> discover(
            @PathVariable Long projectId,
            @RequestBody(required = false) ImplicitFkDiscoveryService.DiscoverRequest req) {
        return Result.ok(implicitFkDiscoveryService.discover(projectId, req));
    }

    @PostMapping("/apply-deps")
    public Result<ImplicitFkDiscoveryService.ApplyDepsResponse> applyDeps(
            @PathVariable Long projectId,
            @RequestBody ImplicitFkDiscoveryService.ApplyDepsRequest req) {
        return Result.ok(implicitFkDiscoveryService.applyDependencies(projectId, req));
    }

    @PostMapping("/orphans")
    public Result<ImplicitFkDiscoveryService.OrphanScanResponse> scanOrphans(
            @PathVariable Long projectId,
            @RequestBody ImplicitFkDiscoveryService.OrphanScanRequest req) {
        return Result.ok(implicitFkDiscoveryService.scanOrphans(projectId, req));
    }
}
