package com.company.migrator.service;

import com.company.migrator.common.BizException;
import com.company.migrator.common.ErrorCode;
import com.company.migrator.config.WorkDirManager;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.Arrays;
import java.util.HashSet;
import java.util.Locale;
import java.util.Set;
import javax.annotation.PostConstruct;
import lombok.Data;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

/**
 * Runtime-configurable instance branding (top-left project display name, subtitle, logo mark & accent tone).
 * Persists overrides to <workDir>/system-branding.json so multiple DB Migrator deployments can be easily distinguished.
 */
@Service
public class SystemBrandingService {
    private static final Logger log = LoggerFactory.getLogger(SystemBrandingService.class);
    private static final String BRANDING_FILE = "system-branding.json";

    public static final String DEFAULT_PROJECT_NAME = "DB Migrator";
    public static final String DEFAULT_SUBTITLE = "异构数据库可视化迁移平台";
    public static final String DEFAULT_LOGO_MARK = "DM";
    public static final String DEFAULT_BADGE_TONE = "indigo";

    private static final int MAX_PROJECT_NAME_LEN = 40;
    private static final int MAX_SUBTITLE_LEN = 60;
    private static final int MAX_LOGO_MARK_LEN = 3;
    private static final Set<String> ALLOWED_TONES = new HashSet<String>(
            Arrays.asList("indigo", "zinc", "blue", "green", "amber", "red", "purple"));

    private final WorkDirManager workDirManager;
    private final ObjectMapper objectMapper;
    private final String startupProjectName;
    private final String startupSubtitle;
    private final String startupLogoMark;
    private final String startupBadgeTone;

    private final Object lock = new Object();
    private SystemBrandingConfig current;

    public SystemBrandingService(
            WorkDirManager workDirManager,
            ObjectMapper objectMapper,
            @Value("${migrator.branding.project-name:}") String startupProjectName,
            @Value("${migrator.branding.subtitle:}") String startupSubtitle,
            @Value("${migrator.branding.logo-mark:}") String startupLogoMark,
            @Value("${migrator.branding.badge-tone:indigo}") String startupBadgeTone) {
        this.workDirManager = workDirManager;
        this.objectMapper = objectMapper;
        this.startupProjectName = cleanText(startupProjectName, MAX_PROJECT_NAME_LEN);
        this.startupSubtitle = cleanText(startupSubtitle, MAX_SUBTITLE_LEN);
        this.startupLogoMark = cleanText(startupLogoMark, MAX_LOGO_MARK_LEN);
        this.startupBadgeTone = normalizeTone(startupBadgeTone);
        this.current = buildFromStartupDefaults();
    }

    @PostConstruct
    public void loadPersistedBranding() {
        synchronized (lock) {
            Path file = getConfigFile();
            if (!Files.exists(file)) {
                this.current = buildFromStartupDefaults();
                return;
            }
            try {
                String json = new String(Files.readAllBytes(file), StandardCharsets.UTF_8);
                PersistedBranding saved = objectMapper.readValue(json, PersistedBranding.class);
                if (saved != null) {
                    String projectName = cleanText(saved.getProjectName(), MAX_PROJECT_NAME_LEN);
                    String subtitle = cleanText(saved.getSubtitle(), MAX_SUBTITLE_LEN);
                    String logoMark = cleanText(saved.getLogoMark(), MAX_LOGO_MARK_LEN);
                    String badgeTone = normalizeTone(saved.getBadgeTone());
                    boolean isCustomized = isCustomizedBranding(projectName, subtitle, logoMark, badgeTone);
                    this.current = toView(projectName, subtitle, logoMark, badgeTone, isCustomized);
                    log.info("Loaded system branding from {}: projectName='{}', logoMark='{}', tone='{}', customized={}",
                            file.toAbsolutePath(),
                            this.current.getDisplayProjectName(),
                            this.current.getDisplayLogoMark(),
                            this.current.getBadgeTone(),
                            Boolean.valueOf(isCustomized));
                } else {
                    this.current = buildFromStartupDefaults();
                }
            } catch (Exception ex) {
                log.warn("Failed to load system-branding.json (falling back to defaults): {}", ex.getMessage());
                this.current = buildFromStartupDefaults();
            }
        }
    }

    public SystemBrandingConfig getBranding() {
        synchronized (lock) {
            return copyOf(this.current);
        }
    }

    public SystemBrandingConfig updateBranding(SystemBrandingUpdateRequest req) {
        if (req == null) {
            throw new BizException(ErrorCode.INVALID_PARAM, "品牌显示配置不能为空");
        }
        String projectName = trimOrEmpty(req.getProjectName());
        String subtitle = trimOrEmpty(req.getSubtitle());
        String logoMark = trimOrEmpty(req.getLogoMark());
        String badgeTone = trimOrEmpty(req.getBadgeTone());

        if (projectName.length() > MAX_PROJECT_NAME_LEN) {
            throw new BizException(ErrorCode.INVALID_PARAM,
                    "项目显示名称长度不能超过 " + MAX_PROJECT_NAME_LEN + " 个字符");
        }
        if (subtitle.length() > MAX_SUBTITLE_LEN) {
            throw new BizException(ErrorCode.INVALID_PARAM,
                    "副标题说明长度不能超过 " + MAX_SUBTITLE_LEN + " 个字符");
        }
        if (logoMark.length() > MAX_LOGO_MARK_LEN) {
            throw new BizException(ErrorCode.INVALID_PARAM,
                    "徽标简称长度不能超过 " + MAX_LOGO_MARK_LEN + " 个字符");
        }
        String normalizedTone = badgeTone.isEmpty() ? DEFAULT_BADGE_TONE : badgeTone.toLowerCase(Locale.ROOT);
        if (!ALLOWED_TONES.contains(normalizedTone)) {
            throw new BizException(ErrorCode.INVALID_PARAM, "不支持的徽标强调色: " + badgeTone);
        }

        synchronized (lock) {
            boolean isCustomized = isCustomizedBranding(projectName, subtitle, logoMark, normalizedTone);
            if (!isCustomized) {
                Path file = getConfigFile();
                try {
                    Files.deleteIfExists(file);
                } catch (Exception ex) {
                    log.warn("Failed to delete {}: {}", file, ex.getMessage());
                }
                this.current = buildFromStartupDefaults();
                return copyOf(this.current);
            }

            PersistedBranding persisted = new PersistedBranding();
            persisted.setProjectName(projectName);
            persisted.setSubtitle(subtitle);
            persisted.setLogoMark(logoMark);
            persisted.setBadgeTone(normalizedTone);
            persistToFile(persisted);

            this.current = toView(projectName, subtitle, logoMark, normalizedTone, true);
            return copyOf(this.current);
        }
    }

    public SystemBrandingConfig resetBranding() {
        synchronized (lock) {
            Path file = getConfigFile();
            try {
                Files.deleteIfExists(file);
            } catch (Exception ex) {
                log.warn("Failed to delete {}: {}", file, ex.getMessage());
            }
            this.current = buildFromStartupDefaults();
            return copyOf(this.current);
        }
    }

    private SystemBrandingConfig buildFromStartupDefaults() {
        boolean customized = isCustomizedBranding(
                startupProjectName, startupSubtitle, startupLogoMark, startupBadgeTone);
        return toView(startupProjectName, startupSubtitle, startupLogoMark, startupBadgeTone, customized);
    }

    private static boolean isCustomizedBranding(String projectName, String subtitle, String logoMark,
                                                String badgeTone) {
        return !projectName.isEmpty()
                || !subtitle.isEmpty()
                || !logoMark.isEmpty()
                || !DEFAULT_BADGE_TONE.equals(badgeTone);
    }

    private SystemBrandingConfig toView(String projectName, String subtitle, String logoMark,
                                        String badgeTone, boolean customized) {
        SystemBrandingConfig cfg = new SystemBrandingConfig();
        cfg.setProjectName(projectName);
        cfg.setSubtitle(subtitle);
        cfg.setLogoMark(logoMark);
        cfg.setBadgeTone(badgeTone);
        cfg.setDisplayProjectName(projectName.isEmpty() ? DEFAULT_PROJECT_NAME : projectName);
        cfg.setDisplaySubtitle(subtitle.isEmpty() ? DEFAULT_SUBTITLE : subtitle);
        cfg.setDisplayLogoMark(logoMark.isEmpty() ? DEFAULT_LOGO_MARK : logoMark);
        cfg.setCustomized(customized);
        return cfg;
    }

    private SystemBrandingConfig copyOf(SystemBrandingConfig src) {
        SystemBrandingConfig copy = new SystemBrandingConfig();
        copy.setProjectName(src.getProjectName());
        copy.setSubtitle(src.getSubtitle());
        copy.setLogoMark(src.getLogoMark());
        copy.setBadgeTone(src.getBadgeTone());
        copy.setDisplayProjectName(src.getDisplayProjectName());
        copy.setDisplaySubtitle(src.getDisplaySubtitle());
        copy.setDisplayLogoMark(src.getDisplayLogoMark());
        copy.setCustomized(src.isCustomized());
        return copy;
    }

    private Path getConfigFile() {
        return workDirManager.getWorkDir().resolve(BRANDING_FILE);
    }

    private void persistToFile(PersistedBranding data) {
        try {
            Path target = getConfigFile();
            Files.createDirectories(target.getParent());
            Path tmp = target.resolveSibling(BRANDING_FILE + ".tmp");
            String json = objectMapper.writerWithDefaultPrettyPrinter().writeValueAsString(data);
            Files.write(tmp, json.getBytes(StandardCharsets.UTF_8));
            Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        } catch (Exception ex) {
            try {
                Path target = getConfigFile();
                Path tmp = target.resolveSibling(BRANDING_FILE + ".tmp");
                String json = objectMapper.writerWithDefaultPrettyPrinter().writeValueAsString(data);
                Files.write(tmp, json.getBytes(StandardCharsets.UTF_8));
                Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING);
            } catch (Exception fallbackEx) {
                throw new BizException(ErrorCode.INTERNAL_ERR,
                        "保存项目显示名称配置失败: " + fallbackEx.getMessage());
            }
        }
    }

    private static String trimOrEmpty(String s) {
        return s == null ? "" : s.trim();
    }

    private static String cleanText(String s, int maxLen) {
        String trimmed = trimOrEmpty(s);
        if (trimmed.length() > maxLen) {
            return trimmed.substring(0, maxLen);
        }
        return trimmed;
    }

    private static String normalizeTone(String tone) {
        String t = trimOrEmpty(tone).toLowerCase(Locale.ROOT);
        return ALLOWED_TONES.contains(t) ? t : DEFAULT_BADGE_TONE;
    }

    @Data
    public static class PersistedBranding {
        private String projectName;
        private String subtitle;
        private String logoMark;
        private String badgeTone;
    }

    @Data
    public static class SystemBrandingUpdateRequest {
        private String projectName;
        private String subtitle;
        private String logoMark;
        private String badgeTone;
    }

    @Data
    public static class SystemBrandingConfig {
        private String projectName;
        private String subtitle;
        private String logoMark;
        private String badgeTone;
        private String displayProjectName;
        private String displaySubtitle;
        private String displayLogoMark;
        private boolean customized;
    }
}
