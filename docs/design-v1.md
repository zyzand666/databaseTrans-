# 通用异构数据库迁移平台（首期 Oracle → openGauss）— 初版设计方案（V1.1）

> **文档状态**：V1.1（已纳入单 Jar 开箱即用部署、前端动态数据源配置及多库扩展 SPI 架构）  
> **适用场景**：异构 / 新老系统升级数据迁移（首期 Oracle → openGauss A模式，架构原生支持扩展至 MySQL、PG、达梦、人大金仓、SQL Server 等）  
> **目标规模**：单库 50GB ~ 500GB、单表千万级记录（离线批量迁移 + 断点续传）  
> **交付形态**：**单可执行 Fat JAR（前后端一体化打包 + 内嵌管控库）**，内网有 JDK 1.8 即可直接启动  
> **技术栈**：JDK 1.8 + Spring Boot 2.7 + MyBatis-Plus + React 18 + 插件化纯 Java ETL 引擎

---

## 1. 项目背景与定位

### 1.1 核心定位
本工具不是单纯的“同构库表 1:1 搬运工具”，而是面向 **新老系统重构 / 异构业务升级场景** 的**轻量级可视化 ETL 数据迁移平台**。  
它旨在解决交付实施过程中：
- 客户生产 Oracle 无法直连，仅能提供 `.dmp` 备份文件；
- 老库与新库（openGauss A 模式）的表结构差异巨大，存在大量 **多表合并（N:1）、单表拆分（1:N）与复杂多对多（M:N）** 重构需求；
- 传统手写 SQL / 存储过程迁移脚本难以维护、无法复用、缺乏进度监控、遇到脏数据整批失败、对账困难。

### 1.2 核心设计目标
1. **单 Jar 开箱即用**：前后端一体化打包为一个可执行 `.jar`，内置轻量管控库，无需额外部署 Nginx、Node.js 或外部管控数据库；扔进内网执行 `java -Xmx4g -jar db-migrator.jar` 即可打开浏览器配置中转源库与目标库并开始迁移。
2. **配置低门槛**：前端通过可视化界面（支持智能字段匹配、Excel 映射导入、抽样试跑）完成 80% 常见 M:N 映射配置，同时保留 SQL / 表达式兜底 20% 复杂逻辑。
3. **高吞吐与稳健性**：纯 Java 执行引擎，依托分片并发读 + 内存背压管道 + 数据库专属高速写入通道（如 openGauss `CopyManager`），支撑单库 500GB、单表千万级数据稳定迁移，具备**分片级断点续传**与**脏数据精准隔离**能力。
4. **面向多库平滑扩展**：底层采用 **插件化数据库方言 SPI + 中间标准类型体系（Canonical Type）+ 外置 `./drivers/` 驱动热加载**，从第一天起拒绝硬编码 Oracle/openGauss，未来新增任意关系型数据库只需扩展单个方言适配器，无需改动调度与映射核心。
5. **资产可复用**：同一老版本系统迁移到公司新产品的映射规则可打包导出为**迁移模板**，后续同类型客户项目只需微调即可复用。

---

## 2. 总体架构设计

### 2.1 系统逻辑架构

系统严格划分为 **管控面（Control Plane）** 与 **数据执行面（Data Plane）**：
- **管控面** 使用 Spring Boot + MyBatis-Plus，负责项目、数据源、DMP 导入任务、映射配置、任务调度、对账报告与运维监控。
- **数据执行面** 严禁使用 ORM 逐条读写，全部采用纯 JDBC 流式读取 + 有界队列背压 + openGauss `COPY` 通道写入。

```mermaid
flowchart TB
    subgraph JAR["单可执行 Fat JAR (java -Xmx4g -jar db-migrator.jar)"]
        subgraph FE["内嵌前端静态资源 (React 18 + TS + Ant Design + React Flow)"]
            UI1["数据源动态配置 & 前置导入(DMP等)控制台"]
            UI2["DAG 编排 & 可视化 M:N 映射编辑器"]
            UI3["抽样试跑 (Dry-Run) & 监控大盘"]
            UI4["数据对账报告 & 脏数据修复台"]
        end

        subgraph CP["管控服务层 (JDK 1.8 + Spring Boot 2.7 + MyBatis-Plus)"]
            S0["动态数据源与外置驱动管理\n(DynamicDataSourceManager + ./drivers/)"]
            S1["前置导入调度服务\n(可插拔: Oracle impdp / 旁路直连)"]
            S2["元数据采集与预检引擎\n(基于 DbDialect SPI)"]
            S3["映射 DSL 解析与模板服务"]
            S4["任务编排调度器\n(DAG 拓扑调度 / 分片状态机)"]
            S5["数据对账与死信管理服务"]
        end

        subgraph DP["纯 Java 插件化 ETL 执行引擎 (独立线程池隔离)"]
            R["分片并发 Reader\n(SPI: Oracle ROWID / 主键区间 / 通用流式)"]
            Q["有界阻塞队列\n(ArrayBlockingQueue 背压防 OOM)"]
            T["内存转换管道\n(CanonicalType / 字典 / Aviator / 号段ID)"]
            W["高速 Writer\n(SPI: openGauss COPY / MySQL Load / JDBC Batch)"]
            DLQ["错误隔离器\n(异常二分降级定位脏数据)"]
            R --> Q --> T --> W
            T -.转换异常.-> DLQ
            W -.入库异常降级捕获.-> DLQ
        end
    end

    subgraph LOCAL["本机自动生成工作目录 (./data/ & ./drivers/)"]
        META["内嵌管控库\n(H2 File / SQLite，可选切外部库)"]
        KV["本地 KV 缓存 (RocksDB/MapDB)\n千万级跨表新旧ID映射 + 脏数据溢出文件"]
        DRV["./drivers/ 外置 JDBC 驱动目录\n(扩展达梦/金仓/DB2 等免重新打包)"]
    end

    subgraph EXT["前端动态配置的外部数据库 (内网可达)"]
        SRC["源库 / 中转库\n(首期 Oracle，可扩展任意库)"]
        TGT["目标库\n(首期 openGauss A模式，可扩展任意库)"]
    end

    FE --> CP
    S0 --> DRV
    S0 --> SRC
    S0 --> TGT
    CP <--> META
    T <--> KV
    S4 --> DP
    R --> SRC
    W --> TGT
    DLQ --> META
    DLQ --> KV
    S5 --> SRC
    S5 --> TGT
```

### 2.2 单 Jar 开箱即用架构设计

为实现“一个 Jar 包扔进内网即可直接启动、所有源/目标库连接均由前端页面配置”，采用以下 4 项关键设计：

1. **前后端一体化 Fat JAR 打包**：
   - 使用 `frontend-maven-plugin`（或 CI 构建脚本）将 React `dist/` 产物自动打入 Spring Boot `classpath:/static/`；
   - 配置 SPA 路由兜底控制器（除 `/api/**` 与静态资源外全部 forward 至 `/index.html`），无需部署 Nginx，单进程提供 API + Web UI。
2. **零外部依赖的内嵌管控库 + 本地大容量缓冲**：
   - **默认内嵌管控库**：使用 **H2 File 模式**（`jdbc:h2:file:./data/mig_meta;MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE`，兼容 MyBatis-Plus，零安装，启动时由 Flyway 自动建表与版本升级）；同时支持通过 `--spring.datasource.url=...` 一键切换为外部 openGauss / PostgreSQL / MySQL 管控库。
   - **避免撑爆内嵌库**：管控库只存低频小体量元数据与分片状态；千万级跨表新旧 ID 映射表（`mig_id_map`）落盘至同级目录 `./data/idmap/{batchId}/` 的**本地嵌入 KV 存储（MapDB / RocksDB，微秒级查询且不占 JVM 堆内存）**；超阈值的脏数据溢出写入 `./data/dirty/{batchId}/` 的 JSONL 文件，任务清理时自动回收磁盘空间。
3. **全前端动态数据源管理（启动零业务库配置）**：
   - 应用启动不强绑定任何 Oracle 或 openGauss 配置；进入前端「数据源管理」即可新增/编辑任意数量的源库（中转库）与目标库，填写数据库类型、主机、端口、库名/ServiceName、账号密码及高级 JDBC 参数，支持**一键测试连通性**与加密持久化。
   - 后端维护 `DynamicDataSourceManager`：按 `datasourceId` 懒加载独立 `HikariDataSource`（设置短空闲回收与连接上限），数据源修改/删除时热关闭旧池防连接泄露。
4. **外置 JDBC 驱动动态加载（`./drivers/`）**：
   - 首期内置 `ojdbc8`、`opengauss-jdbc`（以及可选的常用开源驱动 MySQL/PG）；
   - 未来对接商业或小众国产库（达梦、人大金仓、SQL Server、DB2 等）时，运维只需将对应 JDBC `.jar` 放入主 Jar 同级的 `./drivers/` 目录，平台通过隔离 `URLClassLoader` + `DriverShim` 包装器动态注册驱动，**无需修改或重新打包主 Jar**。

### 2.3 面向未来多库扩展的插件化 SPI 架构

为避免“首期写死 Oracle → openGauss，二期加 MySQL/达梦时推倒重来”，引擎在底层彻底剥离具体数据库语法，抽象为 **`DbDialect` SPI + 中间标准类型体系（`CanonicalType`）**：

```mermaid
flowchart LR
    subgraph SRC_SPI["源端 Dialect SPI (M种)"]
        O1["OracleDialect\n(ROWID切片 / impdp)"]
        M1["MySQLDialect (扩展)\n(主键切片 / 流式fetch)"]
        D1["DamengDialect (扩展)"]
        G1["GenericJdbcDialect\n(通用兜底)"]
    end

    CORE["核心 ETL 引擎 (数据库无关)\nCanonicalType 中间类型模型\nM:N DSL / Aviator / 号段ID / 断点续传"]

    subgraph TGT_SPI["目标端 Dialect SPI (N种)"]
        OG2["OpenGaussDialect\n(CopyManager + setval)"]
        M2["MySQLDialect (扩展)\n(LOAD DATA / rewriteBatch)"]
        K2["KingbaseDialect (扩展)"]
        G2["GenericJdbcDialect\n(通用 JDBC Batch 兜底)"]
    end

    SRC_SPI --> CORE --> TGT_SPI
```

每个数据库适配器（`DbDialect`）仅需按需实现以下 **6 个正交子接口**（未实现的自动回退到 `GenericJdbcDialect` 通用实现），将 M × N 的两两组合复杂度降为 **M + N**：

| SPI 接口 | 职责说明 | 首期实现（Oracle / openGauss） | 未来扩展举例（MySQL / 达梦等） |
| :--- | :--- | :--- | :--- |
| `MetadataInspector` | 采集 Schema、表、列、主键、自增序列、索引、外键、估算行数 | Oracle 查 `ALL_TAB_COLUMNS` 等字典；openGauss 查 `pg_catalog` | 通用基于 `DatabaseMetaData`，大库按需重写字典查询 |
| `TypeMapper` | 将各库原生类型 ↔ `CanonicalType`（INT/BIGINT/DECIMAL/STRING/DATE/TIMESTAMP/CLOB/BLOB/BOOLEAN）双向标准化 | 处理 Oracle `NUMBER` / `VARCHAR2 BYTE` / `DATE` 与 openGauss A模式对齐 | MySQL `TINYINT(1)`、`DATETIME`、`UNSIGNED BIGINT` 等映射 |
| `SqlQuoter` | 标识符转义、分页语法、测试连通 SQL | Oracle / openGauss 双引号 `"` | MySQL 反引号 `` ` ``；SQL Server 方括号 `[]` |
| `SplitStrategy` | 大表并发切片策略 | Oracle 优先 `ROWID` 块级分片 + 主键区间分片 | MySQL / 达梦 / PG 等走主键范围分片或通用单分片流式读 |
| `BulkWriter` | 目标端高速批量写入 + 异常降级 | openGauss 优先 `CopyManager`（`COPY IN`）+ 异常二分降级 | MySQL 用 `LOAD DATA LOCAL INFILE` / `rewriteBatchedStatements`；其余走通用 `JdbcBatchWriter` |
| `LifecycleHook` | 迁移前/后置辅助能力（自增序列推进、外键/索引启停、前置 DMP 导入） | openGauss `setval` 重置序列；Oracle 可选 `impdp` 前置插件 | MySQL `ALTER TABLE ... AUTO_INCREMENT`；无前置导入库直接跳过 |

### 2.4 技术栈选型（严格兼容 JDK 1.8）

| 层次 | 选型方案 | 选型说明 |
| :--- | :--- | :--- |
| **后端运行环境** | JDK 1.8 + Spring Boot 2.7.x | 单 Fat JAR 启动，兼容 JDK 8 的最新长期维护稳定版 |
| **管控库与版本管理** | H2 File 模式（默认内置）+ Flyway + MyBatis-Plus 3.5.x | 零外部数据库依赖，启动自动初始化表结构；支持配置切换外部库 |
| **本地 KV 缓存** | MapDB 或 RocksDB Java | 落盘 `./data/idmap/`，支撑千万级跨表新旧 ID 映射与低堆内存占用 |
| **数据库驱动与动态加载** | 内置 `ojdbc8` + `opengauss-jdbc` + `./drivers/` `URLClassLoader` | 首期开箱即用，未来新增任意数据库驱动免重打主 Jar |
| **连接池** | HikariCP（管控库 + 动态数据源池管理器） | 业务源/目标库连接池按需懒加载、超时自动回收 |
| **表达式引擎** | AviatorScript 5.x | 轻量、编译成字节码执行（千万级行性能极高），无 Groovy 内存泄露风险 |
| **远程命令（DMP 可选）** | JSch / SSHJ | 支持跨机 SSH 调用中转 Oracle 宿主机 `impdp` 并实时拉回日志流 |
| **实时推送** | SSE（Server-Sent Events）或 WebSocket | 推送导入日志流、任务实时 TPS、进度条、告警 |
| **前端框架** | React 18 + TypeScript + Vite + Ant Design 5 | 编译产物直接内嵌进 Spring Boot JAR 静态目录 |
| **可视化编排** | `@xyflow/react`（React Flow） + AntD ProTable | DAG 任务依赖图用 React Flow；字段映射用“双栏连线 + 规则表”双视图 |
| **Excel 导入导出** | EasyExcel（后端） | 支撑实施团队导入/导出字段映射清单及脏数据清单 |

---

## 3. 端到端业务流程（6 阶段闭环）

```mermaid
flowchart LR
    P1["1. DMP 导入\n中转 Oracle"] --> P2["2. 元数据采集\n& 风险预检"]
    P2 --> P3["3. M:N 映射配置\n& 模板复用"]
    P3 --> P4["4. 抽样试跑\n(Dry-Run 预览)"]
    P4 --> P5["5. DAG 分片并发\n全量迁移"]
    P5 --> P6["6. 数据对账 &\n脏数据闭环修复"]
```

1. **阶段 1：DMP 托管导入（兼容本地/远程中转 Oracle）**
   - 考虑到应用与中转 Oracle 可能同机也可能分机部署（内网互通），提供 **3 种接入方式**：
     - **同机本地模式**：应用直接调用本机 `impdp` 进程并流式回传日志；
     - **远程 SSH 模式**：通过 SSH/SFTP 连接中转 Oracle 宿主机，在 Oracle 服务器 `DIRECTORY` 目录触发 `impdp` 并实时拉取日志流；
     - **旁路直连模式**：若运维已手动导入中转 Oracle，直接在前端绑定现有 Schema 跳过导入步。
   - **不自动创建/删除数据库用户（适配低权限普通账号）**：由用户在前端下拉选择中转 Oracle 中**已存在的目标 Schema**，工具仅用当前数据源账号生成安全的 `impdp` 参数（`REMAP_SCHEMA`、`REMAP_TABLESPACE`、`TABLE_EXISTS_ACTION=REPLACE/TRUNCATE/SKIP`、`TRANSFORM=SEGMENT_ATTRIBUTES:N`、`PARALLEL`）导入数据，无需 `CREATE USER` 或 DBA 权限；验收后支持按需勾选清理导入的表数据。
2. **阶段 2：元数据采集与迁移预检（仅做数据迁移，目标表已提前建好）**
   - 明确**不做 Oracle → openGauss 建表 DDL 翻译**，目标 openGauss 表结构由业务系统初始化脚本预先创建，工具专注数据迁移。
   - 一键扫描源 Oracle Schema 与目标 openGauss Schema 的表、列、数据类型、长度、主键/自增序列、外键、索引、注释、估算行数。
   - **自动风险预检报告**：标红提示“GBK `VARCHAR2 BYTE` 迁 UTF-8 存在超长风险的字段”、“包含 `CLOB/BLOB` 的大对象表”、“目标表存在未关闭的外键/触发器”等。
3. **阶段 3：M:N 映射配置与依赖编排**
   - 按业务域创建“映射任务单元（Mapping Job）”，配置表间依赖关系（如先迁组织机构/基础字典，再迁主业务表，再迁明细表）。
   - 通过可视化界面或导入 Excel 配置字段映射、字典转换、拆分主键生成策略。
4. **阶段 4：抽样试跑（Dry-Run）**
   - 正式迁移前，抽取源端 Top 50 / 100 条真实数据（支持指定主键值抽样）跑一遍内存转换引擎，**不落真实库**（或模拟校验目标表约束），前端以表格对比展示“源数据 → 目标表 A/B 拟写入数据”，立即暴露表达式错误、类型溢出、空值违约等问题。
5. **阶段 5：全量分片执行**
   - 按 DAG 拓扑顺序并发调度映射任务；千万级大表自动按分片并发执行；实时展示进度、速率（rows/s）、预计剩余时间（ETA）、JVM 堆内存与背压状态。
   - 支持**暂停 / 恢复 / 失败分片断点续传 / 按批次清理重跑**。
6. **阶段 6：数据对账与脏数据闭环**
   - 自动比对源与目标的总行数、关键数值列 `SUM/MIN/MAX`（如金额、数量）、随机抽样行比对，输出可导出的验收报告。
   - 脏数据不阻断全表，统一沉淀至死信表（记录源主键、原始行 JSON、目标表名、精确报错信息），支持导出 Excel 修正后重新回灌，或修复映射规则后仅重跑失败记录。

---

## 4. 核心模型设计：多对多（M:N）映射抽象

### 4.1 设计理念：统一抽象为“映射任务单元（Mapping Job）”
如果让前端直接把 100 张源表和 100 张目标表放在一张大画布里任意连线，界面会变成“蜘蛛网”，后端也无法做事务、切片和重跑控制。  
因此，本方案以 **“映射任务单元（Mapping Job）”** 为最小调度与配置颗粒度，每个 Job 统一遵循 **`Source Dataset` → `Transform Pipeline` → `Target Group`** 模型，自然覆盖全部 4 种映射场景：

| 映射类型 | 典型业务场景 | 在 Mapping Job 中的表达方式 |
| :--- | :--- | :--- |
| **1 : 1** | 老基础表迁新基础表，字段改名/值转换 | 1 张源表 → 字段转换 → 1 张目标表 |
| **N : 1（横向合并）** | 老库“订单主表 + 订单扩展表”合并为新库一张宽表 | Source 配多表 `LEFT JOIN`（主表+关联表+关联键） → 1 张目标表 |
| **N : 1（纵向合并）** | 老库按年份拆分的 `ORDER_2022/2023/2024` 合为新库一张表 | Source 配 `UNION ALL` 多源表（或建多个 1:1 Job 写同一目标表） |
| **1 : N（纵向拆表）** | 老库一张用户大宽表拆为新库“账号表 + 档案表 + 扩展属性表” | 1 张源表 → **行上下文生成统一新主键** → 多个目标表共享该外键同时写入 |
| **1 : N（横向分流）** | 老库一张单据表按 `DOC_TYPE` 路由到新库“采购单表/销售单表” | 1 张源表 → 多个目标表，每个目标表配独立 `routeCondition`（Aviator 布尔表达式） |
| **1 : N（列转行炸裂）** | 老表一行含 `MOBILE_1, MOBILE_2` 或逗号分隔标签，需拆成子表多行 | 目标表配置 `rowExplode`（按多列数组或分隔符展开为多条子记录，自动挂主表新主键） |
| **M : N（复杂多对多）** | 多张老表关联清洗后，再拆入多张新表 | Source 配多表 `JOIN` / 自定义 SQL 视图 → Transform 上下文关联 → 多目标表写入 |

### 4.2 关键难题解法：自增主键策略与 1:N / 跨表外键传递
针对新库（openGauss）普遍采用**自增主键（`SERIAL` / `BIGSERIAL` / `SEQUENCE`）**的特点，平台原生提供两种主键模式（按表级灵活配置），绝不为了拿自增 ID 而退化成低速的逐行 `INSERT ... RETURNING id`：

1. **模式 A：直接保留原 Oracle 数值 ID（优先推荐，适用于老主键为纯整数且不冲突的表）**
   - 迁移时在 `COPY` 中**显式写入老 ID**，保留所有显式/隐式外键关系（包括 JSON 字段、日志、附件、历史单号引用），外键零断链、迁移最稳。
   - 迁移完成后，引擎后置 Hook 自动推进目标表自增序列：`SELECT setval(pg_get_serial_sequence('schema.table', 'id'), COALESCE(MAX(id), 0) + 1, false) FROM schema.table;`，确保新系统上线后新增数据从最大老 ID 之后无缝自增。
2. **模式 B：重分配新自增 ID（适用于老主键非整数/UUID、N:1 多表纵向合并冲突、1:N 新拆子表、或目标表已有存量数据）**
   - **高性能号段预分配器（Sequence Block Allocator）**：执行前先查目标表当前 `MAX(id)` 与序列值，由调度器为每个分片预先划定互不重叠的连续整数号段（或按批次向序列预占号段），在 **Java 内存中使用 `AtomicLong` 连续生成新自增 ID**，再显式写入 `COPY` 通道（兼顾极速写入与连续自增语义），任务结束后统一执行 `setval` 同步序列高水位。
   - **同 Job 1:N 外键传递（`$ctx`）**：单条源记录先执行 `contextVars` 计算（如 `$ctx.newUserId = seqNext('sys_user_account')`），该行拆出的主表和子表共享 `$ctx.newUserId`。
   - **跨 Job 外键置换（`mig_id_map`）**：主表 Job 勾选“记录新旧主键映射”后，批量写入轻量映射表 `mig_id_map(batch_id, biz_domain, old_id, new_id)`，下游明细表 Job 直接通过 `idLookup('USER_ID', src.OLD_USER_ID)` 换取新自增主键；同时建议目标表酌情保留 `legacy_id` 便于上线后问题回溯。

### 4.3 映射配置 JSON DSL 示例（2 张源表 JOIN → 拆分为 2 张目标表）

前端所有可视化操作最终编译为结构化 JSON DSL，存储于管控库并供执行引擎直接解析：

```json
{
  "jobCode": "JOB_USER_MIGRATE",
  "jobName": "老客户信息合并并拆分至新账号与档案表",
  "dependsOn": ["JOB_ORG_MIGRATE"],
  "source": {
    "mode": "JOIN",
    "baseTable": { "alias": "u", "schema": "MIG_PRJ_01", "table": "OLD_CUSTOMER" },
    "joins": [
      {
        "type": "LEFT_JOIN",
        "alias": "ext",
        "schema": "MIG_PRJ_01",
        "table": "OLD_CUSTOMER_EXT",
        "on": "u.CUST_ID = ext.CUST_ID"
      }
    ],
    "whereClause": "u.IS_DELETED = '0'",
    "splitConfig": {
      "strategy": "ORACLE_ROWID",
      "splitTableAlias": "u",
      "shardCount": 16
    }
  },
  "contextVars": [
    { "name": "newUserId", "expr": "seqNext('sys_user_account')" },
    { "name": "nowTime", "expr": "now()" }
  ],
  "idMappingOutput": {
    "enabled": true,
    "domain": "USER_ID",
    "oldKeyExpr": "u.CUST_ID",
    "newKeyExpr": "$ctx.newUserId"
  },
  "targets": [
    {
      "targetId": "t_account",
      "schema": "new_app",
      "table": "sys_user_account",
      "writeMode": "COPY",
      "routeCondition": "true",
      "fieldMappings": [
        { "targetCol": "id", "mode": "EXPR", "expr": "$ctx.newUserId" },
        { "targetCol": "legacy_id", "mode": "DIRECT", "sourceCol": "u.CUST_ID" },
        { "targetCol": "username", "mode": "TRANSFORM", "sourceCol": "u.LOGIN_NAME", "transforms": ["TRIM", "LOWER", "STRIP_NUL"] },
        { "targetCol": "status", "mode": "DICT", "sourceCol": "u.STATE", "dictCode": "USER_STATUS_MAP", "defaultVal": "1" },
        { "targetCol": "create_time", "mode": "DIRECT", "sourceCol": "u.CRT_DATE" }
      ]
    },
    {
      "targetId": "t_profile",
      "schema": "new_app",
      "table": "sys_user_profile",
      "writeMode": "COPY",
      "routeCondition": "ext.ID_CARD != nil && string.length(ext.ID_CARD) > 0",
      "fieldMappings": [
        { "targetCol": "id", "mode": "EXPR", "expr": "seqNext('sys_user_profile')" },
        { "targetCol": "user_id", "mode": "EXPR", "expr": "$ctx.newUserId" },
        { "targetCol": "real_name", "mode": "TRANSFORM", "sourceCol": "u.CUST_NAME", "transforms": ["TRIM", "STRIP_NUL"] },
        { "targetCol": "id_card_no", "mode": "DIRECT", "sourceCol": "ext.ID_CARD" },
        { "targetCol": "address", "mode": "EXPR", "expr": "concat(ext.PROVINCE, ext.CITY, ext.ADDR)" }
      ]
    }
  ]
}
```

---

## 5. 纯 Java 高性能 ETL 执行引擎设计

针对 **50GB ~ 500GB、单表千万级** 的目标，引擎核心要解决四个工程问题：**不 OOM、读得快、写得快、断点可续跑且脏数据不炸库**。

### 5.1 流式背压管道（防 OOM）
- **Reader 线程**：设置 `Statement.setFetchSize(2000)` + `ResultSet.TYPE_FORWARD_ONLY` + `CONCUR_READ_ONLY`，逐批流式拉取，绝不全量加载到内存。
- **有界阻塞队列**：每个分片（Shard）配备独立的有界队列（如容量 `5000` 行或按批次打包的 `ArrayBlockingQueue<List<RowData>>`）。当 Writer 写入慢于 Reader 读取时，队列满自动阻塞 Reader（背压），使单节点 4GB JVM 堆内存即可稳定跑完千万级大表。
- **对象复用与精简结构**：数据行采用 `Object[]` 数组 + 共享列索引表（`ColumnMeta`），**禁止每行构建 `HashMap<String, Object>`**，可减少 60% 以上 GC 压力。

### 5.2 大表并发分片与断点续传
根据源表特征，自动选择分片策略（优先级从高到低）：
1. **Oracle 物理 `ROWID` 块级分片（首选，适用单表及以单表为主表的 `LEFT JOIN`）**：
   - 查询 Oracle 数据字典 `DBA_EXTENTS` / `USER_EXTENTS` + `DBMS_ROWID.ROWID_CREATE`，按数据块范围将一张千万级表切分为 N 个互不重叠的 `ROWID BETWEEN :startRowId AND :endRowId` 区间。
   - 优势：**不依赖主键类型**（哪怕源表是 UUID 主键或无主键也能均匀切片），且直接走 `ROWID` 范围扫描，极少产生随机 IO。
2. **数值主键范围分片**：查询 `MIN(id), MAX(id)` 按步长切分（支持通过采样直方图处理数据倾斜）。
3. **兜底单分片流式读取**：用于无法切片的复杂自定义聚合 SQL。

**断点续传机制**：
- 每次执行生成 `exec_batch_id`，先将所有分片信息持久化到管控表 `mig_exec_shard`（状态：`PENDING` / `RUNNING` / `SUCCESS` / `FAILED`）。
- 每个分片完成且目标端提交成功后，原子更新分片状态为 `SUCCESS`；若中途中断或部分分片失败，点击“继续运行”仅拉起非 `SUCCESS` 状态的分片。
- **重跑幂等保障**：每个分片开始前若处于 `RETRY` 状态，根据配置的幂等策略处理（如：目标表带 `mig_shard_id` 临时标记列可精准 `DELETE` 该分片脏写数据，或目标表走 `UPSERT` / 整表 `TRUNCATE` 后重跑）。

### 5.3 openGauss 高速写入与“COPY + 异常二分降级”策略
- **高速路径（99.9% 正常数据）**：
  - 使用 `opengauss-jdbc` 的 `CopyManager`（`COPY schema.table (col1, col2, ...) FROM STDIN WITH (FORMAT csv, NULL '\N', DELIMITER E'\x1f', QUOTE E'\x1e')`）。
  - 选择不可见控制字符（如 `\x1f` / `\x1e`）作为分隔符与引号，极大降低业务文本转义开销。
  - 每攒够一个微批（例如 5,000 行或 4MB 内存缓冲）提交一次 `COPY IN`，单线程吞吐可达 **3万 ~ 8万 行/秒**，8 并发轻松跑满网络或磁盘 IO。
- **容错降级路径（脏数据精准隔离）**：
  - `COPY` 的唯一短板是整批原子提交：5,000 行里只要有 1 行违反约束（如唯一键冲突、字段超长、日期非法），整批都会报错。
  - **解决方案**：捕获 `COPY` 异常后，引擎自动触发**异常降级处理器**——将该 5,000 行微批切小（二分法拆成 500 行重试 `COPY`，或直接降级为单批 100 行的 JDBC `PreparedStatement` + `SAVEPOINT` / 逐行试探写入），精准捕获报错的那几条记录，连同**源表主键值、原始行 JSON、异常栈摘要**写入管控库死信表 `mig_dirty_record`，其余正常记录照常入库！
  - 同时设置“单任务脏数据阈值（如超过 1% 或 10,000 条自动熔断暂停）”，防止映射规则配错导致产生海量垃圾错误记录。

### 5.4 目标库迁移期性能加速（前置/后置 Hook）
针对单表千万级迁移，平台提供任务级/项目级可选 Hook（由 DBA 审核后自动执行）：
- **迁移前**：禁用目标表触发器、暂缓外键约束校验（或按 DAG 先父后子）、记录并临时删除大表的非唯一二级索引。
- **迁移后**：并行重建二级索引（调大 `maintenance_work_mem`）、自动执行 `ANALYZE table_name` 更新统计信息、自动同步重置目标库 `SEQUENCE` 起始值（`SELECT setval(seq, MAX(id) + 1)`）。

---

## 6. Oracle → openGauss（A 模式）专项适配清单

openGauss A 模式对 Oracle 兼容性很好（如 `''` 等同 `NULL`、`DATE` 含时分秒、常见函数兼容），但在真实异构迁移中仍有以下 **6 个高发深坑** 必须在平台层内置防护：

| 风险点 | 具体问题表现 | 平台内置解决方案 |
| :--- | :--- | :--- |
| **1. `0x00` (NUL) 隐形字符** | Oracle 字符串列允许存入 `\u0000` 字节，写入 openGauss UTF-8 会直接报 `invalid byte sequence for encoding "UTF8": 0x00` | 转换引擎默认开启全局 `STRIP_NUL` 过滤器（可按字段关闭），自动剔除 `\0` 字节并记录统计数 |
| **2. 字节长度溢出** | Oracle `VARCHAR2(100 BYTE)` 在 GBK 下可存 50 汉字，迁至 UTF-8 openGauss 后变为 150 字节导致超长报错 | 预检阶段自动计算目标列字节安全系数（对比 `char_length * 3` 与目标定义）；支持配置“报错入死信 / 自动安全截断并告警”策略 |
| **3. `NUMBER` 精度映射** | Oracle 常见无精度 `NUMBER` 或 `NUMBER(38,0)`，在 Java 中可能映射为 `BigDecimal` 科学计数法格式 | 统一按目标列元数据精准格式化（整数去 `.0`，小数防科学计数法 `toPlainString()`） |
| **4. `CLOB / BLOB / RAW`** | 大对象走文本 `COPY` 极易引起内存膨胀及转义异常 | 引擎自动检测目标表是否含 `CLOB/BLOB/BYTEA` 列：大对象表自动降低微批大小（如 200 行/批）或自动切换为 JDBC 流式 `PreparedStatement` 批量绑定写入 |
| **5. 标识符大小写与保留字** | Oracle 未加引号默认大写，openGauss A 模式默认小写且遇保留字（如 `user`, `order`, `desc`, `level`）会报语法错 | 引擎生成的全部源/目标 SQL 及 `COPY` 列名均强制使用标准双引号转义并按元数据真实大小写对齐 |
| **6. 特殊日期与时区** | Oracle 历史脏数据偶发 `0000-00-00`、公元前日期或带时区 `TIMESTAMP WITH TIME ZONE` | 内置日期安全解析与范围合法性校验器，非法日期支持走“置空 / 默认日期 / 进死信表”三种策略 |

---

## 7. 前端可视化配置与交互设计（React）

为兼顾“易上手”和“能配复杂多对多”，前端摒弃华而不实的纯自由画布，采用 **“三层递进视图”**：

1. **第一层：项目任务编排视图（DAG 流程图 - React Flow）**
   - 节点 = 一个 `Mapping Job`（显示源表标签 → 目标表标签、数据量预估、执行状态色标）。
   - 连线 = 任务执行依赖顺序（如“基础组织表” → “用户拆分任务” → “订单合并任务”），支持自动检测循环依赖。
2. **第二层：单 Job 的源与目标配置（向导式卡片）**
   - **左侧源区**：选择模式（单表 / 多表 JOIN / 多表 UNION / 自定义 SQL）；多表模式支持可视化勾选主表、关联表、关联字段与 `WHERE` 过滤条件，一键点击“校验 SQL 并预览前 10 行”。
   - **右侧目标区**：添加 1 张或多张目标表；多目标表时可配置“行上下文变量（如新主键生成）”和每张目标表的“写入路由条件（`routeCondition`）”。
3. **第三层：字段映射编辑器（双栏连线 + 规则表格双视角）**
   - **智能自动连线**：点击“智能匹配”，系统按“完全同名 → 去下划线/驼峰匹配 → 中文注释相似度”自动完成 60%~80% 的字段连线。
   - **规则配置抽屉**：点击任意映射线/行，可叠加配置转换链（去空格、字典码表映射、日期格式转换、脱敏、默认值、Aviator 表达式，并提供表达式语法提示与在线单值测试）。
   - **Excel 双向同步**：支持“下载映射模板 Excel”和“导入 Excel 自动生成映射配置”，贴合国内项目交付中“业务分析师用 Excel 梳理新老字段对应表”的真实工作习惯。
   - **抽样试跑（Dry-Run）侧边抽屉**：不离开配置页即可一键抽样 50 条真实源数据，左右分栏直观对比源行与转换后的目标表 A / 表 B 结果，红字高亮报错字段及原因。

---

## 8. 管控库核心表结构设计（MyBatis-Plus + 内嵌 H2 / 可切外部库）

管控库默认内置 H2 File 模式（随主 Jar 自动生成 `./data/mig_meta.mv.db`，通过 Flyway 自动建表，零运维），表结构遵循标准 SQL 兼容 PostgreSQL / openGauss / MySQL，便于按需外置：

| 表名 | 用途 | 关键字段 |
| :--- | :--- | :--- |
| `mig_project` | 迁移项目管理 | `id`, `project_code`, `name`, `source_ds_id`, `target_ds_id`, `status`, `created_by` |
| `mig_datasource` | 前端动态数据源配置（密码加密） | `id`, `name`, `role` (SOURCE/TARGET/BOTH), `db_type` (ORACLE/OPENGAUSS/MYSQL/PG/DM/GENERIC...), `driver_jar`, `jdbc_url`, `username`, `password_enc`, `ext_params_json` |
| `mig_dmp_import_job` | DMP 导入中转库记录 | `id`, `project_id`, `dmp_path`, `target_schema`, `impdp_cmd`, `status`, `log_path`, `start_time`, `end_time` |
| `mig_dict_group` / `mig_dict_item` | 业务码值转换字典 | `dict_code`, `source_val`, `target_val`, `remark`（支持项目级复用与覆盖） |
| `mig_mapping_job` | M:N 映射任务单元定义 | `id`, `project_id`, `job_code`, `job_name`, `mapping_type`, `dsl_json` (TEXT/JSONB), `depends_on_json`, `version` |
| `mig_mapping_snapshot` | 映射配置历史版本快照 | `id`, `job_id`, `version`, `dsl_json`, `change_note`, `created_at` |
| `mig_exec_batch` | 迁移执行批次主表 | `id`, `project_id`, `trigger_type` (FULL/RESUME/DIRTY_RETRY), `status`, `total_read`, `total_write`, `total_dirty`, `start_time`, `end_time` |
| `mig_exec_job_run` | 单批次下各 Job 运行态 | `id`, `batch_id`, `job_id`, `status`, `read_rows`, `write_rows`, `dirty_rows`, `avg_tps`, `error_msg` |
| `mig_exec_shard` | 分片断点续传状态表 | `id`, `job_run_id`, `shard_index`, `split_range_json`, `status`, `read_rows`, `write_rows`, `dirty_rows`, `retry_count` |
| `mig_dirty_record` | 脏数据死信隔离表 | `id`, `batch_id`, `job_run_id`, `target_table`, `source_pk`, `source_row_json`, `transformed_row_json`, `error_type`, `error_msg`, `fix_status` |
| `mig_verify_report` | 数据对账报告表 | `id`, `batch_id`, `job_id`, `verify_type` (COUNT/SUM/SAMPLE), `source_val`, `target_val`, `diff_val`, `passed` |

---

## 9. 工程与运维关键考量

1. **资源隔离与并发控制**：
   - Web 请求线程池与 ETL 执行线程池严格隔离；支持全局配置“最大并发 Job 数”和“单 Job 最大并发分片数”，避免把中转 Oracle 或目标 openGauss 连接打满。
   - **演进预留**：虽然 V1.0 是单机多线程部署（最简单），但任务分片（`mig_exec_shard`）天然持久化在管控库中，后续若单机 CPU/网卡遇到瓶颈，极易演进为多节点抢占分片的 Master-Worker 分布式架构，无需推翻核心引擎。
2. **安全与脱敏**：
   - 数据源密码使用 AES-256 / SM4 加密落库；`impdp` 参数严格白名单校验，防止命令注入。
   - 转换器内置敏感字段脱敏函数（手机号、身份证、银行卡掩码），方便将生产 `.dmp` 安全迁移到测试/演练环境。
3. **项目模板化（提升公司复用价值）**：
   - 支持将整个项目的 `mig_mapping_job` + `mig_dict` 导出为 `.json` 模板包；下一次遇到同类老客户迁移，导入模板后只需重新绑定数据源并微调定制字段即可开工。

---

## 10. 分期迭代路线图（建议）

### Phase 1：MVP 核心闭环（预计 4 ~ 5 周）
- **目标**：产出可单 Jar 启动的完整应用，跑通“前端动态配数据源 → 元数据预检 → M:N 映射配置 → 高速入库 → 对账”闭环。
- **交付范围**：
  - **单 Fat JAR 一体化打包** + 内嵌 H2 管控库（Flyway 自动初始化）+ 前端动态数据源管理（含连通性测试与 `./drivers/` 驱动加载骨架）；
  - **核心 SPI 骨架**：落地 `DbDialect` / `CanonicalType` / `GenericJdbcDialect` 抽象，优先完成 `OracleDialect`（`ROWID` + 主键切片）与 `OpenGaussDialect`（`CopyManager` + 异常二分降级 + `setval`）；
  - 支持 **1:1、多表 JOIN（N:1）、一表纵拆（1:N，含自增号段预分配与行上下文 ID 传递）** 的可视化配置与 JSON DSL；
  - 抽样试跑（Top 50 预览）+ 分片级断点续传 + 基础进度监控与行数对账。

### Phase 2：工程化提效与 DMP 自动化（预计 3 ~ 4 周）
- **目标**：显著降低实施人员配置和排障成本，支撑千万级生产级交付。
- **交付范围**：
  - DMP 托管导入中转 Oracle（本地/远程 SSH `impdp` 异步执行导入用户选定的已有 Schema + 实时日志 + 可选清理已导入表）；
  - 完整 **M:N 场景增强**（横向条件分流、列转行炸裂、基于本地 RocksDB/MapDB 的跨 Job 新旧主键映射 `idLookup`、自定义 SQL 源）；
  - Excel 字段映射批量导入/导出 + 智能字段自动连线；
  - 脏数据在线修正与单批重跑闭环 + 聚合值/抽样对账报告导出 + 迁移前后索引/外键 Hook。

### Phase 3：多库生态扩展与模板平台化（按需迭代）
- **目标**：沉淀为公司级多数据库通用迁移平台。
- **交付范围**：
  - 项目级迁移模板导出/导入与版本 Diff 对比；
  - 补齐高频数据库专属优化方言插件（`MySQLDialect` 支持 `LOAD DATA`、`PostgreSQLDialect`、`DamengDialect`、`KingbaseDialect`、`SqlServerDialect` 等，其余小众库开箱走 `GenericJdbcDialect`）；
  - 可选切换外部管控库，并按需扩展 Master-Worker 多节点分布式分片调度。

---

## 11. 已确认的关键边界（归档）

1. **交付形态**：**前后端一体化单可执行 Fat JAR**，内置 H2 管控库（支持配置切外部库）与本地 KV 缓存，内网有 JDK 1.8 一行命令即可直接启动，零 Nginx/外部库部署依赖。
2. **数据源配置**：源库（中转库）与目标库连接信息**全部在前端页面动态配置**、一键测通、动态管理连接池，并预留 `./drivers/` 外置驱动热加载目录。
3. **多库扩展架构**：核心引擎彻底与具体数据库解耦，基于 **`DbDialect` SPI + `CanonicalType` 中间标准类型模型 + `GenericJdbcDialect` 通用兜底**，未来扩展新库复杂度为 `M + N` 而非 `M × N`。
4. **执行引擎路线**：纯 Java 自研插件化引擎（首期重点优化 Oracle 分片并发读 + openGauss `CopyManager` + 异常二分降级），不依赖外部大数据集群。
5. **DMP 部署形态**：作为可选的前置导入插件，同时支持**本地 `impdp`、远程 SSH 调中转机 `impdp`、以及旁路直连已导入 Schema** 三种方式；**不自动建/删 Schema**，由用户直接选择中转 Oracle 中已有的 Schema（全面适配无 DBA/建用户权限的普通账号）。
6. **目标表 DDL 范围**：目标表结构由业务侧预先建好，本工具专注**纯数据迁移与校验**，不做 DDL 语法翻译。
7. **自增主键策略**：按表支持**保留原数值 ID（后置 `setval` 同步序列）**与**内存号段预分配新自增 ID（兼顾 `COPY` 极速写入 + 同 Job `$ctx` / 跨 Job `idLookup` 维护外键）**双模式。
