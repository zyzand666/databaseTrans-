package com.company.migrator.mcp;

import com.company.migrator.common.ClientIpUtil;
import com.company.migrator.config.WorkDirManager;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.util.LinkedHashMap;
import java.util.Map;
import javax.annotation.PostConstruct;
import javax.servlet.http.HttpServletRequest;
import lombok.Data;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;

/**
 * MCP 运行时开关与可选访问口令策略服务。
 * 持久化到 {@code <workDir>/mcp-config.json}，修改即刻热生效，零管控库表结构变更。
 * 口令为空表示内网免密模式；配置口令后校验 Authorization: Bearer / X-MIG-AI-Token / ?token=。
 */
@Service
public class McpAccessPolicyService {
    private static final Logger log = LoggerFactory.getLogger(McpAccessPolicyService.class);
    private static final String CONFIG_FILE = "mcp-config.json";

    private final WorkDirManager workDirManager;
    private final ObjectMapper objectMapper;
    private final Object lock = new Object();

    private volatile boolean enabled = true;
    private volatile String token = "";

    public McpAccessPolicyService(WorkDirManager workDirManager, ObjectMapper objectMapper) {
        this.workDirManager = workDirManager;
        this.objectMapper = objectMapper;
    }

    @PostConstruct
    public void loadConfig() {
        Path file = getConfigFile();
        if (!Files.exists(file)) {
            return;
        }
        try {
            String json = new String(Files.readAllBytes(file), StandardCharsets.UTF_8);
            McpPolicyConfig saved = objectMapper.readValue(json, McpPolicyConfig.class);
            if (saved != null) {
                this.enabled = saved.getEnabled() == null || saved.getEnabled().booleanValue();
                this.token = saved.getToken() == null ? "" : saved.getToken().trim();
                log.info("Loaded MCP access policy from {}: enabled={}, tokenRequired={}",
                        file.toAbsolutePath(), this.enabled, !this.token.isEmpty());
            }
        } catch (Exception e) {
            log.warn("Failed to load MCP access policy from {}, using defaults: {}",
                    file.toAbsolutePath(), e.getMessage());
        }
    }

    public boolean isEnabled() {
        return enabled;
    }

    public String currentToken() {
        return token == null ? "" : token;
    }

    public Map<String, Object> updateConfig(Boolean nextEnabled, String nextToken, boolean clearToken) {
        synchronized (lock) {
            if (nextEnabled != null) {
                this.enabled = nextEnabled.booleanValue();
            }
            if (clearToken) {
                this.token = "";
            } else if (nextToken != null) {
                String trimmed = nextToken.trim();
                if (trimmed.length() > 128) {
                    throw new McpAccessException(
                            HttpStatus.BAD_REQUEST,
                            "MCP_TOKEN_TOO_LONG",
                            "访问口令长度不能超过 128 个字符"
                    );
                }
                this.token = trimmed;
            }
            persistLocked();
            return configView();
        }
    }

    public Map<String, Object> configView() {
        String curToken = currentToken();
        boolean tokenRequired = !curToken.isEmpty();
        Map<String, Object> out = new LinkedHashMap<String, Object>();
        out.put("enabled", Boolean.valueOf(enabled));
        out.put("tokenRequired", Boolean.valueOf(tokenRequired));
        out.put("tokenPreview", tokenRequired ? maskToken(curToken) : "");
        return out;
    }

    public void verifyRequestAccess(HttpServletRequest request) {
        if (!enabled) {
            throw new McpAccessException(
                    HttpStatus.FORBIDDEN,
                    "MCP_ACCESS_DISABLED",
                    "MCP 服务已被管理员关闭，请在前端「AI / MCP 接入」页面重新开启"
            );
        }
        String expected = currentToken();
        if (expected.isEmpty()) {
            return;
        }
        String provided = extractToken(request);
        if (provided.isEmpty()) {
            throw new McpAccessException(
                    HttpStatus.UNAUTHORIZED,
                    "MCP_TOKEN_REQUIRED",
                    "当前环境已启用 MCP 访问口令，请通过 Authorization: Bearer <token>、X-MIG-AI-Token 或 ?token= 提供口令"
            );
        }
        if (!constantTimeEquals(expected, provided)) {
            throw new McpAccessException(
                    HttpStatus.UNAUTHORIZED,
                    "MCP_TOKEN_INVALID",
                    "MCP 访问口令校验未通过"
            );
        }
    }

    public String extractToken(HttpServletRequest request) {
        if (request == null) {
            return "";
        }
        String auth = request.getHeader("Authorization");
        if (auth != null) {
            String trimmed = auth.trim();
            if (trimmed.length() > 7 && "bearer ".equalsIgnoreCase(trimmed.substring(0, 7))) {
                return trimmed.substring(7).trim();
            }
        }
        String headerToken = request.getHeader("X-MIG-AI-Token");
        if (headerToken != null && !headerToken.trim().isEmpty()) {
            return headerToken.trim();
        }
        String paramToken = request.getParameter("token");
        if (paramToken != null && !paramToken.trim().isEmpty()) {
            return paramToken.trim();
        }
        return "";
    }

    public String resolveClientIp(HttpServletRequest request) {
        if (request != null) {
            String xff = request.getHeader("X-Forwarded-For");
            if (xff != null && !xff.trim().isEmpty()) {
                int comma = xff.indexOf(',');
                return (comma > 0 ? xff.substring(0, comma) : xff).trim();
            }
            String xri = request.getHeader("X-Real-IP");
            if (xri != null && !xri.trim().isEmpty()) {
                return xri.trim();
            }
            if (request.getRemoteAddr() != null) {
                return request.getRemoteAddr();
            }
        }
        String fallback = ClientIpUtil.getCurrentClientIp();
        return fallback != null ? fallback : "127.0.0.1";
    }

    private void persistLocked() {
        Path file = getConfigFile();
        try {
            Files.createDirectories(file.getParent());
            McpPolicyConfig cfg = new McpPolicyConfig();
            cfg.setEnabled(Boolean.valueOf(this.enabled));
            cfg.setToken(this.token);
            String json = objectMapper.writerWithDefaultPrettyPrinter().writeValueAsString(cfg);
            Path tmp = file.resolveSibling(CONFIG_FILE + ".tmp");
            Files.write(tmp, json.getBytes(StandardCharsets.UTF_8));
            try {
                Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
            } catch (Exception atomicEx) {
                Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING);
            }
        } catch (Exception e) {
            log.warn("Failed to persist MCP access policy to {}: {}", file.toAbsolutePath(), e.getMessage());
        }
    }

    private Path getConfigFile() {
        return workDirManager.getWorkDir().resolve(CONFIG_FILE);
    }

    private static boolean constantTimeEquals(String a, String b) {
        return MessageDigest.isEqual(
                a.getBytes(StandardCharsets.UTF_8),
                b.getBytes(StandardCharsets.UTF_8)
        );
    }

    private static String maskToken(String raw) {
        if (raw == null || raw.isEmpty()) return "";
        if (raw.length() <= 6) return "******";
        return raw.substring(0, 3) + "****" + raw.substring(raw.length() - 3);
    }

    @Data
    public static class McpPolicyConfig {
        private Boolean enabled = Boolean.TRUE;
        private String token = "";
    }
}
