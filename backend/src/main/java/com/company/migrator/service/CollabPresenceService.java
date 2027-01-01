package com.company.migrator.service;

import com.company.migrator.common.BizException;
import com.company.migrator.common.ErrorCode;
import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.OffsetDateTime;
import java.time.format.DateTimeFormatter;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.LongSupplier;
import java.util.regex.Pattern;
import javax.annotation.PreDestroy;
import lombok.AllArgsConstructor;
import lombok.Data;
import lombok.NoArgsConstructor;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Service;
import org.springframework.util.StringUtils;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

/**
 * 零登录实时在线感知、同表防撞软锁与协作广播服务（纯进程内 ConcurrentHashMap + SseEmitter，无新增表/无外部中间件）。
 */
@Service
public class CollabPresenceService {
    private static final Logger log = LoggerFactory.getLogger(CollabPresenceService.class);

    static final long SSE_TIMEOUT_MS = 30L * 60L * 1000L;
    static final int MAX_STREAMS = 200;
    static final int MAX_SESSIONS = 500;
    static final long SESSION_TTL_MS = 35_000L;
    static final long CLEANUP_INTERVAL_MS = 10_000L;
    static final long KEEPALIVE_INTERVAL_MS = 20_000L;
    static final long BROADCAST_THROTTLE_MS = 300L;
    static final long NUDGE_COOLDOWN_MS = 3_000L;

    private static final String[] AVATAR_TONES = new String[] {
            "indigo", "blue", "green", "amber", "purple", "slate"
    };
    private static final MediaType SSE_TEXT_UTF8 = new MediaType("text", "plain", StandardCharsets.UTF_8);
    private static final Pattern IPV4_PATTERN = Pattern.compile(
            "^(?:25[0-5]|2[0-4]\\d|1\\d\\d|[1-9]?\\d)(?:\\.(?:25[0-5]|2[0-4]\\d|1\\d\\d|[1-9]?\\d)){3}$");
    private static final Pattern CJK_PATTERN = Pattern.compile("[\\u4e00-\\u9fa5]");

    private static final Comparator<ClientPresence> PRESENCE_COMPARATOR = new Comparator<ClientPresence>() {
        @Override
        public int compare(ClientPresence a, ClientPresence b) {
            int cmp = Long.compare(a.getConnectedAtMs(), b.getConnectedAtMs());
            if (cmp != 0) {
                return cmp;
            }
            String ta = a.getTabId() != null ? a.getTabId() : "";
            String tb = b.getTabId() != null ? b.getTabId() : "";
            return ta.compareTo(tb);
        }
    };

    private final AuditOperatorDirectoryService operatorDirectoryService;
    private final ObjectMapper objectMapper;
    private final LongSupplier clock;
    private final ScheduledExecutorService scheduler;
    private final ExecutorService fanoutExecutor;

    private final ConcurrentHashMap<String, ClientPresence> sessions =
            new ConcurrentHashMap<String, ClientPresence>();
    private final ConcurrentHashMap<String, StreamHolder> streams =
            new ConcurrentHashMap<String, StreamHolder>();
    private final ConcurrentHashMap<String, Long> nudgeCooldowns =
            new ConcurrentHashMap<String, Long>();

    private final AtomicBoolean presenceBroadcastScheduled = new AtomicBoolean(false);
    private volatile long lastPresenceBroadcastMs = 0L;
    private volatile boolean shuttingDown = false;

    @Autowired
    public CollabPresenceService(AuditOperatorDirectoryService operatorDirectoryService,
                                 ObjectMapper objectMapper) {
        this(operatorDirectoryService, objectMapper, new LongSupplier() {
            @Override
            public long getAsLong() {
                return System.currentTimeMillis();
            }
        }, true);
    }

    /** Package-private constructor for deterministic unit tests (custom clock & optional background timer). */
    CollabPresenceService(AuditOperatorDirectoryService operatorDirectoryService,
                          ObjectMapper objectMapper,
                          LongSupplier clock,
                          boolean startBackgroundTasks) {
        this.operatorDirectoryService = operatorDirectoryService;
        this.objectMapper = objectMapper != null ? objectMapper : new ObjectMapper();
        this.clock = clock != null ? clock : new LongSupplier() {
            @Override
            public long getAsLong() {
                return System.currentTimeMillis();
            }
        };
        this.scheduler = Executors.newSingleThreadScheduledExecutor(new ThreadFactory() {
            @Override
            public Thread newThread(Runnable r) {
                Thread t = new Thread(r, "collab-presence-scheduler");
                t.setDaemon(true);
                return t;
            }
        });
        if (startBackgroundTasks) {
            final AtomicInteger fanoutSeq = new AtomicInteger(1);
            this.fanoutExecutor = new ThreadPoolExecutor(
                    2,
                    4,
                    60L,
                    TimeUnit.SECONDS,
                    new ArrayBlockingQueue<Runnable>(512),
                    new ThreadFactory() {
                        @Override
                        public Thread newThread(Runnable r) {
                            Thread t = new Thread(r, "collab-sse-fanout-" + fanoutSeq.getAndIncrement());
                            t.setDaemon(true);
                            return t;
                        }
                    },
                    new ThreadPoolExecutor.DiscardOldestPolicy());
            this.scheduler.scheduleAtFixedRate(new Runnable() {
                @Override
                public void run() {
                    try {
                        cleanupExpiredSessions();
                    } catch (Throwable t) {
                        log.debug("Collab cleanup task error: {}", t.getMessage());
                    }
                }
            }, CLEANUP_INTERVAL_MS, CLEANUP_INTERVAL_MS, TimeUnit.MILLISECONDS);
            this.scheduler.scheduleAtFixedRate(new Runnable() {
                @Override
                public void run() {
                    try {
                        sendKeepalive();
                    } catch (Throwable t) {
                        log.debug("Collab keepalive task error: {}", t.getMessage());
                    }
                }
            }, KEEPALIVE_INTERVAL_MS, KEEPALIVE_INTERVAL_MS, TimeUnit.MILLISECONDS);
        } else {
            this.fanoutExecutor = null;
        }
    }

    @PreDestroy
    public void shutdown() {
        shuttingDown = true;
        List<StreamHolder> holders = new ArrayList<StreamHolder>(streams.values());
        streams.clear();
        for (StreamHolder holder : holders) {
            completeHolderQuietly(holder);
        }
        if (fanoutExecutor != null) {
            fanoutExecutor.shutdownNow();
        }
        scheduler.shutdownNow();
    }

    public OperatorIdentity resolveIdentity(String clientIp) {
        String ip = normalizeIp(clientIp);
        String resolved = operatorDirectoryService != null ? operatorDirectoryService.resolveName(ip) : null;
        boolean known = StringUtils.hasText(resolved);
        String operatorName = known ? resolved.trim() : formatFallbackOperatorName(ip);
        String avatarText = known ? buildKnownAvatarText(operatorName) : buildIpAvatarText(ip);
        String avatarTone = resolveAvatarTone(known ? operatorName : ip);
        return new OperatorIdentity(ip, operatorName, known, avatarText, avatarTone);
    }

    public SseEmitter openStream(String tabId, String clientIp) {
        final String cleanTabId = requireTabId(tabId);
        final OperatorIdentity me = resolveIdentity(clientIp);
        final long now = nowMs();

        if (!streams.containsKey(cleanTabId) && streams.size() >= MAX_STREAMS) {
            cleanupExpiredSessions();
            if (!streams.containsKey(cleanTabId) && streams.size() >= MAX_STREAMS) {
                evictOldestStream();
            }
        }

        final SseEmitter emitter = createEmitter(SSE_TIMEOUT_MS);
        final StreamHolder holder = new StreamHolder(cleanTabId, me.getIp(), emitter, now);

        StreamHolder previous = streams.put(cleanTabId, holder);
        if (previous != null) {
            completeHolderQuietly(previous);
        }

        emitter.onCompletion(new Runnable() {
            @Override
            public void run() {
                streams.remove(cleanTabId, holder);
            }
        });
        emitter.onTimeout(new Runnable() {
            @Override
            public void run() {
                streams.remove(cleanTabId, holder);
                completeHolderQuietly(holder);
            }
        });
        emitter.onError(new java.util.function.Consumer<Throwable>() {
            @Override
            public void accept(Throwable throwable) {
                streams.remove(cleanTabId, holder);
                completeHolderQuietly(holder);
            }
        });

        boolean newlyAdded = ensurePresenceOnConnect(cleanTabId, me, now);

        Map<String, Object> initPayload = new LinkedHashMap<String, Object>();
        initPayload.put("me", me);
        initPayload.put("onlineUsers", snapshotOnlineUsers());
        initPayload.put("serverTimeMs", Long.valueOf(now));

        if (!sendEventToHolder(holder, "init", toJsonQuietly(initPayload))) {
            streams.remove(cleanTabId, holder);
            completeHolderQuietly(holder);
        } else if (newlyAdded) {
            schedulePresenceBroadcast();
        }
        return emitter;
    }

    public HeartbeatRes heartbeat(String clientIp, HeartbeatReq req) {
        if (req == null) {
            throw new BizException(ErrorCode.INVALID_PARAM, "心跳参数不能为空");
        }
        final String tabId = requireTabId(req.getTabId());
        final OperatorIdentity identity = resolveIdentity(clientIp);
        final long now = nowMs();

        if (!sessions.containsKey(tabId) && sessions.size() >= MAX_SESSIONS) {
            cleanupExpiredSessions();
            if (!sessions.containsKey(tabId) && sessions.size() >= MAX_SESSIONS) {
                evictOldestSession();
            }
        }

        final AtomicBoolean changed = new AtomicBoolean(false);
        sessions.compute(tabId, (k, prev) -> {
            ClientPresence next = new ClientPresence();
            next.setTabId(tabId);
            next.setClientIp(identity.getIp());
            next.setOperatorName(identity.getOperatorName());
            next.setKnownOperator(identity.isKnownOperator());
            next.setAvatarText(identity.getAvatarText());
            next.setAvatarTone(identity.getAvatarTone());
            next.setRoutePath(truncateNullable(req.getRoutePath(), 256));
            next.setPageLabel(truncateNullable(req.getPageLabel(), 128));
            next.setProjectId(truncateNullable(req.getProjectId(), 64));
            next.setProjectName(truncateNullable(req.getProjectName(), 128));
            next.setJobId(truncateNullable(req.getJobId(), 64));
            next.setJobCode(truncateNullable(req.getJobCode(), 128));
            next.setTargetTable(truncateNullable(req.getTargetTable(), 128));
            next.setFocusCol(truncateNullable(req.getFocusCol(), 128));
            next.setMode(normalizeMode(req.getMode()));
            next.setLastSeenMs(now);
            next.setConnectedAtMs(prev != null ? prev.getConnectedAtMs() : now);
            if (prev == null || hasSubstantiveChange(prev, next)) {
                changed.set(true);
            }
            return next;
        });

        if (changed.get()) {
            schedulePresenceBroadcast();
        }

        return new HeartbeatRes(countActiveSessions(now), now);
    }

    public boolean leave(String tabId) {
        if (!StringUtils.hasText(tabId)) {
            return false;
        }
        String cleanTabId = tabId.trim();
        ClientPresence removedSession = sessions.remove(cleanTabId);
        StreamHolder removedStream = streams.remove(cleanTabId);
        if (removedStream != null) {
            completeHolderQuietly(removedStream);
        }
        if (removedSession != null) {
            schedulePresenceBroadcast();
            return true;
        }
        return removedStream != null;
    }

    public void broadcastJobUpdated(Long jobId, Long projectId, String jobCode,
                                    Integer version, String updatedByIp, String changeNote) {
        if (shuttingDown || streams.isEmpty()) {
            return;
        }
        OperatorIdentity updater = resolveIdentity(updatedByIp);
        JobUpdatedEvent event = new JobUpdatedEvent();
        event.setJobId(jobId != null ? String.valueOf(jobId) : null);
        event.setProjectId(projectId != null ? String.valueOf(projectId) : null);
        event.setJobCode(jobCode);
        event.setVersion(version);
        event.setUpdatedByName(updater.getOperatorName());
        event.setUpdatedByIp(updater.getIp());
        event.setUpdatedAt(OffsetDateTime.now().truncatedTo(ChronoUnit.SECONDS)
                .format(DateTimeFormatter.ISO_OFFSET_DATE_TIME));
        event.setChangeNote(truncateNullable(changeNote, 256));

        final String json = toJsonQuietly(event);
        final List<StreamHolder> targets = new ArrayList<StreamHolder>(streams.values());
        dispatchFanout(new Runnable() {
            @Override
            public void run() {
                for (StreamHolder holder : targets) {
                    sendEventToHolder(holder, "job_updated", json);
                }
            }
        });
    }

    public NudgeSendResult sendNudge(String fromIp, NudgeReq req) {
        if (req == null) {
            throw new BizException(ErrorCode.INVALID_PARAM, "协作提醒参数不能为空");
        }
        String type = normalizeNudgeType(req.getType());
        String targetTabId = StringUtils.hasText(req.getTargetTabId()) ? req.getTargetTabId().trim() : null;
        String targetIp = StringUtils.hasText(req.getTargetIp()) ? normalizeIp(req.getTargetIp()) : null;
        if (targetTabId == null && targetIp == null) {
            throw new BizException(ErrorCode.INVALID_PARAM, "目标 tabId 或目标 IP 不能同时为空");
        }

        OperatorIdentity from = resolveIdentity(fromIp);
        String fromTabId = StringUtils.hasText(req.getFromTabId()) ? req.getFromTabId().trim() : null;
        long now = nowMs();

        String eventId = UUID.randomUUID().toString();
        // Prevent self-nudge when targetTabId explicitly matches sender's tabId
        if (targetTabId != null && fromTabId != null && targetTabId.equals(fromTabId)) {
            return new NudgeSendResult(0, eventId, now);
        }

        // Per-sender/target/type cooldown to prevent rapid notification flooding
        String senderKey = fromTabId != null ? fromTabId : from.getIp();
        String targetKey = targetTabId != null ? ("tab:" + targetTabId) : ("ip:" + targetIp);
        String cooldownKey = senderKey + "|" + targetKey + "|" + type;
        Long prevSent = nudgeCooldowns.get(cooldownKey);
        if (prevSent != null && (now - prevSent.longValue()) < NUDGE_COOLDOWN_MS) {
            return new NudgeSendResult(0, eventId, now);
        }
        nudgeCooldowns.put(cooldownKey, Long.valueOf(now));

        NudgeEvent event = new NudgeEvent();
        event.setId(eventId);
        event.setType(type);
        event.setFromIp(from.getIp());
        event.setFromName(from.getOperatorName());
        event.setFromTabId(fromTabId);
        event.setTargetTabId(targetTabId);
        event.setTargetIp(targetIp);
        event.setProjectId(truncateNullable(req.getProjectId(), 64));
        event.setJobId(truncateNullable(req.getJobId(), 64));
        event.setJobCode(truncateNullable(req.getJobCode(), 128));
        event.setTargetTable(truncateNullable(req.getTargetTable(), 128));
        event.setRoutePath(truncateNullable(req.getRoutePath(), 256));
        event.setMessage(truncateNullable(req.getMessage(), 300));
        event.setSentAtMs(now);

        String json = toJsonQuietly(event);
        int delivered = 0;

        if (targetTabId != null) {
            StreamHolder direct = streams.get(targetTabId);
            if (direct != null) {
                if (sendEventToHolder(direct, "nudge", json)) {
                    delivered = 1;
                }
                return new NudgeSendResult(delivered, event.getId(), now);
            }
            if (targetIp == null) {
                return new NudgeSendResult(0, event.getId(), now);
            }
        }

        if (targetIp != null) {
            for (StreamHolder holder : new ArrayList<StreamHolder>(streams.values())) {
                if (fromTabId != null && fromTabId.equals(holder.tabId)) {
                    continue;
                }
                if (targetIp.equals(holder.clientIp)) {
                    if (sendEventToHolder(holder, "nudge", json)) {
                        delivered++;
                    }
                }
            }
        }
        return new NudgeSendResult(delivered, event.getId(), now);
    }

    public List<ClientPresence> snapshotOnlineUsers() {
        long now = nowMs();
        List<ClientPresence> list = new ArrayList<ClientPresence>(sessions.size());
        for (ClientPresence p : sessions.values()) {
            if (p != null && (now - p.getLastSeenMs()) <= SESSION_TTL_MS) {
                list.add(copyPresence(p));
            }
        }
        Collections.sort(list, PRESENCE_COMPARATOR);
        return list;
    }

    int cleanupExpiredSessions() {
        final long now = nowMs();
        int removed = 0;
        for (Map.Entry<String, ClientPresence> entry : sessions.entrySet()) {
            final ClientPresence p = entry.getValue();
            if (p != null && (now - p.getLastSeenMs()) > SESSION_TTL_MS) {
                if (sessions.remove(entry.getKey(), p)) {
                    removed++;
                    // Only evict stream if it was NOT freshly reconnected after p.lastSeenMs
                    streams.computeIfPresent(entry.getKey(), (k, existingStream) -> {
                        if (existingStream.createdAtMs <= p.getLastSeenMs()) {
                            completeHolderQuietly(existingStream);
                            return null;
                        }
                        return existingStream;
                    });
                }
            }
        }
        if (!nudgeCooldowns.isEmpty()) {
            for (Map.Entry<String, Long> e : nudgeCooldowns.entrySet()) {
                Long ts = e.getValue();
                if (ts == null || (now - ts.longValue()) > NUDGE_COOLDOWN_MS * 4L) {
                    nudgeCooldowns.remove(e.getKey(), ts);
                }
            }
        }
        if (removed > 0) {
            schedulePresenceBroadcast();
        }
        return removed;
    }

    void sendKeepalive() {
        if (shuttingDown || streams.isEmpty()) {
            return;
        }
        final List<StreamHolder> targets = new ArrayList<StreamHolder>(streams.values());
        dispatchFanout(new Runnable() {
            @Override
            public void run() {
                for (StreamHolder holder : targets) {
                    sendKeepaliveToHolder(holder);
                }
            }
        });
    }

    int getActiveStreamCount() {
        return streams.size();
    }

    int getActiveSessionCount() {
        return sessions.size();
    }

    protected SseEmitter createEmitter(long timeoutMs) {
        return new SseEmitter(timeoutMs);
    }

    void broadcastPresenceNow() {
        if (shuttingDown) {
            return;
        }
        lastPresenceBroadcastMs = nowMs();
        if (streams.isEmpty()) {
            return;
        }
        Map<String, Object> payload = new LinkedHashMap<String, Object>();
        payload.put("onlineUsers", snapshotOnlineUsers());
        payload.put("serverTimeMs", Long.valueOf(lastPresenceBroadcastMs));
        final String json = toJsonQuietly(payload);
        final List<StreamHolder> targets = new ArrayList<StreamHolder>(streams.values());
        dispatchFanout(new Runnable() {
            @Override
            public void run() {
                for (StreamHolder holder : targets) {
                    sendEventToHolder(holder, "presence", json);
                }
            }
        });
    }

    private void dispatchFanout(Runnable task) {
        if (shuttingDown) {
            return;
        }
        if (fanoutExecutor == null) {
            task.run();
            return;
        }
        try {
            fanoutExecutor.execute(task);
        } catch (RejectedExecutionException rex) {
            log.debug("Collab SSE fanout task dropped under backpressure: {}", rex.getMessage());
        }
    }

    private int countActiveSessions(long now) {
        int count = 0;
        for (ClientPresence p : sessions.values()) {
            if (p != null && (now - p.getLastSeenMs()) <= SESSION_TTL_MS) {
                count++;
            }
        }
        return count;
    }

    private void evictOldestSession() {
        String oldestKey = null;
        ClientPresence oldestVal = null;
        long oldestSeen = Long.MAX_VALUE;
        for (Map.Entry<String, ClientPresence> e : sessions.entrySet()) {
            ClientPresence p = e.getValue();
            if (p != null && p.getLastSeenMs() < oldestSeen) {
                oldestSeen = p.getLastSeenMs();
                oldestKey = e.getKey();
                oldestVal = p;
            }
        }
        if (oldestKey != null && oldestVal != null) {
            if (sessions.remove(oldestKey, oldestVal)) {
                StreamHolder removedStream = streams.remove(oldestKey);
                if (removedStream != null) {
                    completeHolderQuietly(removedStream);
                }
            }
        }
    }

    private void schedulePresenceBroadcast() {
        if (shuttingDown || streams.isEmpty()) {
            return;
        }
        if (presenceBroadcastScheduled.compareAndSet(false, true)) {
            long elapsed = nowMs() - lastPresenceBroadcastMs;
            long delayMs = elapsed >= BROADCAST_THROTTLE_MS ? 0L : (BROADCAST_THROTTLE_MS - elapsed);
            try {
                scheduler.schedule(new Runnable() {
                    @Override
                    public void run() {
                        presenceBroadcastScheduled.set(false);
                        try {
                            broadcastPresenceNow();
                        } catch (Throwable t) {
                            log.debug("Collab presence broadcast error: {}", t.getMessage());
                        }
                    }
                }, delayMs, TimeUnit.MILLISECONDS);
            } catch (RejectedExecutionException rex) {
                presenceBroadcastScheduled.set(false);
            }
        }
    }

    private boolean ensurePresenceOnConnect(final String tabId, final OperatorIdentity me, final long now) {
        if (!sessions.containsKey(tabId) && sessions.size() >= MAX_SESSIONS) {
            cleanupExpiredSessions();
            if (!sessions.containsKey(tabId) && sessions.size() >= MAX_SESSIONS) {
                evictOldestSession();
            }
        }
        final AtomicBoolean newlyAdded = new AtomicBoolean(false);
        sessions.compute(tabId, (k, existing) -> {
            if (existing != null) {
                ClientPresence updated = copyPresence(existing);
                updated.setClientIp(me.getIp());
                updated.setOperatorName(me.getOperatorName());
                updated.setKnownOperator(me.isKnownOperator());
                updated.setAvatarText(me.getAvatarText());
                updated.setAvatarTone(me.getAvatarTone());
                updated.setLastSeenMs(now);
                return updated;
            }
            ClientPresence fresh = new ClientPresence();
            fresh.setTabId(tabId);
            fresh.setClientIp(me.getIp());
            fresh.setOperatorName(me.getOperatorName());
            fresh.setKnownOperator(me.isKnownOperator());
            fresh.setAvatarText(me.getAvatarText());
            fresh.setAvatarTone(me.getAvatarTone());
            fresh.setMode("VIEW");
            fresh.setConnectedAtMs(now);
            fresh.setLastSeenMs(now);
            newlyAdded.set(true);
            return fresh;
        });
        return newlyAdded.get();
    }

    private void evictOldestStream() {
        StreamHolder oldest = null;
        long oldestSeen = Long.MAX_VALUE;
        for (StreamHolder holder : streams.values()) {
            ClientPresence p = sessions.get(holder.tabId);
            long seen = p != null ? p.getLastSeenMs() : holder.createdAtMs;
            if (seen < oldestSeen) {
                oldestSeen = seen;
                oldest = holder;
            }
        }
        if (oldest != null) {
            if (streams.remove(oldest.tabId, oldest)) {
                completeHolderQuietly(oldest);
            }
        }
    }

    private boolean sendEventToHolder(StreamHolder holder, String eventName, String jsonData) {
        synchronized (holder) {
            try {
                holder.emitter.send(SseEmitter.event()
                        .name(eventName)
                        .data(jsonData, SSE_TEXT_UTF8));
                return true;
            } catch (IOException ex) {
                streams.remove(holder.tabId, holder);
                completeQuietly(holder.emitter);
                return false;
            } catch (Throwable ex) {
                streams.remove(holder.tabId, holder);
                completeQuietly(holder.emitter);
                return false;
            }
        }
    }

    private void sendKeepaliveToHolder(StreamHolder holder) {
        synchronized (holder) {
            try {
                holder.emitter.send(SseEmitter.event().comment("keepalive"));
            } catch (Throwable ex) {
                streams.remove(holder.tabId, holder);
                completeQuietly(holder.emitter);
            }
        }
    }

    private void completeHolderQuietly(StreamHolder holder) {
        if (holder == null) {
            return;
        }
        synchronized (holder) {
            completeQuietly(holder.emitter);
        }
    }

    private void completeQuietly(SseEmitter emitter) {
        if (emitter == null) {
            return;
        }
        try {
            emitter.complete();
        } catch (Throwable ignored) {
        }
    }

    private String toJsonQuietly(Object payload) {
        try {
            return objectMapper.writeValueAsString(payload);
        } catch (Exception ex) {
            log.warn("Serialize collab SSE payload failed: {}", ex.getMessage());
            return "{}";
        }
    }

    private long nowMs() {
        return clock.getAsLong();
    }

    private static boolean hasSubstantiveChange(ClientPresence a, ClientPresence b) {
        return !eq(a.getOperatorName(), b.getOperatorName())
                || !eq(a.getRoutePath(), b.getRoutePath())
                || !eq(a.getPageLabel(), b.getPageLabel())
                || !eq(a.getProjectId(), b.getProjectId())
                || !eq(a.getProjectName(), b.getProjectName())
                || !eq(a.getJobId(), b.getJobId())
                || !eq(a.getJobCode(), b.getJobCode())
                || !eq(a.getTargetTable(), b.getTargetTable())
                || !eq(a.getFocusCol(), b.getFocusCol())
                || !eq(a.getMode(), b.getMode());
    }

    private static boolean eq(String a, String b) {
        return a == null ? b == null : a.equals(b);
    }

    private static ClientPresence copyPresence(ClientPresence src) {
        ClientPresence copy = new ClientPresence();
        copy.setTabId(src.getTabId());
        copy.setClientIp(src.getClientIp());
        copy.setOperatorName(src.getOperatorName());
        copy.setKnownOperator(src.isKnownOperator());
        copy.setAvatarText(src.getAvatarText());
        copy.setAvatarTone(src.getAvatarTone());
        copy.setRoutePath(src.getRoutePath());
        copy.setPageLabel(src.getPageLabel());
        copy.setProjectId(src.getProjectId());
        copy.setProjectName(src.getProjectName());
        copy.setJobId(src.getJobId());
        copy.setJobCode(src.getJobCode());
        copy.setTargetTable(src.getTargetTable());
        copy.setFocusCol(src.getFocusCol());
        copy.setMode(src.getMode());
        copy.setLastSeenMs(src.getLastSeenMs());
        copy.setConnectedAtMs(src.getConnectedAtMs());
        return copy;
    }

    private static String requireTabId(String raw) {
        if (!StringUtils.hasText(raw)) {
            throw new BizException(ErrorCode.INVALID_PARAM, "tabId 不能为空");
        }
        String trimmed = raw.trim();
        return trimmed.length() <= 128 ? trimmed : trimmed.substring(0, 128);
    }

    private static String normalizeMode(String rawMode) {
        if (!StringUtils.hasText(rawMode)) {
            return "VIEW";
        }
        String upper = rawMode.trim().toUpperCase(Locale.ROOT);
        if ("EDIT".equals(upper) || "READONLY_WATCH".equals(upper) || "VIEW".equals(upper)) {
            return upper;
        }
        return "VIEW";
    }

    private static String normalizeNudgeType(String rawType) {
        if (!StringUtils.hasText(rawType)) {
            throw new BizException(ErrorCode.INVALID_PARAM, "协作提醒类型不能为空");
        }
        String upper = rawType.trim().toUpperCase(Locale.ROOT);
        if ("TAKEOVER_REQUEST".equals(upper)
                || "TAKEOVER_GRANTED".equals(upper)
                || "PING".equals(upper)) {
            return upper;
        }
        throw new BizException(ErrorCode.INVALID_PARAM, "不支持的协作提醒类型: " + rawType);
    }

    public static String normalizeIp(String rawIp) {
        if (rawIp == null) {
            return "UNKNOWN";
        }
        String ip = rawIp.trim();
        if (ip.isEmpty()) {
            return "UNKNOWN";
        }
        if ("0:0:0:0:0:0:0:1".equals(ip) || "::1".equals(ip)) {
            return "127.0.0.1";
        }
        if (ip.startsWith("::ffff:") && ip.length() > 7) {
            return ip.substring(7);
        }
        if (ip.startsWith("0:0:0:0:0:ffff:") && ip.length() > 15) {
            return ip.substring(15);
        }
        return ip;
    }

    public static String formatFallbackOperatorName(String ip) {
        String normalized = normalizeIp(ip);
        if (IPV4_PATTERN.matcher(normalized).matches()) {
            String[] parts = normalized.split("\\.");
            return "工位(" + parts[2] + "." + parts[3] + ")";
        }
        return normalized;
    }

    private static String buildKnownAvatarText(String operatorName) {
        String trimmed = operatorName.trim();
        if (trimmed.isEmpty()) {
            return "?";
        }
        if (CJK_PATTERN.matcher(trimmed).find()) {
            return trimmed.length() >= 2 ? trimmed.substring(trimmed.length() - 2) : trimmed;
        }
        String[] parts = trimmed.split("\\s+");
        if (parts.length >= 2 && !parts[0].isEmpty() && !parts[1].isEmpty()) {
            return (parts[0].substring(0, 1) + parts[1].substring(0, 1)).toUpperCase(Locale.ROOT);
        }
        return (trimmed.length() >= 2 ? trimmed.substring(0, 2) : trimmed).toUpperCase(Locale.ROOT);
    }

    private static String buildIpAvatarText(String ip) {
        if (IPV4_PATTERN.matcher(ip).matches()) {
            String[] parts = ip.split("\\.");
            return parts[3];
        }
        if (ip.contains(":")) {
            String[] parts = ip.split(":");
            for (int i = parts.length - 1; i >= 0; i--) {
                if (!parts[i].isEmpty()) {
                    String seg = parts[i].toUpperCase(Locale.ROOT);
                    return seg.length() > 3 ? seg.substring(seg.length() - 3) : seg;
                }
            }
        }
        return ip.length() > 2 ? ip.substring(0, 2).toUpperCase(Locale.ROOT) : ip.toUpperCase(Locale.ROOT);
    }

    private static String resolveAvatarTone(String seed) {
        if (seed == null || seed.isEmpty()) {
            return AVATAR_TONES[0];
        }
        int hash = seed.hashCode();
        int idx = Math.abs(hash == Integer.MIN_VALUE ? 0 : hash) % AVATAR_TONES.length;
        return AVATAR_TONES[idx];
    }

    private static String truncateNullable(String raw, int maxLen) {
        if (raw == null) {
            return null;
        }
        String trimmed = raw.trim();
        if (trimmed.isEmpty()) {
            return null;
        }
        return trimmed.length() <= maxLen ? trimmed : trimmed.substring(0, maxLen);
    }

    private static final class StreamHolder {
        final String tabId;
        final String clientIp;
        final SseEmitter emitter;
        final long createdAtMs;

        StreamHolder(String tabId, String clientIp, SseEmitter emitter, long createdAtMs) {
            this.tabId = tabId;
            this.clientIp = clientIp;
            this.emitter = emitter;
            this.createdAtMs = createdAtMs;
        }
    }

    @Data
    @NoArgsConstructor
    @AllArgsConstructor
    public static class OperatorIdentity {
        private String ip;
        private String operatorName;
        private boolean knownOperator;
        private String avatarText;
        private String avatarTone;
    }

    @Data
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public static class ClientPresence {
        private String tabId;
        private String clientIp;
        private String operatorName;
        private boolean knownOperator;
        private String avatarText;
        private String avatarTone;
        private String routePath;
        private String pageLabel;
        private String projectId;
        private String projectName;
        private String jobId;
        private String jobCode;
        private String targetTable;
        private String focusCol;
        private String mode;
        private long lastSeenMs;
        private long connectedAtMs;
    }

    @Data
    public static class HeartbeatReq {
        private String tabId;
        private String routePath;
        private String pageLabel;
        private String projectId;
        private String projectName;
        private String jobId;
        private String jobCode;
        private String targetTable;
        private String focusCol;
        private String mode;
    }

    @Data
    @NoArgsConstructor
    @AllArgsConstructor
    public static class HeartbeatRes {
        private int onlineCount;
        private long serverTimeMs;
    }

    @Data
    public static class NudgeReq {
        private String type;
        private String fromTabId;
        private String targetTabId;
        private String targetIp;
        private String projectId;
        private String jobId;
        private String jobCode;
        private String targetTable;
        private String routePath;
        private String message;
    }

    @Data
    public static class NudgeEvent {
        private String id;
        private String type;
        private String fromIp;
        private String fromName;
        private String fromTabId;
        private String targetTabId;
        private String targetIp;
        private String projectId;
        private String jobId;
        private String jobCode;
        private String targetTable;
        private String routePath;
        private String message;
        private long sentAtMs;
    }

    @Data
    @NoArgsConstructor
    @AllArgsConstructor
    public static class NudgeSendResult {
        private int deliveredCount;
        private String id;
        private long sentAtMs;
    }

    @Data
    public static class JobUpdatedEvent {
        private String jobId;
        private String projectId;
        private String jobCode;
        private Integer version;
        private String updatedByName;
        private String updatedByIp;
        private String updatedAt;
        private String changeNote;
    }
}
