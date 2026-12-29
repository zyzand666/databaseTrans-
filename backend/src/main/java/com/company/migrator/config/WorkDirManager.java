package com.company.migrator.config;

import com.company.migrator.common.AesGcmCryptoUtil;
import com.company.migrator.common.SnowflakeIdGenerator;
import java.io.IOException;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.Locale;
import javax.annotation.PostConstruct;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

@Configuration
public class WorkDirManager {
    private static final Logger log = LoggerFactory.getLogger(WorkDirManager.class);

    private final MigratorProperties properties;

    public WorkDirManager(MigratorProperties properties) {
        this.properties = properties;
    }

    @PostConstruct
    public void initDirectories() {
        try {
            Path work = getWorkDir();
            Files.createDirectories(work);
            Files.createDirectories(work.resolve("idmap"));
            Files.createDirectories(work.resolve("dirty"));
            Files.createDirectories(work.resolve("logs"));
            Files.createDirectories(getTmpDir());
            Files.createDirectories(getDriversDir());
            cleanupOrphanTempFiles();
            log.info("Initialized workDir={}, driversDir={}", work.toAbsolutePath(), getDriversDir().toAbsolutePath());
        } catch (IOException e) {
            throw new IllegalStateException("Failed to initialize working directories", e);
        }
    }

    /**
     * Safely removes crash-orphan OffHeapLookupStore temporary MapDB files (lookup_l2_*.db* and lkp-*.db*)
     * left inside <workDir>/tmp after an abrupt JVM termination / OOM / Windows console close.
     * Strictly ignores subdirectories, idmap.db, and any non-lookup temp files.
     */
    public int cleanupOrphanTempFiles() {
        Path tmpDir = getTmpDir();
        if (!Files.isDirectory(tmpDir)) {
            return 0;
        }
        int deletedCount = 0;
        long reclaimedBytes = 0L;
        try (DirectoryStream<Path> stream = Files.newDirectoryStream(tmpDir)) {
            for (Path entry : stream) {
                if (entry == null || !Files.isRegularFile(entry)) {
                    continue;
                }
                Path fileNamePath = entry.getFileName();
                if (fileNamePath == null) {
                    continue;
                }
                String lower = fileNamePath.toString().toLowerCase(Locale.ROOT);
                if (!isOrphanLookupTempFileName(lower)) {
                    continue;
                }
                try {
                    long size = 0L;
                    try {
                        size = Files.size(entry);
                    } catch (IOException ignored) {
                    }
                    if (Files.deleteIfExists(entry)) {
                        deletedCount++;
                        reclaimedBytes += size;
                    }
                } catch (Exception ex) {
                    log.debug("Skipped locked or undeletable orphan temp file {}: {}", entry, ex.getMessage());
                }
            }
        } catch (IOException ex) {
            log.warn("Failed to scan tmp dir {} for crash-orphan lookup files: {}", tmpDir, ex.getMessage());
        }
        if (deletedCount > 0) {
            log.info("Startup tmp cleanup removed {} crash-orphan lookup temp file(s) from {} (reclaimed {} KB)",
                    deletedCount, tmpDir.toAbsolutePath(), (reclaimedBytes + 1023L) / 1024L);
        }
        return deletedCount;
    }

    static boolean isOrphanLookupTempFileName(String lowerFileName) {
        if (lowerFileName == null || lowerFileName.isEmpty()) {
            return false;
        }
        if ("idmap.db".equals(lowerFileName) || lowerFileName.startsWith("idmap.db.")) {
            return false;
        }
        boolean hasLookupPrefix = lowerFileName.startsWith("lookup_l2_")
                || lowerFileName.startsWith("lkp-")
                || lowerFileName.startsWith("fullverify_");
        if (!hasLookupPrefix) {
            return false;
        }
        return lowerFileName.endsWith(".db") || lowerFileName.contains(".db.");
    }

    public Path getWorkDir() {
        return Paths.get(properties.getWorkDir());
    }

    public Path getTmpDir() {
        return getWorkDir().resolve("tmp");
    }

    public Path getDriversDir() {
        return Paths.get(properties.getDriversDir());
    }

    public Path getIdMapDir(String batchNo) {
        return getWorkDir().resolve("idmap").resolve(batchNo);
    }

    public Path getDirtyDir(String batchNo) {
        return getWorkDir().resolve("dirty").resolve(batchNo);
    }

    @Bean
    public AesGcmCryptoUtil aesGcmCryptoUtil() {
        return new AesGcmCryptoUtil(getWorkDir());
    }

    @Bean
    public SnowflakeIdGenerator snowflakeIdGenerator() {
        return new SnowflakeIdGenerator(1L);
    }
}
