package com.company.migrator.spi.model;

import lombok.AllArgsConstructor;
import lombok.Data;
import lombok.NoArgsConstructor;

@Data
@NoArgsConstructor
@AllArgsConstructor
public class SequenceMeta {
    private String sequenceName;
    private Long currentValue;
    private Long maxTableValue;
}
