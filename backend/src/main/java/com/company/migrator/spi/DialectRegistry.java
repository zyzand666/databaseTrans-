package com.company.migrator.spi;

import com.company.migrator.spi.model.DialectDescriptor;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import org.springframework.stereotype.Component;

@Component
public class DialectRegistry {
    private final Map<String, DbDialect> dialects = new LinkedHashMap<String, DbDialect>();
    private DbDialect fallback;

    public DialectRegistry(List<DbDialect> dialectList) {
        if (dialectList != null) {
            for (DbDialect d : dialectList) {
                if (d == null || d.dbType() == null) {
                    continue;
                }
                String key = d.dbType().trim().toUpperCase(Locale.ROOT);
                dialects.put(key, d);
                if ("GENERIC".equals(key)) {
                    fallback = d;
                }
            }
        }
        // Alias GAUSSDB / POSTGRESQL / PG / POSTGRES -> OPENGAUSS, DM / DAMENG -> DM8, MARIADB -> MYSQL
        if (dialects.containsKey("OPENGAUSS")) {
            DbDialect og = dialects.get("OPENGAUSS");
            dialects.put("GAUSSDB", og);
            dialects.putIfAbsent("POSTGRESQL", og);
            dialects.putIfAbsent("PG", og);
            dialects.putIfAbsent("POSTGRES", og);
        }
        if (dialects.containsKey("DM8")) {
            dialects.put("DM", dialects.get("DM8"));
            dialects.put("DAMENG", dialects.get("DM8"));
        }
        if (dialects.containsKey("MYSQL")) {
            DbDialect mysql = dialects.get("MYSQL");
            dialects.putIfAbsent("MARIADB", mysql);
        }
    }

    public DbDialect get(String dbType) {
        if (dbType == null || dbType.trim().isEmpty()) {
            return fallback;
        }
        DbDialect found = dialects.get(dbType.trim().toUpperCase(Locale.ROOT));
        return found != null ? found : fallback;
    }

    public List<DialectDescriptor> listDescriptors() {
        List<DialectDescriptor> result = new ArrayList<DialectDescriptor>();
        String[] preferredOrder = new String[]{"ORACLE", "OPENGAUSS", "DM8", "MYSQL", "H2", "GENERIC"};
        for (String key : preferredOrder) {
            DbDialect d = dialects.get(key);
            if (d != null) {
                result.add(d.descriptor());
            }
        }
        for (Map.Entry<String, DbDialect> e : dialects.entrySet()) {
            String k = e.getKey();
            if ("GAUSSDB".equals(k) || "POSTGRESQL".equals(k) || "PG".equals(k) || "POSTGRES".equals(k)
                    || "DM".equals(k) || "DAMENG".equals(k) || "MARIADB".equals(k)
                    || "ORACLE".equals(k) || "OPENGAUSS".equals(k) || "DM8".equals(k)
                    || "MYSQL".equals(k) || "H2".equals(k) || "GENERIC".equals(k)) {
                continue;
            }
            result.add(e.getValue().descriptor());
        }
        return result;
    }
}
