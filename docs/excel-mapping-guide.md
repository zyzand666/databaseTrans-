# DB Migrator Excel 映射协同与外网 AI 作业手册

> **适用对象**：数据迁移实施工程师、业务分析师、DBA 及研发评审人员  
> **核心理念**：内网导出「零业务数据」的脱敏表结构与标准 Prompt → 外网大模型（ChatGPT / DeepSeek / Claude）批量生成标准 `.xlsx` → 团队在 Excel 中协作核对与业务签字 → 内网一键上传体检并导入 DB Migrator。

---

## 目录

1. [端到端标准作业流程（SOP）](#1-端到端标准作业流程sop)
2. [标准 6-Sheet 模板规范](#2-标准-6-sheet-模板规范)
3. [五大真实场景完整范例](#3-五大真实场景完整范例)
   - [场景 1：1:1 单表迁移（极简 2 Sheet）](#场景-111-单表迁移极简-2-sheet)
   - [场景 2：N:1 多表关联 JOIN + 跨库 `$ctx` + `targetRow(...)`](#场景-2n1-多表关联-join--跨库-ctx--targetrow)
   - [场景 3：N:1 多表纵向合并 UNION（列对齐 + 来源常量标记）](#场景-3n1-多表纵向合并-union列对齐--来源常量标记)
   - [场景 4：1:N 一表拆多表 + 共享主键 + 条件分流 + 行炸裂](#场景-41n-一表拆多表--共享主键--条件分流--行炸裂)
   - [场景 5：M:N 多表合再拆（JOIN + 分流 + 跨任务 ID 映射）](#场景-5mn-多表合再拆join--分流--跨任务-id-映射)
4. [内置 Aviator 函数与清洗规则速查](#4-内置-aviator-函数与清洗规则速查)
5. [高频踩坑与避坑清单](#5-高频踩坑与避坑清单)

---

## 1. 端到端标准作业流程（SOP）

```text
┌─────────────────────────┐    ┌─────────────────────────┐    ┌─────────────────────────┐
│ 1. 内网导出脱敏元数据    │───▶│ 2. 外网 AI 生成 .xlsx   │───▶│ 3. Excel 人工核对/评审  │
│ (纯表结构+注释+字典码表)  │    │ (ChatGPT/DeepSeek/Claude│    │ (筛选待确认/签字留痕)    │
└─────────────────────────┘    └─────────────────────────┘    └────────────┬────────────┘
                                                                           ▼
┌─────────────────────────┐    ┌─────────────────────────┐    ┌─────────────────────────┐
│ 6. 双向回导 / 归档复用   │◀───│ 5. 编辑器微调与沙箱预演  │◀───│ 4. 内网上传预检与导入    │
│ (任务无损导出同款.xlsx)  │    │ (抽样试跑+DAG依赖确认)  │    │ (自动修大小写/草稿容错)  │
└─────────────────────────┘    └─────────────────────────┘    └─────────────────────────┘
```

### Step 1：内网导出脱敏表结构与 AI 提示词
1. 进入目标迁移项目工作台 → **任务编排** 页签 → 点击顶部工具栏 **`Excel 导入 / AI 模板`**（也可在「准备工具」下拉菜单中进入）。
2. 切换到 **`下载 Excel 模板 & 外网 AI 提示词`** 页签：
   - **下载标准模板**：初次使用建议点击「下载标准模板（含 1:1 / N:1 / 1:N 示例）」；熟悉后直接下载空白模板。
   - **生成外网 AI 专用 Prompt**：
     - 多选本次要梳理的 **老库源表** 和 **新库目标表**；
     - 选择预期映射模式（`AUTO` / `ONE_TO_ONE` / `N_TO_ONE_JOIN` / `N_TO_ONE_UNION` / `ONE_TO_N` / `M_TO_N`）；
     - 勾选「附带项目字典码表清单」（让 AI 直接复用已有字典编码，避免重复造轮子）；
     - 在「可选补充业务口径」中填写关键业务规则（如“注销客户不迁移”、“状态 9 映射为停用”、“金额元转分”等）。
3. 点击 **`生成外网 AI 专用 Prompt`**，然后一键 **`复制完整 Prompt`** 或 **`下载 .md 文件`**。
   - **安全保障**：导出内容仅包含表名、字段名、类型长度、主外键、字段注释及码表字典，**100% 不含任何业务行数据**，可安全带至外网辅助梳理。

### Step 2：外网 AI 生成标准 `.xlsx`
将导出的 Prompt 粘贴给 ChatGPT / DeepSeek / Claude 等大模型，推荐两种高效产出方式：
- **方式 A（推荐，一步到位）**：直接要求 AI 输出一段 Python（`openpyxl`）脚本或使用带代码解释器的对话环境，直接生成符合 6-Sheet 规范的标准 `.xlsx` 文件。
- **方式 B（纯文本粘贴）**：让 AI 按模板列头输出标准 Markdown 表格，复制粘贴到内网下载的标准 `.xlsx` 模板对应 Sheet 中。

### Step 3：Excel 人工核对与业务评审
在本地 Excel / WPS 中打开生成的 `.xlsx` 进行团队评审：
1. 在 Sheet 2 **`字段映射明细`** 中，按 **`核对状态`** 列筛选（下拉支持 `待确认` / `已确认` / `AI生成`），结合 **`AI推理/业务说明`** 列逐项与业务老师、DBA 确认口径。
2. 不需要迁移的目标字段，不要删除整行留白，建议将 **`映射方式`** 改为 **`SKIP`**（或 `忽略`）并在说明列写明原因（如“新系统自动回填”），保留完整审计轨迹。
3. 核对完成后可将 `核对状态` 改为 `已确认`（该列与说明列仅用于人工评审，不影响平台解析导入）。

### Step 4：内网上传预检与批量导入
1. 回到内网项目工作台 → **`Excel 导入 / AI 模板`** → **`导入 Excel 映射 (.xlsx)`** 页签，拖拽或选择 `.xlsx` 文件（单文件上限 20MB）。
2. 平台自动执行 **解析 + 实时连库体检 + 自动修复**，展示每个任务的体检状态：
   - **就绪 (`READY`)**：表/字段/表达式/字典全部通过校验（包含已安全自动修复大小写、唯一别名等 `autoFixes` 项），无告警且无重名冲突，导入后直接启用（`enabled=1`）。
   - **含提醒 (`WARNING`)**：存在非阻断告警（`WARN` 级提示，如未识别的写入模式回退、前置依赖任务尚未存在）或与现有任务存在编码/名称冲突，可展开行查看 `autoFixes`、`issues`（精确到 **Sheet 名 + 第 N 行 + 列名**）与冲突详情。
   - **含错误 (`ERROR`)**：存在目标表不存在、字段缺失、表达式语法错误或未定义字典编码等问题。
3. 在底部配置导入选项后点击 **`导入已选 N 个任务`**：
   - **冲突策略**：
     - `RENAME`（自动重命名新建，默认推荐，不破坏现有任务）
     - `OVERWRITE`（覆盖同名任务，适合“导出 → 修改 → 回导”）
     - `SKIP`（跳过已有同名任务，适合增量补录）
   - **含校验错误时存为停用草稿 (`allowDraftOnError`)**：默认开启。开启后，含错任务不会阻塞整批导入，而是以 **停用草稿（`enabled=0`）** 落地骨架，便于进入可视化编辑器定向修复。
   - **同步导入附带字典码表 (`importDicts`)**：Sheet 5 中有新增码表时默认勾选，导入时会**跳过已存在字典编码（含全局字典与当前项目字典），仅补齐缺失的新字典**（不覆盖已有字典）。

### Step 5：可视化编辑器微调与沙箱预演
1. 在任务列表中打开刚导入的任务（特别是标注为停用草稿的任务），进入全屏映射编辑器修正报错字段或微调表达式。
2. 点击 **`沙箱预演`** 抽取老库真实样本数据试跑，逐列核对转换结果、条件分流与炸裂行数是否符合预期。
3. 确认 DAG 画布中的任务前置依赖连线无误后，将草稿任务启用即可发起正式迁移。

### 双向闭环：已有任务无损导出为 Excel
- 单任务行操作栏的导出按钮，或勾选多个任务后底部批量操作栏的导出按钮，均提供 **`导出 Excel 映射表 (.xlsx)`**（与原有 **`导出原生 JSON`** 并列）。
- 导出的 `.xlsx` 采用**完全一致的 6-Sheet 规范**，并自动带出数据库字段中文注释与数据类型，可直接用于方案评审、离线存档、跨环境交付或交给 AI 批量优化后重新无损导入。
- **Excel 与原生 JSON 的边界说明**：Excel 专注于表/字段映射、多源 `JOIN`/`UNION`、共享变量、条件分流、行炸裂、主键/写入策略与码表协同；若任务包含**引擎级调度策略**（如分片策略 `splitConfig`、增量水位 `incremental`、脏数据阈值/并发度 `runtimePolicy`、跨 Schema 表引用，或同一目标表配置了多个不同分流分支），请使用 **`导出原生 JSON`** 进行完整备份与跨环境迁移。

---

## 2. 标准 6-Sheet 模板规范（5 张数据表 + 1 张只读说明表）

> **通用铁律**：
> 1. 标准模板由 **5 张数据表（Sheet 1 ~ 5）+ 1 张只读说明表（Sheet 6）** 组成；**前 5 张数据表严禁使用合并单元格、严禁包含 Excel `=` 公式单元格**（否则预检直接报 `ERROR` 拦截）；第 1 行为表头（已冻结首行），数据从第 2 行开始填写，空行会自动忽略。
> 2. **单任务极简模式**：若 Sheet 1 只有 **1 个任务**，Sheet 2/3/4 的 `任务编号` 允许留空（自动绑定到该任务）；若该任务只有 **1 张目标表**，Sheet 2 的 `目标表名` 也允许留空。
> 3. **多任务批处理模式**：一份 `.xlsx` 可包含几十上百个迁移任务，所有 Sheet 通过 **`任务编号`** 关联。

### 不同场景需要填写哪些 Sheet？

| 迁移场景 | Sheet 1 `任务概览` | Sheet 2 `字段映射明细` | Sheet 3 `多源表配置` | Sheet 4 `高级规则与变量` | Sheet 5 `字典码表` | Sheet 6 `填写说明与函数速查` |
|---|:---:|:---:|:---:|:---:|:---:|:---:|
| **1:1 单表迁移** | 必填 | 必填 | 留空 | 留空（按需） | 按需 | 只读参考 |
| **N:1 多表 JOIN** | 必填 | 必填 | 必填 (`JOIN`) | 按需 (`CTX_VAR` 等) | 按需 | 只读参考 |
| **N:1 多表 UNION** | 必填 | 必填 | 必填 (`UNION_TABLE` + `UNION_COL`) | 按需 | 按需 | 只读参考 |
| **1:N 一表拆多表** | 必填 | 必填 | 留空 | 必填 (`CTX_VAR` / `TARGET_RULE` / `ID_MAP_OUT`) | 按需 | 只读参考 |
| **M:N 多表合再拆** | 必填 | 必填 | 必填 (`JOIN` 或 `UNION_*`) | 必填 (`CTX_VAR` / `TARGET_RULE` / `ID_MAP_OUT`) | 按需 | 只读参考 |

---

### Sheet 1：`任务概览`

每个任务占 **1 行**，定义任务基本信息、源端读取模式、目标表清单及 DAG 依赖。

| 列名（精确表头） | 必填 | 允许值 / 格式 | 说明 |
|---|:---:|---|---|
| `任务编号` | 是 | 英数字与下划线，如 `JOB_CUST_01` | 唯一标识，供 Sheet 2/3/4 关联及下游 `前置依赖任务` 引用 |
| `任务名称` | 是 | 中文可读名称，如 `客户基础信息迁移` | 工作台展示名称 |
| `来源模式` | 是 | `SINGLE` / `JOIN` / `UNION` / `CUSTOM_SQL` | 默认 `SINGLE` |
| `主源表` | 条件 | 老库表名，如 `OLD_CUSTOMER` | `SINGLE` / `JOIN` 模式必填；`UNION` / `CUSTOM_SQL` 可留空 |
| `主源表别名` | 否 | 如 `t0`、`c` | 默认 `t0`，`JOIN` 模式下用于 ON 条件和字段前缀 |
| `全局WHERE条件` | 否 | 不带 `WHERE` 关键字的 SQL 条件 | 如 `t0.DEL_FLAG = '0' AND t0.STATUS <> '9'` |
| `自定义SQL` | 条件 | 完整 `SELECT ...` 只读查询 | 仅 `来源模式=CUSTOM_SQL` 时填写 |
| `目标表清单` | 是 | 英文逗号分隔的新库表名 | 单表如 `NEW_CUST`；1:N/M:N 多表如 `NEW_CUST,NEW_CUST_VIP,NEW_CUST_CONTACT` |
| `写入模式` | 否 | `AUTO` / `COPY` / `JDBC_BATCH` / `UPSERT` / `SKIP_DUPLICATE` | 默认 `AUTO`（全局默认，可在 Sheet 4 按单表覆盖） |
| `清空目标表` | 否 | `NONE` / `TRUNCATE` | 默认 `NONE`（迁移前是否清空目标表） |
| `前置依赖任务` | 否 | 英文逗号分隔的上游 `任务编号` | 如 `JOB_ORG_01,JOB_CUST_01`，用于控制 DAG 执行顺序 |
| `备注/AI说明` | 否 | 自由文本 | 业务背景、数据范围或 AI 总结 |

---

### Sheet 2：`字段映射明细`

每个目标字段占 **1 行**，是团队评审与 AI 推理的核心明细表。

| 列名（精确表头） | 必填 | 允许值 / 格式 | 说明 |
|---|:---:|---|---|
| `任务编号` | 条件 | 对应 Sheet 1 的 `任务编号` | 全文件仅 1 个任务时可留空 |
| `目标表名` | 条件 | 对应 Sheet 1 `目标表清单` 中的表名 | 该任务仅 1 张目标表时可留空 |
| `目标字段名` | 是 | 新库物理列名，如 `CUST_NAME` | 预检会自动对齐新库真实大小写 |
| `目标字段中文名` | 否 | 注释说明，如 `客户名称` | 供人工评审阅读，导出时自动从库元数据带出 |
| `目标字段类型` | 否 | 如 `VARCHAR(128)`、`DECIMAL(18,2)` | 供人工与 AI 检查长度/精度风险 |
| `映射方式` | 是 | `DIRECT` / `EXPR` / `DICT` / `CONST` / `SKIP` | 见下方枚举说明（也支持 `忽略` 等同 `SKIP`） |
| `来源字段` | 条件 | 老库列名（`JOIN` 用 `别名.列名`，`UNION` 用输出别名） | `DIRECT` / `DICT` 时必填 |
| `来源字段中文名` | 否 | 老库字段注释 | 供人工评审阅读 |
| `公式或常量值` | 条件 | Aviator 表达式（`EXPR`）或字面量（`CONST`） | `EXPR` 写表达式如 `concat(t0.A, '-', t0.B)`；`CONST` 写常量如 `MIG_V1` |
| `字典码表编码` | 条件 | 对应项目已有或 Sheet 5 的 `字典编码` | 仅 `映射方式=DICT` 时必填 |
| `清洗规则` | 否 | 英文逗号分隔的内置清洗器 | 如 `TRIM,EMPTY_TO_NULL`（先清洗后兜底，详见第 4 节） |
| `默认值` | 否 | 源值为 `NULL` 时的兜底值 | `DIRECT`/`DICT`/`EXPR` 结果为 null 时生效 |
| `超长策略` | 否 | `ERROR` / `TRUNCATE` | 默认 `ERROR`（超长进脏数据）；仅可安全截断文本改为 `TRUNCATE` |
| `核对状态` | 否 | `待确认` / `已确认` / `AI生成` | 仅用于团队评审筛选，不入库执行 |
| `AI推理/业务说明` | 否 | 自由文本 | 记录映射依据、业务口径或待拍板问题 |

**`映射方式` 枚举速查**：
- `DIRECT`：源字段直连目标字段（可叠加 `清洗规则` 和 `默认值`）。
- `EXPR`：通过 Aviator 表达式计算（函数、运算、分支、`$ctx`、`targetRow`、`idLookup`、行炸裂变量等）。
- `DICT`：按 `字典码表编码` 将 `来源字段` 的老码值翻译为新码值（未命中时使用 `默认值`）。
- `CONST`：写入固定常量值（写在 `公式或常量值` 列）。
- `SKIP`（或 `忽略`）：显式忽略该目标字段，导入时不生成映射规则（预检计入 `skippedFieldCount`），适合自增列、默认时间戳列或本期废弃字段留痕。

---

### Sheet 3：`多源表配置`

仅当任务 `来源模式` 为 `JOIN` 或 `UNION` 时填写；`SINGLE` 和 `CUSTOM_SQL` 任务留空。

| 列名（精确表头） | 必填 | `JOIN` 模式填法 | `UNION_TABLE` 模式填法 | `UNION_COL` 模式填法 |
|---|:---:|---|---|---|
| `任务编号` | 条件 | 关联 Sheet 1 `任务编号` | 关联 Sheet 1 `任务编号` | 关联 Sheet 1 `任务编号` |
| `配置类型` | 是 | 固定填 `JOIN` | 固定填 `UNION_TABLE` | 固定填 `UNION_COL` |
| `表名` | 是 | 被关联的副表名，如 `OLD_CUST_EXT` | 分支源表名，如 `OLD_RETAIL_LOAN` | **输出列别名**，如 `LOAN_NO` |
| `别名或顺序` | 是 | 副表别名，如 `t1` | 分支序号（从 `1` 开始：`1`, `2`, ...） | 标准类型，如 `STRING` / `NUMBER` / `DATE` / `BOOLEAN` / `BINARY`；需自动强转追加 `:AUTO_CAST`（如 `NUMBER:AUTO_CAST`） |
| `关联方式` | 条件 | `LEFT_JOIN` / `INNER_JOIN` / `RIGHT_JOIN` | 留空 | 留空 |
| `ON条件或分支WHERE` | 条件 | ON 连接条件，如 `t0.CUST_ID = t1.CUST_ID` | 该分支独立 `WHERE` 过滤条件（可选） | 留空 |
| `UNION列对齐映射` | 条件 | 留空 | 留空 | 按 `UNION_TABLE` 顺序用 `\|` 分隔各分支取值：`COLUMN:物理列名`、`CONST:常量值`、`NULL` |

> **提示**：`UNION` 模式下，Sheet 2 的 `来源字段` 必须填写 Sheet 3 中 `UNION_COL` 定义的**输出列别名**（例如 `LOAN_NO`、`SRC_BIZ_TYPE`），无需写表别名。

---

### Sheet 4：`高级规则与变量`

用于配置行级共享变量（`$ctx`）、目标表分流/主键/写策略/行炸裂（`TARGET_RULE`），以及跨任务键值对照落盘（`ID_MAP_OUT`，不限于主键，任意一对一唯一字段或组合键均可）。

| 列名（精确表头） | 必填 | `CTX_VAR`（共享变量） | `TARGET_RULE`（目标表高级策略） | `ID_MAP_OUT`（输出跨任务键值对照） |
|---|:---:|---|---|---|
| `任务编号` | 条件 | 关联 Sheet 1 `任务编号` | 关联 Sheet 1 `任务编号` | 关联 Sheet 1 `任务编号` |
| `规则类型` | 是 | 固定填 `CTX_VAR` | 固定填 `TARGET_RULE` | 固定填 `ID_MAP_OUT` |
| `作用对象` | 是 | 变量名（不含 `$ctx.`），如 `newId`、`rating` | 目标表名，如 `NEW_CLIENT_VIP` | 对照分组名（`domain`），如 `CLIENT_ID` |
| `主表达式/写入条件` | 条件 | Aviator 表达式，如 `seqNext('NEW_CLIENT_MAIN')` | 分流条件 `routeCondition`（布尔表达式，如 `VIP_FLAG == 'Y'`；无分流填 `true` 或留空） | 老键/查值键表达式 `oldKeyExpr`（不限主键，任意一对一唯一字段或组合键），如 `OLD_CLIENT_ID`、`trim(t0.CUST_NO)` |
| `扩展配置` | 条件 | 留空 | 分号 `;` 分隔的键值对（详见下表） | `newKeyExpr=<新值/返回值表达式>`，如 `newKeyExpr=$ctx.newId` |

**`TARGET_RULE` 扩展配置支持的所有键值**（按需组合，英文分号 `;` 分隔）：

| 键名 | 允许值 / 示例 | 说明 |
|---|---|---|
| `pkMode` | `KEEP_SOURCE` / `ALLOC_AUTO_INC` / `EXPR` | 主键策略（保留原主键 / 序列号段分配 / 表达式生成） |
| `pkCol` | 如 `ID`、`CUST_ID` | 目标表主键列名 |
| `seq` | 如 `SEQ_NEW_CLIENT` | 目标表关联的数据库序列名 |
| `autoSyncSeq` | `true` / `false` | 迁移完成后是否自动将目标库序列推进至 `MAX(pk)+1`（默认 `true`） |
| `writeMode` | `AUTO` / `COPY` / `JDBC_BATCH` / `UPSERT` / `SKIP_DUPLICATE` | 覆盖该目标表的写入模式 |
| `preClean` | `NONE` / `TRUNCATE` | 覆盖该目标表的迁移前清空策略 |
| `batchSize` | 如 `5000`、`2000` | 该目标表单批提交行数 |
| `explode` | `MODE:cols:delim:alias:skipEmpty` | 开启行炸裂（1 行变多行），格式详解见下方 |

**`explode` 紧凑格式说明**：`explode=<模式>:<源列列表>:<分隔符>:<循环变量别名>:<是否跳过空值>`
- **列转行模式 (`COLUMNS`)**：把同一行的多个列炸成多条子表记录，例如：
  `explode=COLUMNS:MOBILE_1,MOBILE_2,TEL_OFFICE:,:contact:true`
  - 炸裂时在 Sheet 2 表达式中可用 `contact` 取当前列值、`$explodeIdx` 取序号（`0,1,2...`）、`$explodeCol` 取当前来源列名（如 `'MOBILE_1'`）。
- **分隔符拆行模式 (`SPLIT_STR`)**：把单列中按分隔符拼接的多值炸成多行，例如：
  `explode=SPLIT_STR:TAG_LIST:,:tag:true`（按英文逗号拆 `TAG_LIST`，循环变量名为 `tag`）。
- **特殊分隔符转义规则**：当 `delim`（分隔符）本身包含语法冲突字符时，必须使用百分号转义（导出时平台会自动转义）：`:` → `%3A`、`;` → `%3B`、全角 `；` → `%EF%BC%9B`、`%` → `%25`（例如按分号拆分为 `explode=SPLIT_STR:TAGS:%3B:tag:true`）。

---

### Sheet 5：`字典码表`

维护本批任务依赖的老新码值对照。导入时平台会**跳过已存在字典编码（含全局字典与当前项目字典），仅补齐缺失的新字典**，避免重复创建或覆盖存量字典。

| 列名（精确表头） | 必填 | 示例 | 说明 |
|---|:---:|---|---|
| `字典编码` | 是 | `CERT_TYPE` | 与 Sheet 2 `字典码表编码` 或 `dict('CERT_TYPE', ...)` 一致 |
| `字典名称` | 是 | `证件类型` | 字典中文名称 |
| `老库源值` | 是 | `01` | 老库原始码值（匹配时支持自动去首尾空格） |
| `新库目标值` | 是 | `ID_CARD` | 新库标准码值 |
| `说明` | 否 | `居民身份证` | 码值业务含义 |

---

### Sheet 6：`填写说明与函数速查`

系统下载/导出的 `.xlsx` 文件自带的**只读说明页**，方便同事离线编写 Excel 时随时查表；平台导入时会自动跳过此 Sheet。

---

## 3. 五大真实场景完整范例

以下 5 个范例全部严格遵循 6-Sheet 列头与语法，可直接参考或照抄结构。

---

### 场景 1：1:1 单表迁移（极简 2 Sheet）

**业务场景**：将老库客户表 `OLD_CUSTOMER` 迁移至新库 `NEW_CUSTOMER`，过滤注销记录，清洗空白、字典转换证件类型、跳过系统审计列，并同步导入 `CERT_TYPE` 字典。
> **填写 Sheet**：`任务概览` + `字段映射明细` +（按需）`字典码表`。

#### Sheet 1：`任务概览`

| 任务编号 | 任务名称 | 来源模式 | 主源表 | 主源表别名 | 全局WHERE条件 | 自定义SQL | 目标表清单 | 写入模式 | 清空目标表 | 前置依赖任务 | 备注/AI说明 |
|---|---|---|---|---|---|---|---|---|---|---|---|
| JOB_CUST_1TO1 | 客户基础信息迁移 | SINGLE | OLD_CUSTOMER | t0 | STATUS <> '9' | | NEW_CUSTOMER | AUTO | NONE | | 1:1单表迁移，排除已注销客户 |

#### Sheet 2：`字段映射明细`

| 任务编号 | 目标表名 | 目标字段名 | 目标字段中文名 | 目标字段类型 | 映射方式 | 来源字段 | 来源字段中文名 | 公式或常量值 | 字典码表编码 | 清洗规则 | 默认值 | 超长策略 | 核对状态 | AI推理/业务说明 |
|---|---|---|---|---|---|---|---|---|---|---|---|---|---|---|
| JOB_CUST_1TO1 | NEW_CUSTOMER | CUST_ID | 客户主键 | BIGINT | DIRECT | CUST_ID | 老客户ID | | | | | ERROR | 已确认 | 保留原主键直迁 |
| JOB_CUST_1TO1 | NEW_CUSTOMER | CUST_NAME | 客户姓名 | VARCHAR(100) | DIRECT | CUST_NAME | 姓名 | | | TRIM,EMPTY_TO_NULL | | ERROR | 已确认 | 去首尾空格，空串转NULL |
| JOB_CUST_1TO1 | NEW_CUSTOMER | CERT_TYPE | 证件类型 | VARCHAR(20) | DICT | ID_TYPE | 证件代码 | | CERT_TYPE | TRIM | OTHER | ERROR | 已确认 | 老码01/02转新码，未命中落OTHER |
| JOB_CUST_1TO1 | NEW_CUSTOMER | MOBILE_NO | 手机号 | VARCHAR(20) | DIRECT | PHONE | 联系电话 | | | TRIM,REMOVE_NEWLINE | | TRUNCATE | 待确认 | 清理换行符，超长允许截断 |
| JOB_CUST_1TO1 | NEW_CUSTOMER | DATA_SOURCE | 数据来源 | VARCHAR(20) | CONST | | | LEGACY_CRM | | | | ERROR | 已确认 | 固定标记老CRM来源 |
| JOB_CUST_1TO1 | NEW_CUSTOMER | CREATE_TIME | 创建时间 | TIMESTAMP | EXPR | | | ifNull(CRT_DT, now()) | | | | ERROR | 已确认 | 老库为空时补当前时间 |
| JOB_CUST_1TO1 | NEW_CUSTOMER | UPDATED_AT | 系统更新时间 | TIMESTAMP | SKIP | | | | | | | ERROR | 已确认 | 目标库自动触发维护，无需迁移 |

#### Sheet 5：`字典码表`

| 字典编码 | 字典名称 | 老库源值 | 新库目标值 | 说明 |
|---|---|---|---|---|
| CERT_TYPE | 证件类型 | 01 | ID_CARD | 居民身份证 |
| CERT_TYPE | 证件类型 | 02 | PASSPORT | 护照 |
| CERT_TYPE | 证件类型 | 03 | BIZ_LICENSE | 营业执照 |

---

### 场景 2：N:1 多表关联 JOIN + 跨库 `$ctx` + `targetRow(...)`

**业务场景**：老库借据表 `OLD_LOAN`（`t0`）左连接老库客户扩展表 `OLD_CUST_EXT`（`t1`），合并写入新库 `NEW_LOAN_DETAIL`。同时需要关联**新库里已迁移完成的客户评级表 `NEW_CUST_RATING`**，一次查出 `RATING_LEVEL` 和 `CREDIT_LIMIT` 两列复用；并配置 `前置依赖任务` 确保评级表先迁完。

#### Sheet 1：`任务概览`

| 任务编号 | 任务名称 | 来源模式 | 主源表 | 主源表别名 | 全局WHERE条件 | 自定义SQL | 目标表清单 | 写入模式 | 清空目标表 | 前置依赖任务 | 备注/AI说明 |
|---|---|---|---|---|---|---|---|---|---|---|---|
| JOB_LOAN_JOIN | 借据宽表关联迁移 | JOIN | OLD_LOAN | t0 | t0.LOAN_AMT > 0 | | NEW_LOAN_DETAIL | AUTO | NONE | JOB_RATING_01 | N:1 JOIN老库双表 + 跨新库查客户评级 |

#### Sheet 3：`多源表配置`

| 任务编号 | 配置类型 | 表名 | 别名或顺序 | 关联方式 | ON条件或分支WHERE | UNION列对齐映射 |
|---|---|---|---|---|---|---|
| JOB_LOAN_JOIN | JOIN | OLD_CUST_EXT | t1 | LEFT_JOIN | t0.CUST_ID = t1.CUST_ID | |

#### Sheet 4：`高级规则与变量`

| 任务编号 | 规则类型 | 作用对象 | 主表达式/写入条件 | 扩展配置 |
|---|---|---|---|---|
| JOB_LOAN_JOIN | CTX_VAR | rating | `targetRow('SELECT RATING_LEVEL, CREDIT_LIMIT FROM NEW_CUST_RATING WHERE CUST_ID = ?', t0.CUST_ID)` | |

#### Sheet 2：`字段映射明细`

| 任务编号 | 目标表名 | 目标字段名 | 目标字段中文名 | 目标字段类型 | 映射方式 | 来源字段 | 来源字段中文名 | 公式或常量值 | 字典码表编码 | 清洗规则 | 默认值 | 超长策略 | 核对状态 | AI推理/业务说明 |
|---|---|---|---|---|---|---|---|---|---|---|---|---|---|---|
| JOB_LOAN_JOIN | NEW_LOAN_DETAIL | LOAN_NO | 借据编号 | VARCHAR(64) | DIRECT | t0.LOAN_NO | 借据号 | | | TRIM | | ERROR | 已确认 | JOIN模式下必须带表别名 t0. |
| JOB_LOAN_JOIN | NEW_LOAN_DETAIL | CUST_ID | 客户ID | BIGINT | DIRECT | t0.CUST_ID | 客户ID | | | | | ERROR | 已确认 | |
| JOB_LOAN_JOIN | NEW_LOAN_DETAIL | ORG_CODE | 所属机构 | VARCHAR(32) | DIRECT | t1.ORG_CODE | 经办机构 | | | TRIM | HQ001 | ERROR | 已确认 | 来自副表 t1，缺失落默认总部 |
| JOB_LOAN_JOIN | NEW_LOAN_DETAIL | LOAN_AMT_FEN | 贷款金额(分) | BIGINT | EXPR | | | `yuanToFen(t0.LOAN_AMT)` | | | | ERROR | 已确认 | 老库单位为元，新库统一存分 |
| JOB_LOAN_JOIN | NEW_LOAN_DETAIL | CUST_RATING | 客户评级 | VARCHAR(16) | EXPR | | | `$ctx.rating != nil ? $ctx.rating.RATING_LEVEL : 'UNRATED'` | | | | ERROR | 已确认 | 复用 $ctx.rating 避免重复查新库 |
| JOB_LOAN_JOIN | NEW_LOAN_DETAIL | CUST_LIMIT | 客户授信额度 | DECIMAL(18,2) | EXPR | | | `$ctx.rating != nil ? $ctx.rating.CREDIT_LIMIT : 0` | | | | ERROR | 已确认 | 复用同一次 targetRow 查出的整行 |

---

### 场景 3：N:1 多表纵向合并 UNION（列对齐 + 来源常量标记）

**业务场景**：老库零售贷款表 `OLD_RETAIL_LOAN` 与对公贷款表 `OLD_CORP_LOAN` 结构略有差异（列名不同、部分字段仅其中一表拥有），需要纵向合并写入新库统一台账表 `NEW_LOAN_ALL`，并用常量列标记业务条线 `BIZ_LINE`。

#### Sheet 1：`任务概览`

| 任务编号 | 任务名称 | 来源模式 | 主源表 | 主源表别名 | 全局WHERE条件 | 自定义SQL | 目标表清单 | 写入模式 | 清空目标表 | 前置依赖任务 | 备注/AI说明 |
|---|---|---|---|---|---|---|---|---|---|---|---|
| JOB_LOAN_UNION | 零售与对公贷款合并 | UNION | | | | | NEW_LOAN_ALL | AUTO | TRUNCATE | | N:1 纵向合并两张异构贷款表 |

#### Sheet 3：`多源表配置`

| 任务编号 | 配置类型 | 表名 | 别名或顺序 | 关联方式 | ON条件或分支WHERE | UNION列对齐映射 |
|---|---|---|---|---|---|---|
| JOB_LOAN_UNION | UNION_TABLE | OLD_RETAIL_LOAN | 1 | | STATUS <> 'CANCEL' | |
| JOB_LOAN_UNION | UNION_TABLE | OLD_CORP_LOAN | 2 | | DEL_FLAG = 0 | |
| JOB_LOAN_UNION | UNION_COL | LOAN_NO | STRING | | | `COLUMN:R_LOAN_NO \| COLUMN:C_CONTRACT_NO` |
| JOB_LOAN_UNION | UNION_COL | CUST_NAME | STRING | | | `COLUMN:BORROWER_NAME \| COLUMN:ENTERPRISE_NAME` |
| JOB_LOAN_UNION | UNION_COL | PRINCIPAL_AMT | NUMBER:AUTO_CAST | | | `COLUMN:LOAN_BAL \| COLUMN:TOTAL_AMT` |
| JOB_LOAN_UNION | UNION_COL | INDUSTRY_CODE | STRING | | | `NULL \| COLUMN:IND_CODE` |
| JOB_LOAN_UNION | UNION_COL | BIZ_LINE | STRING | | | `CONST:RETAIL \| CONST:CORP` |

#### Sheet 2：`字段映射明细`

| 任务编号 | 目标表名 | 目标字段名 | 目标字段中文名 | 目标字段类型 | 映射方式 | 来源字段 | 来源字段中文名 | 公式或常量值 | 字典码表编码 | 清洗规则 | 默认值 | 超长策略 | 核对状态 | AI推理/业务说明 |
|---|---|---|---|---|---|---|---|---|---|---|---|---|---|---|
| JOB_LOAN_UNION | NEW_LOAN_ALL | ID | 统一主键 | BIGINT | EXPR | | | `snowflake()` | | | | ERROR | 已确认 | 合并后重分配全局雪花ID |
| JOB_LOAN_UNION | NEW_LOAN_ALL | LOAN_NO | 贷款编号 | VARCHAR(64) | DIRECT | LOAN_NO | UNION输出别名 | | | TRIM | | ERROR | 已确认 | 引用 Sheet 3 UNION_COL 别名 |
| JOB_LOAN_UNION | NEW_LOAN_ALL | CUST_NAME | 客户名称 | VARCHAR(128) | DIRECT | CUST_NAME | UNION输出别名 | | | TRIM | | ERROR | 已确认 | |
| JOB_LOAN_UNION | NEW_LOAN_ALL | PRINCIPAL_AMT | 本金余额 | DECIMAL(18,2) | DIRECT | PRINCIPAL_AMT | UNION输出别名 | | | TO_DECIMAL(2) | 0 | ERROR | 已确认 | |
| JOB_LOAN_UNION | NEW_LOAN_ALL | INDUSTRY_CODE | 行业代码 | VARCHAR(32) | DIRECT | INDUSTRY_CODE | UNION输出别名 | | | | N/A | ERROR | 已确认 | 零售分支为NULL，自动补N/A |
| JOB_LOAN_UNION | NEW_LOAN_ALL | BIZ_LINE | 业务条线 | VARCHAR(16) | DIRECT | BIZ_LINE | UNION常量列 | | | | | ERROR | 已确认 | 自动标记 RETAIL / CORP |

---

### 场景 4：1:N 一表拆多表 + 共享主键 + 条件分流 + 行炸裂

**业务场景**：老库宽表 `OLD_CLIENT_WIDE` 一行拆写入新库 **3 张表**：
1. `NEW_CLIENT_MAIN`：客户主表，统一通过 `$ctx.newId = seqNext('NEW_CLIENT_MAIN')` 生成新主键，并通过 `ID_MAP_OUT` 将 `OLD_CLIENT_ID -> $ctx.newId` 持久化到映射域 `CLIENT_ID` 供下游任务引用；
2. `NEW_CLIENT_VIP`：VIP 权益扩展表，通过 `routeCondition` 仅写入 `VIP_FLAG == 'Y'` 的客户；
3. `NEW_CLIENT_CONTACT`：客户联系方式子表，通过 `rowExplode`（`COLUMNS` 模式）把老表横向 3 列 `MOBILE_1, MOBILE_2, TEL_OFFICE` 炸裂成最多 3 行子表记录（自动跳过空值）。

#### Sheet 1：`任务概览`

| 任务编号 | 任务名称 | 来源模式 | 主源表 | 主源表别名 | 全局WHERE条件 | 自定义SQL | 目标表清单 | 写入模式 | 清空目标表 | 前置依赖任务 | 备注/AI说明 |
|---|---|---|---|---|---|---|---|---|---|---|---|
| JOB_CLIENT_SPLIT | 客户宽表拆主表+VIP+联系方式 | SINGLE | OLD_CLIENT_WIDE | t0 | | | NEW_CLIENT_MAIN,NEW_CLIENT_VIP,NEW_CLIENT_CONTACT | AUTO | NONE | | 1:N 拆3表，共享$ctx.newId并输出ID映射 |

#### Sheet 4：`高级规则与变量`

| 任务编号 | 规则类型 | 作用对象 | 主表达式/写入条件 | 扩展配置 |
|---|---|---|---|---|
| JOB_CLIENT_SPLIT | CTX_VAR | newId | `seqNext('NEW_CLIENT_MAIN')` | |
| JOB_CLIENT_SPLIT | ID_MAP_OUT | CLIENT_ID | `OLD_CLIENT_ID` | `newKeyExpr=$ctx.newId` |
| JOB_CLIENT_SPLIT | TARGET_RULE | NEW_CLIENT_MAIN | `true` | `pkMode=ALLOC_AUTO_INC; pkCol=ID; autoSyncSeq=true` |
| JOB_CLIENT_SPLIT | TARGET_RULE | NEW_CLIENT_VIP | `VIP_FLAG == 'Y'` | `pkMode=KEEP_SOURCE; pkCol=CLIENT_ID` |
| JOB_CLIENT_SPLIT | TARGET_RULE | NEW_CLIENT_CONTACT | `true` | `explode=COLUMNS:MOBILE_1,MOBILE_2,TEL_OFFICE:,:contact:true` |

#### Sheet 2：`字段映射明细`

| 任务编号 | 目标表名 | 目标字段名 | 目标字段中文名 | 目标字段类型 | 映射方式 | 来源字段 | 来源字段中文名 | 公式或常量值 | 字典码表编码 | 清洗规则 | 默认值 | 超长策略 | 核对状态 | AI推理/业务说明 |
|---|---|---|---|---|---|---|---|---|---|---|---|---|---|---|
| JOB_CLIENT_SPLIT | NEW_CLIENT_MAIN | ID | 新客户ID | BIGINT | EXPR | | | `$ctx.newId` | | | | ERROR | 已确认 | 复用共享变量，三表主键严格一致 |
| JOB_CLIENT_SPLIT | NEW_CLIENT_MAIN | CLIENT_NAME | 客户名称 | VARCHAR(100) | DIRECT | CLIENT_NAME | 客户名 | | | TRIM | | ERROR | 已确认 | |
| JOB_CLIENT_SPLIT | NEW_CLIENT_VIP | CLIENT_ID | 客户ID | BIGINT | EXPR | | | `$ctx.newId` | | | | ERROR | 已确认 | 仅 VIP_FLAG=='Y' 写入本表 |
| JOB_CLIENT_SPLIT | NEW_CLIENT_VIP | VIP_LEVEL | VIP等级 | VARCHAR(16) | DIRECT | VIP_LEVEL | 贵宾级别 | | | UPPER | GOLD | ERROR | 已确认 | |
| JOB_CLIENT_SPLIT | NEW_CLIENT_CONTACT | ID | 联系方式主键 | BIGINT | EXPR | | | `snowflake()` | | | | ERROR | 已确认 | 每条炸裂行生成独立子表主键 |
| JOB_CLIENT_SPLIT | NEW_CLIENT_CONTACT | CLIENT_ID | 关联客户ID | BIGINT | EXPR | | | `$ctx.newId` | | | | ERROR | 已确认 | 外键指向主表 $ctx.newId |
| JOB_CLIENT_SPLIT | NEW_CLIENT_CONTACT | CONTACT_TYPE | 联系方式类型 | VARCHAR(20) | EXPR | | | `decode($explodeCol, 'MOBILE_1', 'PRIMARY_MOBILE', 'MOBILE_2', 'BACKUP_MOBILE', 'OFFICE_TEL')` | | | | ERROR | 已确认 | 按炸裂源列名自动区分类型 |
| JOB_CLIENT_SPLIT | NEW_CLIENT_CONTACT | CONTACT_VAL | 联系号码 | VARCHAR(32) | EXPR | | | `trim(contact)` | | | | ERROR | 已确认 | 取行炸裂当前项值 |
| JOB_CLIENT_SPLIT | NEW_CLIENT_CONTACT | SORT_NO | 排序号 | INT | EXPR | | | `$explodeIdx + 1` | | | | ERROR | 已确认 | $explodeIdx 从 0 起始 |

---

### 场景 5：M:N 多表合再拆（JOIN + 分流 + 跨任务 ID 映射）

**业务场景**：老库合同表 `OLD_CONTRACT`（`t0`）左连接老库担保表 `OLD_GUARANTEE`（`t1`），合表后再拆写入新库合同表 `NEW_CONTRACT` 与新库担保关系表 `NEW_CONTRACT_GUAR`（仅当存在担保人 `t1.GUAR_ID != nil` 时写入）。同时，通过 `前置依赖任务=JOB_CLIENT_SPLIT` 与 `idLookup('CLIENT_ID', t0.OLD_CLIENT_ID)` 将老客户 ID 无损换算为场景 4 生成的新客户 ID。

#### Sheet 1：`任务概览`

| 任务编号 | 任务名称 | 来源模式 | 主源表 | 主源表别名 | 全局WHERE条件 | 自定义SQL | 目标表清单 | 写入模式 | 清空目标表 | 前置依赖任务 | 备注/AI说明 |
|---|---|---|---|---|---|---|---|---|---|---|---|
| JOB_CONTRACT_MN | 合同与担保合表再拆 | JOIN | OLD_CONTRACT | t0 | t0.IS_DEL = '0' | | NEW_CONTRACT,NEW_CONTRACT_GUAR | AUTO | NONE | JOB_CLIENT_SPLIT | M:N 2表JOIN后拆写2张新表 |

#### Sheet 3：`多源表配置`

| 任务编号 | 配置类型 | 表名 | 别名或顺序 | 关联方式 | ON条件或分支WHERE | UNION列对齐映射 |
|---|---|---|---|---|---|---|
| JOB_CONTRACT_MN | JOIN | OLD_GUARANTEE | t1 | LEFT_JOIN | t0.CONTRACT_NO = t1.CONTRACT_NO | |

#### Sheet 4：`高级规则与变量`

| 任务编号 | 规则类型 | 作用对象 | 主表达式/写入条件 | 扩展配置 |
|---|---|---|---|---|
| JOB_CONTRACT_MN | CTX_VAR | contractId | `seqNext('NEW_CONTRACT')` | |
| JOB_CONTRACT_MN | CTX_VAR | newClientId | `idLookup('CLIENT_ID', t0.OLD_CLIENT_ID)` | |
| JOB_CONTRACT_MN | TARGET_RULE | NEW_CONTRACT | `true` | `pkMode=ALLOC_AUTO_INC; pkCol=ID; autoSyncSeq=true` |
| JOB_CONTRACT_MN | TARGET_RULE | NEW_CONTRACT_GUAR | `t1.GUAR_ID != nil` | `writeMode=JDBC_BATCH; batchSize=2000` |

#### Sheet 2：`字段映射明细`

| 任务编号 | 目标表名 | 目标字段名 | 目标字段中文名 | 目标字段类型 | 映射方式 | 来源字段 | 来源字段中文名 | 公式或常量值 | 字典码表编码 | 清洗规则 | 默认值 | 超长策略 | 核对状态 | AI推理/业务说明 |
|---|---|---|---|---|---|---|---|---|---|---|---|---|---|---|
| JOB_CONTRACT_MN | NEW_CONTRACT | ID | 合同新主键 | BIGINT | EXPR | | | `$ctx.contractId` | | | | ERROR | 已确认 | 共享号段主键 |
| JOB_CONTRACT_MN | NEW_CONTRACT | CONTRACT_NO | 合同编号 | VARCHAR(64) | DIRECT | t0.CONTRACT_NO | 合同号 | | | TRIM | | ERROR | 已确认 | |
| JOB_CONTRACT_MN | NEW_CONTRACT | CLIENT_ID | 关联新客户ID | BIGINT | EXPR | | | `$ctx.newClientId` | | | | ERROR | 已确认 | 来自上游 JOB_CLIENT_SPLIT 映射 |
| JOB_CONTRACT_MN | NEW_CONTRACT | CONTRACT_AMT | 合同金额 | DECIMAL(18,2) | DIRECT | t0.AMT | 金额 | | | TO_DECIMAL(2) | 0 | ERROR | 已确认 | |
| JOB_CONTRACT_MN | NEW_CONTRACT_GUAR | ID | 担保关系主键 | BIGINT | EXPR | | | `snowflake()` | | | | ERROR | 已确认 | 仅 t1.GUAR_ID != nil 才写入 |
| JOB_CONTRACT_MN | NEW_CONTRACT_GUAR | CONTRACT_ID | 合同新主键 | BIGINT | EXPR | | | `$ctx.contractId` | | | | ERROR | 已确认 | 与主表同批共享新合同ID |
| JOB_CONTRACT_MN | NEW_CONTRACT_GUAR | GUAR_NAME | 担保人名称 | VARCHAR(100) | DIRECT | t1.GUAR_NAME | 担保人 | | | TRIM | | ERROR | 已确认 | |
| JOB_CONTRACT_MN | NEW_CONTRACT_GUAR | GUAR_AMT | 担保金额 | DECIMAL(18,2) | EXPR | | | `ifNull(t1.GUAR_AMT, t0.AMT)` | | | | ERROR | 已确认 | 未填担保额默认取合同金额 |

---

## 4. 内置 Aviator 函数与清洗规则速查

### 4.1 Aviator 内置函数速查（用于 Sheet 2 `EXPR`、Sheet 4 `CTX_VAR` / `routeCondition`）

#### 1. 主键与唯一 ID 生成
| 函数签名 | 说明 | 示例 |
|---|---|---|
| `seqNext('表名')` | 高性能内存号段自增 ID（推荐用于共享主键） | `seqNext('NEW_CLIENT_MAIN')` |
| `snowflake()` | 生成 64 位长整型雪花 ID | `snowflake()` |
| `uuid()` | 生成 36 位带连字符 UUID | `uuid()` |
| `uuid32()` | 生成 32 位无连字符 UUID | `uuid32()` |

#### 2. 跨库查询、字典与 ID 映射
| 函数签名 | 说明 | 示例 |
|---|---|---|
| `dict('字典编码', 值[, 默认值])` | 查项目字典码表（自动尝试去首尾空格） | `dict('CERT_TYPE', t0.ID_TYPE, 'OTHER')` |
| `idLookup('对照分组名', 关联键值)` | 查上游任务通过 `ID_MAP_OUT` 沉淀的键值对照（支持老主键、唯一业务编码或组合键反查主表新 ID/值） | `idLookup('CLIENT_ID', t0.OLD_CLIENT_NO)` |
| `dbLookup('新表名', '键列', 键值, '返回列'[, 默认值])` | 按键查新库单列（带本地缓存） | `dbLookup('NEW_ORG', 'OLD_CODE', t0.ORG, 'ID', 0)` |
| `targetSql('SELECT ... WHERE k = ?', p1, ...)` | 执行只读 SQL 查新库单个标量值（带缓存） | `targetSql('SELECT ID FROM NEW_USER WHERE CODE=?', t0.U)` |
| `targetRow('SELECT c1,c2 FROM ... WHERE k = ?', p1, ...)` | 查新库整行返回 Map（**强烈建议配合 `$ctx` 变量复用多列**） | `targetRow('SELECT LEVEL,LIMIT_AMT FROM NEW_RATING WHERE ID=?', t0.CID)` |

#### 3. 空值处理与条件分支
| 函数签名 | 说明 | 示例 |
|---|---|---|
| `ifNull(值, 默认值)` | 仅当值为 `nil` 时返回默认值（替代 Oracle `NVL`） | `ifNull(t0.AMT, 0)` |
| `ifBlank(值, 默认值)` | 值为 `nil` 或纯空白字符串时返回默认值 | `ifBlank(t0.REMARK, '无')` |
| `coalesce(v1, v2, ...)` | 返回第一个非 `nil` 且非空串 `""` 的参数 | `coalesce(t0.MOBILE, t0.TEL, '未知')` |
| `isBlank(值)` / `isNotBlank(值)` | 判断是否为空或纯空白（返回布尔值） | `isNotBlank(t0.EMAIL)` |
| `ifElse(条件, 真值, 假值)` | 条件三元函数（也可直接用 `cond ? a : b`） | `ifElse(t0.AMT > 1000, 'HIGH', 'NORMAL')` |
| `decode(值, k1, v1, k2, v2, ..., 默认值)` | 类 Oracle `DECODE` 多分支等值匹配 | `decode(t0.SEX, '1', 'M', '2', 'F', 'U')` |

#### 4. 字符串处理、脱敏与哈希
| 函数签名 | 说明 | 示例 |
|---|---|---|
| `concat(a, b, ...)` | 空安全拼接多个值（`nil` 自动忽略） | `concat(t0.PROV, '-', t0.CITY)` |
| `trim(s)` / `upper(s)` / `lower(s)` | 去首尾空格 / 转大写 / 转小写（空安全） | `upper(trim(t0.CODE))` |
| `substr(s, start[, len])` | 按起始位置截取（支持负下标从末尾倒数） | `substr(t0.ID_CARD, 6, 8)` |
| `left(s, n)` / `right(s, n)` | 取左/右侧前 `n` 个字符 | `right(t0.CARD_NO, 4)` |
| `lpad(s, len[, padStr])` / `rpad(s, len[, padStr])` | 左补齐 / 右补齐至指定长度 | `lpad(t0.SEQ_NO, 8, '0')` |
| `replace(s, target, repl)` | 字面量替换 | `replace(t0.TEL, '-', '')` |
| `regexReplace(s, regex, repl)` | 正则替换 | `regexReplace(t0.NAME, '\\s+', '')` |
| `splitGet(s, sep, idx[, 默认值])` | 按分隔符切分取第 `idx` 项（支持负下标） | `splitGet(t0.FULL_PATH, '/', -1, '')` |
| `length(s)` | 字符串长度（`nil` 返回 `0`） | `length(t0.ID_CARD)` |
| `mask(s, head, tail[, maskChar])` | 保留前 `head` 位与后 `tail` 位脱敏 | `mask(t0.PHONE, 3, 4)` → `138****5678` |
| `md5(s)` / `sha256(s)` | 计算 16 进制摘要哈希 | `sha256(t0.ID_CARD)` |

#### 5. 数值与金额换算
| 函数签名 | 说明 | 示例 |
|---|---|---|
| `round(val[, scale])` | 四舍五入（`HALF_UP`，默认取整） | `round(t0.RATE, 4)` |
| `toInt(val[, def])` / `toLong(val[, def])` / `toDecimal(val[, def])` | 安全数值类型转换（自动清理千分位逗号） | `toDecimal(t0.AMT_STR, 0)` |
| `yuanToFen(val)` / `fenToYuan(val)` | 元 ↔ 分高精度 `BigDecimal` 换算 | `yuanToFen(t0.PRICE)` |

#### 6. 日期时间与 JSON
| 函数签名 | 说明 | 示例 |
|---|---|---|
| `now()` / `today()` | 当前日期时间 / 当前日期 | `now()` |
| `formatDate(val[, pattern])` | 格式化为字符串（默认 `yyyy-MM-dd HH:mm:ss`） | `formatDate(t0.CRT_TIME, 'yyyyMMdd')` |
| `parseDate(str[, pattern])` | 字符串解析为日期时间 | `parseDate(t0.BIZ_DT, 'yyyyMMdd')` |
| `timestamp([val])` / `fromTimestamp(num)` | 时间与时间戳互转（自动兼容秒/毫秒） | `fromTimestamp(t0.TS_SEC)` |
| `dateAdd(dt, amount, unit)` / `dateDiff(dt1, dt2, unit)` | 日期加减/求差（`unit` 支持 `Y/M/W/D/H/MI/S`） | `dateAdd(t0.START_DT, 30, 'D')` |
| `year(dt)` / `month(dt)` / `day(dt)` | 提取年 / 月 / 日 | `year(t0.CRT_TIME)` |
| `jsonGet(jsonStr, path[, 默认值])` | 提取 JSON 路径值（支持 `$.a.b[0].c`） | `jsonGet(t0.EXT_JSON, '$.addr.city', '')` |

#### 7. 内置运行时变量
| 变量 | 适用场景 | 说明 |
|---|---|---|
| `$ctx.<变量名>` | 所有表达式 | 引用 Sheet 4 `CTX_VAR` 中定义的共享变量（每条源记录仅求值 1 次） |
| `item`（或自定义 `alias`） | `rowExplode` 目标表 | 当前炸裂项的值 |
| `$explodeIdx` | `rowExplode` 目标表 | 当前炸裂序号，从 `0` 开始递增 |
| `$explodeCol` | `COLUMNS` 模式炸裂 | 当前正在炸裂的源字段名（如 `'MOBILE_1'`） |

---

### 4.2 内置清洗规则速查（Sheet 2 `清洗规则` 列，多个用英文逗号分隔）

| 清洗规则编码 | 作用说明 | 典型场景 |
|---|---|---|
| `TRIM` | 去除首尾空白字符 | 几乎所有字符串字段推荐默认开启 |
| `UPPER` / `LOWER` | 全部转大写 / 全部转小写 | 证件号、状态码、邮箱标准化 |
| `STRIP_NUL` | 清除 `\0` 空字节 | Oracle/DM8 迁往 PostgreSQL/openGauss 必防脏字符 |
| `REMOVE_NEWLINE` | 去除 `\r` / `\n` 换行符 | 手机号、姓名、编码类字段清理 |
| `EMPTY_TO_NULL` | 纯空白字符串转 `NULL`（随后可触发 `默认值`） | Oracle 空串语义对齐 |
| `MASK_PHONE` / `MASK_IDCARD` | 手机号 / 身份证号内置标准脱敏 | 测试库/脱敏环境迁移 |
| `TO_INT` / `TO_LONG` / `TO_DECIMAL` / `TO_DECIMAL(2)` | 字符串转整型/长整型/定点数（支持指定小数位） | 老库 `VARCHAR` 金额转 `DECIMAL` |
| `YUAN_TO_FEN` / `FEN_TO_YUAN` | 元转分 / 分转元 | 金融金额单位统一 |
| `STRIP_TRAILING_ZERO` | 去除小数末尾多余的 `0`（如 `12.300` → `12.3`） | 数值转文本展示 |
| `ZERO_TO_NULL` | 数值 `0` 转 `NULL` | 缺失值误存为 `0` 的外键清理 |
| `FORMAT_DATE(yyyy-MM-dd)` | 按指定格式格式化日期为字符串 | 日期转定长字符串 |
| `NULL_TO_EMPTY` / `NULL_TO_SPACE` / `NULL_TO_ZERO` / `NULL_TO_DEFAULT` | `NULL` 值兜底为空串 / 空格 / `0` / 目标列默认值 | 目标表 `NOT NULL` 字段防报错 |

---

## 5. 高频踩坑与避坑清单

1. **`JOIN` 模式务必写全表别名前缀**
   - 错误写法：`来源字段` 填 `CUST_ID`，表达式写 `AMT * 100`（当 `t0` 与 `t1` 同名时直接歧义报错）。
   - 正确写法：`t0.CUST_ID`、`t1.ORG_CODE`、`t0.AMT * 100`。
   - *说明*：如果某裸字段在关联表中**唯一存在**，预检阶段会自动补全为 `别名.字段` 并记录在 `autoFixes`；若多表同名则会报 `ERROR`。

2. **不迁移的字段请填 `SKIP`，不要填 `CONST` 留空**
   - 填 `SKIP`（或 `忽略`）时，平台跳过该字段映射，目标库会正常使用其 `DEFAULT` 值或自增序列；若误设为 `CONST` 且常量值留空，会显式往该列插入空值/NULL，反而触发 `NOT NULL` 报错。

3. **AI 生成有少量报错时，善用「存为停用草稿 (`allowDraftOnError`)」**
   - 导入弹窗默认勾选 `含校验错误时存为停用草稿 (enabled=0)`。遇到 20 个任务里只有 2 个报错时，**直接导入落地骨架**，再到可视化编辑器里按红点定位修改，比反复改 Excel 重传高效得多。

4. **使用 `targetRow` / `targetSql` / `dbLookup` / `idLookup` 必须配好 DAG 前置依赖**
   - 任何查询**新库表**或读取上游 `ID_MAP_OUT` 映射域的任务，都必须在 Sheet 1 **`前置依赖任务`** 中写明上游任务编号；否则并发调度时上游尚未落盘，会查出大量 `NULL`。
   - **性能铁律**：需要从同一张新库表取 2 个以上字段时，**必须**在 Sheet 4 用 `CTX_VAR` + `targetRow(...)` 一次查出整行，再在 Sheet 2 通过 `$ctx.xxx.COL1`、`$ctx.xxx.COL2` 复用，切勿逐字段重复调用 `targetSql`。

5. **Aviator 语法不是 SQL！避开这 4 个高频语法错误**
   - 没有 Oracle 的 `nvl(...)` → 请用 **`ifNull(a, b)`**、**`ifBlank(a, b)`** 或 **`coalesce(a, b)`**。
   - 判等必须用 **`==`** / **`!=`**，不要写单等号 `=`；空值关键字是 **`nil`**（不是 `NULL`）。
   - 逻辑运算符用 **`&&`** / **`||`** / **`!`**，不要写 `AND` / `OR` / `IS NOT NULL`。
   - 字符串常量用单引号 `'ACTIVE'`（Aviator 中 `==` 两侧类型清晰不易出错）。

6. **1:N 拆表共享主键：禁止在多个表各写一次 `seqNext`**
   - 错误写法：主表和子表的 `ID`/`CLIENT_ID` 各自写 `seqNext('NEW_CLIENT')` → 导致主表拿到 `1001`、子表拿到 `1002`，外键彻底断链！
   - 正确写法：在 Sheet 4 定义 `CTX_VAR`：`newId = seqNext('NEW_CLIENT')`，主表和所有子表统一引用 `$ctx.newId`。

7. **`UNION` 模式的来源字段只能写 `UNION_COL` 输出别名**
   - Sheet 2 不要填原始物理表列名或 `t0.XXX`，必须与 Sheet 3 `UNION_COL` 的 `表名`（输出别名）列逐字一致；且 `UNION列对齐映射` 中用 `|` 分隔的段数必须与 `UNION_TABLE` 的分支数量严格相等。

8. **Excel 表格格式红线**
   - 数据 Sheet（1~5）**严禁合并单元格**。
   - **严禁在表达式列以 `=` 开头**（会被 Excel 当成本地表格公式求值成 `#NAME?` 导致导入失败）；直接写 Aviator 表达式本身，如 `concat(t0.A, t0.B)`。

9. **谨慎设置 `超长策略 = TRUNCATE`**
   - 默认 `ERROR` 会在老库数据超出新库字段长度时将记录安全隔离至脏数据中心，防止静默丢字。**仅对备注、地址、日志等非核心长文本**改为 `TRUNCATE`，主键、证件号、账号、金额字段请保持 `ERROR`。

10. **选对导入冲突策略**
    - 首次导入 / AI 方案对比 → 选 **`RENAME`**（自动加后缀新建，绝对安全）。
    - 从平台导出 Excel → 团队批量修改 → 原位回导更新 → 选 **`OVERWRITE`**。
    - 多人分批补录新表，不想动已完成任务 → 选 **`SKIP`**。
