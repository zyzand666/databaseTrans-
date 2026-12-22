package com.company.migrator.config;

import com.zaxxer.hikari.HikariDataSource;
import java.sql.Connection;
import java.sql.SQLException;
import javax.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.datasource.AbstractDataSource;

/**
 * 支持在线热切换的管控库 DataSource 代理。
 * 切换存储库时自动平滑替换底层 HikariCP 连接池并释放旧连接池，无需重启即可生效。
 */
public class HotSwappableControlDataSource extends AbstractDataSource {
    private static final Logger log = LoggerFactory.getLogger(HotSwappableControlDataSource.class);

    private volatile HikariDataSource delegate;
    private volatile MetaStoreConfig currentConfig;

    public HotSwappableControlDataSource(HikariDataSource initialDelegate, MetaStoreConfig initialConfig) {
        this.delegate = initialDelegate;
        this.currentConfig = initialConfig;
    }

    @Override
    public Connection getConnection() throws SQLException {
        return delegate.getConnection();
    }

    @Override
    public Connection getConnection(String username, String password) throws SQLException {
        return delegate.getConnection(username, password);
    }

    public MetaStoreConfig getCurrentConfig() {
        return currentConfig;
    }

    public String getCurrentDbType() {
        MetaStoreConfig cfg = currentConfig;
        return cfg != null && cfg.getDbType() != null ? cfg.getDbType().toUpperCase() : "H2";
    }

    public HikariDataSource getActivePool() {
        return this.delegate;
    }

    public synchronized void hotSwap(HikariDataSource nextPool, MetaStoreConfig nextConfig) {
        HikariDataSource old = this.delegate;
        this.delegate = nextPool;
        this.currentConfig = nextConfig;
        log.info("Hot-swapped control-plane DataSource -> {} ({})", nextConfig.getDbType(), nextConfig.getJdbcUrl());
        if (old != null && old != nextPool) {
            try {
                old.close();
            } catch (Exception e) {
                log.warn("Failed closing previous control-plane pool cleanly: {}", e.getMessage());
            }
        }
    }

    @PreDestroy
    public void close() {
        HikariDataSource cur = this.delegate;
        if (cur != null && !cur.isClosed()) {
            try {
                cur.close();
            } catch (Exception ignored) {
            }
        }
    }
}
