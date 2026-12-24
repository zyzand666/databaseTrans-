import React, { useState } from 'react';
import { Modal, Popover } from 'antd';
import { HelpCircle, Sparkles } from 'lucide-react';
import { StatusPill, type PillTone } from '../ui/GeistUI';
import type { IdGenType } from './sourceIntentCodec';

export type PickerHelpTab =
  | 'DIRECT'
  | 'PARENT_PK'
  | 'TARGET_LOOKUP'
  | 'SOURCE_LOOKUP'
  | 'ID_GEN'
  | 'CONST_EXPR';

export type PickerHelpKey =
  | 'TAB_DIRECT'
  | 'TAB_PARENT_PK'
  | 'TAB_TARGET_LOOKUP'
  | 'TAB_SOURCE_LOOKUP'
  | 'TAB_ID_GEN'
  | 'TAB_CONST_EXPR'
  | 'DIRECT_UPGRADE'
  | 'SPLIT_SHARED_PK'
  | 'PARENT_SELECT_JOB'
  | 'PARENT_LOCAL_COL'
  | 'PARENT_DEFAULT_VAL'
  | 'PARENT_TRIM'
  | 'PARENT_AUTO_DEP'
  | 'LOOKUP_REUSE'
  | 'LOOKUP_MODE_SWITCH'
  | 'LOOKUP_TABLE_AND_COL'
  | 'LOOKUP_CONDITIONS'
  | 'LOOKUP_ORDER'
  | 'LOOKUP_DEFAULT'
  | 'LOOKUP_SQL_EDITOR'
  | 'LOOKUP_SQL_ARGS'
  | 'LOOKUP_SQL_RETURN_MODE'
  | 'LOOKUP_AUTO_DEP'
  | 'GEN_TABLE_SEQ'
  | 'GEN_SEQ_NEXT'
  | 'GEN_SNOWFLAKE'
  | 'GEN_UUID32'
  | 'GEN_UUID'
  | 'GEN_PAD_WIDTH'
  | 'GEN_EXPOSE_CHILD'
  | 'GEN_DOMAIN'
  | 'CONST_VALUE'
  | 'CUSTOM_EXPR';

interface HelpDoc {
  title: string;
  badge?: string;
  tone?: PillTone;
  what: string;
  when: string;
  example?: string;
  tips?: string[];
}

export const PICKER_HELP_DOCS: Record<PickerHelpKey, HelpDoc> = {
  TAB_DIRECT: {
    title: '老表字段（直接映射）',
    badge: '最常用 · 1:1 直取',
    tone: 'neutral',
    what: '直接把老表（或 JOIN / UNION / 自定义 SQL 产出的结果集）中的某一列原样映射到当前新表字段。',
    when: '老库和新库字段含义一致，只需要直接搬运（如需去空格、截断、日期格式转换，选完后在表格「清洗规则」列勾选即可）。',
    example: '老表 OLD_ORDER.AMOUNT → 新表 biz_order.amount',
    tips: [
      '输入框支持同时按「英文列名 / 中文注释 / 字段类型 / PK」模糊搜索。',
      '选中老表字段后，如需进一步做外键转换、查库或字典翻译，可点上方快捷转换按钮一键升级。',
    ],
  },
  TAB_PARENT_PK: {
    title: '关联主表 ID（跨任务主外键还原）',
    badge: '主外键必选 · 极速',
    tone: 'blue',
    what: '主表迁移生成新主键时，平台会自动把「老主键 → 新主键」记入本地高速 MapDB 对照表；子表用本表的老外键列来 O(1) 换取主表新主键。',
    when: '主表（如客户表、合同表、批次表）迁移时重新生成了新 ID，子表（如订单表、明细表）里存的还是老外键，需要把老外键换成主表新 ID 时使用。',
    example: '老订单表 CUST_ID = "C001" → 查客户主表对照 → 自动换成新客户主键 900000001',
    tips: [
      '相比「查新库表」，不需要在迁移期间反复远程查目标库，百万级数据依然极速。',
      '如果主表还没开启主键对照，无需切换页面，直接点「一键帮主表开启」即可。',
      '如果是「同一张老表拆出主子表（1:N）」，请直接点顶部「直接共用主表主键」卡片。',
    ],
  },
  TAB_TARGET_LOOKUP: {
    title: '查新库表（跨库查目标库）',
    badge: '查目标库 · 5万缓存',
    tone: 'green',
    what: '按指定条件实时只读查询「目标新库」里的某张表，取出对应列的值（底层生成 dbLookup / targetSql / targetRow）。',
    when: '所需信息不在当前老表里，而是已经存在于目标新库中（例如新系统预置的机构/码表、或上游已迁移完的新表需要按业务字段反查非主键列）。',
    example: '按老表 DEPT_CODE 去新库 sys_dept 表查出新库部门名称或最新生效评级。',
    tips: [
      '自带 5 万条 LRU 内存缓存；多个目标列查同一张新表时，平台会自动合并成 1 次查整行（targetRow），避免重复查库。',
      '如果只是「按老外键换主表新主键」，请优先选「关联主表 ID」，速度更快且不占目标库连接。',
      '若被查的新表也是本项目的迁移目标表，记得勾选「自动先跑它再跑本表」。',
    ],
  },
  TAB_SOURCE_LOOKUP: {
    title: '查老库表（独立只读反查老库）',
    badge: '查来源库 · 5万缓存',
    tone: 'amber',
    what: '不把老库辅助表硬拼进主表 LEFT JOIN，而是按条件只读反查老库中的独立表（底层生成 sourceSql / sourceRow）。',
    when: '需要查老库参数表、汇率表、低基数配置表，或者查 1:N 历史明细中按日期倒序取最新一条（用 LEFT JOIN 会导致主表行数膨胀翻倍时）。',
    example: '按币种去老库 T_RATE 表按生效日期倒序取最新汇率；或查系统配置表无参单值。',
    tips: [
      '自带 5 万条 LRU 缓存，无参或低基数查询全程几乎只查一次老库，且不会造成主表行数翻倍。',
      '若两张大表是 1:1 强关联且需取出大量字段，建议在左侧源表区配置「多表 JOIN」以获得更高吞吐。',
    ],
  },
  TAB_ID_GEN: {
    title: '自动生成 ID（主键 / 业务单号发号）',
    badge: '5 种发号策略',
    tone: 'violet',
    what: '在迁移过程中为每一行数据自动生成全新的主键 ID 或业务编码，并可选同步记录「老主键 → 新主键」供下游子表关联。',
    when: '新表主键规则发生变化（如老库是手工编码、新库改用雪花 ID / 自增数字 / 业务序列表前缀补零单号 / UUID）时使用。',
    example: '使用业务序列表生成 ORD-000001，或使用雪花 ID / 纯数字自增生成新主键。',
    tips: [
      '主表生成新主键时，如果下游还有子表需要关联它，务必勾选下方「让其他子表能关联这个新主键」。',
      '同一任务拆出多张子表时，主表勾选或生成后，子表切到「关联主表 ID」即可一键共用同一个新主键。',
    ],
  },
  TAB_CONST_EXPR: {
    title: '固定值 / 手写公式',
    badge: '常量与高级脚本',
    tone: 'neutral',
    what: '「固定值」让每行写入相同常量；「手写公式」支持完整 Aviator 表达式做复杂拼接、条件分支、日期运算与多函数组合。',
    when: '新表新增必填字段（如租户号、渠道标识、删除标志 = 0）用「固定值」；需要多字段拼接、IF 三元判断、金额换算、正则截取时用「手写公式」。',
    example: "固定值：0；手写公式：STATUS == '1' ? 'ACTIVE' : 'INACTIVE' 或 concat(FIRST_NAME, '-', LAST_NAME)",
    tips: [
      '手写公式支持输入列名、$ctx. 或函数名自动弹出补全，并带实时语法校验。',
      '固定值模式不会叠加上表格的「清洗规则」，确保原样落库。',
    ],
  },
  DIRECT_UPGRADE: {
    title: '基于当前老表字段一键转换',
    badge: '快捷升级',
    tone: 'blue',
    what: '自动把当前选中的老表列作为输入参数，直接带入对应高级模式，省去重复找列的步骤。',
    when: '已经选好老表字段，但发现不能直接落库（例如要把老客户号换成新客户 ID、把状态码翻译成新字典、或拿它去查新/老库）时使用。',
    tips: [
      '转成主表新 ID：适合外键列。',
      '去新库 / 老库查值：适合用该列作为 WHERE 查询条件。',
      '字典翻译：适合枚举码值映射（如 0/1 → ACTIVE/DISABLED）。',
    ],
  },
  SPLIT_SHARED_PK: {
    title: '1:N 拆表共用主表新主键',
    badge: '同源拆分专用',
    tone: 'blue',
    what: '让当前拆分出来的子表，直接复用同一任务里第一张主表为该行生成的新主键（通过 $ctx 公共变量共享）。',
    when: '1 张老表拆成 2 张及以上新表（例如老客户表拆成账号表 + 资料表 + 标签表），子表主键或外键必须和主表刚生成的 ID 完全一致时使用。',
    example: '主表 sys_user_account 用 seqNext 生成 900000001 → 子表 sys_user_profile.user_id 直接共用 900000001。',
    tips: ['千万不要在子表里再调一次 seqNext/snowflake，否则主子表 ID 会完全错位！'],
  },
  PARENT_SELECT_JOB: {
    title: '1. 关联哪张主表',
    what: '选择负责迁移主表数据的上游任务（本项目的其他映射任务）。',
    when: '当你需要把本表外键换成某张主表的新主键时，在这里选中那张主表任务。',
    tips: [
      '支持按「任务名 / 任务编码 / 目标表名」模糊搜索。',
      '若主表显示「尚未开启」，点下方「一键帮主表开启」会自动补齐主表对照配置，无需离开当前页面。',
    ],
  },
  PARENT_LOCAL_COL: {
    title: '2. 本表对应的老外键列',
    what: '指定当前老表中存放「主表老主键」的那一列。',
    when: '平台会拿这一列每行的老值，去主表对照表里查找对应的新主键。',
    example: '订单表的 CUST_ID 对应客户主表的老主键 CUST_ID。',
  },
  PARENT_DEFAULT_VAL: {
    title: '3. 找不到时的默认值（选填）',
    what: '当老外键为空，或在主表对照表中查不到对应记录（孤儿外键）时，写入的兜底值。',
    when: '目标外键列不允许 NULL、或业务允许未匹配时落入指定默认账号/固定值时填写；留空则返回 NULL。',
    example: '填 0 或 UNKNOWN，底层自动生成 coalesce(idLookup(...), ...)。',
  },
  PARENT_TRIM: {
    title: '匹配前去首尾空格',
    what: '在拿老外键值查对照表之前，先执行 trim(...) 去除首尾空格。',
    when: '老库（尤其是 Oracle / DB2 / 达梦）使用了 CHAR 定长字符类型，字段末尾可能带隐藏空格导致匹配不上时，强烈建议勾选。',
  },
  PARENT_AUTO_DEP: {
    title: '自动先跑主表，再跑本表',
    what: '保存时自动把所选主表加入本任务的 DAG 前置依赖（dependsOn）。',
    when: '几乎所有跨任务主外键场景都应保持勾选，确保整批执行时主表先落库并写入 ID 对照表，随后再跑本子表。',
  },
  LOOKUP_REUSE: {
    title: '复用已有同表查询（共享一次查库）',
    badge: '性能优化',
    tone: 'green',
    what: '检测到当前任务里已有其他字段按相同条件在查同一张表；勾选/复用后，多个字段共用同一次数据库查询结果（$ctx 行缓存）。',
    when: '同一张目标表有 3~5 个字段都要从同一张新/老表查出来时，复用查询可以把查库次数直接降为 1 次，大幅提速。',
  },
  LOOKUP_MODE_SWITCH: {
    title: '表单选表 vs 手写 SQL',
    badge: '选型说明',
    tone: 'blue',
    what: '「表单选表」零代码点选表、列与等值条件；「手写 SQL」支持自由编写复杂只读 SELECT 查询。',
    when: '单表等值匹配（=）+ 可选排序优先用「表单选表」，直观且不易写错；需要多表 JOIN、LIKE、IN、范围比较（> / <）、CASE WHEN 或 WITH CTE 时切「手写 SQL」。',
    tips: ['两种方式底层都享有 5 万条 LRU 缓存与只读防注入保护。'],
  },
  LOOKUP_TABLE_AND_COL: {
    title: '查哪张表 & 取哪一列的值',
    what: '先选定要查询的表，再选定要把查出来的哪一列填入当前目标字段。',
    when: '支持按英文表名/列名、中文表注释/列注释、字段类型与 PK 标记模糊搜索。',
  },
  LOOKUP_CONDITIONS: {
    title: '匹配条件（WHERE 等值过滤）',
    what: '定义按什么条件定位记录，多条条件之间为 AND（同时满足）关系。',
    when: '右侧既可选「老表字段」（每行动态传参），也可选「固定值」（如 STATUS = 1、IS_DELETED = 0 等静态过滤条件）。',
    tips: ['老表字段为空（nil）时，平台会自动保护跳过查库直接返回空或默认值，不浪费数据库连接。'],
  },
  LOOKUP_ORDER: {
    title: '多条时按哪列排序（选填）',
    what: '当匹配条件命中多条记录时，决定取哪一条作为结果。',
    when: '存在历史版本、多条状态记录或生效日期表时，按更新时间/生效日期/主键「倒序（DESC）」可精准取最新一条；留空则默认取数据库返回的第 1 条。',
  },
  LOOKUP_DEFAULT: {
    title: '查不到时的默认值（选填）',
    what: '当查询结果为空（0 行）或返回列为 NULL 时，自动回填此默认值。',
    when: '目标列设为 NOT NULL 或业务有默认兜底值时填写；留空则写入 NULL。',
  },
  LOOKUP_SQL_EDITOR: {
    title: '手写只读查询 SQL',
    badge: '安全护栏',
    tone: 'amber',
    what: '编写单条只读 SELECT 或 WITH CTE 查询，自动取结果集第 1 行；输入表名/列名或 @ 可触发智能补全。',
    when: '表单等值条件无法满足（如需要范围查询、LIKE 模糊匹配、多表关联、COALESCE 运算或子查询）时使用。',
    example: 'SELECT DEPT_NAME, MANAGER FROM MIG_TEST.SYS_DEPT WHERE DEPT_CODE = ? AND STATUS = 1 ORDER BY UPDATED_AT DESC',
    tips: [
      '严禁拼接变量字符串，动态参数请一律写成问号 ?，并在下方按顺序绑定。',
      '末尾不要加分号 ;，引擎强制只读连接并拦截任何写库语句。',
    ],
  },
  LOOKUP_SQL_ARGS: {
    title: '? 绑定参数（按顺序一一对应）',
    what: '为 SQL 中每一个 ? 占位符按从左到右的顺序指定传入值（老表字段名或常量）。',
    when: 'SQL 里写了几个 ?，下面就会自动出现几个有序参数槽，支持把同一个老表字段重复绑定给多个 ?（例如 WHERE A = ? OR B = ?）。',
    tips: ['支持点击 ↑ / ↓ 调整参数顺序；若改短了 SQL 出现多余槽位，点右侧垃圾桶删除即可。'],
  },
  LOOKUP_SQL_RETURN_MODE: {
    title: '查回方式：查整行多列 vs 只查单个值',
    badge: '选型建议',
    tone: 'green',
    what: '「查整行多列」使用 targetRow/sourceRow 把整行缓存在 $ctx，方便同表其他字段复用；「只查单个值」使用 targetSql/sourceSql 只取首行首列。',
    when: '如果还有其他字段也可能从这条 SQL 取别的列，推荐「查整行多列」；如果只查唯一一个标量值（如 COUNT(*) / MAX(...)），选「只查单个值」更简洁。',
  },
  LOOKUP_AUTO_DEP: {
    title: '自动先跑被查新表，再跑本表',
    what: '平台自动识别出你查询的新库表正由本项目的某个上游任务负责迁入，勾选后会自动建立前置依赖。',
    when: '强烈建议保持勾选，避免整批并发执行时「本表先跑、新库表还是空的」导致全部查空。',
  },
  GEN_TABLE_SEQ: {
    title: '业务序列表（tableSeq）',
    badge: '推荐 · 业务单号/带前缀',
    tone: 'violet',
    what: '从目标新库统一的业务序列表读取当前号段，迁移时在内存中无锁高速连续递增，支持自动拼接前缀列与按位数左补零，迁移完成后自动把最新数字序号回写到新库序列表。',
    when: '新系统使用专门的序列表/发号器表管理主键或单号（如 ORD-000001、CUST000012），且迁完后业务系统要接着往后发号不撞号时使用。',
    example: "tableSeq('BIZ_ORDER') → ORD-000011、ORD-000012 ...",
    tips: ['试跑（Dry-Run）只读预览，绝对不会改动新库序列表里的真实序号。'],
  },
  GEN_SEQ_NEXT: {
    title: '纯数字自增（seqNext）',
    badge: '连续整型主键',
    tone: 'blue',
    what: '启动时读取目标表当前最大主键值或数据库序列值，在内存中连续分配 1, 2, 3...（或从最大值+1 起），迁完自动同步目标表自增序列。',
    when: '新表主键是纯数字自增 ID（BIGINT / NUMBER / SERIAL / IDENTITY），需要紧凑连续编号时使用。',
    example: "seqNext('sys_user_account') → 10001, 10002 ...",
  },
  GEN_SNOWFLAKE: {
    title: '雪花 ID（snowflake）',
    badge: '分布式 64 位长整型',
    tone: 'violet',
    what: '本地高速生成全局唯一、趋势递增的 64 位长整数 ID（如 2133216583739363329），零数据库交互。',
    when: '新表采用分布式 BIGINT 主键、不依赖数据库自增序列，或需要最高并发写入吞吐时使用。',
    tips: ['注意目标表主键列需为 BIGINT / NUMBER(19+) 或 VARCHAR(20+)，避免 INT 溢出。'],
  },
  GEN_UUID32: {
    title: '32 位 UUID（uuid32）',
    badge: '紧凑字符主键',
    tone: 'neutral',
    what: '每行生成 32 位不含连字符的随机十六进制字符串（如 9f8c2a1b4e7d40a3b5c6d7e8f9a0b1c2）。',
    when: '新表主键是 VARCHAR(32) 字符型且约定不带短横线「-」时使用。',
  },
  GEN_UUID: {
    title: '36 位标准 UUID（uuid）',
    badge: '标准字符主键',
    tone: 'neutral',
    what: '每行生成标准 RFC 4122 带连字符的 36 位 UUID（如 9f8c2a1b-4e7d-40a3-b5c6-d7e8f9a0b1c2）。',
    when: '新表主键为 VARCHAR(36+) 或 UUID 原生类型且要求标准带横杠格式时使用。',
  },
  GEN_PAD_WIDTH: {
    title: '覆盖补零位数（选填）',
    what: '控制序号数字部分的最小左补零宽度（范围 1 ~ 64，超出宽度时保留完整数字不截断）。',
    when: '留空时自动沿用序列表里配置的「编码位数列」；仅当当前字段需要临时覆盖成特定位数（生成 tableSeq(\'CODE\', N)）时才需填写。',
    example: '前缀 ORD-，当前值 12，位数填 6 → 输出 ORD-000012。',
  },
  GEN_EXPOSE_CHILD: {
    title: '让其他子表能关联这个新主键',
    badge: '跨表关联开关',
    tone: 'blue',
    what: '勾选后，平台会自动把此发号公式提升为 $ctx 公共变量，并在任务里开启「输出新旧主键对照」，确保落库的新主键与写入对照表的新主键 100% 一致。',
    when: '当前表是主表（如客户、合同、项目），后面还有订单、明细、附件等子表需要把老外键换成这里新生成的 ID 时务必勾选。',
  },
  GEN_DOMAIN: {
    title: '关联标识（ID 对照分组名）',
    what: '跨任务主键对照表里的逻辑分组名称，用来区分不同主表的新旧 ID 映射空间（防止两张主表老主键重号串台）。',
    when: '留空时自动按「MAP_目标表名」生成且自动避重；若已有下游子表在使用旧标识，请保留原值勿随意改名。',
  },
  CONST_VALUE: {
    title: '固定值（常量填充）',
    what: '不读取老表字段，每一条迁入的新记录该列都写入同一个固定值。',
    when: '给新表新增的必填字段填默认值（如 DELETE_FLAG = 0、TENANT_ID = 1001、DATA_SOURCE = MIGRATION）。',
    tips: ['纯数字或字符串直接填写即可，无需手动加单引号。'],
  },
  CUSTOM_EXPR: {
    title: '手写公式（Aviator 表达式）',
    badge: '灵活加工',
    tone: 'amber',
    what: '使用轻量级 Aviator 表达式对当前行任意字段、$ctx 公共变量和内置函数进行自由计算。',
    when: '需要多列拼接、条件分支、数值计算、日期转换、正则提取等可视化表单无法覆盖的自定义逻辑时使用。',
    example: "coalesce(trim(MOBILE), PHONE, '未留电话')  或  AMOUNT != nil ? AMOUNT * 100 : 0",
    tips: [
      '空值判断用 == nil / != nil；字符串用单引号或双引号包裹。',
      '输入函数名（如 concat、coalesce、dateFormat、tableSeq、idLookup）或 $ctx. 会自动弹出补全与文档说明。',
    ],
  },
};

const ID_GEN_HELP_MAP: Record<IdGenType, PickerHelpKey> = {
  TABLE_SEQ: 'GEN_TABLE_SEQ',
  SEQ_NEXT: 'GEN_SEQ_NEXT',
  SNOWFLAKE: 'GEN_SNOWFLAKE',
  UUID32: 'GEN_UUID32',
  UUID: 'GEN_UUID',
};

const TAB_HELP_MAP: Record<PickerHelpTab, PickerHelpKey> = {
  DIRECT: 'TAB_DIRECT',
  PARENT_PK: 'TAB_PARENT_PK',
  TARGET_LOOKUP: 'TAB_TARGET_LOOKUP',
  SOURCE_LOOKUP: 'TAB_SOURCE_LOOKUP',
  ID_GEN: 'TAB_ID_GEN',
  CONST_EXPR: 'TAB_CONST_EXPR',
};

interface PickerHelpIconProps {
  helpKey: PickerHelpKey;
  size?: number;
  label?: string;
  placement?: 'top' | 'topLeft' | 'topRight' | 'right' | 'rightTop' | 'bottom' | 'bottomLeft' | 'bottomRight' | 'left';
  stopPropagation?: boolean;
}

export function PickerHelpIcon({
  helpKey,
  size = 13,
  label,
  placement = 'rightTop',
  stopPropagation = true,
}: PickerHelpIconProps) {
  const doc = PICKER_HELP_DOCS[helpKey];
  if (!doc) return null;

  const content = (
    <div className="ssp-help-popover">
      <div className="ssp-help-popover-head">
        <span className="ssp-help-popover-title">{doc.title}</span>
        {doc.badge && <StatusPill tone={doc.tone || 'neutral'}>{doc.badge}</StatusPill>}
      </div>
      <div className="ssp-help-section">
        <span className="ssp-help-tag is-what">是干嘛的</span>
        <span className="ssp-help-text">{doc.what}</span>
      </div>
      <div className="ssp-help-section">
        <span className="ssp-help-tag is-when">什么时候用</span>
        <span className="ssp-help-text">{doc.when}</span>
      </div>
      {doc.example && (
        <div className="ssp-help-example">
          <span className="ssp-help-example-label">示例：</span>
          <span className="mono">{doc.example}</span>
        </div>
      )}
      {doc.tips && doc.tips.length > 0 && (
        <ul className="ssp-help-tips">
          {doc.tips.map((tip, i) => (
            <li key={i}>{tip}</li>
          ))}
        </ul>
      )}
    </div>
  );

  return (
    <Popover
      trigger="click"
      placement={placement}
      content={content}
      zIndex={1160}
      styles={{ root: { maxWidth: 380 } }}
    >
      <button
        type="button"
        className={label ? 'ssp-help-pill-btn' : 'ssp-help-icon-btn'}
        aria-label={`查看「${doc.title}」详细说明`}
        title={`点击查看「${doc.title}」详细说明`}
        onClick={(e) => {
          if (stopPropagation) e.stopPropagation();
        }}
      >
        <HelpCircle size={size} strokeWidth={1.95} />
        {label && <span>{label}</span>}
      </button>
    </Popover>
  );
}

export function getTabHelpKey(tab: PickerHelpTab): PickerHelpKey {
  return TAB_HELP_MAP[tab];
}

export function getGenCardHelpKey(id: IdGenType): PickerHelpKey {
  return ID_GEN_HELP_MAP[id];
}

interface SelectionGuideRow {
  key: string;
  need: string;
  example: string;
  tab: PickerHelpTab;
  tabLabel: string;
  tone: PillTone;
  highlight: string;
}

const SELECTION_GUIDE_ROWS: SelectionGuideRow[] = [
  {
    key: 'direct',
    need: '老表和新表字段含义一致，直接搬运（或只做去空格/截断/格式清洗）',
    example: '如：客户姓名、金额、创建时间、备注等常规字段',
    tab: 'DIRECT',
    tabLabel: '老表字段',
    tone: 'neutral',
    highlight: '最常用 · 选完可配清洗规则',
  },
  {
    key: 'parent_pk',
    need: '主表迁移时换了新主键，子表要把老外键换成主表新 ID（或 1:N 拆表共用新主键）',
    example: '如：老订单表 CUST_ID → 自动换为新客户表主键 ID',
    tab: 'PARENT_PK',
    tabLabel: '关联主表ID',
    tone: 'blue',
    highlight: '本地 O(1) 映射 · 百万级极速',
  },
  {
    key: 'target_lkp',
    need: '要去目标新库里按条件反查已有表/上游刚迁入的新表字段',
    example: '如：按部门编码去新库 sys_dept 查新部门名称/负责人',
    tab: 'TARGET_LOOKUP',
    tabLabel: '查新库表',
    tone: 'green',
    highlight: '5万条缓存 · 同表多列自动合并',
  },
  {
    key: 'source_lkp',
    need: '要查老库独立参数表/汇率表，或 1:N 历史明细里按日期取最新一条',
    example: '如：查老库汇率表最新一条，避免 LEFT JOIN 造成主表行数翻倍',
    tab: 'SOURCE_LOOKUP',
    tabLabel: '查老库表',
    tone: 'amber',
    highlight: '不拼宽表 · 零膨胀 5万缓存',
  },
  {
    key: 'id_gen',
    need: '给新表生成新主键或带前缀补零的业务编码（并可供下游子表关联）',
    example: '如：业务序列表 ORD-000001、自增数字、雪花 ID、32/36 位 UUID',
    tab: 'ID_GEN',
    tabLabel: '自动生成ID',
    tone: 'violet',
    highlight: '5 种策略 · 序列表自动回写',
  },
  {
    key: 'const_expr',
    need: '全表填同一个固定默认值，或做多字段拼接 / 条件判断 / 复杂换算',
    example: "如：租户号填固定值 1001；或写公式 STATUS == '1' ? '正常' : '停用'",
    tab: 'CONST_EXPR',
    tabLabel: '固定值 / 公式',
    tone: 'neutral',
    highlight: '常量零清洗 · 公式全函数补全',
  },
];

interface PickerSelectionGuideTriggerProps {
  activeTab: PickerHelpTab;
  onPickTab: (tab: PickerHelpTab) => void;
}

export function PickerSelectionGuideTrigger({ activeTab, onPickTab }: PickerSelectionGuideTriggerProps) {
  const [open, setOpen] = useState(false);

  return (
    <>
      <button
        type="button"
        className="mode-guide-trigger"
        onClick={(e) => {
          e.stopPropagation();
          setOpen(true);
        }}
        title="点击查看「字段取值来源」完整选型指南与各功能区别"
      >
        <HelpCircle size={13} strokeWidth={1.9} />
        <span>选型指南</span>
      </button>
      <Modal
        title="字段取值来源 · 选型速查指南（不知道选哪个？点场景即可直达）"
        open={open}
        onCancel={() => setOpen(false)}
        footer={null}
        centered
        zIndex={1180}
        width="min(800px, 92vw)"
        styles={{ body: { maxHeight: 'calc(100vh - 180px)', overflowY: 'auto' } }}
      >
        <div className="mode-guide-box">
          <div className="mode-guide-tip">
            <Sparkles size={14} strokeWidth={2} color="var(--brand-primary)" style={{ flexShrink: 0, marginTop: 2 }} />
            <div>
              <b>一句话选型口诀：</b>
              原样搬运用「<b>老表字段</b>」；主外键换新 ID 用「<b>关联主表ID</b>」（最快）；反查新/老库其他表用「<b>查新库/查老库表</b>」；重新发号用「<b>自动生成ID</b>」；常量或复杂脚本用「<b>固定值 / 公式</b>」。
              <span style={{ color: 'var(--brand-text)', marginLeft: 4 }}>
                点击下方任意一行可直接切换到对应模式。
              </span>
            </div>
          </div>

          <div className="mode-guide-table-wrap">
            <table className="mode-guide-table">
              <thead>
                <tr>
                  <th>你的字段需求</th>
                  <th style={{ width: 112 }}>推荐模式</th>
                  <th style={{ width: 175 }}>核心特点</th>
                </tr>
              </thead>
              <tbody>
                {SELECTION_GUIDE_ROWS.map((row) => {
                  const isCurrent = row.tab === activeTab;
                  return (
                    <tr
                      key={row.key}
                      className={`is-clickable${isCurrent ? ' is-current-mode' : ''}`}
                      tabIndex={0}
                      role="button"
                      onClick={() => {
                        onPickTab(row.tab);
                        setOpen(false);
                      }}
                      onKeyDown={(e) => {
                        if (e.key === 'Enter' || e.key === ' ') {
                          e.preventDefault();
                          onPickTab(row.tab);
                          setOpen(false);
                        }
                      }}
                    >
                      <td>
                        <div className="mode-guide-scenario" style={{ display: 'flex', alignItems: 'center', gap: 6, flexWrap: 'wrap' }}>
                          <span>{row.need}</span>
                          {isCurrent && (
                            <StatusPill tone="blue" style={{ fontSize: 'var(--fs-2xs)', padding: '0 6px', lineHeight: 1.5 }}>
                              当前页签
                            </StatusPill>
                          )}
                        </div>
                        <div className="mode-guide-example">{row.example}</div>
                      </td>
                      <td>
                        <StatusPill tone={row.tone}>{row.tabLabel}</StatusPill>
                      </td>
                      <td style={{ fontSize: 'var(--fs-xs)', color: 'var(--text-secondary)' }}>
                        {row.highlight}
                      </td>
                    </tr>
                  );
                })}
              </tbody>
            </table>
          </div>

          <div className="ssp-guide-compare-box">
            <div className="ssp-guide-compare-title">常见易混功能对比</div>
            <ul className="ssp-help-tips" style={{ marginTop: 4 }}>
              <li>
                <b>「关联主表ID」 vs 「查新库表」</b>：换主表新主键优先选「关联主表ID」（走本地 MapDB 零远程查库）；查新表非主键业务字段、多条件过滤或按时间取最新一条选「查新库表」。
              </li>
              <li>
                <b>「业务序列表」 vs 「纯数字自增」 vs 「雪花 ID」</b>：需要带前缀补零且给新系统接着发号选「业务序列表」；连续整型自增选「纯数字自增」；分布式 64 位长整型选「雪花 ID」。
              </li>
              <li>
                <b>「表单选表」 vs 「手写 SQL」</b>：单表等值匹配优先「表单选表」；多表 JOIN / LIKE / 范围过滤 / WITH CTE 用「手写 SQL」并用 <span className="mono">?</span> 绑定参数。
              </li>
              <li>
                <b>「字典翻译」在哪选？</b>：先在「老表字段」里选中源列，点顶部快捷转换栏的「字典翻译」即可一键切换为码表字典映射模式。
              </li>
            </ul>
          </div>
        </div>
      </Modal>
    </>
  );
}
