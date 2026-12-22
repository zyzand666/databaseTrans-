package com.company.migrator.service;

import com.company.migrator.common.BizException;
import com.company.migrator.common.ErrorCode;
import com.company.migrator.common.SnowflakeIdGenerator;
import com.company.migrator.dto.dsl.MappingJobDsl;
import com.company.migrator.engine.SourceSqlBuilder;
import com.company.migrator.engine.TransformEngine;
import com.company.migrator.entity.MigDictItem;
import com.company.migrator.entity.MigMappingJob;
import com.company.migrator.entity.MigProject;
import com.company.migrator.spi.model.ColumnMeta;
import com.company.migrator.spi.model.TableMeta;
import com.company.migrator.spi.model.TableSummary;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;
import lombok.Data;
import lombok.extern.slf4j.Slf4j;
import org.apache.poi.openxml4j.util.ZipSecureFile;
import org.apache.poi.ss.usermodel.BorderStyle;
import org.apache.poi.ss.usermodel.Cell;
import org.apache.poi.ss.usermodel.CellStyle;
import org.apache.poi.ss.usermodel.CellType;
import org.apache.poi.ss.usermodel.DataFormatter;
import org.apache.poi.ss.usermodel.DataValidation;
import org.apache.poi.ss.usermodel.DataValidationConstraint;
import org.apache.poi.ss.usermodel.DataValidationHelper;
import org.apache.poi.ss.usermodel.DateUtil;
import org.apache.poi.ss.usermodel.FillPatternType;
import org.apache.poi.ss.usermodel.Font;
import org.apache.poi.ss.usermodel.HorizontalAlignment;
import org.apache.poi.ss.usermodel.Row;
import org.apache.poi.ss.usermodel.Sheet;
import org.apache.poi.ss.usermodel.VerticalAlignment;
import org.apache.poi.ss.usermodel.Workbook;
import org.apache.poi.ss.util.CellRangeAddressList;
import org.apache.poi.xssf.usermodel.XSSFCellStyle;
import org.apache.poi.xssf.usermodel.XSSFColor;
import org.apache.poi.xssf.usermodel.XSSFFont;
import org.apache.poi.xssf.usermodel.XSSFWorkbook;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import org.springframework.web.multipart.MultipartFile;

/**
 * Standard 6-Sheet Excel (.xlsx) mapping template generator, lossless exporter,
 * external AI prompt & desensitized schema kit builder, live-DB preflight previewer,
 * and batch committer (with draft-on-error support).
 */
@Slf4j
@Service
public class ExcelMappingService {

    public static final long MAX_UPLOAD_BYTES = 20L * 1024L * 1024L;
    private static final int MAX_SHEET_ROWS = 50_000;
    private static final int MAX_WORKBOOK_SHEETS = 32;
    private static final int MAX_ZIP_ENTRIES = 200;
    private static final long MAX_ZIP_TOTAL_UNCOMPRESSED_BYTES = 64L * 1024L * 1024L;
    private static final int MAX_SCAN_COLS = 64;

    public static final String SHEET_JOBS = "任务概览";
    public static final String SHEET_FIELDS = "字段映射明细";
    public static final String SHEET_SOURCES = "多源表配置";
    public static final String SHEET_RULES = "高级规则与变量";
    public static final String SHEET_DICTS = "字典码表";
    public static final String SHEET_GUIDE = "填写说明与函数速查";

    private static final String[] HEADERS_JOBS = {
            "任务编号", "任务名称", "来源模式", "主源表", "主源表别名",
            "全局WHERE条件", "自定义SQL", "目标表清单", "写入模式", "清空目标表",
            "前置依赖任务", "备注/AI说明"
    };

    private static final String[] HEADERS_FIELDS = {
            "任务编号", "目标表名", "目标字段名", "目标字段中文名", "目标字段类型",
            "映射方式", "来源字段", "来源字段中文名", "公式或常量值", "字典码表编码",
            "清洗规则", "默认值", "超长策略", "核对状态", "AI推理/业务说明"
    };

    private static final String[] HEADERS_SOURCES = {
            "任务编号", "配置类型", "表名", "别名或顺序", "关联方式",
            "ON条件或分支WHERE", "UNION列对齐映射"
    };

    private static final String[] HEADERS_RULES = {
            "任务编号", "规则类型", "作用对象", "主表达式/写入条件", "扩展配置"
    };

    private static final String[] HEADERS_DICTS = {
            "字典编码", "字典名称", "老库源值", "新库目标值", "说明"
    };

    private static final String[] HEADERS_GUIDE = {
            "分类", "规则 / 函数名", "详细说明", "填写示例"
    };

    private static final Pattern IDENTIFIER_PATTERN = Pattern.compile("^[A-Za-z_][A-Za-z0-9_]*$");
    private static final Pattern DICT_CALL_PATTERN =
            Pattern.compile("\\bdict(?:OrDefault)?\\s*\\(\\s*['\"]([^'\"]+)['\"]");
    private static final Pattern TARGET_LOOKUP_CALL_PATTERN =
            Pattern.compile("\\b(targetRow|targetSql)\\s*\\(");
    private static final Pattern SELECT_OR_WITH_PATTERN = Pattern.compile(
            "(?is)^\\s*(?:--[^\\n]*\\n|/\\*.*?\\*/\\s*)*(SELECT|WITH)\\b");
    private static final Pattern PARAM_TRANSFORM_PATTERN = Pattern.compile("^([A-Z0-9_]+)\\((.*)\\)$");

    private static final Set<String> VALID_SOURCE_MODES = Collections.unmodifiableSet(
            new HashSet<String>(Arrays.asList("SINGLE", "JOIN", "UNION", "CUSTOM_SQL")));
    private static final Set<String> VALID_WRITE_MODES = Collections.unmodifiableSet(
            new HashSet<String>(Arrays.asList("AUTO", "COPY", "JDBC_BATCH", "UPSERT", "SKIP_DUPLICATE")));
    private static final Set<String> VALID_PRE_CLEAN_MODES = Collections.unmodifiableSet(
            new HashSet<String>(Arrays.asList("NONE", "TRUNCATE")));
    private static final Set<String> VALID_JOIN_TYPES = Collections.unmodifiableSet(
            new HashSet<String>(Arrays.asList("LEFT_JOIN", "INNER_JOIN", "RIGHT_JOIN")));
    private static final Set<String> VALID_PK_MODES = Collections.unmodifiableSet(
            new HashSet<String>(Arrays.asList("KEEP_SOURCE", "ALLOC_AUTO_INC", "EXPR")));
    private static final Set<String> VALID_EXCEED_LEN = Collections.unmodifiableSet(
            new HashSet<String>(Arrays.asList("ERROR", "TRUNCATE")));
    private static final Set<String> VALID_EXPLODE_MODES = Collections.unmodifiableSet(
            new HashSet<String>(Arrays.asList("COLUMNS", "SPLIT_STR")));
    private static final Set<String> VALID_SIMPLE_TRANSFORMS = Collections.unmodifiableSet(
            new HashSet<String>(Arrays.asList(
                    "NULL_TO_EMPTY", "NULL_TO_SPACE", "NULL_TO_ZERO", "NULL_TO_DEFAULT",
                    "TRIM", "UPPER", "LOWER", "STRIP_NUL", "REMOVE_NEWLINE", "EMPTY_TO_NULL",
                    "MASK_PHONE", "MASK_IDCARD", "TO_INT", "TO_LONG", "TO_DECIMAL",
                    "YUAN_TO_FEN", "FEN_TO_YUAN", "STRIP_TRAILING_ZERO", "ZERO_TO_NULL", "FORMAT_DATE")));

    static {
        // Restore strict POI default zip-bomb inflate ratio (>= 0.01) & cap entry size
        ZipSecureFile.setMinInflateRatio(0.01d);
        ZipSecureFile.setMaxEntrySize(32L * 1024L * 1024L);
    }

    private final ProjectService projectService;
    private final MappingJobService mappingJobService;
    private final MetadataService metadataService;
    private final DictService dictService;
    private final ObjectMapper objectMapper;
    private final TransformEngine exprValidator = new TransformEngine(new SnowflakeIdGenerator(3L));

    @Autowired(required = false)
    private MetaBackupService metaBackupService;

    public ExcelMappingService(ProjectService projectService,
                               MappingJobService mappingJobService,
                               MetadataService metadataService,
                               DictService dictService,
                               ObjectMapper objectMapper) {
        this.projectService = projectService;
        this.mappingJobService = mappingJobService;
        this.metadataService = metadataService;
        this.dictService = dictService;
        this.objectMapper = objectMapper;
    }

    // =========================================================================
    // A. Standard 6-Sheet .xlsx Template Generation
    // =========================================================================

    public ExcelBinaryResult generateTemplateWorkbook(Long projectId, boolean includeSamples) {
        MigProject project = projectId != null ? projectService.getById(projectId) : null;
        try (XSSFWorkbook wb = new XSSFWorkbook()) {
            WorkbookStyles styles = new WorkbookStyles(wb);
            Sheet sJobs = createStyledSheet(wb, SHEET_JOBS, HEADERS_JOBS, styles);
            Sheet sFields = createStyledSheet(wb, SHEET_FIELDS, HEADERS_FIELDS, styles);
            Sheet sSources = createStyledSheet(wb, SHEET_SOURCES, HEADERS_SOURCES, styles);
            Sheet sRules = createStyledSheet(wb, SHEET_RULES, HEADERS_RULES, styles);
            Sheet sDicts = createStyledSheet(wb, SHEET_DICTS, HEADERS_DICTS, styles);
            Sheet sGuide = createStyledSheet(wb, SHEET_GUIDE, HEADERS_GUIDE, styles);

            applyStandardDropdowns(sJobs, sFields, sSources, sRules);

            if (includeSamples) {
                populateTemplateSamples(sJobs, sFields, sSources, sRules, sDicts, styles);
            }
            populateGuideSheet(sGuide, styles);

            autoFitColumns(sJobs, HEADERS_JOBS.length);
            autoFitColumns(sFields, HEADERS_FIELDS.length);
            autoFitColumns(sSources, HEADERS_SOURCES.length);
            autoFitColumns(sRules, HEADERS_RULES.length);
            autoFitColumns(sDicts, HEADERS_DICTS.length);
            autoFitColumns(sGuide, HEADERS_GUIDE.length);

            byte[] bytes = writeWorkbookBytes(wb);
            String prefix = (project != null && !isBlank(project.getProjectCode()))
                    ? sanitizeFileToken(project.getProjectCode()) : "db_migrator";
            String fileName = prefix + (includeSamples ? "_mapping_template_with_samples.xlsx" : "_mapping_template_blank.xlsx");
            return new ExcelBinaryResult(bytes, fileName, includeSamples ? 4 : 0);
        } catch (IOException e) {
            throw new BizException(ErrorCode.ENGINE_ERR, "生成 Excel 映射模板失败: " + e.getMessage(), e);
        }
    }

    private void populateTemplateSamples(Sheet sJobs, Sheet sFields, Sheet sSources,
                                         Sheet sRules, Sheet sDicts, WorkbookStyles styles) {
        int jr = 1, fr = 1, sr = 1, rr = 1, dr = 1;

        // 1) SAMPLE_1TO1: 1:1 SINGLE
        writeDataRow(sJobs, jr++, styles, new String[]{
                "SAMPLE_1TO1", "示例1-客户表1对1直连迁移", "SINGLE", "OLD_CUSTOMER", "t0",
                "t0.IS_DELETED = 0", "", "NEW_CUSTOMER", "AUTO", "NONE",
                "", "标准 1:1 单表直连迁移示例（支持清洗规则、常量与 SKIP 忽略列）"
        });
        writeDataRow(sFields, fr++, styles, new String[]{
                "SAMPLE_1TO1", "NEW_CUSTOMER", "ID", "客户主键", "NUMBER(18)",
                "DIRECT", "t0.CUST_ID", "老客户ID", "", "",
                "", "", "ERROR", "已确认", "主键保持原值"
        });
        writeDataRow(sFields, fr++, styles, new String[]{
                "SAMPLE_1TO1", "NEW_CUSTOMER", "CUST_NAME", "客户名称", "VARCHAR2(128)",
                "DIRECT", "t0.CUST_NAME", "老客户名称", "", "",
                "TRIM,NULL_TO_DEFAULT", "未知客户", "TRUNCATE", "已确认", "去首尾空格并空值兜底"
        });
        writeDataRow(sFields, fr++, styles, new String[]{
                "SAMPLE_1TO1", "NEW_CUSTOMER", "DATA_SOURCE", "数据来源", "VARCHAR2(32)",
                "CONST", "", "", "LEGACY_CRM", "",
                "", "", "ERROR", "已确认", "固定写入老系统来源标识"
        });
        writeDataRow(sFields, fr++, styles, new String[]{
                "SAMPLE_1TO1", "NEW_CUSTOMER", "LEGACY_MEMO", "废弃备注列", "VARCHAR2(256)",
                "SKIP", "t0.OLD_MEMO", "旧备注", "", "",
                "", "", "ERROR", "已确认", "新库不迁移该列，导入时自动跳过"
        });

        // 2) SAMPLE_JOIN_CROSSDB: N:1 JOIN + $ctx.rating = targetRow(...) + DICT
        writeDataRow(sJobs, jr++, styles, new String[]{
                "SAMPLE_JOIN_CROSSDB", "示例2-订单多表JOIN与跨库反查", "JOIN", "OLD_ORDER", "t0",
                "t0.ORDER_AMT > 0", "", "NEW_ORDER", "UPSERT", "NONE",
                "SAMPLE_1TO1", "N:1 多表 LEFT JOIN + 跨目标库 targetRow 缓存反查 + 字典码表翻译"
        });
        writeDataRow(sSources, sr++, styles, new String[]{
                "SAMPLE_JOIN_CROSSDB", "JOIN", "OLD_CUSTOMER", "t1", "LEFT_JOIN",
                "t0.CUST_ID = t1.CUST_ID", ""
        });
        writeDataRow(sRules, rr++, styles, new String[]{
                "SAMPLE_JOIN_CROSSDB", "CTX_VAR", "rating",
                "targetRow('SELECT LEVEL_CODE, RATE FROM NEW_RATING WHERE CUST_NO = ?', t1.CUST_NO)",
                ""
        });
        writeDataRow(sFields, fr++, styles, new String[]{
                "SAMPLE_JOIN_CROSSDB", "NEW_ORDER", "ORDER_ID", "订单ID", "NUMBER(18)",
                "DIRECT", "t0.ORDER_ID", "老订单ID", "", "",
                "", "", "ERROR", "已确认", "主键直连"
        });
        writeDataRow(sFields, fr++, styles, new String[]{
                "SAMPLE_JOIN_CROSSDB", "NEW_ORDER", "CUST_NAME", "客户名称", "VARCHAR2(128)",
                "DIRECT", "t1.CUST_NAME", "关联表客户名", "", "",
                "TRIM", "", "ERROR", "已确认", "来自关联表 t1"
        });
        writeDataRow(sFields, fr++, styles, new String[]{
                "SAMPLE_JOIN_CROSSDB", "NEW_ORDER", "ORDER_STATUS", "新订单状态", "VARCHAR2(32)",
                "DICT", "t0.STATUS_CD", "老状态码", "", "ORDER_STATUS",
                "TRIM", "PENDING", "ERROR", "已确认", "通过字典码表 ORDER_STATUS 翻译"
        });
        writeDataRow(sFields, fr++, styles, new String[]{
                "SAMPLE_JOIN_CROSSDB", "NEW_ORDER", "CUST_LEVEL", "客户评级", "VARCHAR2(32)",
                "EXPR", "", "", "$ctx.rating != nil ? $ctx.rating.LEVEL_CODE : 'NORMAL'", "",
                "", "", "ERROR", "已确认", "复用公共变量 $ctx.rating，单行仅查一次目标库"
        });

        // 3) SAMPLE_1TON_SPLIT: 1:N split to 2 targets + $ctx.newId = seqNext(...) + TARGET_RULE + ID_MAP_OUT
        writeDataRow(sJobs, jr++, styles, new String[]{
                "SAMPLE_1TON_SPLIT", "示例3-合同一拆二与标签拆行", "SINGLE", "OLD_CONTRACT", "t0",
                "", "", "NEW_CONTRACT_MAIN, NEW_CONTRACT_TAG", "AUTO", "NONE",
                "", "1:N 一表拆两表 + seqNext 主键共享 + 条件路由 + 行炸裂拆行 + 新旧主键对照沉淀"
        });
        writeDataRow(sRules, rr++, styles, new String[]{
                "SAMPLE_1TON_SPLIT", "CTX_VAR", "newId",
                "seqNext('NEW_CONTRACT_MAIN')",
                ""
        });
        writeDataRow(sRules, rr++, styles, new String[]{
                "SAMPLE_1TON_SPLIT", "TARGET_RULE", "NEW_CONTRACT_MAIN",
                "t0.STATUS != '9'",
                "pkMode=EXPR; pkCol=ID; writeMode=AUTO; preClean=NONE"
        });
        writeDataRow(sRules, rr++, styles, new String[]{
                "SAMPLE_1TON_SPLIT", "TARGET_RULE", "NEW_CONTRACT_TAG",
                "isNotBlank(t0.TAGS)",
                "explode=SPLIT_STR:t0.TAGS:,:tag:true"
        });
        writeDataRow(sRules, rr++, styles, new String[]{
                "SAMPLE_1TON_SPLIT", "ID_MAP_OUT", "CONTRACT_ID",
                "t0.OLD_ID",
                "newKeyExpr=$ctx.newId"
        });
        writeDataRow(sFields, fr++, styles, new String[]{
                "SAMPLE_1TON_SPLIT", "NEW_CONTRACT_MAIN", "ID", "新合同主键", "NUMBER(18)",
                "EXPR", "", "", "$ctx.newId", "",
                "", "", "ERROR", "已确认", "由 $ctx.newId 统一分配，主子表共享"
        });
        writeDataRow(sFields, fr++, styles, new String[]{
                "SAMPLE_1TON_SPLIT", "NEW_CONTRACT_MAIN", "CONTRACT_NO", "合同编号", "VARCHAR2(64)",
                "DIRECT", "t0.CONTRACT_NO", "老合同号", "", "",
                "TRIM,UPPER", "", "ERROR", "已确认", ""
        });
        writeDataRow(sFields, fr++, styles, new String[]{
                "SAMPLE_1TON_SPLIT", "NEW_CONTRACT_TAG", "TAG_ID", "标签主键", "NUMBER(18)",
                "EXPR", "", "", "snowflake()", "",
                "", "", "ERROR", "已确认", "雪花算法生成子表主键"
        });
        writeDataRow(sFields, fr++, styles, new String[]{
                "SAMPLE_1TON_SPLIT", "NEW_CONTRACT_TAG", "CONTRACT_ID", "关联新合同ID", "NUMBER(18)",
                "EXPR", "", "", "$ctx.newId", "",
                "", "", "ERROR", "已确认", "引用主表新主键"
        });
        writeDataRow(sFields, fr++, styles, new String[]{
                "SAMPLE_1TON_SPLIT", "NEW_CONTRACT_TAG", "TAG_NAME", "标签名", "VARCHAR2(64)",
                "EXPR", "", "", "trim(tag)", "",
                "", "", "ERROR", "已确认", "读取拆行别名 tag"
        });

        // 4) SAMPLE_UNION_MERGE: N:1 UNION with UNION_TABLE & UNION_COL
        writeDataRow(sJobs, jr++, styles, new String[]{
                "SAMPLE_UNION_MERGE", "示例4-多年度日志纵向合并UNION", "UNION", "", "t0",
                "", "", "NEW_AUDIT_LOG", "JDBC_BATCH", "NONE",
                "", "N:1 多表纵向 UNION ALL 合并示例（支持列对齐、常量补列、NULL 补空）"
        });
        writeDataRow(sSources, sr++, styles, new String[]{
                "SAMPLE_UNION_MERGE", "UNION_TABLE", "OLD_LOG_2024", "1", "",
                "LOG_LEVEL != 'DEBUG'", ""
        });
        writeDataRow(sSources, sr++, styles, new String[]{
                "SAMPLE_UNION_MERGE", "UNION_TABLE", "OLD_LOG_2025", "2", "",
                "", ""
        });
        writeDataRow(sSources, sr++, styles, new String[]{
                "SAMPLE_UNION_MERGE", "UNION_COL", "LOG_ID", "NUMBER", "",
                "", "COLUMN:ID | COLUMN:LOG_ID"
        });
        writeDataRow(sSources, sr++, styles, new String[]{
                "SAMPLE_UNION_MERGE", "UNION_COL", "LOG_MSG", "STRING", "",
                "", "COLUMN:MSG | COLUMN:MESSAGE"
        });
        writeDataRow(sSources, sr++, styles, new String[]{
                "SAMPLE_UNION_MERGE", "UNION_COL", "SRC_YEAR", "STRING:AUTO_CAST", "",
                "", "CONST:2024 | CONST:2025"
        });
        writeDataRow(sSources, sr++, styles, new String[]{
                "SAMPLE_UNION_MERGE", "UNION_COL", "EXT_NOTE", "STRING", "",
                "", "NULL | COLUMN:REMARK"
        });
        writeDataRow(sFields, fr++, styles, new String[]{
                "SAMPLE_UNION_MERGE", "NEW_AUDIT_LOG", "LOG_ID", "日志ID", "NUMBER(18)",
                "DIRECT", "LOG_ID", "合并输出列", "", "",
                "", "", "ERROR", "已确认", "来自 UNION_COL 对齐输出"
        });
        writeDataRow(sFields, fr++, styles, new String[]{
                "SAMPLE_UNION_MERGE", "NEW_AUDIT_LOG", "LOG_CONTENT", "日志内容", "VARCHAR2(500)",
                "DIRECT", "LOG_MSG", "合并输出列", "", "",
                "TRIM", "", "TRUNCATE", "已确认", ""
        });
        writeDataRow(sFields, fr++, styles, new String[]{
                "SAMPLE_UNION_MERGE", "NEW_AUDIT_LOG", "ARCHIVE_YEAR", "归档年份", "VARCHAR2(8)",
                "DIRECT", "SRC_YEAR", "来源年份常量", "", "",
                "", "", "ERROR", "已确认", ""
        });
        writeDataRow(sFields, fr++, styles, new String[]{
                "SAMPLE_UNION_MERGE", "NEW_AUDIT_LOG", "REMARK", "补充说明", "VARCHAR2(256)",
                "DIRECT", "EXT_NOTE", "2024年补NULL", "", "",
                "", "", "ERROR", "已确认", ""
        });

        // 5) Sample Dict in Sheet 5
        writeDataRow(sDicts, dr++, styles, new String[]{
                "ORDER_STATUS", "订单状态码表", "0", "PENDING", "待支付"
        });
        writeDataRow(sDicts, dr++, styles, new String[]{
                "ORDER_STATUS", "订单状态码表", "1", "PAID", "已支付"
        });
        writeDataRow(sDicts, dr++, styles, new String[]{
                "ORDER_STATUS", "订单状态码表", "2", "CANCELLED", "已取消"
        });
    }

    private void populateGuideSheet(Sheet sGuide, WorkbookStyles styles) {
        String[][] rows = new String[][]{
                {"填写规范", "零合并单元格", "前 5 张业务工作表严禁合并单元格，每行一条独立记录，表头固定在第 1 行。", "支持直接用 Excel / WPS 或外网 AI 生成 Python 脚本输出"},
                {"填写规范", "单任务简写", "当「任务概览」仅有 1 个任务时，明细表中「任务编号」可留空自动继承；仅 1 张目标表时「目标表名」可留空。", "大幅减少手工或 AI 重复填写"},
                {"填写规范", "SKIP 忽略列", "「字段映射明细」中映射方式填 SKIP（或「忽略」），导入时仅计入跳过数，不会写入目标表映射。", "用于记录人工核对确认不迁移的字段"},
                {"映射模式", "1:1 (SINGLE)", "任务概览选 SINGLE + 填主源表与目标表；字段映射明细逐列填写即可，无需填写多源表配置。", "见示例 SAMPLE_1TO1"},
                {"映射模式", "N:1 (JOIN)", "任务概览选 JOIN + 填主源表与别名(t0)；多源表配置写 JOIN 行(t1/t2 + LEFT_JOIN + ON条件)；来源字段带别名如 t1.COL。", "见示例 SAMPLE_JOIN_CROSSDB"},
                {"映射模式", "N:1 (UNION)", "任务概览选 UNION；多源表配置写 UNION_TABLE(顺序 1,2,...) 与 UNION_COL(对齐列: COLUMN:A | CONST:X | NULL)。", "见示例 SAMPLE_UNION_MERGE"},
                {"映射模式", "1:N / M:N", "目标表清单用英文逗号分隔多张目标表；高级规则表用 CTX_VAR 共享主键，TARGET_RULE 配置路由条件与拆行，ID_MAP_OUT 沉淀主键对照。", "见示例 SAMPLE_1TON_SPLIT"},
                {"高级规则", "CTX_VAR", "定义行级公共临时变量，作用对象填变量名（如 newId），主表达式填公式，下游字段用 $ctx.newId 引用。", "CTX_VAR | rating | targetRow('SELECT ...', t0.ID)"},
                {"高级规则", "TARGET_RULE", "按目标表配置路由条件、主键/写入策略与拆行：pkMode / pkCol / seq / autoSyncSeq / writeMode / preClean / batchSize / explode。", "explode=SPLIT_STR:t0.TAGS:,:tag:true"},
                {"高级规则", "ID_MAP_OUT", "开启新旧主键对照沉淀，供下游依赖任务通过 idLookup('DOMAIN', t0.OLD_FK) 反查新主键。", "ID_MAP_OUT | CONTRACT_ID | t0.OLD_ID | newKeyExpr=$ctx.newId"},
                {"清洗规则", "内置 transforms", "多个规则用逗号分隔，支持: TRIM, UPPER, LOWER, NULL_TO_EMPTY, NULL_TO_SPACE, NULL_TO_ZERO, NULL_TO_DEFAULT, EMPTY_TO_NULL, STRIP_NUL, REMOVE_NEWLINE, MASK_PHONE, MASK_IDCARD, TO_INT, TO_LONG, TO_DECIMAL, YUAN_TO_FEN, FEN_TO_YUAN, STRIP_TRAILING_ZERO, ZERO_TO_NULL, FORMAT_DATE(yyyy-MM-dd)。", "TRIM,NULL_TO_DEFAULT"},
                {"Aviator函数", "seqNext('TBL')", "从目标库表序列/块分配器高速分配下一个唯一自增主键 ID。", "seqNext('NEW_ORDER')"},
                {"Aviator函数", "snowflake() / uuid32()", "生成 64 位雪花算法 Long ID，或 32 位无连字符 UUID（另有 uuid() 带连字符）。", "snowflake() / uuid32()"},
                {"Aviator函数", "dict('CODE', val[, def])", "按字典编码将老库码值翻译为新库值，未命中时返回可选默认值。", "dict('ORDER_STATUS', t0.STATUS, 'PENDING')"},
                {"Aviator函数", "idLookup('DOMAIN', oldKey)", "跨任务查询上游任务通过 ID_MAP_OUT 沉淀的新旧主键映射关系（需配置前置依赖）。", "idLookup('CONTRACT_ID', t0.OLD_CONTRACT_ID)"},
                {"Aviator函数", "dbLookup(tbl, keyCol, val, retCol[, def])", "按单键查目标库指定表并返回目标列值（内置缓存）。", "dbLookup('NEW_ORG', 'OLD_CODE', t0.ORG_CD, 'ID')"},
                {"Aviator函数", "targetRow(sql, args...)", "在目标库执行只读 SQL 查询返回单行 Map（内置 LRU 缓存），配合 $ctx 变量可一次查询供多列复用。", "targetRow('SELECT LEVEL_CODE, RATE FROM NEW_RATING WHERE CUST_NO = ?', t1.CUST_NO)"},
                {"Aviator函数", "targetSql(sql, args...)", "在目标库执行只读 SQL 查询返回单个标量值（内置 LRU 缓存）。", "targetSql('SELECT MAX(SEQ) FROM NEW_CFG WHERE CODE = ?', t0.CODE)"},
                {"Aviator函数", "formatDate(val[, pat]) / parseDate(str[, pat])", "日期格式化为字符串（默认 yyyy-MM-dd HH:mm:ss）或字符串解析为日期时间；另有 now()/today()/dateAdd()/dateDiff()/year()/month()/day()。", "formatDate(t0.CRT_TIME, 'yyyy-MM-dd')"},
                {"Aviator函数", "ifNull(v, def) / coalesce(a, b, ...)", "空值兜底（等价 SQL NVL / COALESCE）；另有 ifBlank(v, def)、ifElse(cond, a, b)、decode(x, k1, v1, ..., def)、isBlank/isNotBlank。", "ifNull(t0.NICK_NAME, '匿名')"},
                {"Aviator函数", "concat(a, b, ...) / lpad / rpad", "空安全字符串拼接与左右补齐：lpad(s, len, pad) / rpad(s, len, pad)。", "concat(t0.AREA, '-', lpad(t0.SEQ, 6, '0'))"},
                {"Aviator函数", "trim / upper / lower / substr", "字符串裁剪、大小写转换与截取：substr(s, start[, len])，另有 left/right/replace/regexReplace/splitGet/mask/md5/sha256。", "substr(trim(t0.ID_CARD), 0, 6)"},
                {"Aviator函数", "数值与 JSON", "round(n, scale) / toInt / toLong / toDecimal / yuanToFen / fenToYuan / jsonGet(jsonStr, path[, def])。", "fenToYuan(t0.AMT_FEN)"}
        };
        int r = 1;
        for (String[] row : rows) {
            writeDataRow(sGuide, r++, styles, row);
        }
    }

    // =========================================================================
    // B. Export Existing Job(s) to 6-Sheet .xlsx
    // =========================================================================

    public ExcelBinaryResult exportJobToExcel(Long jobId) {
        MigMappingJob job = mappingJobService.getById(jobId);
        MigProject project = projectService.getById(job.getProjectId());
        ExcelBinaryResult res = buildJobsWorkbook(project, Collections.singletonList(job), true);
        String codeToken = sanitizeFileToken(!isBlank(job.getJobCode()) ? job.getJobCode() : ("job_" + jobId));
        res.setFileName("mapping_" + codeToken + ".xlsx");
        return res;
    }

    public ExcelBinaryResult exportJobsToExcel(Long projectId, List<Long> jobIds, boolean includeDicts) {
        MigProject project = projectService.getById(projectId);
        List<MigMappingJob> allInProject = mappingJobService.listByProject(projectId);
        List<MigMappingJob> selected;
        if (jobIds != null && !jobIds.isEmpty()) {
            Map<Long, MigMappingJob> byId = new HashMap<Long, MigMappingJob>();
            for (MigMappingJob j : allInProject) {
                if (j != null && j.getId() != null) {
                    byId.put(j.getId(), j);
                }
            }
            selected = new ArrayList<MigMappingJob>();
            Set<Long> seen = new LinkedHashSet<Long>(jobIds);
            for (Long id : seen) {
                MigMappingJob hit = byId.get(id);
                if (hit != null) {
                    selected.add(hit);
                }
            }
        } else {
            selected = new ArrayList<MigMappingJob>(allInProject);
        }
        if (selected.isEmpty()) {
            throw new BizException(ErrorCode.NOT_FOUND, "未找到可导出的映射任务");
        }
        ExcelBinaryResult res = buildJobsWorkbook(project, selected, includeDicts);
        String projToken = sanitizeFileToken(!isBlank(project.getProjectCode()) ? project.getProjectCode() : ("project_" + projectId));
        String dateTag = LocalDate.now().format(DateTimeFormatter.BASIC_ISO_DATE);
        res.setFileName("mappings_" + projToken + "_" + selected.size() + "jobs_" + dateTag + ".xlsx");
        return res;
    }

    private ExcelBinaryResult buildJobsWorkbook(MigProject project,
                                                List<MigMappingJob> jobs,
                                                boolean includeDicts) {
        // Parse all DSLs and collect referenced source/target tables & dict codes
        List<MappingJobDsl> dsls = new ArrayList<MappingJobDsl>(jobs.size());
        Set<String> srcTables = new LinkedHashSet<String>();
        Set<String> tgtTables = new LinkedHashSet<String>();
        Set<String> referencedDictKeysUpper = new LinkedHashSet<String>();

        for (MigMappingJob job : jobs) {
            MappingJobDsl dsl = null;
            if (!isBlank(job.getDslJson())) {
                try {
                    dsl = mappingJobService.parseDsl(job.getDslJson());
                } catch (Exception ex) {
                    log.warn("导出 Excel 时解析任务 [{}] DSL 失败: {}", job.getJobCode(), ex.getMessage());
                }
            }
            if (dsl == null) {
                dsl = new MappingJobDsl();
            }
            if (isBlank(dsl.getJobCode())) dsl.setJobCode(job.getJobCode());
            if (isBlank(dsl.getJobName())) dsl.setJobName(job.getJobName());
            if ((dsl.getDependsOn() == null || dsl.getDependsOn().isEmpty()) && !isBlank(job.getDependsOnJson())) {
                try {
                    List<String> deps = objectMapper.readValue(job.getDependsOnJson(),
                            objectMapper.getTypeFactory().constructCollectionType(List.class, String.class));
                    if (deps != null) dsl.setDependsOn(deps);
                } catch (Exception ignored) {
                }
            }
            dsls.add(dsl);
            collectReferencedTables(dsl, srcTables, tgtTables);
            collectReferencedDictKeys(dsl, referencedDictKeysUpper);
        }

        // Best-effort metadata enrichment (never fails if DB is unreachable)
        Map<String, TableMeta> srcMetaByUpper = fetchTableMetaBestEffort(
                project != null ? project.getSourceDsId() : null,
                project != null ? project.getSourceSchema() : null,
                srcTables);
        Map<String, TableMeta> tgtMetaByUpper = fetchTableMetaBestEffort(
                project != null ? project.getTargetDsId() : null,
                project != null ? project.getTargetSchema() : null,
                tgtTables);

        try (XSSFWorkbook wb = new XSSFWorkbook()) {
            WorkbookStyles styles = new WorkbookStyles(wb);
            Sheet sJobs = createStyledSheet(wb, SHEET_JOBS, HEADERS_JOBS, styles);
            Sheet sFields = createStyledSheet(wb, SHEET_FIELDS, HEADERS_FIELDS, styles);
            Sheet sSources = createStyledSheet(wb, SHEET_SOURCES, HEADERS_SOURCES, styles);
            Sheet sRules = createStyledSheet(wb, SHEET_RULES, HEADERS_RULES, styles);
            Sheet sDicts = createStyledSheet(wb, SHEET_DICTS, HEADERS_DICTS, styles);
            Sheet sGuide = createStyledSheet(wb, SHEET_GUIDE, HEADERS_GUIDE, styles);

            applyStandardDropdowns(sJobs, sFields, sSources, sRules);

            int jr = 1, fr = 1, sr = 1, rr = 1, dr = 1;

            for (int idx = 0; idx < jobs.size(); idx++) {
                MigMappingJob entity = jobs.get(idx);
                MappingJobDsl dsl = dsls.get(idx);
                String jobCode = !isBlank(entity.getJobCode()) ? entity.getJobCode().trim() : safeStr(dsl.getJobCode());
                String jobName = !isBlank(entity.getJobName()) ? entity.getJobName().trim() : safeStr(dsl.getJobName());

                MappingJobDsl.SourceSpec src = dsl.getSource() != null ? dsl.getSource() : new MappingJobDsl.SourceSpec();
                String srcMode = !isBlank(src.getMode()) ? src.getMode().trim().toUpperCase(Locale.ROOT) : "SINGLE";
                String baseTable = (src.getBaseTable() != null && !isBlank(src.getBaseTable().getTable()))
                        ? src.getBaseTable().getTable().trim() : "";
                String baseAlias = (src.getBaseTable() != null && !isBlank(src.getBaseTable().getAlias()))
                        ? src.getBaseTable().getAlias().trim() : "t0";

                List<MappingJobDsl.TargetTableSpec> targets = dsl.getTargets() != null
                        ? dsl.getTargets() : Collections.<MappingJobDsl.TargetTableSpec>emptyList();
                List<String> targetNames = new ArrayList<String>();
                Set<String> targetSeen = new LinkedHashSet<String>();
                for (MappingJobDsl.TargetTableSpec ts : targets) {
                    if (ts != null && !isBlank(ts.getTable()) && targetSeen.add(ts.getTable().trim())) {
                        targetNames.add(ts.getTable().trim());
                    }
                }

                String primaryWriteMode = "AUTO";
                String primaryPreClean = "NONE";
                if (!targets.isEmpty() && targets.get(0) != null && targets.get(0).getWriteStrategy() != null) {
                    MappingJobDsl.WriteStrategySpec ws0 = targets.get(0).getWriteStrategy();
                    if (!isBlank(ws0.getWriteMode())) primaryWriteMode = ws0.getWriteMode().trim().toUpperCase(Locale.ROOT);
                    if (!isBlank(ws0.getPreCleanMode())) primaryPreClean = ws0.getPreCleanMode().trim().toUpperCase(Locale.ROOT);
                }

                String depsJoined = joinStrings(dsl.getDependsOn(), ", ");
                String targetsJoined = joinStrings(targetNames, ", ");

                // Sheet 1: 任务概览
                writeDataRow(sJobs, jr++, styles, new String[]{
                        jobCode,
                        jobName,
                        srcMode,
                        baseTable,
                        baseAlias,
                        safeStr(src.getWhereClause()),
                        safeStr(src.getCustomSql()),
                        targetsJoined,
                        primaryWriteMode,
                        primaryPreClean,
                        depsJoined,
                        ""
                });

                // Build alias -> TableMeta map for source column comment enrichment
                Map<String, TableMeta> aliasMetaMap = new HashMap<String, TableMeta>();
                if (!baseTable.isEmpty()) {
                    TableMeta bm = srcMetaByUpper.get(baseTable.toUpperCase(Locale.ROOT));
                    if (bm != null) {
                        aliasMetaMap.put(baseAlias.toLowerCase(Locale.ROOT), bm);
                        aliasMetaMap.put("", bm);
                    }
                }

                // Sheet 3: 多源表配置
                if ("JOIN".equals(srcMode) && src.getJoins() != null) {
                    for (MappingJobDsl.JoinSpec j : src.getJoins()) {
                        if (j == null) continue;
                        String jTbl = safeStr(j.getTable());
                        String jAlias = safeStr(j.getAlias());
                        String jType = !isBlank(j.getType()) ? j.getType().trim().toUpperCase(Locale.ROOT) : "LEFT_JOIN";
                        writeDataRow(sSources, sr++, styles, new String[]{
                                jobCode, "JOIN", jTbl, jAlias, jType, safeStr(j.getOn()), ""
                        });
                        if (!jTbl.isEmpty() && !jAlias.isEmpty()) {
                            TableMeta jm = srcMetaByUpper.get(jTbl.toUpperCase(Locale.ROOT));
                            if (jm != null) {
                                aliasMetaMap.put(jAlias.toLowerCase(Locale.ROOT), jm);
                            }
                        }
                    }
                } else if ("UNION".equals(srcMode)) {
                    if (src.getUnionSources() != null) {
                        for (int uIdx = 0; uIdx < src.getUnionSources().size(); uIdx++) {
                            MappingJobDsl.UnionSourceSpec u = src.getUnionSources().get(uIdx);
                            if (u == null) continue;
                            writeDataRow(sSources, sr++, styles, new String[]{
                                    jobCode, "UNION_TABLE", safeStr(u.getTable()),
                                    String.valueOf(uIdx + 1), "", safeStr(u.getWhereClause()), ""
                            });
                        }
                    }
                    if (src.getUnionColumns() != null && !src.getUnionColumns().isEmpty()) {
                        for (MappingJobDsl.UnionColumnSpec uc : src.getUnionColumns()) {
                            if (uc == null) continue;
                            String typeCell = !isBlank(uc.getCanonicalType())
                                    ? uc.getCanonicalType().trim().toUpperCase(Locale.ROOT) : "STRING";
                            if (uc.isAutoCast()) {
                                typeCell = typeCell + ":AUTO_CAST";
                            }
                            writeDataRow(sSources, sr++, styles, new String[]{
                                    jobCode, "UNION_COL", safeStr(uc.getOutputAlias()),
                                    typeCell, "", "", formatUnionCells(uc.getCells())
                            });
                        }
                    } else if (src.getUnionSources() != null && !src.getUnionSources().isEmpty()) {
                        // Legacy UNION jobs using unionSources[].selectColumns without unionColumns
                        List<MappingJobDsl.UnionSourceSpec> usList = src.getUnionSources();
                        int maxCols = 0;
                        for (MappingJobDsl.UnionSourceSpec u : usList) {
                            if (u != null && u.getSelectColumns() != null && u.getSelectColumns().size() > maxCols) {
                                maxCols = u.getSelectColumns().size();
                            }
                        }
                        for (int ci = 0; ci < maxCols; ci++) {
                            String outAlias = null;
                            List<MappingJobDsl.UnionCellSpec> synthCells = new ArrayList<MappingJobDsl.UnionCellSpec>(usList.size());
                            for (MappingJobDsl.UnionSourceSpec u : usList) {
                                MappingJobDsl.UnionCellSpec cellSpec = new MappingJobDsl.UnionCellSpec();
                                if (u != null && u.getSelectColumns() != null && ci < u.getSelectColumns().size()
                                        && !isBlank(u.getSelectColumns().get(ci))) {
                                    String colName = u.getSelectColumns().get(ci).trim();
                                    if (outAlias == null) outAlias = colName;
                                    cellSpec.setKind("COLUMN");
                                    cellSpec.setValue(colName);
                                } else {
                                    cellSpec.setKind("NULL");
                                    cellSpec.setValue(null);
                                }
                                synthCells.add(cellSpec);
                            }
                            if (!isBlank(outAlias)) {
                                writeDataRow(sSources, sr++, styles, new String[]{
                                        jobCode, "UNION_COL", outAlias,
                                        "STRING", "", "", formatUnionCells(synthCells)
                                });
                            }
                        }
                    }
                }

                // Sheet 4: 高级规则与变量
                if (dsl.getContextVars() != null) {
                    for (MappingJobDsl.ContextVarSpec cv : dsl.getContextVars()) {
                        if (cv == null || isBlank(cv.getName())) continue;
                        writeDataRow(sRules, rr++, styles, new String[]{
                                jobCode, "CTX_VAR", cv.getName().trim(), safeStr(cv.getExpr()), ""
                        });
                    }
                }
                for (MappingJobDsl.TargetTableSpec ts : targets) {
                    if (ts == null || isBlank(ts.getTable())) continue;
                    String routeCond = !isBlank(ts.getRouteCondition()) ? ts.getRouteCondition().trim() : "true";
                    String extCfg = buildTargetRuleExtConfig(ts, primaryWriteMode, primaryPreClean);
                    if (!"true".equalsIgnoreCase(routeCond) || !extCfg.isEmpty()) {
                        writeDataRow(sRules, rr++, styles, new String[]{
                                jobCode, "TARGET_RULE", ts.getTable().trim(),
                                "true".equalsIgnoreCase(routeCond) ? "" : routeCond,
                                extCfg
                        });
                    }
                }
                if (dsl.getIdMappingOutput() != null && dsl.getIdMappingOutput().isEnabled()) {
                    MappingJobDsl.IdMappingOutputSpec idOut = dsl.getIdMappingOutput();
                    String ext = !isBlank(idOut.getNewKeyExpr()) ? ("newKeyExpr=" + idOut.getNewKeyExpr().trim()) : "";
                    writeDataRow(sRules, rr++, styles, new String[]{
                            jobCode, "ID_MAP_OUT", safeStr(idOut.getDomain()), safeStr(idOut.getOldKeyExpr()), ext
                    });
                }

                // Sheet 2: 字段映射明细
                for (MappingJobDsl.TargetTableSpec ts : targets) {
                    if (ts == null) continue;
                    String tgtTable = safeStr(ts.getTable());
                    TableMeta tgtMeta = !tgtTable.isEmpty() ? tgtMetaByUpper.get(tgtTable.toUpperCase(Locale.ROOT)) : null;
                    if (ts.getFieldMappings() == null) continue;
                    for (MappingJobDsl.FieldMappingSpec fm : ts.getFieldMappings()) {
                        if (fm == null) continue;
                        String tgtCol = safeStr(fm.getTargetCol());
                        ColumnMeta tgtColMeta = findColumnMeta(tgtMeta, tgtCol);
                        String mode = !isBlank(fm.getMode()) ? fm.getMode().trim().toUpperCase(Locale.ROOT) : "DIRECT";
                        if ("TRANSFORM".equals(mode)) {
                            mode = "DIRECT";
                        }
                        String srcCol = safeStr(fm.getSourceCol());
                        ColumnMeta srcColMeta = findSourceColumnMeta(aliasMetaMap, srcCol);
                        String exprOrConst = "";
                        if ("EXPR".equals(mode)) {
                            exprOrConst = safeStr(fm.getExpr());
                        } else if ("CONST".equals(mode)) {
                            exprOrConst = fm.getConstVal() != null ? fm.getConstVal() : "";
                        }
                        String transforms = joinStrings(fm.getTransforms(), ",");
                        String exceedLen = !isBlank(fm.getOnExceedLen())
                                ? fm.getOnExceedLen().trim().toUpperCase(Locale.ROOT) : "ERROR";

                        writeDataRow(sFields, fr++, styles, new String[]{
                                jobCode,
                                tgtTable,
                                tgtCol,
                                tgtColMeta != null ? safeStr(tgtColMeta.getComment()) : "",
                                tgtColMeta != null ? formatColumnNativeType(tgtColMeta) : "",
                                mode,
                                srcCol,
                                srcColMeta != null ? safeStr(srcColMeta.getComment()) : "",
                                exprOrConst,
                                safeStr(fm.getDictCode()),
                                transforms,
                                fm.getDefaultVal() != null ? fm.getDefaultVal() : "",
                                exceedLen,
                                "已确认",
                                ""
                        });
                    }
                }
            }

            // Sheet 5: 字典码表 (referenced dicts when includeDicts=true)
            if (includeDicts && project != null && !referencedDictKeysUpper.isEmpty()) {
                List<DictService.DictGroupVo> allDicts = dictService.listGroups(project.getId());
                for (DictService.DictGroupVo g : allDicts) {
                    if (g == null) continue;
                    String codeUp = g.getDictCode() != null ? g.getDictCode().trim().toUpperCase(Locale.ROOT) : "";
                    String nameUp = g.getDictName() != null ? g.getDictName().trim().toUpperCase(Locale.ROOT) : "";
                    if ((!codeUp.isEmpty() && referencedDictKeysUpper.contains(codeUp))
                            || (!nameUp.isEmpty() && referencedDictKeysUpper.contains(nameUp))) {
                        if (g.getItems() != null && !g.getItems().isEmpty()) {
                            for (MigDictItem it : g.getItems()) {
                                if (it == null) continue;
                                writeDataRow(sDicts, dr++, styles, new String[]{
                                        safeStr(g.getDictCode()),
                                        safeStr(g.getDictName()),
                                        it.getSourceVal() != null ? it.getSourceVal() : "",
                                        it.getTargetVal() != null ? it.getTargetVal() : "",
                                        !isBlank(it.getRemark()) ? it.getRemark().trim() : safeStr(g.getRemark())
                                });
                            }
                        } else {
                            writeDataRow(sDicts, dr++, styles, new String[]{
                                    safeStr(g.getDictCode()),
                                    safeStr(g.getDictName()),
                                    "", "", safeStr(g.getRemark())
                            });
                        }
                    }
                }
            }

            populateGuideSheet(sGuide, styles);

            autoFitColumns(sJobs, HEADERS_JOBS.length);
            autoFitColumns(sFields, HEADERS_FIELDS.length);
            autoFitColumns(sSources, HEADERS_SOURCES.length);
            autoFitColumns(sRules, HEADERS_RULES.length);
            autoFitColumns(sDicts, HEADERS_DICTS.length);
            autoFitColumns(sGuide, HEADERS_GUIDE.length);

            return new ExcelBinaryResult(writeWorkbookBytes(wb), "mappings_export.xlsx", jobs.size());
        } catch (IOException e) {
            throw new BizException(ErrorCode.ENGINE_ERR, "导出 Excel 映射工作簿失败: " + e.getMessage(), e);
        }
    }

    // =========================================================================
    // C. External AI Prompt & Desensitized Schema Kit
    // =========================================================================

    public ExcelAiPromptKitResult generateAiPromptKit(Long projectId, ExcelAiPromptKitReq req) {
        MigProject project = projectService.getById(projectId);
        List<String> srcTables = dedupTrimList(req != null ? req.getSourceTables() : null);
        List<String> tgtTables = dedupTrimList(req != null ? req.getTargetTables() : null);
        String scenario = (req != null && !isBlank(req.getMappingScenario()))
                ? req.getMappingScenario().trim().toUpperCase(Locale.ROOT) : "AUTO";
        boolean includeDicts = req == null || req.getIncludeDicts() == null || req.getIncludeDicts().booleanValue();
        String extraNotes = req != null ? safeStr(req.getExtraNotes()) : "";

        Map<String, TableMeta> srcMetaMap = fetchTableMetaBestEffort(
                project.getSourceDsId(), project.getSourceSchema(), srcTables);
        Map<String, TableMeta> tgtMetaMap = fetchTableMetaBestEffort(
                project.getTargetDsId(), project.getTargetSchema(), tgtTables);

        List<DictService.DictGroupVo> dicts = includeDicts
                ? dictService.listGroups(projectId)
                : Collections.<DictService.DictGroupVo>emptyList();

        // Build pure schema summary Markdown (ZERO row data)
        StringBuilder schemaMd = new StringBuilder();
        schemaMd.append("## 一、老库源表结构（仅表结构元数据，不含任何业务行数据）\n\n");
        if (srcTables.isEmpty()) {
            schemaMd.append("_（未指定老库源表）_\n\n");
        } else {
            for (String tbl : srcTables) {
                TableMeta tm = srcMetaMap.get(tbl.toUpperCase(Locale.ROOT));
                appendTableSchemaMarkdown(schemaMd, tbl, tm);
            }
        }

        schemaMd.append("## 二、新库目标表结构（仅表结构元数据）\n\n");
        if (tgtTables.isEmpty()) {
            schemaMd.append("_（未指定新库目标表）_\n\n");
        } else {
            for (String tbl : tgtTables) {
                TableMeta tm = tgtMetaMap.get(tbl.toUpperCase(Locale.ROOT));
                appendTableSchemaMarkdown(schemaMd, tbl, tm);
            }
        }

        if (includeDicts) {
            schemaMd.append("## 三、当前项目可用字典码表清单\n\n");
            if (dicts.isEmpty()) {
                schemaMd.append("_（当前项目暂无已配置字典码表；如业务需要可直接在 Sheet5「字典码表」中补充）_\n\n");
            } else {
                for (DictService.DictGroupVo g : dicts) {
                    if (g == null || isBlank(g.getDictCode())) continue;
                    schemaMd.append("- **`").append(g.getDictCode().trim()).append("`**（")
                            .append(safeStr(g.getDictName())).append("）");
                    if (!isBlank(g.getRemark())) {
                        schemaMd.append("：").append(g.getRemark().trim());
                    }
                    schemaMd.append("\n");
                    List<MigDictItem> items = g.getItems() != null ? g.getItems() : Collections.<MigDictItem>emptyList();
                    if (!items.isEmpty()) {
                        int cap = Math.min(20, items.size());
                        schemaMd.append("  - 示例映射：");
                        for (int i = 0; i < cap; i++) {
                            MigDictItem it = items.get(i);
                            if (i > 0) schemaMd.append("；");
                            schemaMd.append("`").append(it.getSourceVal() != null ? it.getSourceVal() : "")
                                    .append("` -> `").append(it.getTargetVal() != null ? it.getTargetVal() : "").append("`");
                        }
                        if (items.size() > cap) {
                            schemaMd.append(" …（共 ").append(items.size()).append(" 项）");
                        }
                        schemaMd.append("\n");
                    }
                }
                schemaMd.append("\n");
            }
        }

        // Build full ready-to-paste external AI prompt
        StringBuilder prompt = new StringBuilder();
        prompt.append("# 异构数据库表映射规则生成任务（DB Migrator 标准 5-Sheet Excel 协议）\n\n");
        prompt.append("你是一名资深数据库架构师与异构数据迁移专家。请根据下方提供的**老库源表结构**、**新库目标表结构**及**可用字典码表**，");
        prompt.append("为我精准梳理字段级迁移映射方案，并严格按照 **DB Migrator 平台标准 5-Sheet Excel (.xlsx) 格式**输出。\n\n");
        prompt.append("> **安全声明**：以下仅包含脱敏后的表结构 DDL 元数据（表名、列名、数据类型、注释），不含任何真实业务行数据。\n\n");

        prompt.append("## 目标映射场景指引\n");
        prompt.append(describeScenarioGuidance(scenario)).append("\n\n");

        prompt.append("## 标准 5-Sheet Excel 协议（严禁合并单元格、严禁修改表头列名）\n\n");
        prompt.append("### Sheet 1：`任务概览`\n");
        prompt.append("列头：`任务编号 | 任务名称 | 来源模式 | 主源表 | 主源表别名 | 全局WHERE条件 | 自定义SQL | 目标表清单 | 写入模式 | 清空目标表 | 前置依赖任务 | 备注/AI说明`\n");
        prompt.append("- `来源模式` 仅允许：`SINGLE` / `JOIN` / `UNION` / `CUSTOM_SQL`\n");
        prompt.append("- `写入模式` 仅允许：`AUTO` / `COPY` / `JDBC_BATCH` / `UPSERT` / `SKIP_DUPLICATE`\n");
        prompt.append("- `清空目标表` 仅允许：`NONE` / `TRUNCATE`\n");
        prompt.append("- `目标表清单` / `前置依赖任务` 多个时用英文逗号 `,` 分隔。\n\n");

        prompt.append("### Sheet 2：`字段映射明细`\n");
        prompt.append("列头：`任务编号 | 目标表名 | 目标字段名 | 目标字段中文名 | 目标字段类型 | 映射方式 | 来源字段 | 来源字段中文名 | 公式或常量值 | 字典码表编码 | 清洗规则 | 默认值 | 超长策略 | 核对状态 | AI推理/业务说明`\n");
        prompt.append("- `映射方式` 仅允许：`DIRECT`（直连） / `EXPR`（Aviator表达式） / `DICT`（字典翻译） / `CONST`（常量） / `SKIP`（明确不迁移，导入时忽略）\n");
        prompt.append("- `来源字段`：`SINGLE` 或 `JOIN` 模式统一写 `别名.列名`（如 `t0.CUST_NAME`、`t1.ORG_CODE`）；`UNION` 模式写 `UNION_COL` 输出列名。\n");
        prompt.append("- `清洗规则`（可英文逗号多选）：`TRIM`, `UPPER`, `LOWER`, `NULL_TO_EMPTY`, `NULL_TO_SPACE`, `NULL_TO_ZERO`, `NULL_TO_DEFAULT`, `EMPTY_TO_NULL`, `STRIP_NUL`, `REMOVE_NEWLINE`, `MASK_PHONE`, `MASK_IDCARD`, `TO_INT`, `TO_LONG`, `TO_DECIMAL`, `YUAN_TO_FEN`, `FEN_TO_YUAN`, `STRIP_TRAILING_ZERO`, `ZERO_TO_NULL`, `FORMAT_DATE(yyyy-MM-dd)`。\n");
        prompt.append("- `超长策略` 仅允许：`ERROR`（报错入脏数据） / `TRUNCATE`（自动安全截断）。\n\n");

        prompt.append("### Sheet 3：`多源表配置`（仅 `JOIN` 或 `UNION` 模式需要填写）\n");
        prompt.append("列头：`任务编号 | 配置类型 | 表名 | 别名或顺序 | 关联方式 | ON条件或分支WHERE | UNION列对齐映射`\n");
        prompt.append("- `JOIN` 行：`配置类型=JOIN`，`表名=关联表`，`别名或顺序=t1`，`关联方式=LEFT_JOIN|INNER_JOIN|RIGHT_JOIN`，`ON条件或分支WHERE=t0.ID = t1.REF_ID`。\n");
        prompt.append("- `UNION_TABLE` 行：`配置类型=UNION_TABLE`，`表名=分支表名`，`别名或顺序=1,2,...`，`ON条件或分支WHERE=可选分支WHERE`。\n");
        prompt.append("- `UNION_COL` 行：`配置类型=UNION_COL`，`表名=输出列别名`，`别名或顺序=STRING|NUMBER|DATE|BOOLEAN`（可加 `:AUTO_CAST`），`UNION列对齐映射` 按分支顺序用 ` | ` 分隔，支持 `COLUMN:原列名` / `CONST:常量值` / `NULL`。\n\n");

        prompt.append("### Sheet 4：`高级规则与变量`（按需填写）\n");
        prompt.append("列头：`任务编号 | 规则类型 | 作用对象 | 主表达式/写入条件 | 扩展配置`\n");
        prompt.append("- `CTX_VAR`：行级公共变量，作用对象写变量名（如 `newId` / `rating`），主表达式写 Aviator 公式，后续通过 `$ctx.变量名` 引用。\n");
        prompt.append("- `TARGET_RULE`：目标表高级策略，作用对象写目标表名，主表达式写路由条件（如 `t0.STATUS != '9'`），扩展配置用 `;` 分隔键值：`pkMode=KEEP_SOURCE|ALLOC_AUTO_INC|EXPR; pkCol=ID; seq=SEQ_NAME; autoSyncSeq=true; writeMode=AUTO; preClean=NONE; batchSize=5000; explode=SPLIT_STR:t0.TAGS:,:tag:true`。\n");
        prompt.append("- `ID_MAP_OUT`：沉淀新旧主键对照，作用对象写分组域名（如 `ORDER_ID`），主表达式写老主键公式，扩展配置写 `newKeyExpr=$ctx.newId`。\n\n");

        prompt.append("### Sheet 5：`字典码表`（如需新增码表则填写）\n");
        prompt.append("列头：`字典编码 | 字典名称 | 老库源值 | 新库目标值 | 说明`\n\n");

        prompt.append("## DB Migrator 平台内置 Aviator 表达式函数速查（严禁编造不存在的函数）\n");
        prompt.append("- 主键与标识：`seqNext('TARGET_TABLE')`、`snowflake()`、`uuid32()`、`uuid()`\n");
        prompt.append("- 码表与主键对照：`dict('DICT_CODE', val[, defaultVal])`、`idLookup('DOMAIN', oldKey)`\n");
        prompt.append("- 目标库只读反查（自动缓存）：`targetRow('SELECT C1, C2 FROM TGT WHERE K = ?', t0.K)`（推荐存入 `$ctx` 供多列复用）、`targetSql('SELECT C1 FROM TGT WHERE K = ?', t0.K)`、`dbLookup('TGT_TBL', 'KEY_COL', val, 'RET_COL'[, defVal])`\n");
        prompt.append("- 空值与分支：`ifNull(v, def)`、`ifBlank(v, def)`、`coalesce(a, b, ...)`、`ifElse(cond, thenVal, elseVal)`、`decode(x, k1, v1, ..., def)`、`isBlank(v)`、`isNotBlank(v)`（注意：平台空值兜底函数为 `ifNull`/`coalesce`，请勿使用 SQL `NVL` 或 `CASE WHEN`，三元判断用 `cond ? a : b`，空值判断用 `== nil` / `!= nil`）\n");
        prompt.append("- 字符串：`concat(a, b, ...)`、`trim(s)`、`upper(s)`、`lower(s)`、`substr(s, start[, len])`、`left(s, n)`、`right(s, n)`、`lpad(s, len, pad)`、`rpad(s, len, pad)`、`replace(s, old, new)`、`regexReplace(s, regex, rep)`、`splitGet(s, sep, idx[, def])`、`length(s)`、`mask(s, head, tail)`、`md5(s)`、`sha256(s)`\n");
        prompt.append("- 日期与数值：`now()`、`today()`、`formatDate(val[, 'yyyy-MM-dd HH:mm:ss'])`、`parseDate(str[, 'yyyy-MM-dd'])`、`dateAdd(dt, n, 'DAYS')`、`dateDiff(dt1, dt2, 'DAYS')`、`year(dt)`、`month(dt)`、`day(dt)`、`round(n, scale)`、`toInt(v[, def])`、`toLong(v[, def])`、`toDecimal(v[, def])`、`yuanToFen(v)`、`fenToYuan(v)`、`jsonGet(json, path[, def])`\n\n");

        prompt.append(schemaMd);

        if (!extraNotes.isEmpty()) {
            prompt.append("## 四、补充业务口径与特殊要求\n\n");
            prompt.append(extraNotes).append("\n\n");
        }

        prompt.append("## 输出要求（请严格遵守）\n");
        prompt.append("1. **目标表所有非空列（NOT NULL）必须给出明确映射**（或 `CONST` / `EXPR` / `NULL_TO_DEFAULT` 兜底），对不确定的推测请在「核对状态」标为 `待确认` 并在「AI推理/业务说明」写明依据。\n");
        prompt.append("2. 请**优先输出一段可直接运行的 Python (`openpyxl`) 脚本**，运行后自动生成包含上述 5 个标准工作表的 `.xlsx` 文件（零合并单元格、冻结首行、精确列名），同时附带简洁的 Markdown 映射对照表方便我人工复核。\n");
        prompt.append("3. 确保所有 `EXPR` 表达式语法符合 AviatorScript 规范（字符串用单引号 `'...'`，空值判断用 `!= nil`，逻辑与/或用 `&&` / `||`）。\n");

        String projCode = !isBlank(project.getProjectCode()) ? sanitizeFileToken(project.getProjectCode()) : ("project_" + projectId);
        String dateTag = LocalDate.now().format(DateTimeFormatter.BASIC_ISO_DATE);

        ExcelAiPromptKitResult result = new ExcelAiPromptKitResult();
        result.setPromptMarkdown(prompt.toString());
        result.setSchemaSummaryMarkdown(schemaMd.toString());
        result.setSourceTableCount(srcTables.size());
        result.setTargetTableCount(tgtTables.size());
        result.setDictCount(dicts.size());
        result.setSuggestedFileName("ai_mapping_prompt_" + projCode + "_" + dateTag + ".md");
        return result;
    }

    private String describeScenarioGuidance(String scenario) {
        if ("ONE_TO_ONE".equals(scenario)) {
            return "- 当前模式：**1:1 单表迁移 (`SINGLE`)**。请为每对老表→新表生成 1 条 `SINGLE` 任务，精准对齐字段并补充必要的类型清洗、字典翻译与非空兜底。";
        } else if ("N_TO_ONE_JOIN".equals(scenario)) {
            return "- 当前模式：**N:1 多表横向关联 (`JOIN`)**。请识别主表 (`t0`) 与从表 (`t1`, `t2`...)，在 Sheet 3 写明 `JOIN` 关系与 `ON` 条件，在 Sheet 2 中所有来源字段使用 `t0.COL` / `t1.COL` 格式。";
        } else if ("N_TO_ONE_UNION".equals(scenario)) {
            return "- 当前模式：**N:1 多表纵向合并 (`UNION`)**。请在 Sheet 3 用 `UNION_TABLE` 列出各分支表，用 `UNION_COL` 对齐各表同名/异名列（缺失列用 `NULL` 或 `CONST:来源标识` 补齐），在 Sheet 2 直接引用对齐后的输出列名。";
        } else if ("ONE_TO_N".equals(scenario)) {
            return "- 当前模式：**1:N 单表拆分写入多张目标表**。请在 Sheet 1 的「目标表清单」用逗号列出所有目标表，在 Sheet 4 用 `CTX_VAR` 生成共享新主键（如 `seqNext(...)`），按需配置 `TARGET_RULE` 路由条件或 `explode` 拆行，并在 Sheet 2 按目标表名分别列出各表字段映射。";
        } else if ("M_TO_N".equals(scenario)) {
            return "- 当前模式：**M:N 复杂多源多目标整合**。请综合运用 Sheet 3（`JOIN`/`UNION`）汇总源数据、Sheet 4（`CTX_VAR` / `TARGET_RULE` / `ID_MAP_OUT`）完成主键协调与分流、Sheet 2 完成全部目标表字段映射。";
        }
        return "- 当前模式：**智能识别 (`AUTO`)**。请结合所选老表与新表结构自行判断最合理的迁移模式（1:1 `SINGLE` / N:1 `JOIN` 或 `UNION` / 1:N 拆分 / M:N 整合），如存在主子表主键依赖请使用 `ID_MAP_OUT` + `idLookup` + `前置依赖任务` 串联。";
    }

    private void appendTableSchemaMarkdown(StringBuilder sb, String requestedName, TableMeta tm) {
        String displayName = (tm != null && !isBlank(tm.getTableName())) ? tm.getTableName().trim() : requestedName;
        sb.append("### 表 `").append(displayName).append("`");
        if (tm != null && !isBlank(tm.getComment())) {
            sb.append("（").append(tm.getComment().trim()).append("）");
        }
        sb.append("\n");
        if (tm == null || tm.getColumns() == null || tm.getColumns().isEmpty()) {
            sb.append("_（暂未读取到该表的列元数据，请核对表名或数据源连通性）_\n\n");
            return;
        }
        sb.append("| 列名 | 数据类型 | 可空 | 主键 | 中文注释/说明 |\n");
        sb.append("| --- | --- | --- | --- | --- |\n");
        for (ColumnMeta c : tm.getColumns()) {
            if (c == null || isBlank(c.getName())) continue;
            String colName = c.getName().trim();
            String typeStr = formatColumnNativeType(c);
            String nullable = c.isNullable() ? "YES" : "NOT NULL";
            String pk = c.isPrimaryKey() ? "PK" : "";
            String comment = safeStr(c.getComment()).replace("|", "\\|").replace("\r", " ").replace("\n", " ");
            sb.append("| `").append(colName).append("` | `").append(typeStr).append("` | ")
                    .append(nullable).append(" | ").append(pk).append(" | ").append(comment).append(" |\n");
        }
        sb.append("\n");
    }

    // =========================================================================
    // D. Parse & Live-DB Preflight Preview
    // =========================================================================

    public ExcelImportPreviewResult previewExcelImport(Long projectId, MultipartFile file) {
        MigProject project = projectService.getById(projectId);
        validateUploadedExcelFile(file);

        String fileName = !isBlank(file.getOriginalFilename()) ? file.getOriginalFilename().trim() : "upload.xlsx";
        ExcelImportPreviewResult preview = new ExcelImportPreviewResult();
        preview.setFileName(fileName);

        byte[] rawBytes;
        try {
            rawBytes = file.getBytes();
        } catch (IOException e) {
            throw new BizException(ErrorCode.INVALID_PARAM, "读取上传的 Excel 文件失败: " + e.getMessage(), e);
        }
        if (rawBytes.length == 0) {
            throw new BizException(ErrorCode.INVALID_PARAM, "上传的 Excel 文件为空");
        }
        if (rawBytes.length > MAX_UPLOAD_BYTES) {
            throw new BizException(ErrorCode.INVALID_PARAM, "Excel 文件超过 20MB 大小限制，请拆分后导入");
        }
        // Check ZIP magic bytes (PK\003\004) and pre-scan ZIP entries before XSSFWorkbook heap inflation
        if (rawBytes.length < 4 || rawBytes[0] != 0x50 || rawBytes[1] != 0x4B) {
            throw new BizException(ErrorCode.INVALID_PARAM,
                    "文件不是有效的 .xlsx（OOXML）工作簿格式，请确认文件未损坏且非旧版 .xls 格式");
        }
        preScanZipSecurity(rawBytes);

        try (InputStream in = new ByteArrayInputStream(rawBytes);
             Workbook wb = new XSSFWorkbook(in)) {
            if (wb.getNumberOfSheets() > MAX_WORKBOOK_SHEETS) {
                throw new BizException(ErrorCode.INVALID_PARAM,
                        "工作簿包含过多工作表（" + wb.getNumberOfSheets() + " > " + MAX_WORKBOOK_SHEETS + "），请使用标准 6-Sheet 模板");
            }
            DataFormatter formatter = new DataFormatter(Locale.ROOT);

            Sheet sJobs = findSheetFlexible(wb, SHEET_JOBS, Arrays.asList("任务概览", "任务清单", "jobs", "overview", "job_overview"));
            Sheet sFields = findSheetFlexible(wb, SHEET_FIELDS, Arrays.asList("字段映射明细", "字段映射", "字段明细", "fields", "field_mappings", "mappings"));
            Sheet sSources = findSheetFlexible(wb, SHEET_SOURCES, Arrays.asList("多源表配置", "多源配置", "sources", "multi_source", "joins_unions"));
            Sheet sRules = findSheetFlexible(wb, SHEET_RULES, Arrays.asList("高级规则与变量", "高级规则", "变量与规则", "rules", "advanced_rules"));
            Sheet sDicts = findSheetFlexible(wb, SHEET_DICTS, Arrays.asList("字典码表", "码表", "字典", "dicts", "dictionaries"));

            // 1. Parse Sheet 5: Dicts
            List<DictService.DictGroupVo> parsedDicts = parseDictsSheet(sDicts, formatter, preview.getGlobalIssues());
            preview.setDicts(parsedDicts);
            preview.setParsedDictCount(parsedDicts.size());

            // 2. Parse Sheet 1: Jobs
            if (sJobs == null) {
                preview.getGlobalIssues().add(issue("ERROR", SHEET_JOBS, null, null,
                        "未找到「任务概览」工作表，请先下载标准模板并保持工作表名称一致"));
                return preview;
            }
            List<ParsedJobDraft> drafts = parseJobsSheet(sJobs, formatter, project, preview.getGlobalIssues());
            if (drafts.isEmpty()) {
                preview.getGlobalIssues().add(issue("ERROR", SHEET_JOBS, null, null,
                        "「任务概览」工作表中未识别到任何有效任务行"));
                return preview;
            }

            Map<String, ParsedJobDraft> draftByCodeUpper = new LinkedHashMap<String, ParsedJobDraft>();
            for (ParsedJobDraft d : drafts) {
                String key = d.jobCode.toUpperCase(Locale.ROOT);
                if (draftByCodeUpper.containsKey(key)) {
                    d.issues.add(issue("ERROR", SHEET_JOBS, d.excelRow, "任务编号",
                            "Excel 中存在重复的任务编号「" + d.jobCode + "」"));
                } else {
                    draftByCodeUpper.put(key, d);
                }
            }
            ParsedJobDraft singleJobShorthand = drafts.size() == 1 ? drafts.get(0) : null;

            // 3. Parse Sheet 3: Multi-source configs (JOIN / UNION_TABLE / UNION_COL)
            if (sSources != null) {
                parseSourcesSheet(sSources, formatter, draftByCodeUpper, singleJobShorthand, project, preview.getGlobalIssues());
            }

            // 4. Parse Sheet 4: Advanced rules (CTX_VAR / TARGET_RULE / ID_MAP_OUT)
            if (sRules != null) {
                parseRulesSheet(sRules, formatter, draftByCodeUpper, singleJobShorthand, project, preview.getGlobalIssues());
            }

            // 5. Parse Sheet 2: Field mappings
            if (sFields == null) {
                preview.getGlobalIssues().add(issue("ERROR", SHEET_FIELDS, null, null,
                        "未找到「字段映射明细」工作表，无法读取字段级映射规则"));
            } else {
                parseFieldsSheet(sFields, formatter, draftByCodeUpper, singleJobShorthand, project, preview.getGlobalIssues());
            }

            // 6. Finalize UNION branch order BEFORE collecting referenced tables so live DB preflight inspects UNION_TABLEs too!
            Set<String> allSrcTables = new LinkedHashSet<String>();
            Set<String> allTgtTables = new LinkedHashSet<String>();
            for (ParsedJobDraft d : drafts) {
                finalizeUnionSourcesOrder(d);
                collectReferencedTables(d.dsl, allSrcTables, allTgtTables);
            }

            DbPreflightContext dbCtx = loadDbPreflightContext(project, allSrcTables, allTgtTables, preview.getGlobalIssues());

            // 7. Available dict codes (project/global dicts + Sheet 5 dicts)
            Set<String> availableDictKeysUpper = new HashSet<String>();
            try {
                availableDictKeysUpper.addAll(dictService.listDictCodesUpper(projectId));
                for (DictService.DictGroupVo g : dictService.listGroups(projectId)) {
                    if (g != null && !isBlank(g.getDictName())) {
                        availableDictKeysUpper.add(g.getDictName().trim().toUpperCase(Locale.ROOT));
                    }
                }
            } catch (Exception ignored) {
            }
            for (DictService.DictGroupVo g : parsedDicts) {
                if (g == null) continue;
                if (!isBlank(g.getDictCode())) availableDictKeysUpper.add(g.getDictCode().trim().toUpperCase(Locale.ROOT));
                if (!isBlank(g.getDictName())) availableDictKeysUpper.add(g.getDictName().trim().toUpperCase(Locale.ROOT));
            }

            // 8. Existing active jobs for conflict detection
            List<MigMappingJob> existingJobs = mappingJobService.listSummaryByProject(projectId);
            Map<String, MigMappingJob> existingByCodeUpper = new HashMap<String, MigMappingJob>();
            Map<String, MigMappingJob> existingByNameLower = new HashMap<String, MigMappingJob>();
            for (MigMappingJob ej : existingJobs) {
                if (ej == null) continue;
                if (!isBlank(ej.getJobCode())) existingByCodeUpper.put(ej.getJobCode().trim().toUpperCase(Locale.ROOT), ej);
                if (!isBlank(ej.getJobName())) existingByNameLower.put(ej.getJobName().trim().toLowerCase(Locale.ROOT), ej);
            }

            // 9. Run auto-healing & preflight checks per job (+ cross-job dependsOn & cycle checks)
            validateDependsOnAndCycles(drafts, existingJobs);

            int readyCount = 0;
            int warnCount = 0;
            int errCount = 0;

            for (int i = 0; i < drafts.size(); i++) {
                ParsedJobDraft d = drafts.get(i);
                autoHealAndValidateJob(d, dbCtx, availableDictKeysUpper);

                ExcelPreviewJobItem item = new ExcelPreviewJobItem();
                item.setIndex(i);
                item.setJobCode(d.jobCode);
                item.setJobName(d.jobName);
                item.setSourceMode(d.dsl.getSource() != null && !isBlank(d.dsl.getSource().getMode())
                        ? d.dsl.getSource().getMode().trim().toUpperCase(Locale.ROOT) : "SINGLE");
                item.setMappingType(inferMappingType(d.dsl));
                item.setSourceSummary(buildSourceSummary(d.dsl.getSource()));

                List<String> targetTableNames = new ArrayList<String>();
                int totalFields = 0;
                if (d.dsl.getTargets() != null) {
                    for (MappingJobDsl.TargetTableSpec ts : d.dsl.getTargets()) {
                        if (ts == null) continue;
                        if (!isBlank(ts.getTable())) {
                            targetTableNames.add(ts.getTable().trim());
                        }
                        if (ts.getFieldMappings() != null) {
                            totalFields += ts.getFieldMappings().size();
                        }
                    }
                }
                item.setTargetTables(targetTableNames);
                item.setFieldCount(totalFields);
                item.setSkippedFieldCount(d.skippedFieldCount);
                item.setContextVarCount(d.dsl.getContextVars() != null ? d.dsl.getContextVars().size() : 0);
                item.setDependsOn(d.dsl.getDependsOn() != null
                        ? new ArrayList<String>(d.dsl.getDependsOn()) : new ArrayList<String>());

                MigMappingJob conflictCode = existingByCodeUpper.get(d.jobCode.toUpperCase(Locale.ROOT));
                MigMappingJob conflictName = existingByNameLower.get(d.jobName.toLowerCase(Locale.ROOT));
                if (conflictCode != null || conflictName != null) {
                    item.setConflict(true);
                    if (conflictCode != null && conflictName != null && conflictCode.getId().equals(conflictName.getId())) {
                        item.setConflictReason("任务编码与名称与现有任务「" + conflictCode.getJobName() + "」一致");
                    } else if (conflictCode != null) {
                        item.setConflictReason("任务编码「" + d.jobCode + "」与现有任务「" + conflictCode.getJobName() + "」冲突");
                    } else {
                        item.setConflictReason("任务名称「" + d.jobName + "」已存在（编码 " + conflictName.getJobCode() + "）");
                    }
                }

                item.setAutoFixes(d.autoFixes);
                item.setIssues(d.issues);
                item.setDsl(d.dsl);

                boolean hasError = false;
                boolean hasWarn = false;
                for (ExcelImportIssue iss : d.issues) {
                    if ("ERROR".equalsIgnoreCase(iss.getSeverity())) {
                        hasError = true;
                    } else if ("WARN".equalsIgnoreCase(iss.getSeverity())) {
                        hasWarn = true;
                    }
                }
                if (hasError) {
                    item.setStatus("ERROR");
                    errCount++;
                } else if (hasWarn || item.isConflict()) {
                    item.setStatus("WARNING");
                    warnCount++;
                } else {
                    item.setStatus("READY");
                    readyCount++;
                }
                preview.getJobs().add(item);
            }

            preview.setTotalJobs(preview.getJobs().size());
            preview.setReadyJobs(readyCount);
            preview.setWarningJobs(warnCount);
            preview.setErrorJobs(errCount);
            return preview;
        } catch (BizException be) {
            throw be;
        } catch (Exception e) {
            log.warn("解析上传的 Excel 文件失败 ({}): {}", fileName, e.getMessage(), e);
            throw new BizException(ErrorCode.INVALID_PARAM, "解析 Excel 工作簿失败，请确认文件格式有效: " + e.getMessage(), e);
        }
    }

    private void validateUploadedExcelFile(MultipartFile file) {
        if (file == null || file.isEmpty()) {
            throw new BizException(ErrorCode.INVALID_PARAM, "请先选择要上传的 .xlsx Excel 文件");
        }
        if (file.getSize() > MAX_UPLOAD_BYTES) {
            throw new BizException(ErrorCode.INVALID_PARAM, "Excel 文件大小超过 20MB 限制");
        }
        String name = file.getOriginalFilename();
        if (!isBlank(name)) {
            String low = name.trim().toLowerCase(Locale.ROOT);
            if (low.endsWith(".xlsm")) {
                throw new BizException(ErrorCode.INVALID_PARAM, "暂不支持含宏的 .xlsm 工作簿，请另存为标准 .xlsx 后上传");
            }
            if (low.endsWith(".xls") && !low.endsWith(".xlsx")) {
                throw new BizException(ErrorCode.INVALID_PARAM, "暂仅支持 .xlsx 格式文件，请在 Excel 中另存为 .xlsx 后上传");
            }
            if (!low.endsWith(".xlsx")) {
                throw new BizException(ErrorCode.INVALID_PARAM, "文件扩展名不支持，请上传标准 .xlsx 映射表文件");
            }
        }
    }

    /**
     * Pre-scans raw OOXML ZIP archive before passing to XSSFWorkbook to prevent multi-entry zip bombs
     * and heap OOM under -Xmx2g.
     */
    private static void preScanZipSecurity(byte[] rawBytes) {
        int entryCount = 0;
        long totalUncompressed = 0L;
        byte[] buf = new byte[8192];
        try (ZipInputStream zis = new ZipInputStream(new ByteArrayInputStream(rawBytes))) {
            ZipEntry entry;
            while ((entry = zis.getNextEntry()) != null) {
                entryCount++;
                if (entryCount > MAX_ZIP_ENTRIES) {
                    throw new BizException(ErrorCode.INVALID_PARAM,
                            "Excel 压缩包内条目数超过安全上限（" + MAX_ZIP_ENTRIES + "），已拒绝解析");
                }
                String entryName = entry.getName();
                if (entryName != null && (entryName.contains("../") || entryName.contains("..\\"))) {
                    throw new BizException(ErrorCode.INVALID_PARAM, "Excel 压缩包包含非法路径条目，已拒绝解析");
                }
                long entryUncompressed = 0L;
                int n;
                while ((n = zis.read(buf)) > 0) {
                    entryUncompressed += n;
                    totalUncompressed += n;
                    if (totalUncompressed > MAX_ZIP_TOTAL_UNCOMPRESSED_BYTES) {
                        throw new BizException(ErrorCode.INVALID_PARAM,
                                "Excel 解压后总大小超过 64MB 安全上限（疑似压缩炸弹），已拒绝解析");
                    }
                }
                long compSize = entry.getCompressedSize();
                if (compSize > 0L && entryUncompressed > 1024L * 1024L
                        && ((double) compSize / (double) entryUncompressed) < 0.01d) {
                    throw new BizException(ErrorCode.INVALID_PARAM,
                            "Excel 压缩比异常（疑似 Zip 炸弹），已拒绝解析");
                }
                zis.closeEntry();
            }
        } catch (BizException be) {
            throw be;
        } catch (Exception e) {
            throw new BizException(ErrorCode.INVALID_PARAM,
                    "Excel 文件压缩结构损坏或不是有效的 .xlsx 文件: " + e.getMessage(), e);
        }
        if (entryCount == 0) {
            throw new BizException(ErrorCode.INVALID_PARAM, "文件不是有效的 .xlsx（OOXML）工作簿格式");
        }
    }

    private List<ParsedJobDraft> parseJobsSheet(Sheet sheet, DataFormatter fmt, MigProject project,
                                                List<ExcelImportIssue> globalIssues) {
        List<ParsedJobDraft> drafts = new ArrayList<ParsedJobDraft>();
        HeaderIndex hi = resolveHeaderIndex(sheet, fmt);
        if (hi == null) {
            globalIssues.add(issue("ERROR", SHEET_JOBS, 1, null, "「任务概览」缺少表头行"));
            return drafts;
        }
        int colJobCode = hi.find(Arrays.asList("任务编号", "任务编码", "jobcode", "code"), 0);
        int colJobName = hi.find(Arrays.asList("任务名称", "jobname", "name"), 1);
        int colMode = hi.find(Arrays.asList("来源模式", "源模式", "sourcemode", "mode"), 2);
        int colBaseTable = hi.find(Arrays.asList("主源表", "老表", "源表", "basetable", "sourcetable"), 3);
        int colBaseAlias = hi.find(Arrays.asList("主源表别名", "源表别名", "别名", "basealias", "alias"), 4);
        int colWhere = hi.find(Arrays.asList("全局where条件", "where条件", "过滤条件", "whereclause", "where"), 5);
        int colCustomSql = hi.find(Arrays.asList("自定义sql", "customsql", "sql"), 6);
        int colTargets = hi.find(Arrays.asList("目标表清单", "目标表", "新表", "targettables", "targets"), 7);
        int colWriteMode = hi.find(Arrays.asList("写入模式", "writemode"), 8);
        int colPreClean = hi.find(Arrays.asList("清空目标表", "写入前清空", "precleanmode", "preclean"), 9);
        int colDeps = hi.find(Arrays.asList("前置依赖任务", "前置依赖", "依赖任务", "dependson", "depends"), 10);

        if (sheet.getLastRowNum() > MAX_SHEET_ROWS) {
            globalIssues.add(issue("WARN", SHEET_JOBS, null, null,
                    "工作表「" + SHEET_JOBS + "」行数超过安全上限 " + MAX_SHEET_ROWS + "，超出部分已截断"));
        }
        int lastRow = Math.min(sheet.getLastRowNum(), MAX_SHEET_ROWS);
        int seqCounter = 1;
        for (int r = hi.headerRowIdx + 1; r <= lastRow; r++) {
            Row row = sheet.getRow(r);
            if (isRowEmpty(row, fmt, 12)) continue;
            int excelRow = r + 1;

            String jobCode = getCellText(row, colJobCode, fmt);
            String jobName = getCellText(row, colJobName, fmt);
            String rawMode = getCellText(row, colMode, fmt);
            String baseTable = getCellText(row, colBaseTable, fmt);
            String baseAlias = getCellText(row, colBaseAlias, fmt);
            String whereClause = getCellText(row, colWhere, fmt);
            String customSql = getCellText(row, colCustomSql, fmt);
            String targetsRaw = getCellText(row, colTargets, fmt);
            String rawWriteMode = getCellText(row, colWriteMode, fmt);
            String rawPreClean = getCellText(row, colPreClean, fmt);
            String depsRaw = getCellText(row, colDeps, fmt);

            if (jobCode.isEmpty() && jobName.isEmpty() && baseTable.isEmpty() && targetsRaw.isEmpty() && customSql.isEmpty()) {
                continue;
            }

            ParsedJobDraft draft = new ParsedJobDraft();
            draft.excelRow = excelRow;

            if (jobCode.isEmpty()) {
                jobCode = !baseTable.isEmpty()
                        ? ("JOB_" + sanitizeCode(baseTable))
                        : ("JOB_EXCEL_" + (seqCounter++));
                draft.autoFixes.add("第 " + excelRow + " 行未填写任务编号，已自动生成 [" + jobCode + "]");
            }
            if (jobName.isEmpty()) {
                jobName = !baseTable.isEmpty() && !targetsRaw.isEmpty()
                        ? (baseTable + " → " + targetsRaw.split("[,，]")[0].trim())
                        : jobCode;
                draft.autoFixes.add("第 " + excelRow + " 行未填写任务名称，已自动填充 [" + jobName + "]");
            }
            draft.jobCode = jobCode;
            draft.jobName = jobName;

            String mode = normalizeSourceMode(rawMode);
            if (mode == null) {
                draft.issues.add(issue("ERROR", SHEET_JOBS, excelRow, "来源模式",
                        "不支持的来源模式「" + rawMode + "」（允许: SINGLE / JOIN / UNION / CUSTOM_SQL）"));
                mode = "SINGLE";
            }
            if (baseAlias.isEmpty()) {
                baseAlias = "t0";
            }

            String writeMode = normalizeWriteMode(rawWriteMode);
            if (writeMode == null) {
                draft.issues.add(issue("WARN", SHEET_JOBS, excelRow, "写入模式",
                        "无法识别写入模式「" + rawWriteMode + "」，已回退为 AUTO"));
                writeMode = "AUTO";
            }
            String preClean = normalizePreCleanMode(rawPreClean);
            if (preClean == null) {
                draft.issues.add(issue("WARN", SHEET_JOBS, excelRow, "清空目标表",
                        "无法识别清空目标表策略「" + rawPreClean + "」，已回退为 NONE"));
                preClean = "NONE";
            }
            draft.primaryWriteMode = writeMode;
            draft.primaryPreCleanMode = preClean;

            MappingJobDsl dsl = new MappingJobDsl();
            dsl.setJobCode(jobCode);
            dsl.setJobName(jobName);
            dsl.setDependsOn(splitCsvTokens(depsRaw));

            MappingJobDsl.SourceSpec src = new MappingJobDsl.SourceSpec();
            src.setMode(mode);
            src.setWhereClause(whereClause.isEmpty() ? null : whereClause);
            src.setCustomSql(customSql.isEmpty() ? null : customSql);
            if ("SINGLE".equals(mode) || "JOIN".equals(mode) || !baseTable.isEmpty()) {
                MappingJobDsl.TableRef base = new MappingJobDsl.TableRef();
                base.setAlias(baseAlias);
                base.setSchema(project != null ? project.getSourceSchema() : null);
                base.setTable(baseTable);
                src.setBaseTable(base);
            }
            dsl.setSource(src);

            List<String> targetTables = splitCsvTokens(targetsRaw);
            int tgtSeq = 1;
            for (String tt : targetTables) {
                MappingJobDsl.TargetTableSpec ts = createDefaultTargetSpec(
                        "tgt_" + (tgtSeq++), project != null ? project.getTargetSchema() : null, tt, writeMode, preClean);
                dsl.getTargets().add(ts);
                draft.targetByNameUpper.put(tt.toUpperCase(Locale.ROOT), ts);
            }

            draft.dsl = dsl;
            drafts.add(draft);
        }
        return drafts;
    }

    private void parseSourcesSheet(Sheet sheet, DataFormatter fmt,
                                   Map<String, ParsedJobDraft> draftByCodeUpper,
                                   ParsedJobDraft singleJobShorthand,
                                   MigProject project,
                                   List<ExcelImportIssue> globalIssues) {
        HeaderIndex hi = resolveHeaderIndex(sheet, fmt);
        if (hi == null) return;

        int colJobCode = hi.find(Arrays.asList("任务编号", "任务编码", "jobcode"), 0);
        int colType = hi.find(Arrays.asList("配置类型", "类型", "configtype", "type"), 1);
        int colTable = hi.find(Arrays.asList("表名", "表名或输出列名", "table", "outputalias"), 2);
        int colAliasOrOrd = hi.find(Arrays.asList("别名或顺序", "别名", "顺序", "alias", "order"), 3);
        int colJoinType = hi.find(Arrays.asList("关联方式", "jointype"), 4);
        int colCond = hi.find(Arrays.asList("on条件或分支where", "on条件", "分支where", "on", "where"), 5);
        int colUnionCells = hi.find(Arrays.asList("union列对齐映射", "列对齐映射", "unioncells", "cells"), 6);

        if (sheet.getLastRowNum() > MAX_SHEET_ROWS) {
            globalIssues.add(issue("WARN", SHEET_SOURCES, null, null,
                    "工作表「" + SHEET_SOURCES + "」行数超过安全上限 " + MAX_SHEET_ROWS + "，超出部分已截断"));
        }
        int lastRow = Math.min(sheet.getLastRowNum(), MAX_SHEET_ROWS);
        for (int r = hi.headerRowIdx + 1; r <= lastRow; r++) {
            Row row = sheet.getRow(r);
            if (isRowEmpty(row, fmt, 7)) continue;
            int excelRow = r + 1;

            String jobCode = getCellText(row, colJobCode, fmt);
            String cfgTypeRaw = getCellText(row, colType, fmt);
            String tblOrAlias = getCellText(row, colTable, fmt);
            String aliasOrOrd = getCellText(row, colAliasOrOrd, fmt);
            String joinTypeRaw = getCellText(row, colJoinType, fmt);
            String cond = getCellText(row, colCond, fmt);
            String unionCellsRaw = getCellText(row, colUnionCells, fmt);

            if (cfgTypeRaw.isEmpty() && tblOrAlias.isEmpty()) continue;

            ParsedJobDraft draft = resolveDraftForRow(jobCode, draftByCodeUpper, singleJobShorthand);
            if (draft == null) {
                globalIssues.add(issue("WARN", SHEET_SOURCES, excelRow, "任务编号",
                        "未在「任务概览」中找到匹配的任务编号「" + jobCode + "」，该行已忽略"));
                continue;
            }

            String cfgType = cfgTypeRaw.toUpperCase(Locale.ROOT).replace(" ", "_");
            if ("JOIN".equals(cfgType)) {
                MappingJobDsl.JoinSpec j = new MappingJobDsl.JoinSpec();
                j.setSchema(project != null ? project.getSourceSchema() : null);
                j.setTable(tblOrAlias);
                j.setAlias(aliasOrOrd);
                String jt = normalizeJoinType(joinTypeRaw);
                if (jt == null) {
                    draft.issues.add(issue("WARN", SHEET_SOURCES, excelRow, "关联方式",
                            "无法识别关联方式「" + joinTypeRaw + "」，已回退为 LEFT_JOIN"));
                    jt = "LEFT_JOIN";
                }
                j.setType(jt);
                j.setOn(cond);
                draft.dsl.getSource().getJoins().add(j);
                draft.joinRowMap.put(j, Integer.valueOf(excelRow));
                if ("SINGLE".equalsIgnoreCase(draft.dsl.getSource().getMode())) {
                    draft.dsl.getSource().setMode("JOIN");
                    draft.autoFixes.add("检测到多源表 JOIN 配置，已自动将来源模式调整为 JOIN");
                }
            } else if ("UNION_TABLE".equals(cfgType)) {
                int order = parsePositiveInt(aliasOrOrd, draft.unionBranches.size() + 1);
                MappingJobDsl.UnionSourceSpec u = new MappingJobDsl.UnionSourceSpec();
                u.setSchema(project != null ? project.getSourceSchema() : null);
                u.setTable(tblOrAlias);
                u.setWhereClause(cond.isEmpty() ? null : cond);
                draft.unionBranches.add(new OrderedUnionBranch(order, excelRow, u));
                if ("SINGLE".equalsIgnoreCase(draft.dsl.getSource().getMode())) {
                    draft.dsl.getSource().setMode("UNION");
                    draft.autoFixes.add("检测到 UNION_TABLE 配置，已自动将来源模式调整为 UNION");
                }
            } else if ("UNION_COL".equals(cfgType)) {
                MappingJobDsl.UnionColumnSpec uc = new MappingJobDsl.UnionColumnSpec();
                uc.setOutputAlias(tblOrAlias);
                String typeSpec = aliasOrOrd.isEmpty() ? "STRING" : aliasOrOrd.toUpperCase(Locale.ROOT);
                boolean autoCast = false;
                if (typeSpec.contains(":")) {
                    String[] parts = typeSpec.split(":");
                    typeSpec = parts[0].trim();
                    for (int pi = 1; pi < parts.length; pi++) {
                        if ("AUTO_CAST".equalsIgnoreCase(parts[pi].trim()) || "AUTOCAST".equalsIgnoreCase(parts[pi].trim())) {
                            autoCast = true;
                        }
                    }
                }
                uc.setCanonicalType(typeSpec.isEmpty() ? "STRING" : typeSpec);
                uc.setAutoCast(autoCast);
                uc.setCells(parseUnionCells(unionCellsRaw));
                draft.dsl.getSource().getUnionColumns().add(uc);
                draft.unionColRowMap.put(uc, Integer.valueOf(excelRow));
            } else {
                draft.issues.add(issue("ERROR", SHEET_SOURCES, excelRow, "配置类型",
                        "不支持的配置类型「" + cfgTypeRaw + "」（允许: JOIN / UNION_TABLE / UNION_COL）"));
            }
        }
    }

    private void parseRulesSheet(Sheet sheet, DataFormatter fmt,
                                 Map<String, ParsedJobDraft> draftByCodeUpper,
                                 ParsedJobDraft singleJobShorthand,
                                 MigProject project,
                                 List<ExcelImportIssue> globalIssues) {
        HeaderIndex hi = resolveHeaderIndex(sheet, fmt);
        if (hi == null) return;

        int colJobCode = hi.find(Arrays.asList("任务编号", "任务编码", "jobcode"), 0);
        int colType = hi.find(Arrays.asList("规则类型", "类型", "ruletype", "type"), 1);
        int colTarget = hi.find(Arrays.asList("作用对象", "变量名或目标表", "对象", "target", "name"), 2);
        int colExpr = hi.find(Arrays.asList("主表达式/写入条件", "主表达式", "写入条件", "表达式", "expr", "condition"), 3);
        int colExt = hi.find(Arrays.asList("扩展配置", "扩展参数", "ext", "config"), 4);

        if (sheet.getLastRowNum() > MAX_SHEET_ROWS) {
            globalIssues.add(issue("WARN", SHEET_RULES, null, null,
                    "工作表「" + SHEET_RULES + "」行数超过安全上限 " + MAX_SHEET_ROWS + "，超出部分已截断"));
        }
        int lastRow = Math.min(sheet.getLastRowNum(), MAX_SHEET_ROWS);
        for (int r = hi.headerRowIdx + 1; r <= lastRow; r++) {
            Row row = sheet.getRow(r);
            if (isRowEmpty(row, fmt, 5)) continue;
            int excelRow = r + 1;

            String jobCode = getCellText(row, colJobCode, fmt);
            String ruleTypeRaw = getCellText(row, colType, fmt);
            String targetObj = getCellText(row, colTarget, fmt);
            String mainExpr = getCellText(row, colExpr, fmt);
            String extCfg = getCellText(row, colExt, fmt);

            if (ruleTypeRaw.isEmpty() && targetObj.isEmpty() && mainExpr.isEmpty()) continue;

            ParsedJobDraft draft = resolveDraftForRow(jobCode, draftByCodeUpper, singleJobShorthand);
            if (draft == null) {
                globalIssues.add(issue("WARN", SHEET_RULES, excelRow, "任务编号",
                        "未在「任务概览」中找到匹配的任务编号「" + jobCode + "」，该规则行已忽略"));
                continue;
            }

            String ruleType = ruleTypeRaw.toUpperCase(Locale.ROOT).replace(" ", "_");
            if ("CTX_VAR".equals(ruleType) || "CONTEXT_VAR".equals(ruleType)) {
                String varName = targetObj;
                if (varName.startsWith("$ctx.")) {
                    varName = varName.substring(5).trim();
                } else if (varName.startsWith("ctx.")) {
                    varName = varName.substring(4).trim();
                }
                MappingJobDsl.ContextVarSpec cv = new MappingJobDsl.ContextVarSpec();
                cv.setName(varName);
                cv.setExpr(mainExpr);
                draft.dsl.getContextVars().add(cv);
                draft.ctxVarRowMap.put(cv, Integer.valueOf(excelRow));
            } else if ("TARGET_RULE".equals(ruleType)) {
                String tblName = targetObj;
                if (tblName.isEmpty() && draft.dsl.getTargets().size() == 1) {
                    tblName = draft.dsl.getTargets().get(0).getTable();
                }
                if (tblName.isEmpty()) {
                    draft.issues.add(issue("ERROR", SHEET_RULES, excelRow, "作用对象",
                            "TARGET_RULE 缺少目标表名"));
                    continue;
                }
                MappingJobDsl.TargetTableSpec ts = getOrCreateTargetSpec(draft, tblName, project);
                if (!mainExpr.isEmpty()) {
                    ts.setRouteCondition(mainExpr);
                }
                draft.targetRuleRowMap.put(ts, Integer.valueOf(excelRow));
                if (!extCfg.isEmpty()) {
                    applyTargetRuleExtConfig(ts, extCfg, excelRow, draft.issues);
                }
            } else if ("ID_MAP_OUT".equals(ruleType) || "ID_MAPPING_OUT".equals(ruleType)) {
                MappingJobDsl.IdMappingOutputSpec idOut = new MappingJobDsl.IdMappingOutputSpec();
                idOut.setEnabled(true);
                idOut.setDomain(targetObj);
                idOut.setOldKeyExpr(mainExpr);
                Map<String, String> kv = parseKvConfig(extCfg);
                String newKey = firstNonBlank(kv.get("newkeyexpr"), kv.get("newkey"), kv.get("new_key_expr"));
                if (isBlank(newKey) && !extCfg.isEmpty() && !extCfg.contains("=")) {
                    newKey = extCfg;
                }
                idOut.setNewKeyExpr(newKey);
                draft.dsl.setIdMappingOutput(idOut);
                draft.idMapRow = Integer.valueOf(excelRow);
            } else {
                draft.issues.add(issue("WARN", SHEET_RULES, excelRow, "规则类型",
                        "不支持的规则类型「" + ruleTypeRaw + "」（支持: CTX_VAR / TARGET_RULE / ID_MAP_OUT），已忽略"));
            }
        }
    }

    private void parseFieldsSheet(Sheet sheet, DataFormatter fmt,
                                  Map<String, ParsedJobDraft> draftByCodeUpper,
                                  ParsedJobDraft singleJobShorthand,
                                  MigProject project,
                                  List<ExcelImportIssue> globalIssues) {
        HeaderIndex hi = resolveHeaderIndex(sheet, fmt);
        if (hi == null) {
            globalIssues.add(issue("ERROR", SHEET_FIELDS, 1, null, "「字段映射明细」缺少表头行"));
            return;
        }

        int colJobCode = hi.find(Arrays.asList("任务编号", "任务编码", "jobcode"), 0);
        int colTgtTable = hi.find(Arrays.asList("目标表名", "目标表", "新表", "targettable"), 1);
        int colTgtCol = hi.find(Arrays.asList("目标字段名", "目标列", "目标字段", "新表字段", "targetcol", "targetcolumn"), 2);
        int colMode = hi.find(Arrays.asList("映射方式", "映射模式", "mode", "mappingmode"), 5);
        int colSrcCol = hi.find(Arrays.asList("来源字段", "来源列", "老表字段", "源字段", "sourcecol", "sourcecolumn"), 6);
        int colExprOrConst = hi.find(Arrays.asList("公式或常量值", "表达式或常量", "表达式", "公式", "常量值", "expr", "constval"), 8);
        int colDict = hi.find(Arrays.asList("字典码表编码", "字典编码", "码表编码", "dictcode", "dict"), 9);
        int colTransforms = hi.find(Arrays.asList("清洗规则", "转换规则", "transforms", "transform"), 10);
        int colDefault = hi.find(Arrays.asList("默认值", "缺省值", "defaultval", "default"), 11);
        int colExceed = hi.find(Arrays.asList("超长策略", "超长处理", "onexceedlen", "exceedlen"), 12);

        if (sheet.getLastRowNum() > MAX_SHEET_ROWS) {
            globalIssues.add(issue("WARN", SHEET_FIELDS, null, null,
                    "工作表「" + SHEET_FIELDS + "」行数超过安全上限 " + MAX_SHEET_ROWS + "，超出部分已截断"));
        }
        int lastRow = Math.min(sheet.getLastRowNum(), MAX_SHEET_ROWS);
        for (int r = hi.headerRowIdx + 1; r <= lastRow; r++) {
            Row row = sheet.getRow(r);
            if (isRowEmpty(row, fmt, 15)) continue;
            int excelRow = r + 1;

            String jobCode = getCellText(row, colJobCode, fmt);
            String tgtTable = getCellText(row, colTgtTable, fmt);
            String tgtCol = getCellText(row, colTgtCol, fmt);
            String rawMode = getCellText(row, colMode, fmt);
            String srcCol = getCellText(row, colSrcCol, fmt);
            String exprOrConstTrimmed = getCellText(row, colExprOrConst, fmt);
            String exprOrConstRaw = getCellRawText(row, colExprOrConst, fmt);
            String dictCode = getCellText(row, colDict, fmt);
            String transformsRaw = getCellText(row, colTransforms, fmt);
            String defaultValRaw = getCellRawText(row, colDefault, fmt);
            String rawExceed = getCellText(row, colExceed, fmt);

            if (tgtCol.isEmpty() && srcCol.isEmpty() && exprOrConstTrimmed.isEmpty() && rawMode.isEmpty()) {
                continue;
            }

            ParsedJobDraft draft = resolveDraftForRow(jobCode, draftByCodeUpper, singleJobShorthand);
            if (draft == null) {
                globalIssues.add(issue("WARN", SHEET_FIELDS, excelRow, "任务编号",
                        "未在「任务概览」中找到匹配的任务编号「" + jobCode + "」，该字段映射行已忽略"));
                continue;
            }

            String mode = normalizeFieldMode(rawMode, srcCol, exprOrConstTrimmed, dictCode);
            if ("SKIP".equals(mode)) {
                draft.skippedFieldCount++;
                continue;
            }
            if (mode == null) {
                draft.issues.add(issue("ERROR", SHEET_FIELDS, excelRow, "映射方式",
                        "不支持的映射方式「" + rawMode + "」（允许: DIRECT / EXPR / DICT / CONST / SKIP）"));
                mode = "DIRECT";
            }

            if (tgtTable.isEmpty()) {
                if (draft.dsl.getTargets().size() == 1 && !isBlank(draft.dsl.getTargets().get(0).getTable())) {
                    tgtTable = draft.dsl.getTargets().get(0).getTable().trim();
                } else {
                    draft.issues.add(issue("ERROR", SHEET_FIELDS, excelRow, "目标表名",
                            "多目标表任务必须明确填写目标表名（字段「" + tgtCol + "」）"));
                    continue;
                }
            }

            boolean existedBefore = draft.targetByNameUpper.containsKey(tgtTable.toUpperCase(Locale.ROOT));
            MappingJobDsl.TargetTableSpec ts = getOrCreateTargetSpec(draft, tgtTable, project);
            if (!existedBefore) {
                draft.autoFixes.add("目标表 [" + tgtTable + "] 未在任务概览列出，已根据字段明细自动补充");
            }

            MappingJobDsl.FieldMappingSpec fm = new MappingJobDsl.FieldMappingSpec();
            fm.setTargetCol(tgtCol);
            fm.setMode(mode);
            if ("DIRECT".equals(mode) || "DICT".equals(mode)) {
                fm.setSourceCol(srcCol);
            }
            if ("DICT".equals(mode)) {
                fm.setDictCode(dictCode);
            } else if ("EXPR".equals(mode)) {
                fm.setExpr(exprOrConstTrimmed);
                if (!srcCol.isEmpty()) {
                    fm.setSourceCol(srcCol);
                }
            } else if ("CONST".equals(mode)) {
                // Preserve intentional whitespace (e.g. single space " ") in CONST values
                fm.setConstVal(exprOrConstRaw);
            }
            if (!transformsRaw.isEmpty()) {
                fm.setTransforms(splitTransforms(transformsRaw));
            }
            if (!defaultValRaw.isEmpty()) {
                fm.setDefaultVal(defaultValRaw);
            }
            String exceed = normalizeExceedLen(rawExceed);
            if (exceed == null) {
                draft.issues.add(issue("WARN", SHEET_FIELDS, excelRow, "超长策略",
                        "无法识别超长策略「" + rawExceed + "」，已回退为 ERROR"));
                exceed = "ERROR";
            }
            fm.setOnExceedLen(exceed);

            ts.getFieldMappings().add(fm);
            draft.fieldRowMap.put(fm, Integer.valueOf(excelRow));
        }
    }

    private List<DictService.DictGroupVo> parseDictsSheet(Sheet sheet, DataFormatter fmt,
                                                          List<ExcelImportIssue> globalIssues) {
        List<DictService.DictGroupVo> out = new ArrayList<DictService.DictGroupVo>();
        if (sheet == null) return out;

        HeaderIndex hi = resolveHeaderIndex(sheet, fmt);
        if (hi == null) return out;

        int colCode = hi.find(Arrays.asList("字典编码", "码表编码", "dictcode", "code"), 0);
        int colName = hi.find(Arrays.asList("字典名称", "码表名称", "dictname", "name"), 1);
        int colSrcVal = hi.find(Arrays.asList("老库源值", "源值", "原值", "sourceval", "oldval"), 2);
        int colTgtVal = hi.find(Arrays.asList("新库目标值", "目标值", "新值", "targetval", "newval"), 3);
        int colRemark = hi.find(Arrays.asList("说明", "备注", "remark", "desc"), 4);

        Map<String, DictService.DictGroupVo> byCodeUpper = new LinkedHashMap<String, DictService.DictGroupVo>();
        Map<String, Set<String>> seenSrcByCodeUpper = new HashMap<String, Set<String>>();

        if (sheet.getLastRowNum() > MAX_SHEET_ROWS) {
            globalIssues.add(issue("WARN", SHEET_DICTS, null, null,
                    "工作表「" + SHEET_DICTS + "」行数超过安全上限 " + MAX_SHEET_ROWS + "，超出部分已截断"));
        }
        int lastRow = Math.min(sheet.getLastRowNum(), MAX_SHEET_ROWS);
        for (int r = hi.headerRowIdx + 1; r <= lastRow; r++) {
            Row row = sheet.getRow(r);
            if (isRowEmpty(row, fmt, 5)) continue;
            int excelRow = r + 1;

            String code = getCellText(row, colCode, fmt);
            String name = getCellText(row, colName, fmt);
            String srcVal = getCellText(row, colSrcVal, fmt);
            String tgtVal = getCellText(row, colTgtVal, fmt);
            String remark = getCellText(row, colRemark, fmt);

            if (code.isEmpty()) {
                if (!srcVal.isEmpty() || !tgtVal.isEmpty()) {
                    globalIssues.add(issue("WARN", SHEET_DICTS, excelRow, "字典编码",
                            "字典明细行缺少字典编码，已跳过"));
                }
                continue;
            }
            String key = code.toUpperCase(Locale.ROOT);
            boolean isGroupOnlyMetaRow = srcVal.isEmpty() && tgtVal.isEmpty();
            DictService.DictGroupVo group = byCodeUpper.get(key);
            if (group == null) {
                group = new DictService.DictGroupVo();
                group.setDictCode(code);
                group.setDictName(!name.isEmpty() ? name : code);
                // Only set group-level remark from group-meta rows (do not copy an item's remark onto the group)
                group.setRemark(isGroupOnlyMetaRow && !remark.isEmpty() ? remark : null);
                byCodeUpper.put(key, group);
                seenSrcByCodeUpper.put(key, new HashSet<String>());
            } else {
                if (!name.isEmpty() && group.getDictCode().equals(group.getDictName())) {
                    group.setDictName(name);
                }
                if (isGroupOnlyMetaRow && !remark.isEmpty() && isBlank(group.getRemark())) {
                    group.setRemark(remark);
                }
            }

            if (!srcVal.isEmpty() || !tgtVal.isEmpty()) {
                Set<String> seenSrc = seenSrcByCodeUpper.get(key);
                if (seenSrc.add(srcVal)) {
                    MigDictItem it = new MigDictItem();
                    it.setSourceVal(srcVal);
                    it.setTargetVal(tgtVal);
                    it.setSortOrder(group.getItems().size());
                    it.setRemark(remark.isEmpty() ? null : remark);
                    group.getItems().add(it);
                }
            }
        }
        out.addAll(byCodeUpper.values());
        return out;
    }

    private void finalizeUnionSourcesOrder(ParsedJobDraft d) {
        if (!d.unionBranches.isEmpty()) {
            Collections.sort(d.unionBranches, new Comparator<OrderedUnionBranch>() {
                @Override
                public int compare(OrderedUnionBranch a, OrderedUnionBranch b) {
                    int c = Integer.compare(a.order, b.order);
                    return c != 0 ? c : Integer.compare(a.excelRow, b.excelRow);
                }
            });
            List<MappingJobDsl.UnionSourceSpec> sorted = new ArrayList<MappingJobDsl.UnionSourceSpec>(d.unionBranches.size());
            for (OrderedUnionBranch b : d.unionBranches) {
                sorted.add(b.spec);
                d.unionBranchRowMap.put(b.spec, Integer.valueOf(b.excelRow));
            }
            d.dsl.getSource().setUnionSources(sorted);
        }
    }

    private DbPreflightContext loadDbPreflightContext(MigProject project,
                                                      Set<String> srcTables,
                                                      Set<String> tgtTables,
                                                      List<ExcelImportIssue> globalIssues) {
        DbPreflightContext ctx = new DbPreflightContext();
        if (project == null) {
            return ctx;
        }
        if (project.getSourceDsId() != null) {
            try {
                List<TableSummary> list = metadataService.listTables(project.getSourceDsId(), project.getSourceSchema());
                ctx.sourceReachable = true;
                if (list != null) {
                    for (TableSummary ts : list) {
                        if (ts != null && !isBlank(ts.getTableName())) {
                            ctx.sourceTableRealNameByUpper.put(ts.getTableName().trim().toUpperCase(Locale.ROOT), ts.getTableName().trim());
                        }
                    }
                }
                if (!srcTables.isEmpty()) {
                    List<String> resolvedNames = new ArrayList<String>();
                    for (String t : srcTables) {
                        String real = ctx.sourceTableRealNameByUpper.get(t.toUpperCase(Locale.ROOT));
                        resolvedNames.add(real != null ? real : t);
                    }
                    Map<String, TableMeta> batch = metadataService.inspectTablesBatch(
                            project.getSourceDsId(), project.getSourceSchema(), resolvedNames);
                    if (batch != null) {
                        for (TableMeta tm : batch.values()) {
                            if (tm != null && !isBlank(tm.getTableName())) {
                                ctx.sourceMetaByUpper.put(tm.getTableName().trim().toUpperCase(Locale.ROOT), tm);
                                ctx.sourceTableRealNameByUpper.put(tm.getTableName().trim().toUpperCase(Locale.ROOT), tm.getTableName().trim());
                            }
                        }
                    }
                }
            } catch (Exception e) {
                ctx.sourceReachable = false;
                globalIssues.add(issue("WARN", SHEET_JOBS, null, null,
                        "源库元数据暂不可达（" + safeShortMsg(e.getMessage()) + "），已跳过源表与源字段在线核验"));
            }
        }
        if (project.getTargetDsId() != null) {
            try {
                List<TableSummary> list = metadataService.listTables(project.getTargetDsId(), project.getTargetSchema());
                ctx.targetReachable = true;
                if (list != null) {
                    for (TableSummary ts : list) {
                        if (ts != null && !isBlank(ts.getTableName())) {
                            ctx.targetTableRealNameByUpper.put(ts.getTableName().trim().toUpperCase(Locale.ROOT), ts.getTableName().trim());
                        }
                    }
                }
                if (!tgtTables.isEmpty()) {
                    List<String> resolvedNames = new ArrayList<String>();
                    for (String t : tgtTables) {
                        String real = ctx.targetTableRealNameByUpper.get(t.toUpperCase(Locale.ROOT));
                        resolvedNames.add(real != null ? real : t);
                    }
                    Map<String, TableMeta> batch = metadataService.inspectTablesBatch(
                            project.getTargetDsId(), project.getTargetSchema(), resolvedNames);
                    if (batch != null) {
                        for (TableMeta tm : batch.values()) {
                            if (tm != null && !isBlank(tm.getTableName())) {
                                ctx.targetMetaByUpper.put(tm.getTableName().trim().toUpperCase(Locale.ROOT), tm);
                                ctx.targetTableRealNameByUpper.put(tm.getTableName().trim().toUpperCase(Locale.ROOT), tm.getTableName().trim());
                            }
                        }
                    }
                }
            } catch (Exception e) {
                ctx.targetReachable = false;
                globalIssues.add(issue("WARN", SHEET_JOBS, null, null,
                        "目标库元数据暂不可达（" + safeShortMsg(e.getMessage()) + "），已跳过目标表与目标字段在线核验"));
            }
        }
        return ctx;
    }

    private void validateDependsOnAndCycles(List<ParsedJobDraft> drafts, List<MigMappingJob> existingJobs) {
        if (drafts == null || drafts.isEmpty()) return;
        Set<String> knownCodesUpper = new HashSet<String>();
        Map<String, List<String>> adjUpper = new HashMap<String, List<String>>();
        if (existingJobs != null) {
            for (MigMappingJob ej : existingJobs) {
                if (ej == null || isBlank(ej.getJobCode())) continue;
                String cu = ej.getJobCode().trim().toUpperCase(Locale.ROOT);
                knownCodesUpper.add(cu);
                if (!isBlank(ej.getDependsOnJson())) {
                    try {
                        List<String> deps = objectMapper.readValue(ej.getDependsOnJson(),
                                objectMapper.getTypeFactory().constructCollectionType(List.class, String.class));
                        if (deps != null) {
                            List<String> depUppers = new ArrayList<String>();
                            for (String dep : deps) {
                                if (!isBlank(dep)) depUppers.add(dep.trim().toUpperCase(Locale.ROOT));
                            }
                            adjUpper.put(cu, depUppers);
                        }
                    } catch (Exception ignored) {
                    }
                }
            }
        }
        Map<String, ParsedJobDraft> draftByUpper = new LinkedHashMap<String, ParsedJobDraft>();
        for (ParsedJobDraft d : drafts) {
            String cu = d.jobCode.toUpperCase(Locale.ROOT);
            knownCodesUpper.add(cu);
            draftByUpper.put(cu, d);
            List<String> depUppers = new ArrayList<String>();
            if (d.dsl != null && d.dsl.getDependsOn() != null) {
                for (String dep : d.dsl.getDependsOn()) {
                    if (!isBlank(dep)) depUppers.add(dep.trim().toUpperCase(Locale.ROOT));
                }
            }
            adjUpper.put(cu, depUppers);
        }

        // Self-dep & missing upstream warnings
        for (ParsedJobDraft d : drafts) {
            if (d.dsl == null || d.dsl.getDependsOn() == null) continue;
            for (String dep : d.dsl.getDependsOn()) {
                if (isBlank(dep)) continue;
                String depTrim = dep.trim();
                if (depTrim.equalsIgnoreCase(d.jobCode)) {
                    d.issues.add(issue("WARN", SHEET_JOBS, d.excelRow, "前置依赖任务",
                            "任务「" + d.jobCode + "」不能依赖自身，提交时将自动忽略自依赖"));
                } else if (!knownCodesUpper.contains(depTrim.toUpperCase(Locale.ROOT))) {
                    d.issues.add(issue("WARN", SHEET_JOBS, d.excelRow, "前置依赖任务",
                            "前置依赖任务「" + depTrim + "」在当前项目及本次导入清单中均不存在"));
                }
            }
        }

        // Detect dependency cycles involving any parsed Excel job (3-color DFS)
        for (Map.Entry<String, ParsedJobDraft> entry : draftByUpper.entrySet()) {
            String start = entry.getKey();
            ParsedJobDraft draft = entry.getValue();
            List<String> cycle = findCycleFrom(start, adjUpper);
            if (cycle != null) {
                draft.issues.add(issue("ERROR", SHEET_JOBS, draft.excelRow, "前置依赖任务",
                        "检测到循环依赖（" + joinStrings(cycle, " → ") + "），请调整前置依赖任务"));
            }
        }
    }

    private static List<String> findCycleFrom(String startUpper, Map<String, List<String>> adjUpper) {
        Set<String> visited = new HashSet<String>();
        List<String> stack = new ArrayList<String>();
        Set<String> inStack = new HashSet<String>();
        return dfsFindCycle(startUpper, startUpper, adjUpper, visited, stack, inStack);
    }

    private static List<String> dfsFindCycle(String targetStart, String cur,
                                             Map<String, List<String>> adjUpper,
                                             Set<String> visited,
                                             List<String> stack,
                                             Set<String> inStack) {
        stack.add(cur);
        inStack.add(cur);
        List<String> nexts = adjUpper.get(cur);
        if (nexts != null) {
            for (String nxt : nexts) {
                if (nxt.equals(cur)) continue; // self-dep already warned separately
                if (nxt.equals(targetStart)) {
                    List<String> cycle = new ArrayList<String>(stack);
                    cycle.add(targetStart);
                    return cycle;
                }
                if (!visited.contains(nxt) && !inStack.contains(nxt)) {
                    List<String> hit = dfsFindCycle(targetStart, nxt, adjUpper, visited, stack, inStack);
                    if (hit != null) return hit;
                }
            }
        }
        inStack.remove(cur);
        stack.remove(stack.size() - 1);
        visited.add(cur);
        return null;
    }

    private void autoHealAndValidateJob(ParsedJobDraft d, DbPreflightContext dbCtx, Set<String> availableDictKeysUpper) {
        MappingJobDsl dsl = d.dsl;
        MappingJobDsl.SourceSpec src = dsl.getSource();
        String srcMode = src != null && !isBlank(src.getMode()) ? src.getMode().trim().toUpperCase(Locale.ROOT) : "SINGLE";

        // aliasLower -> TableMeta (for SINGLE / JOIN column validation & auto-healing)
        Map<String, TableMeta> aliasToMeta = new LinkedHashMap<String, TableMeta>();
        Map<String, String> aliasLowerToReal = new LinkedHashMap<String, String>();
        Set<String> unionOutputColsLower = new HashSet<String>();
        Map<String, String> unionOutputColRealByLower = new HashMap<String, String>();

        // 0. Global WHERE read-only SQL check
        if (src != null && !isBlank(src.getWhereClause())) {
            String sqlErr = validateReadOnlySqlFragmentSafe(src.getWhereClause(), "全局WHERE条件");
            if (sqlErr != null) {
                d.issues.add(issue("ERROR", SHEET_JOBS, d.excelRow, "全局WHERE条件", sqlErr));
            }
        }

        // 1. Validate source tables & align casing
        if ("SINGLE".equals(srcMode) || "JOIN".equals(srcMode)) {
            if (src.getBaseTable() == null || isBlank(src.getBaseTable().getTable())) {
                d.issues.add(issue("ERROR", SHEET_JOBS, d.excelRow, "主源表", "请填写主源表名称"));
            } else {
                String baseAlias = !isBlank(src.getBaseTable().getAlias()) ? src.getBaseTable().getAlias().trim() : "t0";
                src.getBaseTable().setAlias(baseAlias);
                if ("JOIN".equals(srcMode) && !IDENTIFIER_PATTERN.matcher(baseAlias).matches()) {
                    d.issues.add(issue("ERROR", SHEET_JOBS, d.excelRow, "主源表别名",
                            "主源表别名「" + baseAlias + "」不合法（仅支持字母/数字/下划线且不能以数字开头）"));
                }
                aliasLowerToReal.put(baseAlias.toLowerCase(Locale.ROOT), baseAlias);

                String rawBaseTbl = src.getBaseTable().getTable().trim();
                String realBaseTbl = dbCtx.sourceTableRealNameByUpper.get(rawBaseTbl.toUpperCase(Locale.ROOT));
                if (realBaseTbl != null) {
                    if (!realBaseTbl.equals(rawBaseTbl)) {
                        src.getBaseTable().setTable(realBaseTbl);
                        d.autoFixes.add("主源表大小写已自动对齐: " + rawBaseTbl + " -> " + realBaseTbl);
                    }
                    TableMeta bm = dbCtx.sourceMetaByUpper.get(realBaseTbl.toUpperCase(Locale.ROOT));
                    if (bm != null) {
                        aliasToMeta.put(baseAlias.toLowerCase(Locale.ROOT), bm);
                        if (bm.getPrimaryKeys() != null && !bm.getPrimaryKeys().isEmpty()) {
                            src.getBaseTable().setPkColumns(new ArrayList<String>(bm.getPrimaryKeys()));
                        }
                    }
                } else if (dbCtx.sourceReachable) {
                    d.issues.add(issue("ERROR", SHEET_JOBS, d.excelRow, "主源表",
                            "源库中未找到主源表「" + rawBaseTbl + "」"));
                }
            }

            if ("JOIN".equals(srcMode)) {
                List<MappingJobDsl.JoinSpec> joins = src.getJoins();
                if (joins == null || joins.isEmpty()) {
                    d.issues.add(issue("ERROR", SHEET_JOBS, d.excelRow, "来源模式",
                            "来源模式为 JOIN，但在「多源表配置」中未配置任何 JOIN 关联表"));
                } else {
                    for (int ji = 0; ji < joins.size(); ji++) {
                        MappingJobDsl.JoinSpec j = joins.get(ji);
                        Integer jRow = d.joinRowMap.get(j);
                        if (isBlank(j.getTable())) {
                            d.issues.add(issue("ERROR", SHEET_SOURCES, jRow, "表名", "第 " + (ji + 1) + " 张 JOIN 表缺少表名"));
                            continue;
                        }
                        String jAlias = safeStr(j.getAlias());
                        if (jAlias.isEmpty() || !IDENTIFIER_PATTERN.matcher(jAlias).matches()) {
                            d.issues.add(issue("ERROR", SHEET_SOURCES, jRow, "别名或顺序",
                                    "关联表「" + j.getTable() + "」别名「" + jAlias + "」不合法"));
                        } else if (aliasLowerToReal.containsKey(jAlias.toLowerCase(Locale.ROOT))) {
                            d.issues.add(issue("ERROR", SHEET_SOURCES, jRow, "别名或顺序",
                                    "关联表别名「" + jAlias + "」重复"));
                        } else {
                            aliasLowerToReal.put(jAlias.toLowerCase(Locale.ROOT), jAlias);
                        }
                        if (isBlank(j.getOn())) {
                            d.issues.add(issue("ERROR", SHEET_SOURCES, jRow, "ON条件或分支WHERE",
                                    "关联表「" + j.getTable() + "」缺少 ON 关联条件"));
                        } else {
                            String onErr = validateReadOnlySqlFragmentSafe(j.getOn(), "JOIN ON条件");
                            if (onErr != null) {
                                d.issues.add(issue("ERROR", SHEET_SOURCES, jRow, "ON条件或分支WHERE", onErr));
                            }
                        }
                        String rawJTbl = j.getTable().trim();
                        String realJTbl = dbCtx.sourceTableRealNameByUpper.get(rawJTbl.toUpperCase(Locale.ROOT));
                        if (realJTbl != null) {
                            if (!realJTbl.equals(rawJTbl)) {
                                j.setTable(realJTbl);
                                d.autoFixes.add("关联表大小写已自动对齐: " + rawJTbl + " -> " + realJTbl);
                            }
                            TableMeta jm = dbCtx.sourceMetaByUpper.get(realJTbl.toUpperCase(Locale.ROOT));
                            if (jm != null && !jAlias.isEmpty()) {
                                aliasToMeta.put(jAlias.toLowerCase(Locale.ROOT), jm);
                            }
                        } else if (dbCtx.sourceReachable) {
                            d.issues.add(issue("ERROR", SHEET_SOURCES, jRow, "表名",
                                    "源库中未找到关联表「" + rawJTbl + "」"));
                        }
                    }
                }
            }
        } else if ("UNION".equals(srcMode)) {
            List<MappingJobDsl.UnionSourceSpec> unions = src.getUnionSources();
            List<TableMeta> unionBranchMetas = new ArrayList<TableMeta>();
            if (unions == null || unions.size() < 2) {
                d.issues.add(issue("ERROR", SHEET_JOBS, d.excelRow, "来源模式",
                        "UNION 模式至少需要在「多源表配置」中配置 2 条 UNION_TABLE 分支表"));
            } else {
                for (MappingJobDsl.UnionSourceSpec u : unions) {
                    Integer uRow = d.unionBranchRowMap.get(u);
                    if (!isBlank(u.getWhereClause())) {
                        String uwErr = validateReadOnlySqlFragmentSafe(u.getWhereClause(), "UNION 分支WHERE");
                        if (uwErr != null) {
                            d.issues.add(issue("ERROR", SHEET_SOURCES, uRow, "ON条件或分支WHERE", uwErr));
                        }
                    }
                    if (isBlank(u.getTable())) {
                        d.issues.add(issue("ERROR", SHEET_SOURCES, uRow, "表名", "UNION_TABLE 缺少表名"));
                        unionBranchMetas.add(null);
                        continue;
                    }
                    String rawUTbl = u.getTable().trim();
                    String realUTbl = dbCtx.sourceTableRealNameByUpper.get(rawUTbl.toUpperCase(Locale.ROOT));
                    if (realUTbl != null) {
                        if (!realUTbl.equals(rawUTbl)) {
                            u.setTable(realUTbl);
                            d.autoFixes.add("UNION 源表大小写已自动对齐: " + rawUTbl + " -> " + realUTbl);
                        }
                        unionBranchMetas.add(dbCtx.sourceMetaByUpper.get(realUTbl.toUpperCase(Locale.ROOT)));
                    } else {
                        unionBranchMetas.add(null);
                        if (dbCtx.sourceReachable) {
                            d.issues.add(issue("ERROR", SHEET_SOURCES, uRow, "表名",
                                    "源库中未找到 UNION 分支表「" + rawUTbl + "」"));
                        }
                    }
                }
            }
            List<MappingJobDsl.UnionColumnSpec> uCols = src.getUnionColumns();
            if (uCols != null) {
                int branchCnt = unions != null ? unions.size() : 0;
                for (MappingJobDsl.UnionColumnSpec uc : uCols) {
                    Integer ucRow = d.unionColRowMap.get(uc);
                    String alias = safeStr(uc.getOutputAlias());
                    if (alias.isEmpty() || !IDENTIFIER_PATTERN.matcher(alias).matches()) {
                        d.issues.add(issue("ERROR", SHEET_SOURCES, ucRow, "表名",
                                "UNION_COL 输出列名「" + alias + "」不合法"));
                    } else if (!unionOutputColsLower.add(alias.toLowerCase(Locale.ROOT))) {
                        d.issues.add(issue("ERROR", SHEET_SOURCES, ucRow, "表名",
                                "UNION_COL 输出列名「" + alias + "」重复"));
                    } else {
                        unionOutputColRealByLower.put(alias.toLowerCase(Locale.ROOT), alias);
                    }
                    if (branchCnt > 0 && (uc.getCells() == null || uc.getCells().size() != branchCnt)) {
                        d.issues.add(issue("ERROR", SHEET_SOURCES, ucRow, "UNION列对齐映射",
                                "UNION_COL「" + alias + "」的列映射项数（"
                                        + (uc.getCells() != null ? uc.getCells().size() : 0)
                                        + "）与 UNION_TABLE 分支表数（" + branchCnt + "）不一致"));
                    } else if (uc.getCells() != null && unions != null) {
                        // Validate & case-align UNION_COL COLUMN cells against live UNION_TABLE metadata
                        for (int bi = 0; bi < uc.getCells().size() && bi < unionBranchMetas.size(); bi++) {
                            MappingJobDsl.UnionCellSpec cellSpec = uc.getCells().get(bi);
                            TableMeta bm = unionBranchMetas.get(bi);
                            if (cellSpec == null || bm == null || !"COLUMN".equalsIgnoreCase(cellSpec.getKind())) continue;
                            String rawCol = safeStr(cellSpec.getValue());
                            if (rawCol.isEmpty()) continue;
                            Map<String, ColumnMeta> colMap = buildColumnMapLower(bm);
                            ColumnMeta hit = colMap.get(rawCol.toLowerCase(Locale.ROOT));
                            if (hit != null) {
                                if (!hit.getName().equals(rawCol)) {
                                    cellSpec.setValue(hit.getName());
                                    d.autoFixes.add("UNION 分支表 [" + bm.getTableName() + "] 列名大小写已对齐: " + rawCol + " -> " + hit.getName());
                                }
                            } else {
                                d.issues.add(issue("ERROR", SHEET_SOURCES, ucRow, "UNION列对齐映射",
                                        "UNION 分支表「" + bm.getTableName() + "」中不存在列「" + rawCol + "」"));
                            }
                        }
                    }
                }
            }
        } else if ("CUSTOM_SQL".equals(srcMode)) {
            String sql = src.getCustomSql();
            if (isBlank(sql)) {
                d.issues.add(issue("ERROR", SHEET_JOBS, d.excelRow, "自定义SQL", "CUSTOM_SQL 模式必须填写自定义 SELECT SQL"));
            } else {
                String sqlErr = validateReadOnlySelectSqlSafe(sql, "自定义SQL");
                if (sqlErr != null) {
                    d.issues.add(issue("ERROR", SHEET_JOBS, d.excelRow, "自定义SQL", sqlErr));
                }
            }
        }

        // 2. Validate Context Vars
        if (dsl.getContextVars() != null) {
            Set<String> seenVars = new HashSet<String>();
            for (MappingJobDsl.ContextVarSpec cv : dsl.getContextVars()) {
                Integer r = d.ctxVarRowMap.get(cv);
                String name = safeStr(cv.getName());
                if (name.isEmpty() || !IDENTIFIER_PATTERN.matcher(name).matches()) {
                    d.issues.add(issue("ERROR", SHEET_RULES, r, "作用对象",
                            "公共变量名「" + name + "」不合法"));
                } else if (!seenVars.add(name.toLowerCase(Locale.ROOT))) {
                    d.issues.add(issue("ERROR", SHEET_RULES, r, "作用对象",
                            "公共变量「$ctx." + name + "」重复定义"));
                }
                if (isBlank(cv.getExpr())) {
                    d.issues.add(issue("ERROR", SHEET_RULES, r, "主表达式/写入条件",
                            "公共变量「$ctx." + name + "」缺少表达式"));
                } else {
                    TransformEngine.ExprValidationResult vr = exprValidator.validateExpression(cv.getExpr(), "expr");
                    if (!vr.isValid()) {
                        d.issues.add(issue("ERROR", SHEET_RULES, r, "主表达式/写入条件",
                                "公共变量「$ctx." + name + "」表达式语法错误: " + vr.getMessage()));
                    }
                    checkExprDictRefs(cv.getExpr(), availableDictKeysUpper, SHEET_RULES, r, "主表达式/写入条件", d.issues);
                    checkTargetLookupSqlInExpr(cv.getExpr(), SHEET_RULES, r, "主表达式/写入条件", d.issues);
                }
            }
        }

        // 3. Validate ID Mapping Output
        if (dsl.getIdMappingOutput() != null && dsl.getIdMappingOutput().isEnabled()) {
            MappingJobDsl.IdMappingOutputSpec idOut = dsl.getIdMappingOutput();
            if (isBlank(idOut.getDomain()) || isBlank(idOut.getOldKeyExpr()) || isBlank(idOut.getNewKeyExpr())) {
                d.issues.add(issue("ERROR", SHEET_RULES, d.idMapRow, "扩展配置",
                        "ID_MAP_OUT 必须同时填写作用对象(分组域)、主表达式(老主键)与扩展配置(newKeyExpr=新主键)"));
            } else {
                TransformEngine.ExprValidationResult r1 = exprValidator.validateExpression(idOut.getOldKeyExpr(), "expr");
                if (!r1.isValid()) {
                    d.issues.add(issue("ERROR", SHEET_RULES, d.idMapRow, "主表达式/写入条件",
                            "ID_MAP_OUT 老主键表达式语法错误: " + r1.getMessage()));
                }
                checkTargetLookupSqlInExpr(idOut.getOldKeyExpr(), SHEET_RULES, d.idMapRow, "主表达式/写入条件", d.issues);
                TransformEngine.ExprValidationResult r2 = exprValidator.validateExpression(idOut.getNewKeyExpr(), "expr");
                if (!r2.isValid()) {
                    d.issues.add(issue("ERROR", SHEET_RULES, d.idMapRow, "扩展配置",
                            "ID_MAP_OUT 新主键表达式语法错误: " + r2.getMessage()));
                }
                checkTargetLookupSqlInExpr(idOut.getNewKeyExpr(), SHEET_RULES, d.idMapRow, "扩展配置", d.issues);
            }
        }

        // 4. Validate Targets & Field Mappings + Auto-Heal Column Casing & JOIN Alias
        if (dsl.getTargets() == null || dsl.getTargets().isEmpty()) {
            d.issues.add(issue("ERROR", SHEET_JOBS, d.excelRow, "目标表清单", "映射任务至少需要配置 1 张目标表"));
            return;
        }

        String baseAlias = (src != null && src.getBaseTable() != null && !isBlank(src.getBaseTable().getAlias()))
                ? src.getBaseTable().getAlias().trim() : "t0";
        Set<String> seenTargetTablesLower = new HashSet<String>();

        for (MappingJobDsl.TargetTableSpec ts : dsl.getTargets()) {
            if (ts == null) continue;
            String rawTgtTbl = safeStr(ts.getTable());
            if (rawTgtTbl.isEmpty()) {
                d.issues.add(issue("ERROR", SHEET_JOBS, d.excelRow, "目标表清单", "目标表名不能为空"));
                continue;
            }
            TableMeta tgtMeta = null;
            String realTgtTbl = dbCtx.targetTableRealNameByUpper.get(rawTgtTbl.toUpperCase(Locale.ROOT));
            if (realTgtTbl != null) {
                if (!realTgtTbl.equals(rawTgtTbl)) {
                    ts.setTable(realTgtTbl);
                    d.autoFixes.add("目标表大小写已自动对齐: " + rawTgtTbl + " -> " + realTgtTbl);
                }
                tgtMeta = dbCtx.targetMetaByUpper.get(realTgtTbl.toUpperCase(Locale.ROOT));
            } else if (dbCtx.targetReachable) {
                d.issues.add(issue("ERROR", SHEET_JOBS, d.excelRow, "目标表清单",
                        "目标库中未找到目标表「" + rawTgtTbl + "」"));
            }

            // Duplicate target table with TRUNCATE parity check
            String tgtTblKey = ts.getTable().trim().toLowerCase(Locale.ROOT);
            if (!seenTargetTablesLower.add(tgtTblKey) && ts.getWriteStrategy() != null
                    && "TRUNCATE".equalsIgnoreCase(ts.getWriteStrategy().getPreCleanMode())) {
                d.issues.add(issue("ERROR", SHEET_JOBS, d.excelRow, "清空目标表",
                        "目标表「" + ts.getTable() + "」被重复配置且后续分表启用了 TRUNCATE，会清空前序写入数据"));
            }

            // Route condition check
            if (!isBlank(ts.getRouteCondition()) && !"true".equalsIgnoreCase(ts.getRouteCondition().trim())) {
                Integer trRow = d.targetRuleRowMap.get(ts);
                TransformEngine.ExprValidationResult rcRes = exprValidator.validateExpression(ts.getRouteCondition(), "condition");
                if (!rcRes.isValid()) {
                    d.issues.add(issue("ERROR", SHEET_RULES, trRow, "主表达式/写入条件",
                            "目标表「" + ts.getTable() + "」路由条件语法错误: " + rcRes.getMessage()));
                }
                checkTargetLookupSqlInExpr(ts.getRouteCondition(), SHEET_RULES, trRow, "主表达式/写入条件", d.issues);
            }

            // Row explode check (full parity with MappingJobService.validateDslStrict)
            if (ts.getRowExplode() != null && ts.getRowExplode().isEnabled()) {
                Integer trRow = d.targetRuleRowMap.get(ts);
                MappingJobDsl.RowExplodeSpec exp = ts.getRowExplode();
                String expMode = !isBlank(exp.getMode()) ? exp.getMode().trim().toUpperCase(Locale.ROOT) : "";
                if (!VALID_EXPLODE_MODES.contains(expMode)) {
                    d.issues.add(issue("ERROR", SHEET_RULES, trRow, "扩展配置",
                            "目标表「" + ts.getTable() + "」拆行模式「" + exp.getMode() + "」不合法（仅支持 COLUMNS / SPLIT_STR）"));
                }
                if (exp.getSourceCols() == null || exp.getSourceCols().isEmpty() || isBlank(exp.getSourceCols().get(0))) {
                    d.issues.add(issue("ERROR", SHEET_RULES, trRow, "扩展配置",
                            "目标表「" + ts.getTable() + "」启用拆行时必须指定拆分源列"));
                }
                if ("SPLIT_STR".equalsIgnoreCase(expMode) && (exp.getDelimiter() == null || exp.getDelimiter().isEmpty())) {
                    d.issues.add(issue("ERROR", SHEET_RULES, trRow, "扩展配置",
                            "目标表「" + ts.getTable() + "」SPLIT_STR 拆行分隔符不能为空"));
                }
                String alias = safeStr(exp.getItemAlias());
                if (alias.isEmpty() || !IDENTIFIER_PATTERN.matcher(alias).matches()) {
                    d.issues.add(issue("ERROR", SHEET_RULES, trRow, "扩展配置",
                            "目标表「" + ts.getTable() + "」拆行别名「" + alias + "」不合法"));
                } else if (aliasLowerToReal.containsKey(alias.toLowerCase(Locale.ROOT))) {
                    d.issues.add(issue("ERROR", SHEET_RULES, trRow, "扩展配置",
                            "目标表「" + ts.getTable() + "」拆行别名「" + alias + "」与源表别名冲突"));
                }
            }

            List<MappingJobDsl.FieldMappingSpec> fms = ts.getFieldMappings();
            if (fms == null || fms.isEmpty()) {
                d.issues.add(issue("ERROR", SHEET_JOBS, d.excelRow, "目标表清单",
                        "目标表「" + ts.getTable() + "」缺少字段映射明细（0 列）"));
                continue;
            }

            Map<String, ColumnMeta> tgtColByLower = buildColumnMapLower(tgtMeta);
            Map<String, Integer> seenTgtCols = new HashMap<String, Integer>();

            for (MappingJobDsl.FieldMappingSpec fm : fms) {
                Integer fRow = d.fieldRowMap.get(fm);
                String tgtCol = safeStr(fm.getTargetCol());
                if (tgtCol.isEmpty()) {
                    d.issues.add(issue("ERROR", SHEET_FIELDS, fRow, "目标字段名", "目标字段名不能为空"));
                    continue;
                }
                // Align target column casing against live DB metadata
                if (!tgtColByLower.isEmpty()) {
                    ColumnMeta cm = tgtColByLower.get(tgtCol.toLowerCase(Locale.ROOT));
                    if (cm != null) {
                        if (!cm.getName().equals(tgtCol)) {
                            d.autoFixes.add("目标列大小写对齐 [" + ts.getTable() + "]: " + tgtCol + " -> " + cm.getName());
                            fm.setTargetCol(cm.getName());
                            tgtCol = cm.getName();
                        }
                    } else {
                        d.issues.add(issue("ERROR", SHEET_FIELDS, fRow, "目标字段名",
                                "目标表「" + ts.getTable() + "」中不存在列「" + tgtCol + "」"));
                    }
                }

                String colKey = tgtCol.toLowerCase(Locale.ROOT);
                Integer prevRow = seenTgtCols.put(colKey, fRow != null ? fRow : Integer.valueOf(0));
                if (prevRow != null) {
                    d.issues.add(issue("ERROR", SHEET_FIELDS, fRow, "目标字段名",
                            "目标表「" + ts.getTable() + "」的目标列「" + tgtCol + "」重复映射（首次出现在第 " + prevRow + " 行）"));
                }

                // Validate built-in transforms tokens (prevent silent typos or runtime FORMAT_DATE/TO_DECIMAL crashes)
                if (fm.getTransforms() != null && !fm.getTransforms().isEmpty()) {
                    for (String tr : fm.getTransforms()) {
                        validateTransformToken(tr, fRow, tgtCol, d.issues);
                    }
                }

                String fMode = !isBlank(fm.getMode()) ? fm.getMode().trim().toUpperCase(Locale.ROOT) : "DIRECT";
                if ("DIRECT".equals(fMode) || "DICT".equals(fMode)) {
                    String srcCol = safeStr(fm.getSourceCol());
                    if (srcCol.isEmpty()) {
                        d.issues.add(issue("ERROR", SHEET_FIELDS, fRow, "来源字段",
                                "目标列「" + tgtCol + "」为 " + fMode + " 模式，必须填写来源字段"));
                    } else {
                        autoHealAndValidateSourceCol(fm, fRow, srcMode, baseAlias, aliasToMeta, aliasLowerToReal,
                                unionOutputColRealByLower, d);
                    }
                }
                if ("DICT".equals(fMode)) {
                    if (isBlank(fm.getDictCode())) {
                        d.issues.add(issue("ERROR", SHEET_FIELDS, fRow, "字典码表编码",
                                "目标列「" + tgtCol + "」为 DICT 模式，必须填写字典码表编码"));
                    } else if (!availableDictKeysUpper.contains(fm.getDictCode().trim().toUpperCase(Locale.ROOT))) {
                        d.issues.add(issue("ERROR", SHEET_FIELDS, fRow, "字典码表编码",
                                "目标列「" + tgtCol + "」引用的字典码表「" + fm.getDictCode().trim()
                                        + "」在项目及 Sheet5 字典码表中均不存在"));
                    }
                } else if ("EXPR".equals(fMode)) {
                    if (isBlank(fm.getExpr())) {
                        d.issues.add(issue("ERROR", SHEET_FIELDS, fRow, "公式或常量值",
                                "目标列「" + tgtCol + "」为 EXPR 模式，必须填写表达式公式"));
                    } else {
                        TransformEngine.ExprValidationResult vr = exprValidator.validateExpression(fm.getExpr(), "expr");
                        if (!vr.isValid()) {
                            d.issues.add(issue("ERROR", SHEET_FIELDS, fRow, "公式或常量值",
                                    "目标列「" + tgtCol + "」表达式语法错误: " + vr.getMessage()));
                        }
                        checkExprDictRefs(fm.getExpr(), availableDictKeysUpper, SHEET_FIELDS, fRow, "公式或常量值", d.issues);
                        checkTargetLookupSqlInExpr(fm.getExpr(), SHEET_FIELDS, fRow, "公式或常量值", d.issues);
                    }
                }
            }

            // UPSERT / SKIP_DUPLICATE PK parity check with MappingJobService.validateDslStrict
            if (ts.getWriteStrategy() != null) {
                String wm = !isBlank(ts.getWriteStrategy().getWriteMode())
                        ? ts.getWriteStrategy().getWriteMode().trim().toUpperCase(Locale.ROOT) : "";
                if ("UPSERT".equals(wm) || "SKIP_DUPLICATE".equals(wm)) {
                    boolean hasExplicitPk = ts.getPkStrategy() != null && !isBlank(ts.getPkStrategy().getPkColumn());
                    boolean hasMetaPk = tgtMeta != null && tgtMeta.getPrimaryKeys() != null && !tgtMeta.getPrimaryKeys().isEmpty();
                    Integer ruleRow = d.targetRuleRowMap.get(ts);
                    String errSheet = ruleRow != null ? SHEET_RULES : SHEET_JOBS;
                    Integer errRow = ruleRow != null ? ruleRow : Integer.valueOf(d.excelRow);
                    if (tgtMeta != null && !hasMetaPk && !hasExplicitPk) {
                        d.issues.add(issue("ERROR", errSheet, errRow, "写入模式",
                                "目标表「" + ts.getTable() + "」配置了 " + wm
                                        + " 模式，但目标表无主键且未配置 pkCol，请指定主键列或切换为 AUTO / JDBC_BATCH"));
                    }
                    if (hasExplicitPk && !seenTgtCols.containsKey(ts.getPkStrategy().getPkColumn().trim().toLowerCase(Locale.ROOT))) {
                        d.issues.add(issue("ERROR", errSheet, errRow, "扩展配置",
                                "目标表「" + ts.getTable() + "」配置了 " + wm + " 模式，但主键列「"
                                        + ts.getPkStrategy().getPkColumn().trim() + "」未包含在字段映射中"));
                    }
                }
            }
        }
    }

    private static void validateTransformToken(String rawTr, Integer fRow, String tgtCol, List<ExcelImportIssue> issues) {
        if (isBlank(rawTr)) return;
        String t = rawTr.trim();
        String up = t.toUpperCase(Locale.ROOT);
        if (VALID_SIMPLE_TRANSFORMS.contains(up)) {
            return;
        }
        Matcher pm = PARAM_TRANSFORM_PATTERN.matcher(t);
        if (pm.matches()) {
            String fn = pm.group(1).toUpperCase(Locale.ROOT);
            String arg = pm.group(2) != null ? pm.group(2).trim() : "";
            if ("TO_DECIMAL".equals(fn)) {
                try {
                    int scale = Integer.parseInt(arg);
                    if (scale < 0 || scale > 18) {
                        issues.add(issue("WARN", SHEET_FIELDS, fRow, "清洗规则",
                                "目标列「" + tgtCol + "」清洗规则 " + t + " 小数位超出 0~18 范围"));
                    }
                } catch (NumberFormatException nfe) {
                    issues.add(issue("WARN", SHEET_FIELDS, fRow, "清洗规则",
                            "目标列「" + tgtCol + "」清洗规则 " + t + " 参数不是有效整数"));
                }
                return;
            }
            if ("FORMAT_DATE".equals(fn)) {
                if (!arg.isEmpty()) {
                    try {
                        DateTimeFormatter.ofPattern(arg);
                    } catch (IllegalArgumentException iae) {
                        issues.add(issue("WARN", SHEET_FIELDS, fRow, "清洗规则",
                                "目标列「" + tgtCol + "」清洗规则 " + t + " 日期格式无效: " + iae.getMessage()));
                    }
                }
                return;
            }
        }
        issues.add(issue("WARN", SHEET_FIELDS, fRow, "清洗规则",
                "目标列「" + tgtCol + "」包含未识别的清洗规则「" + t + "」（运行时将被忽略）"));
    }

    private static String validateReadOnlySqlFragmentSafe(String fragment, String label) {
        if (isBlank(fragment)) return null;
        try {
            SourceSqlBuilder.validateReadOnlyFragment(fragment, label);
            return null;
        } catch (BizException be) {
            return label + " 安全校验未通过（仅允许只读 SQL，禁止分号或写操作关键字）: " + be.getMessage();
        }
    }

    private static String validateReadOnlySelectSqlSafe(String sql, String label) {
        if (isBlank(sql)) return null;
        try {
            SourceSqlBuilder.validateReadOnlyFragment(sql, label);
        } catch (BizException be) {
            return label + " 安全校验未通过（仅允许单条只读 SELECT/WITH 查询）: " + be.getMessage();
        }
        if (!SELECT_OR_WITH_PATTERN.matcher(sql).find()) {
            return label + " 必须以 SELECT 或 WITH 开头";
        }
        return null;
    }

    private static void checkTargetLookupSqlInExpr(String expr, String sheet, Integer row, String col,
                                                   List<ExcelImportIssue> issues) {
        List<String> sqlArgs = extractTargetLookupSqlArgs(expr);
        for (String sqlArg : sqlArgs) {
            String err = validateReadOnlySelectSqlSafe(sqlArg, "targetRow/targetSql");
            if (err != null) {
                issues.add(issue("ERROR", sheet, row, col, err));
            }
        }
    }

    /**
     * Extracts first string-literal SQL arguments from targetRow('...') / targetSql('...') calls in an expression.
     */
    private static List<String> extractTargetLookupSqlArgs(String expr) {
        List<String> out = new ArrayList<String>();
        if (isBlank(expr)) return out;
        Matcher m = TARGET_LOOKUP_CALL_PATTERN.matcher(expr);
        while (m.find()) {
            int pos = m.end();
            while (pos < expr.length() && Character.isWhitespace(expr.charAt(pos))) {
                pos++;
            }
            if (pos >= expr.length()) continue;
            char quote = expr.charAt(pos);
            if (quote != '\'' && quote != '"') continue;
            pos++;
            StringBuilder sb = new StringBuilder();
            boolean closed = false;
            while (pos < expr.length()) {
                char c = expr.charAt(pos);
                if (c == '\\' && pos + 1 < expr.length()) {
                    sb.append(expr.charAt(pos + 1));
                    pos += 2;
                    continue;
                }
                if (c == quote) {
                    if (pos + 1 < expr.length() && expr.charAt(pos + 1) == quote) {
                        sb.append(quote);
                        pos += 2;
                        continue;
                    }
                    closed = true;
                    break;
                }
                sb.append(c);
                pos++;
            }
            if (closed) {
                out.add(sb.toString());
            }
        }
        return out;
    }

    /**
     * Comprehensive read-only SQL security audit executed on BOTH preview and commit.
     * Any violation returned here MUST block committing even when allowDraftOnError=true.
     */
    private static List<String> validateJobSqlSecurity(MappingJobDsl dsl) {
        List<String> violations = new ArrayList<String>();
        if (dsl == null) return violations;
        MappingJobDsl.SourceSpec src = dsl.getSource();
        if (src != null) {
            if (!isBlank(src.getWhereClause())) {
                String e = validateReadOnlySqlFragmentSafe(src.getWhereClause(), "source.whereClause");
                if (e != null) violations.add(e);
            }
            if ("CUSTOM_SQL".equalsIgnoreCase(src.getMode()) && !isBlank(src.getCustomSql())) {
                String e = validateReadOnlySelectSqlSafe(src.getCustomSql(), "source.customSql");
                if (e != null) violations.add(e);
            }
            if (src.getJoins() != null) {
                for (MappingJobDsl.JoinSpec j : src.getJoins()) {
                    if (j != null && !isBlank(j.getOn())) {
                        String e = validateReadOnlySqlFragmentSafe(j.getOn(), "joins.on");
                        if (e != null) violations.add(e);
                    }
                }
            }
            if (src.getUnionSources() != null) {
                for (MappingJobDsl.UnionSourceSpec u : src.getUnionSources()) {
                    if (u != null && !isBlank(u.getWhereClause())) {
                        String e = validateReadOnlySqlFragmentSafe(u.getWhereClause(), "unionSources.whereClause");
                        if (e != null) violations.add(e);
                    }
                }
            }
        }
        if (dsl.getContextVars() != null) {
            for (MappingJobDsl.ContextVarSpec cv : dsl.getContextVars()) {
                if (cv != null) collectTargetLookupSqlViolations(cv.getExpr(), violations);
            }
        }
        if (dsl.getIdMappingOutput() != null && dsl.getIdMappingOutput().isEnabled()) {
            collectTargetLookupSqlViolations(dsl.getIdMappingOutput().getOldKeyExpr(), violations);
            collectTargetLookupSqlViolations(dsl.getIdMappingOutput().getNewKeyExpr(), violations);
        }
        if (dsl.getTargets() != null) {
            for (MappingJobDsl.TargetTableSpec ts : dsl.getTargets()) {
                if (ts == null) continue;
                collectTargetLookupSqlViolations(ts.getRouteCondition(), violations);
                if (ts.getFieldMappings() != null) {
                    for (MappingJobDsl.FieldMappingSpec fm : ts.getFieldMappings()) {
                        if (fm != null) collectTargetLookupSqlViolations(fm.getExpr(), violations);
                    }
                }
            }
        }
        return violations;
    }

    private static void collectTargetLookupSqlViolations(String expr, List<String> violations) {
        for (String sqlArg : extractTargetLookupSqlArgs(expr)) {
            String err = validateReadOnlySelectSqlSafe(sqlArg, "targetRow/targetSql");
            if (err != null) {
                violations.add(err);
            }
        }
    }

    private void autoHealAndValidateSourceCol(MappingJobDsl.FieldMappingSpec fm,
                                              Integer fRow,
                                              String srcMode,
                                              String baseAlias,
                                              Map<String, TableMeta> aliasToMeta,
                                              Map<String, String> aliasLowerToReal,
                                              Map<String, String> unionOutputColRealByLower,
                                              ParsedJobDraft d) {
        String rawSrc = fm.getSourceCol().trim();
        if ("UNION".equals(srcMode)) {
            if (!unionOutputColRealByLower.isEmpty()) {
                String bare = stripAlias(rawSrc);
                String real = unionOutputColRealByLower.get(bare.toLowerCase(Locale.ROOT));
                if (real != null) {
                    if (!real.equals(rawSrc)) {
                        d.autoFixes.add("UNION 来源列已对齐: " + rawSrc + " -> " + real);
                        fm.setSourceCol(real);
                    }
                } else {
                    d.issues.add(issue("ERROR", SHEET_FIELDS, fRow, "来源字段",
                            "UNION 来源列「" + rawSrc + "」未在多源表配置 UNION_COL 中定义"));
                }
            }
            return;
        }
        if ("CUSTOM_SQL".equals(srcMode)) {
            return;
        }

        int dot = rawSrc.indexOf('.');
        if ("SINGLE".equals(srcMode)) {
            String aliasPart = dot > 0 ? rawSrc.substring(0, dot).trim() : null;
            String colPart = dot > 0 ? rawSrc.substring(dot + 1).trim() : rawSrc;
            TableMeta baseMeta = aliasToMeta.get(baseAlias.toLowerCase(Locale.ROOT));
            boolean aliasRewritten = false;
            if (aliasPart != null && !aliasPart.equalsIgnoreCase(baseAlias)) {
                aliasPart = baseAlias;
                aliasRewritten = true;
            }
            if (baseMeta != null) {
                Map<String, ColumnMeta> colMap = buildColumnMapLower(baseMeta);
                ColumnMeta hit = colMap.get(colPart.toLowerCase(Locale.ROOT));
                if (hit != null) {
                    String normalized = (aliasPart != null ? (baseAlias + ".") : "") + hit.getName();
                    if (!normalized.equals(rawSrc)) {
                        fm.setSourceCol(normalized);
                        d.autoFixes.add((aliasRewritten ? "单表来源列别名与大小写已对齐: " : "源列大小写对齐: ")
                                + rawSrc + " -> " + normalized);
                    }
                } else {
                    d.issues.add(issue("ERROR", SHEET_FIELDS, fRow, "来源字段",
                            "主源表「" + baseMeta.getTableName() + "」中不存在列「" + colPart + "」"));
                }
            }
        } else if ("JOIN".equals(srcMode)) {
            if (dot > 0) {
                String aliasPart = rawSrc.substring(0, dot).trim();
                String colPart = rawSrc.substring(dot + 1).trim();
                String realAlias = aliasLowerToReal.get(aliasPart.toLowerCase(Locale.ROOT));
                if (realAlias == null) {
                    d.issues.add(issue("ERROR", SHEET_FIELDS, fRow, "来源字段",
                            "来源列「" + rawSrc + "」的表别名「" + aliasPart + "」未在主源表或 JOIN 配置中定义"));
                    return;
                }
                TableMeta tm = aliasToMeta.get(aliasPart.toLowerCase(Locale.ROOT));
                if (tm != null) {
                    Map<String, ColumnMeta> colMap = buildColumnMapLower(tm);
                    ColumnMeta hit = colMap.get(colPart.toLowerCase(Locale.ROOT));
                    if (hit != null) {
                        String normalized = realAlias + "." + hit.getName();
                        if (!normalized.equals(rawSrc)) {
                            d.autoFixes.add("JOIN 源列对齐: " + rawSrc + " -> " + normalized);
                            fm.setSourceCol(normalized);
                        }
                    } else {
                        d.issues.add(issue("ERROR", SHEET_FIELDS, fRow, "来源字段",
                                "源表「" + tm.getTableName() + " (" + realAlias + ")」中不存在列「" + colPart + "」"));
                    }
                }
            } else {
                // Bare column in JOIN mode: auto-prefix alias if it uniquely matches one joined table
                if (!aliasToMeta.isEmpty()) {
                    List<String> matches = new ArrayList<String>();
                    for (Map.Entry<String, TableMeta> entry : aliasToMeta.entrySet()) {
                        String aLower = entry.getKey();
                        TableMeta tm = entry.getValue();
                        Map<String, ColumnMeta> colMap = buildColumnMapLower(tm);
                        ColumnMeta hit = colMap.get(rawSrc.toLowerCase(Locale.ROOT));
                        if (hit != null) {
                            String realAlias = aliasLowerToReal.getOrDefault(aLower, aLower);
                            matches.add(realAlias + "." + hit.getName());
                        }
                    }
                    if (matches.size() == 1) {
                        String resolved = matches.get(0);
                        fm.setSourceCol(resolved);
                        d.autoFixes.add("JOIN 裸列名 [" + rawSrc + "] 已自动补全表别名 -> " + resolved);
                    } else if (matches.size() > 1) {
                        d.issues.add(issue("ERROR", SHEET_FIELDS, fRow, "来源字段",
                                "JOIN 模式下来源列「" + rawSrc + "」同时存在于多张源表（"
                                        + joinStrings(matches, ", ") + "），请显式加表别名前缀"));
                    } else {
                        d.issues.add(issue("ERROR", SHEET_FIELDS, fRow, "来源字段",
                                "JOIN 关联的源表中均未找到列「" + rawSrc + "」"));
                    }
                }
            }
        }
    }

    private void checkExprDictRefs(String expr, Set<String> availableDictKeysUpper,
                                   String sheet, Integer row, String col, List<ExcelImportIssue> issues) {
        if (isBlank(expr)) return;
        Matcher m = DICT_CALL_PATTERN.matcher(expr);
        while (m.find()) {
            String dc = m.group(1);
            if (!isBlank(dc) && !availableDictKeysUpper.contains(dc.trim().toUpperCase(Locale.ROOT))) {
                issues.add(issue("ERROR", sheet, row, col,
                        "表达式引用的字典码表「" + dc.trim() + "」不存在"));
            }
        }
    }

    // =========================================================================
    // E. Commit Selected Jobs (with Dict Auto-Import & Draft-On-Error Support)
    // =========================================================================

    public ExcelImportCommitResult commitExcelImport(Long projectId, ExcelImportCommitReq req) {
        MigProject project = projectService.getById(projectId);
        if (req == null || req.getJobs() == null || req.getJobs().isEmpty()) {
            throw new BizException(ErrorCode.INVALID_PARAM, "请至少选择 1 个要导入的映射任务");
        }

        String rawStrategy = !isBlank(req.getConflictStrategy())
                ? req.getConflictStrategy().trim().toUpperCase(Locale.ROOT) : "RENAME";
        String strategy = ("SKIP".equals(rawStrategy) || "OVERWRITE".equals(rawStrategy)) ? rawStrategy : "RENAME";
        boolean importDicts = req.getImportDicts() == null || req.getImportDicts().booleanValue();
        boolean allowDraftOnError = req.getAllowDraftOnError() == null || req.getAllowDraftOnError().booleanValue();

        ExcelImportCommitResult result = new ExcelImportCommitResult();

        // 1. Pre-compute existing global + project dict codes so global dicts are NEVER duplicated as "(2)" copies
        Set<String> existingDictCodesUpper = new HashSet<String>();
        Set<String> availableDictKeysUpper = new HashSet<String>();
        try {
            existingDictCodesUpper.addAll(dictService.listDictCodesUpper(projectId));
            availableDictKeysUpper.addAll(existingDictCodesUpper);
            for (DictService.DictGroupVo g : dictService.listGroups(projectId)) {
                if (g != null && !isBlank(g.getDictName())) {
                    availableDictKeysUpper.add(g.getDictName().trim().toUpperCase(Locale.ROOT));
                }
            }
        } catch (Exception ignored) {
        }

        // Filter Sheet 5 dicts to ONLY genuinely missing dict codes (absent in BOTH global and current project scope)
        List<DictService.DictGroupVo> dictsToImport = new ArrayList<DictService.DictGroupVo>();
        if (importDicts && req.getDicts() != null && !req.getDicts().isEmpty()) {
            Set<String> pendingCodesUpper = new HashSet<String>();
            for (DictService.DictGroupVo g : req.getDicts()) {
                if (g == null || isBlank(g.getDictCode())) continue;
                String codeUp = g.getDictCode().trim().toUpperCase(Locale.ROOT);
                if (existingDictCodesUpper.contains(codeUp) || !pendingCodesUpper.add(codeUp)) {
                    continue;
                }
                dictsToImport.add(g);
                availableDictKeysUpper.add(codeUp);
                if (!isBlank(g.getDictName())) {
                    availableDictKeysUpper.add(g.getDictName().trim().toUpperCase(Locale.ROOT));
                }
            }
        }

        // Load existing active jobs for conflict handling
        List<MigMappingJob> existingJobs = mappingJobService.listSummaryByProject(projectId);
        Map<String, MigMappingJob> existingByCodeUpper = new HashMap<String, MigMappingJob>();
        Map<String, MigMappingJob> existingByNameLower = new HashMap<String, MigMappingJob>();
        Set<String> usedCodesUpper = new HashSet<String>();
        Set<String> usedNamesLower = new HashSet<String>();
        for (MigMappingJob ej : existingJobs) {
            if (ej == null) continue;
            if (!isBlank(ej.getJobCode())) {
                String cu = ej.getJobCode().trim().toUpperCase(Locale.ROOT);
                existingByCodeUpper.put(cu, ej);
                usedCodesUpper.add(cu);
            }
            if (!isBlank(ej.getJobName())) {
                String nl = ej.getJobName().trim().toLowerCase(Locale.ROOT);
                existingByNameLower.put(nl, ej);
                usedNamesLower.add(nl);
            }
        }

        // Pass 1: Plan conflict resolution & case-insensitive intra-batch jobCode remapping
        List<CommitPlan> plans = new ArrayList<CommitPlan>(req.getJobs().size());
        Map<String, String> codeRemapUpper = new LinkedHashMap<String, String>();
        Set<Long> claimedOverwriteIds = new HashSet<Long>();

        for (int i = 0; i < req.getJobs().size(); i++) {
            ExcelCommitJobItem item = req.getJobs().get(i);
            if (item == null) continue;
            CommitPlan plan = new CommitPlan();
            plan.item = item;
            String reqCode = !isBlank(item.getJobCode())
                    ? item.getJobCode().trim()
                    : (item.getDsl() != null && !isBlank(item.getDsl().getJobCode()) ? item.getDsl().getJobCode().trim() : "");
            String reqName = !isBlank(item.getJobName())
                    ? item.getJobName().trim()
                    : (item.getDsl() != null && !isBlank(item.getDsl().getJobName()) ? item.getDsl().getJobName().trim() : reqCode);
            plan.sourceCode = reqCode;
            plan.sourceName = reqName;

            MigMappingJob matchByCode = !reqCode.isEmpty() ? existingByCodeUpper.get(reqCode.toUpperCase(Locale.ROOT)) : null;
            MigMappingJob matchByName = !reqName.isEmpty() ? existingByNameLower.get(reqName.toLowerCase(Locale.ROOT)) : null;
            MigMappingJob matched = matchByCode != null ? matchByCode : matchByName;

            if (matched != null && "SKIP".equals(strategy)) {
                plan.action = "SKIP";
                plan.existing = matched;
                plan.finalCode = matched.getJobCode();
                plan.finalName = matched.getJobName();
                if (!reqCode.isEmpty() && !reqCode.equals(matched.getJobCode())) {
                    codeRemapUpper.put(reqCode.toUpperCase(Locale.ROOT), matched.getJobCode());
                }
            } else if (matched != null && "OVERWRITE".equals(strategy) && !claimedOverwriteIds.contains(matched.getId())) {
                claimedOverwriteIds.add(matched.getId());
                plan.action = "OVERWRITE";
                plan.existing = matched;
                plan.finalCode = matched.getJobCode();
                String oldNameLow = matched.getJobName() != null ? matched.getJobName().trim().toLowerCase(Locale.ROOT) : "";
                if (!oldNameLow.isEmpty()) usedNamesLower.remove(oldNameLow);
                String desiredName = !reqName.isEmpty() ? reqName : matched.getJobName();
                String resolvedName = pickUniqueJobName(desiredName, usedNamesLower);
                usedNamesLower.add(resolvedName.toLowerCase(Locale.ROOT));
                plan.finalName = resolvedName;
                if (!reqCode.isEmpty() && !reqCode.equals(plan.finalCode)) {
                    codeRemapUpper.put(reqCode.toUpperCase(Locale.ROOT), plan.finalCode);
                }
            } else {
                plan.action = "CREATE";
                String baseCode = !reqCode.isEmpty()
                        ? reqCode
                        : ("JOB_XLS_" + System.currentTimeMillis() + "_" + UUID.randomUUID().toString().substring(0, 4).toUpperCase(Locale.ROOT));
                String resolvedCode = pickUniqueJobCode(baseCode, usedCodesUpper);
                usedCodesUpper.add(resolvedCode.toUpperCase(Locale.ROOT));
                String baseName = !reqName.isEmpty() ? reqName : resolvedCode;
                String resolvedName = pickUniqueJobName(baseName, usedNamesLower);
                usedNamesLower.add(resolvedName.toLowerCase(Locale.ROOT));
                plan.finalCode = resolvedCode;
                plan.finalName = resolvedName;
                if (!reqCode.isEmpty() && !reqCode.equals(resolvedCode)) {
                    codeRemapUpper.put(reqCode.toUpperCase(Locale.ROOT), resolvedCode);
                }
            }
            plans.add(plan);
        }

        // Pass 2: Validate (including mandatory read-only SQL security check) & persist each job
        for (CommitPlan plan : plans) {
            if ("SKIP".equals(plan.action)) {
                result.setSkippedCount(result.getSkippedCount() + 1);
                continue;
            }
            try {
                MappingJobDsl dsl = plan.item.getDsl() != null ? plan.item.getDsl() : new MappingJobDsl();
                normalizeDslSchemas(dsl, project);

                List<String> rawDeps = plan.item.getDependsOn() != null ? plan.item.getDependsOn() : dsl.getDependsOn();
                List<String> remappedDeps = new ArrayList<String>();
                Set<String> seenDepUpper = new LinkedHashSet<String>();
                if (rawDeps != null) {
                    for (String dep : rawDeps) {
                        if (isBlank(dep)) continue;
                        String trimmed = dep.trim();
                        String mapped = codeRemapUpper.containsKey(trimmed.toUpperCase(Locale.ROOT))
                                ? codeRemapUpper.get(trimmed.toUpperCase(Locale.ROOT)) : trimmed;
                        if (!mapped.equalsIgnoreCase(plan.finalCode)
                                && seenDepUpper.add(mapped.toUpperCase(Locale.ROOT))) {
                            remappedDeps.add(mapped);
                        }
                    }
                }
                dsl.setJobCode(plan.finalCode);
                dsl.setJobName(plan.finalName);
                dsl.setDependsOn(remappedDeps);

                // Mandatory read-only SQL security gate — NEVER bypassable via allowDraftOnError
                List<String> sqlSecurityViolations = validateJobSqlSecurity(dsl);
                if (!sqlSecurityViolations.isEmpty()) {
                    result.setFailedCount(result.getFailedCount() + 1);
                    result.getErrors().add(plan.finalName + " (" + plan.finalCode + ") [安全拦截]: "
                            + joinStrings(sqlSecurityViolations, "; "));
                    continue;
                }

                String strictErr = null;
                try {
                    MappingJobService.validateDslStrict(dsl, exprValidator, availableDictKeysUpper, null);
                } catch (BizException be) {
                    strictErr = be.getMessage();
                }

                boolean hasErrors = (strictErr != null) || Boolean.TRUE.equals(plan.item.getHasErrors());
                if (hasErrors && !allowDraftOnError) {
                    result.setFailedCount(result.getFailedCount() + 1);
                    String reason = strictErr != null ? strictErr : "存在预检错误（未允许保存为停用草稿）";
                    result.getErrors().add(plan.finalName + " (" + plan.finalCode + "): " + reason);
                    continue;
                }

                // Ensure at least 1 TargetTableSpec exists for draft skeletons so MappingJobService.save accepts it
                if (hasErrors && (dsl.getTargets() == null || dsl.getTargets().isEmpty())) {
                    MappingJobDsl.TargetTableSpec placeholder = createDefaultTargetSpec(
                            "tgt_1", project.getTargetSchema(), "", "AUTO", "NONE");
                    dsl.setTargets(new ArrayList<MappingJobDsl.TargetTableSpec>(Collections.singletonList(placeholder)));
                }

                MigMappingJob entity = new MigMappingJob();
                if ("OVERWRITE".equals(plan.action) && plan.existing != null) {
                    entity.setId(plan.existing.getId());
                    // Preserve existing DAG canvas node coordinates on OVERWRITE
                    entity.setUiLayoutJson(plan.existing.getUiLayoutJson());
                }
                entity.setProjectId(projectId);
                entity.setJobCode(plan.finalCode);
                entity.setJobName(plan.finalName);
                entity.setEnabled(hasErrors ? 0 : 1);
                entity.setDslJson(objectMapper.writeValueAsString(dsl));
                entity.setDependsOnJson(objectMapper.writeValueAsString(remappedDeps));

                String changeNote = hasErrors
                        ? ("Excel 导入停用草稿" + (strictErr != null ? "（待修复: " + truncate(strictErr, 120) + "）" : ""))
                        : ("OVERWRITE".equals(plan.action) ? "Excel 导入覆盖更新" : "Excel 导入新建映射任务");

                MigMappingJob saved = mappingJobService.save(entity, changeNote, false, true);

                if (hasErrors) {
                    result.setDraftCount(result.getDraftCount() + 1);
                    result.getDraftJobCodes().add(saved.getJobCode());
                } else if ("OVERWRITE".equals(plan.action)) {
                    result.setOverwrittenCount(result.getOverwrittenCount() + 1);
                } else {
                    result.setCreatedCount(result.getCreatedCount() + 1);
                    result.getCreatedJobCodes().add(saved.getJobCode());
                }
            } catch (Exception ex) {
                result.setFailedCount(result.getFailedCount() + 1);
                result.getErrors().add(plan.finalName + " (" + plan.finalCode + "): " + ex.getMessage());
            }
        }

        // Only persist missing Sheet 5 dicts if >= 1 job actually persisted (avoids orphaned dicts on all-skip/all-fail)
        int persistedJobs = result.getCreatedCount() + result.getOverwrittenCount() + result.getDraftCount();
        if (persistedJobs > 0 && !dictsToImport.isEmpty()) {
            try {
                DictService.DictImportResult dictRes = dictService.importDicts(dictsToImport, false, projectId);
                result.setImportedDictsCount(dictRes.getImported());
            } catch (Exception e) {
                log.warn("Excel 导入同步创建字典失败: {}", e.getMessage());
                result.getErrors().add("字典码表导入异常: " + e.getMessage());
            }
        }

        if ((persistedJobs + result.getImportedDictsCount()) > 0 && metaBackupService != null) {
            try {
                metaBackupService.notifyConfigChanged("excel-import");
            } catch (Throwable ignored) {
            }
        }
        return result;
    }

    // =========================================================================
    // Helper Methods: Formatting, Styling, Parsing & Normalization
    // =========================================================================

    private static class WorkbookStyles {
        final XSSFCellStyle headerStyle;
        final XSSFCellStyle dataStyle;
        final XSSFCellStyle stripeStyle;

        WorkbookStyles(XSSFWorkbook wb) {
            XSSFFont headerFont = wb.createFont();
            headerFont.setFontName("Microsoft YaHei");
            headerFont.setFontHeightInPoints((short) 10);
            headerFont.setBold(true);
            headerFont.setColor(new XSSFColor(new byte[]{(byte) 0xFA, (byte) 0xFA, (byte) 0xFA}, null));

            headerStyle = wb.createCellStyle();
            headerStyle.setFillForegroundColor(new XSSFColor(new byte[]{(byte) 0x18, (byte) 0x18, (byte) 0x1B}, null));
            headerStyle.setFillPattern(FillPatternType.SOLID_FOREGROUND);
            headerStyle.setFont(headerFont);
            headerStyle.setAlignment(HorizontalAlignment.LEFT);
            headerStyle.setVerticalAlignment(VerticalAlignment.CENTER);
            headerStyle.setWrapText(false);
            setThinBorder(headerStyle, new XSSFColor(new byte[]{(byte) 0x3F, (byte) 0x3F, (byte) 0x46}, null));

            Font bodyFont = wb.createFont();
            bodyFont.setFontName("Microsoft YaHei");
            bodyFont.setFontHeightInPoints((short) 10);

            XSSFColor lightBorder = new XSSFColor(new byte[]{(byte) 0xE4, (byte) 0xE4, (byte) 0xE7}, null);

            dataStyle = wb.createCellStyle();
            dataStyle.setFont(bodyFont);
            dataStyle.setAlignment(HorizontalAlignment.LEFT);
            dataStyle.setVerticalAlignment(VerticalAlignment.CENTER);
            dataStyle.setWrapText(true);
            setThinBorder(dataStyle, lightBorder);

            stripeStyle = wb.createCellStyle();
            stripeStyle.cloneStyleFrom(dataStyle);
            stripeStyle.setFillForegroundColor(new XSSFColor(new byte[]{(byte) 0xFA, (byte) 0xFA, (byte) 0xFA}, null));
            stripeStyle.setFillPattern(FillPatternType.SOLID_FOREGROUND);
        }

        private static void setThinBorder(XSSFCellStyle st, XSSFColor color) {
            st.setBorderTop(BorderStyle.THIN);
            st.setBorderBottom(BorderStyle.THIN);
            st.setBorderLeft(BorderStyle.THIN);
            st.setBorderRight(BorderStyle.THIN);
            st.setTopBorderColor(color);
            st.setBottomBorderColor(color);
            st.setLeftBorderColor(color);
            st.setRightBorderColor(color);
        }
    }

    private Sheet createStyledSheet(XSSFWorkbook wb, String name, String[] headers, WorkbookStyles styles) {
        Sheet sheet = wb.createSheet(name);
        sheet.createFreezePane(0, 1);
        Row headerRow = sheet.createRow(0);
        headerRow.setHeightInPoints(24f);
        for (int i = 0; i < headers.length; i++) {
            Cell c = headerRow.createCell(i, CellType.STRING);
            c.setCellValue(headers[i]);
            c.setCellStyle(styles.headerStyle);
        }
        return sheet;
    }

    private void writeDataRow(Sheet sheet, int rowIdx, WorkbookStyles styles, String[] values) {
        Row row = sheet.createRow(rowIdx);
        row.setHeightInPoints(20f);
        CellStyle st = (rowIdx % 2 == 0) ? styles.stripeStyle : styles.dataStyle;
        for (int i = 0; i < values.length; i++) {
            Cell c = row.createCell(i, CellType.STRING);
            c.setCellValue(values[i] != null ? values[i] : "");
            c.setCellStyle(st);
        }
    }

    private void applyStandardDropdowns(Sheet sJobs, Sheet sFields, Sheet sSources, Sheet sRules) {
        addDropdownValidation(sJobs, 2, 1, 500, new String[]{"SINGLE", "JOIN", "UNION", "CUSTOM_SQL"});
        addDropdownValidation(sJobs, 8, 1, 500, new String[]{"AUTO", "COPY", "JDBC_BATCH", "UPSERT", "SKIP_DUPLICATE"});
        addDropdownValidation(sJobs, 9, 1, 500, new String[]{"NONE", "TRUNCATE"});

        addDropdownValidation(sFields, 5, 1, 2000, new String[]{"DIRECT", "EXPR", "DICT", "CONST", "SKIP"});
        addDropdownValidation(sFields, 12, 1, 2000, new String[]{"ERROR", "TRUNCATE"});
        addDropdownValidation(sFields, 13, 1, 2000, new String[]{"待确认", "已确认", "AI生成"});

        addDropdownValidation(sSources, 1, 1, 1000, new String[]{"JOIN", "UNION_TABLE", "UNION_COL"});
        addDropdownValidation(sSources, 4, 1, 1000, new String[]{"LEFT_JOIN", "INNER_JOIN", "RIGHT_JOIN"});

        addDropdownValidation(sRules, 1, 1, 1000, new String[]{"CTX_VAR", "TARGET_RULE", "ID_MAP_OUT"});
    }

    private void addDropdownValidation(Sheet sheet, int colIdx, int firstRow, int lastRow, String[] options) {
        DataValidationHelper helper = sheet.getDataValidationHelper();
        DataValidationConstraint constraint = helper.createExplicitListConstraint(options);
        CellRangeAddressList addressList = new CellRangeAddressList(firstRow, lastRow, colIdx, colIdx);
        DataValidation validation = helper.createValidation(constraint, addressList);
        validation.setShowErrorBox(false);
        validation.setSuppressDropDownArrow(true);
        sheet.addValidationData(validation);
    }

    private void autoFitColumns(Sheet sheet, int colCount) {
        int[] maxDisplayWidth = new int[colCount];
        int lastRow = Math.min(sheet.getLastRowNum(), 200);
        for (int r = 0; r <= lastRow; r++) {
            Row row = sheet.getRow(r);
            if (row == null) continue;
            for (int c = 0; c < colCount; c++) {
                Cell cell = row.getCell(c);
                if (cell == null) continue;
                String s = cell.getCellType() == CellType.STRING ? cell.getStringCellValue() : cell.toString();
                if (s == null) continue;
                int w = estimateDisplayWidth(s);
                if (w > maxDisplayWidth[c]) {
                    maxDisplayWidth[c] = w;
                }
            }
        }
        for (int c = 0; c < colCount; c++) {
            int chars = Math.max(12, Math.min(54, maxDisplayWidth[c] + 4));
            sheet.setColumnWidth(c, chars * 256);
        }
    }

    private static int estimateDisplayWidth(String s) {
        int maxLine = 0;
        int cur = 0;
        for (int i = 0; i < s.length(); i++) {
            char ch = s.charAt(i);
            if (ch == '\n' || ch == '\r') {
                if (cur > maxLine) maxLine = cur;
                cur = 0;
            } else {
                cur += (ch > 127 ? 2 : 1);
            }
        }
        return Math.max(maxLine, cur);
    }

    private static byte[] writeWorkbookBytes(XSSFWorkbook wb) throws IOException {
        ByteArrayOutputStream baos = new ByteArrayOutputStream(16384);
        wb.write(baos);
        return baos.toByteArray();
    }

    private static Sheet findSheetFlexible(Workbook wb, String exactName, List<String> aliases) {
        Sheet s = wb.getSheet(exactName);
        if (s != null) return s;
        for (int i = 0; i < wb.getNumberOfSheets(); i++) {
            String sn = wb.getSheetName(i);
            if (sn == null) continue;
            String norm = normalizeHeaderKey(sn);
            for (String a : aliases) {
                if (norm.equals(normalizeHeaderKey(a))) {
                    return wb.getSheetAt(i);
                }
            }
        }
        return null;
    }

    private static class HeaderIndex {
        final int headerRowIdx;
        final Map<String, Integer> byNormName = new HashMap<String, Integer>();

        HeaderIndex(int headerRowIdx) {
            this.headerRowIdx = headerRowIdx;
        }

        int find(List<String> aliases, int fallbackCol) {
            for (String a : aliases) {
                Integer idx = byNormName.get(normalizeHeaderKey(a));
                if (idx != null) return idx.intValue();
            }
            return fallbackCol;
        }
    }

    private static HeaderIndex resolveHeaderIndex(Sheet sheet, DataFormatter fmt) {
        if (sheet == null) return null;
        int scanMax = Math.min(sheet.getLastRowNum(), 5);
        for (int r = 0; r <= scanMax; r++) {
            Row row = sheet.getRow(r);
            if (row == null) continue;
            HeaderIndex hi = new HeaderIndex(r);
            int lastCell = Math.min(row.getLastCellNum(), MAX_SCAN_COLS);
            for (int c = 0; c < lastCell; c++) {
                String text = getCellText(row, c, fmt);
                if (!text.isEmpty()) {
                    String norm = normalizeHeaderKey(text);
                    if (!hi.byNormName.containsKey(norm)) {
                        hi.byNormName.put(norm, Integer.valueOf(c));
                    }
                }
            }
            if (!hi.byNormName.isEmpty()) {
                return hi;
            }
        }
        return null;
    }

    private static String normalizeHeaderKey(String raw) {
        if (raw == null) return "";
        return raw.replace("\uFEFF", "")
                .replace("\u00A0", "")
                .replaceAll("[\\s_\\-*()（）【】\\[\\]:：/]+", "")
                .toLowerCase(Locale.ROOT);
    }

    private static boolean isRowEmpty(Row row, DataFormatter fmt, int maxCols) {
        if (row == null) return true;
        int limit = Math.min(MAX_SCAN_COLS, Math.max(maxCols, row.getLastCellNum()));
        for (int c = 0; c < limit; c++) {
            if (!getCellRawText(row, c, fmt).isEmpty()) {
                return false;
            }
        }
        return true;
    }

    private static String getCellText(Row row, int colIdx, DataFormatter fmt) {
        String raw = getCellRawText(row, colIdx, fmt);
        return raw.isEmpty() ? "" : raw.replace('\u00A0', ' ').trim();
    }

    /**
     * Reads cell content while preserving intentional whitespace (e.g. single space CONST/defaultVal)
     * and avoiding scientific notation (1.23E+11) for large numeric values.
     */
    private static String getCellRawText(Row row, int colIdx, DataFormatter fmt) {
        if (row == null || colIdx < 0) return "";
        Cell cell = row.getCell(colIdx);
        if (cell == null) return "";
        String val;
        CellType type = cell.getCellType();
        if (type == CellType.STRING) {
            val = cell.getStringCellValue();
        } else if (type == CellType.FORMULA) {
            CellType cached = cell.getCachedFormulaResultType();
            if (cached == CellType.STRING) {
                val = cell.getRichStringCellValue() != null ? cell.getRichStringCellValue().getString() : "";
            } else if (cached == CellType.NUMERIC) {
                val = DateUtil.isCellDateFormatted(cell)
                        ? fmt.formatCellValue(cell)
                        : formatNumericSafely(cell.getNumericCellValue());
            } else if (cached == CellType.BOOLEAN) {
                val = String.valueOf(cell.getBooleanCellValue());
            } else {
                val = cell.getCellFormula();
            }
        } else if (type == CellType.NUMERIC) {
            val = DateUtil.isCellDateFormatted(cell)
                    ? fmt.formatCellValue(cell)
                    : formatNumericSafely(cell.getNumericCellValue());
        } else {
            val = fmt.formatCellValue(cell);
        }
        if (val == null) return "";
        return val.replace("\uFEFF", "");
    }

    private static String formatNumericSafely(double d) {
        if (Double.isNaN(d) || Double.isInfinite(d)) return "";
        BigDecimal bd = BigDecimal.valueOf(d).stripTrailingZeros();
        return bd.scale() <= 0 ? bd.toPlainString() : BigDecimal.valueOf(d).toPlainString();
    }

    private static ParsedJobDraft resolveDraftForRow(String jobCode,
                                                     Map<String, ParsedJobDraft> byCodeUpper,
                                                     ParsedJobDraft singleShorthand) {
        if (!isBlank(jobCode)) {
            return byCodeUpper.get(jobCode.trim().toUpperCase(Locale.ROOT));
        }
        return singleShorthand;
    }

    private static MappingJobDsl.TargetTableSpec getOrCreateTargetSpec(ParsedJobDraft draft,
                                                                       String tableName,
                                                                       MigProject project) {
        String key = tableName.trim().toUpperCase(Locale.ROOT);
        MappingJobDsl.TargetTableSpec existing = draft.targetByNameUpper.get(key);
        if (existing != null) {
            return existing;
        }
        String tid = "tgt_" + (draft.dsl.getTargets().size() + 1);
        MappingJobDsl.TargetTableSpec ts = createDefaultTargetSpec(
                tid,
                project != null ? project.getTargetSchema() : null,
                tableName.trim(),
                draft.primaryWriteMode,
                draft.primaryPreCleanMode);
        draft.dsl.getTargets().add(ts);
        draft.targetByNameUpper.put(key, ts);
        return ts;
    }

    private static MappingJobDsl.TargetTableSpec createDefaultTargetSpec(String targetId, String schema,
                                                                         String table, String writeMode,
                                                                         String preCleanMode) {
        MappingJobDsl.TargetTableSpec ts = new MappingJobDsl.TargetTableSpec();
        ts.setTargetId(targetId);
        ts.setSchema(schema);
        ts.setTable(table);
        MappingJobDsl.WriteStrategySpec ws = new MappingJobDsl.WriteStrategySpec();
        ws.setWriteMode(!isBlank(writeMode) ? writeMode : "AUTO");
        ws.setPreCleanMode(!isBlank(preCleanMode) ? preCleanMode : "NONE");
        ws.setBatchSize(5000);
        ts.setWriteStrategy(ws);
        ts.setPkStrategy(new MappingJobDsl.PkStrategySpec());
        ts.setRouteCondition("true");
        return ts;
    }

    private static String buildTargetRuleExtConfig(MappingJobDsl.TargetTableSpec ts,
                                                   String primaryWriteMode,
                                                   String primaryPreClean) {
        List<String> parts = new ArrayList<String>();
        MappingJobDsl.PkStrategySpec pk = ts.getPkStrategy();
        if (pk != null) {
            String pm = !isBlank(pk.getMode()) ? pk.getMode().trim().toUpperCase(Locale.ROOT) : "KEEP_SOURCE";
            if (!"KEEP_SOURCE".equals(pm)) {
                parts.add("pkMode=" + pm);
            }
            if (!isBlank(pk.getPkColumn())) {
                parts.add("pkCol=" + pk.getPkColumn().trim());
            }
            if (!isBlank(pk.getSequenceName())) {
                parts.add("seq=" + pk.getSequenceName().trim());
            }
            if (!pk.isAutoSyncSeq()) {
                parts.add("autoSyncSeq=false");
            }
        }
        MappingJobDsl.WriteStrategySpec ws = ts.getWriteStrategy();
        if (ws != null) {
            String wm = !isBlank(ws.getWriteMode()) ? ws.getWriteMode().trim().toUpperCase(Locale.ROOT) : "AUTO";
            String pc = !isBlank(ws.getPreCleanMode()) ? ws.getPreCleanMode().trim().toUpperCase(Locale.ROOT) : "NONE";
            if (!wm.equalsIgnoreCase(primaryWriteMode)) {
                parts.add("writeMode=" + wm);
            }
            if (!pc.equalsIgnoreCase(primaryPreClean)) {
                parts.add("preClean=" + pc);
            }
            if (ws.getBatchSize() > 0 && ws.getBatchSize() != 5000) {
                parts.add("batchSize=" + ws.getBatchSize());
            }
        }
        MappingJobDsl.RowExplodeSpec exp = ts.getRowExplode();
        if (exp != null && exp.isEnabled()) {
            String eMode = !isBlank(exp.getMode()) ? exp.getMode().trim().toUpperCase(Locale.ROOT) : "COLUMNS";
            String cols = joinStrings(exp.getSourceCols(), ",");
            String delim = encodeExplodeToken(exp.getDelimiter() != null ? exp.getDelimiter() : ",");
            String alias = !isBlank(exp.getItemAlias()) ? exp.getItemAlias().trim() : "item";
            parts.add("explode=" + eMode + ":" + cols + ":" + delim + ":" + alias + ":" + exp.isSkipEmpty());
        }
        return joinStrings(parts, "; ");
    }

    private static void applyTargetRuleExtConfig(MappingJobDsl.TargetTableSpec ts, String extCfg,
                                                 int excelRow, List<ExcelImportIssue> issues) {
        Map<String, String> kv = parseKvConfig(extCfg);
        if (ts.getPkStrategy() == null) ts.setPkStrategy(new MappingJobDsl.PkStrategySpec());
        if (ts.getWriteStrategy() == null) ts.setWriteStrategy(new MappingJobDsl.WriteStrategySpec());

        String pkMode = kv.get("pkmode");
        if (!isBlank(pkMode)) {
            String up = pkMode.trim().toUpperCase(Locale.ROOT);
            if (VALID_PK_MODES.contains(up)) {
                ts.getPkStrategy().setMode(up);
            } else {
                issues.add(issue("WARN", SHEET_RULES, excelRow, "扩展配置", "不支持的 pkMode=" + pkMode));
            }
        }
        String pkCol = firstNonBlank(kv.get("pkcol"), kv.get("pkcolumn"));
        if (!isBlank(pkCol)) {
            ts.getPkStrategy().setPkColumn(pkCol.trim());
        }
        String seq = firstNonBlank(kv.get("seq"), kv.get("sequencename"));
        if (!isBlank(seq)) {
            ts.getPkStrategy().setSequenceName(seq.trim());
        }
        String autoSync = kv.get("autosyncseq");
        if (!isBlank(autoSync)) {
            ts.getPkStrategy().setAutoSyncSeq(!"false".equalsIgnoreCase(autoSync.trim()) && !"0".equals(autoSync.trim()));
        }

        String wm = kv.get("writemode");
        if (!isBlank(wm)) {
            String normWm = normalizeWriteMode(wm);
            if (normWm != null) {
                ts.getWriteStrategy().setWriteMode(normWm);
            } else {
                issues.add(issue("WARN", SHEET_RULES, excelRow, "扩展配置", "不支持的 writeMode=" + wm + "，已忽略"));
            }
        }
        String pc = firstNonBlank(kv.get("preclean"), kv.get("precleanmode"));
        if (!isBlank(pc)) {
            String normPc = normalizePreCleanMode(pc);
            if (normPc != null) {
                ts.getWriteStrategy().setPreCleanMode(normPc);
            } else {
                issues.add(issue("WARN", SHEET_RULES, excelRow, "扩展配置", "不支持的 preClean=" + pc + "，已忽略"));
            }
        }
        String bs = kv.get("batchsize");
        if (!isBlank(bs)) {
            int n = parsePositiveInt(bs, 0);
            if (n > 0) {
                ts.getWriteStrategy().setBatchSize(n);
            } else {
                issues.add(issue("WARN", SHEET_RULES, excelRow, "扩展配置", "无效的 batchSize=" + bs + "，已忽略"));
            }
        }

        String explodeRaw = kv.get("explode");
        if (!isBlank(explodeRaw)) {
            String[] parts = explodeRaw.split(":", -1);
            MappingJobDsl.RowExplodeSpec exp = new MappingJobDsl.RowExplodeSpec();
            exp.setEnabled(true);
            if (parts.length >= 1 && !parts[0].trim().isEmpty()) {
                exp.setMode(parts[0].trim().toUpperCase(Locale.ROOT));
            }
            if (parts.length >= 2 && !parts[1].trim().isEmpty()) {
                exp.setSourceCols(splitCsvTokens(parts[1]));
            }
            if (parts.length >= 3) {
                exp.setDelimiter(decodeExplodeToken(parts[2]));
            }
            if (parts.length >= 4 && !parts[3].trim().isEmpty()) {
                exp.setItemAlias(parts[3].trim());
            }
            if (parts.length >= 5 && !parts[4].trim().isEmpty()) {
                exp.setSkipEmpty(!"false".equalsIgnoreCase(parts[4].trim()) && !"0".equals(parts[4].trim()));
            }
            ts.setRowExplode(exp);
        }
    }

    private static String encodeExplodeToken(String s) {
        if (s == null) return "";
        return s.replace("%", "%25")
                .replace(":", "%3A")
                .replace(";", "%3B")
                .replace("；", "%EF%BC%9B");
    }

    private static String decodeExplodeToken(String s) {
        if (s == null) return "";
        return s.replace("%EF%BC%9B", "；")
                .replace("%ef%bc%9b", "；")
                .replace("%3B", ";")
                .replace("%3b", ";")
                .replace("%3A", ":")
                .replace("%3a", ":")
                .replace("%25", "%");
    }

    private static Map<String, String> parseKvConfig(String raw) {
        Map<String, String> map = new LinkedHashMap<String, String>();
        if (isBlank(raw)) return map;
        String[] segments = raw.split("[;；]");
        for (String seg : segments) {
            if (isBlank(seg)) continue;
            int eq = seg.indexOf('=');
            if (eq <= 0) continue;
            String k = seg.substring(0, eq).trim().toLowerCase(Locale.ROOT);
            String v = seg.substring(eq + 1).trim();
            if (!k.isEmpty()) {
                map.put(k, v);
            }
        }
        return map;
    }

    private static String formatUnionCells(List<MappingJobDsl.UnionCellSpec> cells) {
        if (cells == null || cells.isEmpty()) return "";
        List<String> parts = new ArrayList<String>(cells.size());
        for (MappingJobDsl.UnionCellSpec c : cells) {
            if (c == null) {
                parts.add("NULL");
                continue;
            }
            String kind = !isBlank(c.getKind()) ? c.getKind().trim().toUpperCase(Locale.ROOT) : "COLUMN";
            if ("NULL".equals(kind)) {
                parts.add("NULL");
            } else if ("CONST".equals(kind)) {
                // Escape backslash BEFORE pipe so CONST values with '|' or '\' round-trip losslessly
                String v = c.getValue() != null
                        ? c.getValue().replace("\\", "\\\\").replace("|", "\\|")
                        : "";
                parts.add("CONST:" + v);
            } else {
                String v = c.getValue() != null ? c.getValue().trim() : "";
                parts.add("COLUMN:" + v);
            }
        }
        return joinStrings(parts, " | ");
    }

    private static List<MappingJobDsl.UnionCellSpec> parseUnionCells(String raw) {
        List<MappingJobDsl.UnionCellSpec> cells = new ArrayList<MappingJobDsl.UnionCellSpec>();
        if (isBlank(raw)) return cells;
        List<String> tokens = new ArrayList<String>();
        StringBuilder cur = new StringBuilder();
        for (int i = 0; i < raw.length(); i++) {
            char ch = raw.charAt(i);
            if (ch == '\\' && i + 1 < raw.length()) {
                char next = raw.charAt(i + 1);
                if (next == '\\' || next == '|') {
                    cur.append(next);
                    i++;
                    continue;
                }
            }
            if (ch == '|') {
                tokens.add(cur.toString());
                cur.setLength(0);
            } else {
                cur.append(ch);
            }
        }
        tokens.add(cur.toString());

        for (String p : tokens) {
            String tok = p.trim();
            MappingJobDsl.UnionCellSpec cell = new MappingJobDsl.UnionCellSpec();
            if (tok.isEmpty() || "NULL".equalsIgnoreCase(tok) || "-".equals(tok)) {
                cell.setKind("NULL");
                cell.setValue(null);
            } else if (tok.length() >= 6 && tok.substring(0, 6).equalsIgnoreCase("CONST:")) {
                cell.setKind("CONST");
                cell.setValue(tok.substring(6).trim());
            } else if (tok.length() >= 7 && tok.substring(0, 7).equalsIgnoreCase("COLUMN:")) {
                cell.setKind("COLUMN");
                cell.setValue(tok.substring(7).trim());
            } else {
                cell.setKind("COLUMN");
                cell.setValue(tok);
            }
            cells.add(cell);
        }
        return cells;
    }

    private Map<String, TableMeta> fetchTableMetaBestEffort(Long dsId, String schema, Collection<String> tables) {
        Map<String, TableMeta> out = new HashMap<String, TableMeta>();
        if (dsId == null || tables == null || tables.isEmpty()) {
            return out;
        }
        try {
            Map<String, TableMeta> batch = metadataService.inspectTablesBatch(dsId, schema, tables);
            if (batch != null) {
                for (Map.Entry<String, TableMeta> e : batch.entrySet()) {
                    TableMeta tm = e.getValue();
                    if (tm != null && !isBlank(tm.getTableName())) {
                        out.put(tm.getTableName().trim().toUpperCase(Locale.ROOT), tm);
                    }
                    if (!isBlank(e.getKey()) && tm != null) {
                        out.put(e.getKey().trim().toUpperCase(Locale.ROOT), tm);
                    }
                }
            }
        } catch (Exception ex) {
            log.debug("最佳努力读取元数据失败 (dsId={}, schema={}): {}", dsId, schema, ex.getMessage());
        }
        return out;
    }

    private static void collectReferencedTables(MappingJobDsl dsl, Set<String> srcOut, Set<String> tgtOut) {
        if (dsl == null) return;
        MappingJobDsl.SourceSpec src = dsl.getSource();
        if (src != null) {
            if (src.getBaseTable() != null && !isBlank(src.getBaseTable().getTable())) {
                srcOut.add(src.getBaseTable().getTable().trim());
            }
            if (src.getJoins() != null) {
                for (MappingJobDsl.JoinSpec j : src.getJoins()) {
                    if (j != null && !isBlank(j.getTable())) {
                        srcOut.add(j.getTable().trim());
                    }
                }
            }
            if (src.getUnionSources() != null) {
                for (MappingJobDsl.UnionSourceSpec u : src.getUnionSources()) {
                    if (u != null && !isBlank(u.getTable())) {
                        srcOut.add(u.getTable().trim());
                    }
                }
            }
        }
        if (dsl.getTargets() != null) {
            for (MappingJobDsl.TargetTableSpec ts : dsl.getTargets()) {
                if (ts != null && !isBlank(ts.getTable())) {
                    tgtOut.add(ts.getTable().trim());
                }
            }
        }
    }

    private static void collectReferencedDictKeys(MappingJobDsl dsl, Set<String> outUpper) {
        if (dsl == null) return;
        if (dsl.getContextVars() != null) {
            for (MappingJobDsl.ContextVarSpec cv : dsl.getContextVars()) {
                if (cv != null) collectDictCalls(cv.getExpr(), outUpper);
            }
        }
        if (dsl.getIdMappingOutput() != null && dsl.getIdMappingOutput().isEnabled()) {
            collectDictCalls(dsl.getIdMappingOutput().getOldKeyExpr(), outUpper);
            collectDictCalls(dsl.getIdMappingOutput().getNewKeyExpr(), outUpper);
        }
        if (dsl.getTargets() != null) {
            for (MappingJobDsl.TargetTableSpec ts : dsl.getTargets()) {
                if (ts == null) continue;
                collectDictCalls(ts.getRouteCondition(), outUpper);
                if (ts.getFieldMappings() != null) {
                    for (MappingJobDsl.FieldMappingSpec fm : ts.getFieldMappings()) {
                        if (fm == null) continue;
                        if (!isBlank(fm.getDictCode())) {
                            outUpper.add(fm.getDictCode().trim().toUpperCase(Locale.ROOT));
                        }
                        collectDictCalls(fm.getExpr(), outUpper);
                    }
                }
            }
        }
    }

    private static void collectDictCalls(String expr, Set<String> outUpper) {
        if (isBlank(expr)) return;
        Matcher m = DICT_CALL_PATTERN.matcher(expr);
        while (m.find()) {
            String k = m.group(1);
            if (!isBlank(k)) outUpper.add(k.trim().toUpperCase(Locale.ROOT));
        }
    }

    private static void normalizeDslSchemas(MappingJobDsl dsl, MigProject project) {
        if (dsl == null || project == null) return;
        String srcSchema = !isBlank(project.getSourceSchema()) ? project.getSourceSchema().trim() : null;
        String tgtSchema = !isBlank(project.getTargetSchema()) ? project.getTargetSchema().trim() : null;
        if (dsl.getSource() != null) {
            MappingJobDsl.SourceSpec src = dsl.getSource();
            if (src.getBaseTable() != null && isBlank(src.getBaseTable().getSchema())) {
                src.getBaseTable().setSchema(srcSchema);
            }
            if (src.getJoins() != null) {
                for (MappingJobDsl.JoinSpec j : src.getJoins()) {
                    if (j != null && isBlank(j.getSchema())) {
                        j.setSchema(srcSchema);
                    }
                }
            }
            if (src.getUnionSources() != null) {
                for (MappingJobDsl.UnionSourceSpec u : src.getUnionSources()) {
                    if (u != null && isBlank(u.getSchema())) {
                        u.setSchema(srcSchema);
                    }
                }
            }
        }
        if (dsl.getTargets() != null) {
            for (MappingJobDsl.TargetTableSpec ts : dsl.getTargets()) {
                if (ts != null && isBlank(ts.getSchema())) {
                    ts.setSchema(tgtSchema);
                }
            }
        }
    }

    private static ColumnMeta findColumnMeta(TableMeta tm, String colName) {
        if (tm == null || tm.getColumns() == null || isBlank(colName)) return null;
        String bare = stripAlias(colName.trim());
        for (ColumnMeta c : tm.getColumns()) {
            if (c != null && c.getName() != null && c.getName().equalsIgnoreCase(bare)) {
                return c;
            }
        }
        return null;
    }

    private static ColumnMeta findSourceColumnMeta(Map<String, TableMeta> aliasMetaMap, String srcCol) {
        if (aliasMetaMap == null || aliasMetaMap.isEmpty() || isBlank(srcCol)) return null;
        String trimmed = srcCol.trim();
        int dot = trimmed.indexOf('.');
        if (dot > 0) {
            String alias = trimmed.substring(0, dot).trim().toLowerCase(Locale.ROOT);
            String col = trimmed.substring(dot + 1).trim();
            return findColumnMeta(aliasMetaMap.get(alias), col);
        }
        return findColumnMeta(aliasMetaMap.get(""), trimmed);
    }

    private static Map<String, ColumnMeta> buildColumnMapLower(TableMeta tm) {
        Map<String, ColumnMeta> map = new HashMap<String, ColumnMeta>();
        if (tm != null && tm.getColumns() != null) {
            for (ColumnMeta c : tm.getColumns()) {
                if (c != null && !isBlank(c.getName())) {
                    map.put(c.getName().trim().toLowerCase(Locale.ROOT), c);
                }
            }
        }
        return map;
    }

    private static String formatColumnNativeType(ColumnMeta c) {
        if (c == null) return "";
        String nt = !isBlank(c.getNativeType()) ? c.getNativeType().trim() : "";
        if (nt.isEmpty()) {
            return c.getCanonicalType() != null ? c.getCanonicalType().name() : "";
        }
        if (nt.contains("(")) {
            return nt;
        }
        String up = nt.toUpperCase(Locale.ROOT);
        if (up.contains("CHAR") || up.contains("VAR")) {
            int len = c.getCharLength() > 0 ? c.getCharLength() : c.getLength();
            return len > 0 ? (nt + "(" + len + ")") : nt;
        }
        if (up.contains("NUM") || up.contains("DEC")) {
            if (c.getPrecision() > 0) {
                return c.getScale() > 0
                        ? (nt + "(" + c.getPrecision() + "," + c.getScale() + ")")
                        : (nt + "(" + c.getPrecision() + ")");
            }
        }
        return nt;
    }

    private static String inferMappingType(MappingJobDsl dsl) {
        int srcCount = 1;
        if (dsl != null && dsl.getSource() != null) {
            String mode = dsl.getSource().getMode();
            if ("JOIN".equalsIgnoreCase(mode) && dsl.getSource().getJoins() != null) {
                srcCount += dsl.getSource().getJoins().size();
            } else if ("UNION".equalsIgnoreCase(mode) && dsl.getSource().getUnionSources() != null) {
                srcCount = Math.max(1, dsl.getSource().getUnionSources().size());
            } else if ("CUSTOM_SQL".equalsIgnoreCase(mode) && dsl.getSource().getCustomSql() != null) {
                String up = dsl.getSource().getCustomSql().toUpperCase(Locale.ROOT);
                if (up.contains(" JOIN ") || up.contains(" UNION ")) {
                    srcCount = 2;
                }
            }
        }
        int tgtCount = (dsl != null && dsl.getTargets() != null) ? Math.max(1, dsl.getTargets().size()) : 1;
        if (srcCount == 1 && tgtCount == 1) return "ONE_TO_ONE";
        if (srcCount > 1 && tgtCount == 1) return "N_TO_ONE";
        if (srcCount == 1 && tgtCount > 1) return "ONE_TO_N";
        return "M_TO_N";
    }

    private static String buildSourceSummary(MappingJobDsl.SourceSpec src) {
        if (src == null) return "";
        String mode = !isBlank(src.getMode()) ? src.getMode().trim().toUpperCase(Locale.ROOT) : "SINGLE";
        if ("CUSTOM_SQL".equals(mode)) {
            return "自定义 SQL";
        }
        if ("UNION".equals(mode)) {
            List<MappingJobDsl.UnionSourceSpec> us = src.getUnionSources();
            int cnt = us != null ? us.size() : 0;
            if (cnt == 1 && !isBlank(us.get(0).getTable())) return us.get(0).getTable().trim();
            if (cnt == 2 && !isBlank(us.get(0).getTable()) && !isBlank(us.get(1).getTable())) {
                return us.get(0).getTable().trim() + " ∪ " + us.get(1).getTable().trim();
            }
            return "UNION (" + cnt + " 表)";
        }
        String baseTbl = (src.getBaseTable() != null && !isBlank(src.getBaseTable().getTable()))
                ? src.getBaseTable().getTable().trim() : "";
        if ("JOIN".equals(mode)) {
            int jCnt = src.getJoins() != null ? src.getJoins().size() : 0;
            if (jCnt == 1 && !isBlank(src.getJoins().get(0).getTable())) {
                return baseTbl + " ⋈ " + src.getJoins().get(0).getTable().trim();
            }
            return baseTbl + (jCnt > 0 ? (" JOIN +" + jCnt) : "");
        }
        return baseTbl;
    }

    private static String normalizeSourceMode(String raw) {
        if (isBlank(raw)) return "SINGLE";
        String up = raw.trim().toUpperCase(Locale.ROOT).replace(" ", "_");
        if (VALID_SOURCE_MODES.contains(up)) return up;
        if ("单表".equals(up) || "1:1".equals(up)) return "SINGLE";
        if ("多表关联".equals(up) || "关联".equals(up)) return "JOIN";
        if ("纵向合并".equals(up) || "合并".equals(up) || "UNION_ALL".equals(up)) return "UNION";
        if ("自定义SQL".equalsIgnoreCase(raw.trim()) || "SQL".equals(up)) return "CUSTOM_SQL";
        return null;
    }

    private static String normalizeWriteMode(String raw) {
        if (isBlank(raw)) return "AUTO";
        String up = raw.trim().toUpperCase(Locale.ROOT).replace(" ", "_");
        return VALID_WRITE_MODES.contains(up) ? up : null;
    }

    private static String normalizePreCleanMode(String raw) {
        if (isBlank(raw)) return "NONE";
        String up = raw.trim().toUpperCase(Locale.ROOT);
        if (VALID_PRE_CLEAN_MODES.contains(up)) return up;
        if ("否".equals(up) || "NO".equals(up) || "FALSE".equals(up) || "不清空".equals(up)) return "NONE";
        if ("是".equals(up) || "YES".equals(up) || "TRUE".equals(up) || "清空".equals(up)) return "TRUNCATE";
        return null;
    }

    private static String normalizeJoinType(String raw) {
        if (isBlank(raw)) return "LEFT_JOIN";
        String up = raw.trim().toUpperCase(Locale.ROOT).replace(" ", "_");
        if (VALID_JOIN_TYPES.contains(up)) return up;
        if ("LEFT".equals(up) || "LEFT_OUTER_JOIN".equals(up)) return "LEFT_JOIN";
        if ("INNER".equals(up) || "JOIN".equals(up)) return "INNER_JOIN";
        if ("RIGHT".equals(up) || "RIGHT_OUTER_JOIN".equals(up)) return "RIGHT_JOIN";
        return null;
    }

    private static String normalizeFieldMode(String raw, String srcCol, String exprOrConst, String dictCode) {
        if (isBlank(raw)) {
            if (!isBlank(dictCode)) return "DICT";
            if (!isBlank(exprOrConst) && isBlank(srcCol)) {
                return (exprOrConst.contains("(") || exprOrConst.contains("$ctx") || exprOrConst.contains("?")) ? "EXPR" : "CONST";
            }
            return "DIRECT";
        }
        String up = raw.trim().toUpperCase(Locale.ROOT);
        if ("DIRECT".equals(up) || "直连".equals(up) || "直接映射".equals(up) || "同名".equals(up) || "TRANSFORM".equals(up)) {
            return "DIRECT";
        }
        if ("EXPR".equals(up) || "EXPRESSION".equals(up) || "表达式".equals(up) || "公式".equals(up)) {
            return "EXPR";
        }
        if ("DICT".equals(up) || "DICTIONARY".equals(up) || "字典".equals(up) || "码表".equals(up) || "字典翻译".equals(up)) {
            return "DICT";
        }
        if ("CONST".equals(up) || "CONSTANT".equals(up) || "常量".equals(up) || "固定值".equals(up)) {
            return "CONST";
        }
        if ("SKIP".equals(up) || "IGNORE".equals(up) || "忽略".equals(up) || "不迁移".equals(up) || "跳过".equals(up)) {
            return "SKIP";
        }
        return null;
    }

    private static String normalizeExceedLen(String raw) {
        if (isBlank(raw)) return "ERROR";
        String up = raw.trim().toUpperCase(Locale.ROOT);
        if (VALID_EXCEED_LEN.contains(up)) return up;
        if ("报错".equals(up) || "入脏数据".equals(up)) return "ERROR";
        if ("截断".equals(up) || "自动截断".equals(up)) return "TRUNCATE";
        return null;
    }

    private static List<String> splitCsvTokens(String raw) {
        List<String> out = new ArrayList<String>();
        if (isBlank(raw)) return out;
        String[] parts = raw.split("[,，;；\\n]+");
        for (String p : parts) {
            String t = p.trim();
            if (!t.isEmpty()) out.add(t);
        }
        return out;
    }

    private static List<String> splitTransforms(String raw) {
        List<String> out = new ArrayList<String>();
        if (isBlank(raw)) return out;
        // Split on commas outside parentheses (e.g. TRIM,FORMAT_DATE(yyyy-MM-dd),TO_DECIMAL(2))
        int depth = 0;
        StringBuilder cur = new StringBuilder();
        for (int i = 0; i < raw.length(); i++) {
            char c = raw.charAt(i);
            if (c == '(') depth++;
            else if (c == ')' && depth > 0) depth--;
            if ((c == ',' || c == '，' || c == ';' || c == '；') && depth == 0) {
                String tok = cur.toString().trim();
                if (!tok.isEmpty()) out.add(tok);
                cur.setLength(0);
            } else {
                cur.append(c);
            }
        }
        String tail = cur.toString().trim();
        if (!tail.isEmpty()) out.add(tail);
        return out;
    }

    private static List<String> dedupTrimList(List<String> list) {
        List<String> out = new ArrayList<String>();
        if (list == null) return out;
        Set<String> seen = new LinkedHashSet<String>();
        for (String s : list) {
            if (!isBlank(s)) {
                String t = s.trim();
                if (seen.add(t.toUpperCase(Locale.ROOT))) {
                    out.add(t);
                }
            }
        }
        return out;
    }

    private static String pickUniqueJobCode(String baseCode, Set<String> usedCodesUpper) {
        String cleanBase = baseCode != null ? baseCode.trim() : "";
        if (cleanBase.isEmpty()) cleanBase = "JOB_XLS_" + System.currentTimeMillis();
        if (cleanBase.length() > 64) cleanBase = cleanBase.substring(0, 64);
        String candidate = cleanBase;
        int idx = 2;
        while (usedCodesUpper.contains(candidate.toUpperCase(Locale.ROOT))) {
            String suf = "_" + (idx++);
            int maxLen = Math.max(1, 64 - suf.length());
            candidate = (cleanBase.length() > maxLen ? cleanBase.substring(0, maxLen) : cleanBase) + suf;
        }
        return candidate;
    }

    private static String pickUniqueJobName(String baseName, Set<String> usedNamesLower) {
        String cleanBase = baseName != null ? baseName.trim() : "";
        if (cleanBase.isEmpty()) cleanBase = "Excel导入任务";
        if (cleanBase.length() > 128) cleanBase = cleanBase.substring(0, 128);
        String candidate = cleanBase;
        int idx = 2;
        while (usedNamesLower.contains(candidate.toLowerCase(Locale.ROOT))) {
            String suf = " (" + (idx++) + ")";
            int maxLen = Math.max(1, 128 - suf.length());
            candidate = (cleanBase.length() > maxLen ? cleanBase.substring(0, maxLen) : cleanBase) + suf;
        }
        return candidate;
    }

    private static String sanitizeCode(String raw) {
        String s = raw.trim().replaceAll("[^A-Za-z0-9_]", "_").toUpperCase(Locale.ROOT);
        return s.length() > 48 ? s.substring(0, 48) : s;
    }

    private static String sanitizeFileToken(String raw) {
        if (isBlank(raw)) return "export";
        String s = raw.trim().replaceAll("[^A-Za-z0-9_\\-]", "_");
        return s.isEmpty() ? "export" : (s.length() > 60 ? s.substring(0, 60) : s);
    }

    private static int parsePositiveInt(String raw, int fallback) {
        if (isBlank(raw)) return fallback;
        try {
            int n = Integer.parseInt(raw.trim());
            return n > 0 ? n : fallback;
        } catch (NumberFormatException e) {
            return fallback;
        }
    }

    private static String stripAlias(String col) {
        int dot = col.lastIndexOf('.');
        return dot > 0 ? col.substring(dot + 1).trim() : col.trim();
    }

    private static String joinStrings(List<String> list, String sep) {
        if (list == null || list.isEmpty()) return "";
        StringBuilder sb = new StringBuilder();
        for (String item : list) {
            if (item == null) continue;
            String t = item.trim();
            if (t.isEmpty()) continue;
            if (sb.length() > 0) sb.append(sep);
            sb.append(t);
        }
        return sb.toString();
    }

    private static String firstNonBlank(String... vals) {
        if (vals == null) return null;
        for (String v : vals) {
            if (!isBlank(v)) return v;
        }
        return null;
    }

    private static boolean isBlank(String s) {
        return s == null || s.trim().isEmpty();
    }

    private static String safeStr(String s) {
        return s == null ? "" : s.trim();
    }

    private static String safeShortMsg(String msg) {
        if (isBlank(msg)) return "连接失败";
        return truncate(msg.trim(), 120);
    }

    private static String truncate(String s, int maxLen) {
        if (s == null) return "";
        return s.length() <= maxLen ? s : s.substring(0, maxLen) + "...";
    }

    private static ExcelImportIssue issue(String severity, String sheet, Integer row, String column, String message) {
        ExcelImportIssue iss = new ExcelImportIssue();
        iss.setSeverity(severity);
        iss.setSheet(sheet);
        iss.setRow(row);
        iss.setColumn(column);
        iss.setMessage(message);
        return iss;
    }

    // =========================================================================
    // Internal Helper Classes & Public DTOs
    // =========================================================================

    private static class DbPreflightContext {
        boolean sourceReachable = false;
        boolean targetReachable = false;
        final Map<String, String> sourceTableRealNameByUpper = new HashMap<String, String>();
        final Map<String, TableMeta> sourceMetaByUpper = new HashMap<String, TableMeta>();
        final Map<String, String> targetTableRealNameByUpper = new HashMap<String, String>();
        final Map<String, TableMeta> targetMetaByUpper = new HashMap<String, TableMeta>();
    }

    private static class OrderedUnionBranch {
        final int order;
        final int excelRow;
        final MappingJobDsl.UnionSourceSpec spec;

        OrderedUnionBranch(int order, int excelRow, MappingJobDsl.UnionSourceSpec spec) {
            this.order = order;
            this.excelRow = excelRow;
            this.spec = spec;
        }
    }

    private static class ParsedJobDraft {
        int excelRow;
        String jobCode;
        String jobName;
        String primaryWriteMode = "AUTO";
        String primaryPreCleanMode = "NONE";
        int skippedFieldCount = 0;
        MappingJobDsl dsl;
        Integer idMapRow;
        final Map<String, MappingJobDsl.TargetTableSpec> targetByNameUpper = new LinkedHashMap<String, MappingJobDsl.TargetTableSpec>();
        final List<OrderedUnionBranch> unionBranches = new ArrayList<OrderedUnionBranch>();
        final Map<MappingJobDsl.JoinSpec, Integer> joinRowMap = new HashMap<MappingJobDsl.JoinSpec, Integer>();
        final Map<MappingJobDsl.UnionSourceSpec, Integer> unionBranchRowMap = new HashMap<MappingJobDsl.UnionSourceSpec, Integer>();
        final Map<MappingJobDsl.UnionColumnSpec, Integer> unionColRowMap = new HashMap<MappingJobDsl.UnionColumnSpec, Integer>();
        final Map<MappingJobDsl.ContextVarSpec, Integer> ctxVarRowMap = new HashMap<MappingJobDsl.ContextVarSpec, Integer>();
        final Map<MappingJobDsl.TargetTableSpec, Integer> targetRuleRowMap = new HashMap<MappingJobDsl.TargetTableSpec, Integer>();
        final Map<MappingJobDsl.FieldMappingSpec, Integer> fieldRowMap = new HashMap<MappingJobDsl.FieldMappingSpec, Integer>();
        final List<String> autoFixes = new ArrayList<String>();
        final List<ExcelImportIssue> issues = new ArrayList<ExcelImportIssue>();
    }

    private static class CommitPlan {
        ExcelCommitJobItem item;
        String action; // CREATE / OVERWRITE / SKIP
        MigMappingJob existing;
        String sourceCode;
        String sourceName;
        String finalCode;
        String finalName;
    }

    @Data
    public static class ExcelBinaryResult {
        private byte[] bytes;
        private String fileName;
        private int jobCount;

        public ExcelBinaryResult(byte[] bytes, String fileName, int jobCount) {
            this.bytes = bytes;
            this.fileName = fileName;
            this.jobCount = jobCount;
        }
    }

    @Data
    public static class ExcelAiPromptKitReq {
        private List<String> sourceTables = new ArrayList<String>();
        private List<String> targetTables = new ArrayList<String>();
        private String mappingScenario = "AUTO";
        private Boolean includeDicts = Boolean.TRUE;
        private String extraNotes;
    }

    @Data
    public static class ExcelAiPromptKitResult {
        private String promptMarkdown;
        private String schemaSummaryMarkdown;
        private int sourceTableCount;
        private int targetTableCount;
        private int dictCount;
        private String suggestedFileName;
    }

    @Data
    public static class ExcelImportIssue {
        private String severity; // ERROR / WARN / INFO
        private String sheet;
        private Integer row;
        private String column;
        private String message;
    }

    @Data
    public static class ExcelPreviewJobItem {
        private int index;
        private String jobCode;
        private String jobName;
        private String mappingType; // ONE_TO_ONE / N_TO_ONE / ONE_TO_N / M_TO_N
        private String sourceMode;
        private String sourceSummary;
        private List<String> targetTables = new ArrayList<String>();
        private int fieldCount;
        private int skippedFieldCount;
        private int contextVarCount;
        private String status; // READY / WARNING / ERROR
        private boolean conflict;
        private String conflictReason;
        private List<String> autoFixes = new ArrayList<String>();
        private List<ExcelImportIssue> issues = new ArrayList<ExcelImportIssue>();
        private MappingJobDsl dsl;
        private List<String> dependsOn = new ArrayList<String>();
    }

    @Data
    public static class ExcelImportPreviewResult {
        private String fileName;
        private int totalJobs;
        private int readyJobs;
        private int warningJobs;
        private int errorJobs;
        private int parsedDictCount;
        private List<ExcelImportIssue> globalIssues = new ArrayList<ExcelImportIssue>();
        private List<ExcelPreviewJobItem> jobs = new ArrayList<ExcelPreviewJobItem>();
        private List<DictService.DictGroupVo> dicts = new ArrayList<DictService.DictGroupVo>();
    }

    @Data
    public static class ExcelCommitJobItem {
        private String jobCode;
        private String jobName;
        private List<String> dependsOn = new ArrayList<String>();
        private MappingJobDsl dsl;
        private Boolean hasErrors;
    }

    @Data
    public static class ExcelImportCommitReq {
        private List<ExcelCommitJobItem> jobs = new ArrayList<ExcelCommitJobItem>();
        private List<DictService.DictGroupVo> dicts = new ArrayList<DictService.DictGroupVo>();
        private String conflictStrategy = "RENAME"; // SKIP / OVERWRITE / RENAME
        private Boolean importDicts = Boolean.TRUE;
        private Boolean allowDraftOnError = Boolean.TRUE;
    }

    @Data
    public static class ExcelImportCommitResult {
        private int createdCount;
        private int overwrittenCount;
        private int skippedCount;
        private int draftCount;
        private int failedCount;
        private int importedDictsCount;
        private List<String> createdJobCodes = new ArrayList<String>();
        private List<String> draftJobCodes = new ArrayList<String>();
        private List<String> errors = new ArrayList<String>();
    }
}
