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
  | 'TARGET_DERIVE'
  | 'ID_GEN'
  | 'CONST_EXPR';

export type PickerHelpKey =
  | 'TAB_DIRECT'
  | 'TAB_PARENT_PK'
  | 'TAB_TARGET_LOOKUP'
  | 'TAB_SOURCE_LOOKUP'
  | 'TAB_TARGET_DERIVE'
  | 'TAB_ID_GEN'
  | 'TAB_CONST_EXPR'
  | 'TARGET_DERIVE_RULES'
  | 'TARGET_DERIVE_PERF'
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
  | 'GEN_UUID7_32'
  | 'GEN_UUID7'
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
    title: '老表字段',
    badge: '最常用',
    tone: 'neutral',
    what: '把老表的某一列直接填到当前新表列。',
    when: '新老字段含义一致、直接照搬时使用（去空格、截断、改日期格式在表格「清洗规则」里勾就行）。',
    example: '老表 AMOUNT → 新表 amount',
    tips: ['支持按列名、中文注释、类型或 PK 模糊搜索。'],
  },
  TAB_PARENT_PK: {
    title: '关联主表 ID',
    badge: '主外键专用',
    tone: 'blue',
    what: '按老表的外键，自动换成主表迁移后的新主键。',
    when: '主表（如客户、合同）迁入新库换了新 ID，子表（如订单、明细）里存的还是老外键时使用。',
    example: '老订单 CUST_ID="C001" → 自动换成客户新主键 900000001',
    tips: [
      '换主表新主键优先用它，比「查新库表」快得多。',
      '主表若没开对照，直接点「一键帮主表开启」，不用切页面。',
    ],
  },
  TAB_TARGET_LOOKUP: {
    title: '查新库表',
    badge: '反查新库',
    tone: 'green',
    what: '按条件去目标新库里查另一张表，把查到的列填进来。',
    when: '需要的值不在当前老表里，而在新库已有表（如机构表、码表，或已迁入的新表非主键字段）时使用。',
    example: '按老表部门编码，去新库部门表查出新部门名称。',
    tips: [
      '只换主表新主键请用「关联主表 ID」，速度更快。',
      '如果被查的新表也是本项目迁入的，记得勾选「自动先跑它再跑当前任务」。',
      '百万行自动加速：静态新库表 ≤5万行 自动内存预热，5万–150万行 自动溢写本地堆外哈希索引，更大表/多列组合自动走元组批量 IN 预取。',
    ],
  },
  TAB_SOURCE_LOOKUP: {
    title: '查老库表',
    badge: '反查老库',
    tone: 'amber',
    what: '按条件单独去老库查另一张表，不用强行拼主表 JOIN。',
    when: '要查老库参数表、汇率表，或从 1:N 历史明细里按时间取最新一条（用 JOIN 会让主表行数翻倍）时使用。',
    example: '按币种去老库汇率表按日期倒序取最新汇率。',
    tips: [
      '按主键等值查老库表在正式批次中会自动下推为原生 LEFT JOIN；非主键 1:1 大表关联建议使用顶部「多表合并 (JOIN)」。',
      '静态维表 ≤5万行 自动内存预热，5万–150万行 自动溢写本地堆外哈希索引，更大表/多列组合自动走元组批量 IN 预取。',
    ],
  },
  TAB_TARGET_DERIVE: {
    title: '联动新表字段',
    badge: '新表联动',
    tone: 'violet',
    what: '读取新表里另一列已转换好的最终值（$tgt.A），通过分支规则、字典翻译、直接复用或公式推导出当前列的值。',
    when: '新表列 A 经过字典翻译、查新库或清洗才得到新值，而列 B 需要按列 A 的不同新值呈现不同结果时使用。',
    example: '先算出新表 CUST_TYPE（01/02）→ 当前列按 CUST_TYPE="01" 输出"个人"、"02" 输出"企业"，其余输出"其他"',
    tips: [
      '引擎自动按字段依赖拓扑排序计算，不受表格上下行顺序影响，支持 A → B → C 链式推导。',
      '分支规则 / 字典翻译 / 直接复用均走编译期零 Aviator 快路径，百万行迁移几乎无额外开销。',
      '禁止循环依赖（如 A 依赖 B 且 B 依赖 A），下拉框会自动置灰会形成闭环的列。',
    ],
  },
  TARGET_DERIVE_RULES: {
    title: '分支规则配置',
    badge: '可视化条件',
    tone: 'violet',
    what: '自上而下依次判断新表列 A 的取值，命中首条规则即输出对应结果，全部未命中则走「其他情况（兜底默认）」。',
    when: '需要按 A 的枚举值、多值命中 (IN)、数值比较 (> / >= / < / <=)、包含/前后缀或判空输出不同结果时使用。',
    example: '全部为单值「等于」时自动编译为高性能 decode($tgt.A, ...)；混合区间/包含/IN 时编译为短路三元链。',
    tips: [
      '已加载抽样数据时，点击「从样本提取取值」可一键把 A 的真实样例值填成分支行。',
      '可上下调整分支优先级，更具体的条件建议放在上方。',
    ],
  },
  TARGET_DERIVE_PERF: {
    title: '同表联动计算与性能说明',
    badge: '百万行快路径',
    tone: 'green',
    what: '同表联动按依赖拓扑顺序逐列求值，读取的始终是上游目标列经过清洗与类型转换后的最终值。',
    when: '在百万级大表场景下做链式推导或反查条件引用新表字段（$tgt.A）时了解性能与限制。',
    tips: [
      '直接复用、字典翻译、decode 及分支规则链均为纯 Java 编译快路径（无 Aviator 反射与 per-row Map 分配）。',
      '「查新库/查老库」条件选用「新表字段」时，不走老库 SQL 下推，但仍自动启用 5 万条 LRU 缓存与维表全量预热。',
      '$tgt. 仅允许用于目标表字段映射公式，禁止在公共临时变量（$ctx）或条件写入（routeCondition）中引用。',
    ],
  },
  TAB_ID_GEN: {
    title: '自动生成 ID',
    badge: '主键 / 单号',
    tone: 'violet',
    what: '每迁移一行，自动生成一个新的主键 ID 或业务编号。',
    when: '新表要重新编主键，或按新规则生成带前缀补零的业务单号时使用。',
    example: '如 ORD-000001、连续自增数字、雪花 ID、有序 UUIDv7 / UUID',
    tips: ['后面还有子表要关联当前新表主键时，务必勾选「让其他子表能关联这个新主键」。'],
  },
  TAB_CONST_EXPR: {
    title: '固定值 / 手写公式',
    badge: '常量与计算',
    tone: 'neutral',
    what: '「固定值」整表填同一个值；「手写公式」可自由做拼接、条件判断、金额换算等自定义计算。',
    when: '新表新增默认字段（如租户号、删除标志 0）选固定值；需要多列拼接或 IF 判断时选手写公式。',
    example: "固定值：0；公式：STATUS == '1' ? '正常' : '停用'",
  },
  DIRECT_UPGRADE: {
    title: '一键转换当前字段',
    badge: '快捷入口',
    tone: 'blue',
    what: '把已选的老表列直接带入下方对应模式，省去重新找列。',
    when: '发现当前老表列不能原样落库，需要换主表新 ID、去查库或做字典翻译时点一下即可。',
  },
  SPLIT_SHARED_PK: {
    title: '复用本任务其他拆表字段',
    badge: '一表拆多表',
    tone: 'blue',
    what: '让当前拆表直接复用同一任务内任意其他拆表（表1、表2、表3…）刚生成的新主键、单号或手写公式结果。',
    when: '1 张老表拆成多张新表（如合同 + 付款计划 + 发票明细，或主表 + 一拆多行子表），多张表需要共用同一个新 ID 或计算值时使用。',
    example: '表1 生成新主键 → 表2 共用表1.ID；表2 生成新主键 → 表3 共用表2.ID',
    tips: [
      '不要在第二张表里再重新选一次「自动生成ID」，否则会重复发号并导致主子表错位。',
      '已开启「一拆多行」的表可以引用主表新主键，但拆行表自身主键不能反向共享给其他表。',
      '若源拆表配置了分流条件且使用序列表/自增，系统会自动加分流守卫防止跳号。',
    ],
  },
  PARENT_SELECT_JOB: {
    title: '1. 关联哪张主表',
    what: '选择主表对应的迁移任务。',
    when: '要把老表外键换成哪张主表的新主键，就选哪张主表（支持搜任务名、编码或表名）。',
  },
  PARENT_LOCAL_COL: {
    title: '2. 老表对应的外键列',
    what: '选老表中存放「主表老主键」的那一列。',
    when: '系统会拿这一列的老值，去换取主表的新主键。',
    example: '订单表选 CUST_ID，去换客户主表的新主键。',
  },
  PARENT_DEFAULT_VAL: {
    title: '3. 找不到时的默认值',
    what: '老外键为空，或主表里查不到对应记录时填的兜底值。',
    when: '目标列必填不允许为空时填写；留空则写 NULL。',
  },
  PARENT_TRIM: {
    title: '匹配前去首尾空格',
    what: '拿老值去匹配之前，先去掉前后多余空格。',
    when: '老库字段末尾可能带空格导致匹配不上时勾选。',
  },
  PARENT_AUTO_DEP: {
    title: '自动先跑主表，再跑当前任务',
    what: '自动把主表设为当前任务的前置步骤。',
    when: '建议保持勾选，确保先迁完主表、再迁当前任务，避免查不到新主键。',
  },
  LOOKUP_REUSE: {
    title: '复用已有同表查询',
    badge: '更快',
    tone: 'green',
    what: '当前新表已有其他列在按相同条件查这张表，点一下即可共享那次查询结果，不重复查库。',
    when: '多个目标字段都要从同一张表取值时使用。',
  },
  LOOKUP_MODE_SWITCH: {
    title: '表单选表 vs 手写 SQL',
    badge: '选型',
    tone: 'blue',
    what: '表单选表直接点选即可；手写 SQL 用来处理复杂查询。',
    when: '单表等值（=）查询优先用「表单选表」；需要多表关联、LIKE、范围比较（>/<）或复杂条件时切「手写 SQL」。',
  },
  LOOKUP_TABLE_AND_COL: {
    title: '查哪张表 & 取哪一列',
    what: '先选要查的表，再选要把哪一列的值填到当前字段。',
    when: '支持按英文表名/列名、中文注释、类型和 PK 搜索。',
  },
  LOOKUP_CONDITIONS: {
    title: '匹配条件',
    what: '按什么条件去查记录，多条条件需要同时满足（AND）。',
    when: '右侧选「老表字段」按每行老表数据动态查；选「新表字段」按新表已算出的字段（$tgt.A）动态查；选「固定值」表示固定过滤条件（如状态 = 1）。',
  },
  LOOKUP_ORDER: {
    title: '多条时按哪列排序',
    what: '查出多条记录时，决定取哪一条。',
    when: '有历史多条记录时，按时间/ID 倒序可精准取最新一条；留空默认取第 1 条。',
  },
  LOOKUP_DEFAULT: {
    title: '查不到默认值',
    what: '查不到记录或结果为 NULL 时的兜底值。',
    when: '目标列不允许为空时填写；留空则写 NULL。',
  },
  LOOKUP_SQL_EDITOR: {
    title: '查询 SQL',
    badge: '只读',
    tone: 'amber',
    what: '写一条查询语句（只取第 1 行结果），输入表名/字段名可自动补全。',
    when: '表单选表不够用（如需要范围查询、LIKE、多表关联）时使用。',
    example: 'SELECT DEPT_NAME FROM SYS_DEPT WHERE DEPT_CODE = ? AND STATUS = 1',
    tips: ['动态参数请写成 ? 并在下方按顺序绑定；末尾不要加分号 ;。'],
  },
  LOOKUP_SQL_ARGS: {
    title: '? 绑定参数',
    what: '按从左到右的顺序，给 SQL 里的每个 ? 指定传入的老表字段或固定值。',
    when: 'SQL 里有几个 ? 就填几个，同一个老表字段可以重复绑定多个 ?。',
  },
  LOOKUP_SQL_RETURN_MODE: {
    title: '查整行多列 vs 只查单个值',
    badge: '选型',
    tone: 'green',
    what: '「查整行多列」一次查回多个列，方便新表其他字段复用；「只查单个值」只取查出的唯一结果。',
    when: '其他字段也要用这条 SQL 的其他列选「查整行多列」；只查单个统计值（如 MAX/COUNT）选「只查单个值」。',
  },
  LOOKUP_AUTO_DEP: {
    title: '自动先跑被查表，再跑当前任务',
    what: '自动安排先迁入被查的那张新表，再跑当前任务。',
    when: '建议保持勾选，避免当前任务先跑时被查新表还没数据导致查空。',
  },
  GEN_TABLE_SEQ: {
    title: '业务序列表',
    badge: '带前缀补零',
    tone: 'violet',
    what: '从新库公共序列表按规则连续取号（支持前缀与补零），迁完自动把最新序号更新回序列表。',
    when: '新系统用专门的序列表发单号/主键（如 ORD-000001），迁完后业务系统要接着往下发号时使用。',
    tips: ['试跑仅预览，不会改动真实序列表。'],
  },
  GEN_SEQ_NEXT: {
    title: '纯数字自增',
    badge: '连续数字',
    tone: 'blue',
    what: '从目标表当前最大主键起连续递增生成 1、2、3…，迁完自动同步数据库自增序列。',
    when: '新表主键是普通连续数字 ID 时使用。',
  },
  GEN_SNOWFLAKE: {
    title: '雪花 ID',
    badge: '长数字唯一ID',
    tone: 'violet',
    what: '自动生成全局唯一的 19 位长数字 ID（如 2133216583739363329）。',
    when: '新表采用分布式长整型主键、不依赖数据库自增时使用。',
  },
  GEN_UUID7_32: {
    title: '32 位有序 UUIDv7',
    badge: '时间递增 · 防裂页',
    tone: 'violet',
    what: '按 RFC-9562 标准生成毫秒级时间递增的 32 位无连字符有序 UUID（uuid7_32()）。',
    when: '百万级大表采用字符型主键、希望顺序写入避免数据库 B-Tree 索引页分裂与写放大时优先选用。',
    example: '0195a3f28c107a4b9e12f08c4d3e2a1b',
    tips: [
      '相比随机 UUIDv4（uuid32），按时间单调递增，批量落盘吞吐更稳定、索引碎片更少。',
      '如需带连字符格式，可在下方切换为 36 位标准有序 UUIDv7（uuid7()）。',
    ],
  },
  GEN_UUID7: {
    title: '36 位有序 UUIDv7',
    badge: 'RFC-9562 标准',
    tone: 'violet',
    what: '按 RFC-9562 标准生成毫秒级时间递增的 36 位带连字符有序 UUID（uuid7()）。',
    when: '新表主键要求标准 36 位 UUID 格式，同时希望百万行写入保持顺序插入、避免 B-Tree 页分裂时使用。',
    example: '0195a3f2-8c10-7a4b-9e12-f08c4d3e2a1b',
  },
  GEN_UUID32: {
    title: '32 位 UUID',
    badge: '无横杠字符ID',
    tone: 'neutral',
    what: '每行生成 32 位不带「-」的随机字符 ID。',
    when: '新表主键为 32 位字符型且不带连字符时使用。',
  },
  GEN_UUID: {
    title: '36 位 UUID',
    badge: '标准字符ID',
    tone: 'neutral',
    what: '每行生成 36 位带「-」的标准随机字符 ID。',
    when: '新表主键要求标准 36 位 UUID 格式时使用。',
  },
  GEN_PAD_WIDTH: {
    title: '覆盖补零位数',
    what: '临时指定数字部分的最小补零位数（1~64 位，超出不截断）。',
    when: '留空默认按序列表里的位数配置；仅需对当前字段单独改位数时才填。',
    example: '前缀 ORD-，当前值 12，填 6 → ORD-000012',
  },
  GEN_EXPOSE_CHILD: {
    title: '让其他子表能关联这个新主键',
    badge: '主表必勾',
    tone: 'blue',
    what: '自动记录「老主键 → 新主键」的对应关系。',
    when: '当前是主表，且后面还有子表需要把老外键换成这里的新主键时勾选。',
  },
  GEN_DOMAIN: {
    title: '关联标识',
    what: '用来区分不同主表对照关系的名称，防止多张主表老主键重号串台。',
    when: '留空会自动生成；若已有子表在用旧标识，请保持不变。',
  },
  CONST_VALUE: {
    title: '固定值',
    what: '整张表每一行都写入同一个固定内容。',
    when: '给新表新增字段填默认值（如删除标志 0、租户号、来源标识）时使用。',
    tips: ['直接填内容即可，不用自己加引号。'],
  },
  CUSTOM_EXPR: {
    title: '手写公式',
    badge: '自定义计算',
    tone: 'amber',
    what: '用公式对当前行字段做自由拼接、条件判断或换算。',
    when: '需要多列拼接、IF 条件分支、日期/数值计算等常规选项满足不了时使用。',
    example: "coalesce(trim(MOBILE), PHONE, '无')  或  AMOUNT != nil ? AMOUNT * 100 : 0",
    tips: ['输入列名或函数名会自动提示补全，右侧可实时看样例结果。'],
  },
};

const ID_GEN_HELP_MAP: Record<IdGenType, PickerHelpKey> = {
  TABLE_SEQ: 'GEN_TABLE_SEQ',
  SEQ_NEXT: 'GEN_SEQ_NEXT',
  SNOWFLAKE: 'GEN_SNOWFLAKE',
  UUID7_32: 'GEN_UUID7_32',
  UUID7: 'GEN_UUID7',
  UUID32: 'GEN_UUID32',
  UUID: 'GEN_UUID',
};

const TAB_HELP_MAP: Record<PickerHelpTab, PickerHelpKey> = {
  DIRECT: 'TAB_DIRECT',
  PARENT_PK: 'TAB_PARENT_PK',
  TARGET_LOOKUP: 'TAB_TARGET_LOOKUP',
  SOURCE_LOOKUP: 'TAB_SOURCE_LOOKUP',
  TARGET_DERIVE: 'TAB_TARGET_DERIVE',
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
      styles={{ root: { maxWidth: 360 } }}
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
    need: '新老字段含义一致，直接照搬（或只做去空格/截断/改格式）',
    example: '如：客户姓名、金额、创建时间、备注',
    tab: 'DIRECT',
    tabLabel: '老表字段',
    tone: 'neutral',
    highlight: '最常用 · 选完可配清洗规则',
  },
  {
    key: 'parent_pk',
    need: '跨任务把老外键换成主表新 ID，或本任务 1 拆多表共用其他拆表的新主键 / 公式',
    example: '如：订单换客户新 ID；或 1 拆多表时表 2/表 3 共用表 1/表 2 新主键',
    tab: 'PARENT_PK',
    tabLabel: '关联主表ID',
    tone: 'blue',
    highlight: '换主表 ID & 拆表共用一步到位',
  },
  {
    key: 'target_lkp',
    need: '要去目标新库里按条件反查已有表或上游已迁入新表的字段',
    example: '如：按部门编码去新库查部门名称/负责人',
    tab: 'TARGET_LOOKUP',
    tabLabel: '查新库表',
    tone: 'green',
    highlight: '支持表单选表或手写 SQL',
  },
  {
    key: 'source_lkp',
    need: '要查老库参数表/汇率表，或从历史明细里按日期取最新一条',
    example: '如：查老库汇率表最新一条，不让主表行数翻倍',
    tab: 'SOURCE_LOOKUP',
    tabLabel: '查老库表',
    tone: 'amber',
    highlight: '无需强拼主表 JOIN',
  },
  {
    key: 'target_derive',
    need: '按新表里另一列已算出的值（$tgt.A）做分支规则、二次字典或联动推导',
    example: '如：新表 CUST_TYPE 算出 01/02 后，当前列按 01→个人、02→企业 自动推导',
    tab: 'TARGET_DERIVE',
    tabLabel: '联动新表字段',
    tone: 'violet',
    highlight: '拓扑排序 · 百万行零开销快路径',
  },
  {
    key: 'id_gen',
    need: '给新表生成新主键或带前缀补零的业务单号',
    example: '如：ORD-000001、自增数字、雪花 ID、有序 UUIDv7',
    tab: 'ID_GEN',
    tabLabel: '自动生成ID',
    tone: 'violet',
    highlight: '6 种方式 · 含时间有序 UUIDv7',
  },
  {
    key: 'const_expr',
    need: '整表填同一个默认值，或做多列拼接 / 条件判断 / 数值换算',
    example: "如：租户号填 1001；或写公式 STATUS == '1' ? '正常' : '停用'",
    tab: 'CONST_EXPR',
    tabLabel: '固定值 / 公式',
    tone: 'neutral',
    highlight: '常量直接填 · 复杂逻辑写公式',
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
        title="点击查看「字段取值来源」选型指南"
      >
        <HelpCircle size={13} strokeWidth={1.9} />
        <span>选型指南</span>
      </button>
      <Modal
        title="字段取值来源 · 选型速查（点击场景可直接切换）"
        open={open}
        onCancel={() => setOpen(false)}
        footer={null}
        centered
        zIndex={1180}
        width="min(780px, 92vw)"
        styles={{ body: { maxHeight: 'calc(100vh - 180px)', overflowY: 'auto' } }}
      >
        <div className="mode-guide-box">
          <div className="mode-guide-tip">
            <Sparkles size={14} strokeWidth={2} color="var(--brand-primary)" style={{ flexShrink: 0, marginTop: 2 }} />
            <div>
              <b>快速选型：</b>
              照搬选「<b>老表字段</b>」；外键换主表新 ID 选「<b>关联主表ID</b>」；查新/老库其他表选「<b>查新库/查老库表</b>」；按新表已算列推导选「<b>联动新表字段</b>」；重新发号选「<b>自动生成ID</b>」；固定默认值或复杂计算选「<b>固定值 / 公式</b>」。
            </div>
          </div>

          <div className="mode-guide-table-wrap">
            <table className="mode-guide-table">
              <thead>
                <tr>
                  <th>你的需求</th>
                  <th style={{ width: 112 }}>推荐模式</th>
                  <th style={{ width: 175 }}>一句话特点</th>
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
            <div className="ssp-guide-compare-title">常见对比</div>
            <ul className="ssp-help-tips" style={{ marginTop: 4 }}>
              <li>
                <b>「关联主表ID」 vs 「查新库表」</b>：换主表新主键选「关联主表ID」（最快）；查新表其他业务字段、多条件或按时间取最新一条选「查新库表」。
              </li>
              <li>
                <b>「业务序列表」 vs 「纯数字自增」 vs 「雪花 ID / 有序 UUIDv7」</b>：带前缀补零且新系统继续发号选「业务序列表」；连续数字自增选「纯数字自增」；长数字唯一 ID 选「雪花 ID」；百万行字符主键优先选「32位有序 UUIDv7」（避免 B-Tree 裂页）。
              </li>
              <li>
                <b>「字典翻译」怎么选？</b>：先在「老表字段」里选中源列，点上方「字典翻译」即可切换。
              </li>
            </ul>
          </div>
        </div>
      </Modal>
    </>
  );
}
