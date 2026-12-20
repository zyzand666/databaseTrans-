package com.company.migrator.spi.model;

import java.util.ArrayList;
import java.util.List;
import lombok.AllArgsConstructor;
import lombok.Data;
import lombok.NoArgsConstructor;

@Data
@NoArgsConstructor
@AllArgsConstructor
public class BoundSql {
    private String sql;
    private List<Object> params = new ArrayList<Object>();
}
