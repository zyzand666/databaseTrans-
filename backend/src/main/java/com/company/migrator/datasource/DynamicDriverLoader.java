package com.company.migrator.datasource;

import com.company.migrator.common.BizException;
import com.company.migrator.common.ErrorCode;
import com.company.migrator.config.WorkDirManager;
import java.io.File;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Driver;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.ServiceLoader;
import java.util.concurrent.ConcurrentHashMap;
import javax.annotation.PostConstruct;
import lombok.AllArgsConstructor;
import lombok.Data;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

/**
 * Scans ./drivers/*.jar and dynamically loads external JDBC drivers via isolated URLClassLoader.
 */
@Component
public class DynamicDriverLoader {
    private static final Logger log = LoggerFactory.getLogger(DynamicDriverLoader.class);

    private final WorkDirManager workDirManager;
    private final Map<String, URLClassLoader> jarLoaders = new ConcurrentHashMap<String, URLClassLoader>();
    private final Map<String, List<String>> jarDriverClasses = new ConcurrentHashMap<String, List<String>>();

    public DynamicDriverLoader(WorkDirManager workDirManager) {
        this.workDirManager = workDirManager;
    }

    @PostConstruct
    public void init() {
        reload();
    }

    public synchronized List<ExternalDriverInfo> reload() {
        Path driversDir = workDirManager.getDriversDir();
        jarDriverClasses.clear();
        try {
            if (!Files.exists(driversDir)) {
                Files.createDirectories(driversDir);
            }
            File[] files = driversDir.toFile().listFiles();
            if (files != null) {
                for (File f : files) {
                    if (f.isFile() && f.getName().toLowerCase().endsWith(".jar")) {
                        loadJar(f);
                    }
                }
            }
        } catch (Exception e) {
            log.warn("Failed to scan external drivers dir: {}", driversDir, e);
        }
        return listExternalDrivers();
    }

    private void loadJar(File jarFile) {
        String name = jarFile.getName();
        try {
            URLClassLoader existing = jarLoaders.remove(name);
            if (existing != null) {
                try {
                    existing.close();
                } catch (Exception ignored) {
                }
            }
            URLClassLoader loader = new URLClassLoader(
                    new URL[]{jarFile.toURI().toURL()},
                    Thread.currentThread().getContextClassLoader());
            List<String> classes = new ArrayList<String>();
            ServiceLoader<Driver> sl = ServiceLoader.load(Driver.class, loader);
            for (Driver d : sl) {
                classes.add(d.getClass().getName());
            }
            jarLoaders.put(name, loader);
            jarDriverClasses.put(name, classes);
            log.info("Loaded external JDBC jar [{}], discovered drivers={}", name, classes);
        } catch (Exception e) {
            log.error("Failed to load external driver jar: {}", name, e);
        }
    }

    public Driver resolveDriver(String driverJar, String driverClassName) {
        try {
            if (driverJar != null && !driverJar.trim().isEmpty()) {
                URLClassLoader loader = jarLoaders.get(driverJar.trim());
                if (loader == null) {
                    reload();
                    loader = jarLoaders.get(driverJar.trim());
                }
                if (loader == null) {
                    throw new BizException(ErrorCode.DRIVER_LOAD_ERR,
                            "External driver jar not found in ./drivers/: " + driverJar);
                }
                String clsName = driverClassName;
                if (clsName == null || clsName.trim().isEmpty()) {
                    List<String> discovered = jarDriverClasses.get(driverJar.trim());
                    if (discovered != null && !discovered.isEmpty()) {
                        clsName = discovered.get(0);
                    }
                }
                if (clsName == null || clsName.trim().isEmpty()) {
                    throw new BizException(ErrorCode.DRIVER_LOAD_ERR,
                            "No JDBC Driver class specified or discovered in jar: " + driverJar);
                }
                Class<?> clazz = Class.forName(clsName.trim(), true, loader);
                Driver raw = (Driver) clazz.getDeclaredConstructor().newInstance();
                return new DriverShim(raw);
            }
            if (driverClassName != null && !driverClassName.trim().isEmpty()) {
                Class<?> clazz = Class.forName(driverClassName.trim());
                Driver raw = (Driver) clazz.getDeclaredConstructor().newInstance();
                return new DriverShim(raw);
            }
            return null;
        } catch (BizException e) {
            throw e;
        } catch (Exception e) {
            throw new BizException(ErrorCode.DRIVER_LOAD_ERR,
                    "Failed to load JDBC driver (" + driverClassName + "): " + e.getMessage(), e);
        }
    }

    public List<ExternalDriverInfo> listExternalDrivers() {
        List<ExternalDriverInfo> list = new ArrayList<ExternalDriverInfo>();
        for (Map.Entry<String, List<String>> entry : jarDriverClasses.entrySet()) {
            list.add(new ExternalDriverInfo(entry.getKey(), Collections.unmodifiableList(entry.getValue())));
        }
        return list;
    }

    @Data
    @AllArgsConstructor
    public static class ExternalDriverInfo {
        private String jarName;
        private List<String> driverClasses;
    }
}
