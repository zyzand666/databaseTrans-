package com.company.migrator.mcp;

import com.company.migrator.common.SnowflakeIdGenerator;
import com.company.migrator.engine.TransformEngine;
import com.company.migrator.entity.MigDatasource;
import com.company.migrator.service.DatasourceService;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.googlecode.aviator.AviatorEvaluator;
import com.googlecode.aviator.AviatorEvaluatorInstance;
import java.lang.reflect.Field;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.regex.Pattern;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders;
import org.springframework.test.web.servlet.result.MockMvcResultMatchers;

/**
 * MCP 全量升级（P0 + P1 + Web UI 指南 + 协议 + 128k 预算）自动化回归与防漂移守卫测试。
 */
@SpringBootTest
@AutoConfigureMockMvc
public class McpFullUpgradeAndDriftGuardTest {

    private static final int MAX_SINGLE_RESPONSE_CHARS = 24_000;
    private static final int MAX_TOOLS_LIST_JSON_CHARS = 80_000;

    @TempDir
    static Path tempWorkDir;

    @DynamicPropertySource
    static void overrideProps(DynamicPropertyRegistry registry) {
        registry.add("migrator.work-dir", () -> tempWorkDir.toAbsolutePath().toString());
        registry.add("migrator.drivers-dir", () -> tempWorkDir.resolve("drivers").toAbsolutePath().toString());
    }

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private ObjectMapper objectMapper;

    @Autowired
    private McpKnowledgeProvider knowledgeProvider;

    @Autowired
    private McpUiPlaybookProvider uiPlaybookProvider;

    @Autowired
    private DatasourceService datasourceService;

    // ==================== 1. 防漂移守卫测试（Anti-Drift） ====================

    @Test
    @SuppressWarnings("unchecked")
    void testAntiDrift_AllTransformEngineAviatorFunctionsPresentInMcpDslGuide() throws Exception {
        TransformEngine engine = new TransformEngine(new SnowflakeIdGenerator(1L));
        Field aviatorField = TransformEngine.class.getDeclaredField("aviator");
        aviatorField.setAccessible(true);
        AviatorEvaluatorInstance instance = (AviatorEvaluatorInstance) aviatorField.get(engine);
        Assertions.assertNotNull(instance, "TransformEngine.aviator 实例不应为空");

        Set<String> defaultAviatorFuncs = AviatorEvaluator.newInstance().getFuncMap().keySet();
        Map<String, Object> engineFuncMap = instance.getFuncMap();
        Set<String> registeredCustomFuncs = new TreeSet<String>();
        for (Map.Entry<String, Object> entry : engineFuncMap.entrySet()) {
            String fnName = entry.getKey();
            Object fnObj = entry.getValue();
            boolean isMigratorFn = fnObj != null && fnObj.getClass().getName().startsWith("com.company.migrator.");
            if (isMigratorFn || !defaultAviatorFuncs.contains(fnName)) {
                registeredCustomFuncs.add(fnName);
            }
        }
        Assertions.assertTrue(registeredCustomFuncs.size() >= 57,
                "反射读取到的 TransformEngine 内置函数数量异常偏少: " + registeredCustomFuncs.size());

        Map<String, Object> guide = knowledgeProvider.getDslGuide("functions");
        Assertions.assertNotNull(guide);
        Object rawFnGroups = guide.get("aviatorFunctions");
        Assertions.assertTrue(rawFnGroups instanceof Map, "getDslGuide(\"functions\") 必须返回 aviatorFunctions Map");

        StringBuilder allDocs = new StringBuilder();
        Map<String, Object> fnGroups = (Map<String, Object>) rawFnGroups;
        for (Object groupVal : fnGroups.values()) {
            if (groupVal instanceof List) {
                for (Object item : (List<?>) groupVal) {
                    allDocs.append(String.valueOf(item)).append('\n');
                }
            }
        }
        String docsText = allDocs.toString();

        List<String> missingFunctions = new ArrayList<String>();
        for (String fnName : registeredCustomFuncs) {
            Pattern fnCallPattern = Pattern.compile("(?<![A-Za-z0-9_])" + Pattern.quote(fnName) + "\\s*\\(");
            if (!fnCallPattern.matcher(docsText).find()) {
                missingFunctions.add(fnName);
            }
        }
        Assertions.assertTrue(missingFunctions.isEmpty(),
                "防漂移守卫拦截：TransformEngine 已注册但 McpKnowledgeProvider.getDslGuide(\"functions\") 缺失以下函数: "
                        + missingFunctions + "（总注册数=" + registeredCustomFuncs.size() + "）");
    }

    @Test
    @SuppressWarnings("unchecked")
    void testAntiDrift_All15UiPlaybookTopicsNonEmptyAndUnder24kBudget() throws Exception {
        List<String> topicKeys = uiPlaybookProvider.listTopicKeys();
        Assertions.assertEquals(15, topicKeys.size(), "UI 操作手册应包含全部 15 个 topic: " + topicKeys);

        List<String> expectedTopics = Arrays.asList(
                "all", "navigation", "datasources", "dicts", "prepare_and_ddl",
                "mapping_editor", "smart_picker", "post_sql", "table_seq",
                "dag_and_batch", "monitor", "dirty_and_verify",
                "excel_and_review", "tuning_and_ops", "troubleshooting"
        );
        Assertions.assertEquals(new LinkedHashSet<String>(expectedTopics), new LinkedHashSet<String>(topicKeys),
                "topicKeys 集合应与约定 15 个专题完全一致");

        for (String topic : topicKeys) {
            Map<String, Object> resource = uiPlaybookProvider.getFullPlaybookResource(topic);
            Assertions.assertNotNull(resource, "topic=" + topic + " 返回资源不应为 null");
            Assertions.assertFalse(resource.isEmpty(), "topic=" + topic + " 返回资源不应为空");

            if ("all".equals(topic)) {
                List<?> index = (List<?>) resource.get("guideIndex");
                Assertions.assertNotNull(index, "topic=all 必须包含 guideIndex");
                Assertions.assertFalse(index.isEmpty(), "topic=all 的 guideIndex 不应为空");
            } else {
                List<Map<String, Object>> guides = (List<Map<String, Object>>) resource.get("guides");
                Assertions.assertNotNull(guides, "topic=" + topic + " 必须包含 guides 列表");
                Assertions.assertFalse(guides.isEmpty(), "topic=" + topic + " 的 guides 列表不应为空");
                for (Map<String, Object> g : guides) {
                    Assertions.assertFalse(isBlank(g.get("title")), "topic=" + topic + " 存在空 title");
                    Assertions.assertFalse(isBlank(g.get("entryPath")), "topic=" + topic + " 存在空 entryPath");
                    List<Map<String, Object>> steps = (List<Map<String, Object>>) g.get("steps");
                    Assertions.assertNotNull(steps, "指南必须含 steps: " + g.get("id"));
                    Assertions.assertFalse(steps.isEmpty(), "指南 steps 不应为空: " + g.get("id"));
                }
            }

            String serialized = objectMapper.writeValueAsString(resource);
            Assertions.assertTrue(serialized.length() < MAX_SINGLE_RESPONSE_CHARS,
                    "128k 预算越界：topic=" + topic + " 序列化长度 " + serialized.length()
                            + " >= " + MAX_SINGLE_RESPONSE_CHARS);
        }
    }

    @Test
    @SuppressWarnings("unchecked")
    void testAntiDrift_12ColleagueChineseScenarioKeywordsHitRelevantActionableGuides() {
        Map<String, Set<String>> keywordExpectedTopics = new LinkedHashMap<String, Set<String>>();
        keywordExpectedTopics.put("1拆多表", new LinkedHashSet<String>(Arrays.asList("smart_picker", "mapping_editor")));
        keywordExpectedTopics.put("联动新表", new LinkedHashSet<String>(Collections.singletonList("smart_picker")));
        keywordExpectedTopics.put("业务序列表", new LinkedHashSet<String>(Collections.singletonList("table_seq")));
        keywordExpectedTopics.put("迁前清洗", new LinkedHashSet<String>(Collections.singletonList("post_sql")));
        keywordExpectedTopics.put("查新库", new LinkedHashSet<String>(Collections.singletonList("smart_picker")));
        keywordExpectedTopics.put("查老库", new LinkedHashSet<String>(Collections.singletonList("smart_picker")));
        keywordExpectedTopics.put("一拆多行", new LinkedHashSet<String>(Collections.singletonList("mapping_editor")));
        keywordExpectedTopics.put("极值体检", new LinkedHashSet<String>(Collections.singletonList("prepare_and_ddl")));
        keywordExpectedTopics.put("隐式外键", new LinkedHashSet<String>(Collections.singletonList("dag_and_batch")));
        keywordExpectedTopics.put("分桶核验", new LinkedHashSet<String>(Collections.singletonList("dirty_and_verify")));
        keywordExpectedTopics.put("单行X光", new LinkedHashSet<String>(Collections.singletonList("dirty_and_verify")));
        keywordExpectedTopics.put("审阅标旗", new LinkedHashSet<String>(Collections.singletonList("excel_and_review")));

        Assertions.assertEquals(12, keywordExpectedTopics.size());

        List<String> failedKeywords = new ArrayList<String>();
        for (Map.Entry<String, Set<String>> entry : keywordExpectedTopics.entrySet()) {
            String kw = entry.getKey();
            Set<String> expectedTopics = entry.getValue();

            Map<String, Object> res = uiPlaybookProvider.queryPlaybook("all", kw, 6);
            if (res == null) {
                failedKeywords.add(kw + "(result=null)");
                continue;
            }
            int totalMatched = asInt(res.get("totalMatched"));
            List<Map<String, Object>> guides = (List<Map<String, Object>>) res.get("guides");
            if (totalMatched <= 0 || guides == null || guides.isEmpty()) {
                failedKeywords.add(kw + "(未命中任何指南)");
                continue;
            }

            Map<String, Object> topGuide = guides.get(0);
            String topTopic = String.valueOf(topGuide.get("topic"));
            if (!expectedTopics.contains(topTopic)) {
                failedKeywords.add(kw + "(首位命中 topic=" + topTopic + ", title=" + topGuide.get("title")
                        + ", 期望=" + expectedTopics + ")");
                continue;
            }

            Assertions.assertFalse(isBlank(topGuide.get("entryPath")),
                    "关键词「" + kw + "」命中指南缺少 entryPath");
            List<Map<String, Object>> steps = (List<Map<String, Object>>) topGuide.get("steps");
            Assertions.assertNotNull(steps, "关键词「" + kw + "」命中指南缺少 steps");
            Assertions.assertTrue(steps.size() >= 2,
                    "关键词「" + kw + "」命中指南步骤过少: " + steps.size());
            for (Map<String, Object> step : steps) {
                Assertions.assertFalse(isBlank(step.get("action")),
                        "关键词「" + kw + "」步骤缺少 action 说明");
                Assertions.assertFalse(isBlank(step.get("uiControl")),
                        "关键词「" + kw + "」步骤缺少精确控件说明 uiControl");
            }
        }
        Assertions.assertTrue(failedKeywords.isEmpty(),
                "高频中文场景关键词检索失败清单: " + failedKeywords);
    }

    // ==================== 2. MCP 协议与 128k 上下文预算测试 ====================

    @Test
    @SuppressWarnings("unchecked")
    void testMcpProtocolAnd128kContextBudgetOverHttp() throws Exception {
        // 2.1 initialize
        Map<String, Object> initRpc = postMcpRpc(
                "initialize",
                mapOf("protocolVersion", "2024-11-05", "clientInfo", mapOf("name", "junit", "version", "1.0")),
                null,
                null
        );
        Map<String, Object> initResult = (Map<String, Object>) initRpc.get("result");
        Assertions.assertNotNull(initResult, "initialize 必须返回 result");
        String instructions = String.valueOf(initResult.get("instructions"));
        Assertions.assertTrue(instructions.contains("mig_query_ui_guide"),
                "initialize instructions 必须包含 mig_query_ui_guide");

        // 2.2 tools/list (default -> 12 tools: 7 read + 5 controlled write)
        Map<String, Object> listDefaultRpc = postMcpRpc("tools/list", Collections.<String, Object>emptyMap(), null, null);
        Map<String, Object> listDefaultResult = (Map<String, Object>) listDefaultRpc.get("result");
        List<Map<String, Object>> defaultTools = (List<Map<String, Object>>) listDefaultResult.get("tools");
        Assertions.assertNotNull(defaultTools);
        Assertions.assertEquals(12, defaultTools.size(), "default 视图应返回 12 个工具");

        Set<String> defaultToolNames = new LinkedHashSet<String>();
        for (Map<String, Object> t : defaultTools) {
            defaultToolNames.add(String.valueOf(t.get("name")));
        }
        Set<String> expectedReadTools = new LinkedHashSet<String>(Arrays.asList(
                "mig_query_platform",
                "mig_inspect_metadata",
                "mig_query_projects_and_dicts",
                "mig_query_jobs",
                "mig_query_runtime_and_audit",
                "mig_design_and_dryrun",
                "mig_query_ui_guide"
        ));
        Set<String> expectedWriteTools = new LinkedHashSet<String>(Arrays.asList(
                "mig_upsert_project",
                "mig_upsert_dict",
                "mig_create_mapping_job",
                "mig_update_mapping_job",
                "mig_batch_generate_jobs"
        ));
        Set<String> expectedAllTools = new LinkedHashSet<String>();
        expectedAllTools.addAll(expectedReadTools);
        expectedAllTools.addAll(expectedWriteTools);
        Assertions.assertEquals(expectedAllTools, defaultToolNames, "default 视图 12 工具清单应与 7 只读 + 5 受控写一致");

        String toolsListJson = objectMapper.writeValueAsString(listDefaultResult);
        Assertions.assertTrue(toolsListJson.length() < MAX_TOOLS_LIST_JSON_CHARS,
                "tools/list 全量描述符 JSON 过长，不利于 128k 上下文: " + toolsListJson.length());

        // 2.3 tools/list (readonly -> 7 read-only tools)
        Map<String, Object> listReadonlyRpc = postMcpRpc("tools/list", Collections.<String, Object>emptyMap(), "readonly", null);
        Map<String, Object> listReadonlyResult = (Map<String, Object>) listReadonlyRpc.get("result");
        List<Map<String, Object>> readonlyTools = (List<Map<String, Object>>) listReadonlyResult.get("tools");
        Assertions.assertEquals(7, readonlyTools.size(), "readonly 视图必须仅返回 7 个只读工具");
        Set<String> readonlyNames = new LinkedHashSet<String>();
        for (Map<String, Object> t : readonlyTools) {
            readonlyNames.add(String.valueOf(t.get("name")));
        }
        Assertions.assertEquals(expectedReadTools, readonlyNames, "readonly 视图不应暴露任何写工具");

        // 2.4 resources/list
        Map<String, Object> resListRpc = postMcpRpc("resources/list", Collections.<String, Object>emptyMap(), null, null);
        List<Map<String, Object>> resources = (List<Map<String, Object>>) ((Map<String, Object>) resListRpc.get("result")).get("resources");
        Assertions.assertTrue(containsUri(resources, "uri", "mig://guide/ui-playbook"),
                "resources/list 必须包含 mig://guide/ui-playbook");

        // 2.5 resources/templates/list
        Map<String, Object> tplListRpc = postMcpRpc("resources/templates/list", Collections.<String, Object>emptyMap(), null, null);
        List<Map<String, Object>> templates = (List<Map<String, Object>>) ((Map<String, Object>) tplListRpc.get("result")).get("resourceTemplates");
        Assertions.assertTrue(containsUri(templates, "uriTemplate", "mig://guide/ui-playbook/{topic}"),
                "resources/templates/list 必须包含 mig://guide/ui-playbook/{topic}");

        // 2.6 prompts/list
        Map<String, Object> promptListRpc = postMcpRpc("prompts/list", Collections.<String, Object>emptyMap(), null, null);
        List<Map<String, Object>> prompts = (List<Map<String, Object>>) ((Map<String, Object>) promptListRpc.get("result")).get("prompts");
        Assertions.assertTrue(containsUri(prompts, "name", "guide_how_to_use"),
                "prompts/list 必须包含 guide_how_to_use");

        // 2.7 resources/read: mig://guide/ui-playbook & mig://guide/ui-playbook/smart_picker
        Map<String, Object> readIndexRpc = postMcpRpc("resources/read", mapOf("uri", "mig://guide/ui-playbook"), null, null);
        List<Map<String, Object>> indexContents = (List<Map<String, Object>>) ((Map<String, Object>) readIndexRpc.get("result")).get("contents");
        Assertions.assertEquals(1, indexContents.size());
        String indexText = String.valueOf(indexContents.get(0).get("text"));
        Assertions.assertTrue(indexText.length() < MAX_SINGLE_RESPONSE_CHARS);
        Map<String, Object> parsedIndex = objectMapper.readValue(indexText, new TypeReference<Map<String, Object>>() {});
        Assertions.assertFalse(((List<?>) parsedIndex.get("guideIndex")).isEmpty());

        Map<String, Object> readPickerRpc = postMcpRpc("resources/read", mapOf("uri", "mig://guide/ui-playbook/smart_picker"), null, null);
        List<Map<String, Object>> pickerContents = (List<Map<String, Object>>) ((Map<String, Object>) readPickerRpc.get("result")).get("contents");
        Assertions.assertEquals(1, pickerContents.size());
        String pickerText = String.valueOf(pickerContents.get(0).get("text"));
        Assertions.assertTrue(pickerText.length() < MAX_SINGLE_RESPONSE_CHARS);
        Map<String, Object> parsedPicker = objectMapper.readValue(pickerText, new TypeReference<Map<String, Object>>() {});
        Assertions.assertEquals("smart_picker", parsedPicker.get("topic"));
        Assertions.assertFalse(((List<?>) parsedPicker.get("guides")).isEmpty());

        // 2.8 prompts/get: guide_how_to_use
        Map<String, Object> getPromptRpc = postMcpRpc(
                "prompts/get",
                mapOf("name", "guide_how_to_use", "arguments", mapOf("question", "1拆多表怎么共用主键？")),
                null,
                null
        );
        Map<String, Object> promptResult = (Map<String, Object>) getPromptRpc.get("result");
        Assertions.assertNotNull(promptResult, "prompts/get(guide_how_to_use) 必须返回 result");
        List<Map<String, Object>> messages = (List<Map<String, Object>>) promptResult.get("messages");
        Assertions.assertNotNull(messages);
        Assertions.assertFalse(messages.isEmpty());
        Map<String, Object> firstMsgContent = (Map<String, Object>) messages.get(0).get("content");
        String promptText = String.valueOf(firstMsgContent.get("text"));
        Assertions.assertTrue(promptText.contains("mig_query_ui_guide"), "guide_how_to_use 应引导调用 mig_query_ui_guide");
        Assertions.assertTrue(promptText.contains("1拆多表怎么共用主键"), "guide_how_to_use 应透传用户问题");
    }

    // ==================== 3. P0 & P1 核心工具全链路集成测试 ====================

    @Test
    @SuppressWarnings("unchecked")
    void testP0AndP1_UiGuideAndPlatformSectionsWithPasswordRedaction() throws Exception {
        String secretPwd = "TopSecret_MCP_Pwd_98765!";
        TestH2Env env = setupH2Datasources("platform", secretPwd);

        // 3.1 mig_query_ui_guide 按 topic 与中文 keyword 查询
        Map<String, Object> uiTopicRes = callMcpTool("mig_query_ui_guide", mapOf("topic", "post_sql"), null);
        Assertions.assertEquals(Boolean.TRUE, uiTopicRes.get("ok"));
        Map<String, Object> uiTopicData = (Map<String, Object>) uiTopicRes.get("data");
        Assertions.assertEquals("post_sql", uiTopicData.get("topic"));
        Assertions.assertTrue(asInt(uiTopicData.get("returned")) >= 1);

        Map<String, Object> uiKwRes = callMcpTool("mig_query_ui_guide", mapOf("keyword", "业务序列表", "limit", Integer.valueOf(3)), null);
        Assertions.assertEquals(Boolean.TRUE, uiKwRes.get("ok"));
        Map<String, Object> uiKwData = (Map<String, Object>) uiKwRes.get("data");
        List<Map<String, Object>> kwGuides = (List<Map<String, Object>>) uiKwData.get("guides");
        Assertions.assertFalse(kwGuides.isEmpty());
        Assertions.assertEquals("table_seq", kwGuides.get(0).get("topic"));

        // 3.2 mig_query_platform: overview / datasources / pools / backups
        Map<String, Object> platRes1 = callMcpTool(
                "mig_query_platform",
                mapOf("sections", Arrays.asList("overview", "datasources", "pools", "backups")),
                null
        );
        Assertions.assertEquals(Boolean.TRUE, platRes1.get("ok"));
        String platRes1Json = objectMapper.writeValueAsString(platRes1);
        Assertions.assertFalse(platRes1Json.contains(secretPwd), "mig_query_platform 严禁泄露明文数据库密码");

        Map<String, Object> platData1 = (Map<String, Object>) platRes1.get("data");
        Map<String, Object> overview = (Map<String, Object>) platData1.get("overview");
        Assertions.assertNotNull(overview);
        Assertions.assertTrue(asInt(overview.get("datasourceCount")) >= 2);

        List<Map<String, Object>> datasources = (List<Map<String, Object>>) platData1.get("datasources");
        Assertions.assertNotNull(datasources);
        boolean foundCreatedDs = false;
        for (Map<String, Object> ds : datasources) {
            Assertions.assertFalse(ds.containsKey("password"), "datasources 项不得含 password 字段");
            Assertions.assertFalse(ds.containsKey("passwordEnc"), "datasources 项不得含 passwordEnc 字段");
            if (env.srcDs.getName().equals(ds.get("name"))) {
                foundCreatedDs = true;
            }
        }
        Assertions.assertTrue(foundCreatedDs, "datasources 清单应包含新创建的测试数据源");

        Map<String, Object> pools = (Map<String, Object>) platData1.get("pools");
        Assertions.assertNotNull(pools, "pools 分片不应为空");
        Assertions.assertNotNull(pools.get("summary"));
        Assertions.assertNotNull(pools.get("controlPlane"));
        Assertions.assertNotNull(pools.get("datasources"));

        Map<String, Object> backups = (Map<String, Object>) platData1.get("backups");
        Assertions.assertNotNull(backups, "backups 分片不应为空");
        Assertions.assertNotNull(backups.get("policy"));
        Assertions.assertTrue(backups.containsKey("recentBackups"));

        // 3.3 mig_query_platform: tuning (含 hostInfo 和 presets)
        Map<String, Object> platTuning = callMcpTool(
                "mig_query_platform",
                mapOf("sections", Collections.singletonList("tuning")),
                null
        );
        Assertions.assertEquals(Boolean.TRUE, platTuning.get("ok"));
        Map<String, Object> tuning = (Map<String, Object>) ((Map<String, Object>) platTuning.get("data")).get("tuning");
        Assertions.assertNotNull(tuning);
        Assertions.assertNotNull(tuning.get("current"), "tuning 必须包含 current");
        Map<String, Object> hostInfo = (Map<String, Object>) tuning.get("hostInfo");
        Assertions.assertNotNull(hostInfo, "tuning 必须包含 hostInfo");
        Assertions.assertTrue(asInt(hostInfo.get("detectedCpuCores")) >= 1);
        List<Map<String, Object>> presets = (List<Map<String, Object>>) tuning.get("presets");
        Assertions.assertNotNull(presets, "tuning 必须包含 presets");
        Assertions.assertFalse(presets.isEmpty());
        Assertions.assertTrue(containsUri(presets, "code", "DEDICATED_8C32G_TURBO"),
                "tuning.presets 应包含 DEDICATED_8C32G_TURBO 预设");

        // 3.4 mig_query_platform: dslGuide & uiGuide
        Map<String, Object> platGuides = callMcpTool(
                "mig_query_platform",
                mapOf("sections", Arrays.asList("dslGuide", "uiGuide"),
                        "guideTopic", "functions",
                        "uiTopic", "smart_picker",
                        "limit", Integer.valueOf(4)),
                null
        );
        Assertions.assertEquals(Boolean.TRUE, platGuides.get("ok"));
        Map<String, Object> guidesData = (Map<String, Object>) platGuides.get("data");
        Map<String, Object> dslGuide = (Map<String, Object>) guidesData.get("dslGuide");
        Assertions.assertNotNull(dslGuide);
        Assertions.assertNotNull(dslGuide.get("aviatorFunctions"));
        Map<String, Object> uiGuide = (Map<String, Object>) guidesData.get("uiGuide");
        Assertions.assertNotNull(uiGuide);
        Assertions.assertEquals("smart_picker", uiGuide.get("topic"));
        Assertions.assertFalse(((List<?>) uiGuide.get("guides")).isEmpty());
    }

    @Test
    @SuppressWarnings("unchecked")
    void testP0_TableSequenceAndPostSqlClosedLoop() throws Exception {
        TestH2Env env = setupH2Datasources("p0loop", "");

        // 1. 创建项目并配置业务序列表 tableSequence
        Map<String, Object> createProjRes = callMcpTool("mig_upsert_project", mapOf(
                "name", "MCP_P0_闭环测试项目_" + env.tag,
                "sourceDsId", String.valueOf(env.srcDs.getId()),
                "sourceSchema", "PUBLIC",
                "targetDsId", String.valueOf(env.tgtDs.getId()),
                "targetSchema", "PUBLIC",
                "remark", "自动化回归测试项目"
        ), null);
        Assertions.assertEquals(Boolean.TRUE, createProjRes.get("ok"), "创建项目应成功: " + createProjRes);
        String projectId = String.valueOf(((Map<String, Object>) createProjRes.get("data")).get("id"));

        Map<String, Object> upsertSeqRes = callMcpTool("mig_upsert_project", mapOf(
                "projectId", projectId,
                "tableSequence", mapOf(
                        "enabled", Boolean.TRUE,
                        "tableName", "SYS_BIZ_SEQ",
                        "codeColumn", "SEQ_CODE",
                        "valueColumn", "CURR_VAL",
                        "prefixColumn", "PREFIX",
                        "lengthColumn", "PAD_LEN",
                        "valueMode", "LAST_USED",
                        "autoSync", Boolean.TRUE
                )
        ), null);
        Assertions.assertEquals(Boolean.TRUE, upsertSeqRes.get("ok"), "配置业务序列表应成功: " + upsertSeqRes);
        Map<String, Object> upsertSeqData = (Map<String, Object>) upsertSeqRes.get("data");
        Assertions.assertEquals(Boolean.TRUE, upsertSeqData.get("tableSequenceUpdated"));

        // 校验 scope="projectDetail" 与 scope="tableSequence"
        Map<String, Object> projDetailRes = callMcpTool("mig_query_projects_and_dicts",
                mapOf("scope", "projectDetail", "projectId", projectId), null);
        Assertions.assertEquals(Boolean.TRUE, projDetailRes.get("ok"));
        Map<String, Object> projDetailData = (Map<String, Object>) projDetailRes.get("data");
        Map<String, Object> tsSummary = (Map<String, Object>) projDetailData.get("tableSequence");
        Assertions.assertNotNull(tsSummary, "projectDetail 必须返回 tableSequence 摘要");
        Assertions.assertEquals(Boolean.TRUE, tsSummary.get("enabled"));
        Assertions.assertEquals("SYS_BIZ_SEQ", tsSummary.get("tableName"));

        Map<String, Object> tsDetailRes = callMcpTool("mig_query_projects_and_dicts",
                mapOf("scope", "tableSequence", "projectId", projectId), null);
        Assertions.assertEquals(Boolean.TRUE, tsDetailRes.get("ok"));
        Map<String, Object> tsDetailData = (Map<String, Object>) tsDetailRes.get("data");
        Map<String, Object> tsCfg = (Map<String, Object>) tsDetailData.get("config");
        Assertions.assertEquals(Boolean.TRUE, tsCfg.get("enabled"));
        Assertions.assertEquals("SYS_BIZ_SEQ", tsCfg.get("tableName"));
        Map<String, Object> tsPreview = (Map<String, Object>) tsDetailData.get("preview");
        Assertions.assertNotNull(tsPreview, "tableSequence 必须返回 preview 预览结果");
        Assertions.assertEquals(Boolean.TRUE, tsPreview.get("valid"), "序列表预览应通过: " + tsPreview);
        List<Map<String, Object>> tsEntries = (List<Map<String, Object>>) tsPreview.get("entries");
        Assertions.assertNotNull(tsEntries);
        Assertions.assertTrue(containsUri(tsEntries, "code", "ORD"), "序列表预览应包含编码 ORD: " + tsEntries);

        // 2. postSqls 闭环：创建任务 -> upsertPostSqls 新增 PRE/POST -> detail 验证 -> snapshotDiff 验证 -> removePostSqls 移除
        Map<String, Object> orderDsl = buildOrderJobDslMap(false);
        Map<String, Object> createJobRes = callMcpTool("mig_create_mapping_job", mapOf(
                "projectId", projectId,
                "jobName", "订单主表清洗闭环任务",
                "jobCode", "J_ORD_POSTSQL",
                "dsl", orderDsl
        ), null);
        Assertions.assertEquals(Boolean.TRUE, createJobRes.get("ok"), "创建订单映射任务应成功: " + createJobRes);
        String jobId = String.valueOf(((Map<String, Object>) createJobRes.get("data")).get("jobId"));

        Map<String, Object> preSql = mapOf(
                "name", "迁前清理草稿订单",
                "phase", "PRE",
                "enabled", Boolean.TRUE,
                "sql", "DELETE FROM ${targetSchema}.${targetTable} WHERE STATUS = 'TMP'",
                "onError", "FAIL_JOB",
                "timeoutSec", Integer.valueOf(120)
        );
        Map<String, Object> postSql = mapOf(
                "name", "迁后状态归档",
                "phase", "POST",
                "enabled", Boolean.TRUE,
                "sql", "UPDATE ${targetSchema}.${targetTable} SET STATUS = 'MIGRATED' WHERE STATUS = 'NEW'",
                "onError", "WARN_CONTINUE",
                "runWhenZeroRows", Boolean.TRUE,
                "timeoutSec", Integer.valueOf(180)
        );

        Map<String, Object> upsertPostRes = callMcpTool("mig_update_mapping_job", mapOf(
                "jobId", jobId,
                "patch", mapOf("upsertPostSqls", Arrays.asList(preSql, postSql)),
                "changeNote", "新增迁前与迁后清洗SQL"
        ), null);
        Assertions.assertEquals(Boolean.TRUE, upsertPostRes.get("ok"), "upsertPostSqls 应成功: " + upsertPostRes);

        // detail 确认返回 postSqls
        Map<String, Object> detailAfterAdd = callMcpTool("mig_query_jobs",
                mapOf("action", "detail", "jobId", jobId), null);
        Assertions.assertEquals(Boolean.TRUE, detailAfterAdd.get("ok"));
        Map<String, Object> detailDsl = (Map<String, Object>) ((Map<String, Object>) detailAfterAdd.get("data")).get("dsl");
        List<Map<String, Object>> targets = (List<Map<String, Object>>) detailDsl.get("targets");
        List<Map<String, Object>> returnedPostSqls = (List<Map<String, Object>>) targets.get(0).get("postSqls");
        Assertions.assertNotNull(returnedPostSqls, "detail 必须返回 postSqls");
        Assertions.assertEquals(2, returnedPostSqls.size(), "detail 应返回 2 条清洗 SQL");
        Assertions.assertEquals("PRE", returnedPostSqls.get(0).get("phase"));
        Assertions.assertEquals("POST", returnedPostSqls.get(1).get("phase"));

        // snapshotDiff 确认 identical=false 且精准显示 postSqls 变更
        Map<String, Object> diffRes = callMcpTool("mig_query_jobs", mapOf(
                "action", "snapshotDiff",
                "jobId", jobId,
                "fromVersion", Integer.valueOf(1),
                "toVersion", Integer.valueOf(2)
        ), null);
        Assertions.assertEquals(Boolean.TRUE, diffRes.get("ok"), "snapshotDiff 应成功: " + diffRes);
        Map<String, Object> diffObj = (Map<String, Object>) ((Map<String, Object>) diffRes.get("data")).get("diff");
        Assertions.assertEquals(Boolean.FALSE, diffObj.get("identical"),
                "仅新增 postSqls 时 snapshotDiff 不得误报 identical=true: " + diffObj);
        List<Map<String, Object>> targetsChanged = (List<Map<String, Object>>) diffObj.get("targetsChanged");
        Assertions.assertNotNull(targetsChanged, "snapshotDiff 必须包含 targetsChanged: " + diffObj);
        Assertions.assertFalse(targetsChanged.isEmpty());
        Map<String, Object> metaChanges = (Map<String, Object>) targetsChanged.get(0).get("metaChanges");
        Assertions.assertNotNull(metaChanges, "targetsChanged[0] 必须包含 metaChanges: " + targetsChanged.get(0));
        Assertions.assertTrue(metaChanges.containsKey("postSqls"), "metaChanges 必须精准体现 postSqls 变更: " + metaChanges);

        // removePostSqls 移除
        Map<String, Object> removePostRes = callMcpTool("mig_update_mapping_job", mapOf(
                "jobId", jobId,
                "patch", mapOf("removePostSqls", Arrays.asList("迁前清理草稿订单", "迁后状态归档")),
                "changeNote", "移除清洗SQL"
        ), null);
        Assertions.assertEquals(Boolean.TRUE, removePostRes.get("ok"), "removePostSqls 应成功: " + removePostRes);

        Map<String, Object> detailAfterRemove = callMcpTool("mig_query_jobs",
                mapOf("action", "detail", "jobId", jobId), null);
        Assertions.assertEquals(Boolean.TRUE, detailAfterRemove.get("ok"));
        Map<String, Object> dslAfterRemove = (Map<String, Object>) ((Map<String, Object>) detailAfterRemove.get("data")).get("dsl");
        List<Map<String, Object>> targetsAfterRemove = (List<Map<String, Object>>) dslAfterRemove.get("targets");
        Object remainingPostSqls = targetsAfterRemove.get(0).get("postSqls");
        Assertions.assertTrue(remainingPostSqls == null || ((List<?>) remainingPostSqls).isEmpty(),
                "removePostSqls 后 postSqls 应为空: " + remainingPostSqls);
    }

    @Test
    @SuppressWarnings("unchecked")
    void testP0_ValidatePostSqlAllowsValidUpdateAndBlocksDdl() throws Exception {
        TestH2Env env = setupH2Datasources("p0vsql", "");
        Map<String, Object> createProjRes = callMcpTool("mig_upsert_project", mapOf(
                "name", "MCP_P0_清洗SQL预检项目_" + env.tag,
                "sourceDsId", String.valueOf(env.srcDs.getId()),
                "sourceSchema", "PUBLIC",
                "targetDsId", String.valueOf(env.tgtDs.getId()),
                "targetSchema", "PUBLIC"
        ), null);
        Assertions.assertEquals(Boolean.TRUE, createProjRes.get("ok"));
        String projectId = String.valueOf(((Map<String, Object>) createProjRes.get("data")).get("id"));

        // 合法 UPDATE 校验通过（含只读 EXPLAIN 检查）
        Map<String, Object> validUpdateRes = callMcpTool("mig_design_and_dryrun", mapOf(
                "action", "validatePostSql",
                "projectId", projectId,
                "targetTable", "TGT_ORDER",
                "phase", "POST",
                "explainCheck", Boolean.TRUE,
                "sql", "UPDATE ${targetSchema}.${targetTable} SET STATUS = 'MIGRATED' WHERE ID > 0"
        ), null);
        Assertions.assertEquals(Boolean.TRUE, validUpdateRes.get("ok"), "validatePostSql 合法 UPDATE 调用应成功: " + validUpdateRes);
        Map<String, Object> validUpdateData = (Map<String, Object>) validUpdateRes.get("data");
        Assertions.assertEquals(Integer.valueOf(1), validUpdateData.get("validCount"));
        Assertions.assertEquals(Integer.valueOf(0), validUpdateData.get("invalidCount"));
        List<Map<String, Object>> validUpdateList = (List<Map<String, Object>>) validUpdateData.get("results");
        Assertions.assertEquals(Boolean.TRUE, validUpdateList.get(0).get("valid"));

        // 非法 DROP TABLE / TRUNCATE 被拦截
        Map<String, Object> dangerSqlRes = callMcpTool("mig_design_and_dryrun", mapOf(
                "action", "validatePostSql",
                "projectId", projectId,
                "targetTable", "TGT_ORDER",
                "postSqls", Arrays.asList(
                        mapOf("name", "非法删表", "phase", "PRE", "sql", "DROP TABLE TGT_ORDER"),
                        mapOf("name", "非法清空", "phase", "PRE", "sql", "TRUNCATE TABLE TGT_ORDER")
                )
        ), null);
        Assertions.assertEquals(Boolean.TRUE, dangerSqlRes.get("ok"));
        Map<String, Object> dangerData = (Map<String, Object>) dangerSqlRes.get("data");
        Assertions.assertEquals(Integer.valueOf(0), dangerData.get("validCount"), "DROP/TRUNCATE 不得通过校验: " + dangerData);
        Assertions.assertEquals(Integer.valueOf(2), dangerData.get("invalidCount"), "DROP 与 TRUNCATE 必须全部被拦截");
        List<Map<String, Object>> dangerResults = (List<Map<String, Object>>) dangerData.get("results");
        Assertions.assertEquals(Boolean.FALSE, dangerResults.get(0).get("valid"));
        Assertions.assertFalse(isBlank(dangerResults.get(0).get("error")));
        Assertions.assertEquals(Boolean.FALSE, dangerResults.get(1).get("valid"));
        Assertions.assertFalse(isBlank(dangerResults.get(1).get("error")));
    }

    @Test
    @SuppressWarnings("unchecked")
    void testP0_EvalExprSandboxWithTargetRowsSingleAndMultiRow() throws Exception {
        // 单行 targetRows（不传 rows）
        Map<String, Object> singleRes = callMcpTool("mig_design_and_dryrun", mapOf(
                "action", "evalExpr",
                "expr", "decode($tgt.CUST_TYPE, '01', '个人', '企业')",
                "targetRows", Collections.singletonList(mapOf("CUST_TYPE", "01"))
        ), null);
        Assertions.assertEquals(Boolean.TRUE, singleRes.get("ok"), "$tgt 单行 evalExpr 应成功: " + singleRes);
        Map<String, Object> singleData = (Map<String, Object>) singleRes.get("data");
        Assertions.assertEquals(Integer.valueOf(1), singleData.get("passCount"));
        List<Map<String, Object>> singleItems = (List<Map<String, Object>>) singleData.get("results");
        Assertions.assertEquals("个人", singleItems.get(0).get("value"));

        // 多行 targetRows（省略 rows 时也应按 targetRows 行数补齐评估，不得静默丢失后续行）
        Map<String, Object> multiRes = callMcpTool("mig_design_and_dryrun", mapOf(
                "action", "evalExpr",
                "expr", "decode($tgt.CUST_TYPE, '01', '个人', '企业')",
                "targetRows", Arrays.asList(
                        mapOf("CUST_TYPE", "01"),
                        mapOf("CUST_TYPE", "02")
                )
        ), null);
        Assertions.assertEquals(Boolean.TRUE, multiRes.get("ok"), "$tgt 多行 evalExpr 应成功: " + multiRes);
        Map<String, Object> multiData = (Map<String, Object>) multiRes.get("data");
        Assertions.assertEquals(Integer.valueOf(2), multiData.get("passCount"),
                "仅传 2 行 targetRows 且省略 rows 时，passCount 应为 2（实际返回: " + multiData + "）");
        Assertions.assertEquals(Integer.valueOf(0), multiData.get("errorCount"));
        List<Map<String, Object>> multiItems = (List<Map<String, Object>>) multiData.get("results");
        Assertions.assertEquals(2, multiItems.size());
        Assertions.assertEquals("个人", multiItems.get(0).get("value"));
        Assertions.assertEquals("企业", multiItems.get(1).get("value"));
    }

    @Test
    @SuppressWarnings("unchecked")
    void testP1_GovernanceDiagnostics_BatchConfigTruncateGuard_AndReadonlyHardBlock() throws Exception {
        TestH2Env env = setupH2Datasources("p1gov", "");

        Map<String, Object> createProjRes = callMcpTool("mig_upsert_project", mapOf(
                "name", "MCP_P1_治理与诊断项目_" + env.tag,
                "sourceDsId", String.valueOf(env.srcDs.getId()),
                "sourceSchema", "PUBLIC",
                "targetDsId", String.valueOf(env.tgtDs.getId()),
                "targetSchema", "PUBLIC"
        ), null);
        Assertions.assertEquals(Boolean.TRUE, createProjRes.get("ok"));
        String projectId = String.valueOf(((Map<String, Object>) createProjRes.get("data")).get("id"));

        // 创建客户任务（snowflake 主键 + 一列 PENDING 审阅标旗）和订单任务
        Map<String, Object> custJobRes = callMcpTool("mig_create_mapping_job", mapOf(
                "projectId", projectId,
                "jobName", "客户主表迁移",
                "jobCode", "J_CUST",
                "dsl", buildCustomerJobDslMap()
        ), null);
        Assertions.assertEquals(Boolean.TRUE, custJobRes.get("ok"), "创建客户任务应成功: " + custJobRes);
        String custJobId = String.valueOf(((Map<String, Object>) custJobRes.get("data")).get("jobId"));

        Map<String, Object> ordJobRes = callMcpTool("mig_create_mapping_job", mapOf(
                "projectId", projectId,
                "jobName", "订单明细迁移",
                "jobCode", "J_ORD",
                "dsl", buildOrderJobDslMap(true)
        ), null);
        Assertions.assertEquals(Boolean.TRUE, ordJobRes.get("ok"), "创建订单任务应成功: " + ordJobRes);
        String ordJobId = String.valueOf(((Map<String, Object>) ordJobRes.get("data")).get("jobId"));

        // 1. batchLint
        Map<String, Object> lintRes = callMcpTool("mig_design_and_dryrun", mapOf(
                "action", "batchLint",
                "projectId", projectId,
                "issuesOnly", Boolean.FALSE
        ), null);
        Assertions.assertEquals(Boolean.TRUE, lintRes.get("ok"), "batchLint 应成功: " + lintRes);
        Map<String, Object> lintData = (Map<String, Object>) lintRes.get("data");
        Assertions.assertNotNull(lintData);
        Assertions.assertTrue(asInt(lintData.get("totalChecked")) >= 2 || asInt(lintData.get("checkedCount")) >= 2
                        || asInt(lintData.get("total")) >= 2,
                "batchLint 应体检至少 2 个任务: " + lintData);

        // 2. fieldReviews -> resolveFieldReviews -> fieldReviews 确认消标
        Map<String, Object> reviewsBefore = callMcpTool("mig_query_projects_and_dicts", mapOf(
                "scope", "fieldReviews",
                "projectId", projectId,
                "reviewStatus", "PENDING"
        ), null);
        Assertions.assertEquals(Boolean.TRUE, reviewsBefore.get("ok"));
        Map<String, Object> reviewsBeforeData = (Map<String, Object>) reviewsBefore.get("data");
        Assertions.assertEquals(Integer.valueOf(1), reviewsBeforeData.get("totalPendingCount"));
        List<Map<String, Object>> pendingItems = (List<Map<String, Object>>) reviewsBeforeData.get("items");
        Assertions.assertEquals(1, pendingItems.size());
        Assertions.assertEquals("CUST_LABEL", pendingItems.get(0).get("targetCol"));

        Map<String, Object> resolveRes = callMcpTool("mig_update_mapping_job", mapOf(
                "jobId", custJobId,
                "resolveFieldReviews", mapOf(
                        "targetTable", "TGT_CUSTOMER",
                        "targetCols", Collections.singletonList("CUST_LABEL"),
                        "reviewStatus", "CONFIRMED",
                        "remark", "已与业务核对口径"
                )
        ), null);
        Assertions.assertEquals(Boolean.TRUE, resolveRes.get("ok"), "resolveFieldReviews 应成功: " + resolveRes);
        Map<String, Object> resolveData = (Map<String, Object>) resolveRes.get("data");
        Assertions.assertEquals(Integer.valueOf(1), resolveData.get("updatedCount"));
        Assertions.assertEquals(Integer.valueOf(0), resolveData.get("pendingReviewFieldCount"));

        Map<String, Object> reviewsAfter = callMcpTool("mig_query_projects_and_dicts", mapOf(
                "scope", "fieldReviews",
                "projectId", projectId,
                "reviewStatus", "PENDING"
        ), null);
        Assertions.assertEquals(Boolean.TRUE, reviewsAfter.get("ok"));
        Assertions.assertEquals(Integer.valueOf(0), ((Map<String, Object>) reviewsAfter.get("data")).get("totalPendingCount"));

        // 3. idMapProviders
        Map<String, Object> idProvRes = callMcpTool("mig_query_projects_and_dicts", mapOf(
                "scope", "idMapProviders",
                "projectId", projectId
        ), null);
        Assertions.assertEquals(Boolean.TRUE, idProvRes.get("ok"));
        List<Map<String, Object>> providers = (List<Map<String, Object>>) ((Map<String, Object>) idProvRes.get("data")).get("providers");
        Assertions.assertNotNull(providers);
        Assertions.assertTrue(containsUri(providers, "jobCode", "J_CUST"),
                "idMapProviders 应列出 J_CUST 任务: " + providers);

        // 4. chaosScan
        Map<String, Object> chaosRes = callMcpTool("mig_design_and_dryrun", mapOf(
                "action", "chaosScan",
                "projectId", projectId,
                "scanMode", "FAST_SAMPLE",
                "includeWidenDdl", Boolean.TRUE
        ), null);
        Assertions.assertEquals(Boolean.TRUE, chaosRes.get("ok"), "chaosScan 应成功: " + chaosRes);
        Assertions.assertNotNull(chaosRes.get("data"));

        // 5. discoverImplicitFk
        Map<String, Object> fkRes = callMcpTool("mig_design_and_dryrun", mapOf(
                "action", "discoverImplicitFk",
                "projectId", projectId,
                "onlyMappedTables", Boolean.TRUE,
                "minConfidence", Double.valueOf(0.3)
        ), null);
        Assertions.assertEquals(Boolean.TRUE, fkRes.get("ok"), "discoverImplicitFk 应成功: " + fkRes);
        Assertions.assertNotNull(fkRes.get("data"));

        // 6. rowXRay (不传 pkValue -> 返回可追踪目标表列表)
        Map<String, Object> xrayRes = callMcpTool("mig_query_runtime_and_audit", mapOf(
                "scope", "rowXRay",
                "projectId", projectId
        ), null);
        Assertions.assertEquals(Boolean.TRUE, xrayRes.get("ok"), "rowXRay 列表模式应成功: " + xrayRes);
        Map<String, Object> xrayData = (Map<String, Object>) xrayRes.get("data");
        Assertions.assertEquals("LIST_TARGETS", xrayData.get("mode"));
        List<Map<String, Object>> xrayTargets = (List<Map<String, Object>>) xrayData.get("targets");
        Assertions.assertNotNull(xrayTargets);
        Assertions.assertTrue(containsUri(xrayTargets, "targetTable", "TGT_CUSTOMER"),
                "rowXRay 目标表列表应包含 TGT_CUSTOMER: " + xrayTargets);
        Assertions.assertTrue(containsUri(xrayTargets, "targetTable", "TGT_ORDER"),
                "rowXRay 目标表列表应包含 TGT_ORDER: " + xrayTargets);

        // 7. batchUpdateConfig (batchConfig)：TRUNCATE 未传 confirmTruncate=true 必须被硬拦截
        Map<String, Object> truncBlocked = callMcpTool("mig_update_mapping_job", mapOf(
                "projectId", projectId,
                "jobIds", Arrays.asList(custJobId, ordJobId),
                "batchConfig", mapOf("preCleanMode", "TRUNCATE", "batchSize", Integer.valueOf(2000))
        ), null);
        Assertions.assertEquals(Boolean.FALSE, truncBlocked.get("ok"),
                "batchConfig 含 TRUNCATE 且未传 confirmTruncate=true 时必须拦截: " + truncBlocked);
        Assertions.assertEquals("TRUNCATE_CONFIRM_REQUIRED", truncBlocked.get("errorCode"));

        // 显式传 confirmTruncate=true 或非高危配置应放行
        Map<String, Object> batchCfgOk = callMcpTool("mig_update_mapping_job", mapOf(
                "projectId", projectId,
                "jobIds", Arrays.asList(custJobId, ordJobId),
                "confirmTruncate", Boolean.TRUE,
                "batchConfig", mapOf("preCleanMode", "TRUNCATE", "batchSize", Integer.valueOf(2500))
        ), null);
        Assertions.assertEquals(Boolean.TRUE, batchCfgOk.get("ok"),
                "传 confirmTruncate=true 时 batchConfig 应放行: " + batchCfgOk);
        Assertions.assertEquals(Integer.valueOf(2), ((Map<String, Object>) batchCfgOk.get("data")).get("updatedCount"));

        // 8. readonly 视图硬拦截全部 5 个受控写工具
        Map<String, Map<String, Object>> writeToolInvocations = new LinkedHashMap<String, Map<String, Object>>();
        writeToolInvocations.put("mig_upsert_project", mapOf("name", "RO_SHOULD_FAIL"));
        writeToolInvocations.put("mig_upsert_dict", mapOf("dictCode", "RO_DICT", "dictName", "只读拦截字典"));
        writeToolInvocations.put("mig_create_mapping_job", mapOf("projectId", projectId, "jobName", "RO_JOB", "dsl", orderDslStub()));
        writeToolInvocations.put("mig_update_mapping_job", mapOf("jobId", ordJobId, "patch", mapOf("jobName", "RO_RENAME")));
        writeToolInvocations.put("mig_batch_generate_jobs", mapOf("projectId", projectId, "autoSelectMatched", Boolean.TRUE));

        Assertions.assertEquals(5, writeToolInvocations.size());
        for (Map.Entry<String, Map<String, Object>> entry : writeToolInvocations.entrySet()) {
            String toolName = entry.getKey();
            Map<String, Object> rpc = postMcpRpc(
                    "tools/call",
                    mapOf("name", toolName, "arguments", entry.getValue()),
                    "readonly",
                    null
            );
            Map<String, Object> rpcResult = (Map<String, Object>) rpc.get("result");
            Assertions.assertNotNull(rpcResult, "readonly 拦截 " + toolName + " 应返回 JSON-RPC result");
            Assertions.assertEquals(Boolean.TRUE, rpcResult.get("isError"),
                    "readonly 视图调用写工具 " + toolName + " 必须标记 isError=true");

            Map<String, Object> payload = extractToolCallPayload(rpc);
            Assertions.assertEquals(Boolean.FALSE, payload.get("ok"),
                    "readonly 视图调用写工具 " + toolName + " 必须返回 ok=false");
            Assertions.assertEquals("MCP_READONLY_DENIED", payload.get("errorCode"),
                    "readonly 视图调用写工具 " + toolName + " 必须返回 MCP_READONLY_DENIED: " + payload);
        }

        // 9. enableIdMapping 返回体必须包含最新 version
        Map<String, Object> enableIdRes = callMcpTool("mig_update_mapping_job", mapOf(
                "jobId", custJobId,
                "enableIdMapping", mapOf("domain", "CUST_TEST_DOMAIN")
        ), null);
        Assertions.assertEquals(Boolean.TRUE, enableIdRes.get("ok"), "enableIdMapping 应成功: " + enableIdRes);
        Map<String, Object> enableIdData = (Map<String, Object>) enableIdRes.get("data");
        Assertions.assertNotNull(enableIdData.get("version"), "enableIdMapping 必须回传最新 version 供乐观锁续接");
    }

    @Test
    @SuppressWarnings("unchecked")
    void testWave2SimulationFixes_ColloquialSearch_NaturalSentence_AndStatelessProtocolHeader() throws Exception {
        // 1. 口语短问句与自然语言长句检索回归（来自 128k 真机答疑压测暴露项）
        Map<String, String> queryExpectations = new LinkedHashMap<String, String>();
        queryExpectations.put("报错怎么修", "trouble_data_and_expr");
        queryExpectations.put("uuid不裂页怎么选", "picker_id_gen_and_const_expr");
        queryExpectations.put("全表清空怕删错", "editor_pre_post_sql");
        queryExpectations.put("怎么把逗号拆成多行", "editor_row_explode_and_route");
        queryExpectations.put("怎么备份配置", "ops_metastore_switch_ddl_backup");
        queryExpectations.put("怎么回滚改坏的任务", "editor_dryrun_and_snapshots");
        queryExpectations.put("新表字段B要根据新表刚算出来的字段A做多条件分支", "picker_target_derive");
        queryExpectations.put("单行X光 百万行分桶二分定位", "step04_verify_bucket_xray");

        for (Map.Entry<String, String> e : queryExpectations.entrySet()) {
            Map<String, Object> res = uiPlaybookProvider.queryPlaybook("all", e.getKey(), 6);
            List<Map<String, Object>> guides = (List<Map<String, Object>>) res.get("guides");
            Assertions.assertNotNull(guides);
            Assertions.assertFalse(guides.isEmpty(), "口语/自然问句「" + e.getKey() + "」不应 0 命中");
            List<String> top3Ids = new ArrayList<String>();
            for (int i = 0; i < Math.min(3, guides.size()); i++) {
                top3Ids.add(String.valueOf(guides.get(i).get("id")));
            }
            Assertions.assertTrue(top3Ids.contains(e.getValue()),
                    "问句「" + e.getKey() + "」Top3 应命中 " + e.getValue() + "，实际 Top3=" + top3Ids);
        }

        // 2. 无状态 MCP-Protocol-Version: 2025-06-18 请求头（不带 Mcp-Session-Id）应自动返回 structuredContent
        Map<String, Object> body = new LinkedHashMap<String, Object>();
        body.put("jsonrpc", "2.0");
        body.put("id", Integer.valueOf(909));
        body.put("method", "tools/call");
        body.put("params", mapOf("name", "mig_query_ui_guide", "arguments", mapOf("keyword", "uuid不裂页怎么选")));
        MvcResult mvcRes = mockMvc.perform(MockMvcRequestBuilders.post("/mcp")
                        .contentType(MediaType.APPLICATION_JSON)
                        .header("MCP-Protocol-Version", "2025-06-18")
                        .content(objectMapper.writeValueAsString(body)))
                .andExpect(MockMvcResultMatchers.status().isOk())
                .andReturn();
        Map<String, Object> rpc = objectMapper.readValue(
                mvcRes.getResponse().getContentAsString(StandardCharsets.UTF_8),
                new TypeReference<Map<String, Object>>() {});
        Map<String, Object> result = (Map<String, Object>) rpc.get("result");
        Assertions.assertNotNull(result.get("structuredContent"),
                "携带 MCP-Protocol-Version: 2025-06-18 请求头时应返回 structuredContent");
    }

    // ==================== 测试数据与 HTTP/RPC 辅助方法 ====================

    private static class TestH2Env {
        String tag;
        MigDatasource srcDs;
        MigDatasource tgtDs;
    }

    private TestH2Env setupH2Datasources(String tag, String password) throws Exception {
        long ts = System.nanoTime();
        String uniq = tag + "_" + ts;
        String srcUrl = "jdbc:h2:mem:mcp_src_" + uniq + ";DB_CLOSE_DELAY=-1;DATABASE_TO_UPPER=TRUE";
        String tgtUrl = "jdbc:h2:mem:mcp_tgt_" + uniq + ";DB_CLOSE_DELAY=-1;DATABASE_TO_UPPER=TRUE";

        try (Connection sc = DriverManager.getConnection(srcUrl, "sa", password);
             Statement st = sc.createStatement()) {
            st.execute("CREATE TABLE SRC_CUSTOMER ("
                    + "CUST_ID BIGINT PRIMARY KEY, "
                    + "CUST_NAME VARCHAR(64), "
                    + "CUST_TYPE VARCHAR(8), "
                    + "PHONE VARCHAR(32))");
            st.execute("CREATE TABLE SRC_ORDER ("
                    + "ORDER_ID BIGINT PRIMARY KEY, "
                    + "CUST_ID BIGINT, "
                    + "BIZ_NO VARCHAR(64), "
                    + "AMOUNT DECIMAL(12,2), "
                    + "STATUS VARCHAR(16))");
            for (int i = 1; i <= 10; i++) {
                String ctype = (i % 2 == 1) ? "01" : "02";
                st.execute("INSERT INTO SRC_CUSTOMER VALUES (" + i + ", '客户" + i + "', '" + ctype + "', '138000000" + String.format("%02d", i) + "')");
                st.execute("INSERT INTO SRC_ORDER VALUES (" + (100 + i) + ", " + i + ", 'ORD-" + i + "', " + (i * 100) + ".50, 'NEW')");
            }
        }

        try (Connection tc = DriverManager.getConnection(tgtUrl, "sa", password);
             Statement st = tc.createStatement()) {
            st.execute("CREATE TABLE TGT_CUSTOMER ("
                    + "ID BIGINT PRIMARY KEY, "
                    + "CUST_NAME VARCHAR(64), "
                    + "CUST_TYPE VARCHAR(8), "
                    + "CUST_LABEL VARCHAR(32))");
            st.execute("CREATE TABLE TGT_ORDER ("
                    + "ID BIGINT PRIMARY KEY, "
                    + "CUST_ID BIGINT, "
                    + "BIZ_NO VARCHAR(64), "
                    + "AMOUNT DECIMAL(12,2), "
                    + "STATUS VARCHAR(16))");
            st.execute("CREATE TABLE SYS_BIZ_SEQ ("
                    + "SEQ_CODE VARCHAR(32) PRIMARY KEY, "
                    + "CURR_VAL BIGINT, "
                    + "PREFIX VARCHAR(16), "
                    + "PAD_LEN INT)");
            st.execute("INSERT INTO SYS_BIZ_SEQ VALUES ('ORD', 100, 'ORD', 6)");
            st.execute("INSERT INTO SYS_BIZ_SEQ VALUES ('CUST', 50, 'CUS', 8)");
        }

        DatasourceService.DatasourceUpsertReq sReq = new DatasourceService.DatasourceUpsertReq();
        sReq.setName("MCP_SRC_" + uniq);
        sReq.setRole("SOURCE");
        sReq.setDbType("H2");
        sReq.setJdbcUrl(srcUrl);
        sReq.setUsername("sa");
        sReq.setPassword(password);
        sReq.setDefaultSchema("PUBLIC");
        MigDatasource srcDs = datasourceService.create(sReq);

        DatasourceService.DatasourceUpsertReq tReq = new DatasourceService.DatasourceUpsertReq();
        tReq.setName("MCP_TGT_" + uniq);
        tReq.setRole("TARGET");
        tReq.setDbType("H2");
        tReq.setJdbcUrl(tgtUrl);
        tReq.setUsername("sa");
        tReq.setPassword(password);
        tReq.setDefaultSchema("PUBLIC");
        MigDatasource tgtDs = datasourceService.create(tReq);

        TestH2Env env = new TestH2Env();
        env.tag = uniq;
        env.srcDs = srcDs;
        env.tgtDs = tgtDs;
        return env;
    }

    private Map<String, Object> buildCustomerJobDslMap() {
        return mapOf(
                "source", mapOf(
                        "mode", "SINGLE",
                        "baseTable", mapOf(
                                "schema", "PUBLIC",
                                "table", "SRC_CUSTOMER",
                                "alias", "t0",
                                "pkColumns", Collections.singletonList("CUST_ID")
                        )
                ),
                "targets", Collections.singletonList(mapOf(
                        "targetId", "tgt_customer",
                        "schema", "PUBLIC",
                        "table", "TGT_CUSTOMER",
                        "pkStrategy", mapOf("mode", "EXPR"),
                        "fieldMappings", Arrays.asList(
                                mapOf("targetCol", "ID", "mode", "EXPR", "expr", "snowflake()"),
                                mapOf("targetCol", "CUST_NAME", "mode", "DIRECT", "sourceCol", "t0.CUST_NAME"),
                                mapOf("targetCol", "CUST_TYPE", "mode", "DIRECT", "sourceCol", "t0.CUST_TYPE"),
                                mapOf("targetCol", "CUST_LABEL", "mode", "EXPR",
                                        "expr", "decode($tgt.CUST_TYPE, '01', '个人', '企业')",
                                        "reviewStatus", "PENDING",
                                        "remark", "待确认企业客户展示口径")
                        )
                ))
        );
    }

    private Map<String, Object> buildOrderJobDslMap(boolean includeCustId) {
        List<Map<String, Object>> fields = new ArrayList<Map<String, Object>>();
        fields.add(mapOf("targetCol", "ID", "mode", "DIRECT", "sourceCol", "t0.ORDER_ID"));
        if (includeCustId) {
            fields.add(mapOf("targetCol", "CUST_ID", "mode", "DIRECT", "sourceCol", "t0.CUST_ID"));
        }
        fields.add(mapOf("targetCol", "BIZ_NO", "mode", "DIRECT", "sourceCol", "t0.BIZ_NO"));
        fields.add(mapOf("targetCol", "AMOUNT", "mode", "DIRECT", "sourceCol", "t0.AMOUNT"));
        fields.add(mapOf("targetCol", "STATUS", "mode", "DIRECT", "sourceCol", "t0.STATUS"));

        return mapOf(
                "source", mapOf(
                        "mode", "SINGLE",
                        "baseTable", mapOf(
                                "schema", "PUBLIC",
                                "table", "SRC_ORDER",
                                "alias", "t0",
                                "pkColumns", Collections.singletonList("ORDER_ID")
                        )
                ),
                "targets", Collections.singletonList(mapOf(
                        "targetId", "tgt_order",
                        "schema", "PUBLIC",
                        "table", "TGT_ORDER",
                        "pkStrategy", mapOf("mode", "KEEP_SOURCE"),
                        "fieldMappings", fields
                ))
        );
    }

    private Map<String, Object> orderDslStub() {
        return buildOrderJobDslMap(false);
    }

    private Map<String, Object> callMcpTool(String toolName, Map<String, Object> arguments, String profile) throws Exception {
        Map<String, Object> rpc = postMcpRpc(
                "tools/call",
                mapOf("name", toolName, "arguments", arguments == null ? Collections.<String, Object>emptyMap() : arguments),
                profile,
                null
        );
        return extractToolCallPayload(rpc);
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> extractToolCallPayload(Map<String, Object> rpcResponse) throws Exception {
        Map<String, Object> result = (Map<String, Object>) rpcResponse.get("result");
        Assertions.assertNotNull(result, "tools/call 必须返回 result: " + rpcResponse);
        List<Map<String, Object>> content = (List<Map<String, Object>>) result.get("content");
        Assertions.assertNotNull(content);
        Assertions.assertFalse(content.isEmpty());
        String text = String.valueOf(content.get(0).get("text"));
        return objectMapper.readValue(text, new TypeReference<Map<String, Object>>() {});
    }

    private Map<String, Object> postMcpRpc(String method, Map<String, Object> params,
                                           String profileParam, String sessionId) throws Exception {
        Map<String, Object> body = new LinkedHashMap<String, Object>();
        body.put("jsonrpc", "2.0");
        body.put("id", method + "-" + System.nanoTime());
        body.put("method", method);
        body.put("params", params == null ? Collections.<String, Object>emptyMap() : params);

        String url = (profileParam == null || profileParam.isEmpty())
                ? "/mcp"
                : "/mcp?profile=" + profileParam;
        MockHttpServletRequestBuilder req = MockMvcRequestBuilders.post(url)
                .contentType(MediaType.APPLICATION_JSON)
                .content(objectMapper.writeValueAsString(body));
        if (sessionId != null && !sessionId.isEmpty()) {
            req.header("Mcp-Session-Id", sessionId);
        }

        MvcResult mvcResult = mockMvc.perform(req)
                .andExpect(MockMvcResultMatchers.status().isOk())
                .andReturn();
        String respJson = mvcResult.getResponse().getContentAsString(StandardCharsets.UTF_8);
        return objectMapper.readValue(respJson, new TypeReference<Map<String, Object>>() {});
    }

    private static boolean containsUri(List<Map<String, Object>> list, String field, String expected) {
        if (list == null) return false;
        for (Map<String, Object> item : list) {
            if (item != null && expected.equals(item.get(field))) {
                return true;
            }
        }
        return false;
    }

    private static boolean isBlank(Object val) {
        return val == null || String.valueOf(val).trim().isEmpty();
    }

    private static int asInt(Object val) {
        return val instanceof Number ? ((Number) val).intValue() : 0;
    }

    private static Map<String, Object> mapOf(Object... kv) {
        Map<String, Object> m = new LinkedHashMap<String, Object>();
        for (int i = 0; i + 1 < kv.length; i += 2) {
            m.put(String.valueOf(kv[i]), kv[i + 1]);
        }
        return m;
    }
}
