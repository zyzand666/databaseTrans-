package com.company.migrator.config;

import com.baomidou.mybatisplus.annotation.DbType;
import com.baomidou.mybatisplus.extension.plugins.MybatisPlusInterceptor;
import com.baomidou.mybatisplus.extension.plugins.inner.PaginationInnerInterceptor;
import com.baomidou.mybatisplus.extension.plugins.pagination.DialectFactory;
import com.baomidou.mybatisplus.extension.plugins.pagination.dialects.IDialect;
import org.apache.ibatis.executor.Executor;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

@Configuration
public class MyBatisPlusConfig {

    @Bean
    public MybatisPlusInterceptor mybatisPlusInterceptor(final HotSwappableControlDataSource controlDs) {
        MybatisPlusInterceptor interceptor = new MybatisPlusInterceptor();
        PaginationInnerInterceptor pagination = new PaginationInnerInterceptor() {
            @Override
            protected IDialect findIDialect(Executor executor) {
                return DialectFactory.getDialect(mapDbType(controlDs.getCurrentDbType()));
            }
        };
        interceptor.addInnerInterceptor(pagination);
        return interceptor;
    }

    private static DbType mapDbType(String dbType) {
        if (dbType == null) {
            return DbType.H2;
        }
        String u = dbType.trim().toUpperCase();
        if ("DM8".equals(u) || "DM".equals(u)) return DbType.DM;
        if ("OPENGAUSS".equals(u) || "GAUSSDB".equals(u) || "POSTGRESQL".equals(u)) return DbType.POSTGRE_SQL;
        if ("MYSQL".equals(u)) return DbType.MYSQL;
        if ("ORACLE".equals(u)) return DbType.ORACLE;
        return DbType.H2;
    }
}
