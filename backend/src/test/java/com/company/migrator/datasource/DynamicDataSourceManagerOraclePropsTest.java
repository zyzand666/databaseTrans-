package com.company.migrator.datasource;

import java.util.Properties;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Test;

class DynamicDataSourceManagerOraclePropsTest {

    @Test
    void testSanitizeOracleTnsIdentifier() {
        Assertions.assertEquals("win", DynamicDataSourceManager.sanitizeOracleTnsIdentifier("win", "migrator"));
        Assertions.assertEquals("migrator", DynamicDataSourceManager.sanitizeOracleTnsIdentifier("张三", "migrator"));
        Assertions.assertEquals("migrator", DynamicDataSourceManager.sanitizeOracleTnsIdentifier("李四(办公)", "migrator"));
        Assertions.assertEquals("DESKTOP-PC01",
                DynamicDataSourceManager.sanitizeOracleTnsIdentifier("DESKTOP-PC01 (张三)", "migrator-host"));
        Assertions.assertEquals("migrator", DynamicDataSourceManager.sanitizeOracleTnsIdentifier("   ", "migrator"));
        Assertions.assertEquals(30,
                DynamicDataSourceManager.sanitizeOracleTnsIdentifier("abcdefghijklmnopqrstuvwxyz0123456789", "migrator").length());
    }

    @Test
    void testApplySafeOracleClientIdentityWithChineseUserName() {
        String originalUser = System.getProperty("user.name");
        try {
            System.setProperty("user.name", "张三测试");
            Properties props = new Properties();
            DynamicDataSourceManager.applySafeOracleClientIdentity(props, "jdbc:oracle:thin:@192.168.1.10:1521:orcl");
            Assertions.assertEquals("migrator", props.getProperty("v$session.osuser"));
            Assertions.assertEquals("DBMigrator", props.getProperty("v$session.program"));
        } finally {
            if (originalUser != null) {
                System.setProperty("user.name", originalUser);
            }
        }
    }
}
