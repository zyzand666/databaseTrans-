package com.company.migrator.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.company.migrator.common.BizException;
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
        assertEquals(26, view.getBuiltInCount());
        assertEquals(26, view.getTotalCount());
        assertFalse(view.isCustomized());
        assertEquals("苏鑫哲", svc.resolveName("99.6.147.81"));
        assertEquals("张溢政", svc.resolveName("99.6.147.56"));
        assertEquals("翁秀庭", svc.resolveName("::ffff:99.6.147.6"));
        assertNull(svc.resolveName("99.6.147.250"));

        List<String> matched = svc.findIpsByNameKeyword("彭");
        assertEquals(2, matched.size());
        assertTrue(matched.contains("99.6.147.42"));
        assertTrue(matched.contains("99.6.147.59"));

        svc.upsert("99.6.147.200", "测试同事");
        assertEquals("测试同事", svc.resolveName("99.6.147.200"));
        assertTrue(svc.getDirectoryView().isCustomized());
        assertEquals(27, svc.getDirectoryView().getTotalCount());

        // Reload from persisted file
        AuditOperatorDirectoryService reloaded = new AuditOperatorDirectoryService(wdm, new ObjectMapper());
        reloaded.loadDirectory();
        assertEquals("测试同事", reloaded.resolveName("99.6.147.200"));
        assertTrue(reloaded.getDirectoryView().isCustomized());

        // Reset restores built-in defaults
        AuditOperatorDirectoryService.DirectoryView resetView = reloaded.resetToDefaults();
        assertFalse(resetView.isCustomized());
        assertEquals(26, resetView.getTotalCount());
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

    @Test
    void expandsIpv6LoopbackWhenFindingIpsByOperatorName() {
        MigratorProperties props = new MigratorProperties();
        props.setWorkDir(tempDir.toString());
        WorkDirManager wdm = new WorkDirManager(props);
        AuditOperatorDirectoryService svc = new AuditOperatorDirectoryService(wdm, new ObjectMapper());
        svc.loadDirectory();

        svc.upsert("::1", "本机运维");
        assertEquals("本机运维", svc.resolveName("127.0.0.1"));
        assertEquals("本机运维", svc.resolveName("::1"));
        assertEquals("本机运维", svc.resolveName("0:0:0:0:0:0:0:1"));

        List<String> ips = svc.findIpsByNameKeyword("本机");
        assertEquals(3, ips.size());
        assertTrue(ips.contains("127.0.0.1"));
        assertTrue(ips.contains("::1"));
        assertTrue(ips.contains("0:0:0:0:0:0:0:1"));
    }

    @Test
    void skipsBlankCleanedPendingNameInBatchParse() {
        String raw = "---\n"
                + "99.6.147.88\n"
                + "===：；\n"
                + "99.6.147.89\n"
                + "有效同事\n"
                + "99.6.147.90\n";
        AuditOperatorDirectoryService.ParsedBatch parsed = AuditOperatorDirectoryService.parseBatchText(raw);
        assertEquals(1, parsed.entries.size());
        assertEquals("有效同事", parsed.entries.get("99.6.147.90"));
        assertFalse(parsed.entries.containsKey("99.6.147.88"));
        assertFalse(parsed.entries.containsKey("99.6.147.89"));
        assertTrue(parsed.skippedLines.contains("---"));
        assertTrue(parsed.skippedLines.contains("99.6.147.88"));
        assertTrue(parsed.skippedLines.contains("===：；"));
        assertTrue(parsed.skippedLines.contains("99.6.147.89"));
    }

    @Test
    void importFromTextExceedingMaxEntriesIsAtomic() {
        MigratorProperties props = new MigratorProperties();
        props.setWorkDir(tempDir.toString());
        WorkDirManager wdm = new WorkDirManager(props);
        AuditOperatorDirectoryService svc = new AuditOperatorDirectoryService(wdm, new ObjectMapper());
        svc.loadDirectory();

        // Seed 4995 valid entries via REPLACE
        StringBuilder seed = new StringBuilder();
        for (int i = 0; i < 4995; i++) {
            int o2 = (i / 65025) % 255;
            int o3 = (i / 255) % 255;
            int o4 = (i % 255) + 1;
            seed.append("用户").append(i).append("-10.").append(o2).append('.').append(o3).append('.').append(o4).append('\n');
        }
        AuditOperatorDirectoryService.ImportResult seedRes = svc.importFromText(seed.toString(), "REPLACE");
        assertEquals(4995, seedRes.getDirectory().getTotalCount());
        assertEquals("用户0", svc.resolveName("10.0.0.1"));

        // Attempt MERGE with 1 existing update + 10 brand-new IPs (would total 5005 > 5000)
        StringBuilder overflow = new StringBuilder();
        overflow.append("被篡改的姓名-10.0.0.1\n");
        for (int j = 1; j <= 10; j++) {
            overflow.append("超限用户").append(j).append("-172.16.0.").append(j).append('\n');
        }
        assertThrows(BizException.class, () -> svc.importFromText(overflow.toString(), "MERGE"));

        // Verify atomic rollback: count unchanged, existing name untouched, none of the 10 new IPs persisted
        assertEquals(4995, svc.getDirectoryView().getTotalCount());
        assertEquals("用户0", svc.resolveName("10.0.0.1"));
        assertNull(svc.resolveName("172.16.0.1"));
        assertNull(svc.resolveName("172.16.0.5"));
        assertNull(svc.resolveName("172.16.0.10"));
    }
}
