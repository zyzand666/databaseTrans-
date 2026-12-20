package com.company.migrator.controller;

import com.company.migrator.common.Result;
import com.company.migrator.config.WorkDirManager;
import com.company.migrator.datasource.DynamicDriverLoader;
import com.company.migrator.spi.DialectRegistry;
import com.company.migrator.spi.model.DialectDescriptor;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/drivers")
public class DriverController {
    private final DialectRegistry dialectRegistry;
    private final DynamicDriverLoader driverLoader;
    private final WorkDirManager workDirManager;

    public DriverController(DialectRegistry dialectRegistry,
                            DynamicDriverLoader driverLoader,
                            WorkDirManager workDirManager) {
        this.dialectRegistry = dialectRegistry;
        this.driverLoader = driverLoader;
        this.workDirManager = workDirManager;
    }

    @GetMapping
    public Result<Map<String, Object>> list() {
        return Result.ok(buildPayload(driverLoader.listExternalDrivers()));
    }

    @PostMapping("/reload")
    public Result<Map<String, Object>> reload() {
        List<DynamicDriverLoader.ExternalDriverInfo> reloaded = driverLoader.reload();
        return Result.ok(buildPayload(reloaded));
    }

    private Map<String, Object> buildPayload(List<DynamicDriverLoader.ExternalDriverInfo> external) {
        Map<String, Object> map = new LinkedHashMap<String, Object>();
        List<DialectDescriptor> dialects = dialectRegistry.listDescriptors();
        map.put("dialects", dialects);
        map.put("externalDrivers", external);
        map.put("driversDir", workDirManager.getDriversDir().toAbsolutePath().toString());
        return map;
    }
}
