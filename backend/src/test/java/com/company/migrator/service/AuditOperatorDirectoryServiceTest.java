package com.company.migrator.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.company.migrator.config.MigratorProperties;
import com.company.migrator.config.WorkDirManager;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.file.Path;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class AuditOperatorDirectoryServiceTest {

    @TempDir
    Path tempDir;

    @Test
    void loadsBuiltInDefaultsAndSupportsCrudAndReset() {
        MigratorProperties props = new MigratorProperties();
        props.setWorkDir(tempDir.toString());
        WorkDirManager wdm = new WorkDirManager(props);
        AuditOperatorDirectoryService svc = new AuditOperatorDirectoryService(wdm, new ObjectMapper());
        svc.loadDirectory();

        AuditOperatorDirectoryService.DirectoryView view = svc.getDirectoryView();
        assertEquals(25, view.getBuiltInCount());
        assertEquals(25, view.getTotalCount());
        assertFalse(view.isCustomized());
        assertEquals("苏鑫哲", svc.resolveName("99.6.147.81"));
        assertEquals("翁秀庭", svc.resolveName("::ffff:99.6.147.6"));
        assertNull(svc.resolveName("99.6.147.250"));

        List<String> matched = svc.findIpsByNameKeyword("彭");
        assertEquals(2, matched.size());
        assertTrue(matched.contains("99.6.147.42"));
        assertTrue(matched.contains("99.6.147.59"));

        svc.upsert("99.6.147.200", "测试同事");
        assertEquals("测试同事", svc.resolveName("99.6.147.200"));
        assertTrue(svc.getDirectoryView().isCustomized());
        assertEquals(26, svc.getDirectoryView().getTotalCount());

        // Reload from persisted file
        AuditOperatorDirectoryService reloaded = new AuditOperatorDirectoryService(wdm, new ObjectMapper());
        reloaded.loadDirectory();
        assertEquals("测试同事", reloaded.resolveName("99.6.147.200"));
        assertTrue(reloaded.getDirectoryView().isCustomized());

        // Reset restores built-in defaults
        AuditOperatorDirectoryService.DirectoryView resetView = reloaded.resetToDefaults();
        assertFalse(resetView.isCustomized());
        assertEquals(25, resetView.getTotalCount());
        assertNull(reloaded.resolveName("99.6.147.200"));
    }

    @Test
    void parsesFlexibleBatchTextFormats() {
        String raw = "苏鑫哲-99.6.147.81\n"
                + "马潇畅：99.6.147.57\n"
                + "99.6.147.12 陈江宇\n"
                + "马敬川\n"
                + "99.6.147.44\n"
                + "\n"
                + "翁秀庭\n"
                + "99.6.147.6  \n";
        AuditOperatorDirectoryService.ParsedBatch parsed = AuditOperatorDirectoryService.parseBatchText(raw);
        assertEquals(5, parsed.entries.size());
        assertEquals("苏鑫哲", parsed.entries.get("99.6.147.81"));
        assertEquals("马潇畅", parsed.entries.get("99.6.147.57"));
        assertEquals("陈江宇", parsed.entries.get("99.6.147.12"));
        assertEquals("马敬川", parsed.entries.get("99.6.147.44"));
        assertEquals("翁秀庭", parsed.entries.get("99.6.147.6"));
        assertTrue(parsed.skippedLines.isEmpty());
    }
}
