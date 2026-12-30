/* =========================================================================
   DB Migrator · 镜盒聚焦交互演示引擎（Camera Spotlight + Live iframe + 双屏遥控）
   纯原生 JS · 零外部依赖 · 支持 file:// 双击离线运行
   ========================================================================= */
(function () {
  const STAGE_W = 1440;
  const STAGE_H = 810;
  const LIVE_ORIGIN = 'http://127.0.0.1:8899';

  const deckStage = document.getElementById('deckStage');
  const slides = Array.from(document.querySelectorAll('.slide'));
  const total = slides.length;

  const pageBadge = document.getElementById('pageBadge');
  const chapterBadge = document.getElementById('chapterBadge');
  const stepBadge = document.getElementById('stepBadge');
  const progressFill = document.getElementById('progressFill');
  const notesDrawer = document.getElementById('notesDrawer');
  const notesText = document.getElementById('notesText');
  const overviewModal = document.getElementById('overviewModal');
  const overviewGrid = document.getElementById('overviewGrid');

  let current = 0;
  let activePerfTab = 'bench';
  let presenterWin = null;
  let syncChannel = null;
  let mainMsgSeq = 0;
  try { syncChannel = new BroadcastChannel('db-migrator-demo-sync'); } catch (_) {}

  /* -----------------------------------------------------------------------
     1. 11 个真系统镜盒聚焦剧本配置（精确 1440x900 百分比坐标 + 真实示例）
     ----------------------------------------------------------------------- */
  const SPOTLIGHT_CONFIGS = {
    'workflow-map': {
      liveUrl: `${LIVE_ORIGIN}/projects/2137726957540990978/workspace?tab=dag`,
      urlLabel: '127.0.0.1:8899/projects/DEMO_LEGACY_TO_MODERN/workspace',
      tip: '点击画面中的 <strong>数字热点</strong> 或右侧卡片，随时自由切换聚焦镜头；按 <strong>L</strong> 直接在窗口内实操真系统。',
      steps: [
        {
          img: 'images/01-overview.png',
          rect: [18.0, 22.0, 80.8, 66.0],
          zoom: 1.15,
          title: '全局总览大盘：多批次进度一眼掌控',
          desc: '领导和负责人打开首页，4 格 KPI 与进度条实时汇总所有迁移批次的完成率、写入行数与待修异常，点击右侧按钮一键穿透。',
          example: '演示批次已写 1,094 行 · 待修异常 3 条 · 一键跳「实时监控 / 修异常 / 去配置」',
          urlLabel: '127.0.0.1:8899/overview'
        },
        {
          img: 'images/02-workspace-overview.png',
          rect: [18.2, 22.2, 80.5, 11.2],
          zoom: 1.42,
          title: '一体化四步割接流水线（绝不迷路）',
          desc: '进入具体批次工作台后，全流程收拢为 01 准备体检 → 02 映射编排 → 03 实时监控 → 04 异常修复与核对，每步自带实时徽标提示。',
          example: '02 配置 (2/3 启用) → 03 监控 (最近成功) → 04 核验 (3 条异常)'
        },
        {
          img: 'images/02-workspace-overview.png',
          rect: [18.2, 12.8, 80.2, 9.2],
          zoom: 1.48,
          title: '顶部源/目标隔离条 + 专业兵器库',
          desc: '明确标识源库 Schema 与目标库 Schema，右侧直达「单条数据 X 光」「业务序列表」「增量水位线」三大高频利器。',
          example: '来源库 LEGACY (H2模拟Oracle) → 目标库 modern (H2模拟openGauss)'
        },
        {
          img: 'images/02-workspace-overview.png',
          rect: [18.2, 36.8, 80.6, 51.5],
          zoom: 1.24,
          title: '任务清单：波次、SQL、审阅标旗一屏聚合',
          desc: '任务表直接透出单表/M:N 模式、迁前/迁后清洗 SQL 计数、待确认/AI待核标旗与前置波次依赖，工具栏集成隐式外键、血缘 X-Ray 与 Excel 协同。',
          example: '波次 1：老客户合表纵拆三表 (744行) → 波次 2：老订单迁移 (350行)'
        }
      ]
    },

    'step1-precheck': {
      liveUrl: `${LIVE_ORIGIN}/projects/2137726957540990978/workspace?tab=prepare`,
      urlLabel: '127.0.0.1:8899/projects/DEMO_LEGACY_TO_MODERN/workspace?tab=prepare',
      tip: '强烈建议新项目 <strong>先做 Step 01 体检与 DDL 建表</strong>，把字符超长和类型差异消灭在开工前。',
      steps: [
        {
          img: 'images/03-step1-precheck.png',
          rect: null,
          zoom: 1.0,
          title: 'Step 01 准备全景：源库对接 + 迁前检查',
          desc: '左侧支持直连生产备库或导入离线备份文件；右侧汇总源表数、目标已建表数与风险体检入口，两步完成开局就绪。',
          example: '来源库表数 3 · 目标已建表 4 · 表结构风险 0'
        },
        {
          img: 'images/03-step1-precheck.png',
          rect: [52.2, 27.5, 46.6, 46.0],
          zoom: 1.52,
          title: '一键迁前检查 & 全库极值雷区体检',
          desc: '未写一行映射之前，即可自动扫描老库超长 UTF-8 字节、隐蔽空字符/控制符、主键缺失与类型不兼容，提前生成扩宽目标列建议。',
          example: '支持扫描 Oracle/DM8 UTF-8 BYTE 字节上限，告别跑一半报错截断'
        },
        {
          img: 'images/03b-ddl-drawer.png',
          rect: [21.8, 0.5, 77.8, 98.5],
          zoom: 1.18,
          title: '6×6 异构 DDL 建表抽屉：勾选即出 SQL',
          desc: '内置 Oracle / DM8 / openGauss / PG / MySQL / H2 跨方言类型精确转换矩阵，勾选源表实时生成目标库建表 DDL，支持同构透传与一键执行。',
          example: '已选中 OLD_CUSTOMER / OLD_CUSTOMER_EXT / OLD_ORDER → 3 张目标建表 DDL'
        }
      ]
    },

    'mapping-picker': {
      liveUrl: `${LIVE_ORIGIN}/projects/2137726957540990978/jobs/2137726957650042882/editor`,
      urlLabel: '127.0.0.1:8899/projects/.../jobs/JOB_CUSTOMER_MN/editor',
      tip: '点击字段的 <strong>老表来源列胶囊</strong> 即可唤起 7 大零代码拾取器，完全无需记忆函数语法。',
      steps: [
        {
          img: 'images/04-editor-main.png',
          rect: null,
          zoom: 1.0,
          title: '全屏宽表映射编辑器全景',
          desc: '采用虚拟滚动 + 路径级局部渲染，100–200+ 列超宽表丝滑编辑；左栏选源表策略、上方切换多目标表、中间配置字段规则。',
          example: '自动提示：最近执行产生 3 条脏数据，支持一键「载入脏数据样本调试」'
        },
        {
          img: 'images/04-editor-main.png',
          rect: [20.0, 31.0, 79.2, 46.5],
          zoom: 1.32,
          title: '语义胶囊 + 实时样例 & Flash Fill 魔术填充',
          desc: '每一行清晰呈现来源、映射方式（生成ID / 直连 / 字典翻译 / 公式）与清洗算子（TRIM / 去NUL）；最右侧毫秒级算出真实样例，双击期望结果可反推规则。',
          example: 'status 字段实时预览：A → ACTIVE（字典 CUST_STATUS）'
        },
        {
          img: 'images/04b-smart-picker.png',
          rect: [21.6, 17.5, 13.0, 62.0],
          zoom: 1.78,
          title: '7 大零代码来源模式（SmartSourcePicker）',
          desc: '点击任意来源列即可在 7 大高频场景间自由切换：老表字段、关联主表ID、查新库表、查老库表、联动本表字段 ($tgt)、自动生成ID、固定值/公式。',
          example: '自动生成ID 内置：业务序列表 tableSeq()（前缀+补零+回写）与有序 uuid7_32()'
        },
        {
          img: 'images/04b-smart-picker.png',
          rect: [34.5, 22.0, 44.5, 36.0],
          zoom: 1.62,
          title: '1 拆多一键共用 & 老列一键升级转换',
          desc: '针对 1 拆多表自动推荐「快捷共用表1主键」；选中任意老表字段，点一下即可升级为「转成主表新ID / 去新库查值 / 去老库查值 / 字典翻译」。',
          example: '点选即编译成标准可读 DSL，支持无损回显与二次可视化修改'
        }
      ]
    },

    'mn-explode': {
      liveUrl: `${LIVE_ORIGIN}/projects/2137726957540990978/jobs/2137726957650042882/editor`,
      urlLabel: '127.0.0.1:8899/projects/.../jobs/JOB_CUSTOMER_MN/editor',
      tip: '同一任务同时完成 <strong>JOIN 合表 + 条件分流 + 行炸裂</strong>，保证多目标表在同一事务批次内主键一致。',
      steps: [
        {
          img: 'images/04-editor-main.png',
          rect: [0.5, 5.2, 19.6, 61.0],
          zoom: 1.85,
          title: 'N:1 可视化多表 JOIN 合表来源',
          desc: '左侧选择「关联 (JOIN)」模式，主表 OLD_CUSTOMER (u) 与扩展表 OLD_CUSTOMER_EXT (ext) 可视化配置关联条件，自动区分多表重名列。',
          example: 'OLD_CUSTOMER u LEFT JOIN OLD_CUSTOMER_EXT ext ON u.CUST_ID = ext.CUST_ID'
        },
        {
          img: 'images/05-mn-explode-tab.png',
          rect: [20.2, 5.8, 52.0, 7.5],
          zoom: 1.9,
          title: '一源纵拆 3 张目标表（条件路由 + 行炸裂）',
          desc: '顶部页签清晰标识每张目标表的角色：表1 主表 account、表2 带「条件」过滤的 profile、表3 带「拆行」炸裂的 tag。',
          example: '1 拆 3 真实 JDBC 压测：5 万源行 → 15 万目标行，写入吞吐 76.9 万行/秒'
        },
        {
          img: 'images/05-mn-explode-tab.png',
          rect: [20.2, 33.5, 78.8, 22.5],
          zoom: 1.48,
          title: '跨表共用新主键 + 逗号字段行炸裂',
          desc: '子表 user_id 直接「共用主键 表1 sys_user_account.id」零孤儿外键；u.TAGS 经拆行生成多条 tag_name 记录，分流守卫使跳号从 19,999 归 0。',
          example: 'u.TAGS = "VIP,高净值" → 自动炸裂为 2 行，共用同一新主键 id'
        },
        {
          img: 'images/05b-visual-mapper.png',
          rect: [20.2, 18.0, 79.0, 80.5],
          zoom: 1.2,
          title: '全表贝塞尔连线 X-Ray 视图',
          desc: '右上角一键切换至「连线」视图：2 张源表到 3 张目标表的所有映射、清洗算子与字典标签一目了然，悬停即可隔离高亮单条链路。',
          example: '点击「智能自动连线」按列名、注释与映射记忆一键连好常规字段'
        }
      ]
    },

    'tgt-derive-sql': {
      liveUrl: `${LIVE_ORIGIN}/projects/2137726957540990978/jobs/2137727777695195137/editor`,
      urlLabel: '127.0.0.1:8899/projects/.../jobs/MCP_SIM128K_TEST_JOB/editor',
      tip: '<code>$tgt</code> 同表联动与双阶段清洗 SQL 均内置 <strong>静态安全检查 + 性能快路径</strong>，放心用于生产。',
      steps: [
        {
          img: 'images/06-tgt-derive.png',
          rect: [20.0, 17.0, 60.0, 66.0],
          zoom: 1.42,
          title: '同表字段联动推导（$tgt.<COL>）',
          desc: '专治「目标 B 列依赖刚算出来的目标 A 列按不同值有不同输出」：先选依赖目标列，自动 DAG 拓扑排序求值并实时拦截环依赖。',
          example: '支持作为「查新库/查老库」的查询条件，且同样享受 L1/L2 小表预热 0 库查询'
        },
        {
          img: 'images/06-tgt-derive.png',
          rect: [33.5, 42.5, 44.5, 31.0],
          zoom: 1.85,
          title: '4 种可视化推导模式 · 零脚本 600 万+/秒',
          desc: '内置「分支规则（12 种操作符）/ 字典翻译 / 直接复用叠加清洗 / 自由公式」4 种模式；80%+ 规则编译期下沉纯 Java 快路径，0 堆增量。',
          example: '分支规则支持一键从真实样本提取枚举，配完即见实时 A → B 预览条'
        },
        {
          img: 'images/06b-post-sql.png',
          rect: [21.5, 16.2, 77.2, 54.0],
          zoom: 1.32,
          title: '目标表双阶段清洗 SQL（Pre-SQL / Post-SQL）',
          desc: '每张目标表可配迁前清理与迁后汇总/订正 SQL，支持 ${targetSchema} / ${targetTable} / ${batchNo} 占位符，断点续跑自动跳过迁前清洗防误删。',
          example: '执行顺序：TRUNCATE(若开) → 迁前清洗 → 分片并发写入 → 迁后清洗'
        },
        {
          img: 'images/06b-post-sql.png',
          rect: [22.0, 67.5, 32.0, 11.5],
          zoom: 2.15,
          title: '语法预检 (EXPLAIN) + 独立事务单独试跑',
          desc: '上线前点击「语法预检」做静态安全与 EXPLAIN 校验（自动预警无 WHERE 全表风险），点击「立即单独试跑」验证影响行数。',
          example: '续跑判跳护栏微基准仅 70.7 ns/op（1,415 万次/秒），零调度开销'
        }
      ]
    },

    'dryrun-debug': {
      liveUrl: `${LIVE_ORIGIN}/projects/2137726957540990978/jobs/2137726957650042882/editor`,
      urlLabel: '127.0.0.1:8899/projects/.../jobs/JOB_CUSTOMER_MN/editor',
      tip: 'Dry-Run 内置 <strong>双向查库批量预取</strong>（提速 36–72×），200 行复杂规则点击即秒出结果。',
      steps: [
        {
          img: 'images/07-dryrun-top.png',
          rect: [26.8, 0.8, 72.6, 36.5],
          zoom: 1.45,
          title: '真实连库试写 · 事务强制 ROLLBACK 零脏库',
          desc: '顶部明确标示「事务沙盒已回滚·零落盘」。真实执行目标库 INSERT 验证所有约束，一旦检测到缺表/超长/类型冲突，点击异常项直接定位到对应字段行。',
          example: '支持 20 / 50 / 200 行真实样本压验，目标库数据 0 变动'
        },
        {
          img: 'images/07-dryrun-top.png',
          rect: [26.8, 37.5, 72.6, 56.5],
          zoom: 1.36,
          title: '自动列裁剪 SQL 透视 + 真实老库抽样',
          desc: '直观展示引擎基于 AST 自动裁剪后的最优查询 SQL（绝不 SELECT * 拖垮宽表 IO），下方列出 20 条真实老库原始数据（含空字符异常样本）。',
          example: '实测第 5 行：客户_5异常空字符测试（立即暴露脏字符待清洗）'
        },
        {
          img: 'images/07b-dryrun-target.png',
          rect: [26.8, 31.0, 72.6, 63.0],
          zoom: 1.38,
          title: '多目标表拟写入对比：变更值绿色微高亮',
          desc: '按 3 张目标表分别展示转换后的最终落盘结果，支持「仅看报错列 / 仅看变更列 / 定位到列」与导出 CSV，上线前心里 100% 有底。',
          example: 'sys_user_account (20行) · profile (18行·条件跳过2) · tag (40行) · status 绿标 ACTIVE/FROZEN'
        }
      ]
    },

    'dag-lineage': {
      liveUrl: `${LIVE_ORIGIN}/projects/2137726957540990978/workspace?tab=dag`,
      urlLabel: '127.0.0.1:8899/projects/DEMO_LEGACY_TO_MODERN/workspace?tab=dag',
      tip: '面向 50–300 张表大项目，推荐搭配 <strong>Excel 双向协同 + 脱敏表结构包 + 批量改配置 + 全项目批量体检</strong>。',
      steps: [
        {
          img: 'images/08-dag-canvas.png',
          rect: [8.5, 11.5, 90.5, 86.0],
          zoom: 1.16,
          title: 'ReactFlow DAG 拓扑编排画布',
          desc: '波次 1 到波次 2 依赖线一目了然，拖拽节点即可建依赖；支持「选中下游子树」「单独运行」与多选局部执行，不再牵一发动全身。',
          example: '波次 1（老客户合表纵拆三表）──前置→ 波次 2（老订单依赖客户新ID映射）'
        },
        {
          img: 'images/08-dag-canvas.png',
          rect: [46.0, 1.0, 52.5, 10.0],
          zoom: 1.85,
          title: '自动推演依赖 + 隐式外键嗅探 + 审阅标旗',
          desc: '老库没有物理外键也能通过「自动推演依赖 / 隐式外键」嗅探父子顺序；卡片透出迁前/迁后 SQL 与「待确认/AI待核」审阅标旗，方便团队评审追踪。',
          example: '全项目 Batch Lint 一键扫描环依赖、缺列、SQL 风险与 UPSERT 主键完整性'
        },
        {
          img: 'images/08b-lineage-drawer.png',
          rect: [4.5, 11.5, 70.0, 86.5],
          zoom: 1.32,
          title: '全链路三栏字段血缘 X-Ray（9ms 秒出）',
          desc: '三栏星图直观串联「源表 3 → 映射任务 2/3 → 目标表 4」，共 25 条字段血缘、11 条公式、2 条跨任务关联（idLookup:CUST_ID_MAP）清晰可见。',
          example: '同时自动追踪同表 $tgt 衍生血缘，支持导出完整血缘 CSV 交接文档'
        },
        {
          img: 'images/08b-lineage-drawer.png',
          rect: [74.5, 16.5, 25.0, 62.0],
          zoom: 1.75,
          title: '点击任意字段：隔离无关节点秒查影响面',
          desc: '业务变更老表某列或排查口径差异时，点击任意字段即自动淡出无关节点，精准透视上游来源、表达式、跨任务映射与所有下游受影响表。',
          example: '已自动识别 2 条跨任务血缘：前置依赖 + idLookup:CUST_ID_MAP'
        }
      ]
    },

    'step3-monitor': {
      liveUrl: `${LIVE_ORIGIN}/projects/2137726957540990978/workspace?tab=monitor`,
      urlLabel: '127.0.0.1:8899/projects/DEMO_LEGACY_TO_MODERN/workspace?tab=monitor',
      tip: '监控页基于 <strong>SSE 实时流</strong>，支持暂停/断点续跑、耗时瓶颈排序与失败任务原地按最新配置补跑。',
      steps: [
        {
          img: 'images/09-step3-monitor.png',
          rect: [27.0, 29.0, 71.5, 42.0],
          zoom: 1.36,
          title: 'SSE 实时指标大盘 + JVM 内存水位',
          desc: '实时推送已读老库行数、成功写入新库行数、失败待处理记录与当前迁移速度，同时展示批次总进度（2/2 100%）与 JVM 堆内存占用（199 / 3,072 MB）。',
          example: '读 546 行 → 因 1 拆 3 与行炸裂写入 1,094 行 · 失败 3 条已安全隔离'
        },
        {
          img: 'images/09-step3-monitor.png',
          rect: [27.0, 75.5, 71.5, 23.0],
          zoom: 1.48,
          title: '单任务吞吐、序列对齐状态与并行分片条',
          desc: '逐任务展示读写行数、均速（6,414/s）、目标库序列自动同步状态（SUCCESS）与 4 分片并行进度，点击可展开分片矩阵定位慢分片。',
          example: '右侧一键直跳该任务的「映射编辑器」，改完即回监控页原地重跑'
        },
        {
          img: 'images/09-step3-monitor.png',
          rect: [5.8, 29.0, 21.0, 35.0],
          zoom: 1.9,
          title: '执行历史留痕 & 失败任务按最新配置原地补跑',
          desc: '每次执行生成独立批次号（B20261229094648_0001_865F）。单任务报错熔断后，修改映射规则可直接按最新配置原地重跑（可选级联下游子树）。',
          example: '右上角一键直达「失败记录 (3) & 核对」，无缝衔接到 Step 04 闭环'
        }
      ]
    },

    'step4-verify-xray': {
      liveUrl: `${LIVE_ORIGIN}/projects/2137726957540990978/workspace?tab=verify`,
      urlLabel: '127.0.0.1:8899/projects/DEMO_LEGACY_TO_MODERN/workspace?tab=verify',
      tip: '脏数据绝不静默丢弃（支持 JSONL 溢写），配合 <strong>分桶指纹二分核对 + 单行 X 光</strong> 实现 100% 验收闭环。',
      steps: [
        {
          img: 'images/10a-dirty-rows.png',
          rect: [5.8, 12.5, 92.8, 30.5],
          zoom: 1.32,
          title: '一键深度核验 & 4000 万级异步逐行精校',
          desc: '一键整合 L1 行数、L2 数值汇总、L3 抽样与分桶指纹二分核对；超大表支持异步双指针流式精校，默认「迁移优先自动暂停让路」，绝不抢占业务窗口。',
          example: '核验完成后支持一键导出 HTML / CSV 正式验收报告交付甲方'
        },
        {
          img: 'images/10a-dirty-rows.png',
          rect: [5.8, 43.5, 92.8, 48.0],
          zoom: 1.28,
          title: '脏数据聚类修复台：重算重放 & 批量补丁',
          desc: '自动按「目标表 · 错误类型」聚合（如 sys_user_account · LENGTH_EXCEED · 3/3），精准指出出错字段；支持改完映射后「按最新规则重算重放」或「批量列补丁重放」。',
          example: 'PK 10088 / 10017 / 10145 三条超长记录可一键点「改映射」或单行闪电修复'
        },
        {
          img: 'images/10b-row-xray.png',
          rect: [18.0, 0.5, 81.5, 43.0],
          zoom: 1.38,
          title: '单条数据 X 光追踪：16ms O(1) 主键穿透',
          desc: '输入任意老表或新表主键（如 10001），16ms 秒级穿透 IdMap 映射（10001 → 2001），零写库副作用还原源库原值、转换规则与目标实盘状态。',
          example: 'OLD_CUSTOMER(CUST_ID=10001) → IdMap[CUST_ID_MAP] → sys_user_account(id=2001)'
        },
        {
          img: 'images/10b-row-xray.png',
          rect: [18.0, 44.0, 81.5, 55.0],
          zoom: 1.36,
          title: '逐字段转换轨迹 vs 新库实盘 Diff',
          desc: '6 列转换流水线清晰对比：原始值 → TRIM / STRIP_NUL / DICT(A→ACTIVE) / NOW() → 理论写入值 vs 实际落盘值，任何业务核对争议一照即清。',
          example: '支持筛选「仅差异 / 含变换」，业务验收透明度拉满'
        }
      ]
    },

    'perf-tuning': {
      liveUrl: `${LIVE_ORIGIN}/engine-tuning`,
      urlLabel: '127.0.0.1:8899/engine-tuning',
      tip: '调整并发、分片与预热阈值 <strong>保存即热生效，无需重启服务</strong>，左侧实时估算连接数与背压内存水位。',
      steps: [
        {
          img: 'images/11-engine-tuning.png',
          rect: [5.5, 16.5, 93.2, 26.5],
          zoom: 1.34,
          title: '4 套实战性能预设一键切换',
          desc: '覆盖生产均衡、同机房内网极速、公网 SSH 稳健，以及专为 8 核 32G 独享服务器打造的「8C32G 独享服务器极限模式」。',
          example: '8C32G 极限模式：8 任务 · 32 分片 · 96 连接池 · L1 50 万 / L2 500 万堆外预热'
        },
        {
          img: 'images/11-engine-tuning.png',
          rect: [5.5, 72.0, 22.0, 26.5],
          zoom: 1.95,
          title: '实时资源水位估算护栏',
          desc: '修改参数时左下角即时计算峰值连接数（~34 / 40）、单事务提交窗口（20,000 行）、背压缓冲内存（~110 MB）与 SSH 隧道防超时阈值。',
          example: '避免参数拍脑袋调太大压垮数据库或触发 OOM'
        },
        {
          img: 'images/11-engine-tuning.png',
          rect: [27.5, 43.0, 71.0, 55.5],
          zoom: 1.36,
          title: '分模块精细调优：热生效免重启',
          desc: '支持按并发分片、流水线批处理、查表预热加速、6 大加速开关与连接池超时 5 组微调，保存后立即生效于后续批次。',
          example: '配套 start-8c32g.sh 一键锁定 16G 堆 + 16G OS Page Cache 加速堆外 MapDB'
        }
      ]
    },

    'enterprise-ops': {
      liveUrl: `${LIVE_ORIGIN}/storage-settings`,
      urlLabel: '127.0.0.1:8899/storage-settings',
      tip: '点击上方按钮可切入真实 <strong>系统存储库配置页</strong>，导出 V1 基线 + V2+ 增量 DBA 建表脚本。',
      steps: [
        {
          img: 'images/12-datasources.png',
          rect: [5.5, 41.0, 93.2, 52.0],
          zoom: 1.24,
          title: '数据源用途硬隔离 + SSH 跳板机隧道',
          desc: '严格区分「来源库 / 目标库 / 通用库」，目标库下拉绝不出现来源库，系统层杜绝误写老库；原生支持 SSH 隧道、AES-GCM 加密与 ./drivers 驱动热加载。',
          example: '同时连接本地 H2 沙盒、云端 DM8 与经 SSH 隧道接入的 openGauss',
          urlLabel: '127.0.0.1:8899/datasources'
        },
        {
          img: 'images/12b-storage-settings.png',
          rect: [24.2, 22.0, 74.5, 36.5],
          zoom: 1.38,
          title: '管控库零停机热切换（18 张 MIGZYZ_* 表）',
          desc: '默认内嵌 H2 开箱即用；生产环境点击「切换/迁移存储库」，可一键将全部元数据热迁移至外部 DM8 / openGauss / PG / MySQL / Oracle，零停机切换。',
          example: '当前 18/18 张系统表就绪 · 556 条管控元数据 · 引导配置 ./data/meta-store.json'
        },
        {
          img: 'images/12b-storage-settings.png',
          rect: [62.0, 23.0, 35.5, 11.5],
          zoom: 1.95,
          title: '两段式 DBA 建表与无损增量升级 SQL',
          desc: '严格遵循「PART 1 V1 基线建表 + PART 2 V2+ 增量变更」两段导出，全新库全量执行，老环境原地升级只跑 PART 2，100% 保留存量配置。',
          example: '绝不 DROP/TRUNCATE 老表，启动自动幂等探测列与索引'
        },
        {
          img: 'images/12b-storage-settings.png',
          rect: [5.5, 22.0, 18.5, 34.0],
          zoom: 1.9,
          title: '自动配置备份与挑拣恢复（滚动 100 份）',
          desc: '核心配置定时与变更自动压缩备份（图中已留存 20/100 份），误改映射或环境迁移时可一键全量恢复或挑拣单任务恢复。',
          example: '支持 Dev → Test → Prod 一键克隆批次并自动重映射数据源与 Schema'
        }
      ]
    },

    'mcp-ai': {
      liveUrl: `${LIVE_ORIGIN}/mcp-hub`,
      urlLabel: '127.0.0.1:8899/mcp-hub',
      tip: '新同事不会配复杂规则时，直接问接入 MCP 的 AI 助手，它会调用 <strong>mig_query_ui_guide</strong> 给出精确点击路径！',
      steps: [
        {
          img: 'images/13-mcp-hub.png',
          rect: [5.5, 21.5, 93.2, 41.5],
          zoom: 1.28,
          title: '12 高内聚工具 + 0 删除 / 0 执行安全防线',
          desc: '面向内网 128k 大模型深度压缩（24K 护栏），严守「不删数据、不直接触发真实迁移/写库」安全底线，所有受控配置写全部自动留快照与审计日志。',
          example: '7 个只读问答/诊断工具 + 5 个受控配置写工具 · 支持内网免密或 Bearer Token'
        },
        {
          img: 'images/13-mcp-hub.png',
          rect: [44.5, 64.0, 54.0, 35.0],
          zoom: 1.52,
          title: '30 秒一键接入 IDEA / Claude / Cursor / Antigravity',
          desc: '原生支持 Streamable HTTP (/mcp) 与 Legacy SSE 双协议，提供标准视图与纯只读视图，复制 JSON 模板粘贴即连。',
          example: 'POST http://127.0.0.1:8899/mcp · 支持页面直接切换启停与在线试调'
        },
        {
          img: 'images/13b-mcp-tools.png',
          rect: [5.5, 38.0, 93.2, 34.0],
          zoom: 1.28,
          title: '明星工具：界面操作向导 + 辅助设计 Dry-Run',
          desc: '内置 mig_query_ui_guide 回答“某个功能点哪、怎么配”；mig_design_and_dryrun 聚合 15 项只读诊断（智能匹配/DDL/极值体检/隐式外键/公式沙盒/Dry-Run）。',
          example: '问 AI：“1 拆多共享主键防跳号怎么配？”→ 精准返回「菜单→按钮→弹窗→填什么」'
        }
      ]
    }
  };

  /* -----------------------------------------------------------------------
     2. 动态挂载所有 Spotlight 镜盒舞台 + Live iframe 层
     ----------------------------------------------------------------------- */
  const spotlightControllers = {};

  function buildSpotlightTheater(slideId, mountEl) {
    const cfg = SPOTLIGHT_CONFIGS[slideId];
    if (!cfg || !mountEl) return;

    const maskId = `sp-mask-${slideId}`;
    const frameId = `sp-frame-${slideId}`;

    mountEl.innerHTML = `
      <div class="theater-grid">
        <div class="camera-frame" id="${frameId}">
          <div class="camera-chrome">
            <div class="chrome-dots"><span></span><span></span><span></span></div>
            <div class="chrome-url">
              <span class="chrome-url-text js-url-text">${cfg.urlLabel}</span>
              <span class="chrome-mode-tag js-mode-tag">聚焦镜盒</span>
            </div>
            <div class="chrome-right">
              <button class="chrome-mini-btn js-reset-cam" type="button" title="重置全景视图">全景</button>
              <button class="chrome-mini-btn live-btn js-live-btn" type="button" title="在当前窗口内切入真实 8899 页面实操 (快捷键 L)">⚡ 真系统实操</button>
              <a class="chrome-mini-btn" href="${cfg.liveUrl}" target="_blank" rel="noopener" title="新标签页打开真实页面">↗</a>
            </div>
          </div>

          <div class="camera-viewport">
            <div class="camera-world js-world">
              <img class="camera-img js-img" src="${cfg.steps[0].img}" alt="${slideId}" />
              <svg class="spotlight-mask-svg js-mask-svg" viewBox="0 0 100 100" preserveAspectRatio="none">
                <defs>
                  <mask id="${maskId}">
                    <rect x="0" y="0" width="100" height="100" fill="white"></rect>
                    <rect class="js-cutout" x="0" y="0" width="100" height="100" rx="0.9" ry="1.4" fill="black"></rect>
                  </mask>
                </defs>
                <rect x="0" y="0" width="100" height="100" fill="rgba(15, 23, 42, 0.56)" mask="url(#${maskId})"></rect>
              </svg>
              <div class="spotlight-ring js-ring"></div>
              <div class="hotspots-layer js-hotspots"></div>
            </div>

            <div class="camera-hud js-hud">
              <span class="camera-hud-label js-hud-label">镜头 1 / ${cfg.steps.length}</span>
              <span class="camera-hud-zoom js-hud-zoom">1.00×</span>
            </div>

            <div class="live-iframe-layer js-live-layer">
              <div class="live-iframe-banner">
                <span>🟢 正在窗口内实时操作本机真系统（${cfg.liveUrl}）· 若离线打开未启动服务请切回聚焦模式</span>
                <button class="chrome-mini-btn js-exit-live" type="button">✕ 返回聚焦演示</button>
              </div>
              <div class="live-iframe-wrap">
                <iframe class="live-iframe-el js-iframe" data-src="${cfg.liveUrl}" title="DB Migrator Live"></iframe>
              </div>
            </div>
          </div>
        </div>

        <div class="story-rail">
          <div class="story-steps-list js-steps-list"></div>
          <div class="rail-footer-card">
            <div class="rail-tip-text">${cfg.tip}</div>
            <div class="rail-step-nav">
              <button class="rail-nav-btn js-step-prev" type="button" title="上一镜头">‹</button>
              <button class="rail-nav-btn js-step-next" type="button" title="下一镜头">›</button>
            </div>
          </div>
        </div>
      </div>
    `;

    const frameEl = mountEl.querySelector('.camera-frame');
    const worldEl = mountEl.querySelector('.js-world');
    const imgEl = mountEl.querySelector('.js-img');
    const maskSvg = mountEl.querySelector('.js-mask-svg');
    const cutoutRect = mountEl.querySelector('.js-cutout');
    const ringEl = mountEl.querySelector('.js-ring');
    const hotspotsEl = mountEl.querySelector('.js-hotspots');
    const hudLabel = mountEl.querySelector('.js-hud-label');
    const hudZoom = mountEl.querySelector('.js-hud-zoom');
    const urlText = mountEl.querySelector('.js-url-text');
    const modeTag = mountEl.querySelector('.js-mode-tag');
    const stepsListEl = mountEl.querySelector('.js-steps-list');
    const iframeEl = mountEl.querySelector('.js-iframe');
    const liveBtnInner = mountEl.querySelector('.js-live-btn');
    const exitLiveBtn = mountEl.querySelector('.js-exit-live');
    const resetCamBtn = mountEl.querySelector('.js-reset-cam');
    const headerLiveBtn = document.querySelector(`.js-slide-live-btn[data-target="${slideId}"]`);

    // 渲染右侧镜头脚本卡片
    cfg.steps.forEach((st, idx) => {
      const card = document.createElement('div');
      card.className = 'step-card' + (idx === 0 ? ' active' : '');
      card.innerHTML = `
        <div class="step-card-head">
          <span class="step-num">${idx + 1}</span>
          <span class="step-title">${st.title}</span>
          <span class="step-zoom-tag">${st.zoom > 1.02 ? st.zoom.toFixed(1) + '×' : '全景'}</span>
        </div>
        <div class="step-detail">
          <div class="step-desc">${st.desc}</div>
          ${st.example ? `<div class="step-example"><span class="step-example-label">真实系统示例</span>${st.example}</div>` : ''}
        </div>
      `;
      card.addEventListener('click', () => {
        if (controller.isLive) controller.setLive(false);
        controller.goStep(idx);
      });
      stepsListEl.appendChild(card);
    });

    const stepCards = Array.from(stepsListEl.children);
    let activeStepIdx = 0;
    let isOverviewOverride = false;

    function renderHotspots(currentImg) {
      hotspotsEl.innerHTML = '';
      cfg.steps.forEach((st, idx) => {
        if (st.img !== currentImg || !st.rect) return;
        const [rx, ry, rw, rh] = st.rect;
        const pin = document.createElement('button');
        pin.type = 'button';
        pin.className = 'hotspot-pin' + (idx === activeStepIdx && !isOverviewOverride ? ' is-active' : '');
        pin.textContent = String(idx + 1);
        pin.title = `镜头 ${idx + 1}：${st.title}`;
        const px = Math.min(96, Math.max(4, rx + rw - 1.2));
        const py = Math.min(95, Math.max(5, ry + 2.0));
        pin.style.left = `${px}%`;
        pin.style.top = `${py}%`;
        pin.addEventListener('click', (e) => {
          e.stopPropagation();
          controller.goStep(idx);
        });
        hotspotsEl.appendChild(pin);
      });
    }

    function applyCamera(idx, forceOverview = false) {
      activeStepIdx = Math.max(0, Math.min(cfg.steps.length - 1, idx));
      isOverviewOverride = forceOverview;
      const st = cfg.steps[activeStepIdx];

      // 切换底层真系统图片
      if (imgEl.getAttribute('src') !== st.img) {
        imgEl.setAttribute('src', st.img);
      }

      urlText.textContent = st.urlLabel || cfg.urlLabel;

      let z = forceOverview ? 1 : (st.zoom || 1);
      let tx = 0;
      let ty = 0;

      if (!forceOverview && st.rect) {
        const [rx, ry, rw, rh] = st.rect;
        // 自动安全封顶变焦，确保高亮聚光灯区域 100% 完整展示在视口内零裁切
        const maxSafeZoom = Math.min(92 / Math.max(rw, 1), 90 / Math.max(rh, 1));
        z = Math.max(1, Math.min(z, maxSafeZoom));

        const cx = rx + rw / 2;
        const cy = ry + rh / 2;
        tx = 50 - cx * z;
        ty = 50 - cy * z;
        const minShift = 100 - 100 * z;
        tx = Math.max(minShift, Math.min(0, tx));
        ty = Math.max(minShift, Math.min(0, ty));

        cutoutRect.setAttribute('x', rx.toFixed(2));
        cutoutRect.setAttribute('y', ry.toFixed(2));
        cutoutRect.setAttribute('width', rw.toFixed(2));
        cutoutRect.setAttribute('height', rh.toFixed(2));
        maskSvg.classList.add('visible');

        ringEl.style.left = `${rx}%`;
        ringEl.style.top = `${ry}%`;
        ringEl.style.width = `${rw}%`;
        ringEl.style.height = `${rh}%`;
        ringEl.classList.add('visible');
      } else {
        maskSvg.classList.remove('visible');
        ringEl.classList.remove('visible');
      }

      worldEl.style.setProperty('--cam-zoom', String(z));
      worldEl.style.transform = `translate(${tx.toFixed(3)}%, ${ty.toFixed(3)}%) scale(${z})`;

      hudLabel.textContent = forceOverview
        ? `全景一览 · 镜头 ${activeStepIdx + 1} / ${cfg.steps.length}`
        : `镜头 ${activeStepIdx + 1} / ${cfg.steps.length} · ${st.title}`;
      hudZoom.textContent = `${z.toFixed(2)}×`;

      stepCards.forEach((c, i) => c.classList.toggle('active', i === activeStepIdx));
      renderHotspots(st.img);

      // 如果当前处于本页，同步底部徽标与演讲者控制台
      if (getActiveSlideId() === slideId) {
        updateStepBadge();
        syncToPresenter({ type: 'STEP_CHANGE', current, stepIndex: activeStepIdx, isLive: controller.isLive });
      }
    }

    const controller = {
      slideId,
      steps: cfg.steps,
      isLive: false,
      getStepIndex: () => activeStepIdx,
      goStep: (idx) => applyCamera(idx, false),
      resetOverview: () => applyCamera(activeStepIdx, true),
      nextStep: () => {
        if (activeStepIdx < cfg.steps.length - 1) {
          applyCamera(activeStepIdx + 1, false);
          return true;
        }
        return false;
      },
      prevStep: () => {
        if (activeStepIdx > 0) {
          applyCamera(activeStepIdx - 1, false);
          return true;
        }
        return false;
      },
      setLive: (enabled) => {
        controller.isLive = Boolean(enabled);
        frameEl.classList.toggle('live-active', controller.isLive);
        if (liveBtnInner) {
          liveBtnInner.classList.toggle('active', controller.isLive);
          liveBtnInner.textContent = controller.isLive ? '✕ 退出实操' : '⚡ 真系统实操';
        }
        if (headerLiveBtn) {
          headerLiveBtn.classList.toggle('is-live', controller.isLive);
          headerLiveBtn.innerHTML = controller.isLive
            ? '<span class="live-indicator"></span> 返回聚焦演示 (L)'
            : '<span class="live-indicator"></span> 切入真系统实操 (L)';
        }
        modeTag.textContent = controller.isLive ? '实时真系统 8899' : '聚焦镜盒';

        if (controller.isLive) {
          // 懒加载 iframe，避免打开幻灯片时一口气发起十几个请求
          if (!iframeEl.getAttribute('src')) {
            iframeEl.setAttribute('src', iframeEl.dataset.src);
          }
          // 若在 Slide 12 性能页点击顶部实操按钮，自动切到真系统视图
          if (slideId === 'perf-tuning') {
            switchPerfTab('ui');
          }
        }
        if (getActiveSlideId() === slideId) {
          syncToPresenter({ type: 'STEP_CHANGE', current, stepIndex: activeStepIdx, isLive: controller.isLive });
        }
      },
      toggleLive: () => controller.setLive(!controller.isLive)
    };

    liveBtnInner.addEventListener('click', () => controller.toggleLive());
    exitLiveBtn.addEventListener('click', () => controller.setLive(false));
    resetCamBtn.addEventListener('click', () => {
      if (controller.isLive) controller.setLive(false);
      controller.resetOverview();
    });
    if (headerLiveBtn) {
      headerLiveBtn.addEventListener('click', () => controller.toggleLive());
    }

    mountEl.querySelector('.js-step-prev').addEventListener('click', () => {
      if (controller.isLive) controller.setLive(false);
      if (!controller.prevStep()) goTo(current - 1);
    });
    mountEl.querySelector('.js-step-next').addEventListener('click', () => {
      if (controller.isLive) controller.setLive(false);
      if (!controller.nextStep()) goTo(current + 1);
    });

    // 初始化第 1 个镜头
    applyCamera(0, false);
    spotlightControllers[slideId] = controller;
  }

  document.querySelectorAll('[data-spotlight-mount]').forEach((el) => {
    buildSpotlightTheater(el.dataset.spotlightMount, el);
  });

  /* -----------------------------------------------------------------------
     3. 非聚焦页的专属交互（Slide 02 双视图、Slide 12 性能条动效与双视图）
     ----------------------------------------------------------------------- */
  const valueSegTabs = document.getElementById('valueSegTabs');
  function switchValueTab(tabKey) {
    if (!valueSegTabs) return;
    valueSegTabs.querySelectorAll('.seg-tab').forEach((b) => b.classList.toggle('active', b.dataset.vtab === tabKey));
    document.getElementById('valueViewPain')?.classList.toggle('active', tabKey === 'pain');
    document.getElementById('valueViewArch')?.classList.toggle('active', tabKey === 'arch');
  }
  valueSegTabs?.addEventListener('click', (e) => {
    const btn = e.target.closest('.seg-tab');
    if (btn) switchValueTab(btn.dataset.vtab);
  });

  const perfSegTabs = document.getElementById('perfSegTabs');
  function animateBenchBars() {
    const fills = document.querySelectorAll('#benchBarList .bench-fill');
    fills.forEach((f) => { f.style.width = '0%'; });
    requestAnimationFrame(() => {
      requestAnimationFrame(() => {
        fills.forEach((f) => { f.style.width = f.dataset.width || '60%'; });
      });
    });
  }
  function switchPerfTab(tabKey) {
    activePerfTab = tabKey;
    if (!perfSegTabs) return;
    perfSegTabs.querySelectorAll('.seg-tab').forEach((b) => b.classList.toggle('active', b.dataset.ptab === tabKey));
    document.getElementById('perfViewBench')?.classList.toggle('active', tabKey === 'bench');
    document.getElementById('perfViewUi')?.classList.toggle('active', tabKey === 'ui');
    if (tabKey === 'bench') animateBenchBars();
    updateStepBadge();
  }
  perfSegTabs?.addEventListener('click', (e) => {
    const btn = e.target.closest('.seg-tab');
    if (btn) switchPerfTab(btn.dataset.ptab);
  });
  document.getElementById('replayBenchBtn')?.addEventListener('click', animateBenchBars);

  /* -----------------------------------------------------------------------
     4. 全屏等比缩放引擎（1440 x 810）
     ----------------------------------------------------------------------- */
  function fitStage() {
    const pad = document.fullscreenElement ? 0 : 14;
    const availW = window.innerWidth - pad * 2;
    const availH = window.innerHeight - pad * 2;
    const scale = Math.min(availW / STAGE_W, availH / STAGE_H);
    deckStage.style.transform = `scale(${scale})`;
  }
  window.addEventListener('resize', fitStage);
  document.addEventListener('fullscreenchange', fitStage);
  fitStage();

  /* -----------------------------------------------------------------------
     5. 幻灯片切换、镜头顺滑串联与目录总览
     ----------------------------------------------------------------------- */
  function getActiveSlideId() {
    return slides[current]?.dataset.slideId || '';
  }

  function getActiveSpotlight() {
    const id = getActiveSlideId();
    if (id === 'perf-tuning' && activePerfTab !== 'ui') return null;
    return spotlightControllers[id] || null;
  }

  function updateStepBadge() {
    const sp = getActiveSpotlight();
    if (sp) {
      stepBadge.style.display = 'inline-block';
      stepBadge.textContent = `镜头 ${sp.getStepIndex() + 1} / ${sp.steps.length}`;
    } else {
      stepBadge.style.display = 'none';
    }
  }

  function buildOverview() {
    overviewGrid.innerHTML = '';
    slides.forEach((slide, idx) => {
      const btn = document.createElement('button');
      btn.type = 'button';
      btn.className = 'ov-card' + (idx === current ? ' current' : '');
      const num = String(idx + 1).padStart(2, '0');
      const sp = spotlightControllers[slide.dataset.slideId];
      const camTag = sp ? `<span style="font-size:10.5px;color:var(--emerald-dark);font-weight:700;">🎯 ${sp.steps.length} 镜头</span>` : '';
      btn.innerHTML = `
        <div style="display:flex;justify-content:space-between;align-items:center;margin-bottom:5px;">
          <span class="mono" style="font-size:11.5px;font-weight:800;color:var(--brand);">#${num} · ${slide.dataset.chapter || ''}</span>
          ${camTag}
        </div>
        <div style="font-size:13px;font-weight:750;color:var(--text-primary);line-height:1.38;">${slide.dataset.title || ''}</div>
      `;
      btn.addEventListener('click', () => {
        goTo(idx, 0);
        overviewModal.classList.remove('open');
      });
      overviewGrid.appendChild(btn);
    });
  }

  function goTo(index, targetStep = 0) {
    const prevId = getActiveSlideId();
    if (spotlightControllers[prevId]?.isLive) {
      spotlightControllers[prevId].setLive(false);
    }

    current = Math.max(0, Math.min(total - 1, index));
    slides.forEach((s, i) => {
      s.classList.remove('active', 'prev');
      if (i === current) s.classList.add('active');
      else if (i < current) s.classList.add('prev');
    });

    const curSlide = slides[current];
    const slideId = curSlide.dataset.slideId || '';
    pageBadge.textContent = `${String(current + 1).padStart(2, '0')} / ${String(total).padStart(2, '0')}`;
    chapterBadge.textContent = curSlide.dataset.chapter || '';
    progressFill.style.width = `${((current + 1) / total) * 100}%`;
    notesText.textContent = curSlide.dataset.note || '（本页暂无提词）';

    try { history.replaceState(null, '', `#${current + 1}`); } catch (_) {}

    const sp = spotlightControllers[slideId];
    if (sp) {
      const clampedStep = targetStep === 'last' ? sp.steps.length - 1 : Math.max(0, Math.min(sp.steps.length - 1, targetStep));
      sp.goStep(clampedStep);
    }

    if (slideId === 'perf-tuning' && activePerfTab === 'bench') {
      animateBenchBars();
    }

    updateStepBadge();
    Array.from(overviewGrid.children).forEach((el, i) => el.classList.toggle('current', i === current));
    syncToPresenter({
      type: 'SLIDE_CHANGE',
      current,
      stepIndex: sp ? sp.getStepIndex() : 0,
      isLive: sp ? sp.isLive : false
    });
  }

  function smartNext() {
    const sp = getActiveSpotlight();
    if (sp && !sp.isLive && sp.nextStep()) return;
    if (getActiveSlideId() === 'perf-tuning' && activePerfTab === 'bench') {
      switchPerfTab('ui');
      spotlightControllers['perf-tuning']?.goStep(0);
      return;
    }
    if (current < total - 1) goTo(current + 1, 0);
  }

  function smartPrev() {
    const sp = getActiveSpotlight();
    if (sp && !sp.isLive && sp.prevStep()) return;
    if (getActiveSlideId() === 'perf-tuning' && activePerfTab === 'ui') {
      switchPerfTab('bench');
      return;
    }
    if (current > 0) goTo(current - 1, 'last');
  }

  function toggleFullscreen() {
    if (!document.fullscreenElement) {
      document.documentElement.requestFullscreen?.().catch(() => {});
    } else {
      document.exitFullscreen?.().catch(() => {});
    }
  }

  document.getElementById('prevBtn').addEventListener('click', smartPrev);
  document.getElementById('nextBtn').addEventListener('click', smartNext);
  document.getElementById('startDeckBtn')?.addEventListener('click', () => goTo(1, 0));
  document.getElementById('restartBtn')?.addEventListener('click', () => goTo(0, 0));
  document.getElementById('coverFsBtn')?.addEventListener('click', toggleFullscreen);
  document.getElementById('fsBtn').addEventListener('click', toggleFullscreen);
  document.getElementById('overviewBtn').addEventListener('click', () => overviewModal.classList.toggle('open'));
  document.getElementById('closeOverviewBtn').addEventListener('click', () => overviewModal.classList.remove('open'));
  overviewModal.addEventListener('click', (e) => { if (e.target === overviewModal) overviewModal.classList.remove('open'); });
  document.getElementById('notesBtn').addEventListener('click', () => notesDrawer.classList.toggle('open'));
  document.getElementById('closeNotesBtn').addEventListener('click', () => notesDrawer.classList.remove('open'));

  document.addEventListener('keydown', (e) => {
    const tag = e.target?.tagName;
    if (tag === 'INPUT' || tag === 'TEXTAREA') return;

    if (e.key === 'ArrowRight' || e.key === 'PageDown' || e.key === ' ') {
      if (overviewModal.classList.contains('open')) return;
      e.preventDefault();
      if (e.shiftKey) goTo(current + 1, 0);
      else smartNext();
    } else if (e.key === 'ArrowLeft' || e.key === 'PageUp') {
      if (overviewModal.classList.contains('open')) return;
      e.preventDefault();
      if (e.shiftKey) goTo(current - 1, 0);
      else smartPrev();
    } else if (e.key === 'Home') {
      goTo(0, 0);
    } else if (e.key === 'End') {
      goTo(total - 1, 0);
    } else if (e.key.toLowerCase() === 'f') {
      toggleFullscreen();
    } else if (e.key.toLowerCase() === 'g') {
      overviewModal.classList.toggle('open');
    } else if (e.key.toLowerCase() === 'n') {
      notesDrawer.classList.toggle('open');
    } else if (e.key.toLowerCase() === 'p') {
      openPresenterWindow();
    } else if (e.key.toLowerCase() === 'l') {
      const sp = spotlightControllers[getActiveSlideId()];
      if (sp) sp.toggleLive();
    } else if (e.key === 'Escape') {
      overviewModal.classList.remove('open');
      notesDrawer.classList.remove('open');
      const sp = spotlightControllers[getActiveSlideId()];
      if (sp?.isLive) sp.setLive(false);
    }
  });

  /* -----------------------------------------------------------------------
     6. 双屏演讲者提词遥控（支持镜头级遥控 + 真系统 iframe 开关 + 提词持久化）
     ----------------------------------------------------------------------- */
  const seenPresenterMsgIds = new Set();

  function isDuplicatePresenterMsg(data) {
    if (!data || !data.msgId) return false;
    if (seenPresenterMsgIds.has(data.msgId)) return true;
    seenPresenterMsgIds.add(data.msgId);
    if (seenPresenterMsgIds.size > 240) {
      seenPresenterMsgIds.delete(seenPresenterMsgIds.values().next().value);
    }
    return false;
  }

  const NOTES_STORAGE_KEY = 'db-migrator-demo-notes-v1';
  function loadSavedNotes() {
    try {
      const raw = localStorage.getItem(NOTES_STORAGE_KEY);
      const parsed = raw ? JSON.parse(raw) : {};
      return parsed && typeof parsed === 'object' ? parsed : {};
    } catch (_) {
      return {};
    }
  }
  function saveCustomNotesMap(map) {
    try { localStorage.setItem(NOTES_STORAGE_KEY, JSON.stringify(map)); } catch (_) {}
  }

  const savedNotesInit = loadSavedNotes();
  slides.forEach((s) => {
    const id = s.dataset.slideId || '';
    s.dataset.origNote = s.dataset.note || '';
    if (id && Object.prototype.hasOwnProperty.call(savedNotesInit, id)) {
      s.dataset.note = savedNotesInit[id];
    }
  });

  function getRemoteActionsForSlide(slideId) {
    if (slideId === 'value-matrix') {
      return [
        ['__VALUE_TAB__:pain', '📌 痛点破局 & 方言'],
        ['__VALUE_TAB__:arch', '🏗️ 三层架构全景']
      ];
    }
    const actions = [];
    if (slideId === 'perf-tuning') {
      actions.push(['__PERF_TAB__:bench', '📊 JDK8 实测基准']);
      actions.push(['__PERF_TAB__:ui', '🎛️ 真系统调优聚焦']);
    }
    const sp = spotlightControllers[slideId];
    if (sp) {
      sp.steps.forEach((st, idx) => {
        actions.push([`__CAM_STEP__:${idx}`, `🎯 镜头 ${idx + 1} · ${st.title.slice(0, 12)}`]);
      });
      actions.push(['__CAM_OVERVIEW__', '🖼️ 恢复全景']);
      actions.push(['__TOGGLE_LIVE__', '⚡ 切换真系统实操']);
    }
    return actions;
  }

  function collectSlidesPayload() {
    return slides.map((s) => {
      const id = s.dataset.slideId || '';
      const sp = spotlightControllers[id];
      return {
        id,
        chapter: s.dataset.chapter || '',
        title: s.dataset.title || '',
        note: s.dataset.note || '',
        origNote: s.dataset.origNote || '',
        stepCount: sp ? sp.steps.length : 0,
        steps: sp ? sp.steps.map((st, idx) => ({ idx, title: st.title, example: st.example || '' })) : [],
        actions: getRemoteActionsForSlide(id)
      };
    });
  }

  function syncToPresenter(payload) {
    const msg = Object.assign({ source: 'db-migrator-demo-main', msgId: `m-${Date.now()}-${++mainMsgSeq}` }, payload);
    try {
      if (presenterWin && !presenterWin.closed) presenterWin.postMessage(msg, '*');
    } catch (_) {}
    try {
      if (syncChannel) syncChannel.postMessage(msg);
    } catch (_) {}
  }

  function openPresenterWindow() {
    if (presenterWin && !presenterWin.closed) {
      presenterWin.focus();
      syncToPresenter({ type: 'INIT_STATE', current, slides: collectSlidesPayload() });
      return;
    }
    presenterWin = window.open('presenter.html', 'dbMigratorPresenter', 'width=1260,height=780,menubar=no,toolbar=no,location=no,status=no');
    if (!presenterWin) {
      alert('浏览器拦截了弹窗，请允许本页面弹出窗口，或直接双击打开同目录下的 presenter.html！');
      return;
    }
    setTimeout(() => {
      syncToPresenter({ type: 'INIT_STATE', current, slides: collectSlidesPayload() });
    }, 360);
  }

  document.getElementById('presenterBtn').addEventListener('click', openPresenterWindow);
  document.getElementById('coverPresenterBtn')?.addEventListener('click', openPresenterWindow);

  function handlePresenterCommand(data) {
    if (!data || data.source !== 'db-migrator-demo-presenter') return;
    if (isDuplicatePresenterMsg(data)) return;

    if (data.type === 'PRESENTER_READY') {
      const sp = spotlightControllers[getActiveSlideId()];
      syncToPresenter({
        type: 'INIT_STATE',
        current,
        stepIndex: sp ? sp.getStepIndex() : 0,
        isLive: sp ? sp.isLive : false,
        slides: collectSlidesPayload()
      });
    } else if (data.type === 'CMD_GOTO') {
      goTo(Number(data.index) || 0, 0);
    } else if (data.type === 'CMD_NEXT_STEP') {
      smartNext();
    } else if (data.type === 'CMD_PREV_STEP') {
      smartPrev();
    } else if (data.type === 'CMD_TRIGGER' && data.selector) {
      const cmd = String(data.selector);
      const slideId = getActiveSlideId();
      const sp = spotlightControllers[slideId];
      if (cmd.startsWith('__VALUE_TAB__:')) {
        switchValueTab(cmd.split(':')[1]);
      } else if (cmd.startsWith('__PERF_TAB__:')) {
        switchPerfTab(cmd.split(':')[1]);
      } else if (cmd.startsWith('__CAM_STEP__:')) {
        if (slideId === 'perf-tuning') switchPerfTab('ui');
        if (sp) {
          if (sp.isLive) sp.setLive(false);
          sp.goStep(Number(cmd.split(':')[1]) || 0);
        }
      } else if (cmd === '__CAM_OVERVIEW__') {
        if (sp) {
          if (sp.isLive) sp.setLive(false);
          sp.resetOverview();
        }
      } else if (cmd === '__TOGGLE_LIVE__') {
        if (sp) sp.toggleLive();
      }
    } else if (data.type === 'CMD_SAVE_NOTE' && data.slideId) {
      const targetSlide = slides.find((s) => s.dataset.slideId === data.slideId);
      if (targetSlide) {
        targetSlide.dataset.note = String(data.note ?? '');
        const map = loadSavedNotes();
        map[data.slideId] = targetSlide.dataset.note;
        saveCustomNotesMap(map);
        if (targetSlide === slides[current]) {
          notesText.textContent = targetSlide.dataset.note || '（本页暂无提词）';
        }
      }
    } else if (data.type === 'CMD_RESET_NOTE' && data.slideId) {
      const targetSlide = slides.find((s) => s.dataset.slideId === data.slideId);
      if (targetSlide) {
        targetSlide.dataset.note = targetSlide.dataset.origNote || '';
        const map = loadSavedNotes();
        delete map[data.slideId];
        saveCustomNotesMap(map);
        if (targetSlide === slides[current]) {
          notesText.textContent = targetSlide.dataset.note || '（本页暂无提词）';
        }
        syncToPresenter({ type: 'INIT_STATE', current, slides: collectSlidesPayload() });
      }
    }
  }

  window.addEventListener('message', (e) => handlePresenterCommand(e.data));
  if (syncChannel) {
    syncChannel.onmessage = (e) => handlePresenterCommand(e.data);
  }

  // 初始化目录并按 URL hash 恢复页码
  buildOverview();
  const hashNum = parseInt(location.hash.replace('#', ''), 10);
  if (!Number.isNaN(hashNum) && hashNum >= 1 && hashNum <= total) {
    goTo(hashNum - 1, 0);
  } else {
    goTo(0, 0);
  }
})();
