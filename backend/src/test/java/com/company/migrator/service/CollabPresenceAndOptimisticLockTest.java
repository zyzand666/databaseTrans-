package com.company.migrator.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.company.migrator.common.BizException;
import com.company.migrator.common.ErrorCode;
import com.company.migrator.common.GlobalExceptionHandler;
import com.company.migrator.common.Result;
import com.company.migrator.config.MigratorProperties;
import com.company.migrator.config.WorkDirManager;
import com.company.migrator.controller.CollabController;
import com.company.migrator.controller.MappingJobController;
import com.company.migrator.dto.dsl.MappingJobDsl;
import com.company.migrator.entity.MigAuditLog;
import com.company.migrator.entity.MigDatasource;
import com.company.migrator.entity.MigMappingJob;
import com.company.migrator.entity.MigMappingSnapshot;
import com.company.migrator.entity.MigProject;
import com.company.migrator.mapper.MigAuditLogMapper;
import com.company.migrator.mapper.MigMappingSnapshotMapper;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.Statement;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.LongSupplier;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders;
import org.springframework.test.web.servlet.result.MockMvcResultMatchers;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;
import org.springframework.web.servlet.mvc.method.annotation.ResponseBodyEmitter;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

@SpringBootTest
@AutoConfigureMockMvc
public class CollabPresenceAndOptimisticLockTest {

    @TempDir
    static Path tempWorkDir;

    @DynamicPropertySource
    static void overrideProps(DynamicPropertyRegistry registry) {
        registry.add("migrator.work-dir", () -> tempWorkDir.toAbsolutePath().toString());
        registry.add("migrator.drivers-dir", () -> tempWorkDir.resolve("drivers").toAbsolutePath().toString());
    }

    @Autowired
    private DatasourceService datasourceService;

    @Autowired
    private ProjectService projectService;

    @Autowired
    private MappingJobService mappingJobService;

    @Autowired
    private MappingJobController mappingJobController;

    @Autowired
    private CollabController collabController;

    @Autowired
    private CollabPresenceService collabPresenceService;

    @Autowired
    private GlobalExceptionHandler globalExceptionHandler;

    @Autowired
    private MigMappingSnapshotMapper snapshotMapper;

    @Autowired
    private MigAuditLogMapper auditLogMapper;

    @Autowired
    private ObjectMapper objectMapper;

    @Autowired
    private MockMvc mockMvc;

    private static final Set<String> VALID_TONES = new HashSet<String>(
            Arrays.asList("indigo", "blue", "green", "amber", "purple", "slate"));

    /**
     * In-memory SseEmitter spy that records every event sent through send(SseEventBuilder).
     */
    private static class RecordingSseEmitter extends SseEmitter {
        final List<String> sentFrames = new CopyOnWriteArrayList<String>();
        volatile boolean completed = false;

        RecordingSseEmitter(long timeout) {
            super(timeout);
        }

        @Override
        public void send(SseEventBuilder builder) throws IOException {
            Set<ResponseBodyEmitter.DataWithMediaType> parts = builder.build();
            StringBuilder sb = new StringBuilder();
            for (ResponseBodyEmitter.DataWithMediaType part : parts) {
                if (part != null && part.getData() != null) {
                    sb.append(part.getData().toString());
                }
            }
            sentFrames.add(sb.toString());
        }

        @Override
        public synchronized void complete() {
            completed = true;
            super.complete();
        }

        List<String> payloadsForEvent(String eventName) {
            List<String> out = new ArrayList<String>();
            String marker = "event:" + eventName + "\n";
            for (String frame : sentFrames) {
                if (frame.contains(marker)) {
                    int dataIdx = frame.indexOf("data:");
                    if (dataIdx >= 0) {
                        String rest = frame.substring(dataIdx + 5).trim();
                        out.add(rest);
                    }
                }
            }
            return out;
        }
    }

    private static class TestableCollabPresenceService extends CollabPresenceService {
        final List<RecordingSseEmitter> createdEmitters = new CopyOnWriteArrayList<RecordingSseEmitter>();

        TestableCollabPresenceService(AuditOperatorDirectoryService dir,
                                      ObjectMapper om,
                                      LongSupplier clock) {
            super(dir, om, clock, false);
        }

        @Override
        protected SseEmitter createEmitter(long timeoutMs) {
            RecordingSseEmitter e = new RecordingSseEmitter(timeoutMs);
            createdEmitters.add(e);
            return e;
        }
    }

    private AuditOperatorDirectoryService createIsolatedDirectory(Path dir) {
        MigratorProperties props = new MigratorProperties();
        props.setWorkDir(dir.toAbsolutePath().toString());
        WorkDirManager wdm = new WorkDirManager(props);
        AuditOperatorDirectoryService svc = new AuditOperatorDirectoryService(wdm, new ObjectMapper());
        svc.loadDirectory();
        return svc;
    }

    @Test
    void resolvesKnownAndFallbackIdentitiesDeterministically(@TempDir Path isolatedDir) {
        AuditOperatorDirectoryService dir = createIsolatedDirectory(isolatedDir);
        AtomicLong now = new AtomicLong(1_700_000_000_000L);
        TestableCollabPresenceService svc = new TestableCollabPresenceService(dir, objectMapper, now::get);
        try {
            // Known built-in operator
            CollabPresenceService.OperatorIdentity known = svc.resolveIdentity("99.6.147.81");
            assertEquals("99.6.147.81", known.getIp());
            assertEquals("苏鑫哲", known.getOperatorName());
            assertTrue(known.isKnownOperator());
            assertEquals("鑫哲", known.getAvatarText());
            assertTrue(VALID_TONES.contains(known.getAvatarTone()));
            // Deterministic tone
            assertEquals(known.getAvatarTone(), svc.resolveIdentity("99.6.147.81").getAvatarTone());

            // IPv6-mapped IPv4 normalization
            CollabPresenceService.OperatorIdentity mapped = svc.resolveIdentity("::ffff:99.6.147.56");
            assertEquals("99.6.147.56", mapped.getIp());
            assertEquals("张溢政", mapped.getOperatorName());
            assertTrue(mapped.isKnownOperator());
            assertEquals("溢政", mapped.getAvatarText());

            // Unregistered IPv4 fallback
            CollabPresenceService.OperatorIdentity unknown = svc.resolveIdentity("10.20.30.40");
            assertEquals("10.20.30.40", unknown.getIp());
            assertEquals("工位(30.40)", unknown.getOperatorName());
            assertFalse(unknown.isKnownOperator());
            assertEquals("40", unknown.getAvatarText());
            assertTrue(VALID_TONES.contains(unknown.getAvatarTone()));

            // Blank IP fallback
            CollabPresenceService.OperatorIdentity blank = svc.resolveIdentity("   ");
            assertEquals("UNKNOWN", blank.getIp());
            assertEquals("UNKNOWN", blank.getOperatorName());
            assertFalse(blank.isKnownOperator());
        } finally {
            svc.shutdown();
        }
    }

    @Test
    void isolatesSameIpMultipleTabsAndHandlesLeaveAndReconnect(@TempDir Path isolatedDir) throws Exception {
        AuditOperatorDirectoryService dir = createIsolatedDirectory(isolatedDir);
        AtomicLong now = new AtomicLong(1_700_000_000_000L);
        TestableCollabPresenceService svc = new TestableCollabPresenceService(dir, objectMapper, now::get);
        try {
            RecordingSseEmitter e1 = (RecordingSseEmitter) svc.openStream("tab-a", "99.6.147.81");
            RecordingSseEmitter e2 = (RecordingSseEmitter) svc.openStream("tab-b", "99.6.147.81");

            // Init frame immediately sent
            List<String> initPayloads = e2.payloadsForEvent("init");
            assertEquals(1, initPayloads.size());
            JsonNode initNode = objectMapper.readTree(initPayloads.get(0));
            assertEquals("苏鑫哲", initNode.path("me").path("operatorName").asText());
            assertEquals(2, initNode.path("onlineUsers").size());

            // Heartbeats update each tab independently
            CollabPresenceService.HeartbeatReq hbA = new CollabPresenceService.HeartbeatReq();
            hbA.setTabId("tab-a");
            hbA.setJobId("1001");
            hbA.setTargetTable("TGT_ORDER");
            hbA.setFocusCol("ORDER_AMT");
            hbA.setMode("EDIT");
            CollabPresenceService.HeartbeatRes resA = svc.heartbeat("99.6.147.81", hbA);
            assertEquals(2, resA.getOnlineCount());

            CollabPresenceService.HeartbeatReq hbB = new CollabPresenceService.HeartbeatReq();
            hbB.setTabId("tab-b");
            hbB.setJobId("1002");
            hbB.setTargetTable("TGT_USER");
            hbB.setMode("READONLY_WATCH");
            svc.heartbeat("99.6.147.81", hbB);

            List<CollabPresenceService.ClientPresence> users = svc.snapshotOnlineUsers();
            assertEquals(2, users.size());
            CollabPresenceService.ClientPresence pA = users.stream().filter(u -> "tab-a".equals(u.getTabId())).findFirst().orElse(null);
            CollabPresenceService.ClientPresence pB = users.stream().filter(u -> "tab-b".equals(u.getTabId())).findFirst().orElse(null);
            assertNotNull(pA);
            assertNotNull(pB);
            assertEquals("EDIT", pA.getMode());
            assertEquals("ORDER_AMT", pA.getFocusCol());
            assertEquals("READONLY_WATCH", pB.getMode());
            assertEquals("1002", pB.getJobId());

            // Reconnect tab-a replaces old emitter
            RecordingSseEmitter e1New = (RecordingSseEmitter) svc.openStream("tab-a", "99.6.147.81");
            assertTrue(e1.completed);
            assertFalse(e1New.completed);
            assertEquals(2, svc.getActiveStreamCount());

            // Leaving tab-a removes only tab-a
            assertTrue(svc.leave("tab-a"));
            assertTrue(e1New.completed);
            assertEquals(1, svc.getActiveSessionCount());
            assertEquals(1, svc.getActiveStreamCount());
            assertEquals("tab-b", svc.snapshotOnlineUsers().get(0).getTabId());
            assertFalse(e2.completed);
        } finally {
            svc.shutdown();
        }
    }

    @Test
    void expiresStaleSessionsBeyondTtl(@TempDir Path isolatedDir) {
        AuditOperatorDirectoryService dir = createIsolatedDirectory(isolatedDir);
        AtomicLong now = new AtomicLong(1_000_000L);
        TestableCollabPresenceService svc = new TestableCollabPresenceService(dir, objectMapper, now::get);
        try {
            RecordingSseEmitter eStale = (RecordingSseEmitter) svc.openStream("tab-stale", "99.6.147.81");
            now.set(1_020_000L);
            RecordingSseEmitter eFresh = (RecordingSseEmitter) svc.openStream("tab-fresh", "99.6.147.56");

            // At t = 1_040_000: tab-stale idle 40s (> 35s), tab-fresh idle 20s (<= 35s)
            now.set(1_040_000L);
            int removed = svc.cleanupExpiredSessions();
            assertEquals(1, removed);
            assertTrue(eStale.completed);
            assertFalse(eFresh.completed);
            assertEquals(1, svc.getActiveSessionCount());
            assertEquals("tab-fresh", svc.snapshotOnlineUsers().get(0).getTabId());
        } finally {
            svc.shutdown();
        }
    }

    @Test
    void deliversNudgeByTargetTabIdFirstAndFallsBackToTargetIpAndBroadcastsJobUpdated(@TempDir Path isolatedDir) throws Exception {
        AuditOperatorDirectoryService dir = createIsolatedDirectory(isolatedDir);
        AtomicLong now = new AtomicLong(2_000_000L);
        TestableCollabPresenceService svc = new TestableCollabPresenceService(dir, objectMapper, now::get);
        try {
            RecordingSseEmitter tabA = (RecordingSseEmitter) svc.openStream("tab-a", "99.6.147.81");
            RecordingSseEmitter tabB = (RecordingSseEmitter) svc.openStream("tab-b", "99.6.147.81");
            RecordingSseEmitter tabC = (RecordingSseEmitter) svc.openStream("tab-c", "99.6.147.56");

            // 1. Target specific tabId -> only tab-a receives it (even though tab-b shares same IP)
            CollabPresenceService.NudgeReq takeover = new CollabPresenceService.NudgeReq();
            takeover.setType("TAKEOVER_REQUEST");
            takeover.setFromTabId("tab-c");
            takeover.setTargetTabId("tab-a");
            takeover.setTargetIp("99.6.147.81");
            takeover.setJobId("777");
            takeover.setMessage("请让出编辑权");
            CollabPresenceService.NudgeSendResult r1 = svc.sendNudge("99.6.147.56", takeover);
            assertEquals(1, r1.getDeliveredCount());
            assertEquals(1, tabA.payloadsForEvent("nudge").size());
            assertEquals(0, tabB.payloadsForEvent("nudge").size());
            assertEquals(0, tabC.payloadsForEvent("nudge").size());
            JsonNode nudge1 = objectMapper.readTree(tabA.payloadsForEvent("nudge").get(0));
            assertEquals("TAKEOVER_REQUEST", nudge1.path("type").asText());
            assertEquals("张溢政", nudge1.path("fromName").asText());
            assertEquals("99.6.147.56", nudge1.path("fromIp").asText());
            assertEquals("tab-c", nudge1.path("fromTabId").asText());
            assertEquals("777", nudge1.path("jobId").asText());
            assertFalse(nudge1.path("id").asText().isEmpty());

            // 2. Target IP only -> delivers to both tabs on 99.6.147.81
            CollabPresenceService.NudgeReq pingIp = new CollabPresenceService.NudgeReq();
            pingIp.setType("PING");
            pingIp.setTargetIp("99.6.147.81");
            pingIp.setMessage("看看这张表");
            CollabPresenceService.NudgeSendResult r2 = svc.sendNudge("99.6.147.56", pingIp);
            assertEquals(2, r2.getDeliveredCount());
            assertEquals(2, tabA.payloadsForEvent("nudge").size());
            assertEquals(1, tabB.payloadsForEvent("nudge").size());
            assertEquals(0, tabC.payloadsForEvent("nudge").size());

            // 3. Invalid nudge type rejected
            CollabPresenceService.NudgeReq bad = new CollabPresenceService.NudgeReq();
            bad.setType("UNKNOWN_ACTION");
            bad.setTargetTabId("tab-a");
            BizException badEx = assertThrows(BizException.class, () -> svc.sendNudge("99.6.147.56", bad));
            assertEquals(ErrorCode.INVALID_PARAM, badEx.getCode());

            // 4. Broadcast job_updated reaches all active streams with string IDs
            svc.broadcastJobUpdated(987654321012345678L, 123456789012345678L, "JOB_ORD", 5, "99.6.147.81", "修正金额字段");
            assertEquals(1, tabA.payloadsForEvent("job_updated").size());
            assertEquals(1, tabC.payloadsForEvent("job_updated").size());
            JsonNode upd = objectMapper.readTree(tabC.payloadsForEvent("job_updated").get(0));
            assertEquals("987654321012345678", upd.path("jobId").asText());
            assertEquals("123456789012345678", upd.path("projectId").asText());
            assertEquals("JOB_ORD", upd.path("jobCode").asText());
            assertEquals(5, upd.path("version").asInt());
            assertEquals("苏鑫哲", upd.path("updatedByName").asText());
            assertEquals("99.6.147.81", upd.path("updatedByIp").asText());
            assertEquals("修正金额字段", upd.path("changeNote").asText());
        } finally {
            svc.shutdown();
        }
    }

    @Test
    void collabControllerLeaveSupportsJsonAndSendBeaconPlainText() {
        CollabPresenceService.HeartbeatReq hb1 = new CollabPresenceService.HeartbeatReq();
        hb1.setTabId("beacon-json-tab");
        MockHttpServletRequest req = new MockHttpServletRequest();
        req.setRemoteAddr("99.6.147.81");
        collabController.heartbeat(hb1, req);

        // text/plain JSON body as sent by navigator.sendBeacon
        Result<Map<String, Object>> r1 = collabController.leave(null, "{\"tabId\":\"beacon-json-tab\"}");
        assertEquals(0, r1.getCode());
        assertEquals(Boolean.TRUE, r1.getData().get("removed"));

        // Plain string body
        CollabPresenceService.HeartbeatReq hb2 = new CollabPresenceService.HeartbeatReq();
        hb2.setTabId("beacon-plain-tab");
        collabController.heartbeat(hb2, req);
        Result<Map<String, Object>> r2 = collabController.leave(null, "beacon-plain-tab");
        assertEquals(Boolean.TRUE, r2.getData().get("removed"));

        // Query param
        CollabPresenceService.HeartbeatReq hb3 = new CollabPresenceService.HeartbeatReq();
        hb3.setTabId("beacon-query-tab");
        collabController.heartbeat(hb3, req);
        Result<Map<String, Object>> r3 = collabController.leave("beacon-query-tab", null);
        assertEquals(Boolean.TRUE, r3.getData().get("removed"));

        // /api/collab/me returns resolved identity
        Result<CollabPresenceService.OperatorIdentity> meRes = collabController.me(req);
        assertEquals(0, meRes.getCode());
        assertEquals("苏鑫哲", meRes.getData().getOperatorName());
    }

    @Test
    void mockMvcVerifiesSseStreamSendBeaconLeaveAnd40901JsonPayload() throws Exception {
        // 1. GET /api/collab/me
        MvcResult meMvc = mockMvc.perform(MockMvcRequestBuilders.get("/api/collab/me")
                        .with(r -> {
                            r.setRemoteAddr("99.6.147.81");
                            return r;
                        }))
                .andExpect(MockMvcResultMatchers.status().isOk())
                .andReturn();
        JsonNode meJson = objectMapper.readTree(meMvc.getResponse().getContentAsString(java.nio.charset.StandardCharsets.UTF_8));
        assertEquals(0, meJson.path("code").asInt());
        assertEquals("苏鑫哲", meJson.path("data").path("operatorName").asText());

        // 2. POST /api/collab/leave with text/plain (sendBeacon default media type)
        mockMvc.perform(MockMvcRequestBuilders.post("/api/collab/heartbeat")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"tabId\":\"mvc-beacon-tab\",\"mode\":\"EDIT\"}")
                        .with(r -> {
                            r.setRemoteAddr("99.6.147.81");
                            return r;
                        }))
                .andExpect(MockMvcResultMatchers.status().isOk());

        MvcResult leaveMvc = mockMvc.perform(MockMvcRequestBuilders.post("/api/collab/leave")
                        .contentType(MediaType.TEXT_PLAIN)
                        .content("{\"tabId\":\"mvc-beacon-tab\"}"))
                .andExpect(MockMvcResultMatchers.status().isOk())
                .andReturn();
        JsonNode leaveJson = objectMapper.readTree(leaveMvc.getResponse().getContentAsString(java.nio.charset.StandardCharsets.UTF_8));
        assertEquals(0, leaveJson.path("code").asInt());
        assertTrue(leaveJson.path("data").path("removed").asBoolean());

        // 3. PUT /api/jobs/{id}?expectedVersion=1 returns structured 40901 JSON with latestJob & updatedByName
        MigProject proj = createTestProject("mvc409");
        MigMappingJob job = createTestJob(proj.getId(), "JOB_MVC_409", "MVC_T1", "COL_A", "COL_A");
        MigMappingJob v2Req = cloneJobRequest(job, "string.upper(t0.COL_A)");
        mockMvc.perform(MockMvcRequestBuilders.put("/api/jobs/" + job.getId())
                        .param("expectedVersion", "1")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(v2Req))
                        .with(r -> {
                            r.setRemoteAddr("99.6.147.81");
                            return r;
                        }))
                .andExpect(MockMvcResultMatchers.status().isOk());

        MigMappingJob staleReq = cloneJobRequest(job, "string.lower(t0.COL_A)");
        MvcResult conflictMvc = mockMvc.perform(MockMvcRequestBuilders.put("/api/jobs/" + job.getId())
                        .param("expectedVersion", "1")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(staleReq))
                        .with(r -> {
                            r.setRemoteAddr("99.6.147.56");
                            return r;
                        }))
                .andExpect(MockMvcResultMatchers.status().isOk())
                .andReturn();
        JsonNode conflictJson = objectMapper.readTree(conflictMvc.getResponse().getContentAsString(java.nio.charset.StandardCharsets.UTF_8));
        assertEquals(ErrorCode.VERSION_CONFLICT, conflictJson.path("code").asInt());
        assertEquals(2, conflictJson.path("data").path("latestVersion").asInt());
        assertEquals(1, conflictJson.path("data").path("expectedVersion").asInt());
        assertEquals("苏鑫哲", conflictJson.path("data").path("updatedByName").asText());
        assertEquals("99.6.147.81", conflictJson.path("data").path("updatedByIp").asText());
        assertEquals(2, conflictJson.path("data").path("latestJob").path("version").asInt());
    }

    @Test
    void mappingJobSaveEnforcesOptimisticLockAndRemainsBackwardCompatible() throws Exception {
        MigProject project = createTestProject("optlock");
        MigMappingJob created = createTestJob(project.getId(), "JOB_COLLAB_1", "COLLAB_T1", "COL_A", "COL_A");
        assertEquals(Integer.valueOf(1), created.getVersion());

        // Colleague A (99.6.147.81 -> 苏鑫哲) saves v1 -> v2 via controller with expectedVersion = 1
        MigMappingJob v2Req = cloneJobRequest(created, "string.upper(t0.COL_A)");
        MigMappingJob v2Saved;
        try {
            bindClientIp("99.6.147.81");
            Result<MigMappingJob> updateRes = mappingJobController.update(
                    created.getId(), v2Req, "苏鑫哲修改表达式", false, false, Integer.valueOf(1));
            v2Saved = updateRes.getData();
        } finally {
            RequestContextHolder.resetRequestAttributes();
        }
        assertNotNull(v2Saved);
        assertEquals(Integer.valueOf(2), v2Saved.getVersion());

        // Colleague B (99.6.147.56 -> 张溢政) tries to save with stale expectedVersion = 1 -> VERSION_CONFLICT
        MigMappingJob staleReq = cloneJobRequest(created, "string.lower(t0.COL_A)");
        BizException conflictEx;
        try {
            bindClientIp("99.6.147.56");
            conflictEx = assertThrows(BizException.class, () ->
                    mappingJobService.save(staleReq, "张溢政尝试覆盖", false, false, Integer.valueOf(1)));
        } finally {
            RequestContextHolder.resetRequestAttributes();
        }

        assertEquals(ErrorCode.VERSION_CONFLICT, conflictEx.getCode());
        assertTrue(conflictEx.getMessage().contains("苏鑫哲"));
        assertTrue(conflictEx.getMessage().contains("v2"));
        assertNotNull(conflictEx.getData());
        assertTrue(conflictEx.getData() instanceof Map);
        @SuppressWarnings("unchecked")
        Map<String, Object> data = (Map<String, Object>) conflictEx.getData();
        assertEquals(Integer.valueOf(2), data.get("latestVersion"));
        assertEquals(Integer.valueOf(1), data.get("expectedVersion"));
        assertEquals("苏鑫哲", data.get("updatedByName"));
        assertEquals("99.6.147.81", data.get("updatedByIp"));
        assertNotNull(data.get("updatedAt"));
        assertTrue(data.get("latestJob") instanceof MigMappingJob);
        MigMappingJob latestJob = (MigMappingJob) data.get("latestJob");
        assertEquals(Integer.valueOf(2), latestJob.getVersion());
        assertTrue(latestJob.getDslJson().contains("string.upper(t0.COL_A)"));

        // GlobalExceptionHandler returns structured Result with code=40901 and data payload
        Result<Object> errorResult = globalExceptionHandler.handleBiz(conflictEx);
        assertEquals(ErrorCode.VERSION_CONFLICT, errorResult.getCode());
        assertNotNull(errorResult.getData());
        assertEquals(data, errorResult.getData());

        // Pure layout / enabled update bypasses version conflict even if stale expectedVersion is passed
        MigMappingJob layoutOnly = new MigMappingJob();
        layoutOnly.setId(created.getId());
        layoutOnly.setUiLayoutJson("{\"x\":120,\"y\":240}");
        MigMappingJob layoutSaved = mappingJobService.save(layoutOnly, null, false, false, Integer.valueOf(1));
        assertEquals("{\"x\":120,\"y\":240}", layoutSaved.getUiLayoutJson());
        assertEquals(Integer.valueOf(2), layoutSaved.getVersion());

        // Backward compatibility: expectedVersion == null allows save without version check (v2 -> v3)
        MigMappingJob compatReq = cloneJobRequest(created, "trim(t0.COL_A)");
        MigMappingJob v3Saved = mappingJobService.save(compatReq, "兼容无expectedVersion保存");
        assertEquals(Integer.valueOf(3), v3Saved.getVersion());

        // Matching expectedVersion == 3 succeeds (v3 -> v4)
        MigMappingJob matchReq = cloneJobRequest(v3Saved, "nvl(t0.COL_A, '')");
        MigMappingJob v4Saved = mappingJobService.save(matchReq, "匹配版本保存", false, false, Integer.valueOf(3));
        assertEquals(Integer.valueOf(4), v4Saved.getVersion());

        // Fallback to MigAuditLog when latest snapshot has legacy createdBy="admin"
        MigMappingSnapshot legacySnap = new MigMappingSnapshot();
        legacySnap.setJobId(created.getId());
        legacySnap.setVersion(Integer.valueOf(4));
        legacySnap.setDslJson(v4Saved.getDslJson());
        legacySnap.setChangeNote("legacy");
        legacySnap.setCreatedBy("admin");
        legacySnap.setCreatedAt(LocalDateTime.now());
        snapshotMapper.insert(legacySnap);

        MigAuditLog auditRow = new MigAuditLog();
        auditRow.setClientIp("99.6.147.56");
        auditRow.setModule("JOB");
        auditRow.setAction("UPDATE");
        auditRow.setResourceName(v4Saved.getJobCode());
        auditRow.setProjectId(project.getId());
        auditRow.setDetailText("保存映射任务 v4");
        auditRow.setStatus("SUCCESS");
        auditRow.setCreatedAt(LocalDateTime.now());
        auditLogMapper.insert(auditRow);

        MigMappingJob staleReq2 = cloneJobRequest(v4Saved, "COL_A");
        BizException fallbackEx = assertThrows(BizException.class, () ->
                mappingJobService.save(staleReq2, "过期版本2", false, false, Integer.valueOf(2)));
        assertEquals(ErrorCode.VERSION_CONFLICT, fallbackEx.getCode());
        @SuppressWarnings("unchecked")
        Map<String, Object> fallbackData = (Map<String, Object>) fallbackEx.getData();
        assertEquals("张溢政", fallbackData.get("updatedByName"));
        assertEquals("99.6.147.56", fallbackData.get("updatedByIp"));
    }

    @Test
    void regressionGuardsAutoSaveVersionBumpSelfNudgeCooldownAndBlankStreamTabId(@TempDir Path isolatedDir) throws Exception {
        // 1. Blank/missing tabId on /api/collab/stream with Accept: text/event-stream must return 400 JSON (never HTTP 500)
        MvcResult blankTabMvc = mockMvc.perform(MockMvcRequestBuilders.get("/api/collab/stream")
                        .param("tabId", "")
                        .accept(MediaType.TEXT_EVENT_STREAM))
                .andExpect(MockMvcResultMatchers.status().isBadRequest())
                .andReturn();
        JsonNode blankTabJson = objectMapper.readTree(
                blankTabMvc.getResponse().getContentAsString(java.nio.charset.StandardCharsets.UTF_8));
        assertEquals(ErrorCode.INVALID_PARAM, blankTabJson.path("code").asInt());

        // 2. Self-nudge blocked & rapid duplicate nudge rate-limited by cooldown
        AuditOperatorDirectoryService dir = createIsolatedDirectory(isolatedDir);
        AtomicLong now = new AtomicLong(3_000_000L);
        TestableCollabPresenceService svc = new TestableCollabPresenceService(dir, objectMapper, now::get);
        try {
            svc.openStream("tab-self", "99.6.147.81");
            svc.openStream("tab-peer", "99.6.147.56");

            CollabPresenceService.NudgeReq selfNudge = new CollabPresenceService.NudgeReq();
            selfNudge.setType("PING");
            selfNudge.setFromTabId("tab-self");
            selfNudge.setTargetTabId("tab-self");
            assertEquals(0, svc.sendNudge("99.6.147.81", selfNudge).getDeliveredCount());

            CollabPresenceService.NudgeReq first = new CollabPresenceService.NudgeReq();
            first.setType("PING");
            first.setFromTabId("tab-self");
            first.setTargetTabId("tab-peer");
            first.setMessage("hi");
            assertEquals(1, svc.sendNudge("99.6.147.81", first).getDeliveredCount());
            // Immediate second nudge within cooldown -> suppressed
            assertEquals(0, svc.sendNudge("99.6.147.81", first).getDeliveredCount());
            // After cooldown elapses -> delivered again
            now.addAndGet(CollabPresenceService.NUDGE_COOLDOWN_MS + 100L);
            assertEquals(1, svc.sendNudge("99.6.147.81", first).getDeliveredCount());
        } finally {
            svc.shutdown();
        }

        // 3. Auto-save with changed DSL bumps version so parallel editor cannot silently overwrite
        MigProject proj = createTestProject("autosavebump");
        MigMappingJob job = createTestJob(proj.getId(), "JOB_AUTOSAVE_1", "AUTO_T1", "COL_A", "COL_A");
        assertEquals(Integer.valueOf(1), job.getVersion());

        MigMappingJob autoReq = cloneJobRequest(job, "string.upper(t0.COL_A)");
        MigMappingJob autoSaved = mappingJobService.save(autoReq, "自动保存", true, false, Integer.valueOf(1));
        assertEquals(Integer.valueOf(2), autoSaved.getVersion());

        // Stale save with expectedVersion=1 must now fail with 40901 VERSION_CONFLICT
        MigMappingJob stalePeerReq = cloneJobRequest(job, "string.lower(t0.COL_A)");
        BizException conflictEx = assertThrows(BizException.class, () ->
                mappingJobService.save(stalePeerReq, "并行同事保存", false, false, Integer.valueOf(1)));
        assertEquals(ErrorCode.VERSION_CONFLICT, conflictEx.getCode());
    }

    private void bindClientIp(String ip) {
        MockHttpServletRequest req = new MockHttpServletRequest();
        req.setRemoteAddr(ip);
        RequestContextHolder.setRequestAttributes(new ServletRequestAttributes(req));
    }

    private MigProject createTestProject(String tag) throws Exception {
        String srcUrl = "jdbc:h2:mem:collab_src_" + tag + "_" + System.nanoTime() + ";DB_CLOSE_DELAY=-1;DATABASE_TO_UPPER=TRUE";
        String tgtUrl = "jdbc:h2:mem:collab_tgt_" + tag + "_" + System.nanoTime() + ";DB_CLOSE_DELAY=-1;DATABASE_TO_UPPER=TRUE";

        try (Connection sc = DriverManager.getConnection(srcUrl, "sa", "");
             Statement st = sc.createStatement()) {
            st.execute("CREATE TABLE SRC_T (ID BIGINT PRIMARY KEY, COL_A VARCHAR(100))");
        }
        try (Connection tc = DriverManager.getConnection(tgtUrl, "sa", "");
             Statement st = tc.createStatement()) {
            st.execute("CREATE TABLE TGT_T (ID BIGINT PRIMARY KEY, COL_A VARCHAR(100))");
        }

        DatasourceService.DatasourceUpsertReq srcReq = new DatasourceService.DatasourceUpsertReq();
        srcReq.setName("COLLAB_SRC_" + System.nanoTime());
        srcReq.setRole("SOURCE");
        srcReq.setDbType("H2");
        srcReq.setJdbcUrl(srcUrl);
        srcReq.setUsername("sa");
        srcReq.setPassword("");
        srcReq.setDefaultSchema("PUBLIC");
        MigDatasource srcDs = datasourceService.create(srcReq);

        DatasourceService.DatasourceUpsertReq tgtReq = new DatasourceService.DatasourceUpsertReq();
        tgtReq.setName("COLLAB_TGT_" + System.nanoTime());
        tgtReq.setRole("TARGET");
        tgtReq.setDbType("H2");
        tgtReq.setJdbcUrl(tgtUrl);
        tgtReq.setUsername("sa");
        tgtReq.setPassword("");
        tgtReq.setDefaultSchema("PUBLIC");
        MigDatasource tgtDs = datasourceService.create(tgtReq);

        MigProject proj = new MigProject();
        proj.setProjectCode("PROJ_COLLAB_" + tag + "_" + System.nanoTime());
        proj.setName("协作测试项目_" + tag + "_" + System.nanoTime());
        proj.setSourceDsId(srcDs.getId());
        proj.setTargetDsId(tgtDs.getId());
        proj.setSourceSchema("PUBLIC");
        proj.setTargetSchema("PUBLIC");
        return projectService.create(proj);
    }

    private MigMappingJob createTestJob(Long projectId, String jobCode, String jobName,
                                        String srcCol, String tgtCol) throws Exception {
        MappingJobDsl dsl = buildSimpleDsl(jobCode, jobName, srcCol, tgtCol);
        MigMappingJob req = new MigMappingJob();
        req.setProjectId(projectId);
        req.setJobCode(jobCode);
        req.setJobName(jobName);
        req.setDslJson(objectMapper.writeValueAsString(dsl));
        req.setDependsOnJson("[]");
        return mappingJobService.save(req, "初始化测试任务");
    }

    private MigMappingJob cloneJobRequest(MigMappingJob base, String colAExpr) throws Exception {
        MappingJobDsl dsl = buildSimpleDsl(base.getJobCode(), base.getJobName(), colAExpr, "COL_A");
        MigMappingJob req = new MigMappingJob();
        req.setId(base.getId());
        req.setProjectId(base.getProjectId());
        req.setJobCode(base.getJobCode());
        req.setJobName(base.getJobName());
        req.setEnabled(base.getEnabled());
        req.setDslJson(objectMapper.writeValueAsString(dsl));
        req.setDependsOnJson("[]");
        return req;
    }

    private MappingJobDsl buildSimpleDsl(String jobCode, String jobName, String colAExpr, String tgtCol) {
        MappingJobDsl dsl = new MappingJobDsl();
        dsl.setJobCode(jobCode);
        dsl.setJobName(jobName);
        MappingJobDsl.SourceSpec src = new MappingJobDsl.SourceSpec();
        src.setMode("SINGLE");
        MappingJobDsl.TableRef baseTable = new MappingJobDsl.TableRef();
        baseTable.setAlias("t0");
        baseTable.setSchema("PUBLIC");
        baseTable.setTable("SRC_T");
        src.setBaseTable(baseTable);
        dsl.setSource(src);

        MappingJobDsl.TargetTableSpec tgt = new MappingJobDsl.TargetTableSpec();
        tgt.setTargetId("tgt_1");
        tgt.setSchema("PUBLIC");
        tgt.setTable("TGT_T");
        MappingJobDsl.FieldMappingSpec f1 = new MappingJobDsl.FieldMappingSpec();
        f1.setTargetCol("ID");
        f1.setSourceCol("t0.ID");
        f1.setMode("DIRECT");
        MappingJobDsl.FieldMappingSpec f2 = new MappingJobDsl.FieldMappingSpec();
        f2.setTargetCol(tgtCol);
        if ("COL_A".equals(colAExpr)) {
            f2.setMode("DIRECT");
            f2.setSourceCol("t0.COL_A");
        } else {
            f2.setMode("EXPR");
            f2.setExpr(colAExpr);
        }
        tgt.setFieldMappings(Arrays.asList(f1, f2));
        dsl.setTargets(Collections.singletonList(tgt));
        dsl.setDependsOn(Collections.<String>emptyList());
        return dsl;
    }
}
