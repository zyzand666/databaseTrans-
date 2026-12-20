package com.company.migrator.datasource;

import com.company.migrator.common.AesGcmCryptoUtil;
import com.jcraft.jsch.JSch;
import com.jcraft.jsch.Session;
import java.io.File;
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

    private final AesGcmCryptoUtil cryptoUtil;
    private final Map<Long, ActiveTunnel> tunnels = new ConcurrentHashMap<Long, ActiveTunnel>();

    public SshTunnelManager(AesGcmCryptoUtil cryptoUtil) {
        this.cryptoUtil = cryptoUtil;
    }

    public synchronized int ensureTunnel(Long dsId, SshTunnelConfig cfg) throws Exception {
        String fp = fingerprint(cfg);
        ActiveTunnel existing = tunnels.get(dsId);
        if (existing != null && existing.isAlive() && existing.fingerprint.equals(fp)) {
            return existing.localPort;
        }
        if (existing != null) {
            closeQuietly(existing.session);
            tunnels.remove(dsId);
        }
        Session session = openSession(cfg);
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

    public EphemeralTunnel openEphemeral(SshTunnelConfig cfg) throws Exception {
        Session session = openSession(cfg);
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

    private Session openSession(SshTunnelConfig cfg) throws Exception {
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
            File keyFile = new File(cfg.getSshPrivateKeyPath().trim());
            if (!keyFile.exists() || !keyFile.isFile()) {
                throw new IllegalArgumentException("SSH 私钥文件不存在: " + keyFile.getAbsolutePath());
            }
            if (plainPassphrase != null && !plainPassphrase.isEmpty()) {
                jsch.addIdentity(keyFile.getAbsolutePath(), plainPassphrase);
            } else {
                jsch.addIdentity(keyFile.getAbsolutePath());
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
        session.connect(10_000);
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
        return c.getSshHost() + "|" + c.getSshPort() + "|" + c.getSshUsername() + "|"
                + c.getSshAuthType() + "|" + c.getSshPrivateKeyPath() + "|"
                + c.getSshRemoteHost() + "|" + c.getSshRemotePort();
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
