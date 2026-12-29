package com.company.migrator.mcp;

import com.company.migrator.common.Result;
import com.company.migrator.service.AuditLogService;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import javax.servlet.http.HttpServletRequest;
import javax.servlet.http.HttpServletResponse;
import lombok.Data;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

/**
 * 纯 Java 8 零 SDK 原生 Model Context Protocol (MCP) Server 控制器，
 * 专为 128k 上下文内网大模型 + IDEA 插件 Streamable HTTP 接入优化。
 *
 * <ul>
 *   <li><b>Streamable HTTP</b>：{@code POST /mcp} 与 {@code DELETE /mcp}（推荐，适配 IDEA 插件 / Cursor / Cline / 内网网关）；</li>
 *   <li><b>Legacy HTTP+SSE</b>：{@code GET /mcp/sse} 与 {@code POST /mcp/messages?sessionId=...}（兼容 Dify / FastGPT）；</li>
 *   <li><b>前端管理 API</b>：{@code GET /api/mcp/overview}、{@code PUT /api/mcp/config}、{@code POST /api/mcp/tools/{name}/test}。</li>
 * </ul>
 */
@RestController
public class McpServerController {
    private static final String PROTOCOL_VERSION = "2024-11-05";
    private static final String SERVER_NAME = "db-migrator";
    private static final String SERVER_VERSION = "1.0.0";
    private static final long SSE_TIMEOUT_MS = 30 * 60 * 1000L;
    private static final int MAX_SESSION_PROFILES = 1024;
    /** 针对 128k 上下文模型设置单次工具返回硬上限（约 6k~8k tokens），防止单次调用撑爆上下文。 */
    private static final int MAX_TOOL_RESPONSE_CHARS = 24_000;
    private static final int[][] COMPACT_TIERS = new int[][]{
            {15, 2000},
            {8, 1000},
            {5, 500},
            {3, 250},
            {2, 120}
    };

    private final McpToolService toolService;
    private final McpAccessPolicyService policyService;
    private final McpKnowledgeProvider knowledgeProvider;
    private final McpUiPlaybookProvider uiPlaybookProvider;
    private final AuditLogService auditLogService;
    private final ObjectMapper objectMapper;
    private final int serverPort;

    private final Map<String, SseEmitter> sseSessions = new ConcurrentHashMap<String, SseEmitter>();
    private final Map<String, String> sseSessionTokenFingerprints = new ConcurrentHashMap<String, String>();
    private final Map<String, String> sessionProfiles = Collections.synchronizedMap(
            new LinkedHashMap<String, String>(128, 0.75f, true) {
                @Override
                protected boolean removeEldestEntry(Map.Entry<String, String> eldest) {
                    return size() > MAX_SESSION_PROFILES;
                }
            }
    );
    private final Map<String, String> sessionProtocols = Collections.synchronizedMap(
            new LinkedHashMap<String, String>(128, 0.75f, true) {
                @Override
                protected boolean removeEldestEntry(Map.Entry<String, String> eldest) {
                    return size() > MAX_SESSION_PROFILES;
                }
            }
    );

    public McpServerController(
            McpToolService toolService,
            McpAccessPolicyService policyService,
            McpKnowledgeProvider knowledgeProvider,
            McpUiPlaybookProvider uiPlaybookProvider,
            AuditLogService auditLogService,
            ObjectMapper objectMapper,
            @Value("${server.port:8899}") int serverPort
    ) {
        this.toolService = toolService;
        this.policyService = policyService;
        this.knowledgeProvider = knowledgeProvider;
        this.uiPlaybookProvider = uiPlaybookProvider;
        this.auditLogService = auditLogService;
        this.objectMapper = objectMapper;
        this.serverPort = serverPort > 0 ? serverPort : 8899;
    }

    @ExceptionHandler(McpAccessException.class)
    public void handleAccessException(McpAccessException ex, HttpServletResponse response) throws IOException {
        response.setStatus(ex.getHttpStatus().value());
        response.setContentType("application/json;charset=UTF-8");
        Map<String, Object> err = new LinkedHashMap<String, Object>();
        err.put("code", Integer.valueOf(ex.getHttpStatus().value()));
        err.put("errorCode", ex.getErrorCode());
        err.put("message", ex.getMessage());
        objectMapper.writeValue(response.getWriter(), err);
    }

    @ExceptionHandler(HttpMessageNotReadableException.class)
    public void handleMalformedJson(HttpMessageNotReadableException ex, HttpServletResponse response) throws IOException {
        response.setStatus(HttpStatus.BAD_REQUEST.value());
        response.setContentType("application/json;charset=UTF-8");
        objectMapper.writeValue(response.getWriter(), jsonRpcError(null, -32700, "Parse error"));
    }

    // ==================== Streamable HTTP (主接入端点) ====================

    @PostMapping(value = "/mcp", produces = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<Object> streamableHttp(
            @RequestBody(required = false) Map<String, Object> body,
            @RequestHeader(name = "Mcp-Session-Id", required = false) String sessionId,
            @RequestHeader(name = "X-MIG-AI-Profile", required = false) String profileHeader,
            @RequestParam(name = "profile", required = false) String profileParam,
            HttpServletRequest request
    ) {
        String clientIp = policyService.resolveClientIp(request);
        verifyAccessOrLogDenied(request, "MCP_HTTP", "/mcp", clientIp);

        if (body == null || body.isEmpty()) {
            return ResponseEntity.badRequest().body(jsonRpcError(null, -32600, "Invalid Request: 请求体为空"));
        }
        String method = body.get("method") == null ? "" : String.valueOf(body.get("method")).trim();
        Object id = body.get("id");
        if (isNotification(method, id)) {
            return ResponseEntity.accepted().build();
        }

        String effectiveSession = (sessionId == null || sessionId.trim().isEmpty())
                ? UUID.randomUUID().toString()
                : sessionId.trim();
        String effectiveProfile = resolveAndRememberProfile(effectiveSession, profileParam, profileHeader);
        String protoHeader = request.getHeader("MCP-Protocol-Version");
        boolean forceStructured = "true".equalsIgnoreCase(request.getHeader("X-MIG-AI-Structured"))
                || "2025-06-18".equals(protoHeader != null ? protoHeader.trim() : "");

        Map<String, Object> rpcResponse = handleJsonRpc(body, "MCP_HTTP", clientIp, effectiveSession, effectiveProfile, forceStructured);
        HttpHeaders headers = new HttpHeaders();
        headers.add("Mcp-Session-Id", effectiveSession);
        headers.add("X-MIG-AI-Profile", effectiveProfile);
        String negotiatedProtoHeader = sessionProtocols.get(effectiveSession);
        if (negotiatedProtoHeader != null && !negotiatedProtoHeader.isEmpty()) {
            headers.add("MCP-Protocol-Version", negotiatedProtoHeader);
        }
        return new ResponseEntity<Object>(rpcResponse, headers, HttpStatus.OK);
    }

    @GetMapping("/mcp")
    public void streamableHttpGetNotSupported(HttpServletResponse response) throws IOException {
        // 直接写入 HttpServletResponse，避免客户端携带 Accept: text/event-stream 时被 Spring MVC 内容协商改写成 406，
        // 确保严格按 MCP Streamable HTTP 规范返回 405 Method Not Allowed（客户端收到 405 会正常跳过独立 SSE 流）。
        response.setStatus(HttpStatus.METHOD_NOT_ALLOWED.value());
        response.setHeader(HttpHeaders.ALLOW, "POST, DELETE");
        response.setContentType("application/json;charset=UTF-8");
        Map<String, Object> body = new LinkedHashMap<String, Object>();
        body.put("error", "METHOD_NOT_ALLOWED");
        body.put("message", "Streamable HTTP 端点 /mcp 仅支持 POST 与 DELETE；如需 Legacy SSE 请连接 GET /mcp/sse");
        objectMapper.writeValue(response.getWriter(), body);
    }

    @DeleteMapping("/mcp")
    public ResponseEntity<Void> closeStreamableSession(
            @RequestHeader(name = "Mcp-Session-Id", required = false) String sessionId
    ) {
        if (sessionId != null) {
            String key = sessionId.trim();
            sessionProfiles.remove(key);
            sessionProtocols.remove(key);
            sseSessionTokenFingerprints.remove(key);
            SseEmitter emitter = sseSessions.remove(key);
            if (emitter != null) {
                emitter.complete();
            }
        }
        return ResponseEntity.noContent().build();
    }

    // ==================== Legacy HTTP + SSE (兼容 Dify / FastGPT) ====================

    @GetMapping(value = "/mcp/sse", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public SseEmitter openSse(
            @RequestParam(name = "profile", required = false) String profileParam,
            @RequestHeader(name = "X-MIG-AI-Profile", required = false) String profileHeader,
            HttpServletRequest request
    ) {
        String clientIp = policyService.resolveClientIp(request);
        verifyAccessOrLogDenied(request, "MCP_SSE", "/mcp/sse", clientIp);

        String sessionId = UUID.randomUUID().toString();
        String effectiveProfile = resolveAndRememberProfile(sessionId, profileParam, profileHeader);
        SseEmitter emitter = new SseEmitter(SSE_TIMEOUT_MS);
        sseSessions.put(sessionId, emitter);
        sseSessionTokenFingerprints.put(sessionId, policyService.currentToken());
        emitter.onCompletion(() -> cleanupSseSession(sessionId));
        emitter.onTimeout(() -> cleanupSseSession(sessionId));
        emitter.onError(err -> cleanupSseSession(sessionId));

        // 不在 endpoint URL 中明文拼接访问口令，避免反代日志泄露；由已认证的 sessionId + 当前口令指纹校验
        String endpointUrl = "/mcp/messages?sessionId=" + sessionId
                + ("default".equals(effectiveProfile) ? "" : "&profile=" + effectiveProfile);
        try {
            emitter.send(SseEmitter.event().name("endpoint").data(endpointUrl));
        } catch (IOException ex) {
            cleanupSseSession(sessionId);
            emitter.completeWithError(ex);
        }
        return emitter;
    }

    private void cleanupSseSession(String sessionId) {
        sseSessions.remove(sessionId);
        sseSessionTokenFingerprints.remove(sessionId);
        sessionProfiles.remove(sessionId);
        sessionProtocols.remove(sessionId);
    }

    @PostMapping(value = "/mcp/messages", produces = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<Object> sseMessages(
            @RequestParam("sessionId") String sessionId,
            @RequestParam(name = "profile", required = false) String profileParam,
            @RequestHeader(name = "X-MIG-AI-Profile", required = false) String profileHeader,
            @RequestBody(required = false) Map<String, Object> body,
            HttpServletRequest request
    ) {
        String clientIp = policyService.resolveClientIp(request);
        verifySseMessageAccess(request, sessionId, clientIp);

        SseEmitter emitter = sseSessions.get(sessionId);
        if (emitter == null) {
            return ResponseEntity.status(HttpStatus.NOT_FOUND)
                    .body(jsonRpcError(null, -32001, "SSE 会话不存在或已超时，请重新连接 GET /mcp/sse"));
        }
        if (body == null || body.isEmpty()) {
            return ResponseEntity.badRequest().body(jsonRpcError(null, -32600, "Invalid Request: 请求体为空"));
        }
        String method = body.get("method") == null ? "" : String.valueOf(body.get("method")).trim();
        Object id = body.get("id");
        if (isNotification(method, id)) {
            return ResponseEntity.accepted().build();
        }
        String effectiveProfile = resolveAndRememberProfile(sessionId, profileParam, profileHeader);
        boolean forceStructured = "true".equalsIgnoreCase(request.getHeader("X-MIG-AI-Structured"));
        Map<String, Object> rpcResponse = handleJsonRpc(body, "MCP_SSE", clientIp, sessionId, effectiveProfile, forceStructured);
        try {
            emitter.send(SseEmitter.event().name("message").data(objectMapper.writeValueAsString(rpcResponse)));
        } catch (IOException ex) {
            cleanupSseSession(sessionId);
        }
        return ResponseEntity.accepted().body(rpcResponse);
    }

    private void verifySseMessageAccess(HttpServletRequest request, String sessionId, String clientIp) {
        if (!policyService.isEnabled()) {
            verifyAccessOrLogDenied(request, "MCP_SSE", "/mcp/messages", clientIp);
            return;
        }
        String expectedToken = policyService.currentToken();
        if (expectedToken.isEmpty()) {
            return;
        }
        String boundToken = sessionId != null ? sseSessionTokenFingerprints.get(sessionId) : null;
        if (boundToken != null && boundToken.equals(expectedToken)) {
            return;
        }
        verifyAccessOrLogDenied(request, "MCP_SSE", "/mcp/messages", clientIp);
    }

    // ==================== 前端「AI / MCP 接入」管理接口 ====================

    @GetMapping("/api/mcp/overview")
    public Result<Map<String, Object>> overview() {
        List<McpToolDefinition> allTools = toolService.listDefinitions("default");
        int readCount = 0;
        int writeCount = 0;
        List<Map<String, Object>> catalog = new ArrayList<Map<String, Object>>(allTools.size());
        for (McpToolDefinition def : allTools) {
            if (def.isReadOnly()) readCount++;
            else writeCount++;
            catalog.add(def.toCatalogView());
        }

        Map<String, Object> out = new LinkedHashMap<String, Object>();
        out.put("serverName", SERVER_NAME);
        out.put("serverVersion", SERVER_VERSION);
        out.put("serverPort", Integer.valueOf(serverPort));
        out.put("protocolVersions", Arrays.asList("2024-11-05", "2025-03-26", "2025-06-18"));
        out.put("streamableHttpPath", "/mcp");
        out.put("ssePath", "/mcp/sse");
        out.put("maxResponseChars", Integer.valueOf(MAX_TOOL_RESPONSE_CHARS));
        out.put("activeSseSessions", Integer.valueOf(sseSessions.size()));
        out.put("policy", policyService.configView());
        out.put("toolCount", Integer.valueOf(allTools.size()));
        out.put("readToolCount", Integer.valueOf(readCount));
        out.put("writeToolCount", Integer.valueOf(writeCount));
        out.put("safetyBoundaries", Arrays.asList(
                "严禁删除：不开放删除数据源、项目、映射任务、字典、快照等任何破坏性操作",
                "严禁执行：不开放启动迁移批次、目标库 DDL 建表、迁前导入、重置水位线及脏数据重放",
                "数据源只读脱敏：仅展示名称/类型/Schema，绝不暴露数据库密码与 SSH 密钥",
                "修改可追溯可回滚：每次写配置自动严格校验、生成历史快照并写入审计日志"
        ));
        out.put("tools", catalog);
        out.put("resources", knowledgeProvider.listResources());
        out.put("resourceTemplates", knowledgeProvider.listResourceTemplates());
        out.put("prompts", knowledgeProvider.listPrompts());
        out.put("recentAudits", auditLogService.pageLogs(null, "MCP", null, null, 1, 15).getRecords());
        return Result.ok(out);
    }

    @PutMapping("/api/mcp/config")
    public Result<Map<String, Object>> updateConfig(@RequestBody McpConfigUpdateReq req, HttpServletRequest request) {
        Map<String, Object> updated = policyService.updateConfig(
                req.getEnabled(),
                req.getToken(),
                Boolean.TRUE.equals(req.getClearToken())
        );
        auditLogService.record(
                policyService.resolveClientIp(request),
                "MCP",
                "UPDATE_CONFIG",
                "mcp-policy",
                null,
                String.format("更新 MCP 接入策略: enabled=%s, tokenRequired=%s",
                        updated.get("enabled"), updated.get("tokenRequired")),
                "SUCCESS",
                null
        );
        return Result.ok(updated);
    }

    @PostMapping("/api/mcp/tools/{toolName}/test")
    public Result<Map<String, Object>> testTool(
            @PathVariable String toolName,
            @RequestParam(name = "profile", defaultValue = "default") String profile,
            @RequestBody(required = false) Map<String, Object> arguments,
            HttpServletRequest request
    ) {
        String clientIp = policyService.resolveClientIp(request);
        String effectiveProfile = normalizeProfile(profile);
        Map<String, Object> exec = toolService.executeTool(toolName, arguments, "UI_TEST", clientIp, effectiveProfile);
        try {
            String raw = objectMapper.writeValueAsString(exec);
            if (raw.length() > MAX_TOOL_RESPONSE_CHARS) {
                exec = compactOversizedResponse(exec, raw.length());
            }
        } catch (Exception ignored) {
        }
        return Result.ok(exec);
    }

    // ==================== JSON-RPC 2.0 核心分发 ====================

    @SuppressWarnings("unchecked")
    private Map<String, Object> handleJsonRpc(Map<String, Object> body, String channel,
                                              String clientIp, String sessionId, String profile,
                                              boolean forceStructured) {
        Object id = body.get("id");
        String method = body.get("method") == null ? "" : String.valueOf(body.get("method")).trim();
        Map<String, Object> params = body.get("params") instanceof Map
                ? (Map<String, Object>) body.get("params")
                : Collections.<String, Object>emptyMap();

        if ("initialize".equals(method)) {
            List<McpToolDefinition> visible = toolService.listDefinitions(profile);
            String clientProtocol = params.get("protocolVersion") == null
                    ? PROTOCOL_VERSION : String.valueOf(params.get("protocolVersion")).trim();
            String negotiated = ("2025-06-18".equals(clientProtocol) || "2025-03-26".equals(clientProtocol))
                    ? clientProtocol : PROTOCOL_VERSION;
            if (sessionId != null && !sessionId.isEmpty()) {
                sessionProtocols.put(sessionId, negotiated);
            }

            Map<String, Object> capabilities = new LinkedHashMap<String, Object>();
            capabilities.put("tools", Collections.singletonMap("listChanged", Boolean.FALSE));
            Map<String, Object> resCap = new LinkedHashMap<String, Object>();
            resCap.put("subscribe", Boolean.FALSE);
            resCap.put("listChanged", Boolean.FALSE);
            capabilities.put("resources", resCap);
            capabilities.put("prompts", Collections.singletonMap("listChanged", Boolean.FALSE));

            Map<String, Object> serverInfo = new LinkedHashMap<String, Object>();
            serverInfo.put("name", SERVER_NAME);
            serverInfo.put("version", SERVER_VERSION);
            serverInfo.put("profile", profile);

            Map<String, Object> result = new LinkedHashMap<String, Object>();
            result.put("protocolVersion", negotiated);
            result.put("capabilities", capabilities);
            result.put("serverInfo", serverInfo);
            result.put("instructions", knowledgeProvider.buildServerInstructions(profile, visible.size()));
            return jsonRpcResult(id, result);
        }

        if ("ping".equals(method)) {
            return jsonRpcResult(id, Collections.<String, Object>emptyMap());
        }

        if ("tools/list".equals(method)) {
            List<Map<String, Object>> tools = new ArrayList<Map<String, Object>>();
            for (McpToolDefinition def : toolService.listDefinitions(profile)) {
                tools.add(def.toMcpToolDescriptor());
            }
            return jsonRpcResult(id, Collections.<String, Object>singletonMap("tools", tools));
        }

        if ("tools/call".equals(method)) {
            String toolName = params.get("name") == null ? "" : String.valueOf(params.get("name")).trim();
            Map<String, Object> arguments = params.get("arguments") instanceof Map
                    ? (Map<String, Object>) params.get("arguments")
                    : Collections.<String, Object>emptyMap();
            Map<String, Object> exec = toolService.executeTool(toolName, arguments, channel, clientIp, profile);
            String negotiatedProto = sessionId != null ? sessionProtocols.get(sessionId) : null;
            boolean includeStructured = forceStructured || "2025-06-18".equals(negotiatedProto);
            return buildToolCallRpcResult(id, exec, includeStructured);
        }

        if ("resources/list".equals(method)) {
            return jsonRpcResult(id, Collections.<String, Object>singletonMap("resources", knowledgeProvider.listResources()));
        }

        if ("resources/templates/list".equals(method)) {
            return jsonRpcResult(id, Collections.<String, Object>singletonMap("resourceTemplates", knowledgeProvider.listResourceTemplates()));
        }

        if ("resources/read".equals(method)) {
            String uri = params.get("uri") == null ? "" : String.valueOf(params.get("uri")).trim();
            return handleResourceRead(id, uri);
        }

        if ("prompts/list".equals(method)) {
            return jsonRpcResult(id, Collections.<String, Object>singletonMap("prompts", knowledgeProvider.listPrompts()));
        }

        if ("prompts/get".equals(method)) {
            String promptName = params.get("name") == null ? "" : String.valueOf(params.get("name")).trim();
            Map<String, Object> promptArgs = params.get("arguments") instanceof Map
                    ? (Map<String, Object>) params.get("arguments")
                    : Collections.<String, Object>emptyMap();
            Map<String, Object> res = knowledgeProvider.buildPromptResult(promptName, promptArgs);
            if (res == null) {
                return jsonRpcError(id, -32602, "未知 Prompt: " + promptName);
            }
            return jsonRpcResult(id, res);
        }

        return jsonRpcError(id, -32601, "Method not found: " + method);
    }

    private Map<String, Object> handleResourceRead(Object id, String uri) {
        Object payload;
        try {
            if ("mig://guide/ui-playbook".equals(uri)) {
                payload = uiPlaybookProvider.getFullPlaybookResource("all");
            } else if (uri.startsWith("mig://guide/ui-playbook/")) {
                String topic = uri.substring("mig://guide/ui-playbook/".length()).trim();
                payload = uiPlaybookProvider.getFullPlaybookResource(topic);
            } else if ("mig://guide/dsl-schema".equals(uri)) {
                payload = knowledgeProvider.getDslGuide("dslSchema");
            } else if ("mig://guide/functions-and-transforms".equals(uri)) {
                Map<String, Object> m = new LinkedHashMap<String, Object>();
                m.putAll(knowledgeProvider.getDslGuide("functions"));
                m.putAll(knowledgeProvider.getDslGuide("transforms"));
                payload = m;
            } else if ("mig://guide/patterns".equals(uri)) {
                payload = knowledgeProvider.getDslGuide("patterns");
            } else if ("mig://live/overview".equals(uri)) {
                payload = toolService.buildLiveOverviewSnapshot();
            } else if (uri.startsWith("mig://projects/") && uri.endsWith("/summary")) {
                String pid = uri.substring("mig://projects/".length(), uri.length() - "/summary".length());
                payload = toolService.buildProjectSummaryResource(pid);
            } else if (uri.startsWith("mig://projects/") && uri.endsWith("/precheck")) {
                String pid = uri.substring("mig://projects/".length(), uri.length() - "/precheck".length());
                payload = toolService.buildProjectPrecheckResource(pid);
            } else if (uri.startsWith("mig://jobs/") && uri.endsWith("/dsl")) {
                String jid = uri.substring("mig://jobs/".length(), uri.length() - "/dsl".length());
                payload = toolService.buildJobDslResource(jid);
            } else {
                return jsonRpcError(id, -32002, "未知 Resource URI: " + uri);
            }
        } catch (Exception ex) {
            return jsonRpcError(id, -32002, "读取 Resource 失败 (" + uri + "): " + ex.getMessage());
        }
        String text;
        try {
            text = objectMapper.writeValueAsString(payload);
            if (text.length() > MAX_TOOL_RESPONSE_CHARS) {
                Map<String, Object> wrapped = new LinkedHashMap<String, Object>();
                wrapped.put("data", payload);
                Map<String, Object> compacted = compactOversizedResponse(wrapped, text.length());
                text = objectMapper.writeValueAsString(compacted);
            }
        } catch (Exception e) {
            text = String.valueOf(payload);
        }
        Map<String, Object> item = new LinkedHashMap<String, Object>();
        item.put("uri", uri);
        item.put("mimeType", "application/json");
        item.put("text", text);
        return jsonRpcResult(id, Collections.<String, Object>singletonMap("contents", Collections.singletonList(item)));
    }

    private Map<String, Object> buildToolCallRpcResult(Object id, Map<String, Object> responseMap, boolean includeStructured) {
        String textPayload;
        try {
            textPayload = objectMapper.writeValueAsString(responseMap);
            if (textPayload.length() > MAX_TOOL_RESPONSE_CHARS) {
                int origLen = textPayload.length();
                responseMap = compactOversizedResponse(responseMap, origLen);
                textPayload = objectMapper.writeValueAsString(responseMap);
            }
        } catch (Exception ex) {
            textPayload = String.valueOf(responseMap);
        }
        Map<String, Object> contentItem = new LinkedHashMap<String, Object>();
        contentItem.put("type", "text");
        contentItem.put("text", textPayload);

        Map<String, Object> result = new LinkedHashMap<String, Object>();
        result.put("content", Collections.singletonList(contentItem));
        if (includeStructured) {
            result.put("structuredContent", responseMap);
        }
        result.put("isError", Boolean.valueOf(!Boolean.TRUE.equals(responseMap.get("ok"))));
        return jsonRpcResult(id, result);
    }

    private Map<String, Object> compactOversizedResponse(Map<String, Object> original, int originalChars) {
        Object rawData = original.get("data");
        Object genericTree = rawData != null ? objectMapper.convertValue(rawData, Object.class) : null;
        String hint = "单次返回超过 " + MAX_TOOL_RESPONSE_CHARS
                + " 字符（原长 " + originalChars
                + "）已按 128k 上下文护栏渐进精简；请用 keyword/tables 精准过滤、缩小 pageSize 或传 compact=true。";

        Map<String, Object> best = null;
        int bestLen = Integer.MAX_VALUE;

        if (genericTree != null) {
            for (int[] tier : COMPACT_TIERS) {
                Map<String, Object> candidate = new LinkedHashMap<String, Object>(original);
                candidate.put("data", compactNode(genericTree, 0, tier[0], tier[1]));
                candidate.put("_truncated", Boolean.TRUE);
                candidate.put("_originalChars", Integer.valueOf(originalChars));
                candidate.put("_truncationHint", hint);
                try {
                    int len = objectMapper.writeValueAsString(candidate).length();
                    if (len < bestLen) {
                        best = candidate;
                        bestLen = len;
                    }
                    if (len <= MAX_TOOL_RESPONSE_CHARS) {
                        return candidate;
                    }
                } catch (Exception ignored) {
                }
            }
        }

        // 最终硬上限兜底：确保任何极端宽对象/超大字典都严格 <= MAX_TOOL_RESPONSE_CHARS
        Map<String, Object> fallback = new LinkedHashMap<String, Object>(original);
        String previewSrc = "";
        try {
            Object srcForPreview = best != null ? best.get("data") : rawData;
            previewSrc = srcForPreview != null ? objectMapper.writeValueAsString(srcForPreview) : "";
        } catch (Exception ignored) {
        }
        int budget = Math.max(1000, MAX_TOOL_RESPONSE_CHARS - 1200);
        if (previewSrc.length() > budget) {
            previewSrc = previewSrc.substring(0, budget) + "...[hard-truncated]";
        }
        Map<String, Object> summaryData = new LinkedHashMap<String, Object>();
        summaryData.put("_hardTruncated", Boolean.TRUE);
        summaryData.put("_previewJson", previewSrc);
        fallback.put("data", summaryData);
        fallback.put("_truncated", Boolean.TRUE);
        fallback.put("_originalChars", Integer.valueOf(originalChars));
        fallback.put("_truncationHint", hint);
        return fallback;
    }

    private Object compactNode(Object node, int depth, int maxListItems, int maxStrChars) {
        if (node == null || depth > 8) return node;
        if (node instanceof String) {
            String s = (String) node;
            if (s.length() > maxStrChars) {
                int head = Math.max(40, maxStrChars - 120);
                int tail = Math.min(80, Math.max(0, maxStrChars - head - 30));
                if (head + tail < s.length()) {
                    return s.substring(0, head)
                            + "...[截断,原长" + s.length() + "]..."
                            + (tail > 0 ? s.substring(s.length() - tail) : "");
                }
            }
            return s;
        }
        if (node instanceof List) {
            List<?> list = (List<?>) node;
            int total = list.size();
            int limit = Math.min(total, maxListItems);
            List<Object> out = new ArrayList<Object>(limit + 1);
            for (int i = 0; i < limit; i++) {
                out.add(compactNode(list.get(i), depth + 1, maxListItems, maxStrChars));
            }
            if (total > maxListItems) {
                Map<String, Object> marker = new LinkedHashMap<String, Object>();
                marker.put("_omittedItems", Integer.valueOf(total - maxListItems));
                marker.put("_totalItems", Integer.valueOf(total));
                out.add(marker);
            }
            return out;
        }
        if (node instanceof Map) {
            Map<String, Object> out = new LinkedHashMap<String, Object>();
            for (Map.Entry<?, ?> e : ((Map<?, ?>) node).entrySet()) {
                if (e.getKey() != null) {
                    out.put(String.valueOf(e.getKey()), compactNode(e.getValue(), depth + 1, maxListItems, maxStrChars));
                }
            }
            return out;
        }
        return node;
    }

    private void verifyAccessOrLogDenied(HttpServletRequest request, String channel, String path, String clientIp) {
        try {
            policyService.verifyRequestAccess(request);
        } catch (McpAccessException ex) {
            auditLogService.record(clientIp, "MCP", "ACCESS_DENIED", path, null,
                    "[" + channel + "] " + ex.getErrorCode(), "FAILED", ex.getMessage());
            throw ex;
        }
    }

    private String resolveAndRememberProfile(String sessionId, String profileParam, String profileHeader) {
        String raw = (profileParam != null && !profileParam.trim().isEmpty()) ? profileParam : profileHeader;
        if (raw != null && !raw.trim().isEmpty()) {
            String norm = normalizeProfile(raw);
            if (sessionId != null && !sessionId.isEmpty()) {
                sessionProfiles.put(sessionId, norm);
            }
            return norm;
        }
        if (sessionId != null && sessionProfiles.containsKey(sessionId)) {
            return sessionProfiles.get(sessionId);
        }
        return "default";
    }

    private static String normalizeProfile(String raw) {
        if (raw == null) return "default";
        String s = raw.trim().toLowerCase(Locale.ROOT);
        if ("readonly".equals(s) || "ro".equals(s) || "read-only".equals(s)) {
            return "readonly";
        }
        return "default";
    }

    private static boolean isNotification(String method, Object id) {
        return id == null && (method.startsWith("notifications/") || "initialized".equals(method));
    }

    private static Map<String, Object> jsonRpcResult(Object id, Object result) {
        Map<String, Object> m = new LinkedHashMap<String, Object>();
        m.put("jsonrpc", "2.0");
        m.put("id", id);
        m.put("result", result);
        return m;
    }

    private static Map<String, Object> jsonRpcError(Object id, int code, String message) {
        Map<String, Object> err = new LinkedHashMap<String, Object>();
        err.put("code", Integer.valueOf(code));
        err.put("message", message);
        Map<String, Object> m = new LinkedHashMap<String, Object>();
        m.put("jsonrpc", "2.0");
        m.put("id", id);
        m.put("error", err);
        return m;
    }

    @Data
    public static class McpConfigUpdateReq {
        private Boolean enabled;
        private String token;
        private Boolean clearToken;
    }
}
