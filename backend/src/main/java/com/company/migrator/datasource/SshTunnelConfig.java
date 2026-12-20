package com.company.migrator.datasource;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import lombok.Data;

/**
 * 存储在 mig_datasource.ext_params_json 中的 SSH 隧道配置（支持私钥文件与密码两种认证）。
 */
@Data
@JsonIgnoreProperties(ignoreUnknown = true)
public class SshTunnelConfig {
    private boolean sshEnabled;
    private String sshHost;
    private Integer sshPort = 22;
    private String sshUsername;
    private String sshAuthType = "PRIVATE_KEY"; // PRIVATE_KEY | PASSWORD
    private String sshPrivateKeyPath;
    private String sshPassword;
    private String sshPasswordEnc;
    private String sshPassphrase;
    private String sshPassphraseEnc;
    private String sshRemoteHost = "127.0.0.1";
    private Integer sshRemotePort = 5432;

    public static SshTunnelConfig parse(String extParamsJson, ObjectMapper om) {
        if (extParamsJson == null || extParamsJson.trim().isEmpty()) {
            return null;
        }
        try {
            SshTunnelConfig cfg = om.readValue(extParamsJson, SshTunnelConfig.class);
            return cfg != null && cfg.isSshEnabled() ? cfg : null;
        } catch (Exception ignored) {
            return null;
        }
    }

    /**
     * 将 JDBC URL 中的目标 host:port 改写为本地 SSH 转发端口 127.0.0.1:localPort。
     */
    public static String rewriteJdbcUrl(String jdbcUrl, String remoteHost, int remotePort, int localPort) {
        if (jdbcUrl == null) {
            return null;
        }
        String rHost = (remoteHost != null && !remoteHost.trim().isEmpty()) ? remoteHost.trim() : "127.0.0.1";
        String target = rHost + ":" + remotePort;
        if (jdbcUrl.contains(target)) {
            return jdbcUrl.replace(target, "127.0.0.1:" + localPort);
        }
        // Fallback: replace first //host:port or @host:port
        Pattern p = Pattern.compile("(//|@//|@)([^:/?,]+):(\\d+)");
        Matcher m = p.matcher(jdbcUrl);
        if (m.find()) {
            return jdbcUrl.substring(0, m.start(2)) + "127.0.0.1:" + localPort + jdbcUrl.substring(m.end(3));
        }
        return jdbcUrl;
    }
}
