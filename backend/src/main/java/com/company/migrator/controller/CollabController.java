package com.company.migrator.controller;

import com.company.migrator.common.ClientIpUtil;
import com.company.migrator.common.ErrorCode;
import com.company.migrator.common.Result;
import com.company.migrator.service.CollabPresenceService;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.Map;
import javax.servlet.http.HttpServletRequest;
import javax.servlet.http.HttpServletResponse;
import org.springframework.http.MediaType;
import org.springframework.util.StringUtils;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

@RestController
@RequestMapping("/api/collab")
public class CollabController {
    private final CollabPresenceService collabPresenceService;
    private final ObjectMapper objectMapper;

    public CollabController(CollabPresenceService collabPresenceService,
                            ObjectMapper objectMapper) {
        this.collabPresenceService = collabPresenceService;
        this.objectMapper = objectMapper;
    }

    @GetMapping("/me")
    public Result<CollabPresenceService.OperatorIdentity> me(HttpServletRequest request) {
        String ip = ClientIpUtil.resolve(request);
        return Result.ok(collabPresenceService.resolveIdentity(ip));
    }

    @GetMapping(value = "/stream", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public SseEmitter stream(@RequestParam(required = false) String tabId,
                             HttpServletRequest request,
                             HttpServletResponse response) throws IOException {
        if (!StringUtils.hasText(tabId)) {
            response.setStatus(HttpServletResponse.SC_BAD_REQUEST);
            response.setContentType(MediaType.APPLICATION_JSON_VALUE);
            response.setCharacterEncoding(StandardCharsets.UTF_8.name());
            response.getWriter().write(objectMapper.writeValueAsString(
                    Result.fail(ErrorCode.INVALID_PARAM, "tabId 不能为空")));
            response.flushBuffer();
            return null;
        }
        response.setHeader("Cache-Control", "no-cache, no-transform");
        response.setHeader("X-Accel-Buffering", "no");
        String ip = ClientIpUtil.resolve(request);
        return collabPresenceService.openStream(tabId, ip);
    }

    @PostMapping("/heartbeat")
    public Result<CollabPresenceService.HeartbeatRes> heartbeat(
            @RequestBody CollabPresenceService.HeartbeatReq req,
            HttpServletRequest request) {
        String ip = ClientIpUtil.resolve(request);
        return Result.ok(collabPresenceService.heartbeat(ip, req));
    }

    @PostMapping("/leave")
    public Result<Map<String, Object>> leave(
            @RequestParam(required = false) String tabId,
            @RequestBody(required = false) String rawBody) {
        String resolvedTabId = resolveLeaveTabId(tabId, rawBody);
        boolean removed = collabPresenceService.leave(resolvedTabId);
        Map<String, Object> out = new LinkedHashMap<String, Object>();
        out.put("removed", Boolean.valueOf(removed));
        out.put("tabId", resolvedTabId);
        return Result.ok(out);
    }

    @PostMapping("/nudge")
    public Result<CollabPresenceService.NudgeSendResult> nudge(
            @RequestBody CollabPresenceService.NudgeReq req,
            HttpServletRequest request) {
        String ip = ClientIpUtil.resolve(request);
        return Result.ok(collabPresenceService.sendNudge(ip, req));
    }

    private String resolveLeaveTabId(String queryTabId, String rawBody) {
        if (StringUtils.hasText(queryTabId)) {
            return queryTabId.trim();
        }
        if (!StringUtils.hasText(rawBody)) {
            return null;
        }
        String trimmed = rawBody.trim();
        if (trimmed.startsWith("{")) {
            try {
                JsonNode node = objectMapper.readTree(trimmed);
                if (node != null && node.has("tabId") && !node.get("tabId").isNull()) {
                    String val = node.get("tabId").asText();
                    if (StringUtils.hasText(val)) {
                        return val.trim();
                    }
                }
            } catch (Exception ignored) {
            }
            return null;
        }
        if (trimmed.startsWith("\"") && trimmed.endsWith("\"") && trimmed.length() >= 2) {
            try {
                String val = objectMapper.readValue(trimmed, String.class);
                return StringUtils.hasText(val) ? val.trim() : null;
            } catch (Exception ignored) {
            }
        }
        if (trimmed.contains("tabId=")) {
            String[] pairs = trimmed.split("&");
            for (String pair : pairs) {
                int eq = pair.indexOf('=');
                if (eq > 0 && "tabId".equals(pair.substring(0, eq).trim())) {
                    try {
                        String val = URLDecoder.decode(pair.substring(eq + 1), StandardCharsets.UTF_8.name());
                        if (StringUtils.hasText(val)) {
                            return val.trim();
                        }
                    } catch (Exception ignored) {
                    }
                }
            }
        }
        return trimmed;
    }
}
