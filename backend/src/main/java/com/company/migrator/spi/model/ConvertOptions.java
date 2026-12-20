package com.company.migrator.spi.model;

import lombok.Data;

@Data
public class ConvertOptions {
    private boolean stripNul = true;
    private String onExceedLen = "ERROR"; // ERROR or TRUNCATE
}
