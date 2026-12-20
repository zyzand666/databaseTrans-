package com.company.migrator.config;

import com.company.migrator.common.AesGcmCryptoUtil;
import com.company.migrator.common.SnowflakeIdGenerator;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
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
            Files.createDirectories(getDriversDir());
            log.info("Initialized workDir={}, driversDir={}", work.toAbsolutePath(), getDriversDir().toAbsolutePath());
        } catch (IOException e) {
            throw new IllegalStateException("Failed to initialize working directories", e);
        }
    }

    public Path getWorkDir() {
        return Paths.get(properties.getWorkDir());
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
