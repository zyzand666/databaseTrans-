# DB Migrator · 异构数据库可视化迁移平台

> 面向信创替代、老系统重构与政企核心库平滑割接的**一站式异构数据库可视化迁移平台**。  
> 以**单 Fat JAR（内嵌 React 前端 + 零外部中间件依赖）**交付，支持 **Oracle / 达梦 DM8 / openGauss / GaussDB / PostgreSQL / MySQL / H2** 之间的全量/增量并行迁移、结构改造（1:1 / 1:N / N:1 / M:N / 行炸裂 / UNION / 自定义 SQL）、实时样例调试、零提交沙盒试跑（Dry-Run）、DAG 编排、脏数据闭环修复、L1/L2/L3 数据核验以及原生 **MCP Server（AI 助手协同配置）**。

---

## 目录

- [核心能力全景](#核心能力全景)
- [系统架构与迁移工作流](#系统架构与迁移工作流)
- [数据库方言支持矩阵](#数据库方言支持矩阵)
- [技术栈与目录结构](#技术栈与目录结构)
- [快速开始](#快速开始)
  - [环境要求](#环境要求)
  - [一键打包与单 JAR 启动](#一键打包与单-jar-启动)
  - [前后端分离开发模式](#前后端分离开发模式)
  - [外部 JDBC 驱动热加载与管控库热切换](#外部-jdbc-驱动热加载与管控库热切换)
- [表映射配置器与 DSL 能力详解](#表映射配置器与-dsl-能力详解)
- [高性能迁移引擎与生产可靠性](#高性能迁移引擎与生产可靠性)
- [大规模项目治理（50–300 张表）](#大规模项目治理50300-张表)
- [内置 MCP Server（AI 助手接入）](#内置-mcp-serverai-助手接入)
- [关键配置参数参考](#关键配置参数参考)
- [测试、规范与文档索引](#测试规范与文档索引)

---

## 核心能力全景

### 1. 可视化表映射配置器（Mapping Editor）
- **全拓扑结构改造**：原生支持 `1:1`、`1:N`（按路由条件分流拆表）、`N:1`（多表 `LEFT/INNER JOIN` 合并）、`M:N`、`ROW EXPLODE`（按分隔符/JSON 数组/多列逆透视炸裂成子表多行）、`UNION ALL`（多源表结构对齐合并）与 `CUSTOM_SQL`（只读查询安全校验）。
- **宽表高性能编辑**：基于 `@tanstack/react-virtual` 虚拟滚动 + 点击即编辑 + 路径级结构共享 `O(1)` 局部渲染，轻松应对 100–200+ 列超宽表。
- **所见即所得的调试体验**：
  - **实时样例预览 & Flash Fill 魔术填充**：双击样例输入期望输出，自动反推转换规则或一键生成枚举字典；
  - **样例狙击（Sample Sniper）**：支持自定义 `WHERE` 条件定向抓样、固定样例行与回放；
  - **源列数据画像（Source Profile）**：实时探测空值率、UTF-8 字节/字符最大长度、脏字符（`\0`/换行）、敏感信息、一键建议扩宽目标列 `ALTER TABLE` DDL；
  - **CodeMirror 6 表达式 IDE**：85+ 内置 Aviator 函数与中文注释自动补全、多行缩进保留、大小写/别名容错变量监视、边界覆盖与目标列字节上限实时预警；
  - **零提交沙盒试跑（Dry-Run）**：真实连接目标库在事务内执行写入后强制 `ROLLBACK`，支持列裁剪对齐、DM8 自增处理、分页全局行号精准报错定位、改名列 Diff 高亮及宽表列过滤（全部列 / 仅看报错列 / 仅看变更列）。
- **版本安全与强交互**：30 步 Undo/Redo、3s/30s 静默自动保存 + 本地草稿保护、语义化快照 Diff & Cherry-Pick、强制保存草稿版本（`forceSave`）、`Shift+Click` 区间连选、方向键/Tab 键盘流、单行克隆规则、切换源/目标表防误操作保护、可视化连线 X-Ray（`VisualFieldMapper`）。

### 2. 高性能异构迁移引擎
- **编译期表达式热点优化**：`PreparedTransformPlan` 预编译 DSL，对 `snowflake()`、`uuid()`、`now()`、`seqNext()`、`$ctx.*`、`idLookup()` 与直连列走零反射快路径，结合零分配 `ReusableRowEnv`。
- **端到端流式背压**：有界 `ArrayBlockingQueue` 读→转背压 + 双缓冲异步写（Async Writer）、大对象（CLOB/BLOB）自动限流降批、异常写自动二分定位脏行。
- **千万级跨表主键对照（`IdMapStore`）**：基于 MapDB 落盘 KV 存储，支持数值与字符串/UUID 新主键，按项目维度持久化保留，支持后续子表单独补跑与增量批次复用 `idLookup()`。
- **1:N 外键事务有序性**：多目标拆表时按目标声明顺序齐刷提交，避免子表先于父表提交触发外键约束失败。
- **增量水位线与断点续传**：毫秒级精度水位线窗口、`JOIN` 场景水位线查询、断点续传锁定上界防漏数，支持暂停/继续/取消。

### 3. 端到端四步流水线工作台（50–300 表规模化治理）
- **Step 01 · 数据准备与体检（PreImport / DDL）**：表结构差异预检（持久化保存）、一键异构 DDL 建表（支持 `DROP IF EXISTS` 与 `JSON/JSONB/UUID/TINYINT/SMALLINT` 精确映射）、建表后直达批量生成 1:1 映射。
- **Step 02 · 表映射与 DAG 编排**：
  - 智能多维表/列匹配 + 项目映射记忆复用；
  - **大规模批量运营**：批量启停、**批量改配置**（`writeMode`/`preCleanMode`/`batchSize`/`parallelShards`/`maxDirtyRows`/`whereClause`/`onExceedLen`）、**一键全项目批量体检（Batch Lint）**、克隆任务、跨环境 JSON 导入导出；
  - **DAG 拓扑画布 & 血缘 X-Ray**：基于 `@xyflow/react`，支持环检测、波次自动布局、「仅看有依赖节点」筛选、按 `ID_MAP`/`dbLookup` 自动推演依赖连线、选中下游子树执行、全项目表级与字段级三栏血缘穿透与覆盖率审计。
- **Step 03 · 实时执行监控**：SSE 实时进度与指标流、分片矩阵（支持失败分片过滤与详情穿透）、任务耗时/脏数据瓶颈排序、每张任务卡直达映射编辑器、**按最新配置一键重跑失败任务（可选含下游子树）**。
- **Step 04 · 脏数据修复与 L1/L2/L3 核验**：
  - `(目标表 · 错误类型)` 聚合聚类、闪电单条修复台（自动定位出错列 + SQL `NULL` 开关 + `Ctrl+Enter` 连续修）；
  - **规模化脏数据闭环**：支持修改映射/字典后基于 `source_row_json` **批量重算并重放**、**批量列补丁重放**（截断/去空白/设固定值/置空），严格遵循任务实际 `writeMode`；
  - **多层级核验**：L1 行数核对、L2 数值 `SUM/MIN/MAX` 汇总核对、L3 抽样行级字段 Diff，支持按选定/失败表局部复核、导出 UTF-8 BOM CSV 与含 L3 差异摘要的 HTML 验收报告。

### 4. 企业级运维治理与 AI 集成
- **数据源与 SSH 隧道**：支持直连与 JSch SSH 跳板机隧道、AES-GCM 密码加密存储、批量连通性测试、Schema/表/列/索引元数据浏览。
- **管控库零停机热切换**：默认内嵌 H2 开箱即用，支持在 Web 界面一键将数据平滑迁移至外部 DM8 / openGauss / PostgreSQL / MySQL / Oracle 管控库，内置「V1 基线 + V2+ 增量」DBA 建表 SQL 导出工作台。
- **项目晋级与字典治理**：支持**一键克隆批次**（重映射源/目标数据源与 Schema，助力 Dev → Test → Prod 晋级）；字典支持全局/项目作用域、删除前任务引用检查、JSON 导入导出；完整审计日志支持时间范围筛选与 CSV 导出。
- **内置 MCP Server**：支持 Streamable HTTP (`/mcp`) 与 SSE (`/mcp/sse`) 双协议，提供 11 个面向 128k 上下文优化的高内聚工具，让 Claude / Cursor / Antigravity 等 AI 助手直接协助查表结构、设计映射、跑 Dry-Run 与排查脏数据。

---

## 系统架构与迁移工作流

```mermaid
flowchart LR
    subgraph UI["前端交互层 · React 18 + AntD 5 + Geist Zinc"]
        DS["数据源 & 字典 & 管控库"]
        WS["四步工作台: 准备 -> 映射/DAG -> 监控 -> 脏数据/核验"]
        ED["全屏表映射编辑器 (虚拟滚动 / CodeMirror / VisualMapper / Dry-Run)"]
        MCPUI["MCP Hub / 性能调优 / 审计日志"]
    end

    subgraph API["控制面 · Spring Boot 2.7 + MyBatis-Plus"]
        CTRL["REST Controllers + SSE Stream + MCP Server"]
        SVC["MappingJob / Project / Lineage / Coverage / DDL / Verify / Dirty Services"]
        META["MetaStore (内嵌 H2 或外部 DM8/openGauss/PG/MySQL/Oracle)"]
    end

    subgraph ENGINE["数据面 · 高性能并行迁移引擎"]
        ORCH["BatchOrchestrator (DAG 拓扑调度 / 水位线 / 信号量流控)"]
        SPLIT["SplitStrategy (Oracle ROWID / 数值主键大整数分片)"]
        PIPE["ShardPipelineWorker (有界背压队列 + 双缓冲异步写)"]
        TRANS["TransformEngine (Aviator 5.4 + 快路径 + MapDB IdMapStore)"]
        SPI["DbDialect SPI (Oracle / openGauss / PG / DM8 / MySQL / H2 / Generic)"]
    end

    UI <--> CTRL
    CTRL <--> SVC
    SVC <--> META
    SVC --> ORCH
    ORCH --> SPLIT --> PIPE
    PIPE <--> TRANS
    PIPE --> SPI
```

**典型 4 步割接闭环：**
1. **接入数据源**（源库 + 目标库，可选 SSH 跳板机）→ 创建迁移批次（Project）；
2. **Step 01 准备**：执行前置体检、按需用 DDL 迁移一键建目标表；
3. **Step 02 编排与映射**：批量生成 1:1 任务 + 手动精雕复杂 1:N / N:1 / 炸裂 / UNION 任务 → 实时样例 + Dry-Run 沙盒试跑 + 全项目批量体检 → 配置 DAG 依赖；
4. **Step 03–04 执行与验收**：启动批次实时观测分片与 TPS → 失败任务修改映射后一键按最新配置重跑 → 脏数据聚类重算重放 → 执行 L1/L2/L3 核验并导出验收报告。

---

## 数据库方言支持矩阵

| 数据库 / 方言 | `dbType` 标识 | 源端并行分片策略 | 目标端高速写入 | `UPSERT` / `SKIP_DUPLICATE` | 序列 / 自增同步 | 异构 DDL 建表 |
|---|---|---|---|---|---|---|
| **Oracle** (10g–19c) | `ORACLE` | `DBA/USER_EXTENTS` 物理 ROWID 切分（含分区/子分区）+ 主键范围 | JDBC Batch | JDBC Batch + 二分去重 | 读取支持 | 作为源端全面支持 |
| **openGauss / GaussDB** | `OPENGAUSS` / `GAUSSDB` | 数值主键 `BigInteger` 范围分片（含 `WHERE` 与子查询安全注入） | 零中间字符串流式 `CopyIn` + 二分脏行隔离 | `pg_temp` 临时表 `CopyIn` + `ROW_NUMBER()` 去重 `MERGE` / `ON DUPLICATE KEY` | `pg_get_serial_sequence` + `setval` | 作为源/目标全面支持 |
| **PostgreSQL** | `POSTGRESQL` / `PG` / `POSTGRES` | 数值主键范围分片 | `CopyManager` 流式 `COPY` | 临时表 `COPY` + `ON CONFLICT DO UPDATE/NOTHING` | `setval` 自动对齐 | 作为源/目标全面支持 |
| **达梦 DM8** | `DM8` / `DM` / `DAMENG` | 数值主键范围分片 | JDBC Batch + 自动 `SET IDENTITY_INSERT ON/OFF` | 多行 `UNION ALL` `MERGE INTO` 快路径 + `SELECT IN` 去重 | `ALTER SEQUENCE` + `IDENT_CURRENT` | 作为源/目标全面支持 |
| **MySQL / MariaDB** | `MYSQL` | 数值主键范围分片（Catalog 元数据适配） | JDBC Batch | JDBC Batch + 二分去重 | 基础支持 | 源端支持 |
| **H2** | `H2` | 数值主键范围分片 | JDBC Batch | `MERGE INTO ... KEY (...)` | Identity Restart | 沙盒/演示内置支持 |
| **其他 JDBC 数据库** | `GENERIC` | 数值主键范围分片 / 单流 | `GenericJdbcBulkWriter` | 二分去重 | 基础支持 | — |

> 说明：项目内置 `ojdbc8`（含 `orai18n`）、`opengauss-jdbc`、`postgresql`、`h2` 及 `backend/libs/DmJdbcDriver8.jar`；如需接入 MySQL、Kingbase、OceanBase 等其他驱动，直接将驱动 JAR 放入 `./drivers/` 目录并在页面「驱动管理」热加载即可，无需重启服务。

---

## 技术栈与目录结构

### 技术栈
- **后端**：Java 8 · Spring Boot `2.7.18` · MyBatis-Plus `3.5.5` · HikariCP · AviatorScript `5.4.3` · MapDB `3.0.9` · JSch `0.2.17` · Embedded H2
- **前端**：React `18.3` · TypeScript `5.6` · Vite `5.4` · Ant Design `5.22`（Vercel Geist / shadcn Zinc 极简浅色工程风）· `@tanstack/react-virtual` · `@xyflow/react` `12.4` · CodeMirror 6 · `lucide-react`

### 目录结构
```text
databaseTrans/
├── pom.xml                             # Maven 父 POM
├── AGENTS.md                           # 前端 Geist 视觉规范、打包重启流程与管控库演进规范
├── README.md                           # 项目说明文档
├── docs/
│   ├── design-v1.md                    # 架构设计文档
│   ├── detailed-design.md              # 详细设计说明书
│   └── sql/V1__init_meta_schema.sql    # 管控库 V1 基线建表脚本
├── drivers/                            # 运行期外部 JDBC 驱动热加载目录（.gitignore 忽略 JAR）
├── data/                               # 运行期工作目录（本地 H2/MapDB/密钥/日志，.gitignore 排除）
├── backend/
│   ├── pom.xml                         # 单 Fat JAR 打包配置（自动嵌入 frontend/dist -> static/）
│   ├── libs/DmJdbcDriver8.jar          # 达梦 DM8 JDBC 驱动（编译依赖）
│   └── src/
│       ├── main/java/com/company/migrator/
│       │   ├── common/                 # AES-GCM 加密、雪花 ID、统一错误码与异常拦截
│       │   ├── config/                 # 管控库热切换数据源、V1/V2+ 幂等建表、线程池与缓存配置
│       │   ├── controller/             # 16 个 REST & SSE 控制器
│       │   ├── datasource/             # 动态连接池、外部驱动热加载、SSH 隧道管理
│       │   ├── dto/                    # DSL 模型与任务摘要 DTO
│       │   ├── engine/                 # BatchOrchestrator / ShardPipelineWorker / TransformEngine / DryRunExecutor / IdMapStore / SourceSqlBuilder / SourceDataProfiler / SmartMetadataMatcher
│       │   ├── mcp/                    # 内置 MCP Server 控制器与 11 个工具实现
│       │   ├── preimport/              # 预检与前置临时表导入引擎
│       │   ├── service/                # 核心业务服务（Job/Project/Dict/Metadata/DDL/Lineage/Coverage/Verify/Dirty/Tuning/MetaStore）
│       │   └── spi/                    # DbDialect SPI 及 Oracle/openGauss/DM8/H2/Generic 实现
│       └── test/java/com/company/migrator/   # 10 个测试类、33 个单元与端到端集成测试
└── frontend/
    ├── package.json
    ├── vite.config.ts
    └── src/
        ├── App.tsx                     # 导航壳层、路由与面包屑
        ├── styles.css                  # Geist Zinc 设计令牌与全站样式
        ├── theme/                      # AntD 5 Geist Theme Token 与三档字号缩放 Context
        ├── api/client.ts               # 全量 REST API 封装与缓存失效管理
        ├── types/migrator.ts           # 全量前后端 TypeScript 类型契约
        ├── pages/                      # 全局页面（概览/数据源/字典/批次/工作台/映射编辑器/调优/管控库/MCP/审计）
        └── components/
            ├── ui/                     # GeistUI 原语（PageHeader / KpiCard / StatusPill）
            ├── editor/                 # 24 个映射编辑器专职组件（虚拟网格/表达式 IDE/Dry-Run/画像/快照 Diff/连线视图等）
            └── workspace/              # 10 个工作台核心组件（DAG 编排/批量生成/DDL 建表/执行监控/脏数据核对/血缘/覆盖率等）
```

---

## 快速开始

### 环境要求
- **JDK**：Java 8（推荐 `1.8.0_202+`）
- **Maven**：`3.6+`
- **Node.js**：`18+`（仅修改前端代码重新构建 `frontend/dist` 时需要）

### 一键打包与单 JAR 启动

1. **构建前端静态资源**：
   ```bash
   cd frontend
   npm install
   npx tsc --noEmit
   npm run build
   ```

2. **打包后端单 Fat JAR**（Maven 会自动把 `frontend/dist` 打入 JAR 内 `static/`）：
   ```bash
   cd ..
   # 完整打包并运行全部 33 个后端单元/集成测试
   mvn clean package

   # 或跳过测试快速打包
   mvn clean package -DskipTests
   ```

3. **启动服务（默认 `8899` 端口）**：
   ```bash
   java -Xms512m -Xmx2g -jar backend/target/db-migrator-app.jar --server.port=8899
   ```

4. **访问平台**：
   - Web 控制台：http://127.0.0.1:8899
   - 健康检查接口：http://127.0.0.1:8899/api/system/info
   - 平台内置「一键初始化演示沙盒」功能，可在数据源/项目页直接体验老订单、1:N 拆表、JOIN、炸裂、脏数据修复完整闭环。

### 前后端分离开发模式

```bash
# 终端 1：启动后端（8899 端口）
cd backend
mvn spring-boot:run

# 终端 2：启动 Vite 前端热更新服务（自动代理 /api 与 /mcp 到 8899）
cd frontend
npm run dev
```

### 外部 JDBC 驱动热加载与管控库热切换
- **新增外部驱动**：将 JDBC 驱动 JAR（如 `mysql-connector-j-*.jar`）放入 `./drivers/` 目录，或在 Web 端「数据源管理 → 驱动管理」上传并重载，立即生效。
- **切换外部管控库**：首次启动默认使用 `./data/mig_meta.mv.db`（内嵌 H2）。生产环境推荐在左侧导航 **「系统管控库」** 页面配置外部 DM8 / openGauss / PostgreSQL / MySQL / Oracle 库：
  - 支持在线导出 **PART 1（V1 基线建表脚本）+ PART 2（V2+ 增量变更脚本）** 交由 DBA 审核执行；
  - 支持零重启一键将现有配置数据热迁移并切换到外部管控库，配置持久化于 `./data/meta-store.json`。

---

## 表映射配置器与 DSL 能力详解

### 支持的映射模式
| 源端模式 (`source.mode`) | 典型场景 |
|---|---|
| `SINGLE` | 单表 1:1 迁移、单表按条件拆多表（1:N）、单表行炸裂（1:N） |
| `JOIN` | 主表关联多张扩展表（`LEFT JOIN` / `INNER JOIN`）合并写入（N:1 / M:N） |
| `UNION` | 多张历史分表/多源表按结构对齐合并（支持自动补齐 `NULL` 与方言 `CAST`） |
| `CUSTOM_SQL` | 复杂汇总/CTE/窗口函数查询作为源数据（内置剥离注释与字符串字面量的只读 SQL 安全校验） |

### 字段映射方式（`fieldMappings[].mode`）
- `DIRECT`：直连映射，支持叠加清洗算子链与默认值（`defaultVal`）；
- `CONST`：常量映射（内置目标列字节/字符容量校验）；
- `DICT`：数据字典转码（未命中按 `defaultVal` 兜底，无默认值时前后端一致落库 `NULL`）；
- `EXPR`：Aviator 表达式计算，支持多行脚本、上下文变量与跨表查询。

### 内置常用 Aviator 函数与清洗算子
- **主键与跨表关联**：`snowflake()`、`uuid()`、`uuid32()`、`seqNext('table_or_seq')`、`idLookup('DOMAIN', oldKey)`、`dbLookup('target_table', 'return_col', 'match_col', keyVal)`
- **上下文与炸裂变量**：`$ctx.<varName>`（行级上下文变量，适合 1:N 共用同一新主键）、`$item`（炸裂当前元素）、`$explodeIdx`（炸裂 0-based 序号）、`$explodeCol`（多列逆透视来源列名）
- **逻辑与字典**：`dict('DICT_CODE', val)`、`decode(...)`、`ifElse(cond, a, b)`、`ifNull(a, b)`、`ifBlank(a, b)`、`coalesce(...)`
- **字符串/脱敏/哈希/JSON**：`concat`、`substr`、`left`、`right`、`lpad`、`rpad`、`replace`、`regexReplace`、`splitGet`、`mask`、`md5`、`sha256`、`jsonGet(jsonStr, 'a.b[0].c')`
- **数值与金额**：`toInt`、`toLong`、`toDecimal`、`round`、`yuanToFen`、`fenToYuan`
- **日期时间**：`now()`、`today()`、`timestamp()`、`fromTimestamp`、`parseDate`、`formatDate`、`dateAdd`、`dateDiff`、`year`、`month`、`day`
- **内置清洗算子（`transforms`）**：`TRIM`、`UPPER`、`LOWER`、`STRIP_NUL`、`REMOVE_NEWLINE`、`EMPTY_TO_NULL`、`ZERO_TO_NULL`、`STRIP_TRAILING_ZERO`、`MASK_PHONE`、`MASK_IDCARD`、`TO_INT`、`TO_LONG`、`TO_DECIMAL(scale)`、`YUAN_TO_FEN`、`FEN_TO_YUAN`、`FORMAT_DATE(fmt)`、`NULL_TO_DEFAULT`、`NULL_TO_SPACE`、`NULL_TO_EMPTY`、`NULL_TO_ZERO`

---

## 高性能迁移引擎与生产可靠性

- **列裁剪（Projection Pushdown）**：基于 Aviator AST 静态变量提取，源端 SQL 仅查询实际参与映射、路由、炸裂、上下文与主键对照的列，大幅降低宽表网络 IO。
- **双阈值脏数据熔断**：支持按绝对条数（`maxDirtyRows`）与比例（`maxDirtyRatio`，预热 100 行后生效）自动熔断，脏数据批量落库（超阈值自动溢出至 `./data/dirty/*.jsonl` 永不静默丢弃）。
- **时区与精度保护**：带时区偏移（`Z` / `+08:00`）的 `TIMESTAMP`/`TIMESTAMPTZ` 按真实 Instant 转换不发生时区偏移，纯 `DATE` 保留日历日期；`DECIMAL(p, s)` 写入前自动按 `onExceedLen`（`ERROR`/`TRUNCATE`）执行精度校验；Oracle/DM8 自动按 UTF-8 `BYTE` 长度校验。
- **在线性能调优**：支持在「引擎性能调优」页面按场景模板（均衡 / 内网高速 / SSH 隧道稳健 / 低内存）动态调整并发任务数、分片并发、SSH 并发上限、批次大小与异步写开关。

---

## 大规模项目治理（50–300 张表）

- **批量改配置**：在工作台任务列表勾选任意批任务，一键批量修改 `writeMode`、`preCleanMode`、`batchSize`、`parallelShards`、`maxDirtyRows`、`whereClause`、`onExceedLen`。
- **批量体检（Batch Lint）**：一键扫描全项目或选定任务的全部 DSL、字典引用、表达式语法与 `UPSERT` 主键完整性，生成逐任务体检矩阵并一键直达编辑器定位修复。
- **按最新配置重跑失败任务**：监控页支持直接对失败/熔断任务（可选自动级联下游子树）按最新保存配置发起补跑，告别旧快照死循环。
- **环境晋级（Dev → Test → Prod）**：支持一键克隆整个迁移批次并重映射源/目标数据源与 Schema，自动重写结构化表 Schema、过滤/重映射 `dependsOn` 并同步克隆项目私有字典。

---

## 内置 MCP Server（AI 助手接入）

平台原生内置 MCP Server（可在页面 **「MCP AI 接入中心」** 开启、生成 Bearer Token、切换只读/完整模式并在线调试）：

- **协议端点**：
  - Streamable HTTP：`POST /mcp`（推荐）
  - Legacy SSE：`GET /mcp/sse` + `POST /mcp/messages`
- **内置 11 个高内聚工具**（面向 128k 上下文深度压缩）：
  - **只读分析类**：`mig_query_platform`、`mig_inspect_metadata`、`mig_query_projects_and_dicts`、`mig_query_jobs`、`mig_query_runtime_and_audit`、`mig_design_and_dryrun`
  - **受控写配置类**（仅 `default` 模式开放，全部记录审计日志）：`mig_upsert_project`、`mig_upsert_dict`、`mig_create_mapping_job`、`mig_update_mapping_job`、`mig_batch_generate_jobs`

**MCP 客户端配置示例（Streamable HTTP）：**
```json
{
  "mcpServers": {
    "db-migrator": {
      "url": "http://127.0.0.1:8899/mcp",
      "headers": {
        "Authorization": "Bearer <在 MCP AI 接入中心生成的 Token>"
      }
    }
  }
}
```

---

## 关键配置参数参考

配置文件位于 [application.yml](backend/src/main/resources/application.yml)，支持启动参数 `--key=value` 覆盖：

| 参数 | 默认值 | 说明 |
|---|---|---|
| `server.port` | `8899` | 服务监听端口 |
| `migrator.work-dir` | `./data` | 本地工作目录（H2 管控库、AES 密钥、MapDB、脏数据溢出文件） |
| `migrator.drivers-dir` | `./drivers` | 外部 JDBC 驱动热加载目录 |
| `migrator.max-concurrent-jobs` | `4` | 同批次内最大并行迁移任务数 |
| `migrator.max-concurrent-shards` | `16` | 全局最大并行分片执行线程数 |
| `migrator.ssh-max-concurrent-shards` | `8` | SSH 隧道数据源的最大并发分片数 |
| `migrator.default-batch-size` | `5000` | 目标库默认单批写入行数 |
| `migrator.enable-column-pruning` | `true` | 开启源表列裁剪下推 |
| `migrator.enable-async-writer` | `true` | 开启读转/写入双缓冲异步解耦 |
| `migrator.enable-staging-upsert` | `true` | openGauss/PG 开启临时表高速 `COPY + MERGE` |
| `migrator.enable-client-not-null-precheck` | `true` | 写入前客户端 `NOT NULL` 预检 |
| `migrator.default-max-dirty-rows` | `10000` | 单任务默认脏数据熔断条数阈值 |
| `migrator.default-max-dirty-ratio` | `0.05` | 单任务默认脏数据熔断比例阈值（5%） |

---

## 测试、规范与文档索引

- **运行后端测试**：`mvn test`（包含 33 个单元测试与端到端迁移测试，涵盖类型转换、Aviator 函数、NULL 兜底、UNION 对齐、智能匹配、AES-GCM 加密、Schema 同步与完整 H2 端到端迁移）
- **前端类型与构建检查**：`cd frontend && npx tsc --noEmit && npm run build`
- **相关文档**：
  - [开发、Geist 视觉与交付规范](AGENTS.md)
  - [系统架构设计 v1](docs/design-v1.md)
  - [详细设计说明书](docs/detailed-design.md)
  - [管控库 V1 基线 SQL](docs/sql/V1__init_meta_schema.sql)
