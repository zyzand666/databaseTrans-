package com.company.migrator.spi;

import com.company.migrator.spi.model.CanonicalType;
import com.company.migrator.spi.model.ColumnMeta;
import com.company.migrator.spi.model.ConvertOptions;
import java.sql.ResultSet;
import java.sql.SQLException;

public interface TypeMapper {
    CanonicalType toCanonical(ColumnMeta columnMeta);
    Object readValue(ResultSet rs, int colIndex, ColumnMeta meta) throws SQLException;
    Object convertForTarget(Object value, ColumnMeta targetCol, ConvertOptions options);
}
