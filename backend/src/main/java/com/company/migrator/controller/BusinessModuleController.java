package com.company.migrator.controller;

import com.company.migrator.common.Result;
import com.company.migrator.entity.MigBusinessModule;
import com.company.migrator.service.AuditLogService;
import com.company.migrator.service.BusinessModuleService;
import java.util.List;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/modules")
public class BusinessModuleController {
    private final BusinessModuleService businessModuleService;
    private final AuditLogService auditLogService;

    public BusinessModuleController(BusinessModuleService businessModuleService,
                                    AuditLogService auditLogService) {
        this.businessModuleService = businessModuleService;
        this.auditLogService = auditLogService;
    }

    @GetMapping
    public Result<List<BusinessModuleService.BusinessModuleVo>> list() {
        return Result.ok(businessModuleService.listModules());
    }

    @GetMapping("/summary")
    public Result<BusinessModuleService.BusinessModuleSummaryVo> summary() {
        return Result.ok(businessModuleService.getModulesSummary());
    }

    @GetMapping("/{id}")
    public Result<MigBusinessModule> getById(@PathVariable Long id) {
        return Result.ok(businessModuleService.getById(id));
    }

    @PostMapping
    public Result<MigBusinessModule> create(@RequestBody MigBusinessModule req) {
        MigBusinessModule created = businessModuleService.create(req);
        auditLogService.recordSuccess("MODULE", "CREATE", created.getModuleCode(), null,
                String.format("创建业务模块 %s (%s)", created.getName(), created.getModuleCode()));
        return Result.ok(created);
    }

    @PutMapping("/{id}")
    public Result<MigBusinessModule> update(@PathVariable Long id, @RequestBody MigBusinessModule req) {
        MigBusinessModule updated = businessModuleService.update(id, req);
        auditLogService.recordSuccess("MODULE", "UPDATE", updated.getModuleCode(), null,
                String.format("更新业务模块 %s (%s)", updated.getName(), updated.getModuleCode()));
        return Result.ok(updated);
    }

    @DeleteMapping("/{id}")
    public Result<Void> delete(@PathVariable Long id) {
        MigBusinessModule deleted = businessModuleService.delete(id);
        String code = deleted != null && deleted.getModuleCode() != null ? deleted.getModuleCode() : ("module#" + id);
        String name = deleted != null && deleted.getName() != null ? deleted.getName() : code;
        auditLogService.recordSuccess("MODULE", "DELETE", code, null,
                String.format("删除业务模块 %s (ID=%d)，下属批次已保留并归入未分组", name, id));
        return Result.ok();
    }

    @PostMapping("/reorder")
    public Result<Void> reorder(@RequestBody BusinessModuleService.ReorderModulesReq req) {
        List<Long> orderedIds = req != null ? req.getOrderedIds() : null;
        businessModuleService.reorder(orderedIds);
        auditLogService.recordSuccess("MODULE", "REORDER", "modules", null,
                "调整业务模块展示顺序，共 " + (orderedIds != null ? orderedIds.size() : 0) + " 个模块");
        return Result.ok();
    }
}
