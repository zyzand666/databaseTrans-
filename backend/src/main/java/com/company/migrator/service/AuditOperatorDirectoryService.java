package com.company.migrator.service;

import com.company.migrator.common.BizException;
import com.company.migrator.common.ErrorCode;
import com.company.migrator.config.WorkDirManager;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import javax.annotation.PostConstruct;
import lombok.AllArgsConstructor;
import lombok.Data;
import lombok.NoArgsConstructor;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.core.io.ClassPathResource;
import org.springframework.stereotype.Service;
import org.springframework.util.StringUtils;

/**
 * 审计日志客户端 IP -> 操作人姓名映射目录。
 * <ul>
 *   <li>JAR 内置默认名单：classpath:audit-ip-directory-defaults.json（开箱即用）；</li>
 *   <li>运行时增量维护持久化：&lt;workDir&gt;/audit-ip-directory.json（升级 JAR 不丢失，支持一键恢复内置默认）。</li>
 * </ul>
 */
@Service
public class AuditOperatorDirectoryService {
    private static final Logger log = LoggerFactory.getLogger(AuditOperatorDirectoryService.class);
    private static final String DEFAULTS_CLASSPATH = "audit-ip-directory-defaults.json";
    private static final String DIRECTORY_FILE = "audit-ip-directory.json";

    private static final int MAX_IP_LEN = 64;
    private static final int MAX_NAME_LEN = 40;
    private static final int MAX_ENTRIES = 5000;

    private static final Pattern IPV4_STRICT = Pattern.compile(
            "^(?:25[0-5]|2[0-4]\\d|1\\d\\d|[1-9]?\\d)(?:\\.(?:25[0-5]|2[0-4]\\d|1\\d\\d|[1-9]?\\d)){3}$");
    private static final Pattern IPV4_EMBEDDED = Pattern.compile(
            "(?<![0-9.])((?:25[0-5]|2[0-4]\\d|1\\d\\d|[1-9]?\\d)(?:\\.(?:25[0-5]|2[0-4]\\d|1\\d\\d|[1-9]?\\d)){3})(?![0-9.])");
    private static final Pattern IPV6_STRICT = Pattern.compile("^[0-9a-fA-F:]{2,64}$");

    private final WorkDirManager workDirManager;
    private final ObjectMapper objectMapper;

    private final Object lock = new Object();
    private final Map<String, String> builtInMap = new LinkedHashMap<String, String>();
    private final Map<String, String> activeMap = new LinkedHashMap<String, String>();
    private boolean customized = false;

    public AuditOperatorDirectoryService(WorkDirManager workDirManager, ObjectMapper objectMapper) {
        this.workDirManager = workDirManager;
        this.objectMapper = objectMapper;
    }

    @PostConstruct
    public void loadDirectory() {
        synchronized (lock) {
            builtInMap.clear();
            loadBuiltInDefaults(builtInMap);

            activeMap.clear();
            Path file = getConfigFile();
            if (Files.exists(file)) {
                try {
                    String json = new String(Files.readAllBytes(file), StandardCharsets.UTF_8);
                    List<OperatorEntry> saved = objectMapper.readValue(
                            json, new TypeReference<List<OperatorEntry>>() {});
                    if (saved != null) {
                        for (OperatorEntry item : saved) {
                            putIfValid(activeMap, item);
                        }
                        customized = true;
                        log.info("Loaded {} audit IP operator mappings from {} (builtIn={})",
                                Integer.valueOf(activeMap.size()),
                                file.toAbsolutePath(),
                                Integer.valueOf(builtInMap.size()));
                        return;
                    }
                } catch (Exception ex) {
                    log.warn("Failed to load {} (falling back to JAR built-in defaults): {}",
                            file.toAbsolutePath(), ex.getMessage());
                }
            }

            activeMap.putAll(builtInMap);
            customized = false;
            log.info("Initialized audit IP operator directory with {} JAR built-in mappings",
                    Integer.valueOf(activeMap.size()));
        }
    }

    public String resolveName(String clientIp) {
        String normalized = normalizeIp(clientIp);
        if (normalized == null) {
            return null;
        }
        synchronized (lock) {
            String name = activeMap.get(normalized);
            return StringUtils.hasText(name) ? name : null;
        }
    }

    public List<String> findIpsByNameKeyword(String keyword) {
        if (!StringUtils.hasText(keyword)) {
            return Collections.emptyList();
        }
        String needle = keyword.trim().toLowerCase(Locale.ROOT);
        Set<String> matched = new LinkedHashSet<String>();
        synchronized (lock) {
            for (Map.Entry<String, String> entry : activeMap.entrySet()) {
                String name = entry.getValue();
                if (name != null && name.toLowerCase(Locale.ROOT).contains(needle)) {
                    String ip = entry.getKey();
                    matched.add(ip);
                    if ("127.0.0.1".equals(ip)) {
                        matched.add("::1");
                        matched.add("0:0:0:0:0:0:0:1");
                    }
                }
            }
        }
        return new ArrayList<String>(matched);
    }

    public DirectoryView getDirectoryView() {
        synchronized (lock) {
            return buildViewLocked();
        }
    }

    public DirectoryView upsert(String rawIp, String rawName) {
        String ip = validateIp(rawIp);
        String name = validateName(rawName);
        synchronized (lock) {
            if (!activeMap.containsKey(ip) && activeMap.size() >= MAX_ENTRIES) {
                throw new BizException(ErrorCode.INVALID_PARAM, "人员 IP 映射条目不能超过 " + MAX_ENTRIES + " 条");
            }
            activeMap.put(ip, name);
            customized = true;
            persistLocked();
            return buildViewLocked();
        }
    }

    public DirectoryView deleteByIp(String rawIp) {
        String ip = normalizeIp(rawIp);
        if (ip == null) {
            throw new BizException(ErrorCode.INVALID_PARAM, "终端 IP 不能为空");
        }
        synchronized (lock) {
            if (!activeMap.containsKey(ip)) {
                throw new BizException(ErrorCode.NOT_FOUND, "未找到该 IP 对应的映射记录: " + ip);
            }
            activeMap.remove(ip);
            customized = true;
            persistLocked();
            return buildViewLocked();
        }
    }

    public ImportResult importFromText(String rawText, String mode) {
        if (!StringUtils.hasText(rawText)) {
            throw new BizException(ErrorCode.INVALID_PARAM, "导入内容不能为空");
        }
        boolean replaceAll = "REPLACE".equalsIgnoreCase(mode != null ? mode.trim() : "");
        ParsedBatch parsed = parseBatchText(rawText);
        if (parsed.entries.isEmpty()) {
            throw new BizException(ErrorCode.INVALID_PARAM,
                    "未识别到有效的人员与 IP 映射，支持格式如：姓名-99.6.147.81、姓名：99.6.147.81 或姓名与 IP 分行排列");
        }

        int added = 0;
        int updated = 0;
        synchronized (lock) {
            Map<String, String> staged = replaceAll
                    ? new LinkedHashMap<String, String>()
                    : new LinkedHashMap<String, String>(activeMap);
            if (replaceAll) {
                if (parsed.entries.size() > MAX_ENTRIES) {
                    throw new BizException(ErrorCode.INVALID_PARAM, "人员 IP 映射条目不能超过 " + MAX_ENTRIES + " 条");
                }
                for (Map.Entry<String, String> e : parsed.entries.entrySet()) {
                    staged.put(e.getKey(), e.getValue());
                    added++;
                }
            } else {
                for (Map.Entry<String, String> e : parsed.entries.entrySet()) {
                    String ip = e.getKey();
                    String name = e.getValue();
                    if (staged.containsKey(ip)) {
                        if (!name.equals(staged.get(ip))) {
                            staged.put(ip, name);
                            updated++;
                        }
                    } else {
                        if (staged.size() >= MAX_ENTRIES) {
                            throw new BizException(ErrorCode.INVALID_PARAM,
                                    "人员 IP 映射条目不能超过 " + MAX_ENTRIES + " 条");
                        }
                        staged.put(ip, name);
                        added++;
                    }
                }
            }
            persistEntriesLocked(staged);
            activeMap.clear();
            activeMap.putAll(staged);
            customized = true;

            ImportResult res = new ImportResult();
            res.setParsedCount(parsed.entries.size());
            res.setAddedCount(added);
            res.setUpdatedCount(updated);
            res.setSkippedLines(parsed.skippedLines);
            res.setDirectory(buildViewLocked());
            return res;
        }
    }

    public DirectoryView resetToDefaults() {
        synchronized (lock) {
            Path file = getConfigFile();
            try {
                Files.deleteIfExists(file);
            } catch (Exception ex) {
                log.warn("Failed to delete {}: {}", file.toAbsolutePath(), ex.getMessage());
            }
            activeMap.clear();
            activeMap.putAll(builtInMap);
            customized = false;
            return buildViewLocked();
        }
    }

    /**
     * 解析多行文本中的 姓名 <-> IP 映射。
     * 支持：
     * <ul>
     *   <li>单行：苏鑫哲-99.6.147.81、马潇畅：99.6.147.57、99.6.147.81 苏鑫哲、姓名,IP、姓名\tIP</li>
     *   <li>双行配对：上一行姓名、下一行 IP（自动跳过空行）</li>
     * </ul>
     */
    static ParsedBatch parseBatchText(String rawText) {
        ParsedBatch result = new ParsedBatch();
        String[] lines = rawText.replace("\r\n", "\n").replace('\r', '\n').split("\n");
        String pendingName = null;

        for (String rawLine : lines) {
            String line = rawLine == null ? "" : rawLine.trim();
            if (line.isEmpty()) {
                continue;
            }
            String wholeIp = tryExtractWholeIp(line);
            if (wholeIp != null) {
                if (pendingName != null) {
                    String cleanedName = cleanName(pendingName);
                    if (StringUtils.hasText(cleanedName)) {
                        result.entries.put(wholeIp, cleanedName);
                    } else {
                        result.skippedLines.add(pendingName);
                        result.skippedLines.add(line);
                    }
                    pendingName = null;
                } else {
                    result.skippedLines.add(line);
                }
                continue;
            }

            Matcher m = IPV4_EMBEDDED.matcher(line);
            if (m.find()) {
                if (pendingName != null) {
                    result.skippedLines.add(pendingName);
                    pendingName = null;
                }
                String ip = normalizeIp(m.group(1));
                String before = line.substring(0, m.start());
                String after = line.substring(m.end());
                String nameCandidate = cleanName(StringUtils.hasText(stripSeparators(before)) ? before : after);
                if (ip != null && StringUtils.hasText(nameCandidate)) {
                    result.entries.put(ip, nameCandidate);
                } else {
                    result.skippedLines.add(line);
                }
                continue;
            }

            // 当前行不含 IP，暂存为下一行 IP 的姓名
            if (pendingName != null) {
                result.skippedLines.add(pendingName);
            }
            pendingName = line;
        }

        if (pendingName != null) {
            result.skippedLines.add(pendingName);
        }
        return result;
    }

    private void loadBuiltInDefaults(Map<String, String> target) {
        ClassPathResource res = new ClassPathResource(DEFAULTS_CLASSPATH);
        if (!res.exists()) {
            log.warn("Classpath resource {} not found; built-in audit IP directory is empty", DEFAULTS_CLASSPATH);
            return;
        }
        try (InputStream in = res.getInputStream()) {
            List<OperatorEntry> entries = objectMapper.readValue(
                    in, new TypeReference<List<OperatorEntry>>() {});
            if (entries != null) {
                for (OperatorEntry item : entries) {
                    putIfValid(target, item);
                }
            }
        } catch (Exception ex) {
            log.warn("Failed to load built-in {}: {}", DEFAULTS_CLASSPATH, ex.getMessage());
        }
    }

    private void putIfValid(Map<String, String> target, OperatorEntry item) {
        if (item == null) {
            return;
        }
        String ip = normalizeIp(item.getIp());
        String name = cleanName(item.getName());
        if (ip != null && StringUtils.hasText(name)) {
            target.put(ip, name);
        }
    }

    private DirectoryView buildViewLocked() {
        List<OperatorEntryView> list = new ArrayList<OperatorEntryView>(activeMap.size());
        for (Map.Entry<String, String> entry : activeMap.entrySet()) {
            String ip = entry.getKey();
            String name = entry.getValue();
            boolean isBuiltIn = name.equals(builtInMap.get(ip));
            list.add(new OperatorEntryView(ip, name, isBuiltIn));
        }
        DirectoryView view = new DirectoryView();
        view.setEntries(list);
        view.setTotalCount(list.size());
        view.setBuiltInCount(builtInMap.size());
        view.setCustomized(customized);
        return view;
    }

    private Path getConfigFile() {
        return workDirManager.getWorkDir().resolve(DIRECTORY_FILE);
    }

    private void persistLocked() {
        persistEntriesLocked(activeMap);
    }

    private void persistEntriesLocked(Map<String, String> entries) {
        List<OperatorEntry> list = new ArrayList<OperatorEntry>(entries.size());
        for (Map.Entry<String, String> entry : entries.entrySet()) {
            list.add(new OperatorEntry(entry.getKey(), entry.getValue()));
        }
        try {
            Path target = getConfigFile();
            Files.createDirectories(target.getParent());
            Path tmp = target.resolveSibling(DIRECTORY_FILE + ".tmp");
            String json = objectMapper.writerWithDefaultPrettyPrinter().writeValueAsString(list);
            Files.write(tmp, json.getBytes(StandardCharsets.UTF_8));
            try {
                Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
            } catch (Exception atomicEx) {
                Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING);
            }
        } catch (Exception ex) {
            throw new BizException(ErrorCode.INTERNAL_ERR, "保存人员 IP 映射配置失败: " + ex.getMessage());
        }
    }

    private static String validateIp(String rawIp) {
        String ip = normalizeIp(rawIp);
        if (ip == null) {
            throw new BizException(ErrorCode.INVALID_PARAM, "终端 IP 不能为空");
        }
        if (ip.length() > MAX_IP_LEN) {
            throw new BizException(ErrorCode.INVALID_PARAM, "终端 IP 长度不能超过 " + MAX_IP_LEN + " 个字符");
        }
        if (!IPV4_STRICT.matcher(ip).matches() && !(ip.contains(":") && IPV6_STRICT.matcher(ip).matches())) {
            throw new BizException(ErrorCode.INVALID_PARAM, "终端 IP 格式不正确: " + rawIp);
        }
        return ip;
    }

    private static String validateName(String rawName) {
        String name = cleanName(rawName);
        if (!StringUtils.hasText(name)) {
            throw new BizException(ErrorCode.INVALID_PARAM, "姓名不能为空");
        }
        if (name.length() > MAX_NAME_LEN) {
            throw new BizException(ErrorCode.INVALID_PARAM, "姓名长度不能超过 " + MAX_NAME_LEN + " 个字符");
        }
        return name;
    }

    private static String tryExtractWholeIp(String line) {
        String cleaned = stripSeparators(line);
        if (!StringUtils.hasText(cleaned)) {
            return null;
        }
        String normalized = normalizeIp(cleaned);
        if (normalized == null) {
            return null;
        }
        if (IPV4_STRICT.matcher(normalized).matches()) {
            return normalized;
        }
        if (normalized.contains(":") && IPV6_STRICT.matcher(normalized).matches()) {
            return normalized;
        }
        return null;
    }

    private static String normalizeIp(String rawIp) {
        if (rawIp == null) {
            return null;
        }
        String ip = rawIp.trim();
        if (ip.isEmpty()) {
            return null;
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

    private static String stripSeparators(String s) {
        if (s == null) {
            return "";
        }
        return s.replaceAll("^[\\s\\-—–:：=＝,，;；|｜/\\\\\\t]+|[\\s\\-—–:：=＝,，;；|｜/\\\\\\t]+$", "").trim();
    }

    private static String cleanName(String raw) {
        String cleaned = stripSeparators(raw);
        if (cleaned.length() > MAX_NAME_LEN) {
            return cleaned.substring(0, MAX_NAME_LEN);
        }
        return cleaned;
    }

    static class ParsedBatch {
        final Map<String, String> entries = new LinkedHashMap<String, String>();
        final List<String> skippedLines = new ArrayList<String>();
    }

    @Data
    @NoArgsConstructor
    @AllArgsConstructor
    public static class OperatorEntry {
        private String ip;
        private String name;
    }

    @Data
    @NoArgsConstructor
    @AllArgsConstructor
    public static class OperatorEntryView {
        private String ip;
        private String name;
        private boolean builtIn;
    }

    @Data
    public static class DirectoryView {
        private List<OperatorEntryView> entries;
        private int totalCount;
        private int builtInCount;
        private boolean customized;
    }

    @Data
    public static class ImportResult {
        private int parsedCount;
        private int addedCount;
        private int updatedCount;
        private List<String> skippedLines;
        private DirectoryView directory;
    }

    @Data
    public static class UpsertRequest {
        private String ip;
        private String name;
    }

    @Data
    public static class ImportTextRequest {
        private String text;
        private String mode;
    }
}
