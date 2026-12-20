package com.company.migrator.controller;

import com.company.migrator.common.Result;
import com.company.migrator.service.LineageService;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/projects/{projectId}/lineage")
public class LineageController {
    private final LineageService lineageService;

    public LineageController(LineageService lineageService) {
        this.lineageService = lineageService;
    }

    @GetMapping
    public Result<LineageService.ProjectLineageGraph> getProjectLineage(
            @PathVariable Long projectId,
            @RequestParam(defaultValue = "false") boolean refresh) {
        return Result.ok(lineageService.buildProjectLineage(projectId, refresh));
    }
}
