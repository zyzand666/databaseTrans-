package com.company.migrator.spi.model;

import lombok.AllArgsConstructor;
import lombok.Data;
import lombok.NoArgsConstructor;

@Data
@NoArgsConstructor
@AllArgsConstructor
public class DialectDescriptor {
    private String dbType;
    private String displayName;
    private int defaultPort;
    private String defaultDriverClass;
    private String jdbcUrlTemplate;
    private boolean builtInDriver;
}
