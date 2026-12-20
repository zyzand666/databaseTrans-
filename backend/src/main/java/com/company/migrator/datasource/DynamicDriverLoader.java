package com.company.migrator.datasource;

import com.company.migrator.common.BizException;
import com.company.migrator.common.ErrorCode;
import com.company.migrator.config.WorkDirManager;
import java.io.BufferedReader;
import java.io.File;
import java.io.InputStreamReader;
import java.lang.reflect.Modifier;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Driver;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.jar.JarEntry;
import java.util.jar.JarFile;
import java.util.regex.Pattern;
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
    private static final String DRIVER_SERVICE_ENTRY = "META-INF/services/java.sql.Driver";
    private static final Pattern VALID_CLASS_NAME_PATTERN = Pattern.compile(
            "^[A-Za-z_][A-Za-z0-9_]*(\\.[A-Za-z_][A-Za-z0-9_]*)+$");
    private static final List<String> ALLOWED_DRIVER_PREFIXES = Collections.unmodifiableList(Arrays.asList(
            "oracle.jdbc.",
            "dm.jdbc.",
            "org.opengauss.",
            "com.huawei.opengauss.",
            "com.huawei.gauss200.",
            "com.huawei.gaussdb.",
            "org.postgresql.",
            "com.mysql.",
            "org.mariadb.",
            "org.h2.",
            "com.kingbase8.",
            "com.kingbase.",
            "com.microsoft.sqlserver.",
            "com.ibm.db2.",
            "com.oscar.",
            "com.gbase.",
            "com.gbasedbt.",
            "com.oceanbase.",
            "com.highgo.",
            "com.uxsino.",
            "com.clickhouse.",
            "org.sqlite.",
            "com.taosdata."
    ));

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
            // 仅扫描目标 JAR 自身的 META-INF/services/java.sql.Driver，彻底隔离父 ClassLoader（如 org.h2.Driver 等内置驱动）
            List<String> classes = readDriverServicesFromJar(jarFile);
            jarLoaders.put(name, loader);
            jarDriverClasses.put(name, classes);
            log.info("Loaded external JDBC jar [{}], discovered drivers={}", name, classes);
        } catch (Exception e) {
            log.error("Failed to load external driver jar: {}", name, e);
        }
    }

    static List<String> readDriverServicesFromJar(File jarFile) throws Exception {
        Set<String> discovered = new LinkedHashSet<String>();
        try (JarFile jf = new JarFile(jarFile)) {
            JarEntry entry = jf.getJarEntry(DRIVER_SERVICE_ENTRY);
            if (entry != null) {
                try (BufferedReader reader = new BufferedReader(
                        new InputStreamReader(jf.getInputStream(entry), StandardCharsets.UTF_8))) {
                    String line;
                    while ((line = reader.readLine()) != null) {
                        int commentIdx = line.indexOf('#');
                        if (commentIdx >= 0) {
                            line = line.substring(0, commentIdx);
                        }
                        String trimmed = line.trim();
                        if (!trimmed.isEmpty()) {
                            discovered.add(trimmed);
                        }
                    }
                }
            }
        }
        return new ArrayList<String>(discovered);
    }

    static void validateDriverClassAllowed(String driverClassName) {
        if (driverClassName == null || driverClassName.trim().isEmpty()) {
            throw new BizException(ErrorCode.INVALID_PARAM, "JDBC 驱动类名不能为空");
        }
        String cls = driverClassName.trim();
        if (!VALID_CLASS_NAME_PATTERN.matcher(cls).matches()) {
            throw new BizException(ErrorCode.INVALID_PARAM, "非法 JDBC 驱动类名格式: " + cls);
        }
        for (String prefix : ALLOWED_DRIVER_PREFIXES) {
            if (cls.startsWith(prefix)) {
                return;
            }
        }
        throw new BizException(ErrorCode.INVALID_PARAM, "拒绝加载非白名单 JDBC 驱动类: " + cls);
    }

    private Driver loadValidatedDriver(String rawClassName, ClassLoader loader) throws Exception {
        String clsName = rawClassName != null ? rawClassName.trim() : "";
        validateDriverClassAllowed(clsName);
        ClassLoader effectiveLoader = loader != null ? loader : Thread.currentThread().getContextClassLoader();
        // 先以 initialize=false 加载并验证实现了 java.sql.Driver，避免触发非驱动类的 static{} 初始化逻辑
        Class<?> clazz = Class.forName(clsName, false, effectiveLoader);
        if (!Driver.class.isAssignableFrom(clazz)
                || clazz.isInterface()
                || Modifier.isAbstract(clazz.getModifiers())) {
            throw new BizException(ErrorCode.INVALID_PARAM,
                    "指定的类不是合法的 java.sql.Driver 实现: " + clsName);
        }
        Class<?> initialized = Class.forName(clsName, true, effectiveLoader);
        Driver raw = (Driver) initialized.getDeclaredConstructor().newInstance();
        return new DriverShim(raw);
    }

    public Driver resolveDriver(String driverJar, String driverClassName) {
        try {
            if (driverJar != null && !driverJar.trim().isEmpty()) {
                String jarName = driverJar.trim();
                if (jarName.contains("/") || jarName.contains("\\") || jarName.contains("..")) {
                    throw new BizException(ErrorCode.INVALID_PARAM, "非法外置驱动文件名: " + jarName);
                }
                URLClassLoader loader = jarLoaders.get(jarName);
                if (loader == null) {
                    reload();
                    loader = jarLoaders.get(jarName);
                }
                if (loader == null) {
                    throw new BizException(ErrorCode.DRIVER_LOAD_ERR,
                            "External driver jar not found in ./drivers/: " + jarName);
                }
                String clsName = driverClassName;
                if (clsName == null || clsName.trim().isEmpty()) {
                    List<String> discovered = jarDriverClasses.get(jarName);
                    if (discovered != null && !discovered.isEmpty()) {
                        clsName = discovered.get(0);
                    }
                }
                if (clsName == null || clsName.trim().isEmpty()) {
                    throw new BizException(ErrorCode.DRIVER_LOAD_ERR,
                            "No JDBC Driver class specified or discovered in jar: " + jarName);
                }
                return loadValidatedDriver(clsName, loader);
            }
            if (driverClassName != null && !driverClassName.trim().isEmpty()) {
                return loadValidatedDriver(driverClassName, Thread.currentThread().getContextClassLoader());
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
