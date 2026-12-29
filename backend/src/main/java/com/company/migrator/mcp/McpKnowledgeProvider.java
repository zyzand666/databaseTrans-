package com.company.migrator.mcp;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import org.springframework.stereotype.Component;

/**
 * 面向 128k 上下文大模型的精炼 DSL 权威知识库与专家 Prompt 提供器。
 * 同时驱动 MCP Resources、MCP Prompts 与 {@code mig_query_platform(sections=["dslGuide"])}。
 */
@Component
public class McpKnowledgeProvider {

    private final Map<String, Object> cachedDslSchema = Collections.unmodifiableMap(buildDslSchemaGuide());
    private final List<String> cachedTransforms = Collections.unmodifiableList(buildTransformsGuide());
    private final Map<String, List<String>> cachedFunctions = Collections.unmodifiableMap(buildFunctionsGuide());
    private final Map<String, Object> cachedPatterns = Collections.unmodifiableMap(buildPatternsGuide());

    public String buildServerInstructions(String profile, int visibleToolCount) {
        boolean readOnly = "readonly".equalsIgnoreCase(profile);
        String roNote = readOnly
                ? "\n【只读安全视图】当前会话处于 readonly 模式，全部写工具已隐藏并在服务端硬拦截。"
                : "";
        return "DB Migrator 异构数据库可视化迁移平台 MCP Server（视图=" + profile + "，共 " + visibleToolCount + " 个高内聚聚合工具；完整标准视图为 12 个工具：7 只读/试跑 + 5 受控配置写）。\n"
                + "【安全边界】本 MCP 仅开放全域查询、只读预览/内存试跑/只读核验，以及项目/字典/映射配置的新增与修改；严禁且不提供任何删除、触发真实写库迁移、执行 DDL/Pre-Post-SQL 或真实修复回写目标库的能力。"
                + roNote + "\n"
                + "【128k 上下文高效编排与答疑铁律（必读）】\n"
                + "0. 回答“怎么在系统里操作/点哪里/填什么”优先查 UI 手册：凡遇同事咨询界面操作、按钮位置、弹窗填法或报错排查，必须先调 mig_query_ui_guide(topic=..., keyword=...)（或读 mig://guide/ui-playbook/{topic}），严格按「左侧菜单/步骤 → 点击哪个按钮 → 打开哪个弹窗/Tab → 每个输入框填什么」作答，严禁编造菜单或按钮名；若已知项目/表名，再顺手查元数据代入真实表名与列名给出可照填示例。\n"
                + "1. 先体检、查血缘与看数据：接手项目先调 mig_query_projects_and_dicts(scope=\"precheck\"/\"lineage\"/\"mappingMemory\"/\"tableSequence\"/\"fieldReviews\") 摸清风险、血缘、业务序列表与待审阅字段；排查源数据极值雷区/隐式外键/全项目任务合规用 mig_design_and_dryrun(action=\"chaosScan\"/\"discoverImplicitFk\"/\"batchLint\"/\"profileColumn\")；临时/废弃老表可用 mig_upsert_project(ignoredTables=[...]) 标记忽略，常规 1:1 表用 batchPreview + mig_batch_generate_jobs（未匹配表可生成停用骨架）。\n"
                + "2. 缺表、缺序列或超长先出只读 DDL：目标库缺表/缺序列调 previewDdl / previewSequences，发现 DATA_TOO_LONG 脏数据调 suggestWidenDdl 或 chaosScan(includeWidenDdl=true) 生成目标方言扩列 SQL 交付 DBA（绝不直接执行 DDL）。\n"
                + "3. 省 Token 查结构、宽表与版本变更：查表结构用 mig_inspect_metadata(projectId=..., side=\"both\", sourceTables=..., targetTables=...) 并行拿齐两端；查宽表任务用 mig_query_jobs(detail) 传 nonDirectOnly=true / fieldKeyword / includeFields=false；查改坏了什么优先用 action=\"snapshotDiff\" 语义对比两版本。\n"
                + "4. 安全修改、批量配置与防覆盖：新建宽表推荐 autoFillRemainingFields=true；改已有任务优先用 patch 并传 expectedVersion 防并发覆盖；未配齐草稿可显式传 forceSave=true；支持批量改配置（batchConfig）、字段审阅消标（resolveFieldReviews）与一键开启主表对照（enableIdMapping）；含 TRUNCATE 须显式传 confirmTruncate=true；改坏可用 rollbackSnapshotId/rollbackToVersion 回滚。\n"
                + "5. 复杂模式、$tgt 联动与清洗 SQL 沙盒：SINGLE/JOIN 源列带 t0./j1. 前缀，UNION 与 CUSTOM_SQL 源列用纯列名（不带 t0.）；写复杂 Aviator 公式先查 dslGuide(guideTopic=\"functions\") 复用 57 个内置函数，并用 action=\"evalExpr\"（支持 targetRows 试算 $tgt.<COL> 同表联动）单条沙盒验证；目标表迁前 Pre-SQL / 迁后 Post-SQL 先调 validatePostSql(explainCheck=true) 只读预检；分组/汇总/轧差/窗口去重/树形递归均用 source.mode=\"CUSTOM_SQL\"；1:N 共享新 ID 用 contextVars + $ctx.newId（带条件分流用 ifElse 防跳号）；跨任务外键用 idMappingOutput + dependsOn + idLookup。\n"
                + "6. 排查脏数据、X 光与分桶核验：排查异常可查 mig_query_runtime_and_audit(scope=\"jobRecentDirty\"/\"rowXRay\"/\"bucketVerify\")，查连接池/备份/调优预设用 mig_query_platform(sections=[\"pools\",\"backups\",\"tuning\"])；创建/修改复杂逻辑后请调 dryRun(sampleSize=5) 内存试跑确认。首次使用先读 mig_query_platform(sections=[\"dslGuide\"], guideTopic=\"patterns\")。";
    }

    public Map<String, Object> getDslGuide(String topic) {
        String key = topic == null || topic.trim().isEmpty() ? "all" : topic.trim().toLowerCase(Locale.ROOT);
        Map<String, Object> out = new LinkedHashMap<String, Object>();
        if ("all".equals(key) || "dslschema".equals(key) || "schema".equals(key)) {
            out.put("dslSchema", cachedDslSchema);
        }
        if ("all".equals(key) || "transforms".equals(key) || "clean".equals(key)) {
            out.put("transforms", cachedTransforms);
        }
        if ("all".equals(key) || "functions".equals(key) || "expr".equals(key)) {
            out.put("aviatorFunctions", cachedFunctions);
        }
        if ("all".equals(key) || "patterns".equals(key) || "examples".equals(key)) {
            out.put("patterns", cachedPatterns);
        }
        if (out.isEmpty()) {
            out.put("dslSchema", cachedDslSchema);
            out.put("patterns", cachedPatterns);
        }
        return out;
    }

    public List<Map<String, Object>> listResources() {
        List<Map<String, Object>> list = new ArrayList<Map<String, Object>>();
        list.add(res("mig://guide/ui-playbook", "DB Migrator Web UI 操作手册目录索引", "覆盖全站菜单、四步工作台、SmartSourcePicker 7 大零代码模式、Pre/Post-SQL、业务序列表、核验排错的权威页面操作指引目录"));
        list.add(res("mig://guide/dsl-schema", "MappingJobDsl 完整结构规范", "源表/联表/UNION/变量/目标表/字段映射/$tgt联动/Pre-Post-SQL/行炸裂/审阅标旗与写入策略字段定义"));
        list.add(res("mig://guide/functions-and-transforms", "Aviator 57 个内置函数与 20+ 种数据清洗规则手册", "覆盖 ID 生成（含 tableSeq 与有序 UUIDv7）、空值分支（含 inList/isTruthy）、字符串、数值金额、日期时间、字典/维表/ID/跨库 SQL 反查与 JSON 提取"));
        list.add(res("mig://guide/patterns", "复杂迁移编排范式模板集", "1:N 共享 $ctx.newId 拆表、$tgt 同表联动、tableSeq 分流防跳号、Pre/Post-SQL 双阶段清洗、跨库反查复用、N:1 JOIN/UNION 合表、跨任务 idLookup 外键还原、行炸裂、增量同步与 CUSTOM_SQL 分组轧差/树形递归范例"));
        list.add(res("mig://live/overview", "当前平台实时概览与数据源清单（脱敏）", "实时系统状态、项目数、任务数与可用数据源 ID/类型/默认 Schema"));
        return list;
    }

    public List<Map<String, Object>> listResourceTemplates() {
        List<Map<String, Object>> list = new ArrayList<Map<String, Object>>();
        list.add(resTemplate("mig://guide/ui-playbook/{topic}", "指定专题的 Web UI 分步操作指南", "按专题 key（navigation/datasources/dicts/prepare_and_ddl/mapping_editor/smart_picker/post_sql/table_seq/dag_and_batch/monitor/dirty_and_verify/excel_and_review/tuning_and_ops/troubleshooting）读取完整界面步骤"));
        list.add(resTemplate("mig://projects/{projectId}/summary", "指定迁移项目摘要与映射域", "按项目 ID 读取项目配置、启用任务数与已定义的 idMappingDomains"));
        list.add(resTemplate("mig://projects/{projectId}/precheck", "指定项目迁前风险预检报告", "按项目 ID 读取缓存的全库 LOB/BYTE 超长/无主键风险汇总"));
        list.add(resTemplate("mig://jobs/{jobId}/dsl", "指定映射任务精简 DSL 与语义体检", "按任务 ID 读取精简 MappingJobDsl 及实时语义校验结果"));
        return list;
    }

    public List<Map<String, Object>> listPrompts() {
        List<Map<String, Object>> list = new ArrayList<Map<String, Object>>();
        list.add(prompt(
                "design_complex_mapping",
                "复杂联表/合表/拆表迁移配置编排助手",
                "根据自然语言业务描述，自动查表结构、推导 $ctx 临时变量/JOIN/UNION/拆表路由并生成可落库映射任务",
                Arrays.asList(
                        promptArg("projectId", "目标迁移项目 ID（可选，未知时先调 mig_query_projects_and_dicts）", false),
                        promptArg("requirement", "业务迁移需求描述（涉及哪些老表、新表及转换逻辑）", true)
                )
        ));
        list.add(prompt(
                "modify_existing_mapping",
                "增量修改已有映射任务助手",
                "使用 patch 局部更新模式安全调整指定字段映射、临时变量、依赖顺序或写入策略，避免宽表丢列",
                Arrays.asList(
                        promptArg("projectId", "项目 ID", false),
                        promptArg("jobKeyword", "任务名、表名或任务编码关键字", true),
                        promptArg("changeRequest", "希望调整的具体逻辑说明", true)
                )
        ));
        list.add(prompt(
                "diagnose_dirty_or_error",
                "脏数据与映射错误只读诊断助手",
                "读取批次脏数据明细与任务 DSL 配置，定位报错根因并给出配置修正方案（不触发重跑）",
                Arrays.asList(
                        promptArg("projectId", "项目 ID", false),
                        promptArg("batchId", "批次 ID（可选）", false)
                )
        ));
        list.add(prompt(
                "batch_onboard_project",
                "整库体检、DDL 预览与批量建任务向导",
                "面向整库迁移项目，按「风险预检 -> 覆盖度盘点 -> 缺表 DDL 预览 -> 智能匹配批量建 1:1 任务」四步高效落地",
                Arrays.asList(
                        promptArg("projectId", "目标迁移项目 ID（可选）", false),
                        promptArg("goal", "补充说明（如表前缀、目标表范围或特殊要求，可选）", false)
                )
        ));
        list.add(prompt(
                "guide_how_to_use",
                "平台界面操作手把手答疑助手",
                "面向同事咨询“某个业务场景在系统里怎么操作、点哪个按钮、打开哪个弹窗、每个输入框填什么”，先检索权威 UI 手册并结合真实项目元数据给出可直接照填的步骤",
                Arrays.asList(
                        promptArg("question", "同事的具体业务问题或操作咨询（如：1拆多表怎么共用主键、业务序列表怎么配、迁前清洗SQL在哪写）", true),
                        promptArg("projectId", "关联项目 ID（可选，传入后可结合真实表名与列名给出可照填值）", false)
                )
        ));
        return list;
    }

    public Map<String, Object> buildPromptResult(String name, Map<String, Object> args) {
        String req = args != null && args.get("requirement") != null ? String.valueOf(args.get("requirement")) : "";
        String projectId = args != null && args.get("projectId") != null ? String.valueOf(args.get("projectId")) : "";
        String jobKw = args != null && args.get("jobKeyword") != null ? String.valueOf(args.get("jobKeyword")) : "";
        String changeReq = args != null && args.get("changeRequest") != null ? String.valueOf(args.get("changeRequest")) : "";
        String batchId = args != null && args.get("batchId") != null ? String.valueOf(args.get("batchId")) : "";
        String goal = args != null && args.get("goal") != null ? String.valueOf(args.get("goal")) : "";
        String question = args != null && args.get("question") != null ? String.valueOf(args.get("question")) : "";

        String text;
        if ("design_complex_mapping".equals(name)) {
            text = "请作为 DB Migrator 迁移架构专家，严格按以下流程完成映射配置：\n"
                    + "1. 若尚未明确项目 ID（当前传入：" + (projectId.isEmpty() ? "未指定" : projectId) + "），先调用 mig_query_projects_and_dicts(scope=\"projects\") 确认项目与来源/目标库。\n"
                    + "2. 调用 mig_inspect_metadata(projectId=..., side=\"both\", tables=[...]) 获取涉及的所有老表与新表精简列结构（列名、类型、PK、NOT NULL、注释）。\n"
                    + "3. 如需字典翻译，先查 mig_query_projects_and_dicts(scope=\"dicts\")；不存在则用 mig_upsert_dict 创建。\n"
                    + "4. 若为 1:N 拆表且共享新主键，在 contextVars 中声明 newId（snowflake() 或 seqNext('主表')），各目标表对应主键/外键列均用 mode=\"EXPR\", expr=\"$ctx.newId\"。\n"
                    + "5. 若为多表 UNION 且列不一致，先调 mig_design_and_dryrun(action=\"unionAlign\")。\n"
                    + "6. 调用 mig_create_mapping_job 创建任务（常规同名列可设 autoFillRemainingFields=true 节省上下文），随后调用 mig_design_and_dryrun(action=\"dryRun\", jobId=..., sampleSize=5) 验证结果并向用户汇报。\n\n"
                    + "【用户业务需求】\n" + req;
        } else if ("modify_existing_mapping".equals(name)) {
            text = "请严格按以下流程增量修改已有映射任务：\n"
                    + "1. 调用 mig_query_jobs(action=\"list\", projectId=\"" + projectId + "\", keyword=\"" + jobKw + "\") 定位目标任务。\n"
                    + "2. 调用 mig_query_jobs(action=\"detail\", jobId=..., compactFields=true) 查看当前配置；若需新增列，同步查 mig_inspect_metadata。\n"
                    + "3. 使用 mig_update_mapping_job 的 patch 局部更新（如 upsertFieldMappings / upsertContextVars / upsertTargets）精准修改，避免覆盖未提及的字段。\n"
                    + "4. 修改后调用 mig_design_and_dryrun(action=\"dryRun\", jobId=..., sampleSize=5) 内存试跑确认无报错。\n\n"
                    + "【修改需求】\n" + changeReq;
        } else if ("diagnose_dirty_or_error".equals(name)) {
            text = "请只读排查迁移异常原因并提出配置修复建议（切勿触发任何执行或删除）：\n"
                    + "1. 调用 mig_query_runtime_and_audit 查询项目批次（projectId=" + projectId + ", batchId=" + batchId + "）与脏数据记录（scope=\"dirty\"）。\n"
                    + "2. 调用 mig_query_jobs(action=\"detail\") 与 mig_inspect_metadata 对照源/目标列长度、非空约束与类型。\n"
                    + "3. 给出根因结论，若用户同意再通过 mig_update_mapping_job(patch=...) 修正映射规则（如补 NULL_TO_DEFAULT、FORMAT_DATE 或 TRUNCATE 策略）；如误改可通过 rollbackToVersion 回滚。";
        } else if ("batch_onboard_project".equals(name)) {
            text = "请作为 DB Migrator 整库迁移规划专家，严格按以下 4 步推进整库配置落地（零删除、零目标库写执行）：\n"
                    + "1. 【风险预检】若尚未明确项目 ID（当前：" + (projectId.isEmpty() ? "未指定" : projectId) + "），先查 mig_query_projects_and_dicts(scope=\"projects\")；随后调 mig_query_projects_and_dicts(scope=\"precheck\", projectId=...) 识别全库 LOB、BYTE 超长风险与无主键表。\n"
                    + "2. 【智能匹配预览】调用 mig_design_and_dryrun(action=\"batchPreview\", projectId=..., unmappedOnly=true) 查看源表与目标表智能匹配度，区分「高置信度 1:1 表」「目标库缺表」「需人工复杂编排表」。\n"
                    + "3. 【DDL 只读预览】对于目标库尚未建表的源表，调用 mig_design_and_dryrun(action=\"previewDdl\", projectId=..., sourceTables=[...]) 生成目标方言建表与索引 SQL 交付 DBA（绝不直接执行）。\n"
                    + "4. 【批量生成 1:1】对确认的高置信度 1:1 表，先用 mig_batch_generate_jobs(validateOnly=true) 核对清单，再正式批量生成任务与初始快照 v1，剩余异构表单独走复杂映射编排。\n\n"
                    + (goal.isEmpty() ? "" : ("【补充需求】\n" + goal));
        } else if ("guide_how_to_use".equals(name)) {
            text = "请作为 DB Migrator 平台使用教练，严格按以下流程回答同事的操作咨询：\n"
                    + "1. 首先调用 mig_query_ui_guide(keyword=\"...\", topic=\"all\") 检索真实 Web 界面操作手册（必要时再按 topic 精查）；严禁凭记忆编造不存在的菜单名、按钮名或弹窗名称。\n"
                    + "2. 若用户已提供项目 ID（当前传入：" + (projectId.isEmpty() ? "未指定" : projectId) + "）或具体表名/列名，可按需调用 mig_query_projects_and_dicts / mig_inspect_metadata / mig_query_jobs 获取真实表名、列名、序列表或字典编码，直接代入示例。\n"
                    + "3. 回答格式必须清晰写出：「① 从哪个左侧菜单/工作台步骤进入 → ② 点击哪个具体按钮 → ③ 打开哪个弹窗/抽屉/Tab → ④ 每个输入框/下拉框具体怎么填（含可直接照填的值）→ ⑤ 避坑提醒」。\n"
                    + "4. 若该操作也可通过 MCP 直接协助完成配置（只读分析或安全草稿落库），在结尾简短说明是否需要你顺手帮他查或配。\n\n"
                    + "【同事咨询问题】\n" + question;
        } else {
            return null;
        }

        Map<String, Object> msgContent = new LinkedHashMap<String, Object>();
        msgContent.put("type", "text");
        msgContent.put("text", text);
        Map<String, Object> msg = new LinkedHashMap<String, Object>();
        msg.put("role", "user");
        msg.put("content", msgContent);
        Map<String, Object> out = new LinkedHashMap<String, Object>();
        out.put("description", name);
        out.put("messages", Collections.singletonList(msg));
        return out;
    }

    private Map<String, Object> buildDslSchemaGuide() {
        Map<String, Object> m = new LinkedHashMap<String, Object>();
        m.put("sourceModes", Arrays.asList(
                "SINGLE: 单源表，baseTable={alias:'t0', schema, table}，sourceCol 写 't0.COL'",
                "JOIN: 多表横向关联，baseTable={alias:'t0', table} + joins=[{type:'LEFT_JOIN|INNER_JOIN|RIGHT_JOIN', alias:'j1', table, on:'t0.ID = j1.ID'}]，sourceCol 写 't0.COL' 或 'j1.COL'",
                "UNION: 多表纵向合并，unionSources=[{schema, table, whereClause}] + 可选 unionColumns（异构列对齐），sourceCol 写纯列名 'COL'（不带 t0.）",
                "CUSTOM_SQL: 单条只读 SELECT/WITH 查询（适用于分组聚合 GROUP BY、借贷轧差、窗口函数去重、树形层级递归/按编码前缀推算父节点与祖先路径 CONNECT BY + SYS_CONNECT_BY_PATH），所有计算列须起明确 AS 别名，sourceCol 直接写输出别名（不要加 t0.），建议先 previewSource 实测后再 autoFillRemainingFields=true 建任务"
        ));
        m.put("sourceAdvanced", McpSchemaBuilder.example(
                "whereClause", "可选 SQL 过滤条件（不带 WHERE 关键字，如 STATUS = '1' AND DEL_FLAG = 0）",
                "splitConfig", "{strategy:'AUTO|ORACLE_ROWID|PK_RANGE|SINGLE_STREAM', splitTableAlias?, splitColumn?, shardCount:0(0表示按行数自动分片)}",
                "incremental", "{enabled:true, watermarkColumn:'UPDATED_AT', watermarkType:'TIMESTAMP|NUMBER|STRING', initialValue?:'2025-01-01 00:00:00'}"
        ));
        m.put("fieldMappingModes", Arrays.asList(
                "DIRECT: 字段映射（读取老表源列，可附带 transforms 清洗数组），需填 targetCol + sourceCol",
                "DICT: 字典翻译，需填 targetCol + sourceCol + dictCode（可选 defaultVal）",
                "EXPR: 公式计算（Aviator 表达式），需填 targetCol + expr（可引用 $ctx.var、$tgt.<COL>、t0.COL、57 个内置函数）",
                "CONST: 固定常量，需填 targetCol + constVal"
        ));
        m.put("fieldMappingReviewAndPlaceholder", McpSchemaBuilder.example(
                "reviewStatus", "字段审阅标旗：CONFIRMED（默认/已确认）| PENDING（待确认）| AI_DRAFT（AI待核）",
                "remark", "字段级映射批注/业务口径说明（最多 500 字符，remarkUpdatedAt 自动维护）",
                "placeholderRow", "允许 targetCol 留空的「待评估占位行」：可正常保存与挂接 sourceCol/remark/reviewStatus 供团队评审，正式执行与 Dry-Run 自动跳过"
        ));
        m.put("sameTableTargetDerive", McpSchemaBuilder.example(
                "syntax", "在目标表字段 EXPR 中通过 $tgt.<TARGET_COL> 读取本表另一列已转换好的最终值（如 decode($tgt.CUST_TYPE, '01', '个人', '02', '企业', '其他')）",
                "scopeRestriction", "仅允许用于目标表字段映射公式（以及 targetRow/targetSql/sourceRow/sourceSql 查库参数绑定）；严禁在 contextVars ($ctx)、routeCondition 或 idMappingOutput 中引用 $tgt",
                "dagAndFastPath", "引擎自动按字段依赖做 DAG 拓扑排序（不受表格上下行顺序限制，自动检测并拦截循环依赖）；直接复用、字典翻译、decode 与分支规则链走纯 Java 零 Aviator 编译快路径",
                "sandboxTip", "使用 mig_design_and_dryrun(action=\"evalExpr\", targetRows=[...]) 可直接传入本表已算出列样例值做单条试算"
        ));
        m.put("postSqls", McpSchemaBuilder.example(
                "schema", "每个 TargetTableSpec 支持 postSqls 数组，每项含 {id?, name, phase:'PRE'|'POST', enabled:true, sql, onError:'FAIL_JOB'|'WARN_CONTINUE', runWhenZeroRows:false, timeoutSec:300}",
                "phases", "phase='PRE' 为迁前清洗（分片写入前执行，断点续跑 RESUME 若已有成功分片自动跳过防重复清理）；phase='POST' 为迁后清洗（全部分片落库且序列同步后执行）",
                "placeholders", "支持 ${targetSchema}、${targetTable}、${batchNo} 三个安全占位符；每个步骤在独立事务中执行并受 timeoutSec 保护",
                "securityWhitelist", "仅允许单条 DML：UPDATE / DELETE / MERGE / INSERT / WITH(...DML) / ANALYZE；严禁多语句、DDL (DROP/TRUNCATE/ALTER/CREATE)、DCL/TCL 及 CALL/EXEC/BEGIN；无 WHERE 的 UPDATE/DELETE 会告警不阻断",
                "validateTip", "配置后请调 mig_design_and_dryrun(action=\"validatePostSql\", explainCheck=true) 做静态白名单 + 占位符渲染 + 目标库只读 EXPLAIN 预检"
        ));
        m.put("pkStrategyModes", Arrays.asList(
                "KEEP_SOURCE: 保留源主键（配合 autoSyncSeq=true 迁完自动推进自增序列）",
                "ALLOC_AUTO_INC: 目标表自增分配",
                "EXPR: 由字段映射中的 EXPR（如 $ctx.newId / snowflake() / uuid7_32() / seqNext('TBL') / tableSeq('ORD')）生成主键"
        ));
        m.put("writeModes", Arrays.asList("AUTO", "COPY", "JDBC_BATCH", "UPSERT", "SKIP_DUPLICATE"));
        m.put("preCleanModes", Arrays.asList("NONE (默认推荐)", "TRUNCATE (高危，仅明确要求时使用)"));
        m.put("onExceedLen", Arrays.asList("ERROR (默认入脏表)", "TRUNCATE (超长自动截断)"));
        m.put("rowExplodeModes", Arrays.asList(
                "SPLIT_STR: 单列按 delimiter 分隔符拆为多行写入子表，itemAlias（默认 item）供公式引用当前元素",
                "COLUMNS: 多个宽表列（如 sourceCols:['t0.TEL1','t0.TEL2','t0.TEL3']）纵向转多行写入明细表，skipEmpty=true 自动跳过空值"
        ));
        m.put("rowExplodeBuiltinVars", Arrays.asList(
                "<itemAlias> (默认 item，逻辑上的 $item 当前拆分元素值)",
                "$explodeIdx: 当前源行拆分出的第 N 条明细序号（从 0 开始）",
                "$explodeCol: COLUMNS 模式下当前元素对应的源列名（如 t0.TEL1），SPLIT_STR 模式为被拆源列名"
        ));
        m.put("crossDbLookupAcceleration", Arrays.asList(
                "第 1 层（源库 LEFT JOIN 下推）：正式批次中对按完整主键等值且类型兼容的 sourceRow/sourceSql 自动下推为源库原生 LEFT JOIN（0 次额外查库往返；抽样试跑保持原 SQL）；",
                "第 2 层（静态维表两级全量预热）：L1 ≤5 万行单遍全量加载进 JVM 内存哈希表（0 往返）；5 万–150 万行自动溢写至本地堆外 MapDB Mmap 哈希索引（8C32G 极限模式可拉至 50 万 / 500 万行）；",
                "第 3 层（批量 IN 预取 + 2-Hit 热点 LRU）：超过预热阈值或大表多列组合自动合并单列/多列元组 Batch IN 批量预取，并配合 2-Hit 准入过滤器保护 20 万+ 热点缓存不被唯一键冲刷。"
        ));
        m.put("runtimePolicy", "{maxDirtyRows:10000, maxDirtyRatio:0.05, stripNul:true, parallelShards:4, fetchSize:2000}");
        m.put("aviatorSyntaxTips", "判空必须用 nil（如 t0.COL != nil && t0.COL != ''），字符串用单引号 '...'，逻辑用 && / || / !，禁止用 SQL 的 IS NOT NULL。复杂公式可先用 mig_design_and_dryrun(action=\"evalExpr\") 单条试算（含 $tgt 时同时传 targetRows）。");
        m.put("gaussdbTargetTips", Arrays.asList(
                "openGauss / GaussDB 目标库批量灌入建议数据源连接串开启 batchMode=on（内置驱动为 opengauss-jdbc 6.0.0-RC1-og）；",
                "UPSERT / SKIP_DUPLICATE 写入模式依赖目标表已存在主键或唯一约束；",
                "Oracle 迁 GaussDB 时如遇 UTF-8 字符集放大超长（DATA_TOO_LONG），优先调 suggestWidenDdl 生成目标库 ALTER COLUMN TYPE 扩列 SQL 交 DBA。"
        ));
        return m;
    }

    private List<String> buildTransformsGuide() {
        return Arrays.asList(
                "NULL_TO_DEFAULT: 空值按目标列类型兜底（文本->空格, 数值->0, 日期->1970-01-01）",
                "NULL_TO_SPACE / NULL_TO_ZERO / NULL_TO_EMPTY / EMPTY_TO_NULL",
                "TRIM / UPPER / LOWER / STRIP_NUL / REMOVE_NEWLINE",
                "FORMAT_DATE(yyyy-MM-dd) / FORMAT_DATE(yyyyMMdd) / FORMAT_DATE(yyyy-MM-dd HH:mm:ss) / FORMAT_DATE(yyyyMMddHHmmss) / FORMAT_DATE(yyyy/MM/dd) / FORMAT_DATE(HH:mm:ss)",
                "TO_INT / TO_LONG / TO_DECIMAL(2) / TO_DECIMAL(4) / STRIP_TRAILING_ZERO / ZERO_TO_NULL",
                "YUAN_TO_FEN / FEN_TO_YUAN / MASK_PHONE / MASK_IDCARD"
        );
    }

    private Map<String, List<String>> buildFunctionsGuide() {
        Map<String, List<String>> fn = new LinkedHashMap<String, List<String>>();
        // 全部 57 个内置注册函数（与 TransformEngine.registerBuiltInFunctions() 100% 同步）
        fn.put("idAndContext", Arrays.asList(
                "snowflake() -> 全局唯一 64 位雪花 ID (Long)",
                "uuid() / uuid32() -> 36位 / 32位无横杠随机 UUIDv4",
                "uuid7() / uuid7_32() -> RFC-9562 毫秒级时间递增有序 36位 / 32位无横杠 UUIDv7（百万级字符主键首选，防 B-Tree 索引裂页）",
                "seqNext('TARGET_TABLE') -> 从目标表序列号段分配自增 Long ID（拆表共享时请放 contextVars！）",
                "tableSeq('SEQ_CODE'[, padWidth]) -> 从项目配置的新库业务序列表按编码取号递增（若序列表配置了前缀列与编码位数列，单参 tableSeq('SEQ_CODE') 自动拼前缀并左补零；可选第 2 参 0..64 可覆盖补零位数），迁移完成后自动将最新数字序号回写到新库序列表",
                "$ctx.变量名 -> 访问 contextVars 中按顺序算好的公共临时变量（适合 1:N 共享 ID 或复用整行查库结果）",
                "$tgt.<TARGET_COL> -> 访问本目标表另一列已转换好的最终值（自动 DAG 拓扑排序，仅限目标表字段映射公式）"
        ));
        fn.put("lookupAndJson", Arrays.asList(
                "dict('DICT_CODE', val [, defaultVal]) -> 字典码表翻译（自动兼容去尾空格匹配）",
                "idLookup('DOMAIN', oldKey) -> 读取前置任务产出的新旧主键对照表，返回新 ID",
                "dbLookup('TARGET_TABLE', 'MATCH_COL', val, 'RETURN_COL' [, defaultVal]) -> 查目标库维表反查字段（带预热与缓存）",
                "targetSql('SELECT C FROM TGT_TBL WHERE K = ?', val...) / targetRow('SELECT C1, C2 FROM TGT_TBL WHERE K = ?', val...) -> 目标库参数化只读 SQL 标量/整行反查（带 L1/L2 预热与 LRU 缓存）",
                "sourceSql('SELECT C FROM OLD_TBL WHERE K = ?', val...) / sourceRow('SELECT C1, C2 FROM OLD_TBL WHERE K = ?', val...) -> 源库（老库）参数化只读 SQL 标量/整行反查（主键等值自动下推 LEFT JOIN，其余自动预热与缓存）",
                "jsonGet(jsonStr, 'path.to.field' [, defaultVal]) -> 从 JSON 字符串提取指定路径字段值（可选未命中默认值）"
        ));
        fn.put("nullAndBranch", Arrays.asList(
                "coalesce(a, b, ...) -> 返回第一个非 null 且非空串的值",
                "ifNull(val, defaultVal) -> 仅 val 为 nil 时返回默认值",
                "ifBlank(val, defaultVal) -> val 为 nil/空串/全空格时返回默认值",
                "isBlank(val) / isNotBlank(val) -> 判空/非空布尔值",
                "isTruthy(val) -> 宽松真值判断（非 null、非 false、非 0、非空串/非 'false'/非 '0' 返回 true）",
                "ifElse(cond, trueVal, falseVal) -> 三元条件分支（支持宽松真值判断）",
                "decode(val, k1, v1, k2, v2, ..., defaultVal) -> 类似 Oracle DECODE 的多分支枚举映射（数字/字符串容错比较）",
                "inList(val, v1, v2, ...) -> 判断 val 是否等于候选列表中的任一项（数字/字符串容错比较，返回布尔值）"
        ));
        fn.put("stringAndSecurity", Arrays.asList(
                "concat(a, b, ...) -> 拼接字符串（自动忽略 null）",
                "trim(s) / upper(s) / lower(s) / length(s)",
                "substr(s, start [, len]) / left(s, n) / right(s, n) -> 安全截串（substr 支持负数倒数起始位）",
                "lpad(s, len [, pad]) / rpad(s, len [, pad]) -> 左右补齐（缺省补空格，如机构号前补 0）",
                "replace(s, oldStr, newStr) / regexReplace(s, 'regex', 'replacement')",
                "splitGet(s, 'delim', idx [, defaultVal]) -> 按字面分隔符拆分并取第 idx 段（支持负数倒数取与越界默认值）",
                "mask(s, keepHead, keepTail [, maskChar]) -> 脱敏掩码（默认 '*'，如手机号/证件号）",
                "md5(s) / sha256(s) -> 计算摘要哈希（32位/64位小写十六进制）"
        ));
        fn.put("numericAndMoney", Arrays.asList(
                "toInt(v [, defaultVal]) / toLong(v [, defaultVal]) / toDecimal(v [, defaultVal]) -> 数值类型安全转换（支持千分位与解析失败兜底默认值）",
                "round(v [, scale]) -> 四舍五入保留指定小数位（默认 0 位，HALF_UP）",
                "yuanToFen(v) / fenToYuan(v) -> 金额元与分无损 BigDecimal 换算"
        ));
        fn.put("dateAndTime", Arrays.asList(
                "now() -> 当前本地时间 LocalDateTime / today() -> 当天本地日期 LocalDate",
                "timestamp([val]) -> 当前或指定日期转毫秒时间戳 Long / fromTimestamp(ms) -> 秒或毫秒时间戳转 LocalDateTime",
                "formatDate(val [, 'yyyy-MM-dd']) / parseDate(str [, 'yyyyMMdd'])",
                "dateAdd(val, amount, 'Y|M|W|D|H|MIN|S') -> 日期加减",
                "dateDiff(d1, d2, 'D|H|MIN|S') -> 计算两个日期差值（d1 - d2）",
                "year(val) / month(val) / day(val) -> 提取年/月/日整数"
        ));
        return fn;
    }

    private Map<String, Object> buildPatternsGuide() {
        Map<String, Object> patterns = new LinkedHashMap<String, Object>();

        Map<String, Object> splitSharedId = new LinkedHashMap<String, Object>();
        splitSharedId.put("desc", "1:N 一表拆多表（或 JOIN 后拆多表）共享同一个新生成 ID");
        splitSharedId.put("contextVars", Collections.singletonList(McpSchemaBuilder.example("name", "newId", "expr", "snowflake()")));
        splitSharedId.put("mainTargetField", McpSchemaBuilder.example("targetCol", "ID", "mode", "EXPR", "expr", "$ctx.newId"));
        splitSharedId.put("childTargetField", McpSchemaBuilder.example("targetCol", "MAIN_ID", "mode", "EXPR", "expr", "$ctx.newId"));
        splitSharedId.put("childRouteCondition", "t0.EXT_INFO != nil && t0.EXT_INFO != ''");
        patterns.put("oneToManySharedNewId", splitSharedId);

        Map<String, Object> joinMerge = new LinkedHashMap<String, Object>();
        joinMerge.put("desc", "N:1 多老表 LEFT JOIN 横向合并为一张新表");
        joinMerge.put("source", McpSchemaBuilder.example(
                "mode", "JOIN",
                "baseTable", McpSchemaBuilder.example("alias", "t0", "table", "OLD_MAIN"),
                "joins", Collections.singletonList(McpSchemaBuilder.example(
                        "type", "LEFT_JOIN", "alias", "j1", "table", "OLD_EXT", "on", "t0.ID = j1.MAIN_ID"
                ))
        ));
        joinMerge.put("fieldExample", Arrays.asList(
                McpSchemaBuilder.example("targetCol", "BILL_NO", "mode", "DIRECT", "sourceCol", "t0.BILL_NO"),
                McpSchemaBuilder.example("targetCol", "EXT_REMARK", "mode", "DIRECT", "sourceCol", "j1.REMARK", "transforms", Collections.singletonList("TRIM"))
        ));
        patterns.put("joinMergeToOne", joinMerge);

        Map<String, Object> crossJobIdMap = new LinkedHashMap<String, Object>();
        crossJobIdMap.put("desc", "跨任务重排主键并还原外键（父任务产出对照，子任务 dependsOn + idLookup）");
        crossJobIdMap.put("parentContextVars", Collections.singletonList(McpSchemaBuilder.example("name", "newUid", "expr", "seqNext('NEW_USER')")));
        crossJobIdMap.put("parentIdMappingOutput", McpSchemaBuilder.example(
                "enabled", Boolean.TRUE, "domain", "USER_ID", "oldKeyExpr", "t0.OLD_ID", "newKeyExpr", "$ctx.newUid"
        ));
        crossJobIdMap.put("childDependsOn", Collections.singletonList("JOB_PARENT_CODE"));
        crossJobIdMap.put("childFkField", McpSchemaBuilder.example("targetCol", "USER_ID", "mode", "EXPR", "expr", "idLookup('USER_ID', t0.OLD_USER_ID)"));
        patterns.put("crossJobForeignKeyRemap", crossJobIdMap);

        Map<String, Object> rowExplode = new LinkedHashMap<String, Object>();
        rowExplode.put("desc", "一列逗号分隔值拆成多行写入明细表（SPLIT_STR 模式）");
        rowExplode.put("targetRowExplode", McpSchemaBuilder.example(
                "enabled", Boolean.TRUE, "mode", "SPLIT_STR",
                "sourceCols", Collections.singletonList("t0.TAGS"), "delimiter", ",", "itemAlias", "tag", "skipEmpty", Boolean.TRUE
        ));
        rowExplode.put("itemField", McpSchemaBuilder.example("targetCol", "TAG_CODE", "mode", "EXPR", "expr", "tag"));
        patterns.put("rowExplodeSplit", rowExplode);

        Map<String, Object> rowExplodeCols = new LinkedHashMap<String, Object>();
        rowExplodeCols.put("desc", "宽表多列纵向转多行写入子表（COLUMNS 模式，如电话1/电话2/电话3 -> 联系方式明细表）");
        rowExplodeCols.put("targetRowExplode", McpSchemaBuilder.example(
                "enabled", Boolean.TRUE, "mode", "COLUMNS",
                "sourceCols", Arrays.asList("t0.PHONE_1", "t0.PHONE_2", "t0.PHONE_3"),
                "itemAlias", "phone", "skipEmpty", Boolean.TRUE
        ));
        rowExplodeCols.put("itemField", McpSchemaBuilder.example("targetCol", "CONTACT_VAL", "mode", "EXPR", "expr", "phone"));
        patterns.put("rowExplodeColumns", rowExplodeCols);

        Map<String, Object> incrementalSync = new LinkedHashMap<String, Object>();
        incrementalSync.put("desc", "基于时间戳/自增主键水位线的增量同步（配合目标表 UPSERT 幂等写入）");
        incrementalSync.put("sourceIncremental", McpSchemaBuilder.example(
                "enabled", Boolean.TRUE, "watermarkColumn", "UPDATED_AT",
                "watermarkType", "TIMESTAMP", "initialValue", "2025-01-01 00:00:00"
        ));
        incrementalSync.put("targetWriteStrategy", McpSchemaBuilder.example("writeMode", "UPSERT", "preCleanMode", "NONE", "batchSize", Integer.valueOf(5000)));
        patterns.put("incrementalWatermark", incrementalSync);

        Map<String, Object> customSqlNetting = new LinkedHashMap<String, Object>();
        customSqlNetting.put("desc", "CUSTOM_SQL 多表分组聚合与借贷轧差（WITH CTE + GROUP BY + 窗口函数，sourceCol 直接写 SQL 输出别名不带 t0.，支持 autoFillRemainingFields=true 与拆表）");
        customSqlNetting.put("source", McpSchemaBuilder.example(
                "mode", "CUSTOM_SQL",
                "customSql", "WITH base AS (SELECT a.ORG_CODE, a.BIZ_DATE, a.DC_FLAG, a.AMT, b.ACCT_TYPE FROM OLD_LEDGER a LEFT JOIN OLD_ACCT b ON a.ACCT_NO = b.ACCT_NO WHERE a.STATUS = '1') "
                        + "SELECT ORG_CODE, BIZ_DATE, ACCT_TYPE, "
                        + "COALESCE(SUM(CASE WHEN DC_FLAG = 'D' THEN AMT ELSE 0 END), 0) AS DEBIT_AMT, "
                        + "COALESCE(SUM(CASE WHEN DC_FLAG = 'C' THEN AMT ELSE 0 END), 0) AS CREDIT_AMT, "
                        + "COALESCE(SUM(CASE WHEN DC_FLAG = 'D' THEN AMT ELSE -AMT END), 0) AS NET_AMT, "
                        + "COUNT(*) AS TXN_CNT "
                        + "FROM base GROUP BY ORG_CODE, BIZ_DATE, ACCT_TYPE HAVING COALESCE(SUM(CASE WHEN DC_FLAG = 'D' THEN AMT ELSE -AMT END), 0) <> 0",
                "splitConfig", McpSchemaBuilder.example("strategy", "SINGLE_STREAM", "shardCount", Integer.valueOf(1))
        ));
        customSqlNetting.put("contextVars", Collections.singletonList(McpSchemaBuilder.example("name", "newId", "expr", "snowflake()")));
        customSqlNetting.put("fieldExamples", Arrays.asList(
                McpSchemaBuilder.example("targetCol", "ID", "mode", "EXPR", "expr", "$ctx.newId"),
                McpSchemaBuilder.example("targetCol", "ORG_CODE", "mode", "DIRECT", "sourceCol", "ORG_CODE"),
                McpSchemaBuilder.example("targetCol", "NET_AMOUNT", "mode", "DIRECT", "sourceCol", "NET_AMT", "transforms", Collections.singletonList("TO_DECIMAL(2)"))
        ));
        customSqlNetting.put("tip", "先用 mig_design_and_dryrun(action=\"previewSource\") 验证 SQL 语法与输出列名，再用 mig_create_mapping_job(autoFillRemainingFields=true) 自动匹配其余同名列并 dryRun 校验轧差数值。");
        patterns.put("customSqlGroupNetting", customSqlNetting);

        Map<String, Object> customSqlTree = new LinkedHashMap<String, Object>();
        customSqlTree.put("desc", "CUSTOM_SQL 树形层级与任意变长编码最长真前缀递归（按 TREENO 最长真前缀推算父节点 FATHERNBR 与祖先路径 ANCESTORPATH，兼容 1/2/3/4 位等任意不固定步长及断链兜底，Oracle 11g / DM8 通用）");
        customSqlTree.put("source", McpSchemaBuilder.example(
                "mode", "CUSTOM_SQL",
                "customSql", "SELECT t.CLTNO AS CLTNBR, NVL(PRIOR t.CLTNO, '000000') AS FATHERNBR, "
                        + "SYS_CONNECT_BY_PATH(t.CLTNO, '/') || '/' AS ANCESTORPATH "
                        + "FROM (SELECT c.CLTNO, c.TREENO, "
                        + "CASE WHEN c.CLTNO = '000' THEN '__ROOT__' ELSE c.TREENO END AS NODE_KEY, "
                        + "CASE WHEN c.CLTNO = '000' THEN NULL ELSE NVL(("
                        + "SELECT MAX(TRIM(p.TREENO)) KEEP (DENSE_RANK LAST ORDER BY LENGTH(TRIM(p.TREENO))) "
                        + "FROM SCHEMA.OLD_CLT p "
                        + "WHERE TRIM(p.CLTNO) <> '000' "
                        + "AND TRIM(p.TREENO) IS NOT NULL "
                        + "AND LENGTH(TRIM(p.TREENO)) < LENGTH(c.TREENO) "
                        + "AND SUBSTR(c.TREENO, 1, LENGTH(TRIM(p.TREENO))) = TRIM(p.TREENO)"
                        + "), '__ROOT__') END AS PARENT_KEY "
                        + "FROM (SELECT TRIM(CLTNO) AS CLTNO, TRIM(TREENO) AS TREENO FROM SCHEMA.OLD_CLT) c) t "
                        + "START WITH t.PARENT_KEY IS NULL CONNECT BY NOCYCLE PRIOR t.NODE_KEY = t.PARENT_KEY",
                "splitConfig", McpSchemaBuilder.example("strategy", "SINGLE_STREAM", "shardCount", Integer.valueOf(1))
        ));
        customSqlTree.put("oracle11gAndEdgeTips", Arrays.asList(
                "切勿用 SINGLE + Aviator EXPR 硬凑跨行父节点/递归路径，必须下推至 source.mode=\"CUSTOM_SQL\"。",
                "默认采用严格最长真前缀匹配（LENGTH(TRIM(p.TREENO)) < LENGTH(c.TREENO)），可兼容 1 位/2 位/3 位/4 位等任意变长步长，且中间父节点缺失时自动上挂至最近存活祖先；仅当明确不存在 1 位步长且需防差 1 位兄弟编码冲突时，再改为 LENGTH(c.TREENO) - LENGTH(TRIM(p.TREENO)) >= 2。",
                "Oracle 11g 禁止两层嵌套相关子查询引用最外层别名（会报 ORA-00904），必须用单层 MAX(...) KEEP (DENSE_RANK LAST ORDER BY LENGTH(...))。",
                "若数据量特别大且存在固定候选步长集合，可改为按候选步长多次 LEFT JOIN + COALESCE 获 O(N) 性能。",
                "若目标库要求祖先路径末尾不带 '/'，去掉 || '/'；如其余常规列需原样迁出，在内层与外层一并 SELECT 并在 mig_create_mapping_job 传 autoFillRemainingFields=true。"
        ));
        patterns.put("customSqlTreeHierarchy", customSqlTree);

        Map<String, Object> sameTableDerive = new LinkedHashMap<String, Object>();
        sameTableDerive.put("desc", "同表目标字段 $tgt 联动推导 + 查库条件引用 $tgt（自动 DAG 拓扑排序与纯 Java 零 Aviator 快路径）");
        sameTableDerive.put("fieldExamples", Arrays.asList(
                McpSchemaBuilder.example("targetCol", "CUST_TYPE", "mode", "DICT", "sourceCol", "t0.OLD_TYPE", "dictCode", "DICT_CUST_TYPE"),
                McpSchemaBuilder.example("targetCol", "CUST_TYPE_LABEL", "mode", "EXPR", "expr", "decode($tgt.CUST_TYPE, '01', '个人', '02', '企业', '其他')"),
                McpSchemaBuilder.example("targetCol", "RISK_LEVEL", "mode", "EXPR", "expr", "inList($tgt.CUST_TYPE, '02', '03') ? 'HIGH' : 'NORMAL'"),
                McpSchemaBuilder.example("targetCol", "ORG_NAME", "mode", "EXPR", "expr", "targetSql('SELECT ORG_NAME FROM NEW_ORG WHERE ORG_CODE = ?', $tgt.NEW_ORG_CODE)")
        ));
        sameTableDerive.put("tip", "$tgt.<COL> 仅限目标表字段公式使用，严禁放进 contextVars/routeCondition/idMappingOutput；可用 evalExpr(targetRows=[...]) 单条验证。");
        patterns.put("sameTableTargetDerive", sameTableDerive);

        Map<String, Object> tableSeqSplit = new LinkedHashMap<String, Object>();
        tableSeqSplit.put("desc", "项目级业务序列表 tableSeq 发号 + 1 拆多表条件分流防跳号守卫（不满足分流条件绝不消耗序号）");
        tableSeqSplit.put("contextVars", Collections.singletonList(McpSchemaBuilder.example(
                "name", "ordNo", "expr", "ifElse(t0.BIZ_TYPE == 'ORD' && isNotBlank(t0.CUST_ID), tableSeq('ORD'), nil)"
        )));
        tableSeqSplit.put("mainTarget", McpSchemaBuilder.example(
                "table", "NEW_ORDER",
                "routeCondition", "t0.BIZ_TYPE == 'ORD' && isNotBlank(t0.CUST_ID)",
                "pkField", McpSchemaBuilder.example("targetCol", "ORDER_NO", "mode", "EXPR", "expr", "$ctx.ordNo")
        ));
        tableSeqSplit.put("childTarget", McpSchemaBuilder.example(
                "table", "NEW_ORDER_EXT",
                "routeCondition", "t0.BIZ_TYPE == 'ORD' && isNotBlank(t0.CUST_ID) && isNotBlank(t0.EXT_JSON)",
                "fkField", McpSchemaBuilder.example("targetCol", "ORDER_NO", "mode", "EXPR", "expr", "$ctx.ordNo")
        ));
        tableSeqSplit.put("tip", "先在项目工作台「业务序列表」配好序列表（含可选前缀列与编码位数列）；迁移完成后自动单调回写最新数字序号，Dry-Run 绝不改动序列表。");
        patterns.put("tableSeqWithSplitGuard", tableSeqSplit);

        Map<String, Object> prePostSql = new LinkedHashMap<String, Object>();
        prePostSql.put("desc", "目标表迁前清洗 Pre-SQL 与迁后清洗 Post-SQL 双阶段清洗（单条安全 DML 白名单 + 占位符）");
        prePostSql.put("targetPostSqls", Arrays.asList(
                McpSchemaBuilder.example(
                        "id", "presql_clean_legacy",
                        "name", "迁前按条件清理目标表存量老批次数据",
                        "phase", "PRE",
                        "enabled", Boolean.TRUE,
                        "sql", "DELETE FROM ${targetTable} WHERE DATA_SOURCE = 'LEGACY'",
                        "onError", "FAIL_JOB",
                        "runWhenZeroRows", Boolean.FALSE,
                        "timeoutSec", Integer.valueOf(300)
                ),
                McpSchemaBuilder.example(
                        "id", "psql_backfill_parent",
                        "name", "迁后同表自关联回填上级名称",
                        "phase", "POST",
                        "enabled", Boolean.TRUE,
                        "sql", "UPDATE ${targetTable} t SET PARENT_NAME = (SELECT p.NAME FROM ${targetTable} p WHERE p.ID = t.PARENT_ID) WHERE t.PARENT_ID IS NOT NULL AND t.PARENT_NAME IS NULL",
                        "onError", "WARN_CONTINUE",
                        "runWhenZeroRows", Boolean.FALSE,
                        "timeoutSec", Integer.valueOf(300)
                )
        ));
        prePostSql.put("tip", "支持 ${targetSchema}、${targetTable}、${batchNo} 占位符；断点续跑 RESUME 若已有成功分片会自动跳过 PRE 阶段；配置后先调 validatePostSql(explainCheck=true) 做只读预检。");
        patterns.put("preAndPostCleanSql", prePostSql);

        Map<String, Object> lookupReuse = new LinkedHashMap<String, Object>();
        lookupReuse.put("desc", "跨库反查（sourceRow/sourceSql 查老库 + targetRow/targetSql 查新库）与 $ctx 整行查询复用（零重复查库）");
        lookupReuse.put("contextVars", Arrays.asList(
                McpSchemaBuilder.example("name", "deptRow", "expr", "targetRow('SELECT DEPT_ID, DEPT_NAME FROM NEW_DEPT WHERE DEPT_CODE = ?', t0.OLD_DEPT_CODE)"),
                McpSchemaBuilder.example("name", "rateVal", "expr", "sourceSql('SELECT RATE FROM OLD_EX_RATE WHERE CCY = ? ORDER BY EFF_DATE DESC', t0.CURRENCY)")
        ));
        lookupReuse.put("fieldExamples", Arrays.asList(
                McpSchemaBuilder.example("targetCol", "DEPT_ID", "mode", "EXPR", "expr", "$ctx.deptRow != nil ? $ctx.deptRow.DEPT_ID : nil"),
                McpSchemaBuilder.example("targetCol", "DEPT_NAME", "mode", "EXPR", "expr", "$ctx.deptRow != nil ? $ctx.deptRow.DEPT_NAME : '未分配'"),
                McpSchemaBuilder.example("targetCol", "CNY_AMT", "mode", "EXPR", "expr", "t0.ORIG_AMT != nil && $ctx.rateVal != nil ? round(toDecimal(t0.ORIG_AMT) * toDecimal($ctx.rateVal), 2) : 0")
        ));
        lookupReuse.put("tip", "若反查的新库表也是本项目迁入，请将其任务编码加入 dependsOn；同表多列反查务必用 targetRow/sourceRow 放进 $ctx 复用；静态维表自动触发 L1 内存 / L2 堆外 MapDB 预热。");
        patterns.put("sourceAndTargetLookup", lookupReuse);

        return patterns;
    }

    private Map<String, Object> res(String uri, String name, String desc) {
        Map<String, Object> m = new LinkedHashMap<String, Object>();
        m.put("uri", uri);
        m.put("name", name);
        m.put("description", desc);
        m.put("mimeType", "application/json");
        return m;
    }

    private Map<String, Object> resTemplate(String uriTemplate, String name, String desc) {
        Map<String, Object> m = new LinkedHashMap<String, Object>();
        m.put("uriTemplate", uriTemplate);
        m.put("name", name);
        m.put("description", desc);
        m.put("mimeType", "application/json");
        return m;
    }

    private Map<String, Object> prompt(String name, String title, String desc, List<Map<String, Object>> arguments) {
        Map<String, Object> m = new LinkedHashMap<String, Object>();
        m.put("name", name);
        m.put("title", title);
        m.put("description", desc);
        m.put("arguments", arguments);
        return m;
    }

    private Map<String, Object> promptArg(String name, String desc, boolean required) {
        Map<String, Object> m = new LinkedHashMap<String, Object>();
        m.put("name", name);
        m.put("description", desc);
        m.put("required", Boolean.valueOf(required));
        return m;
    }
}
