package com.company.migrator.mcp;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 精简 JSON Schema 构造器，避免冗长手写 Map 并保持 128k 上下文精炼。
 */
public class McpSchemaBuilder {
    private final Map<String, Object> properties = new LinkedHashMap<String, Object>();
    private final List<String> required = new ArrayList<String>();

    public static McpSchemaBuilder object() {
        return new McpSchemaBuilder();
    }

    public McpSchemaBuilder stringProp(String name, String desc, boolean req) {
        Map<String, Object> p = new LinkedHashMap<String, Object>();
        p.put("type", "string");
        p.put("description", desc);
        properties.put(name, p);
        if (req) required.add(name);
        return this;
    }

    public McpSchemaBuilder enumProp(String name, String desc, List<String> values, boolean req) {
        Map<String, Object> p = new LinkedHashMap<String, Object>();
        p.put("type", "string");
        p.put("enum", values);
        p.put("description", desc);
        properties.put(name, p);
        if (req) required.add(name);
        return this;
    }

    public McpSchemaBuilder intProp(String name, String desc, boolean req) {
        Map<String, Object> p = new LinkedHashMap<String, Object>();
        p.put("type", "integer");
        p.put("description", desc);
        properties.put(name, p);
        if (req) required.add(name);
        return this;
    }

    public McpSchemaBuilder numberProp(String name, String desc, boolean req) {
        Map<String, Object> p = new LinkedHashMap<String, Object>();
        p.put("type", "number");
        p.put("description", desc);
        properties.put(name, p);
        if (req) required.add(name);
        return this;
    }

    public McpSchemaBuilder boolProp(String name, String desc, boolean req) {
        Map<String, Object> p = new LinkedHashMap<String, Object>();
        p.put("type", "boolean");
        p.put("description", desc);
        properties.put(name, p);
        if (req) required.add(name);
        return this;
    }

    public McpSchemaBuilder stringArrayProp(String name, String desc, boolean req) {
        Map<String, Object> item = new LinkedHashMap<String, Object>();
        item.put("type", "string");
        Map<String, Object> p = new LinkedHashMap<String, Object>();
        p.put("type", "array");
        p.put("items", item);
        p.put("description", desc);
        properties.put(name, p);
        if (req) required.add(name);
        return this;
    }

    public McpSchemaBuilder objectArrayProp(String name, String desc, boolean req) {
        Map<String, Object> item = new LinkedHashMap<String, Object>();
        item.put("type", "object");
        Map<String, Object> p = new LinkedHashMap<String, Object>();
        p.put("type", "array");
        p.put("items", item);
        p.put("description", desc);
        properties.put(name, p);
        if (req) required.add(name);
        return this;
    }

    public McpSchemaBuilder objectProp(String name, String desc, boolean req) {
        Map<String, Object> p = new LinkedHashMap<String, Object>();
        p.put("type", "object");
        p.put("description", desc);
        properties.put(name, p);
        if (req) required.add(name);
        return this;
    }

    public Map<String, Object> build() {
        Map<String, Object> schema = new LinkedHashMap<String, Object>();
        schema.put("type", "object");
        schema.put("properties", properties);
        if (!required.isEmpty()) {
            schema.put("required", required);
        }
        return schema;
    }

    public static Map<String, Object> example(Object... kvPairs) {
        Map<String, Object> m = new LinkedHashMap<String, Object>();
        if (kvPairs != null) {
            for (int i = 0; i + 1 < kvPairs.length; i += 2) {
                m.put(String.valueOf(kvPairs[i]), kvPairs[i + 1]);
            }
        }
        return m;
    }

    public static List<String> list(String... items) {
        return Arrays.asList(items);
    }
}
