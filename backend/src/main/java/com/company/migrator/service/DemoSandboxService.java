package com.company.migrator.service;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.company.migrator.config.WorkDirManager;
import com.company.migrator.dto.dsl.MappingJobDsl;
import com.company.migrator.entity.MigDatasource;
import com.company.migrator.entity.MigDictItem;
import com.company.migrator.entity.MigMappingJob;
import com.company.migrator.entity.MigProject;
import com.company.migrator.mapper.MigDatasourceMapper;
import com.company.migrator.mapper.MigProjectMapper;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import lombok.Data;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

/**
 * One-click local H2 Demo Sandbox initializer so users can experience full M:N JOIN/Split/Explode,
 * cross-job ID mapping, Dry-Run, Dirty Record isolation & fix, and Verification without external DBs.
 */
@Service
public class DemoSandboxService {
    private static final Logger log = LoggerFactory.getLogger(DemoSandboxService.class);
    private static final String DEMO_PROJECT_CODE = "DEMO_LEGACY_TO_MODERN";

    private final WorkDirManager workDirManager;
    private final DatasourceService datasourceService;
    private final DictService dictService;
    private final ProjectService projectService;
    private final MappingJobService mappingJobService;
    private final MigDatasourceMapper datasourceMapper;
    private final MigProjectMapper projectMapper;
    private final ObjectMapper objectMapper;

    public DemoSandboxService(WorkDirManager workDirManager,
                              DatasourceService datasourceService,
                              DictService dictService,
                              ProjectService projectService,
                              MappingJobService mappingJobService,
                              MigDatasourceMapper datasourceMapper,
                              MigProjectMapper projectMapper,
                              ObjectMapper objectMapper) {
        this.workDirManager = workDirManager;
        this.datasourceService = datasourceService;
        this.dictService = dictService;
        this.projectService = projectService;
        this.mappingJobService = mappingJobService;
        this.datasourceMapper = datasourceMapper;
        this.projectMapper = projectMapper;
        this.objectMapper = objectMapper;
    }

    public DemoInitResult initDemoSandbox() {
        try {
            Path sandboxDir = workDirManager.getWorkDir().resolve("demo_sandbox").toAbsolutePath();
            String srcUrl = "jdbc:h2:file:" + sandboxDir.resolve("legacy_oracle_sim").toString().replace("\\", "/")
                    + ";MODE=Oracle;DATABASE_TO_UPPER=TRUE;AUTO_SERVER=FALSE";
            String tgtUrl = "jdbc:h2:file:" + sandboxDir.resolve("modern_opengauss_sim").toString().replace("\\", "/")
                    + ";MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE;AUTO_SERVER=FALSE";

            seedLegacySourceDb(srcUrl);
            seedModernTargetDb(tgtUrl);

            MigDatasource srcDs = upsertDatasource("演示-老系统源库(H2模拟Oracle)", "SOURCE", srcUrl, "LEGACY");
            MigDatasource tgtDs = upsertDatasource("演示-新系统目标库(H2模拟openGauss)", "TARGET", tgtUrl, "modern");

            ensureDemoDicts();

            MigProject existing = projectMapper.selectOne(
                    new LambdaQueryWrapper<MigProject>().eq(MigProject::getProjectCode, DEMO_PROJECT_CODE));
            MigProject project;
            if (existing == null) {
                MigProject req = new MigProject();
                req.setProjectCode(DEMO_PROJECT_CODE);
                req.setName("演示项目：老客户与订单 M:N 重构迁移");
                req.setSourceDsId(srcDs.getId());
                req.setSourceSchema("LEGACY");
                req.setTargetDsId(tgtDs.getId());
                req.setTargetSchema("modern");
                req.setStatus("READY");
                req.setRemark("内建本地 H2 演练沙箱：演示 JOIN 合表 + 1:N 纵拆 + 标签列转行炸裂 + 跨表新旧ID映射 + 脏数据精准隔离修复");
                project = projectService.create(req);
            } else {
                existing.setSourceDsId(srcDs.getId());
                existing.setTargetDsId(tgtDs.getId());
                existing.setSourceSchema("LEGACY");
                existing.setTargetSchema("modern");
                project = projectService.update(existing.getId(), existing);
            }

            List<MigMappingJob> existingJobs = mappingJobService.listByProject(project.getId());
            if (existingJobs.isEmpty()) {
                createCustomerMnJob(project.getId());
                createOrderDependentJob(project.getId());
            }

            DemoInitResult res = new DemoInitResult();
            res.setProjectId(project.getId());
            res.setProjectName(project.getName());
            res.setSourceDsId(srcDs.getId());
            res.setTargetDsId(tgtDs.getId());
            res.setMessage("演示沙箱已就绪（含 200 条老客户/扩展资料 + 350 条老订单 + 3 条刻意构造的脏数据用于演示二分捕获与修复）");
            return res;
        } catch (Exception e) {
            log.error("Failed to initialize demo sandbox", e);
            throw new IllegalStateException("初始化演示沙箱失败: " + e.getMessage(), e);
        }
    }

    private MigDatasource upsertDatasource(String name, String role, String url, String schema) {
        MigDatasource existing = datasourceMapper.selectOne(
                new LambdaQueryWrapper<MigDatasource>().eq(MigDatasource::getName, name));
        DatasourceService.DatasourceUpsertReq req = new DatasourceService.DatasourceUpsertReq();
        req.setName(name);
        req.setRole(role);
        req.setDbType("H2");
        req.setHost("localhost");
        req.setPort(0);
        req.setDatabaseName(schema);
        req.setDefaultSchema(schema);
        req.setJdbcUrl(url);
        req.setDriverClass("org.h2.Driver");
        req.setUsername("sa");
        req.setPassword("");
        req.setRemark("本地演练沙箱自动创建");
        if (existing == null) {
            return datasourceService.create(req);
        }
        return datasourceService.update(existing.getId(), req);
    }

    private void ensureDemoDicts() {
        List<DictService.DictGroupVo> groups = dictService.listGroups(null);
        boolean hasStatus = false;
        boolean hasChannel = false;
        for (DictService.DictGroupVo g : groups) {
            if ("CUST_STATUS".equals(g.getDictCode())) hasStatus = true;
            if ("ORDER_CHANNEL".equals(g.getDictCode())) hasChannel = true;
        }
        if (!hasStatus) {
            DictService.DictGroupVo vo = new DictService.DictGroupVo();
            vo.setDictCode("CUST_STATUS");
            vo.setDictName("客户状态映射(老->新)");
            vo.setRemark("老系统单字符状态码转新系统标准枚举");
            vo.setItems(Arrays.asList(
                    item("A", "ACTIVE", "正常"),
                    item("F", "FROZEN", "冻结"),
                    item("C", "CLOSED", "注销")
            ));
            dictService.saveGroup(vo);
        }
        if (!hasChannel) {
            DictService.DictGroupVo vo = new DictService.DictGroupVo();
            vo.setDictCode("ORDER_CHANNEL");
            vo.setDictName("订单渠道映射");
            vo.setRemark("老系统数字渠道转新系统英文标识");
            vo.setItems(Arrays.asList(
                    item("1", "WEB", "官网"),
                    item("2", "APP", "移动端"),
                    item("3", "BRANCH", "柜面")
            ));
            dictService.saveGroup(vo);
        }
    }

    private MigDictItem item(String s, String t, String r) {
        MigDictItem it = new MigDictItem();
        it.setSourceVal(s);
        it.setTargetVal(t);
        it.setRemark(r);
        return it;
    }

    private void seedLegacySourceDb(String url) throws Exception {
        Class.forName("org.h2.Driver");
        try (Connection conn = DriverManager.getConnection(url, "sa", "");
             Statement st = conn.createStatement()) {
            st.execute("CREATE SCHEMA IF NOT EXISTS LEGACY");
            st.execute("DROP TABLE IF EXISTS LEGACY.OLD_ORDER");
            st.execute("DROP TABLE IF EXISTS LEGACY.OLD_CUSTOMER_EXT");
            st.execute("DROP TABLE IF EXISTS LEGACY.OLD_CUSTOMER");

            st.execute("CREATE TABLE LEGACY.OLD_CUSTOMER ("
                    + "CUST_ID BIGINT PRIMARY KEY, "
                    + "LOGIN_NAME VARCHAR(64), "
                    + "CUST_NAME VARCHAR(128), "
                    + "STATUS_FLAG VARCHAR(8), "
                    + "TAGS VARCHAR(256), "
                    + "IS_DELETED VARCHAR(4), "
                    + "CREATED_TIME TIMESTAMP)");
            st.execute("CREATE TABLE LEGACY.OLD_CUSTOMER_EXT ("
                    + "CUST_ID BIGINT PRIMARY KEY, "
                    + "ID_CARD VARCHAR(64), "
                    + "MOBILE VARCHAR(32), "
                    + "CITY VARCHAR(64))");
            st.execute("CREATE TABLE LEGACY.OLD_ORDER ("
                    + "ORDER_ID BIGINT PRIMARY KEY, "
                    + "CUST_ID BIGINT, "
                    + "ORDER_NO VARCHAR(64), "
                    + "CHANNEL_CODE VARCHAR(16), "
                    + "AMOUNT DECIMAL(14,2), "
                    + "ORDER_TIME TIMESTAMP)");

            String[] statuses = {"A", "A", "A", "F", "C"};
            String[] cities = {"北京", "上海", "深圳", "杭州", "成都", "南京"};
            String[] tagSets = {"VIP,高净值", "普通客户,线上活跃", "企业客户,核心,战略", "潜客", "VIP,理财"};

            try (PreparedStatement psCust = conn.prepareStatement(
                    "INSERT INTO LEGACY.OLD_CUSTOMER VALUES (?, ?, ?, ?, ?, ?, CURRENT_TIMESTAMP)");
                 PreparedStatement psExt = conn.prepareStatement(
                    "INSERT INTO LEGACY.OLD_CUSTOMER_EXT VALUES (?, ?, ?, ?)")) {
                for (int i = 1; i <= 200; i++) {
                    long cid = 10000L + i;
                    String login = "user_" + i;
                    String name = "客户_" + i + (i == 5 ? "\u0000异常空字符测试" : "");
                    // Intentionally inject 3 dirty rows (username > 20 chars limit on target table)
                    if (i == 17 || i == 88 || i == 145) {
                        login = "dirty_oversized_login_name_exceeds_target_limit_" + i;
                    }
                    psCust.setLong(1, cid);
                    psCust.setString(2, login);
                    psCust.setString(3, name);
                    psCust.setString(4, statuses[i % statuses.length]);
                    psCust.setString(5, tagSets[i % tagSets.length]);
                    psCust.setString(6, i % 50 == 0 ? "1" : "0");
                    psCust.addBatch();

                    if (i % 7 != 0) {
                        psExt.setLong(1, cid);
                        psExt.setString(2, "11010119900101" + String.format("%04d", i));
                        psExt.setString(3, "1380013" + String.format("%04d", i));
                        psExt.setString(4, cities[i % cities.length]);
                        psExt.addBatch();
                    }
                }
                psCust.executeBatch();
                psExt.executeBatch();
            }

            try (PreparedStatement psOrd = conn.prepareStatement(
                    "INSERT INTO LEGACY.OLD_ORDER VALUES (?, ?, ?, ?, ?, CURRENT_TIMESTAMP)")) {
                for (int i = 1; i <= 350; i++) {
                    long oid = 900000L + i;
                    long cid = 10000L + ((i % 195) + 1);
                    psOrd.setLong(1, oid);
                    psOrd.setLong(2, cid);
                    psOrd.setString(3, "ORD2026" + String.format("%06d", i));
                    psOrd.setString(4, String.valueOf((i % 3) + 1));
                    psOrd.setBigDecimal(5, new java.math.BigDecimal(String.format("%.2f", 99.5 + i * 13.25)));
                    psOrd.addBatch();
                }
                psOrd.executeBatch();
            }
        }
    }

    private void seedModernTargetDb(String url) throws Exception {
        Class.forName("org.h2.Driver");
        try (Connection conn = DriverManager.getConnection(url, "sa", "");
             Statement st = conn.createStatement()) {
            st.execute("CREATE SCHEMA IF NOT EXISTS modern");
            st.execute("DROP TABLE IF EXISTS modern.biz_order");
            st.execute("DROP TABLE IF EXISTS modern.sys_user_tag");
            st.execute("DROP TABLE IF EXISTS modern.sys_user_profile");
            st.execute("DROP TABLE IF EXISTS modern.sys_user_account");

            st.execute("CREATE TABLE modern.sys_user_account ("
                    + "id BIGINT PRIMARY KEY, "
                    + "legacy_cust_id BIGINT, "
                    + "username VARCHAR(24) NOT NULL, "
                    + "display_name VARCHAR(64), "
                    + "status VARCHAR(16) NOT NULL, "
                    + "migrated_at TIMESTAMP)");
            st.execute("CREATE TABLE modern.sys_user_profile ("
                    + "id BIGINT PRIMARY KEY, "
                    + "user_id BIGINT NOT NULL, "
                    + "id_card VARCHAR(32), "
                    + "mobile VARCHAR(20), "
                    + "city VARCHAR(32))");
            st.execute("CREATE TABLE modern.sys_user_tag ("
                    + "id BIGINT PRIMARY KEY, "
                    + "user_id BIGINT NOT NULL, "
                    + "tag_name VARCHAR(32) NOT NULL)");
            st.execute("CREATE TABLE modern.biz_order ("
                    + "id BIGINT PRIMARY KEY, "
                    + "user_id BIGINT, "
                    + "order_no VARCHAR(64) NOT NULL, "
                    + "channel VARCHAR(16), "
                    + "amount DECIMAL(14,2), "
                    + "created_at TIMESTAMP)");
        }
    }

    private void createCustomerMnJob(Long projectId) throws Exception {
        MappingJobDsl dsl = new MappingJobDsl();
        dsl.setJobCode("JOB_CUSTOMER_MN");
        dsl.setJobName("老客户合表并纵拆三表(M:N)");

        MappingJobDsl.SourceSpec src = new MappingJobDsl.SourceSpec();
        src.setMode("JOIN");
        MappingJobDsl.TableRef base = new MappingJobDsl.TableRef();
        base.setAlias("u");
        base.setSchema("LEGACY");
        base.setTable("OLD_CUSTOMER");
        base.setPkColumns(Collections.singletonList("CUST_ID"));
        src.setBaseTable(base);

        MappingJobDsl.JoinSpec join = new MappingJobDsl.JoinSpec();
        join.setType("LEFT_JOIN");
        join.setAlias("ext");
        join.setSchema("LEGACY");
        join.setTable("OLD_CUSTOMER_EXT");
        join.setOn("u.CUST_ID = ext.CUST_ID");
        src.setJoins(Collections.singletonList(join));
        src.setWhereClause("u.IS_DELETED = '0'");
        src.getSplitConfig().setStrategy("PK_RANGE");
        src.getSplitConfig().setSplitColumn("CUST_ID");
        src.getSplitConfig().setShardCount(4);
        dsl.setSource(src);

        // Shared new user_id in row context
        MappingJobDsl.ContextVarSpec cv = new MappingJobDsl.ContextVarSpec();
        cv.setName("newUid");
        cv.setExpr("seqNext('sys_user_account')");
        dsl.setContextVars(Collections.singletonList(cv));

        // Output old->new ID mapping for downstream order job
        MappingJobDsl.IdMappingOutputSpec idOut = new MappingJobDsl.IdMappingOutputSpec();
        idOut.setEnabled(true);
        idOut.setDomain("CUST_ID_MAP");
        idOut.setOldKeyExpr("u.CUST_ID");
        idOut.setNewKeyExpr("$ctx.newUid");
        dsl.setIdMappingOutput(idOut);

        // Target 1: sys_user_account
        MappingJobDsl.TargetTableSpec t1 = new MappingJobDsl.TargetTableSpec();
        t1.setTargetId("t_account");
        t1.setSchema("modern");
        t1.setTable("sys_user_account");
        t1.getPkStrategy().setMode("ALLOC_AUTO_INC");
        t1.getPkStrategy().setPkColumn("id");
        t1.getWriteStrategy().setPreCleanMode("TRUNCATE");
        t1.setFieldMappings(Arrays.asList(
                fmExpr("id", "$ctx.newUid"),
                fmDirect("legacy_cust_id", "u.CUST_ID"),
                fmDirect("username", "u.LOGIN_NAME"),
                fmTransform("display_name", "u.CUST_NAME", Arrays.asList("TRIM", "STRIP_NUL")),
                fmDict("status", "u.STATUS_FLAG", "CUST_STATUS", "ACTIVE"),
                fmExpr("migrated_at", "now()")
        ));

        // Target 2: sys_user_profile (conditional route: only when ext.ID_CARD present)
        MappingJobDsl.TargetTableSpec t2 = new MappingJobDsl.TargetTableSpec();
        t2.setTargetId("t_profile");
        t2.setSchema("modern");
        t2.setTable("sys_user_profile");
        t2.getPkStrategy().setMode("ALLOC_AUTO_INC");
        t2.getPkStrategy().setPkColumn("id");
        t2.getWriteStrategy().setPreCleanMode("TRUNCATE");
        t2.setRouteCondition("ext.ID_CARD != nil && ext.ID_CARD != ''");
        t2.setFieldMappings(Arrays.asList(
                fmExpr("id", "seqNext('sys_user_profile')"),
                fmExpr("user_id", "$ctx.newUid"),
                fmDirect("id_card", "ext.ID_CARD"),
                fmDirect("mobile", "ext.MOBILE"),
                fmDirect("city", "ext.CITY")
        ));

        // Target 3: sys_user_tag (1:N row explode by splitting comma-separated TAGS)
        MappingJobDsl.TargetTableSpec t3 = new MappingJobDsl.TargetTableSpec();
        t3.setTargetId("t_tag");
        t3.setSchema("modern");
        t3.setTable("sys_user_tag");
        t3.getPkStrategy().setMode("ALLOC_AUTO_INC");
        t3.getPkStrategy().setPkColumn("id");
        t3.getWriteStrategy().setPreCleanMode("TRUNCATE");
        MappingJobDsl.RowExplodeSpec exp = new MappingJobDsl.RowExplodeSpec();
        exp.setEnabled(true);
        exp.setMode("SPLIT_STR");
        exp.setSourceCols(Collections.singletonList("u.TAGS"));
        exp.setDelimiter(",");
        exp.setItemAlias("tagItem");
        t3.setRowExplode(exp);
        t3.setFieldMappings(Arrays.asList(
                fmExpr("id", "seqNext('sys_user_tag')"),
                fmExpr("user_id", "$ctx.newUid"),
                fmExpr("tag_name", "tagItem")
        ));

        dsl.setTargets(Arrays.asList(t1, t2, t3));

        MigMappingJob job = new MigMappingJob();
        job.setProjectId(projectId);
        job.setJobCode(dsl.getJobCode());
        job.setJobName(dsl.getJobName());
        job.setMappingType("M_TO_N");
        job.setEnabled(1);
        job.setDslJson(objectMapper.writerWithDefaultPrettyPrinter().writeValueAsString(dsl));
        job.setDependsOnJson("[]");
        job.setUiLayoutJson("{\"x\":480,\"y\":100}");
        mappingJobService.save(job, "初始化演示任务：老客户 M:N 重构");
    }

    private void createOrderDependentJob(Long projectId) throws Exception {
        MappingJobDsl dsl = new MappingJobDsl();
        dsl.setJobCode("JOB_ORDER_MIGRATE");
        dsl.setJobName("老订单迁移(依赖客户新ID映射)");
        dsl.setDependsOn(Collections.singletonList("JOB_CUSTOMER_MN"));

        MappingJobDsl.SourceSpec src = new MappingJobDsl.SourceSpec();
        src.setMode("SINGLE");
        MappingJobDsl.TableRef base = new MappingJobDsl.TableRef();
        base.setAlias("o");
        base.setSchema("LEGACY");
        base.setTable("OLD_ORDER");
        base.setPkColumns(Collections.singletonList("ORDER_ID"));
        src.setBaseTable(base);
        src.getSplitConfig().setStrategy("PK_RANGE");
        src.getSplitConfig().setSplitColumn("ORDER_ID");
        src.getSplitConfig().setShardCount(4);
        dsl.setSource(src);

        MappingJobDsl.TargetTableSpec t1 = new MappingJobDsl.TargetTableSpec();
        t1.setTargetId("t_order");
        t1.setSchema("modern");
        t1.setTable("biz_order");
        t1.getPkStrategy().setMode("KEEP_SOURCE");
        t1.getPkStrategy().setPkColumn("id");
        t1.getWriteStrategy().setPreCleanMode("TRUNCATE");
        t1.setFieldMappings(Arrays.asList(
                fmDirect("id", "o.ORDER_ID"),
                fmExpr("user_id", "idLookup('CUST_ID_MAP', o.CUST_ID)"),
                fmDirect("order_no", "o.ORDER_NO"),
                fmDict("channel", "o.CHANNEL_CODE", "ORDER_CHANNEL", "OTHER"),
                fmDirect("amount", "o.AMOUNT"),
                fmDirect("created_at", "o.ORDER_TIME")
        ));
        dsl.setTargets(Collections.singletonList(t1));

        MigMappingJob job = new MigMappingJob();
        job.setProjectId(projectId);
        job.setJobCode(dsl.getJobCode());
        job.setJobName(dsl.getJobName());
        job.setMappingType("ONE_TO_ONE");
        job.setEnabled(1);
        job.setDslJson(objectMapper.writerWithDefaultPrettyPrinter().writeValueAsString(dsl));
        job.setDependsOnJson("[\"JOB_CUSTOMER_MN\"]");
        job.setUiLayoutJson("{\"x\":60,\"y\":100}");
        mappingJobService.save(job, "初始化演示任务：老订单跨表ID关联迁移");
    }

    private MappingJobDsl.FieldMappingSpec fmDirect(String targetCol, String sourceCol) {
        MappingJobDsl.FieldMappingSpec fm = new MappingJobDsl.FieldMappingSpec();
        fm.setTargetCol(targetCol);
        fm.setMode("DIRECT");
        fm.setSourceCol(sourceCol);
        return fm;
    }

    private MappingJobDsl.FieldMappingSpec fmTransform(String targetCol, String sourceCol, List<String> transforms) {
        MappingJobDsl.FieldMappingSpec fm = new MappingJobDsl.FieldMappingSpec();
        fm.setTargetCol(targetCol);
        fm.setMode("TRANSFORM");
        fm.setSourceCol(sourceCol);
        fm.setTransforms(new ArrayList<String>(transforms));
        return fm;
    }

    private MappingJobDsl.FieldMappingSpec fmDict(String targetCol, String sourceCol, String dictCode, String defVal) {
        MappingJobDsl.FieldMappingSpec fm = new MappingJobDsl.FieldMappingSpec();
        fm.setTargetCol(targetCol);
        fm.setMode("DICT");
        fm.setSourceCol(sourceCol);
        fm.setDictCode(dictCode);
        fm.setDefaultVal(defVal);
        return fm;
    }

    private MappingJobDsl.FieldMappingSpec fmExpr(String targetCol, String expr) {
        MappingJobDsl.FieldMappingSpec fm = new MappingJobDsl.FieldMappingSpec();
        fm.setTargetCol(targetCol);
        fm.setMode("EXPR");
        fm.setExpr(expr);
        return fm;
    }

    @Data
    public static class DemoInitResult {
        private Long projectId;
        private String projectName;
        private Long sourceDsId;
        private Long targetDsId;
        private String message;
    }
}
