# DB Migrator · 团队共建与 AI 辅助开发守护指南（AGENT_DEV_GUIDE）

> **适用对象**：所有参与本项目共建的研发同事，以及任何接入本仓库的 AI 编程助手（Antigravity / Claude Code / Cursor / Codex / Copilot / Windsurf 等）。  
> **阅读优先级**：**最高（改代码前必读）**。本项目已完成核心架构与百万级性能优化建设（38 个测试类 / 289 项自动化测试 / 单线程 600–1,500 万行/秒转换吞吐），已进入**成熟稳定共建期**。任何人类开发者或 AI 助手在改动代码前，**必须先完整通读本指南**。

---

## 0. 给 AI 编程助手的强制前置契约（AI Mandatory Guardrails）

如果你是一个 AI 编程助手，在执行任何代码编辑、重构或命令之前，**必须严格遵守以下 8 条铁律**：

1. **禁止未经请求的重构、重命名与“顺手美化”**：只改与当前任务直接相关的最小范围代码；严禁顺手重写既有组件、调整无关文件格式、删除“看起来多余”的防御性守卫或兼容分支。
2. **动🔴红区前必须先出方案并停下确认**：凡涉及 [第 1 节 · 模块风险分级](#1-模块风险分级矩阵什么绝不能乱动) 中的**红区文件**（尤其是**表映射配置器全链路、表达式编解码、百万级转换引擎、查库预热引擎、管控库表结构**），必须先分析影响面、写出改动方案并获得人类开发者确认，再动手修改。
3. **禁止破坏既有数据与 DSL 契约**：所有已保存在数据库中的 `migzyz_mapping_job.dsl_json`、管控库 `MIGZYZ_*` 表结构、导出 JSON、快照和配置备份必须 **100% 向下兼容**。
4. **严格遵守 Java 8 语法限制**：后端基于 **JDK 1.8**，严禁使用 Java 9+ API（如 `List.of`、`Map.of`、`Set.of`、`var`、`String.isBlank()`、`String.strip()`、`Files.readString()`、`switch` 表达式、`"""` 文本块等）。
5. **严禁引入性能退化**：严禁在百万行热路径里添加每行 `new HashMap`、`Pattern.compile`、反射、无条件触发 `needsAviatorEnv = true` 或 N+1 查库。
6. **严禁伪造测试或跳过回归**：禁止用 `-DskipTests` 掩盖测试失败，禁止删改既有断言去迁就新 Bug；改动后必须按 [第 6 节](#6-测试验证性能门禁与打包重启流程) 完成编译、测试、打包与健康检查。
7. **严禁污染共享环境与泄露机密**：严禁把 `data/`（密钥、H2、MapDB、真实库连接配置）、`drivers/*.jar`、`backend/target/`、`frontend/dist/`、真实库 IP/密码/业务数据写入代码或提交到 Git。
8. **不确定就问，不要猜**：遇到业务语义模糊、跨模块副作用或方言边界不确定时，先查阅源码与对应测试类，再向开发者确认，绝不凭猜测改动核心逻辑。

---

## 1. 模块风险分级矩阵（什么绝不能乱动）

### 🔴 红区：核心高危区（修改极度慎重 · 须先评审 + 跑全量回归 + 性能校验）

#### 1.1 表映射配置器全链路（头号保护区）
表映射编辑器是本平台最复杂、前后端强耦合的核心资产，**任何单边改动都极易引发“配置保存后无法回显 / 试跑与实际迁移不一致 / 宽表卡死 / 快路径退化”**。

| 模块 | 关键文件 | 核心作用 |
|---|---|---|
| **DSL 契约** | `backend/.../dto/dsl/MappingJobDsl.java`<br>`frontend/src/types/migrator.ts` | 前后端唯一 DSL 数据契约（序列化存库于 `dsl_json`） |
| **可视化编解码** | `frontend/src/components/editor/sourceIntentCodec.ts`<br>`frontend/src/components/editor/SmartSourcePicker.tsx`<br>`frontend/src/components/editor/SourceIntentPill.tsx` | 7 大零代码配置模式与可读 Aviator 表达式之间的**双向无损编解码**、`$ctx` 自动托管与分流守卫 |
| **宽表主编辑器** | `frontend/src/pages/MappingEditorPage.tsx`<br>`frontend/src/components/editor/FieldMappingGrid.tsx`<br>`frontend/src/components/editor/ExpressionEditor.tsx` | 200+ 列虚拟滚动编辑、路径级局部渲染、Undo/Redo、草稿保护、批量校验 |
| **前端校验与推演** | `frontend/src/components/editor/mappingValidator.ts`<br>`frontend/src/components/editor/inlineSampleEval.ts`<br>`frontend/src/components/editor/expressionCompletions.ts` | 前端实时体检（含 `$tgt` 环检测）、拓扑序即时预览、`CodeMirror` 自动补全 |
| **后端转换与试跑** | `backend/.../engine/TransformEngine.java`<br>`backend/.../engine/DryRunExecutor.java`<br>`backend/.../engine/SourceSqlBuilder.java`<br>`backend/.../engine/PostSqlExecutor.java` | 编译期快路径、`$tgt` 拓扑求值、列裁剪下推、事务回滚沙盒、Pre/Post-SQL 安全执行 |

**表映射区必须严守的 9 条设计不变量（Invariants）：**
1. **五端同步铁律**：凡新增或修改表达式语法、内置函数、`$ctx`/`$tgt` 规则，必须同步维护以下 5 处，缺一不可：
   - `sourceIntentCodec.ts`（编码生成 + 无损解码）
   - `TransformEngine.java`（编译快路径 + Aviator 兜底 + 依赖校验）
   - `inlineSampleEval.ts`（前端毫秒级即时推演）
   - `mappingValidator.ts` & `McpSemanticAnalyzer.java`（前后端静默体检）
   - `SourceSqlBuilder.java` & `LineageService.java`（列裁剪白名单 + 字段血缘）
2. **严禁破坏 `effectiveFieldMappings()` 列序对齐**：允许保存 `targetCol` 为空的“待评估占位行”，但运行时由 `MappingJobDsl.effectiveFieldMappings(ts)` 过滤；`TargetRow.values[]` 必须永远与有效列声明顺序 **1:1 对齐**（即便是 `$tgt` 拓扑乱序求值，也必须把结果写回原始下标 `values[origIdx]`）。
3. **严禁混淆 `$ctx` 与 `$tgt` 作用域**：
   - `$ctx` 在**源行级（行炸裂之前）**求值，适合 1:N 跨目标表共享主键/共享查库行；
   - `$tgt` 在**目标行 `buildTargetRow()` 内部**按 Kahn 拓扑序求值，适合本表目标列级联推导（`A → B → C`）；
   - **铁律**：包含 `$tgt.` 的查询（`TARGET_LOOKUP` / `SOURCE_LOOKUP`）**严禁自动提升到 `$ctx`**；`$ctx` / `routeCondition` / `idMappingOutput` 中严禁引用 `$tgt.`。
4. **严禁随意改动 `sourceIntentCodec.ts` 生成的表达式格式**：`TransformEngine.compileExprFast()` 依赖规范化格式触发零 Aviator 快路径（如 `decode($tgt.A, ...)`、`dict('C', $tgt.A)`、`(toDecimal($tgt.N) != nil && toDecimal($tgt.N) < 10)`）。哪怕擅自改动括号、空值守卫或函数名，都可能导致百万行吞吐骤降 3–5 倍，或导致 Aviator `nil < 10 -> true` 语义偏差！
5. **严禁破坏 1 拆多表分流防跳号守卫与行炸裂防护**：`syncSingleCtxVarRouteGuard` 与 `excludedExplodeTables` 保证了 1:N 拆表不浪费序号、炸裂子表不发生主键重复冲突，禁止简化或移除。
6. **严禁弱化 Pre-SQL / Post-SQL 安全白名单与续跑护栏**：只允许单条 `UPDATE / DELETE / MERGE / INSERT / WITH(...DML) / ANALYZE`，严禁放开分号多语句、`DROP / TRUNCATE / ALTER / CALL / EXEC / BEGIN`；断点续跑时严禁重复执行已成功的 Pre-SQL。
7. **严禁破坏宽表虚拟滚动性能**：`FieldMappingGrid` 依赖 `@tanstack/react-virtual`、`React.memo` 与稳定 UID 回调；禁止在 `FieldMappingRow` 渲染路径中制造每行新闭包、新对象或 `O(N²)` 遍历。
8. **严禁破坏强保存与草稿保护机制**：严格校验拦截仅作用于正式保存/执行预检，不得破坏 `autoSave=true`、`forceSave=true`（强制保存草稿）与本地草稿恢复；所有删除/清空操作必须保留二次确认（`Popconfirm`）且禁止用内嵌 `Tooltip` 包裹导致点击被吞。
9. **严禁破坏 `NULL` 与默认值语义一致性**：`DICT` 未命中且无 `defaultVal` 时前后端一致落库 `NULL`；`transforms` 中普通清洗算子（如 `EMPTY_TO_NULL` / `ZERO_TO_NULL`）之后必须保留二次 `defaultVal` 兜底与 `NULL_TO_*` 兜底顺序。

#### 1.2 百万级数据面并行引擎与存储层
| 关键文件 | 严守红线 |
|---|---|
| `BatchOrchestrator.java`<br>`ShardPipelineWorker.java` | 保持有界背压队列、双缓冲异步写、1:N 外键齐刷提交顺序、水位线锁上界（防断点续传漏数）、大对象自动降批与脏行二分隔离。 |
| `LookupBatchPrefetcher.java`<br>`TargetLookupCache.java`<br>`OffHeapLookupStore.java`<br>`Jdk8SafeMmapVolume.java` | 保持三层查库加速（PK 验证 `LEFT JOIN` 下推 + L1 内存/L2 堆外 Mmap 溢写预热 + 复合键 `Batch IN` 预取 + 双层 `ChunkSlot`）、同库小连接池防死锁并发限流；**严禁移除 `Jdk8SafeMmapVolume` 的显式 `Cleaner` 释放**（否则 Windows JDK8 会文件锁死 + `DirectByteBuffer` OOM）。 |
| `IdMapStore.java`<br>`TableSequenceManager.java`<br>`SequenceBlockAllocator.java` | 保持 `LONG`/`STRING` 双域优化、20 万热点缓存、无锁分段发号（`0` 跳号）与迁完精确回写，以及旧版 MapDB 文件向下兼容。 |
| `TransformEngine.java` 沙箱 | 严禁放开 `AVIATOR_ALLOWED_CLASSES`（禁止引入 `Runtime`/`ProcessBuilder`/`Class`/`Method`/反射类）、严禁移除 `MAX_LOOP_COUNT`（10,000 上限防死循环 DoS）。 |

#### 1.3 系统管控库（`MIGZYZ_*`）与安全层
| 关键文件 | 严守红线 |
|---|---|
| `MetaStoreSchemaInitializer.java`<br>`HotSwappableControlDataSource.java` | **V1 基线 15 张表严禁修改原 `CREATE TABLE`**；所有后续变更必须通过 `INCREMENTAL_MIGRATIONS` 追加版本化幂等迁移，绝不 `DROP`/`TRUNCATE` 存量表（详见 [第 4 节](#4-系统管控库migzyz_表结构演进规范严禁破坏存量数据)）。 |
| `AesGcmCryptoUtil.java`<br>`DatasourceService.java`<br>`ProjectService.java` | 保持 AES-GCM 256 位加密与 JDK8 低策略无损降级兼容；保持数据源 `SOURCE`/`TARGET`/`BOTH` 用途严格前后端校验隔离（防误写老库）；密码/密钥绝不打日志、绝不返回前端明文。 |

#### 1.4 数据库方言 SPI 层（`backend/.../spi/impl/*`）
- Oracle（`DBA/USER_EXTENTS` ROWID 切分、UTF-8 `BYTE` 长度、TNS/OOB 加固）、openGauss/PG（流式 `CopyIn`、`pg_temp` 临时表 `UPSERT`、`setval` 序列同步）、DM8（`SET IDENTITY_INSERT ON/OFF`、`UNION ALL MERGE`、`BPCHAR` 定长与默认值解析）均已覆盖 6×6 DDL 与全栈回归测试；修改任一方言前必须核对全部 6 种方言的跨库矩阵影响。

---

### 🟡 黄区：受控变更区（需保持接口兼容 + 补对应单测）
- **工作台治理模块**：`ExcelMappingService` / `ExcelMappingModal`、`CoverageAuditService`、`LineageService`、`ImplicitFkDiscoveryService`、`PreflightChaosService`、`BucketFingerprintVerifyService`、`RowXRayService`、`FieldReviewTrackerDrawer`、`MetaBackupService`、`EngineTuningService`。
- **内置 MCP Server**（`backend/.../mcp/*`）：对外暴露的 12 个高内聚工具（含界面操作问答导航 `mig_query_ui_guide`）已针对 128k 上下文深度压缩，**禁止随意新增大量碎片化工具或返回未裁剪的超大 JSON**；写操作必须受只读模式开关管控并记录审计日志；**防漂移硬约束**：凡新增核心功能、DSL 字段、内置 Aviator 函数或 Web UI 菜单/按钮/弹窗入口，**必须同步更新 MCP 知识库（`McpUiPlaybookProvider` / `McpKnowledgeProvider`）并确保防漂移单测通过**。
- **规则**：新增 REST 接口/DTO 字段必须向后兼容（旧前端/旧 JSON 不报错）；改动后必须运行对应 `*Test.java`。

---

### 🟢 绿区：安全扩展区（推荐新同事优先从此处切入）
- 新增统计看板卡片、只读审计/验收报告导出维度、文档与选型引导文案；
- 补充单元测试、边界用例与性能压测用例（`backend/src/test/java/...`）；
- 按既有扩展点新增内置 Aviator 辅助函数或简单清洗算子（前提：不改变既有函数行为、做好 `null` 安全与前后端补全同步、补齐单测）。

---

## 2. 前端视觉与 UI 设计规范（Linear / Catalyst · Cool Slate + 靛蓝主色锚点）

本项目全站采用 **Linear / Catalyst（Cool Slate + Indigo 靛蓝主色锚点）** 浅色单主题风格，保持轻简纯粹与高辨识度的四层表面景深，**不添加深浅色切换开关**。

### 2.1 色彩与表面令牌（严禁硬编码杂色）
所有样式优先使用 `frontend/src/styles.css` 中定义的 CSS 变量与 `frontend/src/theme/geistTheme.ts` 中的 Ant Design 5 Token：
- **画布与表面（四层景深）**：页面画布 `--bg-canvas: #f2f4f8`；卡片/容器 `--bg-surface: #ffffff`；分组表单容器 `--bg-group: #f7f8fb`（`.form-section-group`）；次级/只读浅底 `--bg-subtle: #f1f3f8`；悬停底色 `--bg-hover: #f4f6fa`；激活浅底 `--bg-active: #eef2ff`。
- **边框与层次**：默认容器边框 `1px solid #dde2eb`（`--border-default`），弱分割线 `#e8ecf4`（`--border-muted`），悬浮/强边框 `#c2cad8`（`--border-strong`），输入控件清晰边框 `#c5cedd`（`--border-input`），配合极轻微阴影 `--shadow-xs` / `--shadow-input`。
- **文字层级**：主文字 `#0f172a`（`--text-primary`），次级 `#334155`（`--text-secondary`），弱化说明 `#475569`（`--text-muted`），占位/极弱 `#64748b`（`--text-subtle`）。
- **主操作色（Indigo 靛蓝锚点）**：主按钮、Switch 开启态、Tabs 指示条、Progress 默认色、侧边栏/四步流水线激活态统一使用 `--brand-primary: #4f46e5`（悬停 `--brand-primary-hover: #4338ca`，激活 `--brand-active: #3730a3`，柔和激活底 `--brand-soft: #eef2ff`，浅边框 `--brand-border: #c7d2fe`，强调文字 `--brand-text: #4338ca`），配纯白文字 `#ffffff`。
- **输入控件表面层级与防迷失规范**：
  - 所有可编辑输入控件（`Input` / `InputNumber` / `DatePicker` / `Select` 触发器 / `.fm-light-box` / 表达式与 SQL 输入槽）默认采用**纯白底 `#ffffff` + `1px solid #c5cedd` 高对比边框 + 微质感阴影 `0 1px 2px rgba(15, 23, 42, 0.05)`**；鼠标悬停边框即时高亮至 `#6366f1`；聚焦/展开态呈现 `#4f46e5` 边框与 `0 0 0 3.5px rgba(79, 70, 229, 0.16)` 柔和靛蓝焦点环。
  - 禁用/只读控件及 `.readonly-field-box` 统一使用浅灰底 `#f1f3f8` + 淡边框 `#e2e8f0`（或虚线框）+ 无阴影 + `#64748b` 文字，一眼区分“可编辑输入”与“只读/禁用”。
  - 密集表单弹窗/设置页必须使用 `.form-section-group`（`#f7f8fb` 微冷灰分组块）+ `.form-section-title`（`3px × 12px` 靛蓝左竖标）托起纯白输入槽；下拉菜单弹层（`.ant-select-dropdown` / `.ant-cascader-dropdown`）及多选标签保持既有清爽样式与交互不变。
- **克制语义色**（仅用于状态胶囊、数据指示点与校验结论）：
  - 蓝（进行中 / 链接 / 1:N）：`#2563eb` / 浅底 `#eff6ff` / 边框 `#bfdbfe`
  - 绿（成功 / 目标库 / 在线）：`#10b981` / 浅底 `#ecfdf5` / 边框 `#a7f3d0`
  - 琥珀（警告 / 暂停 / 源库角色 / 分流）：`#f59e0b` / 浅底 `#fffbeb` / 边框 `#fde68a`
  - 红（失败 / 脏数据 / 危险操作）：`#ef4444` / 浅底 `#fef2f2` / 边框 `#fecaca`
  - 紫（N:1 / 炸裂 / 表达式 / 联动本表）：`#7c3aed` / 浅底 `#f5f3ff` / 边框 `#ddd6fe`
- **禁止项**：禁止使用 Ant Design 默认高饱和彩虹 `<Tag color="orange|magenta|geekblue|cyan|purple">`，禁止重新引入传统深蓝重色侧边栏或深蓝顶栏（终端日志容器 `.terminal-box` 除外），禁止引入破坏全局样式的深色 CodeMirror 主题泄漏。

### 2.2 排版、组件、图标与表单对齐约定
- **正文字体**：`Inter, -apple-system, BlinkMacSystemFont, 'Segoe UI', 'PingFang SC', 'Hiragino Sans GB', 'Microsoft YaHei', sans-serif`。
- **等宽字体（`.mono` / `.code-inline`）**：所有**项目编码、任务编码、批次号、表名、列名、Schema、JDBC URL、SQL、版本号、分片编号及数值指标**必须使用 `.mono` 与 `font-variant-numeric: tabular-nums` 对齐。
- **图标统一**：全站统一使用 `lucide-react` 线性图标（常规 `13px–16px`，`strokeWidth={1.75–2}`），**禁止新增 `@ant-design/icons` 依赖用法**。
- **基础原语复用**：优先复用 `frontend/src/components/ui/GeistUI.tsx`（`PageHeader`、`KpiCard`、`StatusPill`）以及 `MetaSelectOptions.tsx`（所有表/列下拉框统一使用 `DualSelectOption` + `renderDualOption` + `filterDualOption`，展示中文注释、类型与 PK 标记）。
- **弹窗与表单对齐规范**：所有 `Modal` / `Drawer` / 卡片内的多列表单必须统一使用 AntD 24 栅格 `<Row gutter={16}>` + `<Col>`（禁止在 `<Space>` 中硬编码像素宽度）；所有多列 `Form.Item` 标签保持单行精炼（补充说明放入 `tooltip` 或 `placeholder`）；所有同级输入控件按三档字号缩放保持像素级等高（`standard`: `36px`/`30px`、`comfort`: `38px`/`32px`、`large`: `42px`/`36px`）。
- **破坏性操作防护**：所有删除、清空、重置、截断类按钮必须套用 `Popconfirm` 或二次确认弹窗。

---

## 3. 后端编码、JDK 8 兼容与 Windows UTF-8 防乱码规范

### 3.1 Java 8（JDK 1.8）与跨平台强约束
1. **严格锁定 Java 8 语法与标准库**：
   - ❌ 禁止：`var`、`List.of()`、`Set.of()`、`Map.of()`、`String.isBlank()`、`String.strip()`、`Files.readString()`、`switch` 箭头表达式、文本块 `"""`、`Stream.toList()`、`Optional.isEmpty()`。
   - ✅ 使用：`Arrays.asList(...)`、`Collections.unmodifiableList(...)`、`s == null || s.trim().isEmpty()`、`new String(Files.readAllBytes(p), StandardCharsets.UTF_8)`、`Collectors.toList()`。
2. **Windows 与 Linux 双环境资源安全**：
   - 文件路径统一使用 `Path` / `Paths.get(...)` / `resolve(...)`，禁止拼接硬编码 `\` 或假设 Linux 路径；
   - 所有 JDBC `Connection`/`Statement`/`ResultSet`、文件句柄与 MapDB 存储必须使用 `try-with-resources` 或 `finally` 显式关闭，防止 Windows 下删除/重建文件时因句柄未释放报 `AccessDeniedException`。
3. **API 与数据安全**：
   - 所有动态表名/列名/Schema 拼接必须经过 `SqlQuoter` 或白名单正则校验（如 `MetaStoreSchemaInitializer.sanitizeSchema`），查询条件值优先使用 `?` 参数化绑定；
   - 严禁在前端或接口返回中暴露数据源明文密码或 `.secret.key`。

### 3.2 Windows PowerShell 5.1 调接口与中文 UTF-8 防乱码规范（严禁违反）
Windows PowerShell 5.1 的 `Invoke-RestMethod` / `Invoke-WebRequest` 在响应头未显式携带 `;charset=UTF-8` 时，默认按 **ISO-8859-1** 解码中文，回写会造成数据库永久性二次乱码！
1. **禁止用 `Invoke-RestMethod` 读取含中文的 JSON 后直接回写**——必须使用 `System.Net.WebClient` 显式指定 UTF-8：
   ```powershell
   function Get-Utf8Json($url) {
       $wc = New-Object System.Net.WebClient
       $wc.Encoding = [System.Text.Encoding]::UTF8
       return ($wc.DownloadString($url) | ConvertFrom-Json)
   }
   ```
2. **所有 `POST` / `PUT` 请求体必须显式编码为 UTF-8 字节数组**：同时指定 `Content-Type: application/json; charset=utf-8` 与 `[System.Text.Encoding]::UTF8.GetBytes($json)`。
3. **写源码/脚本文本严禁带 UTF-8 BOM**：必须使用 `[System.IO.File]::WriteAllText($path, $text, (New-Object System.Text.UTF8Encoding($false)))`。
4. **回读校验**：通过脚本写入含中文数据后必须立即用 `Get-Utf8Json` 回读确认无 Mojibake 乱码。

---

## 4. 系统管控库（`MIGZYZ_*`）表结构演进规范（严禁破坏存量数据）

生产内网的外部管控库（DM8 / openGauss / PostgreSQL / MySQL / Oracle）与本地 H2 库中沉淀了大量数据源、项目、映射任务与执行历史。所有表结构变更**必须遵守「基线冻结 + 增量追加」原则**：

1. **严禁修改已发布的 V1 基线 `CREATE TABLE`**：`MetaStoreSchemaInitializer.TABLES` 中 15 张基线表的 `createBodyTemplate` 与基线索引为 **V1 冻结基线**，严禁往旧表 `CREATE TABLE` 直接插字段、改类型或删列。
2. **所有演进必须追加至 `INCREMENTAL_MIGRATIONS`**：包括 `ADD_COLUMN`、`MODIFY_COLUMN`、`DROP_COLUMN`、`ADD_INDEX`、`ADD_UNIQUE_INDEX`、`DROP_INDEX`、`RAW_SQL`；按递增版本号（`V2`、`V3`、...）注明日期与变更说明，并验证全部 6 种方言（DM8 / openGauss / PG / MySQL / Oracle / H2）语法正确、可重复执行。
3. **启动自动初始化保持幂等无损**：`ensureSchema()` 仅通过元数据探测做增量补齐，**绝不执行 `DROP TABLE` 或 `TRUNCATE`**。
4. **保持 DBA 导出脚本两段式结构**：PART 1（V1 基线全量建表）仅供新库首次初始化；PART 2（V2+ 增量变更脚本）供已有老库原地无损升级。

---

## 5. 性能守护红线（百万级吞吐不容退化）

本平台核心竞争力之一是极其优异的百万级迁移性能（详见 [README.md · 实测性能指标与压测基准](README.md#实测性能指标与压测基准)）。改动数据面代码时必须守住以下红线：

1. **零 Aviator 快路径不得退化**：
   - `TransformEngine` 中 `DIRECT`、`SNOWFLAKE`/`UUID*`/`NOW`/`SEQ_NEXT`/`TABLE_SEQ`、`$ctx.*`、`idLookup`、`trim`、下推查库以及 `$tgt` 4 条快路径（`TGT_COL_REF`、`TGT_DICT`、`TGT_DECODE`、`TGT_RULE_CHAIN`）在纯快路径组合下必须保持 `PreparedTransformPlan.needsAviatorEnv == false`。
2. **热路径零额外分配原则**：
   - 单行循环（`transformRowInto`、`buildTargetRow`、`evalCompiledExpr`、`ShardPipelineWorker`）禁止每行 `new HashMap`、每行 `Pattern.compile`、每行字符串正则替换或不必要的日志格式化。
3. **严禁引入 N+1 查库**：
   - 任何跨库/查维表能力必须接入 `LookupBatchPrefetcher`（L1/L2 小表预热 + 分块 `Batch IN` 预取 + `TargetLookupCache` LRU），严禁在 `TransformEngine` 里直接 `DriverManager.getConnection` 或绕过缓存逐行查库。
4. **基准回归门禁**：
   - 凡修改 `engine/` 或 `spi/` 目录代码，**必须**执行性能基准测试套确认全部通过且吞吐无明显下降：
     ```powershell
     mvn.cmd -pl backend test -Dtest=TargetFieldDerivationAndPerfTest,MillionRowEngineOptimizationTest,OptimizationPerfBenchmarkTest,LookupBatchOptimizationTest
     ```

---

## 6. 测试验证、打包与重启流程（每次改动后必执行）

### 6.1 强制验证门禁
- **修改 `frontend/` 下任意文件**：
  ```powershell
  cd d:\ai-product\databaseTrans\frontend
  npx.cmd tsc --noEmit
  npm.cmd run build
  ```
  必须 0 TypeScript 错误且 `frontend/dist` 更新成功。
- **修改 `backend/` 下任意文件**：
  - 改动涉及🔴红区或准备提 PR 时，**必须运行全量后端测试**（当前 38 类 / 289 项测试）：
    ```powershell
    cd d:\ai-product\databaseTrans
    mvn.cmd test
    ```
  - 必须 0 失败、0 错误，严禁删除或注释失败用例。
- **新增功能 / UI 入口防漂移自检**：
  - 凡新增或调整 Web UI 菜单、按钮、弹窗入口、核心业务能力、DSL 字段或内置 Aviator 函数，**必须同步更新 MCP 知识库（`McpUiPlaybookProvider` / `McpKnowledgeProvider`）与对应防漂移单测**，确保内网 AI 助手的界面操作引导与真实代码 100% 一致。

### 6.2 强制重新打包与重启 `8899` 服务（验证真实交付包）
无论改了前端还是后端，验证完成并交付前都必须执行完整单 Fat JAR 重打与重启流程：

1. **停止旧服务进程**（Windows 下运行中的 JAR 会锁定 `backend/target/db-migrator-app.jar`，必须先停再打）：
   ```powershell
   Get-CimInstance Win32_Process | Where-Object { $_.CommandLine -match 'db-migrator-app\.jar' } | ForEach-Object { Stop-Process -Id $_.ProcessId -Force }
   ```
2. **打包单 Fat JAR**（自动将 `frontend/dist` 打入 JAR 内 `static/`）：
   ```powershell
   cd d:\ai-product\databaseTrans
   mvn.cmd clean package
   # 若刚跑完 mvn test 确认全绿，日常快速重打可用 mvn.cmd clean package -DskipTests
   ```
3. **启动服务（`8899` 端口）**：
   ```powershell
   java -Xms512m -Xmx2g -jar backend\target\db-migrator-app.jar --server.port=8899
   ```
4. **健康与静态资源一致性校验**：
   - 访问 `http://127.0.0.1:8899/api/system/info` 返回 `200 OK`；
   - 核对 `http://127.0.0.1:8899/` 引用的前端资源文件名与最新 `frontend/dist/index.html` 一致；
   - 若改动涉及 UI 交互，必须在真实浏览器中回归核心路径并确认控制台 `0` 报错。

---

## 7. 多人共建环境隔离与 Git 协作规范

### 7.1 开发与测试环境隔离（防误伤共享库！）
1. **本地开发严禁共用他人的外部管控库 Schema**：新同事本地启动请使用默认内嵌 H2（`./data/mig_meta.mv.db`），或使用个人专属外部 Schema；严禁把测试配置写进团队共享/生产管控库。
2. **优先使用内置沙盒验证**：点击页面「一键体验示例」即可获得带真实脏数据、1:N 拆表与多表关联的 H2 演示库；需要测试外部库时仅使用独立测试库/测试 Schema，**严禁在真实老业务源库执行写入测试**。
3. **浏览器调试注意不要误点「保存」**：在现有项目任务上做临时验证时，优先用内存「抽样试跑预览（Dry-Run，强制回滚）」验证，切勿把临时实验规则保存覆盖正式映射任务。

### 7.2 分支协作与 Code Review 规范
1. **特性分支开发，严禁多人无评审直推 `main`**：
   - 从最新 `main` 拉取个人分支：`feat/<模块>-<简述>`、`fix/<模块>-<简述>`、`perf/<模块>-<简述>`、`docs/<简述>`；
   - 严禁对 `main` 或公共分支执行 `git push --force`、`git reset --hard`；
   - **所有涉及🔴红区文件（特别是表映射编辑器与迁移引擎）的 PR，必须由核心维护人 Code Review 通过后方可合入 `main`**。
2. **敏感文件与工作区严查**：
   - 提交前执行 `git status --short`，**严禁提交** `data/`（含 `.secret.key`、`meta-store.json`、H2/MapDB/日志/备份）、`backend/target/`、`frontend/dist/`、`frontend/node_modules/`、`drivers/*.jar` 以及任何临时脚本、截图或明文账号密码。
3. **规范化中文 Commit Message**：
   - 必须使用中文 Conventional Commits 格式：`<前缀>: <中文改动说明>`（前缀：`feat:`、`fix:`、`refactor:`、`perf:`、`style:`、`docs:`、`chore:`）；
   - Windows PowerShell 5.1 下提交建议用 UTF-8 无 BOM 文件传参（`git commit -F <msgFile>`），提交后用 `git log -1 --oneline` 回读确认中文无乱码。

---

## 8. 团队同事使用 AI 工具的推荐开场提示词模板

新同事在使用 Claude Code / Cursor / Codex / Copilot / Antigravity 开始一个新需求或修 Bug 时，建议在第一条对话直接粘贴以下前置提示：

```text
请先完整阅读仓库根目录的 AGENT_DEV_GUIDE.md 和 AGENTS.md。
本次任务目标：<写清楚你的需求或 Bug 现象>

请严格按以下顺序工作：
1. 先分析涉及的文件属于 AGENT_DEV_GUIDE.md 中的哪一个风险区（红区/黄区/绿区），说明影响范围、契约兼容性与性能影响，给出最小改动方案，等我确认后再改代码；
2. 严禁顺手重构无关代码，严禁使用 Java 9+ 语法，严禁违反 Linear/Catalyst 前端视觉规范；
3. 如果涉及表映射编辑器/表达式/引擎代码，必须同步检查编解码、快路径、即时预览、前后端校验、列裁剪与血缘的一致性；
4. 修改完成后必须运行前后端编译与自动化测试（含相关性能回归），打包验证并列出变更清单与验证结果。
```

---

## 9. 提交 PR 前 10 项强制自检 Checklist

- [ ] 是否已确认改动范围最小，未顺手改动无关功能或删除防御性守卫？
- [ ] 若改动涉及🔴红区（表映射配置器 / 转换引擎 / 查库引擎 / 管控库 / 方言 SPI），是否已提前对齐方案？
- [ ] 是否保证老任务 `dsl_json`、旧版管控库、旧配置 JSON **100% 向下兼容**？
- [ ] 后端代码是否 100% 符合 **JDK 1.8** 语法与跨平台路径/流关闭规范？
- [ ] 若改动表映射表达式或推导能力，是否已同步检查 **编码、解码、快路径、即时预览、校验、列裁剪、血缘** 全链路？
- [ ] 若改动管控库表结构，是否严格追加至 `INCREMENTAL_MIGRATIONS` 且未修改 V1 基线 `CREATE TABLE`？
- [ ] 前端是否严格遵循 Linear/Catalyst 浅色令牌、`lucide-react` 图标、24 栅格对齐及删除二次确认？
- [ ] `npx tsc --noEmit`、`npm run build`、`mvn test`（289+ 项）是否全部 0 错误通过？涉及引擎时性能基准是否无退化？
- [ ] 单 Fat JAR 是否已在 `8899` 端口启动并通过 `/api/system/info`、静态资源一致性与浏览器实际操作验收？
- [ ] `git status --short` 是否确认无 `data/`、密钥、临时脚本或明文密码混入，Commit Message 中文无乱码？
