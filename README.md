# DB Migrator · 异构数据库可视化迁移平台

> 面向信创替代、老系统重构与政企核心库平滑割接的**一站式高性能异构数据库可视化迁移平台**。  
> 以**单 Fat JAR（内嵌 React 前端 + 零外部中间件依赖）**交付，支持 **Oracle / 达梦 DM8 / openGauss / GaussDB / PostgreSQL / MySQL / H2** 之间的百万/千万级全量与增量并行迁移、全拓扑结构改造（1:1 / 1:N / N:1 / M:N / 行炸裂 / UNION / 自定义 SQL）、**零代码来源列智能拾取器**（含**同表目标字段联动推导 `$tgt` 与查库目标列条件**）、**项目级业务序列表发号与有序 UUIDv7**、**迁前/迁后双阶段清洗 SQL**、实时样例调试、零提交沙盒试跑（Dry-Run）、全库极值雷区体检、隐式主外键嗅探、Excel 双向协同编排、字段审阅标旗追踪、DAG 编排、脏数据闭环修复、分桶指纹二分核验 / 单行 X 光追踪以及原生 **MCP Server（AI 助手协同配置）**。

> **团队共建 / AI 辅助开发必读**：本项目已进入成熟稳定共建期，所有新加入同事及任何外部 AI 编程助手（Claude Code / Cursor / Codex / Antigravity 等）在修改代码前，**请务必先阅读 [团队共建与 AI 辅助开发守护指南（AGENT_DEV_GUIDE.md）](AGENT_DEV_GUIDE.md)**（含红/黄/绿模块风险分级、表映射核心红线、JDK 8 兼容、性能守护、打包重启及多人 Git 协作规范）。

---

## 目录

- [核心能力全景](#核心能力全景)
- [实测性能指标与压测基准](#实测性能指标与压测基准)
- [系统架构与迁移工作流](#系统架构与迁移工作流)
- [数据库方言支持矩阵](#数据库方言支持矩阵)
- [技术栈与目录结构](#技术栈与目录结构)
- [快速开始](#快速开始)
  - [环境要求](#环境要求)
  - [一键打包与单 JAR 启动](#一键打包与单-jar-启动)
  - [生产 8C32G 独享服务器推荐启动参数](#生产-8c32g-独享服务器推荐启动参数)
  - [前后端分离开发模式](#前后端分离开发模式)
  - [外部 JDBC 驱动热加载与管控库热切换](#外部-jdbc-驱动热加载与管控库热切换)
- [表映射配置器与 DSL 能力详解](#表映射配置器与-dsl-能力详解)
- [百万级高性能引擎核心优化技术](#百万级高性能引擎核心优化技术)
- [大规模项目治理（50–300 张表）](#大规模项目治理50300-张表)
- [内置 MCP Server（AI 助手接入）](#内置-mcp-serverai-助手接入)
- [关键配置参数参考](#关键配置参数参考)
- [测试、规范与文档索引](#测试规范与文档索引)

---

## 核心能力全景

### 1. 可视化表映射配置器（Mapping Editor）
- **来源列智能拾取器（`SmartSourcePicker`）与语义胶囊**：点击字段来源即可通过 **7 大零代码配置入口**完成复杂映射（无需手写脚本，所有下拉框统一支持表/列模糊搜索、中文注释、完整数据类型与 PK 标识，并内置可点击问号说明与全模式选型速查指南）：
  1. **老表字段（`DIRECT`）**：直连老表/JOIN 宽表列，并支持一键升级至主表关联、查库或字典翻译；
  2. **关联主表 ID & 1 拆多表共用（`PARENT_PK` / `SHARED_SPLIT_PK`）**：跨任务 `idLookup` 反查主表新主键，以及 **1 拆多表跨目标表主键与公式一键共用**（内置行炸裂防护与分流防跳号守卫）；
  3. **查新库表（`TARGET_LOOKUP`）**：可视化或自定义 SQL 查询目标库维表（`targetRow` / `targetSql` / `dbLookup`），**查询条件支持老表字段、本表目标字段（`$tgt.<COL>`）与固定值**；
  4. **查老库表（`SOURCE_LOOKUP`）**：只读查询与主宽表无直接关联的老库独立表/参数表（`sourceRow` / `sourceSql`），**同样支持选用本表目标字段（`$tgt.<COL>`）作为查询条件**；
  5. **联动本表字段（`TARGET_DERIVE` · `$tgt.<COL>`）**：专治「目标表 B 字段依赖本目标表已算出的 A 字段按不同取值有不同表现」场景——内置 **4 种推导模式**（**可视化分支规则** 12 种操作符 / 6 种输出类型 / 一键从样本提取枚举、**字典码表翻译**、**直接复用叠加清洗**、**自由公式**）与实时 `A → B` 推导预览条，自动 DAG 拓扑求值并实时拦截环依赖；
  6. **自动生成 ID（`ID_GEN`）**：支持**项目级业务序列表发号（`tableSeq()`，自动拼接表内前缀+按位数左补零+迁完自动回写）**、纯数字表自增（`seqNext()`）、64 位雪花 ID（`snowflake()`）、**RFC-9562 毫秒级时间递增有序 UUIDv7（`uuid7_32()` / `uuid7()`，百万行写字符主键不裂页）**及标准 UUIDv4；
  7. **固定值 / 自定义公式（`CONST_EXPR`）**：固定常量与 CodeMirror 6 Aviator 表达式 IDE（支持共享公式同步改/拆分改）。
- **全拓扑结构改造**：原生支持 `1:1`、`1:N`（按路由条件分流拆表）、`N:1`（多表 `LEFT/INNER JOIN` 合并，条件列智能补全并自动区分多表重名列）、`M:N`、`ROW EXPLODE`（按分隔符/多列逆透视炸裂成子表多行）、`UNION ALL`（多源表结构对齐合并）与 `CUSTOM_SQL`（自动切换会话默认 Schema、CTE/UNION 自动脱壳回退与只读安全校验）。
- **目标表双阶段清洗 SQL（Pre-SQL / Post-SQL）**：每张目标表支持配置**迁前清洗（`PRE`）**与**迁后清洗（`POST`）**，支持单条实时 `EXPLAIN` 预检、独立事务单独试跑、无 `WHERE` 风险提示、断点续跑自动幂等跳过护栏及零行空跑策略控制。
- **宽表高性能编辑 & 所见即所得调试**：
  - 基于 `@tanstack/react-virtual` 虚拟滚动 + 路径级结构共享 `O(1)` 局部渲染，流畅编辑 100–200+ 列超宽表；
  - **实时拓扑样例预览 & Flash Fill 魔术填充**：编辑字段规则后毫秒级按拓扑序联算 `A → B → C`；双击样例输入期望输出即可自动反推规则或一键生成字典；
  - **样例狙击（Sample Sniper）** & **源列数据画像（Source Profile）**：支持 `WHERE` 定向抓样、空值率/UTF-8 字节极值/脏字符/敏感信息探测与一键生成扩宽目标列 `ALTER TABLE` DDL；
  - **CodeMirror 6 表达式 IDE**：85+ 内置 Aviator 函数（含 `inList`、`tableSeq`、`uuid7_32`、`targetRow/Sql`、`sourceRow/Sql`）、`$ctx.` 与 `$tgt.` 双向自动补全、变量监视与边界值覆盖测试、目标列字节上限实时预警；
  - **零提交沙盒试跑（Dry-Run）**：真实连接目标库在事务内写入后强制 `ROLLBACK`，支持批量预取加速、精准报错列定位与宽表列过滤。
- **审阅协同与防误触保护**：字段审阅标旗与跨表追踪、30 步 Undo/Redo、3s/30s 静默自动保存 + 本地草稿保护、语义化快照 Diff & Cherry-Pick、强制保存草稿版本（`forceSave`）、全部删除/清空按钮二次确认防护、可视化连线 X-Ray（`VisualFieldMapper`）。

### 2. 端到端四步流水线工作台（50–300 表规模化治理）
- **Step 01 · 数据准备与一体体检（PreImport / Chaos / DDL）**：表结构差异预检 + 全库极值雷区体检一体化执行；异构 DDL 建表支持 `6×6` 跨方言精确映射、同构透传、`BPCHAR` 定长与默认值强转解析保真。
- **Step 02 · 表映射与 DAG 编排**：多维表/列智能匹配 + 映射记忆复用 + 停用骨架生成；Excel 双向协同与零真实数据外网 AI 脱敏表结构包；批量改配置与全项目批量体检（Batch Lint）；基于 `@xyflow/react` 的 DAG 拓扑编排、隐式主外键嗅探、表级/字段级三栏血缘穿透（含同表 `TARGET_DERIVE` 衍生血缘）与覆盖率审计。
- **Step 03 · 实时执行监控**：SSE 实时进度与指标流、分片矩阵详情穿透、耗时/脏数据瓶颈排序、按最新配置一键重跑失败任务（可选级联下游子树）。
- **Step 04 · 脏数据修复与多维深度核验**：`(目标表 · 错误类型)` 聚类修复台、基于 `source_row_json` 批量重算重放与列补丁重放；一键深度核验整合 L1 行数 + L2 数值汇总 + L3 行级 Diff + **分桶指纹二分核对（Bucket Fingerprint Verify）**；支持按主键**单条数据 X 光追踪（Row X-Ray）**与 CSV/HTML 验收报告导出。

### 3. 企业级运维治理与 AI 集成
- **数据源与 SSH 隧道**：直连与 JSch SSH 跳板机隧道、AES-GCM 256 位加密存储（兼容 JDK8 无损降级）、来源库/目标库/通用库用途严格隔离防误写老库、整库元数据缓存一键刷新、连接池实时监控抽屉。
- **管控库零停机热切换与自动配置备份**：默认内嵌 H2 开箱即用，支持一键热迁移至外部 DM8 / openGauss / PostgreSQL / MySQL / Oracle，内置「PART 1 V1 基线 + PART 2 增量变更」DBA 脚本导出；核心管控配置定时与变更自动压缩备份（滚动保留 100 份），支持全量/挑拣恢复。
- **在线引擎调优 & 8C32G 极限模式**：热生效调整并发任务/分片、连接池与查库 L1/L2 预热阈值，内置 4 套调优预设（含专为 8核 32G 独享服务器打造的 `DEDICATED_8C32G_TURBO` 模式）与宿主机硬件遥测。
- **内置 MCP Server**：Streamable HTTP (`/mcp`) 与 SSE (`/mcp/sse`) 双协议、11 个高内聚工具，支持 Claude / Cursor / Antigravity 等 AI 助手协同查结构、配映射、跑 Dry-Run 与排脏数据。

---

## 实测性能指标与压测基准

> 以下所有数据均来自本仓库永久回归性能基准测试套件（[TargetFieldDerivationAndPerfTest.java](backend/src/test/java/com/company/migrator/engine/TargetFieldDerivationAndPerfTest.java)、[MillionRowEngineOptimizationTest.java](backend/src/test/java/com/company/migrator/engine/MillionRowEngineOptimizationTest.java)、[OptimizationPerfBenchmarkTest.java](backend/src/test/java/com/company/migrator/engine/OptimizationPerfBenchmarkTest.java)、[LookupBatchOptimizationTest.java](backend/src/test/java/com/company/migrator/engine/LookupBatchOptimizationTest.java)）在 **JDK 1.8** 本机环境中的实测结果（100% 结果一致性校验通过，0 失败、0 内存泄漏）。

### 1. 百万行行转换与同表联动吞吐（1,000,000 行单线程 CPU/内存基准）

| 压测场景（每行 5 列，10 万行预热 + 100 万行计时） | 执行路径 | 100 万行总耗时 | 单线程吞吐 | 驻留堆增量 |
|---|---|---|---|---|
| **纯直连基线**（5 列 `DIRECT`） | 零 Aviator（`needsAviatorEnv=false`） | **`65.6 ms`** | **1,525 万行/秒** | `≤ 0 MB` |
| **同表目标列 4 列并发联动推导**（`A` 清洗 + `TGT_COL_REF` + `TGT_DICT` + 8 分支 `TGT_DECODE` + 多操作符 `TGT_RULE_CHAIN`） | **4 条零 Aviator 快路径**（`needsAviatorEnv=false`） | **`151–169 ms`** | **591–662 万行/秒** | **`0.00–0.12 MB`** |
| **综合零 Aviator 百万行快路径**（`tableSeq` + `$ctx` + `idLookup` + `uuid7_32` + `trim`） | 零 Aviator（`needsAviatorEnv=false`） | **`273.0 ms`** | **366 万行/秒** | 极低 GC |
| **复杂多列 Aviator 自由公式**（`round($tgt.AMT * $tgt.RATE, 2)` + `concat`） | 零分配 `TargetRowView`（`needsAviatorEnv=true`） | **`483–544 ms`** | **184–207 万行/秒** | **`≤ 0 MB`** |

> 关键结论：对于占业务 80%+ 的同表字段推导（等值分支、数值区间、枚举 `IN`、判空/包含、字典翻译、直接复用），编译期全部自动下沉为纯 Java 原生快路径，**相比脚本引擎提速 3.2×–3.5×，单线程轻松突破 600 万行/秒，百万行驻留堆增长近乎为 0**。

### 2. 发号器与千万级跨表键值对照吞吐

| 核心组件 | 压测规模与并发 | 实测耗时 | 实测吞吐 | 正确性与稳定性 |
|---|---|---|---|---|
| **业务序列表发号**（`TableSequenceManager`） | 8 线程 × 25,000 = **200,000 IDs** | **`21.8 ms`** | **918 万 ID/秒** | `0` 跳号、`0` 冲突，迁完精确回写 |
| **有序 UUIDv7（32 位紧凑 `uuid7_32()`）** | 4 线程并发 **50,000 IDs** | **`62.9 ms`** | **79.5 万 ID/秒** | 100% 唯一、毫秒级单调递增防 B-Tree 裂页 |
| **有序 UUIDv7（36 位标准 `uuid7()`）** | 4 线程并发 **50,000 IDs** | **`70.0 ms`** | **71.4 万 ID/秒** | RFC-9562 标准格式，单调递增 |
| **跨表键值对照写入**（`IdMapStore` · MapDB） | 写入 100k `LONG` / 100k `STRING` | `360.7 ms` / `351.6 ms` | **27.7–28.4 万行/秒** | 双域独立存储 + 自动类型晋升 |
| **跨表键值对照热读**（`IdMapStore` · 5:1 外键比） | 连续读取 **500,000 次**（`LONG` / `STRING`） | `66.7 ms` / `57.5 ms` | **750–870 万次/秒** | 20 万条热缓存 + 落盘千万级容错 |

### 3. 跨库反查三层加速对比（防 N+1 卡死与连接池死锁）

| 优化机制 | 对比场景 | 传统 N+1 耗时 / SQL 数 | 优化后耗时 / SQL 数 | 实测收益 |
|---|---|---|---|---|
| **L1 小表全量预热**（含 `$tgt.A` 键查维表） | 1,000 行查 200 行维表（3ms RTT） | `1,298 ms`（400 SQLs） | **`9 ms`**（1 次预热，转换 **0 SQL**） | **提速 144.2×**（运行时 0 库查询） |
| **L1 → L2 堆外 Mmap 溢写预热**（`OffHeapLookupStore`） | 12,000 行维表预热 + 8 线程 5 万次并发读 | 堆内全载易 OOM | 预热 `135.1 ms`，并发读 **`138.0 ms`** | **36.2 万次/秒**，支持高达 500 万行零堆压力 |
| **大表复合键分块 `Batch IN` 预取** | 400 个独立键（3ms RTT） | `1,356 ms`（400 SQLs） | **`13 ms`**（2 次批量 SQL，0 点查） | **提速 104.3×**，SQL 削减 **99.5%** |
| **PK 验证源库 `LEFT JOIN` 下推** | 2,000 行全流程（`ShardPipelineWorker`） | 2,000 次源库反查 | **`23.9 ms`**（源库反查 **0 次**） | **8.35 万行/秒**，反查完全消除 |
| **DryRun 200 行双向查库批量预取** | 同时含 `targetRow` + `sourceSql`（4ms RTT） | `1,600–3,200 ms` | **`44 ms`**（各仅 1 次批量 SQL） | **提速 36×–72×**，点击试跑秒出结果 |
| **同库小连接池死锁压测** | `pool=12` / `sameDs=true` / 2,000 行 / 2ms RTT | 易连接耗尽死锁 | **`113 ms`**，written `2000/2000` | **`0` 死锁、`0` 报错** |

### 4. 并行分片、1 拆 3 复杂拓扑与双阶段清洗 SQL（真实 JDBC 端到端）

| 端到端场景 | 数据规模与配置 | 实测耗时 | 实测吞吐 | 关键指标 |
|---|---|---|---|---|
| **多并发分片 + Pre-SQL**（8 分片并发） | 50,000 行 + 迁前清洗 | **`150 ms`**（Pre-SQL 仅 `6 ms`） | **33.3 万行/秒** | `0` 锁冲突，分片派发延迟 `24.5 μs` |
| **1 拆 3 复杂拓扑**（主表 + 扩展表 + 炸裂子表） | 5 万源行 → **15 万目标行**（4 分片） | **`195 ms`** | 源 **25.6 万/秒** · 写 **76.9 万/秒** | 共享主键 `0` 孤儿外键；分流守卫使跳号 **`19,999 → 0`** |
| **清洗 SQL 续跑护栏 & 静态安全校验** | 100,000 次调用微基准 | 续跑判跳 **`70.7 ns/op`** | **1,415 万次/秒**（校验 **30–44 万次/秒**） | 几乎零调度开销 |

> **本地一键复现全部性能压测**：
> ```bash
> mvn -pl backend test -Dtest=TargetFieldDerivationAndPerfTest,MillionRowEngineOptimizationTest,OptimizationPerfBenchmarkTest,LookupBatchOptimizationTest
> ```

---

## 系统架构与迁移工作流

```mermaid
flowchart LR
    subgraph UI["前端交互层 · React 18 + AntD 5 + Linear/Catalyst Slate & Indigo"]
        DS["数据源 / 驱动热加载 / 字典 / 管控库与自动备份"]
        WS["四步工作台: 准备体检 -> 映射/DAG -> 实时监控 -> 脏数据/深度核验"]
        ED["全屏映射编辑器 (SmartSourcePicker 7模式 / 虚拟滚动 / CodeMirror 6 / Dry-Run)"]
        MCPUI["MCP AI 接入 / 引擎性能调优 / 审计日志"]
    end

    subgraph API["控制面 · Spring Boot 2.7 + MyBatis-Plus"]
        CTRL["20 个 REST & SSE 控制器 + MCP Server"]
        SVC["MappingJob / Project / Excel / Lineage / Chaos / ImplicitFK / BucketVerify / RowXRay / Backup"]
        META["MetaStore (内嵌 H2 或外部 DM8/openGauss/PG/MySQL/Oracle)"]
    end

    subgraph ENGINE["数据面 · 百万级并行迁移引擎"]
        ORCH["BatchOrchestrator (DAG 调度 / Pre&Post-SQL / 水位线 / 小表预热)"]
        SPLIT["SplitStrategy (Oracle ROWID / 数值主键 BigInteger 分片)"]
        PIPE["ShardPipelineWorker (有界背压队列 + Batch IN 预取 + 双缓冲异步写)"]
        TRANS["TransformEngine (零 Aviator 快路径 + $tgt 拓扑求值 + OffHeap Mmap + MapDB IdMapStore)"]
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
1. **接入数据源**（源库 + 目标库 + 通用库，可选 SSH 跳板机）→ 创建迁移批次（按数据源用途严格过滤老库/新库）；
2. **Step 01 准备**：一键执行迁前检查（表结构差异 + 全库极值雷区体检），按需用 DDL 迁移一键建目标表；
3. **Step 02 编排与映射**：批量生成 1:1/骨架任务、Excel 双向协同编排或使用 `SmartSourcePicker` 精雕 1:N / N:1 / 炸裂 / UNION / 自定义 SQL / 同表 `$tgt` 联动 / 业务序列表 / 迁前迁后清洗 SQL → 实时拓扑样例 + Dry-Run 沙盒试跑 + 字段审阅标旗追踪 + 全项目批量体检 → 隐式主外键嗅探与 DAG 依赖编排；
4. **Step 03–04 执行与验收**：启动批次实时观测分片与 TPS → 失败任务修改映射后一键按最新配置重跑 → 脏数据聚类重算重放 → 执行一键深度核验（L1/L2/L3 + 分桶指纹二分核对）与单行 X 光追踪 → 导出验收报告。

---

## 数据库方言支持矩阵

| 数据库 / 方言 | `dbType` 标识 | 源端并行分片策略 | 目标端高速写入 | `UPSERT` / `SKIP_DUPLICATE` | 序列 / 自增同步 | 异构 DDL 建表 |
|---|---|---|---|---|---|---|
| **Oracle** (10g–19c) | `ORACLE` | `DBA/USER_EXTENTS` 物理 ROWID 切分（含分区/子分区）+ 主键范围 | JDBC Batch | JDBC Batch + 二分去重 | 读取支持 | 作为源/目标支持 |
| **openGauss / GaussDB** | `OPENGAUSS` / `GAUSSDB` | 数值主键 `BigInteger` 范围分片（含 `WHERE` 与子查询安全注入） | 零中间字符串流式 `CopyIn` + 二分脏行隔离 | `pg_temp` 临时表 `CopyIn` + `ROW_NUMBER()` 去重 `MERGE` / `ON DUPLICATE KEY` | `pg_get_serial_sequence` + `setval` | 6×6 矩阵全面支持 |
| **PostgreSQL** | `POSTGRESQL` / `PG` / `POSTGRES` | 数值主键范围分片 | `CopyManager` 流式 `COPY` | 临时表 `COPY` + `ON CONFLICT DO UPDATE/NOTHING` | `setval` 自动对齐 | 6×6 矩阵全面支持 |
| **达梦 DM8** | `DM8` / `DM` / `DAMENG` | 数值主键范围分片 | JDBC Batch + 自动 `SET IDENTITY_INSERT ON/OFF` | 多行 `UNION ALL` `MERGE INTO` 快路径 + `SELECT IN` 去重 | `ALTER SEQUENCE` + `IDENT_CURRENT` | 6×6 矩阵全面支持 |
| **MySQL / MariaDB** | `MYSQL` | 数值主键范围分片（Catalog 元数据适配） | JDBC Batch | JDBC Batch + 二分去重 | 基础支持 | 6×6 矩阵全面支持 |
| **H2** | `H2` | 数值主键范围分片 | JDBC Batch | `MERGE INTO ... KEY (...)` | Identity Restart | 沙盒/演示内置支持 |
| **其他 JDBC 数据库** | `GENERIC` | 数值主键范围分片 / 单流 | `GenericJdbcBulkWriter` | 二分去重 | 基础支持 | — |

> 说明：项目内置 `ojdbc8` `19.23.0.0`（含 `orai18n` 与 TNS/OOB 加固参数）、`opengauss-jdbc`、`postgresql`、`h2` 及 `backend/libs/DmJdbcDriver8.jar`；如需接入 MySQL、Kingbase、OceanBase 等其他驱动，直接将驱动 JAR 放入 `./drivers/` 目录并在页面「驱动管理」热加载即可，无需重启服务。

---

## 技术栈与目录结构

### 技术栈
- **后端**：Java 8 · Spring Boot `2.7.18` · MyBatis-Plus `3.5.5` · HikariCP · AviatorScript `5.4.3` · MapDB `3.0.9`（含自研 JDK8 安全 Mmap 卷）· JSch `0.2.17` · Embedded H2
- **前端**：React `18.3` · TypeScript `5.6` · Vite `5.4` · Ant Design `5.22`（**Linear / Catalyst · Cool Slate + Indigo 靛蓝主色锚点**四层表面景深浅色设计系统）· `@tanstack/react-virtual` · `@xyflow/react` `12.4` · CodeMirror 6 · `lucide-react`

### 目录结构
```text
databaseTrans/
├── pom.xml                             # Maven 父 POM
├── AGENT_DEV_GUIDE.md                  # 团队共建与 AI 辅助开发守护指南（红/黄/绿风险分级、核心红线与协作规范，必读）
├── AGENTS.md                           # 前端 Linear/Catalyst 视觉规范、打包重启、管控库演进与 Git 规范
├── README.md                           # 项目说明文档
├── docs/
│   ├── design-v1.md                    # 架构设计文档
│   ├── detailed-design.md              # 详细设计说明书
│   ├── excel-mapping-guide.md          # 标准 Excel 映射模板与外网 AI 脱敏包使用指南
│   └── sql/V1__init_meta_schema.sql    # 管控库 V1 基线建表脚本
├── drivers/                            # 运行期外部 JDBC 驱动热加载目录（.gitignore 忽略 JAR）
├── data/                               # 运行期工作目录（本地 H2/MapDB/堆外缓存/密钥/自动备份/日志，.gitignore 排除）
├── backend/
│   ├── pom.xml                         # 单 Fat JAR 打包配置（自动嵌入 frontend/dist -> static/）
│   ├── libs/DmJdbcDriver8.jar          # 达梦 DM8 JDBC 驱动（编译依赖）
│   └── src/
│       ├── main/java/com/company/migrator/
│       │   ├── common/                 # AES-GCM 加密（JDK8 兼容降级）、雪花 ID、统一错误码与异常拦截
│       │   ├── config/                 # 管控库热切换数据源、V1 基线 + 增量幂等建表、线程池与缓存配置
│       │   ├── controller/             # 20 个 REST & SSE 控制器（含极值体检/隐式外键/分桶核验/X光追踪/Excel 协同）
│       │   ├── datasource/             # 动态连接池、外部驱动热加载、SSH 隧道管理
│       │   ├── dto/                    # MappingJobDsl / TableSequenceConfig / 任务摘要 DTO
│       │   ├── engine/                 # BatchOrchestrator / ShardPipelineWorker / TransformEngine / LookupBatchPrefetcher / OffHeapLookupStore / Jdk8SafeMmapVolume / TableSequenceManager / PostSqlExecutor / DryRunExecutor / IdMapStore / SourceSqlBuilder / SourceDataProfiler / SmartMetadataMatcher
│       │   ├── mcp/                    # 内置 MCP Server 控制器与 11 个工具实现
│       │   ├── preimport/              # 预检与前置临时表导入引擎
│       │   ├── service/                # 核心业务服务（Job/Project/Dict/Metadata/DDL/Excel/Lineage/Coverage/Chaos/ImplicitFK/BucketVerify/RowXRay/Verify/Dirty/Backup/Branding/Tuning/TableSequence/MetaStore）
│       │   └── spi/                    # DbDialect SPI 及 Oracle/openGauss/DM8/MySQL/H2/Generic 实现
│       └── test/java/com/company/migrator/   # 38 个测试类、289 个功能/性能/端到端集成测试
└── frontend/
    ├── package.json
    ├── vite.config.ts
    └── src/
        ├── App.tsx                     # 导航壳层、自定义项目品牌标识、路由、字号缩放与连接池抽屉
        ├── styles.css                  # Linear/Catalyst 设计令牌与全站样式
        ├── theme/                      # AntD 5 Theme Token 与三档字号缩放 Context
        ├── api/client.ts               # 全量 REST API 封装与缓存失效管理
        ├── types/migrator.ts           # 全量前后端 TypeScript 类型契约
        ├── pages/                      # 全局页面（概览/数据源/字典/批次/工作台/映射编辑器/调优/管控库与自动备份/MCP/审计）
        └── components/
            ├── ui/                     # GeistUI 原语（PageHeader / KpiCard / StatusPill / MetaSelectOptions / ContextVarGuide / ModeSelectionGuide）
            ├── editor/                 # 32 个映射编辑器模块（SmartSourcePicker/sourceIntentCodec/虚拟网格/表达式 IDE/拓扑预览/Dry-Run/Pre&Post-SQL/画像/快照 Diff/连线视图等）
            └── workspace/              # 17 个工作台模块（DAG 编排/业务序列表/批量生成/Excel 协同/DDL 建表/极值体检/隐式外键/分桶核验/X 光追踪/字段审阅追踪/血缘/覆盖率等）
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
   # 完整打包并运行全部 289 个后端功能、性能与端到端测试
   mvn clean package

   # 或跳过测试快速打包
   mvn clean package -DskipTests
   ```

3. **启动服务（默认 `8899` 端口）**：
   ```bash
   java -Xms1g -Xmx4g -XX:+UseG1GC -XX:MaxGCPauseMillis=150 -jar backend/target/db-migrator-app.jar --server.port=8899
   ```

4. **访问平台**：
   - Web 控制台：http://127.0.0.1:8899
   - 健康检查接口：http://127.0.0.1:8899/api/system/info
   - 平台内置「一键体验示例」沙盒，可在项目页直接体验老订单、1:N 拆表、JOIN、炸裂、脏数据修复完整闭环。

### 生产 8C32G 独享服务器推荐启动参数
面向 4000 万级内网迁移与全量精校（8 核 32G 内存 200G 硬盘），推荐配合页面 **「引擎性能调优 → 8C32G 独享服务器极限模式」**，直接使用内置脚本 `./start-8c32g.sh start` 或以下 JVM 参数（锁定 16G 堆 + G1 16m Region + 字符串去重，预留 16G 给 OS Page Cache 加速堆外 MapDB Mmap）：
```bash
java -Xms16g -Xmx16g -XX:+UseG1GC -XX:MaxGCPauseMillis=150 -XX:G1HeapRegionSize=16m \
  -XX:InitiatingHeapOccupancyPercent=45 -XX:ParallelGCThreads=8 -XX:ConcGCThreads=2 \
  -XX:+ParallelRefProcEnabled -XX:+AlwaysPreTouch -XX:+UseStringDeduplication \
  -XX:MetaspaceSize=256m -XX:MaxMetaspaceSize=512m -XX:MaxDirectMemorySize=2g \
  -XX:+HeapDumpOnOutOfMemoryError -XX:HeapDumpPath=./data/logs/heapdump.hprof \
  -jar backend/target/db-migrator-app.jar --server.port=8899
```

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
- **新增外部驱动**：将 JDBC 驱动 JAR（如 `mysql-connector-j-*.jar`）放入 `./drivers/` 目录，或在 Web 端「数据库连接管理 → 驱动管理」上传并重载，立即生效。
- **切换外部管控库**：首次启动默认使用 `./data/mig_meta.mv.db`（内嵌 H2）。生产环境推荐在左侧导航 **「系统存储库配置」** 页面配置外部 DM8 / openGauss / PostgreSQL / MySQL / Oracle 库：
  - 支持在线导出 **PART 1（V1 基线建表脚本）+ PART 2（V2+ 增量变更脚本）** 交由 DBA 审核执行，100% 无损保留存量数据；
  - 支持零重启一键将现有配置数据热迁移并切换到外部管控库，配置持久化于 `./data/meta-store.json`。

---

## 表映射配置器与 DSL 能力详解

### 支持的源端模式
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
- `EXPR`：表达式模式（可视化拾取器自动编译生成标准可读公式并无损回显，覆盖 `PARENT_PK`、`SHARED_SPLIT_PK`、`TARGET_LOOKUP`、`SOURCE_LOOKUP`、`TARGET_DERIVE`、`ID_GEN` 与自定义脚本）。

### 内置常用 Aviator 函数、上下文变量与清洗算子
- **同表目标列与上下文变量**：
  - `$tgt.<TARGET_COL>`：引用本目标表同行已算出的目标字段最终值（自动 DAG 拓扑排序求值、零 Aviator 快路径编译、环依赖实时拦截）；
  - `$ctx.<varName>`：源行级公共临时变量（适合 1:N 拆表共享新主键/共享查库行 Map/复用复杂计算）；
  - `$item` / `$explodeIdx` / `$explodeCol`：行炸裂当前元素、0-based 序号与来源列名。
- **主键发号与跨表/跨库关联**：`tableSeq('CODE'[, width])`（业务序列表发号，自动前缀+补零+迁完回写）、`seqNext('table')`、`snowflake()`、`uuid7_32()`、`uuid7()`、`uuid32()`、`uuid()`、`idLookup('DOMAIN', oldKey)`、`dbLookup('target_table', 'match_col', keyVal, 'return_col'[, def])`、`targetSql(...)`、`targetRow(...)`、`sourceSql(...)`、`sourceRow(...)`
- **逻辑、枚举与字典**：`dict('DICT_CODE', val[, def])`、`decode(val, k1, v1, ...[, def])`、`inList(val, v1, v2, ...)`、`ifElse(cond, a, b)`、`ifNull(a, b)`、`ifBlank(a, b)`、`isBlank(v)`、`isNotBlank(v)`、`coalesce(...)`
- **字符串/脱敏/哈希/JSON**：`concat`、`trim`、`upper`、`lower`、`substr`、`left`、`right`、`lpad`、`rpad`、`replace`、`regexReplace`、`splitGet`、`length`、`mask`、`md5`、`sha256`、`jsonGet(jsonStr, 'a.b[0].c')`
- **数值与金额**：`toInt`、`toLong`、`toDecimal`、`round`、`yuanToFen`、`fenToYuan`
- **日期时间**：`now()`、`today()`、`timestamp()`、`fromTimestamp`、`parseDate`、`formatDate`、`dateAdd`、`dateDiff`、`year`、`month`、`day`
- **内置清洗算子（`transforms`）**：`TRIM`、`UPPER`、`LOWER`、`STRIP_NUL`、`REMOVE_NEWLINE`、`EMPTY_TO_NULL`、`ZERO_TO_NULL`、`STRIP_TRAILING_ZERO`、`MASK_PHONE`、`MASK_IDCARD`、`TO_INT`、`TO_LONG`、`TO_DECIMAL(scale)`、`YUAN_TO_FEN`、`FEN_TO_YUAN`、`FORMAT_DATE(fmt)`、`NULL_TO_DEFAULT`、`NULL_TO_SPACE`、`NULL_TO_EMPTY`、`NULL_TO_ZERO`

---

## 百万级高性能引擎核心优化技术

- **全栈零 Aviator 编译快路径（`PreparedTransformPlan`）**：编译期自动识别 `snowflake()`、`uuid*()`、`now()`、`seqNext()`、`tableSeq()`、`$ctx.*`、`idLookup()`、`trim(col)`、下推查库列以及 4 类同表目标推导快路径（`TGT_COL_REF` / `TGT_DICT` / `TGT_DECODE` / `TGT_RULE_CHAIN`），完全绕过脚本解释器与 `Env` 包装；复杂脚本则由零分配 `ReusableRowEnv`（含 `AliasRowView` 与 `TargetRowView`）承接。
- **跨库反查防卡死三层加速（`LookupBatchPrefetcher` + `OffHeapLookupStore`）**：
  1. **PK 验证源库 `LEFT JOIN` 下推**：满足主键唯一与类型兼容的 `sourceRow`/`sourceSql` 自动下推至源库 SQL 原生 `LEFT JOIN`，反查请求归零；
  2. **L1 内存 → L2 堆外 JDK8 安全 Mmap 溢写小表预热**：维表行数 `≤ 5 万` 进 L1 内存、`≤ 150 万`（8C32G 模式支持 500 万）单次 SQL 流式溢写至堆外 MapDB 文件（自研 `Jdk8SafeMmapVolume` 彻底杜绝 Windows JDK8 文件句柄泄漏与 `DirectByteBuffer` OOM），**同样支持以 `$tgt.A` 为参数的维表查询实现运行时 0 库查询**；
  3. **复合多列元组分块 `Batch IN` 预取 + 双层 `ChunkSlot` 缓存**：超大表按分块合并成少量 `IN (...)` 批量查询（自动兼容 SQLState 42000 退化为 `OR`），并用双层缓存防止一次性冷键冲刷高频热键。
- **列裁剪（Projection Pushdown）**：基于 AST 静态变量提取（自动忽略 `$ctx.` / `$tgt.`），源端 SQL 仅查询实际参与迁移的列，大幅降低宽表网络 IO。
- **端到端流式背压 & 异步写**：有界 `ArrayBlockingQueue` 读→转背压 + 双缓冲异步写（Async Writer）、大对象（CLOB/BLOB）自动限流降批、异常写自动二分定位脏行、1:N 多目标齐刷提交保外键有序。
- **双阈值脏数据熔断 & 精度保护**：按绝对条数（`maxDirtyRows`）与比例（`maxDirtyRatio`）双阈值熔断并支持溢出至 `./data/dirty/*.jsonl` 永不静默丢弃；时区保真、`DECIMAL(p, s)` 精度校验与 Oracle/DM8 UTF-8 `BYTE` 字节长度精准校验。
- **在线四档引擎调优**：支持在「引擎性能调优」页面热生效切换 `PRODUCTION_OPTIMAL`（默认均衡）、`LAN_HIGH_THROUGHPUT`（同机房内网极速）、`WAN_SSH_STABLE`（公网/SSH 稳健）、`DEDICATED_8C32G_TURBO`（8C32G 独享极限）四档预设，无需重启。

---

## 大规模项目治理（50–300 张表）

- **Excel 离线协同 & 外网 AI 脱敏包**：支持将全批次映射导出为标准 Excel 模板供业务/DBA 离线填写并回导校验，同时支持导出零真实数据的脱敏表结构包供外部大模型辅助设计复杂映射规则（详见 [Excel 映射使用指南](docs/excel-mapping-guide.md)）。
- **字段审阅标旗与跨表追踪**：团队协作评审时可对存疑/待确认字段打标并写批注，工作台统一汇总待审阅清单并一键跳转定位修复。
- **批量改配置 & 骨架生成**：在工作台勾选任意批任务，一键批量修改 `writeMode`、`preCleanMode`、`batchSize`、`parallelShards`、`maxDirtyRows`、`whereClause`、`onExceedLen`；批量建任务支持对未匹配/0 相似字段表自动建「停用骨架」先占位后细化。
- **批量体检（Batch Lint）与隐式外键嗅探**：一键扫描全项目 DSL、`$tgt` 环依赖与缺列、字典引用、表达式语法、清洗 SQL 安全与 `UPSERT` 主键完整性；无物理外键老库可自动嗅探隐式主外键并生成 DAG 依赖。
- **按最新配置重跑失败任务**：监控页支持直接对失败/熔断任务（可选自动级联下游子树）按最新保存配置发起补跑，告别旧快照死循环。
- **分桶指纹二分核对 & 单行 X 光追踪**：海量数据一键深度核验快速锁定缺失/多余/不一致记录，并通过 Row X-Ray 透视单条记录全链路转换细节。
- **环境晋级（Dev → Test → Prod）与自动配置备份**：支持一键克隆迁移批次并按用途校验重映射源/目标数据源与 Schema；核心管控配置定时/变更自动压缩备份（保留 100 份），支持全量或挑拣恢复。

---

## 内置 MCP Server（AI 助手接入）

平台原生内置 MCP Server（可在页面 **「AI / MCP 接入」** 开启、生成 Bearer Token、切换只读/完整模式、复制多客户端 JSON 模板并在线调试）：

- **协议端点**：
  - Streamable HTTP：`POST /mcp`（推荐，兼容通用客户端与 IDEA 插件显式 `type` 配置）
  - Legacy SSE：`GET /mcp/sse` + `POST /mcp/messages`
- **内置 12 个高内聚工具**（面向 128k 上下文深度压缩，7 只读问答/诊断 + 5 受控配置写）：
  - **Web 界面操作引导与场景答疑（1 个只读）**：`mig_query_ui_guide`（配合 `mig://guide/ui-playbook` / `mig://guide/ui-playbook/{topic}` 资源与 `guide_how_to_use` Prompt，覆盖 1 拆多表共享主键防跳号、同表 `$tgt` 联动推导、项目级业务序列表 `tableSeq`、迁前/迁后清洗 SQL 与 `EXPLAIN` 预检、全项目批量体检与字段审阅追踪、单行 X 光追踪与分桶指纹核验等高频场景，直接给出「菜单 → 按钮 → 弹窗 → 输入框」精确指引）
  - **只读分析与全栈诊断类（6 个）**：`mig_query_platform`、`mig_inspect_metadata`、`mig_query_projects_and_dicts`、`mig_query_jobs`、`mig_query_runtime_and_audit`、`mig_design_and_dryrun`
  - **受控写配置类（5 个，仅 `default` 模式开放，全部记录审计日志与快照）**：`mig_upsert_project`、`mig_upsert_dict`、`mig_create_mapping_job`、`mig_update_mapping_job`、`mig_batch_generate_jobs`

**MCP 客户端配置示例（Streamable HTTP）：**
```json
{
  "mcpServers": {
    "db-migrator": {
      "url": "http://127.0.0.1:8899/mcp",
      "headers": {
        "Authorization": "Bearer <在 AI / MCP 接入页面生成的 Token>"
      }
    }
  }
}
```

---

## 关键配置参数参考

配置文件位于 [application.yml](backend/src/main/resources/application.yml)，支持启动参数 `--key=value` 或页面「引擎性能调优」热覆盖：

| 参数 | 默认值 | 8C32G 极限预设 | 说明 |
|---|---|---|---|
| `server.port` | `8899` | `8899` | 服务监听端口 |
| `migrator.work-dir` | `./data` | `./data` | 本地工作目录（H2、AES 密钥、MapDB、堆外预热卷、自动备份） |
| `migrator.drivers-dir` | `./drivers` | `./drivers` | 外部 JDBC 驱动热加载目录 |
| `migrator.max-concurrent-jobs` | `4` | `8` | 同批次内最大并行迁移任务数 |
| `migrator.max-concurrent-shards` | `16` | `32` | 全局最大并行分片执行线程数 |
| `migrator.ssh-max-concurrent-shards` | `8` | `12` | SSH 隧道数据源的最大并发分片数 |
| `migrator.max-pool-size` | `40` | `96` | 单个动态数据源 HikariCP 最大连接数 |
| `migrator.default-batch-size` | `5000` | `10000` | 目标库默认单批写入行数 |
| `migrator.default-commit-batch-count` | `4` | `4` | 目标库合并提交批数 |
| `migrator.enable-column-pruning` | `true` | `true` | 开启源表列裁剪下推 |
| `migrator.enable-async-writer` | `true` | `true` | 开启读转/写入双缓冲异步解耦 |
| `migrator.enable-staging-upsert` | `true` | `true` | openGauss/PG 开启临时表高速 `COPY + MERGE` |
| `migrator.enable-source-lookup-join-pushdown` | `true` | `true` | 开启 PK 验证源库 `LEFT JOIN` 下推 |
| `migrator.lookup-small-table-preload-threshold` | `50000` | `500000` | 查库 L1 全内存预热最大行数阈值 |
| `migrator.lookup-off-heap-preload-threshold` | `1500000` | `5000000` | 查库 L2 堆外 MapDB Mmap 溢写预热最大行数阈值 |
| `migrator.lookup-cache-max-entries` | `200000` | `1000000` | 查库热点 LRU 缓存最大条目数 |
| `migrator.lookup-batch-size` / `lookup-composite-batch-size` | `300` / `150` | `500` / `200` | 单键 / 复合键分块 `Batch IN` 预取批量大小 |
| `migrator.default-max-dirty-rows` / `default-max-dirty-ratio` | `10000` / `0.05` | `10000` / `0.05` | 单任务脏数据绝对条数与比例双阈值熔断 |

---

## 测试、规范与文档索引

- **运行后端全量测试**：`mvn test`（包含 **38 个测试类、289 个单元、性能基准与端到端集成测试**，全面覆盖：同表 `$tgt` 联动推导与百万行快路径、百万级引擎与 JDK8 堆外 Mmap、查库批量预取与小表预热、Pre/Post-SQL 双阶段护栏、1 拆多表共享与防跳号守卫、业务序列表发号回写、6×6 异构 DDL 矩阵、类型转换、NULL 兜底、UNION 对齐、智能匹配、Excel 双向协同、字段审阅标旗、隐式外键嗅探、分桶指纹核对、单行 X 光追踪、AES-GCM 加密与完整 H2 端到端迁移）
- **前端类型与构建检查**：`cd frontend && npx tsc --noEmit && npm run build`
- **相关文档**：
  - **[团队共建与 AI 辅助开发守护指南（新同事 & AI 必读）](AGENT_DEV_GUIDE.md)**
  - [开发、Linear/Catalyst 视觉、打包与 Git 交付规范](AGENTS.md)
  - [系统架构设计 v1](docs/design-v1.md)
  - [详细设计说明书](docs/detailed-design.md)
  - [标准 Excel 映射与外网 AI 脱敏包指南](docs/excel-mapping-guide.md)
  - [管控库 V1 基线 SQL](docs/sql/V1__init_meta_schema.sql)
