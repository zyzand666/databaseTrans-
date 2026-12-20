package com.company.migrator;

import com.company.migrator.engine.SmartMetadataMatcher;
import com.company.migrator.engine.SmartMetadataMatcher.BatchMatchOutcome;
import com.company.migrator.engine.SmartMetadataMatcher.CandidateMatch;
import com.company.migrator.engine.SmartMetadataMatcher.MatchItem;
import com.company.migrator.engine.SmartMetadataMatcher.Mode;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Test;

public class SmartMetadataMatcherTest {

    @Test
    void testTableMultiSignalMatchingAndTopCandidates() {
        List<MatchItem> sources = Arrays.asList(
                new MatchItem("OLD_CUSTOMER", "OLD_CUSTOMER", "老客户表", null),
                new MatchItem("OLD_TB_ORDER_INFO", "OLD_TB_ORDER_INFO", "订单明细表(老)", null),
                new MatchItem("CUST_ACCT_HIS", "CUST_ACCT_HIS", "客户账户流水", null),
                new MatchItem("LEGACY_X01", "LEGACY_X01", "票据贴现信息表(老系统)", null),
                new MatchItem("UNRELATED_ZZZ", "UNRELATED_ZZZ", "完全无关临时记录", null)
        );

        List<MatchItem> targets = Arrays.asList(
                new MatchItem("old_customer", "old_customer", "老客户", null),
                new MatchItem("biz_orders", "biz_orders", "业务订单表", null),
                new MatchItem("t_customer_account_history", "t_customer_account_history", "客户账户历史表", null),
                new MatchItem("tb_discount_draft", "tb_discount_draft", "贴现票据主表", null),
                new MatchItem("sys_holiday_cfg", "sys_holiday_cfg", "节假日配置表", null)
        );

        BatchMatchOutcome out = SmartMetadataMatcher.matchAll(
                sources, targets, Mode.TABLE,
                SmartMetadataMatcher.TABLE_AUTO_THRESHOLD,
                SmartMetadataMatcher.TABLE_CANDIDATE_THRESHOLD,
                3);

        // 0: EXACT
        CandidateMatch m0 = out.getBestBySource().get(0);
        Assertions.assertNotNull(m0);
        Assertions.assertEquals("old_customer", m0.getTargetName());
        Assertions.assertEquals("EXACT", m0.getReason());
        Assertions.assertEquals(100, m0.getScore());

        // 1: Multi-layer prefix/suffix + plural normalization (OLD_TB_ORDER_INFO -> biz_orders)
        CandidateMatch m1 = out.getBestBySource().get(1);
        Assertions.assertNotNull(m1);
        Assertions.assertEquals("biz_orders", m1.getTargetName());
        Assertions.assertTrue(m1.getScore() >= 90, "Expected high confidence >= 90, got " + m1.getScore());

        // 2: Abbreviation expansion + comment synergy (CUST_ACCT_HIS -> t_customer_account_history)
        CandidateMatch m2 = out.getBestBySource().get(2);
        Assertions.assertNotNull(m2);
        Assertions.assertEquals("t_customer_account_history", m2.getTargetName());
        Assertions.assertTrue(m2.getScore() >= 85, "Expected high confidence >= 85, got " + m2.getScore());

        // 3: Chinese comment 2-gram fuzzy match (票据贴现信息表 -> 贴现票据主表)
        CandidateMatch m3 = out.getBestBySource().get(3);
        Assertions.assertNotNull(m3);
        Assertions.assertEquals("tb_discount_draft", m3.getTargetName());
        Assertions.assertEquals("COMMENT_FUZZY", m3.getReason());
        Assertions.assertTrue(m3.getScore() >= 60 && m3.getScore() < 90);

        // 4: Unrelated table stays unmatched
        Assertions.assertNull(out.getBestBySource().get(4));

        // Top-K candidates populated for matched rows
        Assertions.assertFalse(out.getTopCandidatesBySource().get(3).isEmpty());
    }

    @Test
    void testGlobalOneToOneExclusivity() {
        List<MatchItem> sources = Arrays.asList(
                new MatchItem("TB_USER", "TB_USER", "用户表", null),
                new MatchItem("OLD_USER_BAK", "OLD_USER_BAK", "用户备份表", null)
        );
        List<MatchItem> targets = Arrays.asList(
                new MatchItem("sys_user", "sys_user", "用户主表", null)
        );

        BatchMatchOutcome out = SmartMetadataMatcher.matchAll(
                sources, targets, Mode.TABLE,
                SmartMetadataMatcher.TABLE_AUTO_THRESHOLD,
                SmartMetadataMatcher.TABLE_CANDIDATE_THRESHOLD,
                3);

        Assertions.assertEquals(1, out.getBestBySource().size(), "Only one source table may claim sys_user in 1:1 matching");
        // Both sources still see sys_user in their Top-K dropdown suggestions
        Assertions.assertEquals("sys_user", out.getTopCandidatesBySource().get(0).get(0).getTargetName());
        Assertions.assertEquals("sys_user", out.getTopCandidatesBySource().get(1).get(0).getTargetName());
    }

    @Test
    void testColumnAbbreviationCommentAndTypeGuard() {
        List<MatchItem> srcCols = Arrays.asList(
                new MatchItem("t0.CUST_NM", "CUST_NM", "客户姓名", "STRING"),
                new MatchItem("t0.MOBILE_NO", "MOBILE_NO", "手机号码", "STRING"),
                new MatchItem("t0.CRT_TM", "CRT_TM", "创建时间", "TIMESTAMP"),
                new MatchItem("t0.ORG_CD", "ORG_CD", "机构编号", "STRING"),
                new MatchItem("t0.TOT_AMT", "TOT_AMT", "总金额", "DECIMAL"),
                new MatchItem("t0.COL_CUSTOM_1", "COL_CUSTOM_1", "客户联系地址详情", "STRING")
        );

        List<MatchItem> tgtCols = Arrays.asList(
                new MatchItem("customer_name", "customer_name", "客户全称", "STRING"),
                new MatchItem("phone", "phone", "联系电话", "STRING"),
                new MatchItem("created_at", "created_at", "创建时间戳", "TIMESTAMP"),
                new MatchItem("created_by", "created_by", "创建人账号", "STRING"),
                new MatchItem("org_code", "org_code", "所属机构编码", "STRING"),
                new MatchItem("total_amount", "total_amount", "合计金额", "DECIMAL"),
                new MatchItem("contact_addr", "contact_addr", "客户联系地址", "STRING")
        );

        BatchMatchOutcome out = SmartMetadataMatcher.matchAll(
                srcCols, tgtCols, Mode.COLUMN,
                SmartMetadataMatcher.COLUMN_AUTO_THRESHOLD,
                SmartMetadataMatcher.COLUMN_AUTO_THRESHOLD,
                1);

        // Verify each source column landed on the right semantic target column
        Assertions.assertEquals("customer_name", out.getBestBySource().get(0).getTargetName());
        Assertions.assertEquals("phone", out.getBestBySource().get(1).getTargetName());
        Assertions.assertEquals("created_at", out.getBestBySource().get(2).getTargetName());
        Assertions.assertEquals("org_code", out.getBestBySource().get(3).getTargetName());
        Assertions.assertEquals("total_amount", out.getBestBySource().get(4).getTargetName());
        Assertions.assertEquals("contact_addr", out.getBestBySource().get(5).getTargetName());

        // Ensure created_by was NOT falsely matched to any source column
        Set<String> matchedTargets = new HashSet<String>();
        for (CandidateMatch cm : out.getBestBySource().values()) {
            matchedTargets.add(cm.getTargetName());
        }
        Assertions.assertFalse(matchedTargets.contains("created_by"));
    }

    @Test
    void testColumnRoleSuffixAndTypeConflictGuard() {
        List<MatchItem> srcCols = Arrays.asList(
                new MatchItem("t0.create_time", "create_time", "创建时间", "TIMESTAMP"),
                new MatchItem("t0.user_id", "user_id", "用户编号", "INTEGER")
        );
        List<MatchItem> tgtCols = Arrays.asList(
                new MatchItem("create_by", "create_by", "创建人", "STRING"),
                new MatchItem("user_name", "user_name", "用户姓名", "STRING")
        );

        BatchMatchOutcome out = SmartMetadataMatcher.matchAll(
                srcCols, tgtCols, Mode.COLUMN,
                SmartMetadataMatcher.COLUMN_AUTO_THRESHOLD,
                SmartMetadataMatcher.COLUMN_AUTO_THRESHOLD,
                1);

        Assertions.assertTrue(out.getBestBySource().isEmpty(),
                "Role-suffix & type-conflicting columns must NOT be falsely auto-matched, got: " + out.getBestBySource());
    }

    @Test
    void testAbbrevCollisionsAntonymsAndCommentBypassGuards() {
        // 1. Compound agent nouns: creator <-> created_by, updater <-> updated_by, never creator <-> updater
        BatchMatchOutcome agentOut = SmartMetadataMatcher.matchAll(
                Arrays.asList(
                        new MatchItem("t0.creator", "creator", "创建人", "STRING"),
                        new MatchItem("t0.modifier", "modifier", "修改人", "STRING")
                ),
                Arrays.asList(
                        new MatchItem("created_by", "created_by", "创建者", "STRING"),
                        new MatchItem("updated_by", "updated_by", "更新者", "STRING")
                ),
                Mode.COLUMN, SmartMetadataMatcher.COLUMN_AUTO_THRESHOLD, SmartMetadataMatcher.COLUMN_AUTO_THRESHOLD, 1);
        Assertions.assertEquals("created_by", agentOut.getBestBySource().get(0).getTargetName());
        Assertions.assertEquals("updated_by", agentOut.getBestBySource().get(1).getTargetName());

        BatchMatchOutcome creatorVsUpdater = SmartMetadataMatcher.matchAll(
                Arrays.asList(new MatchItem("t0.creator", "creator", "创建人", "STRING")),
                Arrays.asList(new MatchItem("updater", "updater", "更新人", "STRING")),
                Mode.COLUMN, SmartMetadataMatcher.COLUMN_AUTO_THRESHOLD, SmartMetadataMatcher.COLUMN_AUTO_THRESHOLD, 1);
        Assertions.assertTrue(creatorVsUpdater.getBestBySource().isEmpty(),
                "creator must NEVER match updater");

        // 2. High-ambiguity abbrev & single-letter prefix collisions must NOT auto-match
        BatchMatchOutcome collisionOut = SmartMetadataMatcher.matchAll(
                Arrays.asList(
                        new MatchItem("t0.ttl", "ttl", "生存时间", "INTEGER"),
                        new MatchItem("t0.sort_desc", "sort_desc", "是否降序", "STRING"),
                        new MatchItem("t0.sign_date", "sign_date", "签约日期", "DATE"),
                        new MatchItem("t0.draft_status", "draft_status", "草稿状态", "STRING"),
                        new MatchItem("t0.secret_key", "secret_key", "密钥", "STRING"),
                        new MatchItem("t0.c_id", "c_id", "合同ID", "INTEGER"),
                        new MatchItem("t0.min_amount", "min_amount", "最小限额金额", "DECIMAL")
                ),
                Arrays.asList(
                        new MatchItem("total", "total", "总数", "INTEGER"),
                        new MatchItem("sort_description", "sort_description", "排序说明", "STRING"),
                        new MatchItem("flag_date", "flag_date", "标记日期", "DATE"),
                        new MatchItem("bill_status", "bill_status", "账单状态", "STRING"),
                        new MatchItem("secret_id", "secret_id", "密级主键", "STRING"),
                        new MatchItem("id", "id", "主键ID", "INTEGER"),
                        new MatchItem("max_amount", "max_amount", "最大限额金额", "DECIMAL")
                ),
                Mode.COLUMN, SmartMetadataMatcher.COLUMN_AUTO_THRESHOLD, SmartMetadataMatcher.COLUMN_AUTO_THRESHOLD, 1);
        Assertions.assertTrue(collisionOut.getBestBySource().isEmpty(),
                "Ambiguous abbrevs / FK prefix / antonyms must NOT auto-match, got: " + collisionOut.getBestBySource());

        // 3. Role suffix conflict must hold even when comments are identical
        BatchMatchOutcome commentBypass = SmartMetadataMatcher.matchAll(
                Arrays.asList(
                        new MatchItem("t0.user_id", "user_id", "用户信息", "STRING"),
                        new MatchItem("t0.create_time", "create_time", "创建信息", "STRING")
                ),
                Arrays.asList(
                        new MatchItem("user_name", "user_name", "用户信息", "STRING"),
                        new MatchItem("create_by", "create_by", "创建信息", "STRING")
                ),
                Mode.COLUMN, SmartMetadataMatcher.COLUMN_AUTO_THRESHOLD, SmartMetadataMatcher.COLUMN_AUTO_THRESHOLD, 1);
        Assertions.assertTrue(commentBypass.getBestBySource().isEmpty(),
                "Identical comment must NOT bypass role-suffix conflict guard, got: " + commentBypass.getBestBySource());
    }

    @Test
    void testTableContextPrefixMatchingAndTopKBoundary() {
        BatchMatchOutcome dictOut = SmartMetadataMatcher.matchAll(
                Arrays.asList(
                        new MatchItem("t0.ID", "ID", "主键ID", "DECIMAL"),
                        new MatchItem("t0.KEY", "KEY", "键值", "STRING"),
                        new MatchItem("t0.VALUE", "VALUE", "数据值", "STRING")
                ),
                Arrays.asList(
                        new MatchItem("ID", "ID", null, "BIGINT"),
                        new MatchItem("DICT_KEY", "DICT_KEY", null, "STRING"),
                        new MatchItem("DICT_VALUE", "DICT_VALUE", null, "STRING")
                ),
                Mode.COLUMN, SmartMetadataMatcher.COLUMN_AUTO_THRESHOLD, SmartMetadataMatcher.COLUMN_AUTO_THRESHOLD, 1,
                "T_DICT", "NEW_SYS_DICT");
        Assertions.assertEquals("ID", dictOut.getBestBySource().get(0).getTargetName());
        Assertions.assertEquals("DICT_KEY", dictOut.getBestBySource().get(1).getTargetName());
        Assertions.assertEquals("DICT_VALUE", dictOut.getBestBySource().get(2).getTargetName());

        // Negative topK must not throw IllegalArgumentException
        BatchMatchOutcome negK = SmartMetadataMatcher.matchAll(
                Arrays.asList(new MatchItem("user", "user", "用户", null)),
                Arrays.asList(new MatchItem("user", "user", "用户", null)),
                Mode.TABLE, 60, 45, -1);
        Assertions.assertEquals(1, negK.getBestBySource().size());
        Assertions.assertTrue(negK.getTopCandidatesBySource().get(0).isEmpty());
    }
}
