package com.company.migrator.mcp;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;
import org.springframework.stereotype.Component;

/**
 * DB Migrator Web UI 权威操作指南知识库（纯 Java 8，零外部依赖）。
 * <p>
 * 驱动 {@code mig_query_ui_guide} 工具以及 {@code mig://guide/ui-playbook} /
 * {@code mig://guide/ui-playbook/{topic}} MCP Resources，帮助 AI 用 100% 真实页面菜单、
 * 按钮文案、弹窗 Tab 与输入框示例精准指导同事使用平台。
 */
@Component
public class McpUiPlaybookProvider {

    private static final int DEFAULT_LIMIT = 6;
    private static final int MAX_LIMIT = 15;
    private static final Pattern TOKEN_SPLIT = Pattern.compile("[\\s,，、;；/|\\+→>-]+");
    private static final Set<String> CJK_STOP_GRAMS = Collections.unmodifiableSet(new LinkedHashSet<String>(Arrays.asList(
            "怎么", "如何", "哪里", "在哪", "什么", "怎样", "请问", "一下", "可以", "需要",
            "操作", "使用", "系统", "平台", "界面", "页面", "功能", "这个", "那个", "帮忙"
    )));

    private static final String ANSWER_GUIDELINE =
            "回答同事咨询时必须严格按「左侧菜单/步骤 → 点击哪个按钮 → 打开哪个弹窗/抽屉/Tab → 每个输入框填什么」的结构化步骤作答；"
                    + "严禁编造不存在的菜单或按钮名。若当前对话已有具体项目/表名/列名上下文，请直接代入真实表名与列名给出可照填的值，"
                    + "并补充关键避坑提示与可选的 MCP 自动化辅助能力。";

    private static final List<String> TOPIC_KEYS = Collections.unmodifiableList(Arrays.asList(
            "all",
            "navigation",
            "datasources",
            "dicts",
            "prepare_and_ddl",
            "mapping_editor",
            "smart_picker",
            "post_sql",
            "table_seq",
            "dag_and_batch",
            "monitor",
            "dirty_and_verify",
            "excel_and_review",
            "tuning_and_ops",
            "troubleshooting"
    ));

    private final Map<String, String> topicLabels;
    private final List<PlaybookGuide> guides;
    private final List<String> highFreqIds;

    public McpUiPlaybookProvider() {
        Map<String, String> labels = new LinkedHashMap<String, String>();
        labels.put("navigation", "全局导航、四步流程与连接池监控");
        labels.put("datasources", "数据库连接管理、SSH 隧道与元数据缓存");
        labels.put("dicts", "代码字典映射与导入导出");
        labels.put("prepare_and_ddl", "批次创建/克隆与 Step 01 准备、体检、DDL 迁移");
        labels.put("mapping_editor", "映射编辑器：源模式、一拆多行、试跑、魔术填充与快照");
        labels.put("smart_picker", "SmartSourcePicker 7 大零代码取值模式详解");
        labels.put("post_sql", "目标表迁前清洗 Pre-SQL 与迁后清洗 Post-SQL");
        labels.put("table_seq", "业务序列表（tableSeq）配置与自动回写");
        labels.put("dag_and_batch", "Step 02 批量建任务、改配置、体检、覆盖度与 DAG 编排");
        labels.put("monitor", "Step 03 实时进度监控、分片矩阵与失败重跑");
        labels.put("dirty_and_verify", "Step 04 脏数据修复重放、深度/分桶核验与单行 X 光");
        labels.put("excel_and_review", "Excel 双向编排、外网 AI 脱敏 Prompt 与字段审阅标旗");
        labels.put("tuning_and_ops", "引擎性能调优预设、存储库热切换与自动备份恢复");
        labels.put("troubleshooting", "常见报错与性能故障排错速查");
        this.topicLabels = Collections.unmodifiableMap(labels);
        this.guides = Collections.unmodifiableList(buildAllGuides());
        this.highFreqIds = Collections.unmodifiableList(Arrays.asList(
                "nav_overview_and_pipeline",
                "step02_batch_generate",
                "picker_direct_and_parent_pk",
                "picker_split_shared_pk",
                "picker_target_derive",
                "editor_pre_post_sql",
                "step04_dirty_fix_and_replay",
                "trouble_data_and_expr"
        ));
    }

    public List<String> listTopicKeys() {
        return TOPIC_KEYS;
    }

    public Map<String, Object> queryPlaybook(String topic, String keyword, int limit) {
        int effLimit = limit <= 0 ? DEFAULT_LIMIT : Math.min(limit, MAX_LIMIT);
        String rawTopic = topic == null ? "" : topic.trim().toLowerCase(Locale.ROOT);
        String normTopic = rawTopic.isEmpty() ? "all" : rawTopic;
        String normKeyword = keyword == null ? "" : keyword.trim();

        boolean topicRecognized = "all".equals(normTopic) || topicLabels.containsKey(normTopic);
        String effectiveTopic = topicRecognized ? normTopic : "all";
        String effectiveKeyword = normKeyword;
        String topicFallbackNote = null;
        if (!topicRecognized) {
            if (effectiveKeyword.isEmpty()) {
                effectiveKeyword = rawTopic;
                topicFallbackNote = "未识别的 topic \"" + rawTopic + "\"，已自动按关键词在全部主题中检索。";
            } else {
                topicFallbackNote = "未识别的 topic \"" + rawTopic + "\"，已自动扩大到全部主题按关键词检索。";
            }
        }

        Map<String, Object> out = new LinkedHashMap<String, Object>();
        out.put("topic", effectiveTopic);
        out.put("keyword", effectiveKeyword);
        out.put("availableTopics", buildAvailableTopicsSummary());
        out.put("answerGuideline", ANSWER_GUIDELINE);
        if (topicFallbackNote != null) {
            out.put("note", topicFallbackNote);
        }

        // topic="all" 且无 keyword：返回全主题目录索引 + 高频场景速查（控制 128k 体积）
        if ("all".equals(effectiveTopic) && effectiveKeyword.isEmpty()) {
            out.put("topicDirectory", buildTopicDirectory());
            List<Map<String, Object>> quickGuides = new ArrayList<Map<String, Object>>();
            for (String hfId : highFreqIds) {
                if (quickGuides.size() >= effLimit) {
                    break;
                }
                PlaybookGuide g = findGuideById(hfId);
                if (g != null) {
                    quickGuides.add(g.toMap());
                }
            }
            out.put("totalMatched", Integer.valueOf(guides.size()));
            out.put("returned", Integer.valueOf(quickGuides.size()));
            out.put("guides", quickGuides);
            return out;
        }

        List<PlaybookGuide> candidates = new ArrayList<PlaybookGuide>();
        for (PlaybookGuide g : guides) {
            if ("all".equals(effectiveTopic) || g.topic.equals(effectiveTopic)) {
                candidates.add(g);
            }
        }

        List<ScoredGuide> scored = new ArrayList<ScoredGuide>();
        if (effectiveKeyword.isEmpty()) {
            for (int i = 0; i < candidates.size(); i++) {
                scored.add(new ScoredGuide(candidates.get(i), 1000 - i));
            }
        } else {
            List<String> tokens = extractSearchTokens(effectiveKeyword);
            List<String> cjkGrams = extractCjkBigrams(effectiveKeyword);
            String fullLower = effectiveKeyword.toLowerCase(Locale.ROOT);
            String fullNoSpace = stripSpaces(fullLower);
            for (PlaybookGuide g : candidates) {
                int score = scoreGuide(g, fullLower, fullNoSpace, tokens, cjkGrams);
                if (score > 0) {
                    scored.add(new ScoredGuide(g, score));
                }
            }
            Collections.sort(scored, new Comparator<ScoredGuide>() {
                @Override
                public int compare(ScoredGuide a, ScoredGuide b) {
                    return Integer.compare(b.score, a.score);
                }
            });
        }

        int totalMatched = scored.size();
        int take = Math.min(effLimit, totalMatched);
        List<Map<String, Object>> resultGuides = new ArrayList<Map<String, Object>>(take);
        for (int i = 0; i < take; i++) {
            resultGuides.add(scored.get(i).guide.toMap());
        }

        out.put("totalMatched", Integer.valueOf(totalMatched));
        out.put("returned", Integer.valueOf(resultGuides.size()));
        if (totalMatched == 0 && !effectiveKeyword.isEmpty()) {
            out.put("fallbackHint", "未直接匹配到关键词「" + effectiveKeyword
                    + "」。建议提炼 2~4 个核心业务词（用空格分隔，如「联动新表 分支」「迁前清洗 TRUNCATE」「单行X光」），或从 availableTopics 中直接指定 topic 查询完整专题。");
        }
        out.put("guides", resultGuides);
        return out;
    }

    public Map<String, Object> getFullPlaybookResource(String topic) {
        String normTopic = (topic == null || topic.trim().isEmpty())
                ? "all"
                : topic.trim().toLowerCase(Locale.ROOT);

        Map<String, Object> out = new LinkedHashMap<String, Object>();
        out.put("topic", normTopic);
        out.put("availableTopics", buildAvailableTopicsSummary());
        out.put("answerGuideline", ANSWER_GUIDELINE);

        if ("all".equals(normTopic)) {
            out.put("totalGuides", Integer.valueOf(guides.size()));
            out.put("tip", "当前返回全站操作手册目录索引（128k 友好）。如需某专题完整步骤，请读取 mig://guide/ui-playbook/{topic} 或调用 mig_query_ui_guide(topic=..., keyword=...)。");
            List<Map<String, Object>> index = new ArrayList<Map<String, Object>>(guides.size());
            for (PlaybookGuide g : guides) {
                Map<String, Object> row = new LinkedHashMap<String, Object>();
                row.put("id", g.id);
                row.put("topic", g.topic);
                row.put("title", g.title);
                row.put("entryPath", g.entryPath);
                row.put("whenToUse", g.whenToUse);
                index.add(row);
            }
            out.put("guideIndex", index);
            return out;
        }

        if (!topicLabels.containsKey(normTopic)) {
            return queryPlaybook(normTopic, "", MAX_LIMIT);
        }

        List<Map<String, Object>> list = new ArrayList<Map<String, Object>>();
        for (PlaybookGuide g : guides) {
            if (g.topic.equals(normTopic)) {
                list.add(g.toMap());
            }
        }
        out.put("topicLabel", topicLabels.get(normTopic));
        out.put("totalMatched", Integer.valueOf(list.size()));
        out.put("returned", Integer.valueOf(list.size()));
        out.put("guides", list);
        return out;
    }

    private PlaybookGuide findGuideById(String id) {
        for (PlaybookGuide g : guides) {
            if (g.id.equals(id)) {
                return g;
            }
        }
        return null;
    }

    private List<Map<String, Object>> buildAvailableTopicsSummary() {
        List<Map<String, Object>> list = new ArrayList<Map<String, Object>>();
        for (Map.Entry<String, String> e : topicLabels.entrySet()) {
            int cnt = 0;
            for (PlaybookGuide g : guides) {
                if (g.topic.equals(e.getKey())) {
                    cnt++;
                }
            }
            Map<String, Object> item = new LinkedHashMap<String, Object>();
            item.put("topic", e.getKey());
            item.put("label", e.getValue());
            item.put("guideCount", Integer.valueOf(cnt));
            list.add(item);
        }
        return list;
    }

    private List<Map<String, Object>> buildTopicDirectory() {
        List<Map<String, Object>> dir = new ArrayList<Map<String, Object>>();
        for (Map.Entry<String, String> e : topicLabels.entrySet()) {
            List<String> titles = new ArrayList<String>();
            for (PlaybookGuide g : guides) {
                if (g.topic.equals(e.getKey())) {
                    titles.add(g.title);
                }
            }
            Map<String, Object> row = new LinkedHashMap<String, Object>();
            row.put("topic", e.getKey());
            row.put("label", e.getValue());
            row.put("guideCount", Integer.valueOf(titles.size()));
            row.put("scenarios", titles);
            dir.add(row);
        }
        return dir;
    }

    private static List<String> extractSearchTokens(String raw) {
        String[] parts = TOKEN_SPLIT.split(raw.toLowerCase(Locale.ROOT));
        Set<String> set = new LinkedHashSet<String>();
        for (String p : parts) {
            String t = p.trim();
            if (t.isEmpty()) {
                continue;
            }
            if (isMeaningfulToken(t)) {
                set.add(t);
            }
            // 中英/数字边界切分（如 "uuid不裂页怎么选" -> "uuid", "不裂页怎么选"；"单行x光" -> "单行", "x光"）
            addScriptBoundarySubtokens(t, set);
        }
        return new ArrayList<String>(set);
    }

    private static void addScriptBoundarySubtokens(String token, Set<String> out) {
        if (token == null || token.length() < 2) {
            return;
        }
        // 特例保留 "x光" 等常见中英混排短词
        if (token.contains("x光")) {
            out.add("x光");
        }
        StringBuilder buf = new StringBuilder();
        int prevKind = -1; // 1=CJK, 2=ASCII_ALNUM_SPECIAL
        for (int i = 0; i < token.length(); i++) {
            char c = token.charAt(i);
            int kind = isCjk(c) ? 1 : 2;
            if (prevKind != -1 && kind != prevKind) {
                String seg = buf.toString();
                if (isMeaningfulToken(seg)) {
                    out.add(seg);
                }
                buf.setLength(0);
            }
            buf.append(c);
            prevKind = kind;
        }
        String tail = buf.toString();
        if (isMeaningfulToken(tail)) {
            out.add(tail);
        }
    }

    private static boolean isMeaningfulToken(String t) {
        if (t == null || t.isEmpty()) {
            return false;
        }
        // 过滤单字符孤立字母/数字噪音（如自然问句里的 "A", "B", "X", "1"），避免命中全部 33 篇指南冲淡中文语义
        if (t.length() == 1 && !isCjk(t.charAt(0))) {
            return false;
        }
        if (t.length() == 1 && isCjk(t.charAt(0))) {
            return false;
        }
        return true;
    }

    private static List<String> extractCjkBigrams(String raw) {
        Set<String> grams = new LinkedHashSet<String>();
        StringBuilder run = new StringBuilder();
        for (int i = 0; i < raw.length(); i++) {
            char c = raw.charAt(i);
            if (isCjk(c)) {
                run.append(c);
            } else {
                addGramsFromRun(run.toString(), grams);
                run.setLength(0);
            }
        }
        addGramsFromRun(run.toString(), grams);
        return new ArrayList<String>(grams);
    }

    private static void addGramsFromRun(String run, Set<String> grams) {
        if (run.length() < 2) {
            return;
        }
        for (int i = 0; i + 2 <= run.length(); i++) {
            String g2 = run.substring(i, i + 2);
            if (!CJK_STOP_GRAMS.contains(g2)) {
                grams.add(g2);
            }
        }
    }

    private static boolean isCjk(char c) {
        return c >= '\u4e00' && c <= '\u9fff';
    }

    private static String stripSpaces(String s) {
        if (s == null || s.isEmpty()) {
            return "";
        }
        StringBuilder sb = new StringBuilder(s.length());
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (!Character.isWhitespace(c)) {
                sb.append(c);
            }
        }
        return sb.toString();
    }

    private int scoreGuide(PlaybookGuide g, String fullLower, String fullNoSpace, List<String> tokens, List<String> cjkGrams) {
        int tokenScore = 0;
        if (!fullLower.isEmpty() && fullLower.length() >= 2) {
            if (g.titleLower.contains(fullLower) || (!fullNoSpace.isEmpty() && g.titleNoSpace.contains(fullNoSpace))) {
                tokenScore += 65;
            }
            if (g.aliasesLower.contains(fullLower) || (!fullNoSpace.isEmpty() && g.aliasesNoSpace.contains(fullNoSpace))) {
                tokenScore += 55;
            }
            if (g.idLower.contains(fullLower) || g.topic.equals(fullLower)) {
                tokenScore += 45;
            }
            if (g.whenLower.contains(fullLower)) {
                tokenScore += 25;
            }
            if (g.stepsLower.contains(fullLower) || (!fullNoSpace.isEmpty() && g.stepsNoSpace.contains(fullNoSpace))) {
                tokenScore += 20;
            }
        }

        int matchedTokens = 0;
        for (String tk : tokens) {
            String tkNoSpace = stripSpaces(tk);
            int tkScore = 0;
            if (g.titleLower.contains(tk) || (!tkNoSpace.isEmpty() && g.titleNoSpace.contains(tkNoSpace))) tkScore += 34;
            if (g.aliasesLower.contains(tk) || (!tkNoSpace.isEmpty() && g.aliasesNoSpace.contains(tkNoSpace))) tkScore += 30;
            if (g.idLower.contains(tk) || g.topic.contains(tk)) tkScore += 22;
            if (g.whenLower.contains(tk)) tkScore += 14;
            if (g.entryLower.contains(tk)) tkScore += 12;
            if (g.stepsLower.contains(tk) || (!tkNoSpace.isEmpty() && g.stepsNoSpace.contains(tkNoSpace))) tkScore += 10;
            if (g.pitfallsLower.contains(tk)) tkScore += 8;
            if (g.toolsLower.contains(tk)) tkScore += 6;
            if (tkScore > 0) {
                matchedTokens++;
                tokenScore += tkScore;
            }
        }
        if (tokens.size() > 1 && matchedTokens == tokens.size()) {
            tokenScore += 25;
        }

        // 中文 2 字语义词组始终参与加分（不再被英文 token 短路），兼顾自然语言长问句与口语短词
        int gramScore = 0;
        int gramHits = 0;
        int highSignalGramHits = 0;
        if (!cjkGrams.isEmpty()) {
            for (String gram : cjkGrams) {
                int gs = 0;
                boolean highSignal = false;
                if (g.titleLower.contains(gram)) {
                    gs += 14;
                    highSignal = true;
                }
                if (g.aliasesLower.contains(gram)) {
                    gs += 14;
                    highSignal = true;
                }
                if (g.whenLower.contains(gram)) gs += 6;
                if (g.stepsLower.contains(gram)) gs += 4;
                if (g.pitfallsLower.contains(gram)) gs += 2;
                if (gs > 0) {
                    gramHits++;
                    if (highSignal) {
                        highSignalGramHits++;
                    }
                    gramScore += gs;
                }
            }
            // 纯靠正文中零星 1 个 2 字词偶然命中的噪音才过滤；命中标题/别名高信号词（如「报错」「裂页」「清空」「卡死」）直接放行
            if (tokenScore == 0 && gramHits < 2 && cjkGrams.size() >= 3 && highSignalGramHits == 0) {
                gramScore = 0;
            }
        }
        return tokenScore + gramScore;
    }

    private static StepSpec step(String action, String uiControl, String inputExample) {
        return new StepSpec(action, uiControl, inputExample);
    }

    private List<PlaybookGuide> buildAllGuides() {
        List<PlaybookGuide> list = new ArrayList<PlaybookGuide>();

        // ==================== 1. navigation ====================
        list.add(new PlaybookGuide(
                "nav_overview_and_pipeline",
                "navigation",
                "全局菜单导航、四步迁移流水线、品牌标识与界面字号切换",
                "首次上手平台、寻找功能入口，或需要自定义左上角项目名/调整全局字号大小时使用。",
                "左侧导航栏（8 个功能菜单） / 左上角品牌区 / 顶部工具栏",
                Arrays.asList("导航", "菜单", "四步流程", "上手", "字号", "品牌", "体验示例", "Demo", "总览"),
                Arrays.asList(
                        step("了解左侧 8 个主菜单分工",
                                "左侧菜单：迁移总览监控 / 迁移批次管理 / 数据库连接管理 / 代码字典映射 / 操作审计日志 / AI / MCP 接入 / 引擎性能调优 / 系统存储库配置",
                                "常规迁移顺序：先配「数据库连接管理」→ 如有码值配「代码字典映射」→ 在「迁移批次管理」新建并进入批次工作台"),
                        step("进入批次工作台后按一体化 4 步流水线推进",
                                "工作台顶部 4 步卡片：01 准备老库 & 迁前检查 → 02 配置表映射 & 执行顺序 → 03 迁移进度监控 → 04 异常修复 & 数量核对",
                                "可随时点击任意步骤切换；顶部右侧还常驻「单条数据 X 光」「业务序列表」「增量水位线」3 个快捷入口"),
                        step("自定义左上角项目名称与徽标颜色",
                                "左上角品牌区右侧铅笔图标（配置左上角项目名称）",
                                "填写项目名称（如「核心账务迁 GaussDB」）、副标题、2~3 字徽标简称与主题色，点击保存立即刷新浏览器标题和图标"),
                        step("切换全局界面字号",
                                "顶部右侧「界面字号切换」控件（或在映射编辑器右上角「更多工具」下拉内）",
                                "在标准 / 舒适大号（默认） / 超大 3 档之间切换，全站表格、输入框与侧边栏同步缩放")
                ),
                Arrays.asList(
                        "进入单个任务的「映射编辑器」会自动切为全屏无侧边栏视图，点击左上角「返回」按钮回到批次工作台 Step 02。",
                        "「迁移批次管理」右上角支持一键初始化体验示例，可快速体验 1:1 / 合表 / 拆表全流程。"
                ),
                Arrays.asList("mig_query_platform", "mig_query_projects_and_dicts")
        ));

        list.add(new PlaybookGuide(
                "nav_connection_pool_monitor",
                "navigation",
                "左下角实时数据库连接池监控抽屉与手动释放空闲池",
                "排查连接池是否打满、存在线程排队等待、或切换环境后想手动释放旧数据源 HikariCP 连接池时使用。",
                "左侧导航栏左下角「服务运行中」引擎状态卡片（点击弹出连接池实时监控抽屉）",
                Arrays.asList("连接池", "HikariCP", "活跃连接", "排队", "释放连接池", "内存", "左下角"),
                Arrays.asList(
                        step("打开连接池实时监控抽屉",
                                "点击左侧边栏左下角引擎状态卡（展示 JVM 内存、管控库类型及「X活/Y闲/Z上限」堆叠条与「详情 ↗」）",
                                "收起侧边栏时点击左下角脉冲状态圆点同样可打开"),
                        step("按角色核查各数据源连接占用",
                                "抽屉内按「管控库 / 来源库 / 目标库 / 通用库」分类展示每个连接池的活跃数、空闲数、总连接、上限与排队线程数",
                                "排队线程 > 0 或活跃占比 ≥ 80% 会高亮红/琥珀预警"),
                        step("手动刷新或释放指定动态数据源连接池",
                                "点击右上角「刷新」，或对指定数据源行点击「释放」按钮",
                                "释放仅关闭该业务数据源的 HikariCP 连接池，不会删除数据源配置，下次查询时按需懒重建")
                ),
                Arrays.asList(
                        "管控库连接池不可手动释放，如需更换管控库请前往「系统存储库配置」。",
                        "若频繁出现连接排队，请检查「引擎性能调优」中「连接池最大连接数」是否大于等于「全局最大并行分片 × 2 + 2」。"
                ),
                Arrays.asList("mig_query_platform")
        ));

        // ==================== 2. datasources ====================
        list.add(new PlaybookGuide(
                "ds_create_and_ssh",
                "datasources",
                "新建/编辑数据库连接（用途隔离、JDBC URL 双向同步、SSH 隧道与外置驱动热加载）",
                "接入老库（Oracle/MySQL/PostgreSQL/SQLServer 等）或新库（DM8/openGauss/GaussDB/PostgreSQL 等），或跨跳板机走 SSH 隧道连接时使用。",
                "左侧菜单「数据库连接管理」→ 右上角「新增数据库连接」（或行内「编辑」）",
                Arrays.asList("数据源", "数据库连接", "新建连接", "来源库", "目标库", "通用库", "SSH", "跳板机", "JDBC", "驱动", "热加载"),
                Arrays.asList(
                        step("选择用途角色以实现安全隔离",
                                "弹窗顶部「用途」下拉：来源库 (SOURCE) / 目标库 (TARGET) / 通用库 (BOTH)",
                                "生产老库强烈建议选「来源库」，新建批次选目标库时会被自动屏蔽，从根源防止误把老库当目标库写入"),
                        step("填写连接参数并利用 JDBC URL 双向同步",
                                "「数据库类型」「主机」「端口」「数据库名/服务名」「默认 Schema」「JDBC URL」「用户名」「密码」",
                                "改主机/端口/库名/Schema 会自动更新 JDBC URL；反过来直接粘贴完整 JDBC URL 也会自动反填上方各字段（密码 AES-GCM 加密存库）"),
                        step("如需经跳板机访问，开启 SSH 隧道",
                                "打开「SSH 隧道」开关，填写「SSH 主机」「SSH 端口 (22)」「SSH 账号」「认证方式 (私钥/密码)」「目标内网主机与端口」",
                                "openGauss/GaussDB 目标库建议在 JDBC URL 追加 ?batchMode=on 提升批量写入吞吐"),
                        step("外置 JDBC 驱动热加载与连通性测试",
                                "将额外数据库驱动放入安装目录 ./drivers/ 后点击列表页刷新驱动；弹窗底部先点「测试连接」再点「确定」保存",
                                "已内置 Oracle 10g/11g/19c、openGauss/GaussDB、达梦 DM8 驱动，无需额外拷贝 JAR")
                ),
                Arrays.asList(
                        "编辑已有数据源时密码框显示 ****** 表示保留原加密密码，未修改密码时无需重填。",
                        "修改数据源连接信息保存后会自动热刷新对应连接池。"
                ),
                Arrays.asList("mig_query_platform", "mig_inspect_metadata")
        ));

        list.add(new PlaybookGuide(
                "ds_metadata_and_cache",
                "datasources",
                "批量测试连通性、在线探查库表结构与刷新元数据缓存",
                "DBA 刚在源库或目标库新增了表、加了字段或改了列长度，平台下拉框还没刷出最新结构时使用。",
                "左侧菜单「数据库连接管理」→ 顶部「清空全部库缓存」/「批量测试全部连接」，或行内「看表结构」/「清缓存」",
                Arrays.asList("刷新缓存", "元数据缓存", "新加字段看不到", "表结构", "看表", "批量测试", "探查"),
                Arrays.asList(
                        step("一键校验全部数据库连通状态",
                                "点击列表页右上角「批量测试全部连接」",
                                "平台并发探测所有数据源连通性并实时更新成功/失败徽标与耗时"),
                        step("清空数据源元数据缓存以拉取 DBA 最新改表",
                                "对单个数据源点击行内刷新缓存图标，或点击右上角「清空全部库缓存」",
                                "会同时清理该库的表/列缓存与关联批次的分析缓存，后续查询实时直连数据库读取最新结构"),
                        step("在线浏览 Schema、表与列明细",
                                "点击行内「查看表结构」打开抽屉 → 切换 Schema 下拉 → 搜索表名并点击行查看列类型、精度、PK 与注释",
                                "抽屉右上角也有「刷新」按钮可强刷当前 Schema 的最新表结构")
                ),
                Arrays.asList(
                        "在映射编辑器右上角「更多工具 → 刷新来源与目标表结构」及 DDL 弹窗内也可单点穿透缓存刷新，无需切回数据源页。"
                ),
                Arrays.asList("mig_inspect_metadata", "mig_query_platform")
        ));

        // ==================== 3. dicts ====================
        list.add(new PlaybookGuide(
                "dict_manage_and_io",
                "dicts",
                "创建/编辑代码字典、批量粘贴码值与 JSON 导入导出",
                "老系统与新系统状态码/类型码不一致（如 1→ACTIVE、0→INACTIVE），需要在字段映射中做「字典翻译」或 dict() 函数调用时使用。",
                "左侧菜单「代码字典映射」→ 右上角「新增代码字典」/「导出 JSON」/「导入 JSON」",
                Arrays.asList("字典", "码表", "枚举", "批量粘贴", "导入导出", "dict", "字典翻译"),
                Arrays.asList(
                        step("创建字典基本信息",
                                "点击「新增代码字典」→ 填写「字典名称」「备注说明」",
                                "字典名称如：客户状态映射(老->新)；系统会自动生成规范 dictCode 供公式 dict('CODE', col) 使用"),
                        step("逐行录入或批量粘贴码值对照项",
                                "在「码值对照项」区逐行填「源库码值」「目标码值」「备注」，或点击「批量粘贴」一次性导入多行",
                                "批量粘贴支持 Tab（直接从 Excel 两列复制）、等号（1=ACTIVE）或逗号（1,ACTIVE,正常）格式，自动校验重复源码值"),
                        step("跨环境 JSON 导出与导入",
                                "点击顶部「导出 JSON」下载字典包；到目标环境点「导入 JSON」选择文件，按需切换是否覆盖同名/同编码字典",
                                "列表页支持按「全部 / 全局共享 / 项目私有」与关键字检索"),
                        step("安全删除前自动检查引用",
                                "点击行内删除图标时，系统会先弹出引用检查弹窗，列出正在引用该字典的所有映射任务",
                                "若存在引用，请先调整对应任务映射再删除，避免迁移时翻译失效")
                ),
                Arrays.asList(
                        "在映射编辑器中做列画像或 Flash Fill 时，也可直接一键把源列枚举值生成新字典，无需离开编辑器。"
                ),
                Arrays.asList("mig_query_projects_and_dicts", "mig_upsert_dict")
        ));

        // ==================== 4. prepare_and_ddl ====================
        list.add(new PlaybookGuide(
                "project_create_and_clone",
                "prepare_and_ddl",
                "创建/克隆迁移批次（用途过滤）与回收站误删恢复",
                "新建一套老库到新库的迁移批次，或把测试环境配好的整套迁移方案一键克隆到生产/演练环境时使用。",
                "左侧菜单「迁移批次管理」→ 右上角「新建迁移批次」或行内「克隆」/「回收站」",
                Arrays.asList("迁移批次", "新建项目", "克隆项目", "切换环境", "回收站", "恢复项目", "模板导出"),
                Arrays.asList(
                        step("新建迁移批次并绑定来源/目标库",
                                "点击「新建迁移批次」→ 填写「批次名称」「批次编码」→ 分别选择「来源库 + 来源 Schema」「目标库 + 目标 Schema」",
                                "来源库下拉仅列出「来源库 / 通用库」，目标库下拉仅列出「目标库 / 通用库」；选完数据源会自动加载并回填默认 Schema"),
                        step("跨环境一键克隆已有批次",
                                "对已配好映射的批次点击「克隆」→ 填写新批次名/编码，重新指定新的来源库/目标库与 Schema，选择是否「包含已停用任务」",
                                "克隆会自动复制全部映射任务、DAG 依赖、业务序列表配置并把 DSL 中的 Schema 同步切换为新环境"),
                        step("导入/导出整套模板与误删恢复",
                                "行内支持「导出模板 JSON」与「导入任务」；误删的批次会进入右上角「回收站」，可一键恢复或彻底清空",
                                "批次名在列表页和工作台顶部均支持双击或点铅笔图标原地重命名")
                ),
                Arrays.asList(
                        "若编辑旧批次时提示数据源「用途不匹配」或「已删除」，说明数据源角色被改过，重新选择对应角色的数据源即可。"
                ),
                Arrays.asList("mig_query_projects_and_dicts", "mig_upsert_project")
        ));

        list.add(new PlaybookGuide(
                "step01_precheck_and_chaos",
                "prepare_and_ddl",
                "Step 01 迁前风险检查：表结构差异预检 + 全库极值雷区体检（Chaos Scan）",
                "开跑迁移前提前发现目标库缺表、中文 UTF-8 字节超长、NUL 空字符、非空列含 NULL、数值精度溢出等隐患时使用。",
                "进入批次工作台 → 步骤 01「准备老库 & 迁前检查」→ 卡片「2. 迁移前风险检查（表结构差异 + 数据极值雷区）」",
                Arrays.asList("迁前检查", "预检", "Chaos Scan", "极值雷区", "字节超长", "扩容DDL", "一键加固", "NUL", "非空违规"),
                Arrays.asList(
                        step("一键发起双维迁前检查",
                                "点击卡片右上角「一键执行迁前检查」按钮，系统同时执行「表结构差异预检」与「全库长尾雷区极值预体检 (Chaos Scan)」",
                                "顶部 KPI 卡片展示：来源库表数、目标已建表、表结构风险数、数据极值雷区数"),
                        step("在「表结构差异」视图排查结构与建表缺口",
                                "按「全部 / ERROR / WARN / INFO」和表名/列名关键词过滤 LOB、无主键、目标缺表与 BYTE 长度差异",
                                "若目标库缺表，直接点卡片右上角「结构迁移 DDL」弹窗建表"),
                        step("打开「全库长尾雷区极值预体检 (Chaos Scan)」深扫与处置",
                                "切到「数据极值雷区」Tab 或打开完整抽屉 → 选择「极速采样」(1,000~50,000 行/表) 或「全表深扫」（抽屉内「全表极值深扫 (库内聚合)」，O(1) 内存扫全量极值）",
                                "可查出 6 类雷区：字节语义超长、字符数超长、NUL 空字符、非空列含 NULL、数值精度溢出、首尾空格风险"),
                        step("一键加固映射规则或导出目标库扩容 DDL",
                                "勾选风险项点击「追加 STRIP_NUL / 追加 TRIM / 设为自动截断 / 追加空值兜底」自动加固（自动留快照）；超长/数值溢出点「扩容 DDL」复制或下载 .sql 交 DBA",
                                "也可通过 MCP 工具 mig_design_and_dryrun(action=\"chaosScan\") 只读运行并生成扩列 DDL")
                ),
                Arrays.asList(
                        "「全表聚合扫描」把 MAX(LENGTHB)/NULL/NUL 统计下推到源库 SQL 执行，不会把全表拉进内存，适合抓抽样漏网的长尾超长数据。",
                        "扩列 DDL 优先建议交 DBA 评估执行，不要盲目用 TRUNCATE 截断导致业务文字丢失。"
                ),
                Arrays.asList("mig_query_projects_and_dicts", "mig_design_and_dryrun")
        ));

        list.add(new PlaybookGuide(
                "step01_ddl_migration",
                "prepare_and_ddl",
                "Step 01 异构结构迁移 DDL（一键建表、索引、注释与源库序列衔接）",
                "目标新库尚未建表或缺失部分业务表、索引、序列，需要按老库结构自动翻译成目标方言（DM8 / openGauss / PostgreSQL / MySQL / Oracle）DDL 时使用。",
                "步骤 01「准备老库 & 迁前检查」→「结构迁移 DDL」（或在步骤 02「准备工具 → 结构迁移 DDL（建表与索引）」）",
                Arrays.asList("DDL", "建表", "结构迁移", "序列迁移", "索引", "注释", "字符放大", "大小写", "缺失表"),
                Arrays.asList(
                        step("勾选需要建表的源表与源库序列",
                                "弹窗 Tab「1. DDL 生成与执行」→ 点快捷按钮「勾选目标缺失表」或手动多选源表；下方可勾选「源库序列（自动衔接 LAST_NUMBER）」",
                                "刚改过库表可先点刷新按钮强制穿透 15 分钟元数据缓存"),
                        step("配置目标方言翻译参数",
                                "「VARCHAR 放大倍数（默认 1.5）」「目标表前缀（可选）」「标识符大小写策略（全大写达梦推荐 / 全小写 openGauss 推荐 / 保持原样）」「包含注释」「创建二级索引」「先删后建 Drop」",
                                "Oracle GBK/ZHS16GBK 迁 openGauss UTF-8 时，建议 VARCHAR 放大倍数保持 1.5~2.0 避免中文超长"),
                        step("预览、微调并导出或一键执行 DDL",
                                "点击「重新生成预览」查看每张表的 CREATE TABLE / COMMENT / CREATE INDEX / CREATE SEQUENCE 语句，支持直接手改单表 SQL",
                                "内网需 DBA 审核时点复制或下载完整 .sql；测试环境有建表权限可直接点「一键执行」，在「查看执行明细」和「执行历史」查看结果")
                ),
                Arrays.asList(
                        "取消勾选「创建二级索引」仅控制点击「一键执行」时是否在线建索引，复制/下载完整 SQL 脚本仍始终包含全部二级索引。",
                        "千万级大表推荐先建表不建二级索引，数据灌完后再在目标库统一补建索引以获得最高写入速度。"
                ),
                Arrays.asList("mig_design_and_dryrun")
        ));

        list.add(new PlaybookGuide(
                "step01_preimport_impdp",
                "prepare_and_ddl",
                "Step 01 前置老库导入（直连跳过 vs Oracle impdp 本机/SSH 导入与临时表清理）",
                "老库是直接连通的库（选跳过），或者客户只给了 Oracle .dmp 备份文件需要先用 impdp 灌入临时老库再迁移时使用。",
                "进入批次工作台 → 步骤 01「准备老库 & 迁前检查」→ 卡片「1. 准备老库数据（直连或导入 Oracle 备份文件）」",
                Arrays.asList("前置导入", "impdp", "dmp", "备份文件", "直连", "清理临时表", "表空间转换"),
                Arrays.asList(
                        step("选择老库接入方式",
                                "「老库接入方式」单选：直接使用已有库表 (BYPASS) / 本机 Oracle impdp / SSH 远程 Oracle impdp",
                                "非 Oracle 来源库自动锁定为「直接使用已有库表」，无需前置导入直接进入风险检查"),
                        step("填写 impdp 导入参数并启动",
                                "依次填写「老库所在模式」「备份文件原模式名」「Oracle 目录对象」「备份文件名」「同名表处理方式 (REPLACE/TRUNCATE/SKIP/APPEND)」「表空间转换 (如 OLD_TS:NEW_TS)」「导入并发数」",
                                "选择 SSH 模式时额外填写「SSH 主机 / 端口 / 账号 / 密码」；启动后下方实时滚动 SSE 导入日志，支持关键词过滤与强杀"),
                        step("迁移结束后清理前置临时表",
                                "在导入历史记录中点击「清理前置导入临时表 (DROP TABLE)」勾选需清理的临时表",
                                "仅清理导入到过渡 Schema 的临时表，操作前务必核对 Schema 名称")
                ),
                Arrays.asList(
                        "impdp 同名表选择「覆盖重建 (REPLACE)」会先 DROP 目标过渡 Schema 里的同名旧表，请确保导入到独立过渡 Schema 而非生产老库。"
                ),
                Arrays.asList("mig_query_projects_and_dicts")
        ));

        // ==================== 5. table_seq ====================
        list.add(new PlaybookGuide(
                "workspace_table_seq",
                "table_seq",
                "配置项目级业务序列表（tableSeq 发号、前缀补零与自动回写）",
                "新系统使用公共序列表（如 SYS_SEQ_TABLE）按业务编码发带前缀补零的单号/主键（如 ORD-000001），迁移时要接着取号并在迁完后自动把最新序号回写给新系统时使用。",
                "批次工作台右上角「业务序列表」按钮（已启用时会绿底显示当前序列表名）",
                Arrays.asList("业务序列表", "tableSeq", "序列表", "前缀", "补零", "编码位数", "自动回写", "发号", "LAST_USED", "NEXT_VALUE"),
                Arrays.asList(
                        step("开启开关并选择目标库中的序列表",
                                "点击「业务序列表」打开「业务序列表配置」弹窗 → 开启启用开关 → 「目标 Schema」（留空默认项目目标 Schema）→「序列表」下拉选择（如 SYS_SEQ_TABLE）",
                                "选表后系统会自动按常见命名猜测 4 个列，请逐一核对"),
                        step("映射序列表核心字段（不可重复选同一列）",
                                "必填：「序列编码列 (如 SEQ_CODE)」「当前值列 (如 CUR_VAL)」；可选：「前缀列 (如 SEQ_PREFIX)」「编码位数列 (如 SEQ_LEN)」",
                                "若配置了前缀列和编码位数列，映射中只需写单参 tableSeq('ORD') 即可自动拼前缀并左补零；不选则输出纯数字"),
                        step("确认当前值语义与自动回写开关",
                                "「数值语义」单选：「已用最大值」(LAST_USED，下次取 current+1) vs 「下一个待发值」(NEXT_VALUE，下次直接取 current)；勾选「迁移成功后自动回写序列表」",
                                "Dry-Run 抽样试跑仅内存模拟预览，绝对不会修改目标库真实序列表"),
                        step("实时预览校验并保存配置",
                                "点击「测试并预览序列表」按钮核对每个编码的「当前值 → 下次发号预览（含前缀补零效果）」，确认无误后点击「保存配置」",
                                "保存后在映射编辑器 SmartSourcePicker「自动生成ID → 业务序列表」可直接下拉挑选已识别的所有序列编码")
                ),
                Arrays.asList(
                        "序列编码列、当前值列、前缀列、编码位数列 4 个配置不能选同一列，否则前端会标红拦截。",
                        "1 拆多表且带条件写入（routeCondition）时，如在公共变量里用 tableSeq()，务必使用分流防跳号守卫 ifElse(条件, tableSeq('ORD'), nil) 或通过 SmartSourcePicker 的 1 拆多表共用向导自动生成。"
                ),
                Arrays.asList("mig_query_projects_and_dicts", "mig_upsert_project")
        ));

        // ==================== 6. dag_and_batch ====================
        list.add(new PlaybookGuide(
                "step02_batch_generate",
                "dag_and_batch",
                "Step 02 一键批量建 1:1 映射任务与未匹配停用骨架任务",
                "整库有几十上百张结构相近的常规表，不想一张张手工新建任务，希望按表名/字段相似度自动批量生成 1:1 任务（或给暂未建好目标表的源表先建停用骨架）时使用。",
                "批次工作台 → 步骤 02「配置表映射 & 执行顺序」→ 工具栏「批量建任务」",
                Arrays.asList("批量建任务", "批量生成", "1:1", "骨架任务", "停用骨架", "智能匹配", "未匹配"),
                Arrays.asList(
                        step("扫描源库与目标表智能匹配度",
                                "点击「批量建任务」打开弹窗，系统自动对比源表与目标表名称与列相似度，标出「同名精准 / 疑似推荐 / 未匹配 / 已有任务 / 无需迁移」",
                                "如刚建过新表可点弹窗顶部刷新图标强制穿透元数据缓存"),
                        step("批量勾选表并按需指定目标表或留空建骨架",
                                "使用快捷按钮「仅选高置信」「一并勾选疑似推荐」「一并勾选未匹配」「全选未建表」；每行也可手工改选目标表",
                                "将「目标表」留空并勾选，会自动创建为「待选目标表」停用骨架任务（enabled=0），方便先纳入管理再逐张补配"),
                        step("统一设置批量写入模式与迁前清理策略并生成",
                                "顶部下拉选「写入模式（自动最优 / 主键冲突覆盖 UPSERT / 主键冲突跳过 SKIP / 标准 JDBC 批量写）」与「写入前（保留追加 / 清空目标表 TRUNCATE）」",
                                "点击确认生成；生成完成后自动为每个任务创建 v1 快照并智能匹配同名/近义字段")
                ),
                Arrays.asList(
                        "弹窗内若多张源表选了同一张目标表，系统会给出重复提示，请核对是否真的预期多表写入同表（如合表请改用新建 N:1 任务）。",
                        "若在 Step 02 列表中看到任务带「待选目标表」或「待配字段 (0列)」橙色徽标，可用列表顶部的骨架筛选按钮快速集中收尾。"
                ),
                Arrays.asList("mig_design_and_dryrun", "mig_batch_generate_jobs")
        ));

        list.add(new PlaybookGuide(
                "step02_batch_config_and_lint",
                "dag_and_batch",
                "Step 02 全项目批量改配置与全量任务批量体检（Batch Lint）",
                "需要把几十个任务统一改为 UPSERT / 清空重跑 / 调整分片数与批量大小，或在开跑全库迁移前一次性把全部任务的语义/公式/缺必填列错误扫出来时使用。",
                "批次工作台 → 步骤 02「配置表映射 & 执行顺序」→ 勾选任务点「批量改配置」 / 「准备工具 → 全量任务批量体检 (Lint)」",
                Arrays.asList("批量改配置", "批量修改", "批量体检", "Batch Lint", "全项目体检", "批量启停", "TRUNCATE"),
                Arrays.asList(
                        step("批量修改多个任务的写入与运行配置",
                                "在列表或 DAG 卡片左侧勾选目标任务（支持全选或筛选后勾选）→ 点击「批量改配置」",
                                "仅勾选需要修改的配置项（如写入模式=UPSERT、迁前清理=NONE/TRUNCATE、batchSize=5000、parallelShards=4、stripNul=开），未勾选的项保持各任务原值不动"),
                        step("执行全量任务批量体检（Batch Lint）",
                                "点击工具栏「准备工具」下拉 → 选择「全量任务批量体检 (Lint)」",
                                "服务端并发校验全项目所有任务的表/列存在性、必填列缺失、Aviator 公式语法、$tgt 依赖环、Post-SQL 安全白名单及依赖顺序"),
                        step("按体检报告直达修复",
                                "体检抽屉汇总通过/报错/警告任务数，点击任意异常项可直接跳转该任务的映射编辑器定位到问题字段",
                                "全库正式开跑前强烈建议跑一次 Batch Lint，将阻塞错误清零")
                ),
                Arrays.asList(
                        "批量改配置若将迁前清理设为 TRUNCATE，会弹出二次高危确认框列出所有受影响目标表，防止误清生产数据。",
                        "批量改配置同样会为每个被改任务自动保存新版本快照，改错可随时在「历史版本与语义 Diff」回滚。"
                ),
                Arrays.asList("mig_design_and_dryrun", "mig_update_mapping_job")
        ));

        list.add(new PlaybookGuide(
                "step02_coverage_and_ignore",
                "dag_and_batch",
                "Step 02 迁库覆盖盘点审计与标记「无需迁移（忽略表）」",
                "核对老库所有表和字段是否已 100% 覆盖、找出遗漏表或未映射的业务列，以及把历史备份表/临时表标记为「无需迁移」时使用。",
                "批次工作台 → 步骤 02「配置表映射 & 执行顺序」→「准备工具 → 迁库覆盖盘点」",
                Arrays.asList("覆盖盘点", "覆盖度审计", "忽略表", "无需迁移", "遗漏表", "未映射字段", "恢复待迁"),
                Arrays.asList(
                        step("查看全库源表覆盖全景",
                                "打开「迁库覆盖盘点」抽屉，顶部 4 格 KPI 展示：老库源表总数 / 已覆盖迁移 / 未映射待处理 / 已标记无需迁移",
                                "支持按表名、中文注释、目标表名搜索，也可按源库预估行数过滤空表"),
                        step("把废弃表/备份表标记为「无需迁移」",
                                "在「未映射待处理」列表中选择废弃/临时老表，填写忽略原因（如「历史备份表 / 新系统已废弃该模块」）并确认忽略",
                                "已标记无需迁移的表会自动从批量建任务默认推荐、迁前结构预检和未覆盖告警中剔除"),
                        step("随时取消忽略并下钻字段级覆盖明细",
                                "切到「已标记无需迁移」列表点击「恢复待迁」或「批量恢复参与迁移」即可取消忽略；点击已覆盖表可展开查看每条老表列的映射去向",
                                "仅被「已停用」任务引用的源表会标出提醒，避免误以为已覆盖实际未执行")
                ),
                Arrays.asList(
                        "盘点数据默认带 3 分钟元数据缓存，刚在老库增删表后点击抽屉右上角强刷按钮获取最新清单。"
                ),
                Arrays.asList("mig_query_projects_and_dicts", "mig_upsert_project")
        ));

        list.add(new PlaybookGuide(
                "step02_implicit_fk_dag_lineage",
                "dag_and_batch",
                "Step 02 隐式外键嗅探、DAG 拖拽连线编排与全链路血缘 X-Ray",
                "老库没有建物理外键但表之间存在先后依赖（先迁主表再迁子表），或者需要可视化查看全项目「老表→任务→新表」及字段级血缘影响面时使用。",
                "批次工作台 → 步骤 02「配置表映射 & 执行顺序」→ 切换「任务执行流程图 (DAG 编排)」/ 工具栏「隐式外键」/「全链路血缘」",
                Arrays.asList("DAG", "连线", "执行顺序", "前置依赖", "隐式外键", "自动推演依赖", "孤儿数据", "血缘", "Lineage", "波次"),
                Arrays.asList(
                        step("一键嗅探隐式主外键或「自动推演依赖」补齐 DAG 顺序",
                                "点击工具栏「隐式外键」打开嗅探抽屉 → 选择置信度阈值（如 置信度 ≥ 70%）点击「重新实扫」；或在 DAG 工具栏直接点击「自动推演依赖」按字段血缘（ID_MAP / TARGET_LOOKUP）一键补全 dependsOn",
                                "隐式外键抽屉支持点击「孤儿雷达」排查子表悬空脏外键，并可防环一键补齐任务 dependsOn 依赖"),
                        step("在 DAG 画布拖拽连线调整执行波次",
                                "切换到「任务执行流程图 (DAG 编排)」视图，从前置任务右侧圆点拖拽连线到下游任务左侧圆点",
                                "系统自动重算「波次 1 / 波次 2 / ...」，同波次无依赖任务并行跑；悬停或选中连线中间「前置 →」胶囊点 × 可解除依赖"),
                        step("用「全链路血缘 X-Ray」穿透排查影响面",
                                "点击工具栏「血缘」按钮打开抽屉，在搜索框输入任意表名、字段名、字典或 idMap 域名",
                                "支持「聚焦模式」隐藏无关节点，点击「全部展开字段」可查看列级血缘，点任意字段可直达对应映射编辑器定位该行"),
                        step("按需「选中下游子树」局部执行",
                                "在列表或 DAG 勾选某上游任务后，点击「选中下游子树」可一键勾选整条受影响链路，再点击「执行所选 (N)」",
                                "若漏选了前置依赖任务，启动前系统会弹窗提示「检测到未选中的前置依赖任务」防止跑错顺序")
                ),
                Arrays.asList(
                        "在映射编辑器中用「关联主表ID」或「查新库表」并勾选「自动先跑它再跑当前任务」时，系统也会自动维护 DAG 依赖连线。"
                ),
                Arrays.asList("mig_design_and_dryrun", "mig_query_projects_and_dicts", "mig_query_jobs")
        ));

        // ==================== 7. mapping_editor ====================
        list.add(new PlaybookGuide(
                "editor_source_modes_and_topbar",
                "mapping_editor",
                "映射编辑器：4 种老表来源模式、顶部工具栏、强制保存草稿与连线视图",
                "配置单表迁移、多表横向 JOIN 合并、多表纵向 UNION 合并、自定义 SQL（分组聚合/轧差/树形递归），或在字段未配齐时先保存草稿时使用。",
                "步骤 02 点击任意任务「映射」（或「新建任务」）进入全屏映射编辑器",
                Arrays.asList("映射编辑器", "单表", "JOIN", "UNION", "自定义SQL", "CUSTOM_SQL", "强制保存", "草稿", "连线视图", "快捷键"),
                Arrays.asList(
                        step("在左侧「① 老表数据来源」选择 4 种模式之一",
                                "模式切换：单张老表 (SINGLE) / 多老表关联合表 (JOIN) / 多老表纵向合并 (UNION) / 自定义 SQL 查询 (CUSTOM_SQL)",
                                "SINGLE/JOIN 源列带 t0./j1. 前缀；UNION 与 CUSTOM_SQL 直接写输出别名（不带 t0.），UNION 异构列可点「列对齐」配置；分组汇总/窗口去重/树形递归用 CUSTOM_SQL"),
                        step("配置增量水位线、过滤条件与多目标表（1:N 拆表）",
                                "左侧折叠栏「数据过滤 / 依赖 / 高级变量」填 WHERE 过滤（不写 WHERE 关键字）、开启「增量水位线同步」、管理 $ctx 公共变量；右侧上方点「添加目标表」拆成 1:N 多表",
                                "过滤示例：STATUS = '1' AND DEL_FLAG = 0；右侧表格上方可切换「表格」与「连线」可视化拖拽视图"),
                        step("熟练使用顶部工具栏快速切换、校验与保存",
                                "顶部左侧支持「上一张表 (Alt+[) / 下一张表 (Alt+])」与任务下拉速切、点击「启用中/已停用」快速启停；右侧有「撤销/重做」「校验状态气泡」「抽样试跑」「保存版本 (Ctrl+S)」「执行任务」",
                                "若尚未配完所有必填列或仍有校验错误，点「保存版本」后在校验拦截弹窗里选择「仍然强制保存」，即可保留草稿快照版本而不丢进度"),
                        step("开启静默自动保存与防丢失本地草稿",
                                "右上角「更多工具」下拉可开关「静默自动保存（3s 防抖）」；网络波动或校验未过时浏览器会自动暂存「本地草稿」",
                                "顶部保存按钮旁铅笔图标可填写自定义版本变更备注，便于团队回溯")
                ),
                Arrays.asList(
                        "CUSTOM_SQL 模式必须为单条只读 SELECT/WITH 语句，所有计算列需起明确 AS 别名，先点老表区「预览 SQL 与前 10 行」确认列名无误再配字段。",
                        "顶部绿/橙色覆盖率进度条会实时提示「覆盖 X/Y · 缺 N 必填」，点击校验气泡可一键补齐缺失必填列。"
                ),
                Arrays.asList("mig_create_mapping_job", "mig_update_mapping_job", "mig_design_and_dryrun")
        ));

        list.add(new PlaybookGuide(
                "editor_row_explode_and_route",
                "mapping_editor",
                "一拆多行（一列拆多行 / 宽表多列转多行）与条件写入分流（routeCondition）",
                "需要将逗号分隔标签列（如 A,B,C）拆成多行写入明细表、把宽表多列（如 PHONE_1/2/3）纵向转多行，或 1:N 拆表时按条件决定哪些行写入哪张目标表时使用。",
                "映射编辑器 → 选中对应目标表 Tab → 展开策略栏「进阶规则」（条件写入 / 一列拆多行）",
                Arrays.asList("一拆多行", "列转多行", "rowExplode", "逗号拆分", "SPLIT_STR", "多列转多行", "Unpivot", "COLUMNS", "条件写入", "分流", "routeCondition", "$explodeIdx", "$explodeCol"),
                Arrays.asList(
                        step("配置「条件写入 (routeCondition)」实现分流",
                                "在目标表策略栏展开「进阶规则」→ 填写「条件写入」Aviator 布尔表达式（默认 true 表示全量写入）",
                                "示例：t0.ORDER_TYPE == '01' && isNotBlank(t0.EXT_NO)；判空务必用 nil 而非 SQL 的 IS NOT NULL"),
                        step("开启「一拆多行」并选择拆分模式",
                                "在目标表「进阶规则」开启「一拆多行」开关 → 选择「分隔符拆分 (SPLIT_STR)」或「多列转多行 (Unpivot)」",
                                "SPLIT_STR：选 1 个源列（如 t0.TAGS）并填分隔符（如 ,）；多列转多行 (Unpivot)：多选多个宽表列（如 t0.TEL1, t0.TEL2, t0.TEL3）；建议勾选「跳过空值」"),
                        step("在目标列公式中引用拆分出的元素与内置变量",
                                "填写「元素变量名 (itemAlias，默认 item)」，然后在明细字段映射公式中使用该变量名",
                                "可直接引用 item（当前拆分值）、$explodeIdx（0 开始的拆分序号）、$explodeCol（COLUMNS 模式下的源列名）")
                ),
                Arrays.asList(
                        "开启一拆多行的目标表，1 条源记录会变成多条明细行，因此其自身主键必须每行独立生成（如 snowflake() / uuid7_32() / seqNext()），不能直接填主表主键，而应把主表新主键填入外键列（如 MAIN_ID）。",
                        "已开启一拆多行的拆表，其自身主键不可被其他目标表反向共享复用。"
                ),
                Arrays.asList("mig_create_mapping_job", "mig_update_mapping_job", "mig_design_and_dryrun")
        ));

        list.add(new PlaybookGuide(
                "editor_sample_flashfill_sniper_profile",
                "mapping_editor",
                "实时样例调试、Flash Fill 魔术填充、样本狙击镜与列数据画像雷达",
                "配字段时想边配边看真实数据转换效果、不想手写清洗公式想让系统按期望值反推规则、想定向抓某条特定主键样本调试，或排查源列超长/枚举/脏字符时使用。",
                "映射编辑器 → 映射表格顶部实时样本条 & 表格右侧「实时预览」列 & 源列画像徽标",
                Arrays.asList("实时样例", "Flash Fill", "魔术填充", "样本狙击镜", "Sample Sniper", "列画像", "数据画像", "扩列建议", "反推公式"),
                Arrays.asList(
                        step("查看行内实时样例预览并翻页切换样本",
                                "进入编辑器会自动拉取 5 条真实样本并在表格最右侧常驻显示「转换前 → 转换后」结果，点击顶部样本条左右箭头或下拉列表切行",
                                "如字典翻译遇到未命中值，可直接在样例单元格上点击快速补录字典项"),
                        step("使用「Flash Fill 魔术填充」按期望结果自动反推规则",
                                "双击某行右侧的预览输出值（或点击单元格上的魔棒图标）→ 直接输入你期望看到的最终结果 → 从系统反推出的候选清洗/公式中点一键应用",
                                "如源值 ' 2025/03/01 '，输入期望值 '2025-03-01'，自动推荐 TRIM + FORMAT_DATE(yyyy-MM-dd)；支持多行补充样本消歧"),
                        step("使用「样本狙击镜 (Sample Sniper)」定向抓样与固定边界用例",
                                "点击样本条的「狙击镜」按钮 → 输入 WHERE 过滤条件（如 ID = '10086' 或 LENGTH(NAME) > 30）定向抓取特定老库记录",
                                "可将典型边界行「固定」在狙击镜中，修改公式后随时切回对比；也支持从脏数据一键带入脏样调试"),
                        step("点击源列「列数据画像雷达」排查风险并一键处置",
                                "点击源表采样画像按钮，各映射行会自动展示「实测最大长度/目标容量」「空值率」「枚举基数」「异常字符」彩色徽标",
                                "点击徽标弹出雷达详情：支持一键应用推荐清洗、一键将低基数枚举建为新字典，或对必超长列生成扩列 DDL 建议")
                ),
                Arrays.asList(
                        "Flash Fill 和实时样例调试全部在只读内存中进行，不会修改老库或新库数据，应用规则后支持 Ctrl+Z 撤销。"
                ),
                Arrays.asList("mig_design_and_dryrun")
        ));

        list.add(new PlaybookGuide(
                "editor_dryrun_and_snapshots",
                "mapping_editor",
                "零提交沙盒抽样试跑（Dry-Run）与历史版本快照语义 Diff / 整版回滚",
                "保存前后想抽取 20~200 条真实数据完整模拟转换+目标库非空/超长/类型校验（绝不真实落库），或者改坏了映射想看跟旧版本改了什么并一键回滚时使用。",
                "映射编辑器顶部工具栏「抽样试跑」（下拉可选 20/50/100/200 条）与「更多工具 → 历史版本与语义 Diff」",
                Arrays.asList("抽样试跑", "Dry-Run", "沙盒", "零提交", "历史版本", "快照", "Snapshot", "Diff", "语义对比", "回滚"),
                Arrays.asList(
                        step("发起零提交沙盒抽样试跑（Dry-Run）",
                                "点击顶部绿色「抽样试跑」按钮（点右侧小箭头可切换 20 / 50 / 100 / 200 条）",
                                "右侧抽屉展示：生成的老库查询 SQL（可复制）、目标表拟写入数据表（发生清洗/公式变换的单元格微高亮）以及逐列超长/非空/公式报错定位"),
                        step("点击 Dry-Run 报错项精准回跳编辑行",
                                "在 Dry-Run 抽屉顶部按列名搜索，或点击异常字段卡片，编辑器会自动滚动并高亮定位到对应目标表和字段映射行",
                                "Dry-Run 绝不真实提交写入目标库，也不会推进真实业务序列表或水位线"),
                        step("查看历史快照并做语义级 Diff 对比",
                                "点击右上角「更多工具 → 历史版本与语义 Diff」→ 选择「对比当前编辑器草稿」或「任意两历史版本对比」",
                                "按字段级、规则变更、策略/Post-SQL 变更清晰高亮增删改，支持筛选字段名及一键复制 Markdown 变更评审单"),
                        step("改坏配置时一键整版回滚",
                                "在「历史版本与语义 Diff」抽屉选中目标历史版本，点击「整版回滚」按钮",
                                "回滚会生成一个新的递增版本快照保留完整审计链，绝不丢失历史记录")
                ),
                Arrays.asList(
                        "若当前任务配置了前置依赖任务（如 idLookup 查主表），而主表尚未真正迁移过，Dry-Run 中 idLookup 可能会返回空，属于正常只读现象。"
                ),
                Arrays.asList("mig_design_and_dryrun", "mig_query_jobs", "mig_update_mapping_job")
        ));

        // ==================== 8. smart_picker (7 大零代码模式逐一细讲) ====================
        list.add(new PlaybookGuide(
                "picker_direct_and_parent_pk",
                "smart_picker",
                "SmartSourcePicker 模式 1 & 2：「老表字段」清洗升级与「关联主表ID」外键还原",
                "把老表字段直接映射到新表并附带清洗，或主表迁入新库换了新主键、子表需要把老外键自动换成主表新主键时使用。",
                "映射编辑器字段表格 → 点击「取值来源」列打开 SmartSourcePicker 弹窗 → 左侧切「老表字段」或「关联主表ID」",
                Arrays.asList("SmartSourcePicker", "取值来源", "老表字段", "清洗规则", "一键升级", "关联主表ID", "主外键", "idLookup", "一键帮主表开启", "自动先跑主表"),
                Arrays.asList(
                        step("模式 1「老表字段」：直接照搬 + 清洗规则 + 一键升级",
                                "切到「老表字段」页签 → 搜索并点选源列（支持按列名、中文注释、类型、PK 搜索）",
                                "常规去空格/日期格式化/空值兜底直接在表格「清洗规则」列勾选；若发现该老列需要换主表 ID、查库或字典翻译，点弹窗顶部「一键转换当前字段」快捷带入，省去重找列"),
                        step("模式 2「关联主表ID」：选主表与老表外键列",
                                "切到「关联主表ID」页签 → 「1. 关联哪张主表」下拉搜索主表任务 → 「2. 老表对应的外键列」选老表存放主表老主键的列（如 CUST_ID）",
                                "可填「3. 找不到时的默认值」（目标列非空时填）并勾选「匹配前去首尾空格」防止老库尾部空格匹配失败"),
                        step("主表未开对照时「一键帮主表开启」并勾选自动依赖",
                                "若提示所选主表尚未开启主键对照，直接点击弹窗内的「一键帮主表开启」按钮，无需切页面去改主表",
                                "保持勾选「自动先跑主表，再跑当前任务」，系统会自动把主表加入当前任务 dependsOn 并自动编译为 idLookup('DOMAIN', t0.CUST_ID)")
                ),
                Arrays.asList(
                        "仅做「老外键换主表新主键」务必优先用「关联主表ID」，它走本地高速新旧主键对照表（MapDB/内存），比「查新库表」快一个数量级。",
                        "弹窗右上角有「选型指南」按钮，不确定该选 7 种模式里的哪一种可随时点开对照。"
                ),
                Arrays.asList("mig_query_projects_and_dicts", "mig_update_mapping_job")
        ));

        list.add(new PlaybookGuide(
                "picker_split_shared_pk",
                "smart_picker",
                "SmartSourcePicker 模式 3：1 拆多表跨目标表共用主键 / 公式（拆行防冲突与分流防跳号）",
                "1 张老表拆成多张新表（如合同主表 + 付款计划表 + 发票明细表），表 2/表 3 需要直接共用表 1（或表 2）刚生成的新主键、单号或手写公式结果时使用。",
                "映射编辑器（多目标表 1:N/M:N 任务）→ 切到第 2/3 张目标表 Tab → 点外键/主键行的「取值来源」→「关联主表ID」页签顶部「本任务 1 拆多表快捷共用」区",
                Arrays.asList("1拆多表", "一表拆多表", "共用主键", "跨目标表", "拆表共用", "一拆多行防护", "分流防跳号", "$ctx", "公共变量"),
                Arrays.asList(
                        step("先在表 1（或上游拆表）配好新主键或公式",
                                "在第 1 张目标表的主键列用「自动生成ID」（如业务序列表/雪花ID/有序UUIDv7/纯数字自增）或「固定值/公式」配好生成规则",
                                "例如表 1（NEW_CONTRACT）的 ID 列配置为 tableSeq('CONTRACT') 或 snowflake()"),
                        step("在表 2/表 3 零代码一键共用表 1 的新主键或公式",
                                "切到表 2（NEW_CONTRACT_EXT）的外键列（如 CONTRACT_ID）→ 打开「取值来源」→ 切到「关联主表ID」页签 → 在顶部「本任务 1 拆多表快捷共用（点一下直接复用）」直接点击「表1.ID」",
                                "系统自动将表 1 的生成规则提升到公共临时变量 $ctx，表 1 与表 2 自动同时引用同一个 $ctx 变量，保证主子表 ID 100% 一致；支持表1→表2→表3 多级传递"),
                        step("理解一拆多行防护与分流防跳号守卫",
                                "若表 2 开启了「一拆多行」，表 2 的外键列可以引用表 1 的新主键，但表 2 自身主键禁止反向共享给其他表（界面会自动拦截提示）",
                                "若源拆表配置了「条件写入 (routeCondition)」且使用业务序列表/自增发号，系统会自动包一层分流防跳号守卫 ifElse(条件, tableSeq('CODE'), nil)，不满足条件的源行绝不消耗序号")
                ),
                Arrays.asList(
                        "严禁在表 2 的外键列重新再点一次「自动生成ID」，否则每行会发两次号导致主子表主键完全错位！",
                        "若有多列共用同一公共公式，编辑时弹窗会提示「同时更新所有共用此公式的字段（同步改）」或「仅修改当前字段（拆分改）」。"
                ),
                Arrays.asList("mig_create_mapping_job", "mig_update_mapping_job")
        ));

        list.add(new PlaybookGuide(
                "picker_target_and_source_lookup",
                "smart_picker",
                "SmartSourcePicker 模式 4 & 5：「查新库表」与「查老库表」（表单/SQL、新表字段条件、同表复用）",
                "所需值不在当前老表，而需要按条件去新库维表/上游已迁表反查（模式 4），或去老库参数表/1:N 历史明细按时间取最新一条（模式 5）时使用。",
                "映射编辑器字段表格 → 点击「取值来源」→ 左侧切「查新库表」或「查老库表」",
                Arrays.asList("查新库表", "查老库表", "targetRow", "targetSql", "sourceRow", "sourceSql", "表单选表", "手写SQL", "同表复用", "最新一条", "新表字段", "自动先跑被查表"),
                Arrays.asList(
                        step("优先用「表单选表」，复杂查询切「手写 SQL」",
                                "顶部模式切换：「表单选表」（单表等值 = 查询首选） vs 「手写 SQL」（支持 LIKE、> / <、多表关联，动态参数写 ? 并在下方按序绑定）",
                                "手写 SQL 支持选「查整行多列 (targetRow/sourceRow，方便其他字段复用)」或「只查单个值 (targetSql/sourceSql，适合 MAX/COUNT)」；SQL 末尾不要加分号"),
                        step("配置表、取值列、匹配条件与排序",
                                "依次选「查哪张表」「取哪一列」→ 在「匹配条件」区添加 1~N 条 AND 条件，右侧值来源支持选「老表字段 / 新表字段 ($tgt) / 固定值」",
                                "查 1:N 历史明细（如汇率表）时，在「多条时按哪列排序」选时间/ID 列并选「倒序（取最新/最大）」，避免用 JOIN 把主表行数翻倍；可填「查不到默认值」"),
                        step("利用「同表查询复用」与「自动先跑被查表」",
                                "若当前新表已有其他列按相同条件查过该表，弹窗顶部会出现「当前新表已查过这些表，点一下直接复用（只查一次库）」，点选即可直接取其他列，零重复查库",
                                "「查新库表」若被查表也是本项目迁入的，务必勾选底部「自动先跑它再跑当前任务」，自动建立 DAG 前置依赖")
                ),
                Arrays.asList(
                        "百万行性能说明：按主键等值「查老库表」正式批次会自动下推为原生 LEFT JOIN；静态维表 ≤5万行自动 L1 内存预热，5万~150万行自动 L2 堆外 MapDB 预热，更大表自动批量 IN 预取。",
                        "条件选「新表字段 ($tgt.COL)」时不会下推老库 JOIN，但仍自动走 5 万条 LRU 缓存与静态维表预热。"
                ),
                Arrays.asList("mig_design_and_dryrun", "mig_update_mapping_job")
        ));

        list.add(new PlaybookGuide(
                "picker_target_derive",
                "smart_picker",
                "SmartSourcePicker 模式 6：「联动新表字段」（$tgt 可视化分支规则与实时预览）",
                "新表里列 A 已经过字典翻译、查新库或清洗算出了新值，而当前列 B 需要按列 A 的最终值做条件分支、二次字典、直接复用或自由公式推导时使用。",
                "映射编辑器字段表格 → 点击「取值来源」→ 左侧切「联动新表字段」",
                Arrays.asList("联动新表字段", "新表字段", "$tgt", "同表推导", "分支规则", "从样本提取取值", "12操作符", "字典翻译", "直接复用", "自由公式", "拓扑排序"),
                Arrays.asList(
                        step("选择上游新表字段（自动防循环依赖）",
                                "在「步骤 1 · 选择依赖的新表字段」下拉中选择新表其他已映射列（系统自动置灰会造成循环依赖的列，如 A→B→A）",
                                "引擎自动按依赖 DAG 拓扑排序计算，不受表格上下行顺序影响，支持 A → B → C 链式推导"),
                        step("在 4 种联动子模式中任选其一",
                                "模式切换：「分支规则」/「字典翻译」/「直接复用」/「自由公式」",
                                "其中「分支规则」「字典翻译」「直接复用」全部走纯 Java 编译期零 Aviator 快路径，百万行几乎零开销"),
                        step("零代码配置「分支规则」（12 操作符 × 6 输出类型 + 样本提取）",
                                "每条分支选操作符（等于 = / 属于任一 IN / 不等于 != / > / >= / < / <= / 包含 / 开头是 / 结尾是 / 为空 / 非空）与输出类型（固定值 / 置空 / 沿用A原值 / 老表字段 / 新表字段 / 公式），底部设「其他情况（兜底默认）」",
                                "已加载样例数据时点击「从样本提取取值」可一键把列 A 的真实样例值生成分支行；可上下调整分支优先级，右侧实时预览输入→输出效果")
                ),
                Arrays.asList(
                        "纯「等于 (=)」单值分支会自动编译为高性能 decode($tgt.COL, ...)；混合区间/包含/IN 自动编译为短路三元链。",
                        "$tgt.<COL> 仅允许用于新表字段映射公式（以及查库条件选「新表字段」），严禁在公共变量 ($ctx)、条件写入 (routeCondition) 或主表对照 (idMappingOutput) 中引用。"
                ),
                Arrays.asList("mig_design_and_dryrun", "mig_update_mapping_job")
        ));

        list.add(new PlaybookGuide(
                "picker_id_gen_and_const_expr",
                "smart_picker",
                "SmartSourcePicker 模式 7：「自动生成ID」与「固定值 / 公式」（同步改 vs 拆分改）",
                "需要给新表生成新主键/业务单号（6 种方式），或整表填固定默认值、手写 Aviator 表达式做复杂多列拼接/金额/日期计算时使用。",
                "映射编辑器字段表格 → 点击「取值来源」→ 左侧切「自动生成ID」或「固定值 / 公式」",
                Arrays.asList("自动生成ID", "雪花ID", "UUID", "UUIDv7", "有序UUID", "裂页", "不裂页", "纯数字自增", "seqNext", "tableSeq", "让子表关联", "固定值", "手写公式", "同步改", "拆分改"),
                Arrays.asList(
                        step("「自动生成ID」6 种发号方式按场景选型",
                                "卡片选择：业务序列表 (tableSeq，带前缀补零且迁完回写) / 纯数字自增 (seqNext，连续数字并同步序列) / 雪花 ID (19位长数字) / 32位有序 UUIDv7 (uuid7_32，百万级字符主键首选防 B-Tree 裂页) / 36位有序 UUIDv7 (uuid7) / 32位或36位随机 UUID",
                                "选「业务序列表」后直接下拉挑选编码，可选填「覆盖补零位数 (1~64)」覆盖序列表默认位数"),
                        step("主表生成新主键时务必勾选「让其他子表能关联这个新主键」",
                                "在「自动生成ID」底部勾选「让其他子表能关联这个新主键」，选择老表主键列，关联标识 (domain) 留空自动生成",
                                "勾选后自动配置 idMappingOutput，子表在「关联主表ID」里可直接选到当前主表"),
                        step("「固定值 / 公式」填写常量或使用 CodeMirror 智能补全写公式",
                                "「固定值」直接填内容无需加引号（如 0、ACTIVE）；切「手写公式」可按列名、函数名或 @ 触发自动补全，支持 57 个内置函数与实时样例预览",
                                "若编辑的是多列共用的 $ctx 公式，可勾选「同时更新所有共用此公式的列（同步改）」或取消勾选「仅改当前字段（拆分改）」")
                ),
                Arrays.asList(
                        "百万级字符主键表强烈推荐选「32 位有序 UUIDv7 (uuid7_32())」，按时间单调递增可大幅减少数据库索引页分裂。",
                        "Aviator 判空必须用 nil（如 t0.AMT != nil ? t0.AMT * 100 : 0），字符串用单引号，不能写 SQL 的 IS NOT NULL。"
                ),
                Arrays.asList("mig_design_and_dryrun", "mig_query_platform")
        ));

        // ==================== 9. post_sql ====================
        list.add(new PlaybookGuide(
                "editor_pre_post_sql",
                "post_sql",
                "目标表迁前清洗 SQL（Pre-SQL）与迁后清洗 SQL（Post-SQL）配置与预检",
                "迁移写入前需要先按条件清理部分旧数据/重置状态/预置基准行（Pre-SQL），或写入后需要做同表自关联回填、按新库关联表聚合汇总、清理无效记录（Post-SQL）时使用。",
                "映射编辑器 → 选中目标表 Tab → 展开策略栏「进阶规则」→「迁前/迁后清洗 SQL」区域（或策略条「前处理 → 先清空 TRUNCATE」防呆弹窗）",
                Arrays.asList("迁前清洗", "迁后清洗", "Pre-SQL", "Post-SQL", "postSqls", "EXPLAIN", "预检", "试跑", "占位符", "断点续跑", "零行空跑", "TRUNCATE", "全表清空", "清空", "误删", "删错", "防呆"),
                Arrays.asList(
                        step("区分「局部按条件清理 (Pre-SQL)」与「整表先清空 (TRUNCATE)」防呆保护",
                                "若只需按条件清理部分旧数据（推荐），展开策略栏「进阶规则 → 迁前清洗 (Pre-SQL)」写带 WHERE 的 DELETE；若策略条选「前处理 → 先清空 TRUNCATE」，正式执行前系统会强制弹出「高危操作二次确认：本次执行将清空目标表数据」弹窗",
                                "高危弹窗需手动输入口令「TRUNCATE」解锁，并自动检测多任务并发清空同表冲突；前处理提示区自带「去配迁前清洗 SQL →」快捷跳转按钮"),
                        step("切换阶段 Tab 并添加步骤或套用内置模板",
                                "点击阶段切换：「迁前清洗 (Pre-SQL)」或「迁后清洗 (Post-SQL)」→ 点「添加迁前 SQL」/「添加迁后 SQL」（或点「迁前模板」/「迁后模板」一键插入按条件 DELETE、同表自关联回填 UPDATE、关联表聚合 UPDATE）",
                                "每个步骤支持上下箭头调整同阶段执行顺序，也可点击切换按钮在 Pre-SQL 与 Post-SQL 之间互转"),
                        step("编写单条安全 DML 并使用内置占位符",
                                "SQL 编辑器支持表名/列名自动补全与 3 个内置占位符：${targetSchema}、${targetTable}、${batchNo}",
                                "白名单仅允许单条 UPDATE / DELETE / MERGE / INSERT / WITH(...DML) / ANALYZE，严禁 DROP / TRUNCATE / ALTER / CREATE / CALL 及多条语句"),
                        step("配置容错策略、超时与空跑开关",
                                "设置「失败策略（阻断任务 FAIL_JOB / 记警告继续 WARN_CONTINUE）」「单步超时秒数（默认 300s）」与「0 行写入时执行 / 增量空跑时执行」(runWhenZeroRows)",
                                "Pre-SQL 在分片写入前执行（断点续跑 RESUME 若已有成功分片会自动跳过，避免重复删数据）；Post-SQL 在全部分片写入且序列同步后执行"),
                        step("先点「语法与 EXPLAIN 预检」，按需「立即单独试跑」",
                                "点击步骤卡片上的预检按钮（只读做安全白名单校验、占位符渲染及目标库 EXPLAIN 执行计划预检，绝不写库）",
                                "如需立即在目标库验证单条清洗效果，可手动点「立即单独试跑」查看影响行数与耗时")
                ),
                Arrays.asList(
                        "无 WHERE 条件的整表 UPDATE/DELETE 会触发黄色安全提醒（不阻断），请务必二次核对是否符合预期。",
                        "MCP 仅开放只读校验 mig_design_and_dryrun(action=\"validatePostSql\", explainCheck=true)，严禁通过 MCP 真实执行清洗 DML。"
                ),
                Arrays.asList("mig_design_and_dryrun", "mig_update_mapping_job")
        ));

        // ==================== 10. excel_and_review ====================
        list.add(new PlaybookGuide(
                "excel_bidirectional_and_ai_prompt",
                "excel_and_review",
                "Excel 双向协同编排与外网 AI 脱敏表结构 Prompt 包导出/导入",
                "需要把映射表导出给业务/DBA 用 Excel 评审填报再导回系统，或利用外网大模型结合脱敏表结构自动生成 Excel 映射方案时使用。",
                "批次工作台 → 步骤 02「配置表映射 & 执行顺序」→ 工具栏「Excel」按钮（空态为「Excel 导入 / AI 模板」，准备工具下拉为「Excel 批量导入映射 / 下载 Excel 模板 / 生成 AI 提示词」）",
                Arrays.asList("Excel", "导入映射", "导出Excel", "AI提示词", "脱敏", "Prompt", "协同编排", "草稿导入"),
                Arrays.asList(
                        step("导出空白模板、已有任务 Excel 或外网 AI 脱敏 Prompt 包",
                                "点击工具栏「Excel」（或「准备工具 → 下载 Excel 模板 / 生成 AI 提示词」）切到导出页签 → 选择场景（自动推断 / 1:1 / JOIN / UNION / 1:N / M:N）与涉及的源表、目标表",
                                "可勾选「附带项目代码字典说明」让外网 AI 自动填 DICT 映射；点「下载 .md 文件」或复制「完整 Prompt / 仅表结构摘要」（零业务数据，100% 脱敏）"),
                        step("把填好或 AI 生成的 .xlsx 批量导入平台",
                                "切到「Excel 批量导入映射」Tab → 上传 .xlsx 文件 → 选择同名冲突策略（自动重命名新建 / 覆盖同名任务 / 跳过已有）",
                                "可开启「允许含校验错误作为停用草稿导入 (enabled=0)」，先落盘再进可视化映射编辑器逐项微调"),
                        step("按预检清单确认并落地",
                                "系统展示逐任务、逐字段预检报告与映射拓扑预览，确认无误后点击「完成」批量生成/更新任务并留存版本快照",
                                "在步骤 02 列表行内也可对单个任务点「导出 → 导出 Excel 映射表 (.xlsx)」进行双向迭代")
                ),
                Arrays.asList(
                        "外网 AI Prompt 包仅包含表名、列名、类型、长度、注释和可选字典定义，绝不包含任何数据库密码或真实业务行数据。"
                ),
                Arrays.asList("mig_inspect_metadata", "mig_query_projects_and_dicts")
        ));

        list.add(new PlaybookGuide(
                "field_review_and_placeholder_rows",
                "excel_and_review",
                "字段审阅标旗（待确认/AI待核/批注）、跨表审阅追踪抽屉与空目标列占位行",
                "多人协同或 AI 辅助配置映射后，需要对拿不准的字段打「待确认 / AI待核」标旗写批注、给暂未定目标列的源列留空目标列占位行，并在项目级统一追踪消标时使用。",
                "映射编辑器行内「审阅标旗/批注」气泡 / 步骤 02 任务卡片「待确认/AI待核 N 列」徽标 / 跨表审阅追踪抽屉",
                Arrays.asList("字段审阅", "标旗", "待确认", "AI待核", "批注", "备注", "占位行", "空目标列", "消标", "Markdown评审"),
                Arrays.asList(
                        step("在映射编辑器行内标记审阅状态与批注",
                                "点击任意字段行上的审阅图标打开气泡 → 选择「已确认 (CONFIRMED) / 待确认 (PENDING) / AI待核 (AI_DRAFT)」并输入业务口径或疑点批注（最多 500 字）",
                                "支持 Ctrl+Enter 快速保存；也可通过表格批量勾选对多行一键重置为已确认或清空批注"),
                        step("使用「空目标列占位行」暂存待评估源列",
                                "新增映射行或将目标列下拉清空，保留源列与批注备注即可保存为「待评估占位行」",
                                "占位行可正常保存与展示审阅备注，正式执行与 Dry-Run 时引擎会自动跳过，不会报错"),
                        step("在步骤 02 打开「字段映射审阅追踪清单（待确认标旗与批注）」抽屉集中评审与消标",
                                "点击步骤 02 筛选栏「待确认/AI待核」或点击任意任务卡片上的橙色「待确认/AI待核 N 列」胶囊打开跨表追踪抽屉",
                                "支持按任务、状态、关键字过滤，点击「复制 Markdown」发钉钉/企微群评审，确认后可就地一键点「标为已确认」（完整保留批注）")
                ),
                Arrays.asList(
                        "在映射编辑器顶部任务下拉速切器中，每个存在待审阅字段的任务都会显示「待核 N」橙色胶囊，方便连续巡检。"
                ),
                Arrays.asList("mig_query_projects_and_dicts", "mig_update_mapping_job")
        ));

        // ==================== 11. monitor ====================
        list.add(new PlaybookGuide(
                "step03_monitor_shards_rerun",
                "monitor",
                "Step 03 实时进度监控、分片矩阵排查、清洗 SQL 明细与按最新配置重跑",
                "启动全量或局部迁移后实时查看吞吐速度、排查哪个分片慢或失败、查看 Pre/Post-SQL 影响行数，以及改完映射规则后仅重跑失败任务（含级联下游）时使用。",
                "批次工作台 → 步骤 03「迁移进度监控」",
                Arrays.asList("监控", "进度", "分片矩阵", "分片", "卡死", "挂起", "分段", "暂停", "续跑", "重跑", "重启", "失败重跑", "级联下游", "按最新配置重跑", "清洗SQL明细"),
                Arrays.asList(
                        step("实时观察批次 KPI 与任务运行列表",
                                "顶部切换「执行记录历史」下拉，KPI 展示「已读取老库行数 / 成功写入新库行数 / 失败待处理记录 / 当前迁移速度」",
                                "任务表支持按「失败优先 / 耗时最慢 / 脏数据最多」排序与按任务名搜索；运行中可随时点「暂停任务」或「取消执行」，暂停后支持断点续跑"),
                        step("点开「分片矩阵」排查单表倾斜或失败分片",
                                "点击任务行的分段进度区域展开「并行任务分段进度」矩阵，不同颜色格子代表成功/进行中/失败/等待分片",
                                "点击任意分片方格可查看该分片的拆分策略、起止区间、读/写/失败行数、耗时与精确报错堆栈"),
                        step("查看目标表迁前/迁后清洗 SQL 执行明细",
                                "点击任务行上的清洗 SQL 徽标打开「目标表清洗 SQL 执行明细」弹窗",
                                "逐条展示每条 Pre-SQL / Post-SQL 的状态（成功/含警告/已跳过/失败）、影响行数、耗时与实际渲染后的 SQL"),
                        step("改完规则后「按最新配置重跑失败任务（含级联下游）」",
                                "点击异常任务行直达映射编辑器改好规则并保存 → 回到步骤 03 点击「按最新配置重跑」下拉",
                                "可选「仅按最新配置重跑失败任务」或「重跑失败任务 + 级联下游依赖任务」，系统按最新 DSL 发起新批次重跑，省去全库重来")
                ),
                Arrays.asList(
                        "步骤 03 右上角「发起执行」为全量执行全部启用任务；若只需跑某几张表，请到步骤 02 勾选任务后点「执行选中」。"
                ),
                Arrays.asList("mig_query_runtime_and_audit")
        ));

        // ==================== 12. dirty_and_verify ====================
        list.add(new PlaybookGuide(
                "step04_dirty_fix_and_replay",
                "dirty_and_verify",
                "Step 04 脏数据聚类诊断、在线单条修复、按最新规则重算重放与批量列补丁重放",
                "迁移批次出现失败/异常脏记录时，需要按错误类型聚合排查、在页面在线修改后重试落库，或改完映射规则后批量重算重放脏数据时使用。",
                "批次工作台 → 步骤 04「异常修复 & 数量核对」→ 下方脏数据治理区",
                Arrays.asList("脏数据", "异常修复", "聚类", "重算重放", "批量列补丁", "重跑全部未修复", "忽略", "在线修改"),
                Arrays.asList(
                        step("选择执行批次并按目标表/错误类型聚类筛选脏数据",
                                "顶部下拉「搜索并选择已执行的迁移记录」→ 在脏数据区使用「筛选目标表」「筛选错误类型」「筛选修复状态（待修复/已修复重跑/已忽略）」",
                                "系统自动按错误根因聚类汇总条数，点击某条错误类可一键聚焦同类问题记录"),
                        step("方式 A：改完映射规则后「按最新规则重算重放」",
                                "若属于规则漏配（如忘加 TRIM、字典漏码值、公式 bug），先去映射编辑器改好并保存 → 回到步骤 04 点击「按最新规则重算重放」",
                                "引擎会用该任务最新 DSL 重新转换失败源行并回写目标库，无需手改每条脏数据"),
                        step("方式 B：「批量列补丁重放」批量清洗并回写",
                                "点击「批量列补丁重放」弹窗 → 填「目标列名 (如 REMARK)」「补丁操作（截断超长 TRUNCATE / 去除首尾空白 TRIM / 统一赋固定值 SET_VALUE / 统一置空 SET_NULL）」「最大保留长度或替换值」「单次处理上限」",
                                "适合大批同列超长或非空缺值的快速兜底补录"),
                        step("方式 C：单条在线编辑、忽略或穿透到 X 光排查",
                                "对单条脏记录可在线改值后重试、点「还原为原始值」、点「忽略」标记无需处理，或点击「单条数据 X 光」图标查看逐字段变换轨迹",
                                "修复完成后可点「重跑全部未修复」统一重放剩余待修复记录")
                ),
                Arrays.asList(
                        "只有「待修复」状态的脏记录才能执行忽略或重放；若某张表超长记录极多，优先去 Step 01 Chaos Scan 生成扩列 DDL 扩容目标列再重算重放，避免数据截断损失。"
                ),
                Arrays.asList("mig_query_runtime_and_audit", "mig_design_and_dryrun")
        ));

        list.add(new PlaybookGuide(
                "step04_verify_bucket_xray",
                "dirty_and_verify",
                "Step 04 一键深度数据核验、分桶指纹二分核对（Bucket Verify）与单条数据 X 光（Row X-Ray）",
                "迁移完成后需要向业务/DBA 交付行数+金额求和+抽样一致性核验报告，或百万行表出现少数行差异需要秒级定位具体是哪几行、哪个字段变了时使用。",
                "批次工作台 → 步骤 04「异常修复 & 数量核对」→「1. 深度数据核验报告」/「分桶核对」 / 工作台右上角「单条数据 X 光」",
                Arrays.asList("深度核验", "数据核对", "分桶核验", "Bucket Verify", "二分核对", "指纹", "单条数据X光", "单行X光", "单行数据X光", "X光", "Row X-Ray", "金额求和", "行数核对"),
                Arrays.asList(
                        step("一键发起「深度数据核验报告」",
                                "在步骤 04 顶部「1. 深度数据核验报告」区点击一键核验，自动对比全部目标表的「行数核对 / 数值求和 / 极值空值 / 抽样比对」",
                                "顶部汇总「深度核验通过项」与「核验差异项」，支持按目标表/核验列搜索定位差异"),
                        step("使用「分桶指纹二分核对 (Bucket Verify)」秒级定位百万行差异主键",
                                "对存在差异的目标表点击「分桶核对」打开抽屉 → 选择初始桶数（8 / 16 / 32 / 64 桶）发起全下推库内指纹核对",
                                "系统自动将指纹一致的分桶剪枝，仅对异常分桶执行「二分拆区」直达「叶子逐行比对」，精准标出「目标缺失 / 字段篡改不一致 / 目标多余行」，并支持在线一键修复"),
                        step("使用「单条数据 X 光 (Row X-Ray)」追踪任意主键全链路变换",
                                "点击工作台右上角「单条数据 X 光」（或从脏数据/分桶差异行一键联动打开）→ 选择「目标表/映射任务」→ 选「按老表主键查」或「按新表主键查」→ 输入主键值（可选填非主键索引列）",
                                "毫秒级展示：源库原始值 → 清洗/字典/公式理论推导值 → 新库实际落库值 三方逐列 Diff，一眼看清差异产生在哪一步")
                ),
                Arrays.asList(
                        "MCP 工具 mig_query_runtime_and_audit 已开放只读 scope=\"rowXRay\" 与 scope=\"bucketVerify\"（仅核对与二分定位，严禁触发真实修复写库）。"
                ),
                Arrays.asList("mig_query_runtime_and_audit")
        ));

        // ==================== 13. tuning_and_ops ====================
        list.add(new PlaybookGuide(
                "ops_engine_tuning_presets",
                "tuning_and_ops",
                "引擎性能调优（4 套一键预设含 8C32G 独享极限模式、查表预热参数与 JVM 建议）",
                "需要根据当前部署机器规格（笔记本 / 普通内网机 / SSH 弱网 / 8核32G 独享服务器）调整并发分片、批量大小、L1/L2 维表预热阈值与连接池参数时使用。",
                "左侧菜单「引擎性能调优」",
                Arrays.asList("性能调优", "预设", "8C32G", "独享极限模式", "并发分片", "预热", "MapDB", "JVM", "batchSize", "fetchSize", "SSH限流"),
                Arrays.asList(
                        step("一键套用 4 套内置场景预设",
                                "页面顶部 4 张预设卡片：「生产均衡最优（默认）」「同机房内网极速模式」「公网 / SSH 隧道稳健模式」「8C32G 独享服务器极限模式」",
                                "点击预设卡片即可填充参数；若当前 JVM 堆内存 < 8GB 却选了「8C32G 独享服务器极限模式」，页面会自动弹出低内存护栏提示并给出一键回退选项"),
                        step("按 5 大分类微调细节参数",
                                "左侧分组切换：「并发与分片调度」「流水线与批处理」「查表与预热加速（L1 内存/L2 堆外 MapDB/批量 IN）」「加速特性开关（6 项）」「连接池与超时」",
                                "「加速特性开关」含：双缓冲异步写、投影下推列裁剪、查老库主键自动下推 LEFT JOIN、openGauss 异步提交、高速 UPSERT、客户端非空前置拦截"),
                        step("预览差异、热保存并复制推荐 JVM 启动命令",
                                "底部悬浮条实时显示本次修改项数量与 Diff 明细，点击保存立即热生效（无需重启进程；无运行中批次时自动重建连接池）",
                                "页面下方还提供「Linux 8C32G（-Xms8g -Xmx16g）」与「Windows 本机（-Xms1g -Xmx4g）」一键复制推荐 JVM 启动命令")
                ),
                Arrays.asList(
                        "若当前有正在运行的迁移批次，保存连接池参数后不会打断运行中批次，将在下一次新建连接池时生效。",
                        "切勿在 2GB/4GB 堆内存环境硬拉 L1 内存预热到 50 万行 + 96 连接池，易引发 Full GC 或 OOM。"
                ),
                Arrays.asList("mig_query_platform")
        ));

        list.add(new PlaybookGuide(
                "ops_metastore_switch_ddl_backup",
                "tuning_and_ops",
                "系统存储库热切换、PART 1/PART 2 建表升级 DDL 导出与核心配置自动备份/挑拣恢复",
                "要把平台自身元数据从本地 H2 切换到外部 DM8/openGauss/PostgreSQL/MySQL/Oracle、向 DBA 提供建表/升级脚本，或误删配置后从独立库外快照挑拣恢复时使用。",
                "左侧菜单「系统存储库配置」→ 左侧 5 个子页签（运行概览与健康 / 自动备份与恢复 / 切换/迁移存储库 / MIGZYZ_* 系统表 / DBA 建表与升级 SQL）",
                Arrays.asList("存储库", "管控库", "热切换", "H2", "MIGZYZ", "PART 1", "PART 2", "升级SQL", "自动备份", "挑拣恢复", "防删库"),
                Arrays.asList(
                        step("导出 DBA 建表与增量升级脚本（PART 1 / PART 2）",
                                "切到「DBA 建表与升级 SQL」页签 → 选择目标数据库方言（DM8 / openGauss / PostgreSQL / MySQL / Oracle / H2）与 Schema → 点复制或下载 .sql",
                                "脚本严格分为 PART 1（V1 基线 15 表，供全新空库首次初始化）与 PART 2（V2+ 增量 ALTER/索引，供已有老库无损原地升级，100% 保留存量数据）"),
                        step("在线热切换系统存储库并无损迁移存量配置",
                                "切到「切换 / 迁移存储库」页签 → 可直接「从已有数据源复用」或手填外部库参数（支持 JDBC URL 双向同步）→ 先点「测试连通」→ 按需勾「迁移存量数据」→ 点执行切换",
                                "系统自动建表、逐表核验迁移行数后在线热切换，原库数据不会被删除；慎开「迁移前先清空覆盖」"),
                        step("配置库外自动备份与单表/单项目挑拣恢复",
                                "切到「自动备份与恢复」页签 → 开启「定时自动备份（推荐 30 分钟）」与「变更即时补备（30s 防抖）」，可设滚动保留份数（默认 100）与异盘备份目录，点「立即备份」或「上传离线备份」",
                                "点击任意快照行的「预览与恢复」→ 选「挑拣安全合并恢复（推荐）」(SELECTIVE) 勾选单个项目或单张表映射安全恢复，或选「全量核心恢复（删库救急）」(FULL) 输入 RESTORE 重建核心 9 表；恢复前自动生成 PRE_RESTORE 保护快照")
                ),
                Arrays.asList(
                        "核心备份以 GZIP 压缩 JSON 独立落盘在库外（默认 ./data/backups），即使管控库被误删也能 100% 恢复。",
                        "跨机器恢复数据源密码时，请把原机器的 ./data/.secret.key 一并拷贝过去，否则需在恢复后重新填入数据源密码。"
                ),
                Arrays.asList("mig_query_platform")
        ));

        // ==================== 14. troubleshooting ====================
        list.add(new PlaybookGuide(
                "trouble_data_and_expr",
                "troubleshooting",
                "常见数据与公式报错速查（超长 DATA_TOO_LONG / 非空 NOT_NULL / $tgt 循环 / 分流跳号 / ORA-00942）",
                "试跑或正式迁移遇到字段超长、非空约束失败、联动循环依赖、1 拆多表序列表跳号，或自定义 SQL 报表不存在/列数不一致时快速定位修复。",
                "映射编辑器校验气泡 / Dry-Run 抽屉 / 步骤 04 脏数据聚类 / 步骤 01 Chaos Scan",
                Arrays.asList("报错", "修错", "报错怎么修", "排错", "失败", "DATA_TOO_LONG", "超长", "NOT_NULL", "非空", "循环依赖", "跳号", "ORA-00942", "ORA-01789", "报错排查", "nil"),
                Arrays.asList(
                        step("超长报错（DATA_TOO_LONG / value too long）",
                                "先在 Step 01 打开「全库极值雷区体检 (Chaos Scan)」或在编辑器点源列「列数据画像雷达」查实测最大字节/字符数",
                                "优先点「扩容 DDL」生成目标方言 ALTER COLUMN SQL 交 DBA 扩列；仅确认可丢弃尾部字符时，在映射行将超长策略改为「超长自动截断 (TRUNCATE)」或做批量列补丁"),
                        step("非空报错（NOT_NULL / violates not-null constraint）",
                                "在映射编辑器顶部点校验气泡一键补齐缺失必填列；对源值含 NULL 的列，在表格「清洗规则」选「空值按类型兜底 (NULL_TO_DEFAULT)」或填「空值兜底默认值」",
                                "公式写法可用 ifBlank(t0.COL, '默认') 或 coalesce(t0.COL, '0')"),
                        step("$tgt 循环依赖或作用域报错",
                                "检查目标列公式：确认没有 A 依赖 $tgt.B 同时 B 依赖 $tgt.A，且没有把 $tgt. 写进公共变量 ($ctx)、条件写入 (routeCondition) 或主表对照 (idMappingOutput)",
                                "如果条件写入需要用到判断值，请先改引用老表字段 t0.COL 或公共变量 $ctx.var"),
                        step("1 拆多表条件分流导致业务序列表/自增跳号",
                                "检查公共变量 $ctx 中的 tableSeq()/seqNext() 表达式：不要直接无条件调用 tableSeq('ORD')",
                                "改为带分流守卫的表达式：ifElse(分流条件, tableSeq('ORD'), nil)，或直接用 SmartSourcePicker 的 1 拆多表快捷共用自动生成防跳号守卫"),
                        step("自定义 SQL 报 ORA-00942（表不存在）或 ORA-01789（UNION 列数不一致）",
                                "ORA-00942：表名前补全 Schema（如 OLD_SCHEMA.T_ORDER）或确认来源库账号具备 SELECT 权限；ORA-01789：确认 UNION 各分支 SELECT 列数与别名完全一致",
                                "注意 CUSTOM_SQL 与 UNION 模式的字段映射 sourceCol 必须写纯输出别名（不要加 t0. 前缀）；先点老表区「预览前 10 行」实测")
                ),
                Arrays.asList(
                        "Aviator 表达式判空必须写 != nil（不能写 SQL 的 IS NOT NULL），逻辑与/或写 && / ||（不能写 AND / OR），字符串用单引号。"
                ),
                Arrays.asList("mig_design_and_dryrun", "mig_query_runtime_and_audit")
        ));

        list.add(new PlaybookGuide(
                "trouble_perf_and_pool",
                "troubleshooting",
                "性能慢与连接池故障排查（查库 N+1 慢、SSH 超时、连接池打满与增量水位线重置）",
                "迁移速度慢、含查库公式的表耗时久、公网 SSH 隧道频繁建连超时、连接池报错排队，或增量任务需要回退重跑全量数据时使用。",
                "左下角连接池监控抽屉 / 左侧菜单「引擎性能调优」 / 工作台右上角「增量水位线」",
                Arrays.asList("慢", "性能", "查库慢", "N+1", "卡死", "挂起", "连接池打满", "超时", "SSH超时", "水位线", "重跑全量", "重启", "预热"),
                Arrays.asList(
                        step("查新库/查老库表速度慢（疑似逐行 N+1 查库）",
                                "1) 主外键还原务必改用「关联主表ID (idLookup)」；2) 同表查多列务必用 SmartSourcePicker 顶部「同表查询复用」合并为一次 targetRow/sourceRow；3) 核对「引擎性能调优 → 查表与预热加速」",
                                "确保「查老库主键自动下推 LEFT JOIN」已开启，且被查静态维表行数落在 L1 内存预热（默认 5 万）或 L2 堆外 MapDB 预热（默认 150 万）阈值内；8C32G 服务器可一键切极限模式拉到 50 万 / 500 万"),
                        step("公网或 SSH 隧道频繁超时/断连",
                                "前往左侧菜单「引擎性能调优」一键切换「公网 / SSH 隧道稳健模式」并保存",
                                "自动将 SSH 隧道并发收紧至 6 分片、预热 6 个空闲连接、建连超时拉长至 60s，并保持投影下推列裁剪开启"),
                        step("连接池打满或连接泄漏排查",
                                "点击左下角引擎状态卡打开「数据库连接池监控」抽屉，查看哪个数据源排队线程 > 0 或活跃打满",
                                "按公式「maxPoolSize ≥ 全局最大并行分片 × 2 + 2」在「引擎性能调优 → 连接池与超时」调大连接池上限；异常残留池可点「释放」重建"),
                        step("增量同步任务想重置断点重跑全量",
                                "点击批次工作台右上角「增量水位线」按钮打开管理抽屉 → 找到对应任务行点击「重置」并确认",
                                "重置后会清空当前已记录的水位线，下次执行将重新按初始水位或全量拉取（配合 UPSERT 写入可安全幂等重跑）")
                ),
                Arrays.asList(
                        "含大 CLOB/BLOB 字段的表，引擎会自动把 fetchSize 与 batchSize 收敛至 ≤500 且合并提交固定为 1 以保护堆内存，属于正常保护机制。"
                ),
                Arrays.asList("mig_query_platform", "mig_query_runtime_and_audit")
        ));

        return list;
    }

    private static final class ScoredGuide {
        final PlaybookGuide guide;
        final int score;

        ScoredGuide(PlaybookGuide guide, int score) {
            this.guide = guide;
            this.score = score;
        }
    }

    private static final class StepSpec {
        final String action;
        final String uiControl;
        final String inputExample;

        StepSpec(String action, String uiControl, String inputExample) {
            this.action = action;
            this.uiControl = uiControl;
            this.inputExample = inputExample;
        }

        Map<String, Object> toMap() {
            Map<String, Object> m = new LinkedHashMap<String, Object>();
            m.put("action", action);
            m.put("uiControl", uiControl);
            m.put("inputExample", inputExample);
            return m;
        }
    }

    private static final class PlaybookGuide {
        final String id;
        final String topic;
        final String title;
        final String whenToUse;
        final String entryPath;
        final List<String> aliases;
        final List<StepSpec> steps;
        final List<String> pitfalls;
        final List<String> relatedMcpTools;

        final String idLower;
        final String titleLower;
        final String titleNoSpace;
        final String aliasesLower;
        final String aliasesNoSpace;
        final String whenLower;
        final String entryLower;
        final String stepsLower;
        final String stepsNoSpace;
        final String pitfallsLower;
        final String toolsLower;

        PlaybookGuide(String id, String topic, String title, String whenToUse, String entryPath,
                      List<String> aliases, List<StepSpec> steps, List<String> pitfalls,
                      List<String> relatedMcpTools) {
            this.id = id;
            this.topic = topic;
            this.title = title;
            this.whenToUse = whenToUse;
            this.entryPath = entryPath;
            this.aliases = aliases;
            this.steps = steps;
            this.pitfalls = pitfalls;
            this.relatedMcpTools = relatedMcpTools;

            this.idLower = id.toLowerCase(Locale.ROOT);
            this.titleLower = title.toLowerCase(Locale.ROOT);
            this.titleNoSpace = stripSpaces(this.titleLower);
            this.aliasesLower = joinLower(aliases);
            this.aliasesNoSpace = stripSpaces(this.aliasesLower);
            this.whenLower = whenToUse.toLowerCase(Locale.ROOT);
            this.entryLower = entryPath.toLowerCase(Locale.ROOT);
            StringBuilder sb = new StringBuilder();
            for (StepSpec s : steps) {
                sb.append(' ').append(s.action).append(' ').append(s.uiControl).append(' ').append(s.inputExample);
            }
            this.stepsLower = sb.toString().toLowerCase(Locale.ROOT);
            this.stepsNoSpace = stripSpaces(this.stepsLower);
            this.pitfallsLower = joinLower(pitfalls);
            this.toolsLower = joinLower(relatedMcpTools);
        }

        private static String joinLower(List<String> list) {
            StringBuilder sb = new StringBuilder();
            for (String s : list) {
                sb.append(' ').append(s);
            }
            return sb.toString().toLowerCase(Locale.ROOT);
        }

        Map<String, Object> toMap() {
            Map<String, Object> m = new LinkedHashMap<String, Object>();
            m.put("id", id);
            m.put("topic", topic);
            m.put("title", title);
            m.put("whenToUse", whenToUse);
            m.put("entryPath", entryPath);
            List<Map<String, Object>> stepList = new ArrayList<Map<String, Object>>(steps.size());
            for (StepSpec s : steps) {
                stepList.add(s.toMap());
            }
            m.put("steps", stepList);
            m.put("pitfalls", pitfalls);
            m.put("relatedMcpTools", relatedMcpTools);
            return m;
        }
    }
}
