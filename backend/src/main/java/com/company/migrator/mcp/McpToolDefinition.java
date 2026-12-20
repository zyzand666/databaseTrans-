package com.company.migrator.mcp;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 统一 MCP 聚合工具定义元数据，供 MCP {@code tools/list} 与前端「AI / MCP 接入」中心共用。
 */
public class McpToolDefinition {
    public static final String ACCESS_READ = "READ";
    public static final String ACCESS_CONTROLLED_WRITE = "CONTROLLED_WRITE";

    private final String name;
    private final String title;
    private final String category;
    private final String categoryLabel;
    private final String accessMode;
    private final String description;
    private final String safetyConstraint;
    private final Map<String, Object> inputSchema;
    private final Map<String, Object> exampleArguments;

    public McpToolDefinition(
            String name,
            String title,
            String category,
            String categoryLabel,
            String accessMode,
            String description,
            String safetyConstraint,
            Map<String, Object> inputSchema,
            Map<String, Object> exampleArguments
    ) {
        this.name = name;
        this.title = title;
        this.category = category;
        this.categoryLabel = categoryLabel;
        this.accessMode = accessMode;
        this.description = description;
        this.safetyConstraint = safetyConstraint;
        this.inputSchema = inputSchema == null
                ? Collections.<String, Object>emptyMap()
                : Collections.unmodifiableMap(new LinkedHashMap<String, Object>(inputSchema));
        this.exampleArguments = exampleArguments == null
                ? Collections.<String, Object>emptyMap()
                : Collections.unmodifiableMap(new LinkedHashMap<String, Object>(exampleArguments));
    }

    public String getName() {
        return name;
    }

    public String getTitle() {
        return title;
    }

    public String getCategory() {
        return category;
    }

    public String getCategoryLabel() {
        return categoryLabel;
    }

    public String getAccessMode() {
        return accessMode;
    }

    public String getDescription() {
        return description;
    }

    public String getSafetyConstraint() {
        return safetyConstraint;
    }

    public Map<String, Object> getInputSchema() {
        return inputSchema;
    }

    public Map<String, Object> getExampleArguments() {
        return exampleArguments;
    }

    public boolean isReadOnly() {
        return ACCESS_READ.equals(accessMode);
    }

    /** 转换为标准 MCP tools/list 描述对象（保持精简以节省 128k 模型上下文）。 */
    public Map<String, Object> toMcpToolDescriptor() {
        Map<String, Object> m = new LinkedHashMap<String, Object>();
        m.put("name", name);
        m.put("description", description);
        m.put("inputSchema", inputSchema);
        Map<String, Object> annotations = new LinkedHashMap<String, Object>();
        annotations.put("title", title);
        annotations.put("readOnlyHint", Boolean.valueOf(isReadOnly()));
        annotations.put("destructiveHint", Boolean.FALSE);
        annotations.put("idempotentHint", Boolean.valueOf(isReadOnly()));
        annotations.put("openWorldHint", Boolean.FALSE);
        m.put("annotations", annotations);
        return m;
    }

    /** 转换为前端工具目录展示对象。 */
    public Map<String, Object> toCatalogView() {
        Map<String, Object> m = new LinkedHashMap<String, Object>();
        m.put("name", name);
        m.put("title", title);
        m.put("category", category);
        m.put("categoryLabel", categoryLabel);
        m.put("accessMode", accessMode);
        m.put("description", description);
        m.put("safetyConstraint", safetyConstraint);
        m.put("inputSchema", inputSchema);
        m.put("exampleArguments", exampleArguments);
        return m;
    }
}
