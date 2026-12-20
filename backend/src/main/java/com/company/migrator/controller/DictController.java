package com.company.migrator.controller;

import com.company.migrator.common.Result;
import com.company.migrator.service.AuditLogService;
import com.company.migrator.service.DictService;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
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
@RequestMapping("/api/dicts")
public class DictController {
    private final DictService dictService;
    private final AuditLogService auditLogService;
    private final ObjectMapper objectMapper;

    public DictController(DictService dictService, AuditLogService auditLogService, ObjectMapper objectMapper) {
        this.dictService = dictService;
        this.auditLogService = auditLogService;
        this.objectMapper = objectMapper;
    }

    @GetMapping
    public Result<List<DictService.DictGroupVo>> list(@RequestParam(required = false) Long projectId) {
        return Result.ok(dictService.listGroups(projectId));
    }

    @GetMapping("/page")
    public Result<DictService.DictPageResult> page(
            @RequestParam(required = false) Long projectId,
            @RequestParam(required = false) String keyword,
            @RequestParam(required = false) String scope,
            @RequestParam(defaultValue = "1") int page,
            @RequestParam(defaultValue = "10") int pageSize) {
        return Result.ok(dictService.pageGroups(projectId, keyword, scope, page, pageSize));
    }

    @PostMapping
    public Result<DictService.DictGroupVo> create(@RequestBody DictService.DictGroupVo req) {
        req.setId(null);
        DictService.DictGroupVo saved = dictService.saveGroup(req);
        auditLogService.recordSuccess("DICT", "CREATE", saved.getDictName(), saved.getProjectId(),
                "创建字典组 " + saved.getDictName() + "，条目数=" + (saved.getItems() != null ? saved.getItems().size() : 0));
        return Result.ok(saved);
    }

    @PutMapping("/{id}")
    public Result<DictService.DictGroupVo> update(@PathVariable Long id, @RequestBody DictService.DictGroupVo req) {
        req.setId(id);
        DictService.DictGroupVo saved = dictService.saveGroup(req);
        auditLogService.recordSuccess("DICT", "UPDATE", saved.getDictName(), saved.getProjectId(),
                "更新字典组 " + saved.getDictName() + "，条目数=" + (saved.getItems() != null ? saved.getItems().size() : 0));
        return Result.ok(saved);
    }

    @DeleteMapping("/{id}")
    public Result<Void> delete(@PathVariable Long id) {
        dictService.deleteGroup(id);
        auditLogService.recordSuccess("DICT", "DELETE", "dict#" + id, null, "删除字典组 ID=" + id);
        return Result.ok();
    }

    @GetMapping("/{id}/references")
    public Result<DictService.DictReferenceResult> getReferences(@PathVariable Long id) {
        return Result.ok(dictService.findReferences(id));
    }

    @GetMapping("/export")
    public Result<Map<String, Object>> exportDicts(@RequestParam(required = false) Long projectId) {
        Map<String, Object> bundle = dictService.exportDicts(projectId);
        auditLogService.recordSuccess("DICT", "EXPORT", projectId != null ? ("project#" + projectId) : "GLOBAL",
                projectId, "导出码表字典 JSON，数量=" + bundle.get("count"));
        return Result.ok(bundle);
    }

    @SuppressWarnings("unchecked")
    @PostMapping("/import")
    public Result<DictService.DictImportResult> importDicts(@RequestBody Map<String, Object> body) {
        boolean overwrite = false;
        Long projectId = null;
        Object rawDicts = null;
        if (body != null) {
            if (body.get("overwrite") instanceof Boolean) {
                overwrite = ((Boolean) body.get("overwrite")).booleanValue();
            }
            if (body.get("projectId") instanceof Number) {
                projectId = ((Number) body.get("projectId")).longValue();
            } else if (body.get("projectId") instanceof String && !((String) body.get("projectId")).trim().isEmpty()) {
                try {
                    projectId = Long.parseLong(((String) body.get("projectId")).trim());
                } catch (Exception ignored) {
                }
            }
            rawDicts = body.get("dicts");
            if (rawDicts == null && body.get("bundle") instanceof Map) {
                Map<String, Object> bundle = (Map<String, Object>) body.get("bundle");
                rawDicts = bundle.get("dicts");
            }
        }
        List<DictService.DictGroupVo> dicts = new ArrayList<DictService.DictGroupVo>();
        if (rawDicts instanceof List) {
            dicts = objectMapper.convertValue(rawDicts, new TypeReference<List<DictService.DictGroupVo>>() {});
        }
        DictService.DictImportResult res = dictService.importDicts(dicts, overwrite, projectId);
        auditLogService.recordSuccess("DICT", "IMPORT", projectId != null ? ("project#" + projectId) : "GLOBAL",
                projectId, String.format("导入码表字典: 新增=%d, 更新=%d, 跳过=%d",
                        res.getImported(), res.getUpdated(), res.getSkipped()));
        return Result.ok(res);
    }
}
