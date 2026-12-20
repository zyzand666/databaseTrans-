package com.company.migrator;

import org.mybatis.spring.annotation.MapperScan;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.scheduling.annotation.EnableScheduling;

@SpringBootApplication
@MapperScan("com.company.migrator.mapper")
@EnableScheduling
public class MigratorApplication {

    public static void main(String[] args) {
        // Disable Oracle RAC FAN/ONS auto-subscription by default to avoid "ONS configuration failed" behind firewalls/tunnels
        if (System.getProperty("oracle.jdbc.fanEnabled") == null) {
            System.setProperty("oracle.jdbc.fanEnabled", "false");
        }
        SpringApplication.run(MigratorApplication.class, args);
    }
}
