---
description: DB Migrator 项目前端设计开发规范（Linear / Catalyst · Cool Slate + 靛蓝主色锚点）、代码变更后的强制重新打包重启流程以及自动 Git 提交推送规范。
---

# DB Migrator 项目开发与交付规范

本项目为异构数据库可视化迁移平台（Spring Boot 2.7 + React 18 + Vite + Ant Design 5 + `@xyflow/react`），以单 Fat JAR（`backend/target/db-migrator-app.jar`，内嵌 `frontend/dist`）方式运行于 `8899` 端口。所有前端与后端改动必须严格遵守以下规范。

---

## 1. 前端视觉与 UI 设计规范（Linear / Catalyst · Cool Slate + 靛蓝主色锚点）

本项目全站采用 **Linear / Catalyst（Cool Slate + Indigo 靛蓝主色锚点）** 浅色单主题风格，保持轻简纯粹与高辨识度的四层表面景深，**不添加深浅色切换开关**。

### 1.1 色彩与表面令牌（严禁硬编码杂色）
所有样式优先使用 `frontend/src/styles.css` 中定义的 CSS 变量与 `frontend/src/theme/geistTheme.ts` 中的 Ant Design 5 Token：
- **画布与表面（四层景深）**：页面画布 `--bg-canvas: #f2f4f8`；卡片/容器 `--bg-surface: #ffffff`；分组表单容器 `--bg-group: #f7f8fb`（`.form-section-group`）；次级/只读浅底 `--bg-subtle: #f1f3f8`；悬停底色 `--bg-hover: #f4f6fa`；激活浅底 `--bg-active: #eef2ff`。
- **边框与层次**：默认容器边框 `1px solid #dde2eb`（`--border-default`），弱分割线 `#e8ecf4`（`--border-muted`），悬浮/强边框 `#c2cad8`（`--border-strong`），输入控件清晰边框 `#c5cedd`（`--border-input`），配合极轻微阴影 `--shadow-xs` / `--shadow-input`。
- **文字层级**：主文字 `#0f172a`（`--text-primary`），次级 `#334155`（`--text-secondary`），弱化说明 `#475569`（`--text-muted`），占位/极弱 `#64748b`（`--text-subtle`）。
- **主操作色（Indigo 靛蓝锚点）**：主按钮、Switch 开启态、Tabs 指示条、Progress 默认色、侧边栏/四步流水线激活态统一使用 `--brand-primary: #4f46e5`（悬停 `--brand-primary-hover: #4338ca`，激活 `--brand-active: #3730a3`，柔和激活底 `--brand-soft: #eef2ff`，浅边框 `--brand-border: #c7d2fe`，强调文字 `--brand-text: #4338ca`），配纯白文字 `#ffffff`。
- **输入控件表面层级与防迷失规范**：
  - 所有可编辑输入控件（`Input` / `InputNumber` / `DatePicker` / `Select` 触发器 / `.fm-light-box` / 表达式与 SQL 输入槽）默认采用**纯白底 `#ffffff` + `1px solid #c5cedd` 高对比边框 + 微质感阴影 `0 1px 2px rgba(15, 23, 42, 0.05)`**；鼠标悬停边框即时高亮至 `#6366f1`；聚焦/展开态呈现 `#4f46e5` 边框与 `0 0 0 3.5px rgba(79, 70, 229, 0.16)` 柔和靛蓝焦点环。
  - 禁用/只读控件及 `.readonly-field-box` 统一使用浅灰底 `#f1f3f8` + 淡边框 `#e2e8f0`（或虚线框）+ 无阴影 + `#64748b` 文字，一眼区分“可编辑输入”与“只读/禁用”。
  - 密集表单弹窗/设置页应使用 `.form-section-group`（`#f7f8fb` 微冷灰分组块）+ `.form-section-title`（`3px × 12px` 靛蓝左竖标）托起纯白输入槽；下拉菜单弹层（`.ant-select-dropdown` / `.ant-cascader-dropdown`）及多选标签保持既有清爽样式与交互不变。
- **克制语义色**：仅用于状态胶囊、数据指示点与校验结论：
  - 蓝（进行中 / 链接 / 1:N）：`#2563eb` / 浅底 `#eff6ff` / 边框 `#bfdbfe`
  - 绿（成功 / 目标库 / 在线）：`#10b981` / 浅底 `#ecfdf5` / 边框 `#a7f3d0`
  - 琥珀（警告 / 暂停 / 源库角色 / 分流）：`#f59e0b` / 浅底 `#fffbeb` / 边框 `#fde68a`
  - 红（失败 / 脏数据 / 危险操作）：`#ef4444` / 浅底 `#fef2f2` / 边框 `#fecaca`
  - 紫（N:1 / 炸裂 / 表达式）：`#7c3aed` / 浅底 `#f5f3ff` / 边框 `#ddd6fe`
- **禁止项**：禁止使用 Ant Design 默认高饱和彩虹 `<Tag color="orange|magenta|geekblue|cyan|purple">`，禁止重新引入传统深蓝重色侧边栏或深蓝顶栏（终端日志容器 `.terminal-box` 除外）。

### 1.2 排版与等宽数字
- 正文字体：`Inter, -apple-system, BlinkMacSystemFont, 'Segoe UI', 'PingFang SC', 'Hiragino Sans GB', 'Microsoft YaHei', sans-serif`。
- 等宽字体（`.mono` / `.code-inline`）：所有**项目编码、任务编码、批次号、表名、列名、Schema、JDBC URL、SQL、版本号、分片编号及数值指标**必须使用 `.mono` 与 `font-variant-numeric: tabular-nums` 对齐。

### 1.3 组件、图标与布局约定
- **图标统一**：所有新旧页面统一使用 `lucide-react` 线性图标（常规 `13px–16px`，`strokeWidth={1.75–2}`），不再新增 `@ant-design/icons` 依赖用法。
- **基础原语复用**：优先使用 `frontend/src/components/ui/GeistUI.tsx` 提供的组件：
  - `PageHeader`：统一页面标题、副标题与右侧操作按钮区。
  - `KpiCard`：统一 4 格统计卡片（`.geist-kpi-grid`）及等宽指标呈现。
  - `StatusPill`：统一状态胶囊与可选脉冲指示点（`dot` / `pulse` / `mono`）。
- **工作台与画布**：
  - 项目工作台保持一体化 4 步可点击流水线（`.geist-stepper`），避免重复堆叠 Steps + Tabs 双层导航。
  - ReactFlow DAG 画布保持浅色点阵背景（`BackgroundVariant.Dots`，`#d4d4d8`）、Geist 1px 边框节点卡片（`.dag-node-card`）与平滑动画依赖线。
  - 日志输出与 SQL 预览使用 `.terminal-box`（`#09090b` 炭黑底 + 等宽字体）；分片矩阵使用 `.shard-matrix` 与 `.shard-cell`。
- **全屏映射编辑器**：保持顶部浅色磨砂工具栏（`.editor-topbar`）与策略配置条（`.editor-strategy-bar`），禁止恢复为厚重深色顶栏。
- **弹窗与表单对齐规范**：所有 `Modal` / `Drawer` / 卡片内的多列表单必须统一使用 AntD 24 栅格 `<Row gutter={16}>` + `<Col>`（禁止在 `<Space>` 中硬编码像素宽度），保持上下行栅格对齐；所有多列 `Form.Item` 标签保持单行精炼（补充说明放入 `tooltip` 或 `placeholder`，禁止长括号文字导致标签换行错位）；所有同级 `Input` / `Input.Password` / `InputNumber` / `Select` 按当前字号档位保持像素级等高（标准 `standard` 为 `36px` / `small` `30px`，默认大号 `comfort` 为 `38px` / `small` `32px`，超大 `large` 为 `42px` / `small` `36px`）。

---

## 2. 强制构建、重新打包与重启流程（每次改动后必执行）

**无论修改了前端还是后端代码，每次完成修改后都必须执行完整的重新打包与重启流程，不得跳过：**

1. **前端校验与构建**（如修改了 `frontend/` 下任意文件）：
   ```powershell
   cd d:\ai-product\databaseTrans\frontend
   npx.cmd tsc --noEmit
   npm.cmd run build
   ```
   确认 TypeScript 零错误且 `frontend/dist` 已更新。

2. **停止旧服务进程**（Windows 下运行的 JAR 会锁定 `backend/target/db-migrator-app.jar`，必须先停止旧进程再执行 Maven 打包）：
   ```powershell
   Get-CimInstance Win32_Process | Where-Object { $_.CommandLine -match 'db-migrator-app\.jar' } | ForEach-Object { Stop-Process -Id $_.ProcessId -Force }
   ```

3. **重新打包单 Fat JAR**（Maven `maven-resources-plugin` 会自动将 `frontend/dist` 打入 JAR 内 `static/`）：
   ```powershell
   cd d:\ai-product\databaseTrans
   mvn.cmd clean package -DskipTests
   ```
   确认 `backend/target/db-migrator-app.jar` 构建成功（`BUILD SUCCESS`）。

4. **后台重启服务（8899 端口）**：
   使用后台守护进程方式启动：
   ```powershell
   java -Xms512m -Xmx2g -jar D:\ai-product\databaseTrans\backend\target\db-migrator-app.jar --server.port=8899
   ```

5. **健康与静态资源校验**：
   启动后验证 `http://127.0.0.1:8899/api/system/info` 返回 `200 OK` 且首页 `http://127.0.0.1:8899/` 引用的前端资源文件名与最新 `frontend/dist/index.html` 一致。

---

## 3. Windows PowerShell 5.1 调接口与中文 UTF-8 防乱码规范（严禁违反）

Windows PowerShell 5.1 的 `Invoke-RestMethod` / `Invoke-WebRequest` 在服务端响应头为 `application/json`（未显式携带 `;charset=UTF-8`）时，会默认按 **ISO-8859-1** 解码中文，若将读取出的字段再次 `PUT`/`POST` 回写会造成数据库永久性二次乱码！所有通过脚本调用本平台 API 或读写含中文文件时必须严格遵守：

1. **禁止使用 `Invoke-RestMethod` 读取含中文的 JSON 后直接回写**：
   - 读取含中文字段（如项目名、数据源名、任务名、备注、字典名等）时，**必须使用 `System.Net.WebClient` 并显式指定 UTF-8 编码**，禁止直接把 `Invoke-RestMethod` 的返回值字段塞回 `PUT`/`POST` 请求体：
     ```powershell
     function Get-Utf8Json($url) {
         $wc = New-Object System.Net.WebClient
         $wc.Encoding = [System.Text.Encoding]::UTF8
         return ($wc.DownloadString($url) | ConvertFrom-Json)
     }
     ```
2. **所有 `POST` / `PUT` 请求体必须显式编码为 UTF-8 字节数组**：
   - 发送 JSON 时必须同时指定 `-ContentType "application/json; charset=utf-8"` 且 `-Body ([System.Text.Encoding]::UTF8.GetBytes($json))`，禁止直接传字符串给 `-Body`。
3. **写文件时禁止用默认带 BOM 的 `-Encoding UTF8` 写 Java/脚本源码**：
   - 如需在 PowerShell 中生成 `.java` 等源码文件，必须使用 `[System.IO.File]::WriteAllText($path, $text, (New-Object System.Text.UTF8Encoding($false)))`。
4. **每次通过脚本创建或更新含中文的数据后必须做 UTF-8 回读校验**：
   - 写完后必须立即用上述 `Get-Utf8Json` 回读确认中文名称与备注无乱码（不得出现 `ä¸­`、`æœ¬` 等 Mojibake 字符）。

---

## 4. 系统管控库（`MIGZYZ_*`）表结构演进与增量建表 SQL 规范（严禁破坏存量数据）

本项目在内网长期运行时，外部管控库（DM8 / openGauss / PostgreSQL / MySQL / Oracle）与本地 H2 库中会沉淀大量已配置的数据源、项目、映射任务与历史执行数据。所有涉及管控库 `MIGZYZ_*` 表结构的后续变更，**必须严格遵守「基线冻结 + 增量追加」原则，确保老环境 100% 无损保留存量数据**：

1. **严禁直接修改已发布的 V1 基线 `CREATE TABLE` 语句**：
   - `MetaStoreSchemaInitializer.TABLES` 中已发布的 15 张基线表 `createBodyTemplate` 与基线索引视为 **V1 冻结基线**，严禁直接往旧表 `CREATE TABLE` 里硬插新字段、修改旧字段类型或删除旧列（否则老环境因表已存在会跳过 `CREATE TABLE` 导致运行报错，且 DBA 无法在不删表的情况下升级）。
2. **所有后续变更必须以增量 `ALTER` / 索引语句追加至 `INCREMENTAL_MIGRATIONS`**：
   - 包括但不限于：**新增字段（`ADD_COLUMN`）**、**修改字段长度/类型/默认值（`MODIFY_COLUMN`）**、**废弃删除字段（`DROP_COLUMN`）**、**新增索引/唯一索引（`ADD_INDEX` / `ADD_UNIQUE_INDEX`）**、**删除旧索引（`DROP_INDEX`）**、**存量数据回填（`RAW_SQL`）**；
   - 每一批变更必须标注递增版本号（`V2`、`V3`、...）、日期与变更说明，并确保所有支持方言（DM8 / openGauss / PostgreSQL / MySQL / Oracle / H2）语法正确、可重入。
3. **启动自动初始化必须保持增量幂等**：
   - `MetaStoreSchemaInitializer.ensureSchema()` 启动时先幂等检查 V1 基线表与基线索引，再按版本号顺序逐条幂等执行 `INCREMENTAL_MIGRATIONS`（通过 `columnExists` 探测列存在性、安全跳过已存在的索引或已删除对象），**绝不执行 `DROP TABLE` 或 `TRUNCATE`**。
4. **页面「导出全量建表 SQL」必须清晰拆分为两段**：
   - **第一部分（PART 1 · V1 基线建表脚本）**：仅供全新空库首次初始化使用；
   - **第二部分（PART 2 · V2+ 增量变更脚本）**：按版本号列出所有 `ALTER TABLE` / `CREATE INDEX` / `DROP INDEX` 增量语句；**全新库顺序执行整份脚本即可得到最新结构，已有老库原地升级只需复制 PART 2 对应版本之后的增量 SQL 交由 DBA 执行，100% 保留原有数据**。
   - 若未来新增全新的一张管控表（如第 16 张表），也需标注版本号并确保可安全幂等追加，不影响已有表数据。

---

## 5. 代码变更后的 Git 自动提交与推送规范（每次验证通过后必执行）

本项目已接入 GitHub 远程仓库（`origin -> git@github.com:zyzand666/databaseTrans-.git`，默认分支 `main`，对象格式 `SHA-256`）。**每次完成代码或文档修改、并通过第 2 节构建/打包/重启校验后，必须自动执行 Git 提交与推送，确保每次交付均有清晰可追溯的版本记录**：

1. **先做敏感文件与工作区检查**：
   - 执行 `git status --short` 核对变更清单，确认 `.gitignore` 生效，**严禁提交** `data/`（含 `.secret.key`、`meta-store.json`、H2/MapDB 库与日志）、`backend/target/`、`frontend/dist/`、`frontend/node_modules/`、`drivers/*.jar` 或任何临时调试文件与明文密码。
2. **仅在构建与校验通过后提交**：
   - 前端改动需通过 `npx.cmd tsc --noEmit` 与 `npm.cmd run build`，后端改动需通过 `mvn.cmd clean package` 并完成 `8899` 服务健康校验后，再执行 `git add` 与 `git commit`（纯文档/配置变更可直接提交）。
3. **规范化中文提交信息（Conventional Commits + 必须使用中文）**：
   - **每次提交都必须编写清晰的中文 Commit Message**（严禁留空或纯英文），格式为 `<前缀>: <中文改动说明>`，前缀使用 `feat:`、`fix:`、`refactor:`、`perf:`、`style:`、`docs:`、`chore:`（例如 `fix: 映射任务保存支持强制保存草稿版本`、`feat: 新增批量改配置与全项目批量体检`）。
   - 在 Windows PowerShell 5.1 下执行提交时，建议通过 UTF-8 无 BOM 文件传参（`git commit -F <msgFile>`）并在提交后用 `git log -1 --oneline` 回读确认中文无乱码。
4. **自动推送到远端 `origin/main`**：
   - 提交后立即执行 `git push origin main`，并在最终回复中给出本次 Commit Hash 与推送状态。
   - 若旧终端进程尚未刷新 `PATH`，可回退调用 `C:\Program Files\Git\cmd\git.exe`。
   - 严禁使用 `git push --force` 强推 `main` 分支，也严禁在未确认的情况下丢弃用户未提交的本地修改。
