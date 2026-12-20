package com.company.migrator.common;

import javax.servlet.http.HttpServletRequest;
import org.springframework.web.context.request.RequestAttributes;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;

/**
 * 直接读取内网客户端真实 RemoteAddr（无 Nginx 反向代理场景，不信任可伪造的 X-Forwarded-For 头）.
 */
public final class ClientIpUtil {
    private ClientIpUtil() {
    }

    public static String getCurrentClientIp() {
        RequestAttributes attrs = RequestContextHolder.getRequestAttributes();
        if (attrs instanceof ServletRequestAttributes) {
            return resolve(((ServletRequestAttributes) attrs).getRequest());
        }
        return "SYSTEM";
    }

    public static String resolve(HttpServletRequest request) {
        if (request == null) {
            return "UNKNOWN";
        }
        String ip = request.getRemoteAddr();
        if (ip == null || ip.trim().isEmpty()) {
            return "UNKNOWN";
        }
        ip = ip.trim();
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
}
