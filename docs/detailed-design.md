# 通用异构数据库迁移平台 — 详细设计说明书（Detailed Design）

> **关联架构文档**：[design-v1.md](file:///d:/ai-product/databaseTrans/docs/design-v1.md)  
> **管控库 DDL 脚本**：[V1__init_meta_schema.sql](file:///d:/ai-product/databaseTrans/docs/sql/V1__init_meta_schema.sql)  
> **目标运行环境**：JDK 1.8（严格兼容，不使用 JDK 11+ 语法）  
> **交付形态**：单可执行 Fat JAR（`db-migrator-app.jar`，内嵌 React 前端 + 内嵌 H2 管控库）

---

## 1. 工程目录结构与单 Fat JAR 构建方案

### 1.1 仓库物理目录结构
推荐采用 **单仓库前后端共存 + Maven 聚合/一体化打包** 结构，开发期前后端分离热重载，发版时一条 `mvn clean package` 产出内网可直接启动的单 Jar：

```text
databaseTrans/
├── pom.xml                                  # Maven 父工程（锁死 JDK 1.8、Spring Boot 2.7.18、MP 3.5.5）
├── docs/
│   ├── design-v1.md                         # 总体架构设计方案
│   ├── detailed-design.md                   # 本文档：详细设计说明书
│   └── sql/
│       └── V1__init_meta_schema.sql         # 管控库初始化 SQL
├── frontend/                                # React 18 + TypeScript + Vite + AntD 5
│   ├── package.json
│   ├── vite.config.ts                       # 开发期 proxy /api -> http://localhost:8080
│   └── src/
│       ├── api/                             # Axios 接口封装 + SSE 客户端
│       ├── stores/                          # Zustand 全局状态
│       ├── types/                           # DSL / 元数据 / 运行态 TS 类型定义
│       ├── components/                      # 公共组件（字段连线器、Aviator 表达式编辑、DryRun 抽屉）
│       └── pages/                           # 页面模块（数据源、项目、DMP导入、DAG编排、映射编辑器、监控、对账）
└── backend/                                 # Spring Boot 后端与核心 ETL 引擎（最终打成单一 Fat JAR）
    ├── pom.xml                              # 集成 frontend-maven-plugin / maven-resources-plugin 拷贝 dist/
    └── src/main/
        ├── resources/
        │   ├── application.yml              # 默认内嵌 H2 + Flyway + 端口/线程池/目录配置
        │   ├── db/migration/
        │   │   └── V1__init_meta_schema.sql # 启动自动建表
        │   └── static/                      # 构建时自动拷入 frontend/dist/**
        └── java/com/company/migrator/
            ├── MigratorApplication.java
            ├── common/                      # Result<T>、BizException、错误码、AES-GCM 加密、Snowflake
            ├── config/                      # MyBatisPlusConfig、SpaForwardConfig、ThreadPoolConfig、JacksonConfig
            ├── controller/                  # REST API + SSE 推送端点
            ├── entity/                      # MyBatis-Plus 实体类（12 张管控表）
            ├── mapper/                      # MyBatis-Plus Mapper 接口
            ├── dto/                         # 请求/响应 DTO、DSL 模型类
            ├── service/                     # 管控面业务 Service（项目、数据源、字典、映射、模板、对账）
            ├── datasource/                  # DynamicDriverLoader、DriverShim、DynamicDataSourceManager
            ├── spi/                         # 数据库无关 SPI 接口与通用兜底实现
            │   ├── DbDialect.java
            │   ├── MetadataInspector.java
            │   ├── TypeMapper.java
            │   ├── SqlQuoter.java
            │   ├── SplitStrategy.java
            │   ├── BulkWriter.java
            │   ├── LifecycleHook.java
            │   ├── DialectRegistry.java
            │   ├── model/                   # CanonicalType、RowSchema、RowData、TableMeta、ShardSpec
            │   └── impl/
            │       ├── generic/             # GenericJdbcDialect（通用兜底）
            │       ├── oracle/              # OracleDialect（ROWID 切片、字典采集、类型规范）
            │       └── opengauss/           # OpenGaussDialect（CopyManager、二分降级、setval）
            ├── engine/                      # 纯 Java 流式 ETL 核心执行引擎
            │   ├── BatchOrchestrator.java   # DAG 拓扑调度器
            │   ├── ShardPipelineWorker.java # Reader -> BlockingQueue -> Transform -> Writer
            │   ├── TransformEngine.java     # 内置转换链 + 字典 + AviatorScript + 行上下文 $ctx
            │   ├── SequenceBlockAllocator.java # 自增主键内存号段预分配器
            │   ├── IdMapStore.java          # 本地 MapDB/RocksDB 千万级新旧 ID 映射存储
            │   ├── DirtyRecordSink.java     # 死信入库 + 熔断阈值 + JSONL 溢出写
            │   └── DryRunExecutor.java      # 抽样试跑引擎（Top 50 内存零落库预览）
            ├── preimport/                   # 前置导入插件（Oracle impdp 本地 / SSH / 旁路）
            └── verify/                      # 3 级数据对账引擎（COUNT / SUM / SAMPLE）
```

### 1.2 单 Jar 启动与运行工作目录规范
运维拿到 `db-migrator-app.jar` 后，在内网机器执行：

```bash
java -Xms2g -Xmx4g -XX:+UseG1GC -jar db-migrator-app.jar --server.port=8899
```

应用启动后自动在当前工作目录下初始化自包含运行空间（均可通过 `--migrator.work-dir=/data/migrator` 覆盖）：

```text
./
├── db-migrator-app.jar          # 主程序单 Jar
├── drivers/                     # [运维可选] 外置 JDBC 驱动目录（如 DmJdbcDriver18.jar、kingbase8.jar）
└── data/                        # [自动生成] 所有持久化数据根目录
    ├── .secret.key              # 首次启动自动生成的 256-bit AES 主密钥（0600 权限，支持环境变量覆盖）
    ├── mig_meta.mv.db           # 内嵌 H2 管控库文件
    ├── idmap/{batchNo}/         # 批次级跨表新旧 ID 映射本地 KV 文件（可定期清理）
    ├── dirty/{batchNo}/         # 超熔断阈值时溢出的脏数据 JSONL 文件
    └── logs/
        ├── app.log              # 平台运行日志
        └── preimport/{jobId}.log # DMP impdp 原始日志留档
```

### 1.3 SPA 前端路由兜底规则
为确保 React Router（BrowserRouter）刷新任意深层页面（如 `/projects/12/mapping/34`）不报 404，后端注册 `SpaForwardController`：
- 放行路径：`/api/**`、`/sse/**`、`/assets/**`、`/favicon.ico` 及带扩展名的静态资源；
- 其余所有 `GET` 请求统一 `forward:/index.html`。

---

## 2. 管控库详细设计

完整建表脚本见 [V1__init_meta_schema.sql](file:///d:/ai-product/databaseTrans/docs/sql/V1__init_meta_schema.sql)（共 12 张表）。

### 2.1 核心表 ER 关系

```mermaid
erDiagram
    mig_datasource ||--o{ mig_project : "source_ds_id / target_ds_id"
    mig_project ||--o{ mig_preimport_job : "has"
    mig_project ||--o{ mig_dict_group : "owns"
    mig_dict_group ||--o{ mig_dict_item : "contains"
    mig_project ||--o{ mig_mapping_job : "defines"
    mig_mapping_job ||--o{ mig_mapping_snapshot : "versions"
    mig_project ||--o{ mig_exec_batch : "triggers"
    mig_exec_batch ||--o{ mig_exec_job_run : "contains"
    mig_mapping_job ||--o{ mig_exec_job_run : "executes"
    mig_exec_job_run ||--o{ mig_exec_shard : "splits"
    mig_exec_shard ||--o{ mig_dirty_record : "isolates"
    mig_exec_job_run ||--o{ mig_verify_report : "verifies"
```

### 2.2 关键表与 MyBatis-Plus 实现规范
1. **主键生成**：管控表统一采用 `BIGINT` 主键 + MyBatis-Plus `IdType.ASSIGN_ID`（内置雪花算法），彻底避免 H2 / PostgreSQL / openGauss / MySQL 之间自增主键语法差异。
2. **默认内嵌库配置（`application.yml`）**：
   ```yaml
   spring:
     datasource:
       url: jdbc:h2:file:${migrator.work-dir:./data}/mig_meta;MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE;AUTO_SERVER=FALSE
       driver-class-name: org.h2.Driver
       username: sa
       password: ""
       hikari:
         maximum-pool-size: 10
     flyway:
       enabled: true
       locations: classpath:db/migration
       baseline-on-migrate: true
   ```
   > **为什么 `AUTO_SERVER=FALSE`**：避免内网多网卡环境下 H2 监听随机 TCP 端口引起防火墙警告；单进程内由 HikariCP 管理连接即可。若团队后续有多节点需求，启动参数覆盖 `--spring.datasource.url=jdbc:postgresql://...` 即可零代码切换外部管控库。
3. **并发写控制（防 H2 写锁争用）**：执行引擎高并发跑 16 个分片时，**禁止每写 100 行就更新一次 `mig_exec_shard`**！分片实时行数与 TPS 存在内存 `AtomicLong` 中供监控/SSE 毫秒级读取，仅在**每 3 秒定时刷盘**或**分片状态切换（RUNNING → SUCCESS/FAILED）**时批量更新管控库。

---

## 3. 动态数据源与外置 JDBC 驱动热加载详细设计

### 3.1 外置驱动热加载（`DynamicDriverLoader`）
JDK `DriverManager.getConnection()` 会校验调用者 ClassLoader，直接用自定义 `URLClassLoader` 加载的驱动类无法被 `DriverManager` 识别。因此必须使用标准的 **`DriverShim` 代理模式**：

```java
public class DriverShim implements java.sql.Driver {
    private final java.sql.Driver delegate;
    public DriverShim(java.sql.Driver delegate) { this.delegate = delegate; }
    @Override public Connection connect(String url, Properties info) throws SQLException {
        return delegate.connect(url, info);
    }
    @Override public boolean acceptsURL(String url) throws SQLException { return delegate.acceptsURL(url); }
    @Override public DriverPropertyInfo[] getPropertyInfo(String url, Properties info) throws SQLException {
        return delegate.getPropertyInfo(url, info);
    }
    @Override public int getMajorVersion() { return delegate.getMajorVersion(); }
    @Override public int getMinorVersion() { return delegate.getMinorVersion(); }
    @Override public boolean jdbcCompliant() { return delegate.jdbcCompliant(); }
    @Override public Logger getParentLogger() throws SQLFeatureNotSupportedException {
        return delegate.getParentLogger();
    }
}
```

**加载流程**：
1. 扫描 `./drivers/*.jar`（以及前端点击「刷新驱动目录」触发重扫）；
2. 对每个外置 jar 构建独立 `URLClassLoader(new URL[]{jarFile.toURI().toURL()}, Thread.currentThread().getContextClassLoader())`；
3. 通过 `ServiceLoader.load(java.sql.Driver.class, loader)` 自动发现该 jar 中所有 JDBC 驱动类名，返回给前端「数据源配置」页的驱动下拉列表；
4. 创建数据源连接池时，不走全局 `DriverManager`，直接构造 `DriverDataSource`（传入 `DriverShim`）交给 `HikariConfig.setDataSource(...)`，**实现不同版本驱动彻底隔离**（例如同时连 Oracle 11g 和 Oracle 19c 也不会冲突）。

### 3.2 动态连接池管理器（`DynamicDataSourceManager`）
- **核心缓存**：`ConcurrentHashMap<Long, ManagedPool>`，其中 `ManagedPool` 记录 `HikariDataSource`、`configHash`（配置签名）、`lastAccessEpochMs`。
- **连接池参数（专为 ETL 调优）**：
  - `maximumPoolSize`：默认 `20`（可在数据源扩展参数配置），大于单任务最大并发分片数 + 预留管理连接；
  - `minimumIdle`：`1`（空闲时尽量不占目标库连接）；
  - `connectionTimeout`：`15000ms`；`idleTimeout`：`300000ms`；
  - `autoCommit`：执行引擎借出连接后按读写模式显式控制（读连接设 `readOnly=true`，写连接按微批 `commit`）。
- **配置变更热切换**：前端修改某个数据源配置并保存时，先校验新配置连通性，再通过 `poolMap.remove(dsId)` 摘除旧池，若旧池无活跃任务直接 `close()`，若有任务正在使用则标记 `draining` 并在任务结束后自动关闭。
- **凭证安全**：所有密码入库前经 `AesGcmCryptoUtil` 加密（随机 12 字节 IV + AES-256-GCM 认证标签），主密钥读取优先级：环境变量 `MIGRATOR_SECRET_KEY` > `./data/.secret.key`（首次自动生成）。

---

## 4. 多数据库插件化 SPI 详细设计

### 4.1 内部标准数据模型（防 GC 膨胀 + M+N 扩展核心）

```java
/** 数据库无关的统一逻辑类型体系（中间标准类型） */
public enum CanonicalType {
    BOOLEAN,
    TINYINT,
    SMALLINT,
    INT,
    BIGINT,
    DECIMAL,     // BigDecimal（保持精确标度，拒绝浮点误差）
    FLOAT,
    DOUBLE,
    STRING,      // VARCHAR / CHAR / NVARCHAR2
    TEXT,        // CLOB / TEXT / LONGTEXT
    DATE,        // LocalDate（纯日期）
    TIME,        // LocalTime
    TIMESTAMP,   // LocalDateTime（含年月日时分秒纳秒；Oracle DATE 统一映射到此！）
    TIMESTAMPTZ, // OffsetDateTime
    BYTES,       // RAW / BYTEA / VARBINARY
    BLOB         // 流式或字节大对象
}

/** 分片共享列元信息（避免每行用 Map 存列名，节省 60%+ 堆内存） */
public class RowSchema {
    private final List<String> columnNames;          // 如 ["u.CUST_ID", "ext.ID_CARD"]
    private final List<CanonicalType> columnTypes;
    private final Map<String, Integer> nameToIndex;  // 忽略大小写索引查找
    // getter & indexOf(String col) ...
}

/** 轻量级数据行对象 */
public class RowData {
    private final Object[] values;   // 与 RowSchema 下标严格一一对应
    private String sourcePk;         // 提取的源表主键值（用于死信定位与对账抽样）
    private String sourceRowId;      // Oracle ROWID（可选，用于精确追踪）
    // get(int idx), set(int idx, Object val) ...
}
```

### 4.2 `DbDialect` 6 大正交 SPI 接口定义

```java
public interface DbDialect {
    /** 唯一标识：ORACLE / OPENGAUSS / MYSQL / POSTGRESQL / DM / KINGBASE / GENERIC */
    String dbType();
    /** 显示名称及默认端口、JDBC URL 模板（供前端表单动态渲染） */
    DialectDescriptor descriptor();

    MetadataInspector metadataInspector();
    TypeMapper typeMapper();
    SqlQuoter sqlQuoter();
    SplitStrategy splitStrategy();
    BulkWriter bulkWriter();
    LifecycleHook lifecycleHook();
}

/** 1. 元数据采集与迁移预检 */
public interface MetadataInspector {
    List<String> listSchemas(Connection conn) throws SQLException;
    List<TableSummary> listTables(Connection conn, String schema) throws SQLException;
    TableMeta inspectTable(Connection conn, String schema, String table) throws SQLException;
    /** 查询表的当前自增序列名及当前高水位（无自增返回 null） */
    SequenceMeta inspectAutoIncrement(Connection conn, String schema, String table, String pkCol) throws SQLException;
}

/** 2. 类型标准化与格式化 */
public interface TypeMapper {
    CanonicalType toCanonical(ColumnMeta columnMeta);
    /** 从 JDBC ResultSet 读取单列并转为 CanonicalType 对应的标准 Java 对象 */
    Object readValue(ResultSet rs, int colIndex, ColumnMeta meta) throws SQLException;
    /** 将标准 Java 对象按目标列类型做安全转换（含精度修正、NUL剔除、超长检测） */
    Object convertForTarget(Object value, ColumnMeta targetCol, ConvertOptions options);
}

/** 3. SQL 语法与标识符转义 */
public interface SqlQuoter {
    String quoteIdentifier(String identifier);
    String qualifyTable(String schema, String table);
    String wrapLimit(String baseSql, int limit);
    String validationQuery(); // 如 Oracle: "SELECT 1 FROM DUAL", openGauss/PG: "SELECT 1"
}

/** 4. 大表并发切片策略 */
public interface SplitStrategy {
    /**
     * 计算分片列表；无法切分时返回单元素列表（SINGLE_STREAM）
     */
    List<ShardSpec> planShards(Connection conn, SourceSplitRequest request) throws SQLException;
    /**
     * 将逻辑源查询 SQL 改写为某个分片的实际执行 SQL（含绑定参数）
     */
    BoundSql buildShardSql(String baseSelectSql, ShardSpec shard, SqlQuoter quoter);
}

/** 5. 目标端高速批量写入（含容错回调） */
public interface BulkWriter {
    /** 打开目标表写入会话（每个分片线程独享，非线程安全） */
    TableWriteSession openSession(Connection conn, TargetWriteSpec spec) throws SQLException;
}

public interface TableWriteSession extends AutoCloseable {
    /**
     * 批量写入一个微批（如 5000 行）。
     * 若整批通道（如 COPY）异常，内部自动执行二分降级，把脏数据交给 dirtyHandler，正常行落库提交。
     */
    WriteBatchResult writeBatch(List<TargetRow> rows, DirtyRowHandler dirtyHandler) throws SQLException;
    @Override void close() throws SQLException;
}

/** 6. 迁移前/后置钩子 */
public interface LifecycleHook {
    /** 迁移完成后重置自增序列到 MAX(pk) + 1 */
    void syncAutoIncrementSequence(Connection conn, String schema, String table, String pkCol) throws SQLException;
    /** 可选：禁用/恢复非唯一索引或触发器 */
    List<String> generatePreMigrateDdls(Connection conn, String schema, String table) throws SQLException;
    List<String> generatePostMigrateDdls(Connection conn, String schema, String table) throws SQLException;
}
```

### 4.3 `DialectRegistry` 注册与通用兜底策略
- 系统启动时由 Spring 自动注入所有 `DbDialect` 实现类注册到 `Map<String, DbDialect>`；
- 当用户配置了尚未编写专属插件的新数据库类型（如 `GENERIC` 或未知类型）时，`DialectRegistry.get(dbType)` 自动路由至 **`GenericJdbcDialect`**：
  - `MetadataInspector`：基于标准 `conn.getMetaData().getTables/getColumns/getPrimaryKeys`；
  - `SplitStrategy`：优先按数值主键 `MIN~MAX` 区间切片，无数值主键回退 `SINGLE_STREAM`；
  - `BulkWriter`：使用标准 JDBC `PreparedStatement.addBatch()` + 报错降级逐行定位脏数据。
- **扩展成本**：未来接入 MySQL 或达梦，只需新建 1 个 `MySQLDialect` 类（约 300~500 行），覆写 `SqlQuoter`、`BulkWriter`（`LOAD DATA`）和 `LifecycleHook`（`AUTO_INCREMENT`），即可立即与已有任意源/目标库两两互通。

### 4.4 首期重点实现 1：`OracleDialect` 关键算法

#### （1）物理 `ROWID` 块级均匀切片算法（千万级大表首选）
相比 `ROWNUM` 分页（越翻越慢）或主键范围切片（UUID 主键无法切、自增主键存在空洞倾斜），基于 `USER_EXTENTS` / `DBA_EXTENTS` 的物理块切片速度最快且负载最均匀：

```sql
-- 步骤1：获取目标表的 DATA_OBJECT_ID
SELECT data_object_id FROM all_objects
WHERE owner = :owner AND object_name = :tableName AND object_type = 'TABLE';

-- 步骤2：按数据块累计量将表切分为 N 份（优先查 DBA_EXTENTS，无权限自动降级 USER_EXTENTS）
SELECT grp,
       DBMS_ROWID.ROWID_CREATE(1, :dataObjId, lo_fno, lo_block, 0)     AS start_rowid,
       DBMS_ROWID.ROWID_CREATE(1, :dataObjId, hi_fno, hi_block, 32767) AS end_rowid
FROM (
    SELECT grp,
           FIRST_VALUE(relative_fno) OVER (PARTITION BY grp ORDER BY relative_fno, block_id) AS lo_fno,
           FIRST_VALUE(block_id)     OVER (PARTITION BY grp ORDER BY relative_fno, block_id) AS lo_block,
           LAST_VALUE(relative_fno)  OVER (PARTITION BY grp ORDER BY relative_fno, block_id
               ROWS BETWEEN UNBOUNDED PRECEDING AND UNBOUNDED FOLLOWING) AS hi_fno,
           LAST_VALUE(block_id + blocks - 1) OVER (PARTITION BY grp ORDER BY relative_fno, block_id
               ROWS BETWEEN UNBOUNDED PRECEDING AND UNBOUNDED FOLLOWING) AS hi_block
    FROM (
        SELECT relative_fno, block_id, blocks,
               TRUNC((SUM(blocks) OVER (ORDER BY relative_fno, block_id) - 0.01)
                     / (SUM(blocks) OVER () / :shardCount)) AS grp
        FROM user_extents
        WHERE segment_name = :tableName AND segment_type LIKE 'TABLE%'
    )
)
GROUP BY grp, lo_fno, lo_block, hi_fno, hi_block
ORDER BY grp;
```

- **降级保护**：
  1. 若源表为分区表（多个 `data_object_id`），按分区各自查 `subobject_name` 生成独立 `ROWID` 区间；
  2. 若源表是视图、自定义聚合 SQL、或当前 Oracle 账号无 `EXTENTS` 字典权限，自动降级为 **数值主键 `MIN~MAX` 切片**；若无数值主键，再降级为 `SINGLE_STREAM`。
- **分片查询改写**：针对单表或 `LEFT JOIN` 主表（别名为 `u`），在 `WHERE` 条件中自动追加 `u.ROWID BETWEEN CHARTOROWID(?) AND CHARTOROWID(?)`。

#### （2）Oracle 特殊类型读取细节
- `DATE`：严禁调用 `rs.getDate()`（会丢失时分秒！），必须统一调用 `rs.getTimestamp()` 转为 `CanonicalType.TIMESTAMP`。
- `NUMBER`：统一使用 `rs.getBigDecimal()`，再根据目标列类型决定转 `Long` / `Integer` / `BigDecimal.toPlainString()`，彻底避免 `1E+8` 科学计数法导致 openGauss 整数列报错。
- `VARCHAR2` 字符长度预检：通过 `ALL_TAB_COLUMNS.CHAR_USED`（`B`=BYTE，`C`=CHAR）和 `CHAR_LENGTH` 与目标 openGauss 列定义比对；若 Oracle 源库字符集为 `ZHS16GBK` 且目标库为 `UTF-8`，当 `target_len < src_char_length * 3`（且目标按字节计）时在预检报告中标黄预警。
- `\u0000`（NUL 字符）：默认启用 `STRIP_NUL` 全局过滤器（`str.indexOf('\0') >= 0 ? str.replace("\0", "") : str`），避免写入 openGauss UTF-8 直接崩溃。

### 4.5 首期重点实现 2：`OpenGaussDialect` 关键算法

#### （1）`CopyManager` 高速写入协议
- 当目标表**不含 `BLOB/BYTEA` 二进制大对象**时，默认走 `COPY IN` 通道：
  ```sql
  COPY "schema"."table" ("col1", "col2", ...)
  FROM STDIN WITH (FORMAT csv, NULL '\N', DELIMITER E'\x1f', QUOTE E'\x1e', ESCAPE E'\x1e')
  ```
- **微批缓冲构造**：每累积 `5000` 行或字符缓冲达 `4MB`，在内存中组装为 UTF-8 `ByteArrayInputStream`（避免多线程 `PipedInputStream` 死锁风险），调用 `CopyManager.copyIn(copySql, inputStream)` 一次性刷入并 `conn.commit()`。
- **大对象自动降级**：若目标表包含 `CLOB/BLOB/BYTEA` 且字段平均体积大，自动降低批次大小（如 200 行/批）或自动切换为 `PreparedStatement` 流式绑定批量写入。

#### （2）异常二分降级（Bisect Fallback）脏数据精准定位算法
当某 5,000 行微批 `COPY IN` 抛出 `PSQLException` 时：

```mermaid
flowchart TD
    A["COPY IN 5000行微批失败\n(conn.rollback)"] --> B{"当前批次行数 <= 200?"}
    B -- 否 --> C["将批次均分为左右两半\n(各2500行 -> 1250 -> 625 -> 312 -> 156)"]
    C --> D["对每一半递归重试 COPY IN"]
    D --> E["正常半区直接 commit 落库\n报错半区继续二分"]
    E --> B
    B -- 是 --> F["降级为 JDBC PreparedStatement 逐行试探\n(使用 SAVEPOINT 隔离单行失败)"]
    F --> G["正常行提交落库\n失败行提取精确 SQLState + Message 写入 DirtyRowHandler"]
```

- **性能优势**：假设 1,000 万行里有 5 条脏数据，99.99% 的正常数据依然享受 `COPY` 的极限速度，仅对包含脏数据的那几个 5,000 行微批执行约 5 次二分（耗时 < 100ms），就能精准揪出这 5 条脏数据并记录准确报错原因！

#### （3）迁移后自增序列自动同步（`LifecycleHook`）
无论该表采用“保留原 Oracle ID”还是“号段预分配新自增 ID”，表迁完后自动执行：

```sql
DO $$
DECLARE
    v_seq text;
    v_max bigint;
BEGIN
    SELECT pg_get_serial_sequence('schema_name.table_name', 'id') INTO v_seq;
    IF v_seq IS NOT NULL THEN
        EXECUTE format('SELECT COALESCE(MAX(%I), 0) FROM %I.%I', 'id', 'schema_name', 'table_name') INTO v_max;
        PERFORM setval(v_seq, v_max + 1, false);
    END IF;
END $$;
```
*(若目标表使用显式独立 Sequence 而非 `SERIAL` 绑定，亦支持在目标表配置中手动指定 Sequence 名称并执行 `setval`。)*

---

## 5. M:N 映射 DSL 规范与核心 ETL 执行引擎详细设计

### 5.1 `MappingJobDsl` 完整结构规范
前端可视化配置器与后端引擎通过统一的 `MappingJobDsl` JSON 交互，核心字段定义如下：

| 节点 | 类型 | 必填 | 说明 |
| :--- | :--- | :---: | :--- |
| `source.mode` | Enum | 是 | `SINGLE`（单表）/ `JOIN`（多表横向合并）/ `UNION`（多表纵向合并）/ `CUSTOM_SQL`（兜底 SQL） |
| `source.baseTable` | Object | 否 | `{alias, schema, table, pkColumns[]}`，`SINGLE`/`JOIN` 必填 |
| `source.joins[]` | Array | 否 | `[{type: "LEFT_JOIN"\|"INNER_JOIN", alias, schema, table, on}]` |
| `source.unionSources[]` | Array | 否 | `UNION` 模式下的多个源表+列对齐配置 |
| `source.customSql` | String | 否 | `CUSTOM_SQL` 模式下的完整 `SELECT`（禁止含 `;` 与写关键字，预检拦截） |
| `source.whereClause` | String | 否 | 附加过滤条件（如 `u.IS_DELETED = '0'`） |
| `source.splitConfig` | Object | 否 | `{strategy: "AUTO"\|"ORACLE_ROWID"\|"PK_RANGE"\|"SINGLE_STREAM", splitColumn, shardCount}` |
| `contextVars[]` | Array | 否 | 行级上下文变量：`[{name: "newId", expr: "seqNext('sys_user')"}]`，按声明顺序逐行求值 |
| `idMappingOutput` | Object | 否 | 跨 Job 映射输出：`{enabled, domain, oldKeyExpr, newKeyExpr}` |
| `targets[]` | Array | 是 | **1 个或多个目标表写入定义**（实现 1:N 与 M:N 的核心） |
| `targets[i].pkStrategy` | Object | 否 | `{mode: "KEEP_SOURCE"\|"ALLOC_AUTO_INC"\|"EXPR", pkColumn, sequenceName, autoSyncSeq: true}` |
| `targets[i].writeStrategy` | Object | 是 | `{writeMode: "AUTO"\|"COPY"\|"JDBC_BATCH"\|"UPSERT", preCleanMode: "NONE"\|"TRUNCATE", batchSize: 5000}` |
| `targets[i].routeCondition` | String | 否 | Aviator 布尔表达式（默认 `"true"`），为 `false` 时跳过写入该目标表（横向分流） |
| `targets[i].rowExplode` | Object | 否 | 列转行炸裂：`{mode: "COLUMNS"\|"SPLIT_STR", sourceCols[], delimiter, itemAlias, skipEmpty: true}` |
| `targets[i].fieldMappings[]` | Array | 是 | 字段映射明细：`{targetCol, mode: "DIRECT"\|"CONST"\|"DICT"\|"TRANSFORM"\|"EXPR", sourceCol, constVal, dictCode, transforms[], expr, defaultVal, onExceedLen: "ERROR"\|"TRUNCATE"}` |
| `runtimePolicy` | Object | 否 | `{maxDirtyRows: 10000, maxDirtyRatio: 0.05, stripNul: true, parallelShards: 8}` |

### 5.2 内置转换器链与 Aviator 自定义函数清单
为避免实施人员手写复杂脚本，系统内置两层能力：
1. **点选式转换链（`transforms[]`，按数组顺序管道执行）**：
   - 文本类：`TRIM`、`UPPER`、`LOWER`、`STRIP_NUL`（去 `\0`）、`EMPTY_TO_NULL`、`NULL_TO_EMPTY`、`MASK_PHONE`（手机脱敏）、`MASK_IDCARD`（身份证脱敏）
   - 数值类：`TO_INT`、`TO_LONG`、`TO_DECIMAL(scale)`、`YUAN_TO_FEN`（元转分）、`FEN_TO_YUAN`
   - 日期类：`PARSE_DATE(pattern)`、`FORMAT_DATE(pattern)`、`INVALID_DATE_TO_NULL`
2. **AviatorScript 预注册内置函数（编译缓存 `Expression`，零重复编译开销）**：
   - `seqNext(targetTable)`：从本分片内存号段分配下一个自增 ID（`Long`）
   - `snowflake()` / `uuid()` / `uuid32()`
   - `dict(dictCode, srcVal, defaultVal)`：毫秒级内存字典转换
   - `idLookup(domain, oldId)`：查询本批次本地 MapDB/RocksDB 跨表新旧 ID 映射表（未命中可配返回 `null` 或抛脏数据异常）
   - `concat(a, b, ...)`、`coalesce(a, b, ...)`、`now()`、`regexReplace(str, pattern, repl)`、`jsonGet(jsonStr, path)`

### 5.3 批次执行编排与单分片流水线时序

```mermaid
sequenceDiagram
    autonumber
    participant UI as 前端控制台
    participant Orch as BatchOrchestrator
    participant DB as 管控库(H2)
    participant Alloc as SequenceBlockAllocator
    participant Worker as ShardPipelineWorker (多线程)
    participant Src as 源库(Oracle)
    participant Tgt as 目标库(openGauss)

    UI->>Orch: POST /api/batches (启动/续传批次)
    Orch->>Orch: Kahn 拓扑排序 + 环依赖检测
    Orch->>DB: 持久化 mig_exec_batch & mig_exec_job_run (固化 DSL 快照)

    loop 按 DAG 拓扑层级并发调度就绪 Job
        Orch->>Src: SplitStrategy.planShards() 切分分片
        Orch->>Tgt: 若启用 ALLOC_AUTO_INC，查询 MAX(id)/序列高水位
        Orch->>Alloc: 初始化目标表内存号段分配器
        Orch->>DB: 批量插入 mig_exec_shard (状态=PENDING)

        par 分片线程池并发执行 (受 parallelShards 信号量控制)
            Worker->>DB: 标记分片 RUNNING
            Worker->>Src: Reader 线程流式拉取 (fetchSize=2000) -> 放入 ArrayBlockingQueue
            Note over Worker: 队列满自动背压阻塞 Reader，堆内存严格封顶
            Worker->>Worker: TransformEngine: ContextVars(seqNext) -> RouteCondition -> RowExplode -> FieldMappings
            Worker->>Tgt: BulkWriter.writeBatch(5000行) -> CopyManager COPY IN
            alt COPY 失败 (含脏数据)
                Worker->>Tgt: 触发二分降级定位脏行，正常行提交
                Worker->>DB: DirtyRecordSink 写入 mig_dirty_record (超阈值触发熔断)
            end
            Worker->>DB: 标记分片 SUCCESS + 刷盘行数/TPS
        end

        Orch->>Tgt: 全部分片完成后，执行 LifecycleHook.syncAutoIncrementSequence (setval)
        Orch->>DB: 更新 mig_exec_job_run = SUCCESS，唤醒下游依赖 Job
    end
```

### 5.4 自增主键内存号段分配器（`SequenceBlockAllocator`）
针对新库自增主键且需重分配新 ID 的表，确保多线程并发 `COPY` 写入时 **ID 绝对不冲突、不丢号段、不走低速 `RETURNING`**：
1. **号段步长申请**：`SequenceBlockAllocator` 按 `(batchId, targetTable)` 维护一个 `AtomicLong cursor`，初始化值为 `MAX(current_table_max_id, current_sequence_val) + 1`。
2. **分片本地批量借号**：每个分片线程不需要每行竞争锁，一次向 `cursor` 申请一个 `1000` 大小的本地步长（`long start = cursor.getAndAdd(1000)`），在分片线程私有栈内零锁自增派发。
3. **断点续传安全**：分片中断重试时重新向 `cursor`（由重启时重新扫描 `MAX(id)` 初始化）申领新号段，彻底避免续跑时与已落库分片主键撞车。
4. **收尾同步**：该 Job 所有分片成功后，统一执行 `LifecycleHook.syncAutoIncrementSequence()`，将数据库真实 `SEQUENCE` 推进到 `MAX(id) + 1`。

### 5.5 千万级跨表 ID 映射存储（`IdMapStore`）
当老库主表与明细表分属不同 `Mapping Job`，且主表启用了新自增主键时：
- **底层选型**：基于 **MapDB**（纯 Java、零 JNI 跨平台依赖，天然完美契合“单 Jar 扔进 Windows/Linux 内网直接跑”，无需担心不同 Linux 架构的 RocksDB `.so` 动态库兼容性问题！）。
- **物理存储**：每个批次独立创建 `./data/idmap/{batchNo}/idmap.db`（Memory-Mapped File 模式），按 `domain`（如 `USER_ID`、`ORDER_ID`）创建独立的 `HTreeMap<String, Long>`。
- **性能指标**：单机写入 1,000 万条 `(oldId -> newId)` 仅占用磁盘约 400MB、堆内存 < 50MB，下游明细表 `idLookup` 查询吞吐 > 50 万次/秒。
- **生命周期**：支持在批次详情页勾选保留（供后续补跑/脏数据重跑复用）或一键清理释放磁盘。

### 5.6 抽样试跑引擎（`DryRunExecutor`）
- **定位**：前端边配边测的核心提效神器，**纯内存运行、毫秒级响应、绝不写入目标库**。
- **执行流程**：
  1. 根据源端配置拼装 SQL，使用 `SqlQuoter.wrapLimit(sql, sampleSize)`（默认 `50` 条，支持用户传入指定主键值列表精确抽样）；
  2. 将抽样行送入与正式引擎**完全同一套** `TransformEngine`（`seqNext` 走临时模拟计数器，不推进真实序列；`idLookup` 若无真实批次缓存则支持用户填 Mock 值）；
  3. 对每一条产出目标行执行**静态约束预检**（目标列非空检查、目标列 UTF-8 字节长度溢出检查、数值范围/精度检查）；
  4. 返回结构化预览结果：`{sourceRows[], targetTables: { "sys_user_account": { previewRows[], fieldErrors[] }, ... }}`，前端直接红字高亮报错单元格。

### 5.7 断点续传、取消与幂等重跑机制
- **分片级断点续传（`RESUME`）**：
  - 点击「继续运行」时，调度器直接跳过 `mig_exec_shard.status = 'SUCCESS'` 的分片，仅重新提交 `PENDING` / `FAILED` / `CANCELLED` 分片。
  - 若某分片上次执行到一半被中断导致部分数据已提交，支持两种幂等策略（Job 级配置）：
    1. **安全清表重跑（推荐离线首次迁移）**：`preCleanMode = TRUNCATE`（整 Job 失败或重跑前清空目标表，最干净无残留）；
    2. **防重写入（断点续传场景）**：若目标表有唯一业务键或保留原主键，续跑该分片时自动切换为 `UPSERT`（`INSERT ... ON CONFLICT DO NOTHING/UPDATE`）或跳过已存在主键冲突行。
- **优雅暂停与取消**：每个 `ShardPipelineWorker` 监听 `AtomicBoolean paused/cancelled`，在微批边界（5,000 行）安全退出并刷新当前分片状态与连接回池，不留僵尸线程与孤儿事务。

---

## 6. 前置 DMP 导入模块详细设计（可插拔插件）

前置导入抽象为 `PreImportExecutor` 接口，首期提供 **Oracle `impdp`** 实现（支持 3 种模式，未来可扩展 `pg_restore`、`mysql` 导入）：

### 6.1 三种部署适配模式
| 模式 | 适用部署形态 | 实现机制 |
| :--- | :--- | :--- |
| `ORACLE_IMPDP_LOCAL` | 本应用与中转 Oracle 在同一宿主机（或本机装有 Oracle Client） | Java `ProcessBuilder` 调用本机 `impdp parfile=...`，捕获合并 stdout/stderr 流 |
| `ORACLE_IMPDP_SSH` | 本应用与中转 Oracle 分机部署（内网互通） | 通过 **JSch/SSHJ** 连中转 Oracle 宿主机，先写入临时 `.par` 参数文件再执行 `impdp`，实时流式回传远端日志 |
| `BYPASS` | 运维已手动导完 DMP 到中转库 | 跳过导入流程，直接绑定已存在的中转 Oracle Schema 进入元数据采集 |

### 6.2 低权限运行设计（用户自选已有 Schema）与安全防注入
1. **不自动创建/删除 Schema，全面适配普通低权限账号**：
   - 考虑到内网实际交付中，DBA 提供的中转库账号通常只有普通读写与导入权限，**没有 `CREATE USER` / `DROP USER` 等 DBA 权限**；
   - 因此前端直接通过 `GET /api/datasources/{id}/schemas`（或默认当前登录用户对应的 Schema）让用户**手动选择中转 Oracle 中已存在的目标 Schema**；
   - 工具仅通过 `REMAP_SCHEMA=<dmp源Schema>:<用户选定Schema>` 与 `TABLE_EXISTS_ACTION=REPLACE|TRUNCATE|SKIP` 完成导入（若存在表空间差异可按需填 `REMAP_TABLESPACE`）。
   - 导入完成并验收后，不执行 `DROP USER`，仅提供可选的「清理本次导入表」功能（按普通账号权限执行 `DROP TABLE ... PURGE`）。
2. **严格防命令注入白名单**：所有拼接进 `.par` 参数文件的变量（`DIRECTORY`、`DUMPFILE`、`REMAP_SCHEMA`、`REMAP_TABLESPACE`、`TABLE_EXISTS_ACTION`、`PARALLEL`）必须通过严格正则 `^[A-Za-z0-9_.\-:%]+$` 校验，**严禁直接将用户输入拼接进 Shell 命令行**，全部通过参数文件（`parfile`）传递。
3. **实时日志与强杀**：进程输出同时落盘 `./data/logs/preimport/{jobId}.log` 并广播给前端 SSE 订阅者；记录进程 PID（本地 `Process.destroyForcibly()` / 远端 `kill -TERM`），支持前端一键取消。

---

## 7. 数据对账与脏数据闭环修复设计

### 7.1 三级数据对账引擎（`VerifyService`）
迁移批次完成后，可一键对批次内全部或指定 Job 发起自动对账，结果落表 `mig_verify_report` 并支持导出 Excel 验收报告：

1. **L1 行数对账（默认全开）**：
   - 计算 `源查询有效行数`（含 `whereClause`）vs `目标表写入行数 + 路由过滤跳过数 + 脏数据行数`，确保账实平衡（`read_rows == written_rows + skipped_rows + dirty_rows`）。
2. **L2 聚合值对账（核心财务/业务表必开）**：
   - 用户在映射配置中勾选关键数值列（如金额 `AMOUNT`、数量 `QTY`），分别在源端和目标端执行 `SUM(col)`、`MIN(col)`、`MAX(col)` 比对（考虑小数位精度容差与已隔离脏数据扣减）。
3. **L3 主键抽样行比对（高置信度验收）**：
   - 随机抽取目标表 N 条（如 100 条）记录，根据原主键（或 `legacy_id` / `IdMapStore` 反查）回查源库，再经过内存 `TransformEngine` 重算预期值与目标库真实落库值逐列比对，输出字段级差异明细。

### 7.2 脏数据死信隔离与闭环修复
- **分级落盘防撑爆 H2**：
  - 每个 `job_run` 默认在 `mig_dirty_record` 落表上限为 `10,000` 条（可配置）；超过该阈值或脏数据比例超 `5%` 时自动触发**任务熔断（`FUSED`）**，防止规则配错产生百万条垃圾错误记录。
  - 若用户显式放宽阈值继续运行，超出 10,000 条的部分自动流式追加写入 `./data/dirty/{batchNo}/{jobRunId}.jsonl`。
- **3 种修复闭环**：
  1. **在线微调单条重跑**：前端打开「脏数据台」，直接编辑 `transformed_row_json`（如截断超长姓名、修正非法日期），点击「提交并重跑」，后端走单行 JDBC `INSERT` 写入目标库，成功后标记 `fix_status = FIXED_RETRY_OK`。
  2. **Excel 批量修正回灌**：将某目标表全部未修复脏数据导出 Excel，交给业务人员批量改完后上传回灌。
  3. **改映射规则批量重跑**：若是映射规则本身配错（如漏了字典项），修改 DSL 后点击「仅重跑脏数据」，引擎直接以 `mig_dirty_record.source_row_json` 为输入重新走转换与写入流程，**无需重新扫描千万级源表**！

---

## 8. 后端 REST API 与实时推送接口清单

### 8.1 统一响应格式与错误码
```json
{
  "code": 0,
  "message": "ok",
  "data": {},
  "timestamp": 1765785600000
}
```
- `0`：成功；`40001~40099`：参数/DSL 校验错误；`40401`：资源不存在；`50010`：数据源连接失败；`50020`：外置驱动加载失败；`50030`：DAG 存在循环依赖；`50040`：执行引擎异常。

### 8.2 核心 REST API 清单

| 模块 | Method & Path | 核心功能说明 |
| :--- | :--- | :--- |
| **驱动管理** | `GET /api/drivers` | 列出内置驱动 + `./drivers/` 扫描到的外置驱动与支持的 `dbType` 描述（默认端口、URL 模板） |
| | `POST /api/drivers/reload` | 重新扫描 `./drivers/` 目录热加载新放入的 JDBC 驱动 |
| **数据源管理** | `GET /api/datasources` | 分页/列表查询所有动态配置的数据源（密码脱敏返回） |
| | `POST /api/datasources` | 新增数据源（密码 AES-GCM 加密存储） |
| | `PUT /api/datasources/{id}` | 修改数据源并触发 `DynamicDataSourceManager` 热重建连接池 |
| | `DELETE /api/datasources/{id}` | 删除数据源（若被项目引用则拦截提示） |
| | `POST /api/datasources/test` | 实时测试连通性（支持未保存的表单参数直接测通，返回数据库版本与字符集） |
| **元数据与预检** | `GET /api/datasources/{id}/schemas` | 列出指定数据源下所有 Schema |
| | `GET /api/datasources/{id}/tables?schema=X` | 列出指定 Schema 下表清单（含注释与估算行数） |
| | `GET /api/datasources/{id}/tables/{table}?schema=X` | 获取单表完整列元数据、主键、自增序列、索引、外键 |
| | `POST /api/projects/{projectId}/precheck` | 一键执行项目级迁移风险预检（编码长度溢出、LOB 表、外键依赖提示） |
| **项目管理** | `GET/POST/PUT/DELETE /api/projects` | 迁移项目 CRUD（绑定 `source_ds_id`、`target_ds_id` 与全局运行策略） |
| | `GET /api/projects/{id}/template/export` | 导出项目级迁移模板 `.json`（含全部 Mapping Job + 字典） |
| | `POST /api/projects/{id}/template/import` | 导入迁移模板并自动映射至当前项目数据源 |
| **前置 DMP 导入** | `POST /api/projects/{id}/preimport` | 发起 Oracle DMP 导入（本地/SSH）或旁路 Schema 绑定 |
| | `GET /api/preimport/{jobId}/logs/stream` | **SSE 实时推送** `impdp` 日志流与任务状态 |
| | `POST /api/preimport/{jobId}/cancel` | 强杀取消正在运行的导入进程 |
| | `POST /api/preimport/{jobId}/cleanup-tables` | 验收完成后按勾选清理本次导入的表（低权限 `DROP TABLE`，不删 Schema/用户） |
| **业务字典** | `GET/POST/PUT/DELETE /api/dicts` | 字典分组与码值明细管理（支持 Excel 导入码表） |
| **M:N 映射配置** | `GET /api/projects/{id}/jobs` | 获取项目下所有 Mapping Job 列表与 DAG 拓扑节点/边数据 |
| | `POST/PUT/DELETE /api/jobs` | 保存 Mapping Job（自动校验 DSL 合法性与 DAG 环检测，并写入 `mig_mapping_snapshot`） |
| | `POST /api/jobs/auto-match` | 传入源列集合与目标列集合，返回智能字段自动匹配建议（同名/驼峰/注释相似度） |
| | `POST /api/jobs/{id}/dry-run` | **抽样试跑（Top 50 或指定主键）**，纯内存执行返回源/目标预览与字段报错 |
| | `GET /api/jobs/{id}/excel/export` | 导出字段映射配置 Excel |
| | `POST /api/jobs/{id}/excel/import` | 导入 Excel 自动生成/更新字段映射 DSL |
| | `GET /api/jobs/{id}/snapshots` | 查看历史配置快照并支持一键回滚 |
| **批次执行调度** | `POST /api/projects/{id}/batches` | 创建并启动迁移批次（支持全量 / 勾选部分 Job） |
| | `POST /api/batches/{batchId}/pause` | 优雅暂停批次 |
| | `POST /api/batches/{batchId}/resume` | **分片级断点续传**（跳过已 SUCCESS 分片） |
| | `POST /api/batches/{batchId}/cancel` | 取消批次 |
| | `GET /api/batches/{batchId}` | 查询批次汇总、各 Job 状态与所有分片状态明细 |
| | `GET /api/batches/{batchId}/metrics/stream` | **SSE 实时推送**（每秒推一次各 Job 进度、实时 TPS、ETA、JVM 堆内存与背压水位） |
| **脏数据与对账** | `GET /api/batches/{batchId}/dirty-records` | 分页筛选脏数据（按目标表、错误类型、修复状态） |
| | `POST /api/dirty-records/{id}/fix-retry` | 在线修改单条脏数据并重新写入目标库 |
| | `POST /api/batches/{batchId}/dirty-records/retry-all` | 基于新规则重跑指定 Job 全部未修复脏数据 |
| | `GET /api/batches/{batchId}/dirty-records/export` | 导出脏数据 Excel（支持离线修正后 `POST .../import-retry` 回灌） |
| | `POST /api/batches/{batchId}/verify` | 触发 L1/L2/L3 数据对账 |
| | `GET /api/batches/{batchId}/verify-report` | 查询对账报告（支持 `export` 下载 Excel 验收报告） |

---

## 9. 前端页面架构与核心交互详细设计（React 18）

### 9.1 导航与路由结构
- `/datasources`：**数据源管理**（侧栏常驻，支持源/目标动态配置、驱动目录刷新、一键测通）
- `/dicts`：**全局业务字典**（跨项目复用的码值对照表）
- `/projects`：**迁移项目列表**（新建项目、导入/导出模板）
- `/projects/:projectId/workspace`：**项目工作台（顶部步骤条 + Tab 切换）**：
  1. **Tab 1：前置准备（DMP 导入 & 风险预检）** — 可选执行 DMP 导入（实时黑框终端日志），一键跑元数据差异与长度溢出预检。
  2. **Tab 2：任务编排（DAG 视图 - React Flow）** — 拖拽管理所有 `Mapping Job` 节点及先后依赖连线，一键新建/复制/批量启停 Job。
  3. **Tab 3：执行监控大盘** — 批次历史、实时总进度与 TPS 折线图、分片热力矩阵（绿=成功/蓝=运行中/红=失败/灰=待跑）、断点续传按钮。
  4. **Tab 4：脏数据与对账验收** — 脏数据在线编辑器、Excel 导入导出修复、3 级对账通过率汇总表。
- `/projects/:projectId/jobs/:jobId/editor`：**M:N 映射配置器（独立全屏工作区）**

### 9.2 核心难点页面设计：M:N 映射配置器交互细节

为让实施人员无痛配置复杂的 1:1 / N:1 / 1:N / M:N 关系，编辑器拆分为 **上-中-下三步可切换向导面板 + 常驻右侧 Dry-Run 抽屉**：

```text
┌────────────────────────────────────────────────────────────────────────────┐
│ [返回DAG]  Job: 老客户合并拆表 (M:N)   [导入Excel] [导出Excel] [▶ 抽样试跑] [保存] │
├─────────────────────────┬──────────────────────────┬───────────────────────┤
│ ① 源数据集配置          │ ② 目标表组与主键策略      │ ③ 字段映射与规则编辑   │
│                         │                          │                       │
│ 模式: [单表|JOIN|UNION|SQL] │ + 添加目标表             │ 视角: [表格模式 | 连线模式] │
│ 主表: OLD_CUSTOMER (u)  │ ┌─ sys_user_account ───┐ │ [✨ 智能自动匹配]      │
│ + LEFT JOIN             │ │ 主键: [保留老ID|新自增] │ │                       │
│   OLD_CUSTOMER_EXT (ext)│ │ 路由: true             │ │ 目标列 ← 源列/规则     │
│   ON u.CUST_ID=ext.ID   │ │ 写模式: AUTO(COPY)     │ │ id     ← $ctx.newUid  │
│ WHERE: u.IS_DEL='0'     │ └────────────────────────┘ │ username ← u.LOGIN [⚙]│
│ 分片: AUTO (16片)       │ ┌─ sys_user_profile ───┐ │ status ← DICT(状态)[⚙]│
│                         │ │ 主键: [新自增号段]      │ │                       │
│ [预览源SQL前10行]       │ │ 路由: ext.ID_CARD!=''  │ │ 行上下文变量 ($ctx):  │
│                         │ │ 炸裂: 关闭 / 开启      │ │ + newUid = seqNext()  │
│                         │ └────────────────────────┘ │                       │
└─────────────────────────┴──────────────────────────┴───────────────────────┘
```

- **默认用「表格模式」，可选切「双栏连线模式」**：实战表明，表字段超过 40 个时，纯 SVG 连线图会眼花缭乱；以目标表为单位的**可搜索规则表格**（左列目标字段类型+必填标识，中列映射方式下拉+源字段自动补全，右列转换链标签）效率最高，辅以**一键智能匹配**与**Excel 导入导出**，配置一张 50 字段的复杂表不超过 3 分钟。
- **实时试跑抽屉（Dry-Run）**：点击右上角「▶ 抽样试跑」直接滑出宽抽屉，上部展示源端抽取的 20/50 条真实记录，下部按 Tab 切换展示每一张目标表即将落库的预览数据；转换报错或超长截断单元格直接标红并悬浮提示具体原因。

---

## 10. 测试策略与性能基准验收标准

### 10.1 关键测试矩阵
1. **单元测试（JUnit 5 + Mockito）**：
   - `TransformEngine`（覆盖所有内置转换链、Aviator 表达式、`\0` 剔除、字典缺省、1:N 列转行炸裂）；
   - `BatchOrchestrator`（DAG 拓扑排序、环依赖检测、失败阻断下游）；
   - `SequenceBlockAllocator`（16 线程并发申请 100 万 ID，断言零重复、零漏号）；
   - `DynamicDriverLoader`（加载外置测试 jar 校验 `DriverShim` 隔离性）。
2. **集成测试（真实中转 Oracle + openGauss A 模式容器/测试环境）**：
   - 覆盖全部 4 类映射（1:1、2 表 JOIN、1 表纵拆 2 表共享新自增外键、按条件分流 + 跨 Job `idLookup`）；
   - **边界数据专项**：Oracle `ZHS16GBK` 满长中文、`NUMBER(38,6)` 极大值、含 `\u0000` 字符串、含 `\x1f`/`\x1e`/换行符/双引号的文本（压测 CSV `COPY` 转义安全性）、`CLOB`/`BLOB` 表、非法历史日期；
   - **故障注入测试**：迁移 500 万行中途在第 300 万行强杀 JVM 进程（`kill -9`），重启后点击「断点续传」，验证最终行数、聚合值、抽样值 100% 准确且无重复主键；在 5,000 行微批中混入 3 条违反唯一约束/长度溢出的脏数据，验证二分降级精准捕获 3 条入死信表、其余 4,997 条正常入库。

### 10.2 Phase 1（MVP）性能与稳定性验收红线
| 验收指标 | 目标基线（8C 16G 单机，JVM `-Xmx4g`） |
| :--- | :--- |
| **单 Jar 启动耗时** | 内网 `java -jar` 冷启动 ≤ 15 秒，自动完成 H2 建表，打开浏览器可配数据源 |
| **千万级单表全量吞吐** | 1,000 万行（约 20 列中等宽度）Oracle → openGauss `COPY` 稳定 ≥ **50,000 rows/s**（总耗时 ≤ 3.5 分钟） |
| **内存稳定性** | 连续迁移 100GB 数据期间，JVM Old Gen 堆占用稳定 ≤ **75%**（无 Full GC 风暴、无 OOM） |
| **Dry-Run 响应时间** | 抽样 50 条真实数据完成 M:N 内存试转换 ≤ **1.5 秒** |
| **脏数据二分定位开销** | 5,000 行微批含 1~5 条脏数据时，降级定位完成耗时 ≤ **500ms**，正常行零丢失 |
