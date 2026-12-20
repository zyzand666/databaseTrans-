package com.company.migrator.datasource;

import com.company.migrator.common.AesGcmCryptoUtil;
import com.jcraft.jsch.JSch;
import com.jcraft.jsch.Session;
import java.io.File;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Map;
import java.util.Properties;
import java.util.concurrent.ConcurrentHashMap;
import javax.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

/**
 * 基于 JSch 的持久化与临时 SSH 本地端口转发管理器，支持云端隔离数据库（openGauss/Oracle/DM8）免跳板机直连。
 */
@Component
public class SshTunnelManager {
    private static final Logger log = LoggerFactory.getLogger(SshTunnelManager.class);
    private static final int DEFAULT_SSH_CONNECT_TIMEOUT_MS = 25_000;
    private static final String SAFE_KEY_ACCESS_ERROR = "配置的 SSH 私钥文件不可访问，请检查路径";

    private final AesGcmCryptoUtil cryptoUtil;
    private final Map<Long, ActiveTunnel> tunnels = new ConcurrentHashMap<Long, ActiveTunnel>();

    public SshTunnelManager(AesGcmCryptoUtil cryptoUtil) {
        this.cryptoUtil = cryptoUtil;
    }

    public synchronized int ensureTunnel(Long dsId, SshTunnelConfig cfg) throws Exception {
        return ensureTunnel(dsId, cfg, DEFAULT_SSH_CONNECT_TIMEOUT_MS);
    }

    public synchronized int ensureTunnel(Long dsId, SshTunnelConfig cfg, int connectTimeoutMs) throws Exception {
        String fp = fingerprint(cfg);
        ActiveTunnel existing = tunnels.get(dsId);
        if (existing != null && existing.isAlive() && existing.fingerprint.equals(fp)) {
            return existing.localPort;
        }
        if (existing != null) {
            closeQuietly(existing.session);
            tunnels.remove(dsId);
        }
        Session session = openSession(cfg, connectTimeoutMs);
        String remoteHost = (cfg.getSshRemoteHost() != null && !cfg.getSshRemoteHost().trim().isEmpty())
                ? cfg.getSshRemoteHost().trim() : "127.0.0.1";
        int remotePort = cfg.getSshRemotePort() != null && cfg.getSshRemotePort() > 0 ? cfg.getSshRemotePort() : 5432;
        int localPort = session.setPortForwardingL("127.0.0.1", 0, remoteHost, remotePort);
        tunnels.put(dsId, new ActiveTunnel(session, localPort, fp));
        log.info("Opened persistent SSH tunnel for ds#{}: 127.0.0.1:{} -> {}:{} via {}@{}:{}",
                dsId, localPort, remoteHost, remotePort,
                cfg.getSshUsername(), cfg.getSshHost(), cfg.getSshPort() != null ? cfg.getSshPort() : 22);
        return localPort;
    }

    public boolean isTunnelAlive(Long dsId) {
        ActiveTunnel t = tunnels.get(dsId);
        return t != null && t.isAlive();
    }

    /**
     * 查找配置完全一致且仍健康活跃的持久化 SSH 隧道，返回本地转发端口（未命中返回 null）。
     * 用于 testConnection 优先复用已有活隧道，避免重复 8s 冷建 SSH 会话。
     */
    public Integer findReusableActiveLocalPort(SshTunnelConfig cfg) {
        if (cfg == null) {
            return null;
        }
        String fp = fingerprint(cfg);
        for (ActiveTunnel t : tunnels.values()) {
            if (t != null && t.isAlive() && fp.equals(t.fingerprint)) {
                return t.localPort;
            }
        }
        return null;
    }

    public EphemeralTunnel openEphemeral(SshTunnelConfig cfg) throws Exception {
        return openEphemeral(cfg, DEFAULT_SSH_CONNECT_TIMEOUT_MS);
    }

    public EphemeralTunnel openEphemeral(SshTunnelConfig cfg, int connectTimeoutMs) throws Exception {
        Session session = openSession(cfg, connectTimeoutMs);
        String remoteHost = (cfg.getSshRemoteHost() != null && !cfg.getSshRemoteHost().trim().isEmpty())
                ? cfg.getSshRemoteHost().trim() : "127.0.0.1";
        int remotePort = cfg.getSshRemotePort() != null && cfg.getSshRemotePort() > 0 ? cfg.getSshRemotePort() : 5432;
        int localPort = session.setPortForwardingL("127.0.0.1", 0, remoteHost, remotePort);
        return new EphemeralTunnel(session, localPort);
    }

    public synchronized void closeTunnel(Long dsId) {
        if (dsId == null) return;
        ActiveTunnel removed = tunnels.remove(dsId);
        if (removed != null) {
            closeQuietly(removed.session);
        }
    }

    private Session openSession(SshTunnelConfig cfg, int connectTimeoutMs) throws Exception {
        if (cfg.getSshHost() == null || cfg.getSshHost().trim().isEmpty()) {
            throw new IllegalArgumentException("SSH 主机地址不能为空");
        }
        if (cfg.getSshUsername() == null || cfg.getSshUsername().trim().isEmpty()) {
            throw new IllegalArgumentException("SSH 用户名不能为空");
        }
        JSch jsch = new JSch();
        String authType = cfg.getSshAuthType() != null ? cfg.getSshAuthType().trim().toUpperCase() : "PRIVATE_KEY";
        String plainPassphrase = resolveSecret(cfg.getSshPassphrase(), cfg.getSshPassphraseEnc());
        String plainPwd = resolveSecret(cfg.getSshPassword(), cfg.getSshPasswordEnc());

        if ("PRIVATE_KEY".equals(authType)) {
            if (cfg.getSshPrivateKeyPath() == null || cfg.getSshPrivateKeyPath().trim().isEmpty()) {
                throw new IllegalArgumentException("SSH 私钥认证模式必须填写私钥文件路径");
            }
            String rawKeyPath = cfg.getSshPrivateKeyPath().trim();
            if (rawKeyPath.indexOf('\0') >= 0 || rawKeyPath.indexOf('\r') >= 0 || rawKeyPath.indexOf('\n') >= 0) {
                throw new IllegalArgumentException(SAFE_KEY_ACCESS_ERROR);
            }
            File keyFile = new File(rawKeyPath);
            if (!keyFile.exists() || !keyFile.isFile() || !keyFile.canRead()) {
                log.warn("SSH private key file is not accessible for host={}", cfg.getSshHost());
                throw new IllegalArgumentException(SAFE_KEY_ACCESS_ERROR);
            }
            try {
                if (plainPassphrase != null && !plainPassphrase.isEmpty()) {
                    jsch.addIdentity(keyFile.getAbsolutePath(), plainPassphrase);
                } else {
                    jsch.addIdentity(keyFile.getAbsolutePath());
                }
            } catch (Exception keyEx) {
                log.warn("Failed to load SSH private key for host={}: {}", cfg.getSshHost(), keyEx.getClass().getSimpleName());
                throw new IllegalArgumentException("加载配置的 SSH 私钥失败，请检查私钥格式或口令");
            }
        }

        int sshPort = cfg.getSshPort() != null && cfg.getSshPort() > 0 ? cfg.getSshPort() : 22;
        Session session = jsch.getSession(cfg.getSshUsername().trim(), cfg.getSshHost().trim(), sshPort);
        if ("PASSWORD".equals(authType) && plainPwd != null && !plainPwd.isEmpty()) {
            session.setPassword(plainPwd);
        }

        Properties props = new Properties();
        props.put("StrictHostKeyChecking", "no");
        props.put("PreferredAuthentications", "publickey,password,keyboard-interactive");
        session.setConfig(props);
        session.setServerAliveInterval(30_000);
        session.setServerAliveCountMax(3);
        int effectiveTimeoutMs = connectTimeoutMs >= 5_000 ? connectTimeoutMs : DEFAULT_SSH_CONNECT_TIMEOUT_MS;
        session.connect(effectiveTimeoutMs);
        return session;
    }

    private String resolveSecret(String plain, String enc) {
        if (plain != null && !plain.isEmpty() && !"******".equals(plain)) {
            return plain;
        }
        if (enc != null && !enc.isEmpty()) {
            return cryptoUtil.decrypt(enc);
        }
        return "";
    }

    private String fingerprint(SshTunnelConfig c) {
        String host = c.getSshHost() != null ? c.getSshHost().trim() : "";
        int port = c.getSshPort() != null && c.getSshPort() > 0 ? c.getSshPort() : 22;
        String user = c.getSshUsername() != null ? c.getSshUsername().trim() : "";
        String authType = c.getSshAuthType() != null && !c.getSshAuthType().trim().isEmpty()
                ? c.getSshAuthType().trim().toUpperCase() : "PRIVATE_KEY";
        String keyPath = c.getSshPrivateKeyPath() != null ? c.getSshPrivateKeyPath().trim() : "";
        String rHost = c.getSshRemoteHost() != null && !c.getSshRemoteHost().trim().isEmpty()
                ? c.getSshRemoteHost().trim() : "127.0.0.1";
        int rPort = c.getSshRemotePort() != null && c.getSshRemotePort() > 0 ? c.getSshRemotePort() : 5432;
        String pwdHash = secretHash(resolveSecret(c.getSshPassword(), c.getSshPasswordEnc()));
        String passHash = secretHash(resolveSecret(c.getSshPassphrase(), c.getSshPassphraseEnc()));
        return host + "|" + port + "|" + user + "|" + authType + "|" + keyPath
                + "|" + rHost + "|" + rPort + "|" + pwdHash + "|" + passHash;
    }

    private static String secretHash(String secret) {
        if (secret == null || secret.isEmpty()) {
            return "";
        }
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            byte[] digest = md.digest(secret.getBytes(StandardCharsets.UTF_8));
            StringBuilder sb = new StringBuilder(16);
            for (int i = 0; i < 8 && i < digest.length; i++) {
                sb.append(String.format("%02x", digest[i]));
            }
            return sb.toString();
        } catch (Exception e) {
            return String.valueOf(secret.hashCode());
        }
    }

    private void closeQuietly(Session s) {
        try {
            if (s != null && s.isConnected()) {
                s.disconnect();
            }
        } catch (Exception ignored) {
        }
    }

    @PreDestroy
    public void shutdownAll() {
        for (ActiveTunnel t : tunnels.values()) {
            closeQuietly(t.session);
        }
        tunnels.clear();
    }

    private static class ActiveTunnel {
        final Session session;
        final int localPort;
        final String fingerprint;

        ActiveTunnel(Session session, int localPort, String fingerprint) {
            this.session = session;
            this.localPort = localPort;
            this.fingerprint = fingerprint;
        }

        boolean isAlive() {
            return session != null && session.isConnected();
        }
    }

    public static class EphemeralTunnel implements AutoCloseable {
        private final Session session;
        private final int localPort;

        EphemeralTunnel(Session session, int localPort) {
            this.session = session;
            this.localPort = localPort;
        }

        public int getLocalPort() {
            return localPort;
        }

        @Override
        public void close() {
            try {
                if (session != null && session.isConnected()) {
                    session.disconnect();
                }
            } catch (Exception ignored) {
            }
        }
    }
}
