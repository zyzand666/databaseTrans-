import {
  pickedCompletion,
  startCompletion,
  type Completion,
  type CompletionContext,
  type CompletionResult,
  type CompletionSection,
  type CompletionSource,
} from '@codemirror/autocomplete';
import type { EditorView } from '@codemirror/view';
import { formatColumnType } from '../ui/MetaSelectOptions';

export interface ExprSourceColumn {
  name: string;
  comment?: string;
  nativeType?: string;
  canonicalType?: string;
  length?: number;
  charLength?: number;
  charUsed?: string;
  precision?: number;
  scale?: number;
  nullable?: boolean;
  primaryKey?: boolean;
}

export interface ExprContextVar {
  name: string;
  expr: string;
}

export interface ExprDictOption {
  dictCode: string;
  dictName: string;
}

export interface ExprTableOption {
  tableName: string;
  comment?: string;
}

export interface ExprTableSequenceOption {
  code: string;
  currentValue?: number;
  nextPreview?: number;
  prefix?: string;
  codeLength?: number | null;
  formattedNextPreview?: string;
}

export interface ExpressionCompletionContextData {
  mode: 'condition' | 'expr';
  sourceMode: string;
  sourceColumns: ExprSourceColumn[];
  targetColumns?: ExprSourceColumn[];
  contextVars?: ExprContextVar[];
  explodeItemAlias?: string;
  dicts?: ExprDictOption[];
  targetTables?: ExprTableOption[];
  sourceTables?: ExprTableOption[];
  idDomains?: string[];
  tableSequenceCodes?: ExprTableSequenceOption[];
  targetSchema?: string;
  sourceSchema?: string;
  loadTargetTableColumns?: (tableName: string, schema?: string) => Promise<ExprSourceColumn[]>;
  loadSourceTableColumns?: (tableName: string, schema?: string) => Promise<ExprSourceColumn[]>;
}

type FunctionGroup = 'platform' | 'branch' | 'string' | 'number' | 'date' | 'json' | 'collection';

interface FunctionDoc {
  name: string;
  namespace?: 'string' | 'math' | 'seq';
  shortName: string;
  signature: string;
  /** Use '|' for cursor position, or '[[placeholder]]' to pre-select a Chinese placeholder for quick overwrite */
  template: string;
  /** Auto trigger completion again after applying (e.g. inside dict('')) */
  retrigger?: boolean;
  detail: string;
  desc: string;
  example: string;
  group: FunctionGroup;
  /** Show in default empty-query popup; secondary functions are always searchable by typing */
  featured?: boolean;
  conditionFriendly?: boolean;
}

// Shared immutable CompletionSection objects (CodeMirror groups by reference/name and sorts by rank ascending)
const EXPR_SECTIONS: Record<FunctionGroup | 'ctx' | 'tgt' | 'column' | 'keyword', CompletionSection> = {
  ctx: { name: '公共临时变量 ($ctx)', rank: 1 },
  tgt: { name: '本表目标字段 ($tgt)', rank: 1.5 },
  platform: { name: '平台核心函数', rank: 2 },
  branch: { name: '分支与判空', rank: 3 },
  string: { name: '字符串处理', rank: 4 },
  number: { name: '数值与金额', rank: 5 },
  date: { name: '日期与时间', rank: 6 },
  json: { name: 'JSON 与编码', rank: 7 },
  collection: { name: '集合与运算 (Aviator)', rank: 8 },
  column: { name: '源表字段', rank: 9 },
  keyword: { name: '关键字', rank: 10 },
};

const COND_SECTIONS: Record<FunctionGroup | 'ctx' | 'tgt' | 'column' | 'keyword', CompletionSection> = {
  column: { name: '源表字段', rank: 1 },
  ctx: { name: '公共临时变量 ($ctx)', rank: 2 },
  tgt: { name: '本表目标字段 ($tgt)', rank: 2.5 },
  branch: { name: '分支与判空', rank: 3 },
  platform: { name: '平台核心函数', rank: 4 },
  string: { name: '字符串处理', rank: 5 },
  number: { name: '数值与金额', rank: 6 },
  date: { name: '日期与时间', rank: 7 },
  json: { name: 'JSON 与编码', rank: 8 },
  collection: { name: '集合与运算 (Aviator)', rank: 9 },
  keyword: { name: '关键字', rank: 10 },
};

const GROUP_BADGE: Record<FunctionGroup, string> = {
  platform: '平台核心',
  branch: '分支判空',
  string: '字符串',
  number: '数值金额',
  date: '日期时间',
  json: 'JSON/编码',
  collection: 'Aviator',
};

export const AVIATOR_FUNCTIONS: FunctionDoc[] = [
  // ==================== 1. 平台核心函数 ====================
  {
    name: 'seqNext',
    shortName: 'seqNext',
    signature: "seqNext('目标表名')",
    template: "seqNext('|')",
    retrigger: true,
    detail: '表自增序列 ID',
    desc: '按目标表名分配全局递增主键 ID（线程安全分段预取），常用于重新生成自增主键或写入 $ctx 共享主键。',
    example: "seqNext('sys_user_account')",
    group: 'platform',
    featured: true,
  },
  {
    name: 'tableSeq',
    shortName: 'tableSeq',
    signature: "tableSeq('序列编码'[, 补零位数])",
    template: "tableSeq('|')",
    retrigger: true,
    detail: '新库业务序列表发号（自动前缀+补零+回写）',
    desc: '从项目配置的「业务序列表」按编码读取基准值并无锁连续递增：若序列表已配置前缀列与编码位数列，单参 tableSeq(\'CODE\') 自动拼接前缀并按位数左补零；可选第 2 参数可覆盖补零位数。迁完自动回写最新数字序号。',
    example: "tableSeq('BIZ_ORDER')",
    group: 'platform',
    featured: true,
  },
  {
    name: 'idLookup',
    shortName: 'idLookup',
    signature: "idLookup('对照分组名', 关联键值)",
    template: "idLookup('|', 关联键值)",
    retrigger: true,
    detail: '跨任务反查主表值',
    desc: '根据前置任务通过「跨任务键值对照」沉淀的分组名和一对一关联键（老主键/业务唯一编码/组合键），毫秒级反查主表对应的新 ID 或目标值。',
    example: "idLookup('CUST_ID_MAP', CUST_NO)",
    group: 'platform',
    featured: true,
  },
  {
    name: 'dbLookup',
    shortName: 'dbLookup',
    signature: "dbLookup('目标库表名', '匹配列名', 老表字段, '返回列名'[, '默认值'])",
    template: "dbLookup('|', '匹配列名', 老表字段, '返回列名', '默认值')",
    retrigger: true,
    detail: '目标维表实时反查',
    desc: '带 5 万条内存缓存实时查询目标库已有维表（如机构表、产品表、字典表），按 匹配列名 = 老表字段 反查 返回列名 的值；第 5 参数默认值可选。',
    example: "dbLookup('NEW_SYS_DICT', 'DICT_CODE', STATUS, 'DICT_NAME', '未知')",
    group: 'platform',
    featured: true,
    conditionFriendly: true,
  },
  {
    name: 'targetRow',
    shortName: 'targetRow',
    signature: "targetRow('SELECT 列1, 列2 FROM 新库表 WHERE ...', 参数...)",
    template: 'targetRow("SELECT * FROM | WHERE 条件列 = ?", 参数)',
    retrigger: true,
    detail: '新库 SQL 查单行',
    desc: '在目标库执行只读参数化 SELECT（自动取首行、带 5 万条 LRU 缓存），返回整行 Map（列名大小写均可用）。推荐写入 $ctx 变量后多个字段同时引用，如 $ctx.rating.RATING_NBR。',
    example: "targetRow(\"SELECT RATING_NBR, CREDIT_LEVEL FROM LON_RATING_INFO WHERE CLTNO = ? ORDER BY ENDDATE DESC\", t0.CLTNO)",
    group: 'platform',
    featured: true,
    conditionFriendly: true,
  },
  {
    name: 'targetSql',
    shortName: 'targetSql',
    signature: "targetSql('SELECT 列 FROM 新库表 WHERE ...', 参数...)",
    template: 'targetSql("SELECT 字段 FROM | WHERE 条件列 = ?", 参数)',
    retrigger: true,
    detail: '新库 SQL 查单值',
    desc: '在目标库执行只读参数化 SELECT（支持多条件、JOIN、排序、聚合，自动取第 1 行第 1 列并带 5 万条 LRU 缓存），适合同时关联老库与新库计算单个字段。',
    example: "targetSql(\"SELECT RATING_NBR FROM LON_RATING_INFO WHERE CLTNO = ? ORDER BY ENDDATE DESC\", t0.CLTNO)",
    group: 'platform',
    featured: true,
    conditionFriendly: true,
  },
  {
    name: 'sourceRow',
    shortName: 'sourceRow',
    signature: "sourceRow('SELECT 列1, 列2 FROM 老库表 WHERE ...', 参数...)",
    template: 'sourceRow("SELECT * FROM | WHERE 条件列 = ?", 参数)',
    retrigger: true,
    detail: '老库 SQL 查单行',
    desc: '在源库（老库）执行只读参数化 SELECT（自动取首行、带 5 万条 LRU 缓存），返回整行 Map（列名大小写均可用）。适合查询与主宽表无直接关联的老库独立表/配置表，推荐写入 $ctx 变量后多列复用，如 $ctx.cfg.PARAM_VAL。',
    example: "sourceRow(\"SELECT PARAM_VAL, UNIT FROM OLD_SYS_PARAM WHERE CODE = ?\", 'DEFAULT_RATE')",
    group: 'platform',
    featured: true,
    conditionFriendly: true,
  },
  {
    name: 'sourceSql',
    shortName: 'sourceSql',
    signature: "sourceSql('SELECT 列 FROM 老库表 WHERE ...', 参数...)",
    template: 'sourceSql("SELECT 字段 FROM | WHERE 条件列 = ?", 参数)',
    retrigger: true,
    detail: '老库 SQL 查单值',
    desc: '在源库（老库）执行只读参数化 SELECT（支持无参或带 ? 绑定参数，自动取第 1 行第 1 列并带 5 万条 LRU 缓存）。适合单个字段独立查无关联老库表/字典/参数值，相同查询自动命中内存缓存。',
    example: "sourceSql(\"SELECT PARAM_VAL FROM OLD_SYS_PARAM WHERE CODE = ?\", 'DEFAULT_RATE')",
    group: 'platform',
    featured: true,
    conditionFriendly: true,
  },
  {
    name: 'dict',
    shortName: 'dict',
    signature: "dict('字典名称', 源字段[, '默认值'])",
    template: "dict('|', 源字段, '默认值')",
    retrigger: true,
    detail: '字典码表翻译',
    desc: '根据项目字典码表将源字段值翻译为目标编码；第 3 个参数为未命中时的默认值（可选）。',
    example: "dict('CUST_STATUS', STATUS_FLAG, 'ACTIVE')",
    group: 'platform',
    featured: true,
    conditionFriendly: true,
  },
  {
    name: 'concat',
    shortName: 'concat',
    signature: 'concat(值1, 值2, ...)',
    template: 'concat([[字段1]], 字段2)',
    detail: '拼接字符串',
    desc: '将任意多个参数依次拼接为字符串，自动忽略 nil 空值。',
    example: "concat(FIRST_NAME, '-', LAST_NAME)",
    group: 'platform',
    featured: true,
  },
  {
    name: 'coalesce',
    shortName: 'coalesce',
    signature: 'coalesce(优先值, 备选值, ...)',
    template: "coalesce([[源字段]], '兜底默认值')",
    detail: '取首个非空值',
    desc: '依次检查参数，返回第一个非 nil 且非空字符串的值，常用于字段兜底默认值。',
    example: "coalesce(NICK_NAME, LOGIN_NAME, '匿名')",
    group: 'platform',
    featured: true,
    conditionFriendly: true,
  },
  {
    name: 'snowflake',
    shortName: 'snowflake',
    signature: 'snowflake()',
    template: 'snowflake()|',
    detail: '生成雪花 ID',
    desc: '生成全局唯一的 64 位长整型雪花分布式主键 ID。',
    example: 'snowflake()',
    group: 'platform',
    featured: true,
  },
  {
    name: 'uuid7_32',
    shortName: 'uuid7_32',
    signature: 'uuid7_32()',
    template: 'uuid7_32()|',
    detail: '生成 32 位有序 UUIDv7',
    desc: '按 RFC-9562 生成毫秒级时间递增的 32 位无连字符有序 UUIDv7，百万行写入字符主键保持顺序插入，消除 B-Tree 索引页分裂。',
    example: 'uuid7_32()',
    group: 'platform',
    featured: true,
  },
  {
    name: 'uuid7',
    shortName: 'uuid7',
    signature: 'uuid7()',
    template: 'uuid7()|',
    detail: '生成 36 位有序 UUIDv7',
    desc: '按 RFC-9562 生成毫秒级时间递增的 36 位带连字符标准有序 UUIDv7，按时间单调递增，避免百万行写主键时 B-Tree 索引页分裂。',
    example: 'uuid7()',
    group: 'platform',
    featured: true,
  },
  {
    name: 'uuid',
    shortName: 'uuid',
    signature: 'uuid()',
    template: 'uuid()|',
    detail: '生成 36 位 UUID',
    desc: '生成标准带连字符的 36 位 UUID 字符串。',
    example: 'uuid()',
    group: 'platform',
    featured: true,
  },
  {
    name: 'uuid32',
    shortName: 'uuid32',
    signature: 'uuid32()',
    template: 'uuid32()|',
    detail: '生成 32 位无横杠 UUID',
    desc: '生成去除连字符的 32 位紧凑 UUID 字符串。',
    example: 'uuid32()',
    group: 'platform',
    featured: true,
  },
  {
    name: 'regexReplace',
    shortName: 'regexReplace',
    signature: "regexReplace(源文本, '正则表达式', '替换文本')",
    template: "regexReplace([[源字段]], '正则表达式', '替换文本')",
    detail: '正则替换',
    desc: '使用正则表达式替换字符串中匹配的内容；源值为 nil 时安全返回 nil。',
    example: "regexReplace(MOBILE, '[^0-9]', '')",
    group: 'platform',
    featured: true,
  },

  // ==================== 2. 分支与判空 ====================
  {
    name: 'decode',
    shortName: 'decode',
    signature: "decode(字段, '键1', '值1', '键2', '值2'[, '默认值'])",
    template: "decode([[源字段]], '1', '启用', '0', '停用', '未知')",
    detail: '多分支枚举翻译 (Oracle DECODE)',
    desc: 'Oracle 风格多分支翻译：依次匹配 键1/键2...（兼容数字与字符串比对），命中返回对应值，未命中返回末尾默认值（可选）。',
    example: "decode(STATUS, '1', '正常', '2', '冻结', '其他')",
    group: 'branch',
    featured: true,
    conditionFriendly: true,
  },
  {
    name: 'inList',
    shortName: 'inList',
    signature: "inList(字段, '值1', '值2', ...)",
    template: "inList([[源字段]], '值1', '值2')",
    detail: '多值命中判断 (等价 SQL IN)',
    desc: '空安全判断字段值是否命中候选列表中的任意一项（兼容数字与字符串比对，等价于 SQL IN (...)）；常用于分支条件与本表目标字段联动。',
    example: "inList($tgt.CUST_TYPE, '01', '02', '03')",
    group: 'branch',
    featured: true,
    conditionFriendly: true,
  },
  {
    name: 'ifElse',
    shortName: 'ifElse',
    signature: 'ifElse(条件, 真值, 假值)',
    template: "ifElse([[条件表达式]], '真值', '假值')",
    detail: '条件二选一',
    desc: '根据条件真假返回对应分支结果，等价于三元运算符 条件 ? 真值 : 假值。',
    example: "ifElse(AMOUNT > 0, '正数', '非正数')",
    group: 'branch',
    featured: true,
    conditionFriendly: true,
  },
  {
    name: 'ifBlank',
    shortName: 'ifBlank',
    signature: "ifBlank(源字段, '默认值')",
    template: "ifBlank([[源字段]], '默认值')",
    detail: '为空或纯空白时兜底',
    desc: '当源字段为 nil、空字符串或全空格时返回默认值，否则返回原值。',
    example: "ifBlank(REMARK, '无备注')",
    group: 'branch',
    featured: true,
    conditionFriendly: true,
  },
  {
    name: 'ifNull',
    shortName: 'ifNull',
    signature: "ifNull(源字段, '默认值')",
    template: "ifNull([[源字段]], '默认值')",
    detail: '为 nil 时兜底（保留空串）',
    desc: '仅当源字段为 nil (NULL) 时返回默认值；若源字段为空字符串 "" 则保留原值。',
    example: "ifNull(SORT_NO, 0)",
    group: 'branch',
    featured: true,
    conditionFriendly: true,
  },
  {
    name: 'isBlank',
    shortName: 'isBlank',
    signature: 'isBlank(源字段)',
    template: 'isBlank([[源字段]])',
    detail: '判断是否为空/纯空白',
    desc: '当值为 nil、空串或仅含空白字符时返回 true，常用于条件过滤。',
    example: 'isBlank(DELETE_FLAG)',
    group: 'branch',
    featured: true,
    conditionFriendly: true,
  },
  {
    name: 'isNotBlank',
    shortName: 'isNotBlank',
    signature: 'isNotBlank(源字段)',
    template: 'isNotBlank([[源字段]])',
    detail: '判断是否非空且非空白',
    desc: '当值非 nil 且去除首尾空格后长度大于 0 时返回 true，常用于条件写入过滤。',
    example: 'isNotBlank(MOBILE)',
    group: 'branch',
    featured: true,
    conditionFriendly: true,
  },

  // ==================== 3. 字符串处理 ====================
  {
    name: 'trim',
    shortName: 'trim',
    signature: 'trim(源文本)',
    template: 'trim([[源字段]])',
    detail: '去除首尾空格（空安全）',
    desc: '去除字符串首尾空白字符；源值为 nil 时安全返回 nil。',
    example: 'trim(CUST_NAME)',
    group: 'string',
    featured: true,
    conditionFriendly: true,
  },
  {
    name: 'upper',
    shortName: 'upper',
    signature: 'upper(源文本)',
    template: 'upper([[源字段]])',
    detail: '转为大写（空安全）',
    desc: '将字符串全部转为大写字母；源值为 nil 时安全返回 nil。',
    example: 'upper(BIZ_CODE)',
    group: 'string',
    featured: true,
  },
  {
    name: 'lower',
    shortName: 'lower',
    signature: 'lower(源文本)',
    template: 'lower([[源字段]])',
    detail: '转为小写（空安全）',
    desc: '将字符串全部转为小写字母；源值为 nil 时安全返回 nil。',
    example: 'lower(EMAIL)',
    group: 'string',
    featured: true,
  },
  {
    name: 'substr',
    shortName: 'substr',
    signature: 'substr(源文本, 起始下标[, 截取长度])',
    template: 'substr([[源字段]], 0, 6)',
    detail: '安全截取子串（支持负下标）',
    desc: '从 0 开始按长度截取子串，越界自动截断不报错；起始下标为负数时从末尾倒数（如 -4 取后 4 位），空值返回 nil。',
    example: 'substr(ID_CARD, 6, 8)',
    group: 'string',
    featured: true,
  },
  {
    name: 'left',
    shortName: 'left',
    signature: 'left(源文本, 长度)',
    template: 'left([[源字段]], 6)',
    detail: '截取左侧 N 位',
    desc: '安全截取字符串前 N 个字符，长度超出原串时返回原串，空值返回 nil。',
    example: 'left(REGION_CODE, 4)',
    group: 'string',
    featured: true,
  },
  {
    name: 'right',
    shortName: 'right',
    signature: 'right(源文本, 长度)',
    template: 'right([[源字段]], 4)',
    detail: '截取右侧 N 位',
    desc: '安全截取字符串末尾 N 个字符，长度超出原串时返回原串，空值返回 nil。',
    example: 'right(PHONE, 4)',
    group: 'string',
    featured: true,
  },
  {
    name: 'replace',
    shortName: 'replace',
    signature: "replace(源文本, '旧文本', '新文本')",
    template: "replace([[源字段]], '旧文本', '新文本')",
    detail: '纯文本替换（非正则）',
    desc: '按字面量替换所有匹配子串（无需转义 . $ | 等正则符号）；空值返回 nil。',
    example: "replace(CODE, '-', '_')",
    group: 'string',
    featured: true,
  },
  {
    name: 'splitGet',
    shortName: 'splitGet',
    signature: "splitGet(源文本, '分隔符', 下标[, '默认值'])",
    template: "splitGet([[源字段]], ',', 0)",
    detail: '安全拆串并取第 N 项',
    desc: '按字面量分隔符拆分并取指定下标元素（支持 -1 取最后一项）；越界或空值返回默认值/nil，不会抛出数组越界异常。',
    example: "splitGet(FULL_PATH, '/', -1)",
    group: 'string',
    featured: true,
  },
  {
    name: 'lpad',
    shortName: 'lpad',
    signature: "lpad(源文本, 目标长度[, '补位字符'])",
    template: "lpad([[源字段]], 8, '0')",
    detail: '左侧补齐固定长度',
    desc: '在字符串左侧补齐指定字符（默认空格）至目标长度，常用于流水号/机构号补零。',
    example: "lpad(SEQ_NO, 6, '0')",
    group: 'string',
    featured: true,
  },
  {
    name: 'rpad',
    shortName: 'rpad',
    signature: "rpad(源文本, 目标长度[, '补位字符'])",
    template: "rpad([[源字段]], 8, '0')",
    detail: '右侧补齐固定长度',
    desc: '在字符串右侧补齐指定字符（默认空格）至目标长度。',
    example: "rpad(AREA_CODE, 6, '0')",
    group: 'string',
    featured: true,
  },
  {
    name: 'length',
    shortName: 'length',
    signature: 'length(源文本)',
    template: 'length([[源字段]])',
    detail: '字符长度（nil 返回 0）',
    desc: '返回字符串字符长度；当值为 nil 时安全返回 0。',
    example: 'length(MOBILE) == 11',
    group: 'string',
    featured: true,
    conditionFriendly: true,
  },
  {
    name: 'mask',
    shortName: 'mask',
    signature: "mask(源文本, 前留位数, 后留位数[, '*'])",
    template: 'mask([[源字段]], 3, 4)',
    detail: '敏感信息脱敏',
    desc: '保留首尾指定位数，中间字符替换为掩码（默认 *），适用于手机号、身份证号、银行卡脱敏。',
    example: 'mask(MOBILE, 3, 4)',
    group: 'string',
    featured: true,
  },
  {
    name: 'string.contains',
    namespace: 'string',
    shortName: 'contains',
    signature: "string.contains(源文本, '包含子串')",
    template: "string.contains([[源字段]], '关键字')",
    detail: '包含子串判断',
    desc: '判断源文本是否包含指定子串，返回布尔值；建议先判 != nil。',
    example: "TAGS != nil && string.contains(TAGS, 'VIP')",
    group: 'string',
    featured: true,
    conditionFriendly: true,
  },
  {
    name: 'string.startsWith',
    namespace: 'string',
    shortName: 'startsWith',
    signature: "string.startsWith(源文本, '前缀')",
    template: "string.startsWith([[源字段]], '前缀')",
    detail: '前缀匹配判断',
    desc: '判断源文本是否以指定前缀开头，返回布尔值。',
    example: "CODE != nil && string.startsWith(CODE, 'ORD_')",
    group: 'string',
    featured: true,
    conditionFriendly: true,
  },
  {
    name: 'string.endsWith',
    namespace: 'string',
    shortName: 'endsWith',
    signature: "string.endsWith(源文本, '后缀')",
    template: "string.endsWith([[源字段]], '后缀')",
    detail: '后缀匹配判断',
    desc: '判断源文本是否以指定后缀结尾，返回布尔值。',
    example: "EMAIL != nil && string.endsWith(EMAIL, '@qq.com')",
    group: 'string',
    conditionFriendly: true,
  },
  {
    name: 'string.indexOf',
    namespace: 'string',
    shortName: 'indexOf',
    signature: "string.indexOf(源文本, '子串')",
    template: "string.indexOf([[源字段]], '子串')",
    detail: '查找子串位置',
    desc: '返回子串首次出现的下标（从 0 开始），未找到返回 -1。',
    example: "string.indexOf(EMAIL, '@')",
    group: 'string',
    conditionFriendly: true,
  },
  {
    name: 'string.substring',
    namespace: 'string',
    shortName: 'substring',
    signature: 'string.substring(源文本, 起始下标[, 结束下标])',
    template: 'string.substring([[源字段]], 0, 6)',
    detail: '按起止下标截取 (Aviator)',
    desc: '按起止索引（左闭右开）截取字符串；如需防越界推荐使用 substr()。',
    example: 'string.substring(ID_CARD, 0, 6)',
    group: 'string',
  },
  {
    name: 'string.replace_all',
    namespace: 'string',
    shortName: 'replace_all',
    signature: "string.replace_all(源文本, '正则表达式', '替换文本')",
    template: "string.replace_all([[源字段]], '原内容', '替换内容')",
    detail: '正则替换全部 (Aviator)',
    desc: '将字符串中匹配正则的所有子串替换为目标字符串。',
    example: "string.replace_all(NAME, ' ', '')",
    group: 'string',
  },
  {
    name: 'string.replace_first',
    namespace: 'string',
    shortName: 'replace_first',
    signature: "string.replace_first(源文本, '正则表达式', '替换文本')",
    template: "string.replace_first([[源字段]], '原内容', '替换内容')",
    detail: '正则替换首个匹配',
    desc: '仅替换字符串中首次匹配正则的子串。',
    example: "string.replace_first(CODE, '^0+', '')",
    group: 'string',
  },
  {
    name: 'string.split',
    namespace: 'string',
    shortName: 'split',
    signature: "string.split(源文本, '正则分隔符')",
    template: "string.split([[源字段]], ',')",
    detail: '拆分为数组',
    desc: '按正则分隔符拆分字符串为数组，可通过 [0] 取元素；安全取单项推荐 splitGet()。',
    example: "string.split(TAGS, ',')[0]",
    group: 'string',
  },
  {
    name: 'string.join',
    namespace: 'string',
    shortName: 'join',
    signature: "string.join(集合或数组, '分隔符')",
    template: "string.join([[集合字段]], ',')",
    detail: '集合拼接为字符串',
    desc: '使用指定分隔符将数组或集合中的元素拼接为单个字符串。',
    example: "string.join(seq.list(A, B), '-')",
    group: 'string',
  },
  {
    name: 'string.length',
    namespace: 'string',
    shortName: 'length',
    signature: 'string.length(源文本)',
    template: 'string.length([[源字段]])',
    detail: '字符串长度 (Aviator)',
    desc: '返回字符串字符长度；空安全场景推荐使用 length()。',
    example: 'MOBILE != nil && string.length(MOBILE) == 11',
    group: 'string',
    conditionFriendly: true,
  },

  // ==================== 4. 数值与金额 ====================
  {
    name: 'round',
    shortName: 'round',
    signature: 'round(数值字段[, 小数位数])',
    template: 'round([[数值字段]], 2)',
    detail: '四舍五入保留 N 位小数',
    desc: '高精度 BigDecimal 四舍五入（HALF_UP），省略小数位数时取整；支持带千分位字符串，空值返回 nil。',
    example: 'round(AMOUNT, 2)',
    group: 'number',
    featured: true,
  },
  {
    name: 'yuanToFen',
    shortName: 'yuanToFen',
    signature: 'yuanToFen(元金额字段)',
    template: 'yuanToFen([[金额字段]])',
    detail: '金额元转分 (×100 取整)',
    desc: '高精度将元转为分（Long，四舍五入），避免浮点精度误差；空值返回 nil。',
    example: 'yuanToFen(PAY_AMOUNT)',
    group: 'number',
    featured: true,
  },
  {
    name: 'fenToYuan',
    shortName: 'fenToYuan',
    signature: 'fenToYuan(分金额字段)',
    template: 'fenToYuan([[金额字段]])',
    detail: '金额分转元 (÷100 保留2位)',
    desc: '高精度将分转为元（BigDecimal 保留 2 位小数）；空值返回 nil。',
    example: 'fenToYuan(PAY_FEN)',
    group: 'number',
    featured: true,
  },
  {
    name: 'toInt',
    shortName: 'toInt',
    signature: 'toInt(源字段[, 默认值])',
    template: 'toInt([[源字段]], 0)',
    detail: '容错转整数',
    desc: '安全将数字或字符串（兼容千分位、小数取整）转为整数；空串/非法值返回默认值或 nil 不抛异常。',
    example: 'toInt(QTY, 0)',
    group: 'number',
    featured: true,
    conditionFriendly: true,
  },
  {
    name: 'toLong',
    shortName: 'toLong',
    signature: 'toLong(源字段[, 默认值])',
    template: 'toLong([[源字段]], 0)',
    detail: '容错转长整数',
    desc: '安全将数字或字符串转为 Long；空串/非法值返回默认值或 nil 不抛异常。',
    example: 'toLong(ORDER_NO, 0)',
    group: 'number',
    featured: true,
    conditionFriendly: true,
  },
  {
    name: 'toDecimal',
    shortName: 'toDecimal',
    signature: 'toDecimal(源字段[, 默认值])',
    template: 'toDecimal([[源字段]], 0)',
    detail: '容错转高精度小数',
    desc: '安全将数字或字符串（支持千分位逗号）转为 BigDecimal；空串/非法值返回默认值或 nil。',
    example: 'toDecimal(PRICE, 0)',
    group: 'number',
    featured: true,
    conditionFriendly: true,
  },
  {
    name: 'str',
    shortName: 'str',
    signature: 'str(源字段)',
    template: 'str([[源字段]])',
    detail: '转为字符串',
    desc: '将数字或任意对象安全转为字符串（常用于数字/字符混合比较）。',
    example: "str(STATUS) == '1'",
    group: 'number',
    featured: true,
    conditionFriendly: true,
  },
  {
    name: 'decimal',
    shortName: 'decimal',
    signature: 'decimal(源字段)',
    template: 'decimal([[源字段]])',
    detail: '转为 BigDecimal (Aviator)',
    desc: '将字符串或数值转为 BigDecimal，适合金额精确运算。',
    example: 'decimal(AMOUNT) / 100M',
    group: 'number',
    featured: true,
  },
  {
    name: 'long',
    shortName: 'long',
    signature: 'long(源字段)',
    template: 'long([[源字段]])',
    detail: '转为长整数 (Aviator)',
    desc: '将字符串或数值转为长整型（Long）。',
    example: 'long(AMOUNT) > 100',
    group: 'number',
    conditionFriendly: true,
  },
  {
    name: 'double',
    shortName: 'double',
    signature: 'double(源字段)',
    template: 'double([[源字段]])',
    detail: '转为浮点数 (Aviator)',
    desc: '将字符串或数值转为双精度浮点数（Double）。',
    example: 'double(PRICE) * 100',
    group: 'number',
  },
  {
    name: 'bigint',
    shortName: 'bigint',
    signature: 'bigint(源字段)',
    template: 'bigint([[源字段]])',
    detail: '转为超大整数 (BigInteger)',
    desc: '将长数字字符串转为高精度 BigInteger。',
    example: 'bigint(BIG_ID)',
    group: 'number',
  },
  {
    name: 'boolean',
    shortName: 'boolean',
    signature: 'boolean(源字段)',
    template: 'boolean([[源字段]])',
    detail: '转为布尔值',
    desc: '将表达式或值转为布尔型 true / false。',
    example: 'boolean(IS_ENABLE)',
    group: 'number',
    conditionFriendly: true,
  },
  {
    name: 'math.abs',
    namespace: 'math',
    shortName: 'abs',
    signature: 'math.abs(数值字段)',
    template: 'math.abs([[数值字段]])',
    detail: '取绝对值',
    desc: '返回数值的绝对值。',
    example: 'math.abs(DIFF)',
    group: 'number',
    featured: true,
  },
  {
    name: 'math.round',
    namespace: 'math',
    shortName: 'round',
    signature: 'math.round(数值字段)',
    template: 'math.round([[数值字段]])',
    detail: '四舍五入取整 (Aviator)',
    desc: '对数值进行四舍五入取整；如需保留指定小数位请使用 round(数值, 2)。',
    example: 'math.round(AMOUNT)',
    group: 'number',
  },
  {
    name: 'math.ceil',
    namespace: 'math',
    shortName: 'ceil',
    signature: 'math.ceil(数值字段)',
    template: 'math.ceil([[数值字段]])',
    detail: '向上取整',
    desc: '返回大于等于该数的最小整数值（Double）。',
    example: 'math.ceil(SCORE)',
    group: 'number',
  },
  {
    name: 'math.floor',
    namespace: 'math',
    shortName: 'floor',
    signature: 'math.floor(数值字段)',
    template: 'math.floor([[数值字段]])',
    detail: '向下取整',
    desc: '返回小于等于该数的最大整数值（Double）。',
    example: 'math.floor(SCORE)',
    group: 'number',
  },
  {
    name: 'math.pow',
    namespace: 'math',
    shortName: 'pow',
    signature: 'math.pow(底数, 指数)',
    template: 'math.pow([[底数]], 2)',
    detail: '幂运算',
    desc: '计算底数的指定次幂。',
    example: 'math.pow(10, 2)',
    group: 'number',
  },
  {
    name: 'math.sqrt',
    namespace: 'math',
    shortName: 'sqrt',
    signature: 'math.sqrt(数值字段)',
    template: 'math.sqrt([[数值字段]])',
    detail: '平方根',
    desc: '计算非负数的平方根。',
    example: 'math.sqrt(AREA)',
    group: 'number',
  },

  // ==================== 5. 日期与时间 ====================
  {
    name: 'now',
    shortName: 'now',
    signature: 'now()',
    template: 'now()|',
    detail: '当前日期时间',
    desc: '返回当前系统时间（LocalDateTime），可直接写入目标库日期/时间戳列。',
    example: 'now()',
    group: 'date',
    featured: true,
  },
  {
    name: 'today',
    shortName: 'today',
    signature: 'today()',
    template: 'today()|',
    detail: '当天日期 (LocalDate)',
    desc: '返回当前系统日期（不含时分秒），适合写入 DATE 列。',
    example: 'today()',
    group: 'date',
    featured: true,
  },
  {
    name: 'formatDate',
    shortName: 'formatDate',
    signature: "formatDate(日期字段[, '格式模板'])",
    template: "formatDate([[日期字段]], 'yyyy-MM-dd')",
    detail: '日期/时间格式化',
    desc: '将日期时间值（或常见日期字符串）格式化为指定模板的字符串，默认 yyyy-MM-dd HH:mm:ss。',
    example: "formatDate(ACT_DATE, 'yyyy-MM-dd')",
    group: 'date',
    featured: true,
    conditionFriendly: true,
  },
  {
    name: 'parseDate',
    shortName: 'parseDate',
    signature: "parseDate(日期文本[, '格式模板'])",
    template: "parseDate([[日期字段]], 'yyyyMMdd')",
    detail: '字符串转日期时间',
    desc: '将字符串解析为 LocalDateTime；省略模板时自动兼容 yyyy-MM-dd、yyyyMMdd、yyyy/MM/dd、yyyyMMddHHmmss 等常见格式。',
    example: "parseDate(CREATE_DATE_STR, 'yyyyMMdd')",
    group: 'date',
    featured: true,
    conditionFriendly: true,
  },
  {
    name: 'dateAdd',
    shortName: 'dateAdd',
    signature: "dateAdd(日期字段, 偏移量, 'DAY|MONTH|YEAR|HOUR|MIN|SEC')",
    template: "dateAdd([[日期字段]], 1, 'DAY')",
    detail: '日期加减运算',
    desc: '对日期时间增加或减少（传负数）指定单位，支持 YEAR/MONTH/WEEK/DAY/HOUR/MIN/SEC，空值返回 nil。',
    example: "dateAdd(EXPIRE_TIME, -7, 'DAY')",
    group: 'date',
    featured: true,
  },
  {
    name: 'dateDiff',
    shortName: 'dateDiff',
    signature: "dateDiff(日期1, 日期2, 'DAY|MONTH|YEAR|HOUR|MIN|SEC')",
    template: "dateDiff([[结束日期]], [[开始日期]], 'DAY')",
    detail: '计算两个日期差值',
    desc: '计算 日期1 - 日期2 的时间差（支持 DAY/MONTH/YEAR/HOUR/MIN/SEC），空值返回 nil。',
    example: "dateDiff(END_DATE, START_DATE, 'DAY')",
    group: 'date',
    featured: true,
    conditionFriendly: true,
  },
  {
    name: 'year',
    shortName: 'year',
    signature: 'year(日期字段)',
    template: 'year([[日期字段]])',
    detail: '提取年份 (如 2026)',
    desc: '从日期/时间戳/日期字符串中提取 4 位年份，空值返回 nil。',
    example: 'year(CREATE_TIME)',
    group: 'date',
    featured: true,
    conditionFriendly: true,
  },
  {
    name: 'month',
    shortName: 'month',
    signature: 'month(日期字段)',
    template: 'month([[日期字段]])',
    detail: '提取月份 (1~12)',
    desc: '从日期/时间戳/日期字符串中提取月份（1~12），空值返回 nil。',
    example: 'month(CREATE_TIME)',
    group: 'date',
    featured: true,
    conditionFriendly: true,
  },
  {
    name: 'day',
    shortName: 'day',
    signature: 'day(日期字段)',
    template: 'day([[日期字段]])',
    detail: '提取日 (1~31)',
    desc: '从日期/时间戳/日期字符串中提取当月第几天（1~31），空值返回 nil。',
    example: 'day(CREATE_TIME)',
    group: 'date',
    featured: true,
    conditionFriendly: true,
  },
  {
    name: 'timestamp',
    shortName: 'timestamp',
    signature: 'timestamp([日期字段])',
    template: 'timestamp([[日期字段]])',
    detail: '转毫秒时间戳',
    desc: '无参时返回当前系统毫秒时间戳；传入日期/日期字符串时返回其毫秒时间戳，空值返回 nil。',
    example: 'timestamp(CREATE_TIME)',
    group: 'date',
    featured: true,
  },
  {
    name: 'fromTimestamp',
    shortName: 'fromTimestamp',
    signature: 'fromTimestamp(秒或毫秒时间戳)',
    template: 'fromTimestamp([[时间戳字段]])',
    detail: '时间戳转日期时间',
    desc: '将 10 位秒级或 13 位毫秒级时间戳自动识别并转为 LocalDateTime，空值返回 nil。',
    example: 'fromTimestamp(CREATE_TS)',
    group: 'date',
    featured: true,
  },
  {
    name: 'sysdate',
    shortName: 'sysdate',
    signature: 'sysdate()',
    template: 'sysdate()|',
    detail: '当前 java.util.Date (Aviator)',
    desc: '返回当前系统 java.util.Date 对象。',
    example: 'sysdate()',
    group: 'date',
  },
  {
    name: 'date_to_string',
    shortName: 'date_to_string',
    signature: "date_to_string(日期字段, 'yyyy-MM-dd HH:mm:ss')",
    template: "date_to_string([[日期字段]], 'yyyy-MM-dd HH:mm:ss')",
    detail: 'Date 格式化 (Aviator)',
    desc: '将 java.util.Date 格式化为字符串；兼容多种日期类型推荐使用 formatDate()。',
    example: "date_to_string(CREATE_TIME, 'yyyy-MM-dd')",
    group: 'date',
  },
  {
    name: 'string_to_date',
    shortName: 'string_to_date',
    signature: "string_to_date(日期文本, 'yyyy-MM-dd HH:mm:ss')",
    template: "string_to_date([[日期字段]], 'yyyy-MM-dd HH:mm:ss')",
    detail: '字符串转 Date (Aviator)',
    desc: '将日期字符串解析为 java.util.Date；容错多格式推荐使用 parseDate()。',
    example: "string_to_date(BIZ_DATE, 'yyyy-MM-dd')",
    group: 'date',
  },

  // ==================== 6. JSON 与编码 ====================
  {
    name: 'jsonGet',
    shortName: 'jsonGet',
    signature: "jsonGet(JSON文本字段, '路径'[, '默认值'])",
    template: "jsonGet([[JSON字段]], 'user.phone')",
    detail: '从 JSON 字段提取值',
    desc: '解析 JSON 字符串并按路径取值，支持嵌套点号、$. 前缀及数组下标（如 items[0].code）；解析失败或缺失返回默认值/nil。',
    example: "jsonGet(EXT_JSON, 'items[0].name', '')",
    group: 'json',
    featured: true,
    conditionFriendly: true,
  },
  {
    name: 'md5',
    shortName: 'md5',
    signature: 'md5(源文本)',
    template: 'md5([[源字段]])',
    detail: '生成 32 位小写 MD5',
    desc: '计算 UTF-8 字符串的 32 位小写十六进制 MD5 摘要，常用于生成唯一业务指纹或脱敏键；空值返回 nil。',
    example: "md5(concat(CERT_TYPE, ':', CERT_NO))",
    group: 'json',
    featured: true,
  },
  {
    name: 'sha256',
    shortName: 'sha256',
    signature: 'sha256(源文本)',
    template: 'sha256([[源字段]])',
    detail: '生成 64 位小写 SHA-256',
    desc: '计算 UTF-8 字符串的 64 位小写十六进制 SHA-256 哈希；空值返回 nil。',
    example: 'sha256(ID_CARD)',
    group: 'json',
    featured: true,
  },

  // ==================== 7. 集合与运算 (Aviator) ====================
  {
    name: 'include',
    shortName: 'include',
    signature: "include(seq.list('值1', '值2'), 源字段)",
    template: "include(seq.list('值1', '值2'), [[源字段]])",
    detail: '集合包含判断 (等价 SQL IN)',
    desc: '判断元素是否存在于集合中，等价于 SQL 的 IN (...)。',
    example: "include(seq.list('1', '2', '3'), STATUS)",
    group: 'collection',
    featured: true,
    conditionFriendly: true,
  },
  {
    name: 'max',
    shortName: 'max',
    signature: 'max(值1, 值2, ...)',
    template: 'max([[值1]], [[值2]])',
    detail: '取多个值中的最大值',
    desc: '返回参数列表中的最大值（支持数值、字符串、日期比较）。',
    example: 'max(AMOUNT, 0)',
    group: 'collection',
    featured: true,
  },
  {
    name: 'min',
    shortName: 'min',
    signature: 'min(值1, 值2, ...)',
    template: 'min([[值1]], [[值2]])',
    detail: '取多个值中的最小值',
    desc: '返回参数列表中的最小值（支持数值、字符串、日期比较）。',
    example: 'min(DISCOUNT, 100)',
    group: 'collection',
    featured: true,
  },
  {
    name: 'count',
    shortName: 'count',
    signature: 'count(集合或数组)',
    template: 'count([[集合字段]])',
    detail: '集合/数组元素个数',
    desc: '返回集合、数组或字符串的长度。',
    example: "count(string.split(TAGS, ','))",
    group: 'collection',
    featured: true,
    conditionFriendly: true,
  },
  {
    name: 'is_empty',
    shortName: 'is_empty',
    signature: 'is_empty(集合或字符串)',
    template: 'is_empty([[源字段]])',
    detail: '判断集合/字符串是否为空',
    desc: '当集合、数组或字符串为 nil 或长度为 0 时返回 true。',
    example: 'is_empty(REMARK)',
    group: 'collection',
    conditionFriendly: true,
  },
  {
    name: 'seq.list',
    namespace: 'seq',
    shortName: 'list',
    signature: "seq.list('值1', '值2', ...)",
    template: "seq.list('值1', '值2')",
    detail: '构造列表 (搭配 include)',
    desc: '构造列表集合，常与 include(seq.list(...), col) 搭配实现 IN 判断。',
    example: "include(seq.list('A', 'B'), TYPE)",
    group: 'collection',
    conditionFriendly: true,
  },
  {
    name: 'seq.set',
    namespace: 'seq',
    shortName: 'set',
    signature: "seq.set('值1', '值2', ...)",
    template: "seq.set('值1', '值2')",
    detail: '构造去重集合',
    desc: '构造 HashSet 去重集合，适合大集合成员判断。',
    example: "include(seq.set('1', '2'), STATUS)",
    group: 'collection',
  },
  {
    name: 'seq.map',
    namespace: 'seq',
    shortName: 'map',
    signature: "seq.map('k1', 'v1', 'k2', 'v2')",
    template: "seq.map('1', '正常', '0', '停用')",
    detail: '构造键值映射',
    desc: '构造 Map 键值映射表，可配合 seq.get() 使用。',
    example: "seq.get(seq.map('A', 1, 'B', 2), CODE)",
    group: 'collection',
  },
  {
    name: 'seq.get',
    namespace: 'seq',
    shortName: 'get',
    signature: 'seq.get(集合或Map, 键或下标)',
    template: 'seq.get([[集合]], [[键]])',
    detail: '从集合/Map 取值',
    desc: '根据键或索引从 Map/List/数组中获取元素。',
    example: 'seq.get(mapObj, KEY)',
    group: 'collection',
  },
  {
    name: 'seq.contains_key',
    namespace: 'seq',
    shortName: 'contains_key',
    signature: 'seq.contains_key(Map, 键)',
    template: 'seq.contains_key([[Map]], [[键]])',
    detail: '判断 Map 是否含指定键',
    desc: '判断 Map 中是否存在指定 key。',
    example: 'seq.contains_key(mapObj, KEY)',
    group: 'collection',
    conditionFriendly: true,
  },
];

const KEYWORDS_LIST: Array<{ label: string; detail: string; desc: string }> = [
  { label: 'nil', detail: '空值 (NULL)', desc: 'AviatorScript 中的空值关键字，用于判空：!= nil / == nil。' },
  { label: 'true', detail: '布尔真', desc: '条件写入为 true 时表示该行满足条件、写入当前目标表。' },
  { label: 'false', detail: '布尔假', desc: '条件写入为 false 时表示跳过当前目标表写入。' },
];

const BUILTIN_IDENTIFIERS = new Set([
  'nil',
  'true',
  'false',
  'string',
  'math',
  'seq',
  '$ctx',
  '$tgt',
]);

function applyTemplate(template: string, retrigger?: boolean) {
  return (view: EditorView, completion: Completion, from: number, to: number) => {
    const selMatch = template.match(/\[\[([^\]]+)\]\]/);
    if (selMatch && selMatch.index !== undefined) {
      const placeholderText = selMatch[1];
      const insert = template.slice(0, selMatch.index) + placeholderText + template.slice(selMatch.index + selMatch[0].length);
      const anchor = from + selMatch.index;
      const head = anchor + placeholderText.length;
      view.dispatch({
        changes: { from, to, insert },
        selection: { anchor, head },
        annotations: pickedCompletion.of(completion),
      });
      if (retrigger) {
        window.setTimeout(() => {
          if (view.hasFocus) startCompletion(view);
        }, 20);
      }
      return;
    }
    const cursorIdx = template.indexOf('|');
    const insert = cursorIdx >= 0 ? template.slice(0, cursorIdx) + template.slice(cursorIdx + 1) : template;
    const anchor = cursorIdx >= 0 ? from + cursorIdx : from + insert.length;
    view.dispatch({
      changes: { from, to, insert },
      selection: { anchor },
      annotations: pickedCompletion.of(completion),
    });
    if (retrigger) {
      window.setTimeout(() => {
        if (view.hasFocus) startCompletion(view);
      }, 20);
    }
  };
}

function buildInfoNode(title: string, badge: string | undefined, body: string, example?: string): () => HTMLElement {
  return () => {
    const wrap = document.createElement('div');
    wrap.className = 'cm-expr-info';

    const head = document.createElement('div');
    head.className = 'cm-expr-info-head';
    const titleEl = document.createElement('span');
    titleEl.className = 'cm-expr-info-title mono';
    titleEl.textContent = title;
    head.appendChild(titleEl);
    if (badge) {
      const badgeEl = document.createElement('span');
      badgeEl.className = 'cm-expr-info-badge';
      badgeEl.textContent = badge;
      head.appendChild(badgeEl);
    }
    wrap.appendChild(head);

    if (body) {
      const descEl = document.createElement('div');
      descEl.className = 'cm-expr-info-desc';
      descEl.textContent = body;
      wrap.appendChild(descEl);
    }

    if (example) {
      const exEl = document.createElement('div');
      exEl.className = 'cm-expr-info-example mono';
      exEl.textContent = `示例：${example}`;
      wrap.appendChild(exEl);
    }
    return wrap;
  };
}

/** Fast pre-lowercased matcher — avoids repeated .toLowerCase() allocations on keystrokes */
function scorePreLowered(qLower: string, primaryLower: string, bareLower: string, secondaryLower: string): number | null {
  if (!qLower) return 0;
  if (primaryLower === qLower) return 100;
  if (primaryLower.startsWith(qLower)) return 80;
  if (bareLower) {
    if (bareLower === qLower) return 95;
    if (bareLower.startsWith(qLower)) return 75;
    if (bareLower.includes(qLower)) return 55;
  }
  if (primaryLower.includes(qLower)) return 50;
  if (secondaryLower && secondaryLower.includes(qLower)) return 40;
  return null;
}

function matchScore(query: string, primary: string, secondary?: string): number | null {
  const q = query.trim().toLowerCase();
  if (!q) return 0;
  const p = primary.toLowerCase();
  const dotIdx = p.indexOf('.');
  const bare = dotIdx >= 0 ? p.slice(dotIdx + 1) : '';
  return scorePreLowered(q, p, bare, (secondary || '').toLowerCase());
}

// ==================== Pre-compiled Static Function Index (Built ONCE at module load) ====================
interface IndexedFunction {
  doc: FunctionDoc;
  nameLower: string;
  shortLower: string;
  searchLower: string;
  exprComp: Completion;
  condComp: Completion;
  shortComp: Completion | null;
}

function buildStaticFunctionCompletion(
  fn: FunctionDoc,
  useShortLabel: boolean,
  section: CompletionSection | undefined,
  boost: number
): Completion {
  const label = useShortLabel ? fn.shortName : fn.name;
  const template =
    useShortLabel && fn.namespace ? fn.template.replace(`${fn.namespace}.`, '') : fn.template;
  return {
    label,
    displayLabel: fn.signature,
    type: 'function',
    detail: fn.detail,
    section,
    boost,
    apply: applyTemplate(template, fn.retrigger),
    info: buildInfoNode(fn.signature, GROUP_BADGE[fn.group], fn.desc, fn.example),
  };
}

const INDEXED_FUNCTIONS: IndexedFunction[] = AVIATOR_FUNCTIONS.map((doc, idx) => {
  const baseBoost = AVIATOR_FUNCTIONS.length - idx;
  const condBoost = (doc.conditionFriendly ? 50 : 0) + baseBoost;
  return {
    doc,
    nameLower: doc.name.toLowerCase(),
    shortLower: doc.shortName.toLowerCase(),
    searchLower: `${doc.detail} ${doc.shortName} ${doc.desc}`.toLowerCase(),
    exprComp: buildStaticFunctionCompletion(doc, false, EXPR_SECTIONS[doc.group], baseBoost),
    condComp: buildStaticFunctionCompletion(doc, false, COND_SECTIONS[doc.group], condBoost),
    shortComp: doc.namespace ? buildStaticFunctionCompletion(doc, true, undefined, baseBoost) : null,
  };
});

// Pre-sliced default featured functions for zero-sort, zero-allocation empty-query popup
const FEATURED_EXPR_FUNCS: Completion[] = INDEXED_FUNCTIONS.filter((f) => f.doc.featured).map((f) => f.exprComp);
const FEATURED_COND_FUNCS: Completion[] = INDEXED_FUNCTIONS.filter((f) => f.doc.featured || f.doc.conditionFriendly).map(
  (f) => f.condComp
);

// Namespace index for instant dot-member completion (string. / math. / seq.)
const NAMESPACE_FUNCS: Record<'string' | 'math' | 'seq', IndexedFunction[]> = {
  string: INDEXED_FUNCTIONS.filter((f) => f.doc.namespace === 'string'),
  math: INDEXED_FUNCTIONS.filter((f) => f.doc.namespace === 'math'),
  seq: INDEXED_FUNCTIONS.filter((f) => f.doc.namespace === 'seq'),
};

interface IndexedKeyword {
  labelLower: string;
  detailLower: string;
  exprComp: Completion;
  condComp: Completion;
}

const INDEXED_KEYWORDS: IndexedKeyword[] = KEYWORDS_LIST.map((kw, idx) => {
  const info = buildInfoNode(kw.label, '关键字', kw.desc);
  return {
    labelLower: kw.label.toLowerCase(),
    detailLower: kw.detail.toLowerCase(),
    exprComp: { label: kw.label, type: 'keyword', detail: kw.detail, section: EXPR_SECTIONS.keyword, boost: 10 - idx, info },
    condComp: { label: kw.label, type: 'keyword', detail: kw.detail, section: COND_SECTIONS.keyword, boost: 10 - idx, info },
  };
});

// ==================== WeakMap-Cached Source Column Index (Zero per-keystroke rebuilds) ====================
interface IndexedColumn {
  aliasLower: string;
  nameLower: string;
  bareLower: string;
  commentLower: string;
  exprComp: Completion;
  condComp: Completion;
  memberComp: Completion;
}

interface IndexedAlias {
  aliasLower: string;
  exprComp: Completion;
  condComp: Completion;
}

interface ColumnIndexBundle {
  joinCols: IndexedColumn[];
  bareCols: IndexedColumn[];
  aliases: IndexedAlias[];
  byAlias: Map<string, IndexedColumn[]>;
}

const columnIndexCache = new WeakMap<ExprSourceColumn[], ColumnIndexBundle>();

function buildColumnCompletion(
  col: ExprSourceColumn,
  label: string,
  section: CompletionSection | undefined,
  boost: number
): Completion {
  const typeText = formatColumnType(col);
  const detailParts: string[] = [];
  if (typeText) detailParts.push(typeText);
  if (col.primaryKey) detailParts.push('PK');
  if (col.comment) detailParts.push(col.comment);

  const infoLines: string[] = [];
  if (col.comment) infoLines.push(`注释：${col.comment}`);
  if (typeText) infoLines.push(`类型：${typeText}${col.nullable === false ? ' · NOT NULL' : ''}`);
  if (col.name !== label) infoLines.push(`完整引用：${col.name}`);

  return {
    label,
    type: 'property',
    detail: detailParts.join(' · '),
    section,
    boost,
    info: buildInfoNode(label, col.primaryKey ? 'PK' : '字段', infoLines.join('\n')),
  };
}

function getColumnIndexBundle(sourceColumns: ExprSourceColumn[]): ColumnIndexBundle {
  const cached = columnIndexCache.get(sourceColumns);
  if (cached) return cached;

  const joinCols: IndexedColumn[] = [];
  const bareCols: IndexedColumn[] = [];
  const aliases: IndexedAlias[] = [];
  const byAlias = new Map<string, IndexedColumn[]>();
  const seenAliases = new Set<string>();
  const total = sourceColumns.length;

  for (let i = 0; i < total; i++) {
    const col = sourceColumns[i];
    const dotIdx = col.name.indexOf('.');
    const hasAlias = dotIdx > 0;
    const alias = hasAlias ? col.name.slice(0, dotIdx) : '';
    const aliasLower = alias.toLowerCase();
    const bare = hasAlias ? col.name.slice(dotIdx + 1) : col.name;
    const nameLower = col.name.toLowerCase();
    const bareLower = bare.toLowerCase();
    const commentLower = (col.comment || '').toLowerCase();
    const orderBoost = (col.primaryKey ? 500 : 0) + (total - i);

    if (hasAlias && !seenAliases.has(aliasLower)) {
      seenAliases.add(aliasLower);
      const applyAlias = applyTemplate(`${alias}.|`, true);
      const info = buildInfoNode(alias, '表别名', '来自左侧「老库数据来源」配置的表别名，选择后自动列出该表全部列。');
      aliases.push({
        aliasLower,
        exprComp: {
          label: alias,
          type: 'namespace',
          detail: '源表别名（输入 . 选列）',
          section: EXPR_SECTIONS.column,
          boost: 1000 - aliases.length,
          apply: applyAlias,
          info,
        },
        condComp: {
          label: alias,
          type: 'namespace',
          detail: '源表别名（输入 . 选列）',
          section: COND_SECTIONS.column,
          boost: 1000 - aliases.length,
          apply: applyAlias,
          info,
        },
      });
    }

    const memberComp = buildColumnCompletion(col, bare, undefined, orderBoost);

    const joinItem: IndexedColumn = {
      aliasLower,
      nameLower,
      bareLower,
      commentLower,
      exprComp: buildColumnCompletion(col, col.name, EXPR_SECTIONS.column, orderBoost),
      condComp: buildColumnCompletion(col, col.name, COND_SECTIONS.column, orderBoost),
      memberComp,
    };
    joinCols.push(joinItem);

    if (hasAlias) {
      let arr = byAlias.get(aliasLower);
      if (!arr) {
        arr = [];
        byAlias.set(aliasLower, arr);
      }
      arr.push(joinItem);
    }

    bareCols.push({
      aliasLower,
      nameLower: bareLower,
      bareLower: '',
      commentLower,
      exprComp: buildColumnCompletion(col, bare, EXPR_SECTIONS.column, orderBoost),
      condComp: buildColumnCompletion(col, bare, COND_SECTIONS.column, orderBoost),
      memberComp,
    });
  }

  const bundle: ColumnIndexBundle = { joinCols, bareCols, aliases, byAlias };
  columnIndexCache.set(sourceColumns, bundle);
  return bundle;
}

const EMPTY_QUERY_COL_CAP = 18;
const ACTIVE_QUERY_LIMIT = 48;

// ==================== Shared SQL Parser & Context-Aware Helpers ====================
export interface SqlTableRef {
  schema?: string;
  tableName: string;
  alias?: string;
}

export type SqlCursorContext =
  | { kind: 'alias_column'; prefix: string; explicitSchema?: string; query: string; fromOffset: number }
  | { kind: 'table'; schemaPrefix?: string; query: string; fromOffset: number; afterSpace?: boolean }
  | { kind: 'column'; query: string; fromOffset: number; afterTrigger?: boolean }
  | { kind: 'general'; query: string; fromOffset: number };

/**
 * Extend replacement end offset across any identifier tail immediately after cursor
 * so mid-word completion (`biz_|order`) replaces the full token instead of leaving duplicates (`biz_orderorder`).
 */
export function computeWordEndTo(
  doc: { length: number; sliceString: (from: number, to?: number) => string },
  pos: number,
  maxEnd?: number
): number {
  const limit = maxEnd !== undefined ? Math.min(doc.length, maxEnd) : doc.length;
  if (pos >= limit) return pos;
  const ahead = doc.sliceString(pos, Math.min(limit, pos + 128));
  const tail = ahead.match(/^[A-Za-z0-9_$\u4e00-\u9fa5]+/);
  return tail ? Math.min(limit, pos + tail[0].length) : pos;
}

const SQL_NON_ALIAS_KEYWORDS = new Set([
  'SELECT', 'FROM', 'WHERE', 'JOIN', 'LEFT', 'RIGHT', 'INNER', 'OUTER', 'FULL', 'CROSS',
  'ON', 'AS', 'AND', 'OR', 'NOT', 'IN', 'IS', 'NULL', 'GROUP', 'BY', 'ORDER', 'HAVING',
  'LIMIT', 'OFFSET', 'FETCH', 'FIRST', 'NEXT', 'ROWS', 'ONLY', 'UNION', 'ALL', 'DISTINCT',
  'SET', 'VALUES', 'INTO', 'UPDATE', 'DELETE', 'MERGE', 'INSERT', 'USING', 'WHEN', 'MATCHED',
  'THEN', 'ELSE', 'END', 'CASE', 'BETWEEN', 'LIKE', 'ILIKE', 'EXISTS', 'FOR', 'WITH',
  'WINDOW', 'QUALIFY', 'RETURNING', 'START', 'CONNECT', 'PRIOR', 'ASC', 'DESC', 'NULLS',
  'LAST', 'ANALYZE', 'TABLE', 'TOP', 'OVER', 'PARTITION',
]);

function stripIdentifierQuotes(raw: string): string {
  const s = raw.trim();
  if (
    (s.startsWith('"') && s.endsWith('"')) ||
    (s.startsWith('`') && s.endsWith('`')) ||
    (s.startsWith('[') && s.endsWith(']'))
  ) {
    return s.slice(1, -1);
  }
  return s;
}

function stripSqlCommentsAndLiterals(sql: string): string {
  let out = '';
  let i = 0;
  const len = sql.length;
  while (i < len) {
    const ch = sql[i];
    const next = i + 1 < len ? sql[i + 1] : '';
    if (ch === '-' && next === '-') {
      while (i < len && sql[i] !== '\n') i++;
      out += ' ';
      continue;
    }
    if (ch === '/' && next === '*') {
      i += 2;
      while (i < len && !(sql[i] === '*' && sql[i + 1] === '/')) i++;
      i += 2;
      out += ' ';
      continue;
    }
    if (ch === "'") {
      i++;
      while (i < len) {
        if (sql[i] === "'") {
          if (sql[i + 1] === "'") {
            i += 2;
          } else {
            i++;
            break;
          }
        } else {
          i++;
        }
      }
      out += ' ';
      continue;
    }
    out += ch;
    i++;
  }
  return out;
}

export function isInsideSqlLiteralOrComment(sqlBeforeCursor: string): boolean {
  let i = 0;
  const len = sqlBeforeCursor.length;
  while (i < len) {
    const ch = sqlBeforeCursor[i];
    const next = i + 1 < len ? sqlBeforeCursor[i + 1] : '';
    if (ch === '-' && next === '-') {
      i += 2;
      while (i < len && sqlBeforeCursor[i] !== '\n') i++;
      if (i >= len) return true;
      continue;
    }
    if (ch === '/' && next === '*') {
      i += 2;
      let closed = false;
      while (i < len) {
        if (sqlBeforeCursor[i] === '*' && sqlBeforeCursor[i + 1] === '/') {
          i += 2;
          closed = true;
          break;
        }
        i++;
      }
      if (!closed) return true;
      continue;
    }
    if (ch === "'") {
      i++;
      let closed = false;
      while (i < len) {
        if (sqlBeforeCursor[i] === "'") {
          if (sqlBeforeCursor[i + 1] === "'") {
            i += 2;
          } else {
            i++;
            closed = true;
            break;
          }
        } else {
          i++;
        }
      }
      if (!closed) return true;
      continue;
    }
    i++;
  }
  return false;
}

interface SqlSimpleToken {
  kind: 'ident' | 'punct';
  text: string;
  upper: string;
  quoted: boolean;
}

function tokenizeSqlSimple(cleanedSql: string): SqlSimpleToken[] {
  const tokens: SqlSimpleToken[] = [];
  let i = 0;
  const len = cleanedSql.length;
  while (i < len) {
    const ch = cleanedSql[i];
    if (/\s/.test(ch)) {
      i++;
      continue;
    }
    // Recognize ${targetTable} / ${targetSchema} placeholders as identifier tokens so aliases like `UPDATE ${targetTable} t` are extracted
    if (ch === '$' && cleanedSql[i + 1] === '{') {
      const end = cleanedSql.indexOf('}', i + 2);
      if (end > i) {
        const rawPlaceholder = cleanedSql.slice(i, end + 1);
        const upperPlaceholder = rawPlaceholder.toUpperCase();
        if (upperPlaceholder === '${TARGETTABLE}' || upperPlaceholder === '${TARGETSCHEMA}') {
          tokens.push({ kind: 'ident', text: rawPlaceholder, upper: upperPlaceholder, quoted: false });
        } else {
          tokens.push({ kind: 'punct', text: rawPlaceholder, upper: '', quoted: false });
        }
        i = end + 1;
        continue;
      }
    }
    if (ch === '"' || ch === '`') {
      const q = ch;
      let j = i + 1;
      while (j < len && cleanedSql[j] !== q) j++;
      const text = cleanedSql.slice(i + 1, j);
      tokens.push({ kind: 'ident', text, upper: text.toUpperCase(), quoted: true });
      i = j < len ? j + 1 : j;
      continue;
    }
    if (/[A-Za-z_\u4e00-\u9fa5]/.test(ch)) {
      let j = i + 1;
      while (j < len && /[A-Za-z0-9_$\u4e00-\u9fa5]/.test(cleanedSql[j])) j++;
      const text = cleanedSql.slice(i, j);
      tokens.push({ kind: 'ident', text, upper: text.toUpperCase(), quoted: false });
      i = j;
      continue;
    }
    tokens.push({ kind: 'punct', text: ch, upper: ch, quoted: false });
    i++;
  }
  return tokens;
}

export function extractSqlTableRefs(sql: string): SqlTableRef[] {
  if (!sql || !sql.trim()) return [];
  const cleaned = stripSqlCommentsAndLiterals(sql);
  const tokens = tokenizeSqlSimple(cleaned);
  const refs: SqlTableRef[] = [];
  const seen = new Set<string>();

  const pushRef = (schema: string | undefined, tableName: string, alias: string | undefined) => {
    const cleanTable = stripIdentifierQuotes(tableName);
    if (!cleanTable || SQL_NON_ALIAS_KEYWORDS.has(cleanTable.toUpperCase())) return;
    const cleanSchema = schema ? stripIdentifierQuotes(schema) : undefined;
    const cleanAlias = alias ? stripIdentifierQuotes(alias) : undefined;
    const key = `${(cleanSchema || '').toLowerCase()}::${cleanTable.toLowerCase()}::${(cleanAlias || '').toLowerCase()}`;
    if (seen.has(key)) return;
    seen.add(key);
    refs.push({ schema: cleanSchema, tableName: cleanTable, alias: cleanAlias });
  };

  const parseOneTableRef = (startIdx: number): number => {
    const t0 = tokens[startIdx];
    if (!t0 || t0.kind !== 'ident') return startIdx;
    if (!t0.quoted && SQL_NON_ALIAS_KEYWORDS.has(t0.upper)) return startIdx;

    let idx = startIdx;
    let schema: string | undefined;
    let tableName = t0.text;

    if (
      idx + 2 < tokens.length &&
      tokens[idx + 1].kind === 'punct' &&
      tokens[idx + 1].text === '.' &&
      tokens[idx + 2].kind === 'ident'
    ) {
      schema = t0.text;
      tableName = tokens[idx + 2].text;
      idx += 3;
    } else {
      idx += 1;
    }

    let alias: string | undefined;
    if (idx < tokens.length && tokens[idx].kind === 'ident') {
      if (!tokens[idx].quoted && tokens[idx].upper === 'AS') {
        if (idx + 1 < tokens.length && tokens[idx + 1].kind === 'ident') {
          const nextTok = tokens[idx + 1];
          if (nextTok.quoted || !SQL_NON_ALIAS_KEYWORDS.has(nextTok.upper)) {
            alias = nextTok.text;
            idx += 2;
          }
        }
      } else if (tokens[idx].quoted || !SQL_NON_ALIAS_KEYWORDS.has(tokens[idx].upper)) {
        alias = tokens[idx].text;
        idx += 1;
      }
    }

    pushRef(schema, tableName, alias);
    return idx;
  };

  let i = 0;
  while (i < tokens.length) {
    const tok = tokens[i];
    if (tok.kind === 'ident' && !tok.quoted) {
      const up = tok.upper;
      if (up === 'FROM' || up === 'JOIN' || up === 'UPDATE' || up === 'DELETE' || up === 'INTO' || up === 'USING' || up === 'ANALYZE') {
        let nextIdx = i + 1;
        if (up === 'ANALYZE' && nextIdx < tokens.length && tokens[nextIdx].kind === 'ident' && tokens[nextIdx].upper === 'TABLE') {
          nextIdx++;
        }
        // Skip DELETE FROM so FROM handles it (including multi-table), while supporting Oracle/DM8 `DELETE table_name WHERE ...`
        if (up === 'DELETE' && nextIdx < tokens.length && tokens[nextIdx].kind === 'ident' && !tokens[nextIdx].quoted && tokens[nextIdx].upper === 'FROM') {
          i = nextIdx;
          continue;
        }
        // Skip UPDATE SET inside MERGE
        if (up === 'UPDATE' && nextIdx < tokens.length && tokens[nextIdx].kind === 'ident' && tokens[nextIdx].upper === 'SET') {
          i = nextIdx;
          continue;
        }
        let cur = parseOneTableRef(nextIdx);
        if (up === 'FROM') {
          while (cur < tokens.length && tokens[cur].kind === 'punct' && tokens[cur].text === ',') {
            const afterComma = parseOneTableRef(cur + 1);
            if (afterComma === cur + 1) break;
            cur = afterComma;
          }
        }
        i = Math.max(i + 1, cur);
        continue;
      }
    }
    i++;
  }
  return refs;
}

export function detectSqlCursorContext(
  sqlBeforeCursor: string,
  tableRefs: SqlTableRef[],
  options?: {
    allowDml?: boolean;
    defaultSchema?: string;
    knownTables?: ReadonlyArray<{ tableName: string }>;
  }
): SqlCursorContext | null {
  if (isInsideSqlLiteralOrComment(sqlBeforeCursor)) {
    return null;
  }

  const allowDml = Boolean(options?.allowDml);
  const tableKwRegex = allowDml
    ? /\b(?:FROM|(?:(?:LEFT|RIGHT|INNER|FULL|CROSS)\s+)?(?:OUTER\s+)?JOIN|UPDATE|DELETE(?:\s+FROM)?|INTO|USING|ANALYZE(?:\s+TABLE)?)\s+$/i
    : /\b(?:FROM|(?:(?:LEFT|RIGHT|INNER|FULL|CROSS)\s+)?(?:OUTER\s+)?JOIN)\s+$/i;

  // 1. Dot-qualified context: [schema.]prefix.partial (schema.table.col, alias.col, table.col, or schema.table)
  const dotMatch = sqlBeforeCursor.match(
    /(?:^|[\s(,=<>!+\-*/])(?:(?:"([^"]+)"|`([^`]+)`|([A-Za-z_][A-Za-z0-9_$]*))\.)?(?:"([^"]+)"|`([^`]+)`|([A-Za-z_][A-Za-z0-9_$]*))\.([A-Za-z0-9_$\u4e00-\u9fa5]*)$/
  );
  if (dotMatch) {
    const explicitSchema = dotMatch[1] || dotMatch[2] || dotMatch[3] || undefined;
    const prefix = dotMatch[4] || dotMatch[5] || dotMatch[6];
    const query = dotMatch[7] || '';
    const fromOffset = sqlBeforeCursor.length - query.length;
    const prefixLower = prefix.toLowerCase();

    // Two-segment qualified table column access: e.g. modern.biz_order.col
    if (explicitSchema) {
      return { kind: 'alias_column', prefix, explicitSchema, query, fromOffset };
    }

    // Text immediately before the prefix token
    const matchedStr = dotMatch[0];
    const startsWithSep = matchedStr.length > 0 && /[\s(,=<>!+\-*/]/.test(matchedStr[0]);
    const beforePrefix = sqlBeforeCursor.slice(
      0,
      sqlBeforeCursor.length - matchedStr.length + (startsWithSep ? 1 : 0)
    );

    if (tableKwRegex.test(beforePrefix)) {
      return { kind: 'table', schemaPrefix: prefix, query, fromOffset };
    }
    if (
      tableRefs.some(
        (r) =>
          (r.alias && r.alias.toLowerCase() === prefixLower) ||
          r.tableName.toLowerCase() === prefixLower
      )
    ) {
      return { kind: 'alias_column', prefix, query, fromOffset };
    }
    if (options?.knownTables?.some((t) => t.tableName.toLowerCase() === prefixLower)) {
      return { kind: 'alias_column', prefix, query, fromOffset };
    }
    if (options?.defaultSchema && options.defaultSchema.toLowerCase() === prefixLower) {
      return { kind: 'table', schemaPrefix: prefix, query, fromOffset };
    }
    return { kind: 'alias_column', prefix, query, fromOffset };
  }

  // 2. Trailing partial word (ASCII identifier or Chinese comment search)
  const wordMatch = sqlBeforeCursor.match(/([A-Za-z0-9_$\u4e00-\u9fa5]*)$/);
  const query = wordMatch ? wordMatch[1] : '';
  const fromOffset = sqlBeforeCursor.length - query.length;
  const beforeWord = sqlBeforeCursor.slice(0, fromOffset);

  // 2a. Table context right after FROM / JOIN / UPDATE / INTO / USING / ANALYZE
  if (tableKwRegex.test(beforeWord)) {
    return {
      kind: 'table',
      query,
      fromOffset,
      afterSpace: query.length === 0 && /\s$/.test(beforeWord),
    };
  }
  // Comma inside FROM table list: FROM t1 a, |
  if (/,\s*$/.test(beforeWord)) {
    const cleanedBefore = stripSqlCommentsAndLiterals(beforeWord);
    const clauseMatches = cleanedBefore.match(/\b(SELECT|FROM|WHERE|SET|ON|GROUP\s+BY|ORDER\s+BY|HAVING|VALUES|JOIN)\b/gi);
    const lastClause = clauseMatches && clauseMatches.length > 0 ? clauseMatches[clauseMatches.length - 1].toUpperCase() : '';
    if (lastClause === 'FROM') {
      return {
        kind: 'table',
        query,
        fromOffset,
        afterSpace: query.length === 0 && /\s$/.test(beforeWord),
      };
    }
  }

  // 2b. Column context right after SELECT / WHERE / AND / OR / ON / SET / ORDER BY / GROUP BY / HAVING / , / operator
  const colKwRegex = allowDml
    ? /\b(?:SELECT(?:\s+DISTINCT|\s+ALL)?|WHERE|AND|OR|NOT|ON|HAVING|SET|WHEN|THEN|ELSE|CASE|(?:ORDER|GROUP|PARTITION)\s+BY)\s+$/i
    : /\b(?:SELECT(?:\s+DISTINCT|\s+ALL)?|WHERE|AND|OR|NOT|ON|HAVING|WHEN|THEN|ELSE|CASE|(?:ORDER|GROUP|PARTITION)\s+BY)\s+$/i;
  if (colKwRegex.test(beforeWord) || /[,\(=<>!+\-*/]\s*$/.test(beforeWord)) {
    return {
      kind: 'column',
      query,
      fromOffset,
      afterTrigger: query.length === 0 && (/\s$/.test(beforeWord) || /[,\(=<>!+\-*/]$/.test(beforeWord.trimEnd())),
    };
  }

  return { kind: 'general', query, fromOffset };
}

// ==================== Target Table Column Cache & In-Flight Deduplication ====================
type TargetColLoader = (tableName: string, schema?: string) => Promise<ExprSourceColumn[]>;

interface TargetColCacheStore {
  entries: Map<string, { cols: ExprSourceColumn[]; expiresAt: number }>;
  inFlight: Map<string, Promise<ExprSourceColumn[]>>;
}

const targetColCacheMap = new WeakMap<TargetColLoader, TargetColCacheStore>();
const TARGET_COL_CACHE_TTL_MS = 60_000;
const TARGET_COL_ERROR_TTL_MS = 5_000;
const TARGET_COL_CACHE_MAX = 120;

function getLoaderStore(loader: TargetColLoader): TargetColCacheStore {
  let store = targetColCacheMap.get(loader);
  if (!store) {
    store = { entries: new Map(), inFlight: new Map() };
    targetColCacheMap.set(loader, store);
  }
  return store;
}

function makeTargetColKey(tableName: string, schema?: string): string {
  return `${(schema || '').trim().toLowerCase()}::${tableName.trim().toLowerCase()}`;
}

function getCachedTargetColumnsSync(
  loader: TargetColLoader | undefined,
  tableName: string,
  schema: string | undefined,
  defaultSchema: string | undefined
): ExprSourceColumn[] | undefined {
  if (!loader) return undefined;
  const store = targetColCacheMap.get(loader);
  if (!store) return undefined;
  const effSchema = schema || defaultSchema;
  const key = makeTargetColKey(tableName, effSchema);
  const hit = store.entries.get(key);
  if (!hit) return undefined;
  if (Date.now() > hit.expiresAt) {
    store.entries.delete(key);
    return undefined;
  }
  return hit.cols;
}

async function loadTargetColumnsCached(
  loader: TargetColLoader | undefined,
  tableName: string,
  schema: string | undefined,
  defaultSchema: string | undefined
): Promise<ExprSourceColumn[]> {
  if (!loader || !tableName.trim()) return [];
  const effSchema = schema || defaultSchema;
  const syncHit = getCachedTargetColumnsSync(loader, tableName, effSchema, defaultSchema);
  if (syncHit !== undefined) return syncHit;

  const store = getLoaderStore(loader);
  const key = makeTargetColKey(tableName, effSchema);
  const existing = store.inFlight.get(key);
  if (existing) return existing;

  const putEntry = (cols: ExprSourceColumn[], ttlMs: number) => {
    if (store.entries.size >= TARGET_COL_CACHE_MAX) {
      const firstKey = store.entries.keys().next().value;
      if (firstKey !== undefined) store.entries.delete(firstKey);
    }
    store.entries.set(key, { cols, expiresAt: Date.now() + ttlMs });
  };

  const promise = Promise.resolve()
    .then(() => loader(tableName, effSchema))
    .then((cols) => {
      const list = Array.isArray(cols) ? cols : [];
      // Avoid caching transient empty fallback responses for a full 60s
      putEntry(list, list.length > 0 ? TARGET_COL_CACHE_TTL_MS : TARGET_COL_ERROR_TTL_MS);
      return list;
    })
    .catch(() => {
      // Short negative cache (5s) so transient network glitches do not lock out completions for 60s
      putEntry([], TARGET_COL_ERROR_TTL_MS);
      return [];
    })
    .finally(() => {
      store.inFlight.delete(key);
    });

  store.inFlight.set(key, promise);
  return promise;
}

function resolveCanonicalTable(
  rawTable: string,
  explicitSchema: string | undefined,
  knownTables: ExprTableOption[] | undefined,
  defaultSchema: string | undefined
): { tableName: string; schema?: string } | null {
  let cleanTable = stripIdentifierQuotes(rawTable);
  let schema = explicitSchema ? stripIdentifierQuotes(explicitSchema) : undefined;
  if (cleanTable.includes('.')) {
    const parts = cleanTable.split('.');
    schema = stripIdentifierQuotes(parts[0]);
    cleanTable = stripIdentifierQuotes(parts.slice(1).join('.'));
  }
  if (!cleanTable) return null;

  const tables = knownTables || [];
  if (tables.length > 0) {
    const lower = cleanTable.toLowerCase();
    const matched = tables.find((t) => {
      const tLower = t.tableName.toLowerCase();
      if (tLower === lower) return true;
      const dotIdx = tLower.indexOf('.');
      return dotIdx >= 0 && tLower.slice(dotIdx + 1) === lower;
    });
    if (matched) {
      return { tableName: matched.tableName, schema: schema || defaultSchema };
    }
    // Allow explicit cross-schema table lookup even if not in default table list
    if (schema && (!defaultSchema || schema.toLowerCase() !== defaultSchema.toLowerCase())) {
      if (/^[A-Za-z_][A-Za-z0-9_$]*$/.test(cleanTable)) {
        return { tableName: cleanTable, schema };
      }
    }
    return null;
  }

  if (/^[A-Za-z_][A-Za-z0-9_$]*$/.test(cleanTable) && cleanTable.length >= 2) {
    return { tableName: cleanTable, schema: schema || defaultSchema };
  }
  return null;
}

function resolveCanonicalTargetTable(
  rawTable: string,
  explicitSchema: string | undefined,
  data: ExpressionCompletionContextData
): { tableName: string; schema?: string } | null {
  return resolveCanonicalTable(rawTable, explicitSchema, data.targetTables, data.targetSchema);
}

// ==================== Aviator Function Call & String Context Scanner ====================
interface AviatorCallArgCapture {
  inString: true;
  quote: "'" | '"';
  contentStart: number;
  contentEnd: number;
  beforeInString: string;
  fullString: string;
  call: {
    fnName: string;
    argIndex: number;
    args: Array<{ stringValue?: string }>;
  } | null;
}

type AviatorStringScanResult = AviatorCallArgCapture | { inString: false };

function scanAviatorStringContext(docText: string, pos: number): AviatorStringScanResult {
  const stack: Array<{ fnName: string | null; argIndex: number; args: Array<{ stringValue?: string }> }> = [];
  let inQuote: "'" | '"' | null = null;
  let strContentStart = -1;
  let strBuf = '';
  let captured: {
    quote: "'" | '"';
    contentStart: number;
    beforeInString: string;
    call: { fnName: string; argIndex: number; args: Array<{ stringValue?: string }> } | null;
  } | null = null;

  const snapshotCall = () => {
    if (stack.length === 0) return null;
    const top = stack[stack.length - 1];
    if (!top.fnName) return null;
    return {
      fnName: top.fnName,
      argIndex: top.argIndex,
      args: top.args.map((a) => ({ stringValue: a.stringValue })),
    };
  };

  const len = docText.length;
  for (let i = 0; i < len; i++) {
    const ch = docText[i];

    if (inQuote !== null) {
      if (i === pos && !captured) {
        captured = {
          quote: inQuote,
          contentStart: strContentStart,
          beforeInString: docText.slice(strContentStart, pos),
          call: snapshotCall(),
        };
      }
      if (ch === '\\' && i + 1 < len) {
        if (i + 1 === pos && !captured) {
          captured = {
            quote: inQuote,
            contentStart: strContentStart,
            beforeInString: docText.slice(strContentStart, pos),
            call: snapshotCall(),
          };
        }
        strBuf += docText[i + 1];
        i++;
        continue;
      }
      if (ch === inQuote) {
        if (stack.length > 0) {
          const top = stack[stack.length - 1];
          if (top.args[top.argIndex] && top.args[top.argIndex].stringValue === undefined) {
            top.args[top.argIndex].stringValue = strBuf;
          }
        }
        if (captured) {
          return {
            inString: true,
            quote: captured.quote,
            contentStart: captured.contentStart,
            contentEnd: i,
            beforeInString: captured.beforeInString,
            fullString: docText.slice(captured.contentStart, i),
            call: captured.call,
          };
        }
        inQuote = null;
        strContentStart = -1;
        strBuf = '';
        if (i >= pos) {
          return { inString: false };
        }
        continue;
      }
      strBuf += ch;
      continue;
    }

    // Outside string
    if (i >= pos) {
      return { inString: false };
    }

    if (ch === "'" || ch === '"') {
      inQuote = ch;
      strContentStart = i + 1;
      strBuf = '';
      continue;
    }

    if (ch === '(') {
      // Find identifier immediately before '('
      let j = i - 1;
      while (j >= 0 && /\s/.test(docText[j])) j--;
      const endIdent = j + 1;
      while (j >= 0 && /[A-Za-z0-9_.$]/.test(docText[j])) j--;
      const fnName = docText.slice(j + 1, endIdent);
      stack.push({
        fnName: fnName && /^[A-Za-z_$][A-Za-z0-9_.$]*$/.test(fnName) ? fnName : null,
        argIndex: 0,
        args: [{}],
      });
      continue;
    }

    if (ch === ',') {
      if (stack.length > 0) {
        const top = stack[stack.length - 1];
        top.argIndex++;
        top.args.push({});
      }
      continue;
    }

    if (ch === ')') {
      if (stack.length > 0) {
        stack.pop();
      }
      continue;
    }
  }

  // Reached EOF while still inside an unclosed string
  if (inQuote !== null) {
    if (!captured && pos >= strContentStart) {
      captured = {
        quote: inQuote,
        contentStart: strContentStart,
        beforeInString: docText.slice(strContentStart, pos),
        call: snapshotCall(),
      };
    }
    if (captured) {
      return {
        inString: true,
        quote: captured.quote,
        contentStart: captured.contentStart,
        contentEnd: len,
        beforeInString: captured.beforeInString,
        fullString: docText.slice(captured.contentStart, len),
        call: captured.call,
      };
    }
  }

  return { inString: false };
}

// ==================== Read-only SQL Keywords for targetRow / targetSql / sourceRow / sourceSql ====================
const TARGET_SQL_KEYWORDS: Array<{ label: string; detail: string; desc: string }> = [
  { label: 'SELECT', detail: 'SQL 关键字', desc: '指定查询返回的列列表。' },
  { label: 'FROM', detail: 'SQL 关键字', desc: '指定查询的目标库数据表。' },
  { label: 'WHERE', detail: 'SQL 关键字', desc: '过滤条件，支持使用 ? 绑定老库源字段参数。' },
  { label: 'AND', detail: 'SQL 关键字', desc: '逻辑与条件组合。' },
  { label: 'OR', detail: 'SQL 关键字', desc: '逻辑或条件组合。' },
  { label: 'ORDER BY', detail: 'SQL 关键字', desc: '按列排序，targetRow / targetSql 自动取排序后的首行。' },
  { label: 'DESC', detail: 'SQL 关键字', desc: '降序排列（常用于取最新一条记录）。' },
  { label: 'ASC', detail: 'SQL 关键字', desc: '升序排列。' },
  { label: 'JOIN', detail: 'SQL 关键字', desc: '内连接另一张目标库表。' },
  { label: 'LEFT JOIN', detail: 'SQL 关键字', desc: '左外连接另一张目标库表。' },
  { label: 'ON', detail: 'SQL 关键字', desc: '指定 JOIN 关联条件。' },
  { label: 'GROUP BY', detail: 'SQL 关键字', desc: '按列分组聚合。' },
  { label: 'HAVING', detail: 'SQL 关键字', desc: '分组后聚合条件过滤。' },
  { label: 'LIMIT', detail: 'SQL 关键字', desc: '限制返回行数（MySQL / PG / openGauss / DM）。' },
  { label: 'FETCH FIRST', detail: 'SQL 关键字', desc: '标准 SQL 限制返回行数（Oracle / DB2 / PG / DM）。' },
  { label: 'IS NULL', detail: 'SQL 关键字', desc: '判断列值为空。' },
  { label: 'IS NOT NULL', detail: 'SQL 关键字', desc: '判断列值非空。' },
  { label: 'IN', detail: 'SQL 关键字', desc: '枚举集合包含判断。' },
  { label: 'DISTINCT', detail: 'SQL 关键字', desc: '去重查询结果。' },
  { label: 'AS', detail: 'SQL 关键字', desc: '为列或表指定别名。' },
];

const SOURCE_SQL_KEYWORD_DESC_OVERRIDES: Record<string, string> = {
  FROM: '指定查询的老库 / 源库数据表。',
  'ORDER BY': '按列排序，sourceRow / sourceSql 自动取排序后的首行。',
  JOIN: '内连接另一张老库 / 源库数据表。',
  'LEFT JOIN': '左外连接另一张老库 / 源库数据表。',
};

function getSqlKeywordsForSide(dbSide: 'target' | 'source') {
  if (dbSide !== 'source') return TARGET_SQL_KEYWORDS;
  return TARGET_SQL_KEYWORDS.map((kw) =>
    SOURCE_SQL_KEYWORD_DESC_OVERRIDES[kw.label]
      ? { ...kw, desc: SOURCE_SQL_KEYWORD_DESC_OVERRIDES[kw.label] }
      : kw
  );
}

const TARGET_SQL_SECTIONS: Record<'table' | 'alias' | 'column' | 'keyword', CompletionSection> = {
  alias: { name: 'SQL 表别名', rank: 1 },
  column: { name: '目标表列', rank: 2 },
  table: { name: '目标库表', rank: 3 },
  keyword: { name: 'SQL 关键字', rank: 4 },
};

const SOURCE_SQL_SECTIONS: Record<'table' | 'alias' | 'column' | 'keyword', CompletionSection> = {
  alias: { name: 'SQL 表别名', rank: 1 },
  column: { name: '源库表列', rank: 2 },
  table: { name: '源库表（老库）', rank: 3 },
  keyword: { name: 'SQL 关键字', rank: 4 },
};

function buildTargetColumnCompletion(
  col: ExprSourceColumn,
  tableLabel?: string,
  section?: CompletionSection,
  boost = 0,
  overrideLabel?: string,
  extraInfo?: string,
  dbSide: 'target' | 'source' = 'target'
): Completion {
  const label = overrideLabel || col.name;
  const typeText = formatColumnType(col);
  const sideLabel = dbSide === 'source' ? '源库' : '目标';
  const detailParts: string[] = [];
  if (typeText) detailParts.push(typeText);
  if (col.primaryKey) detailParts.push('PK');
  if (col.comment) detailParts.push(col.comment);
  if (!col.comment && tableLabel) detailParts.push(tableLabel);

  const infoLines: string[] = [];
  if (tableLabel) infoLines.push(`所属${sideLabel}表：${tableLabel}`);
  if (col.comment) infoLines.push(`注释：${col.comment}`);
  if (typeText) infoLines.push(`类型：${typeText}${col.nullable === false ? ' · NOT NULL' : ''}`);
  if (extraInfo) infoLines.push(extraInfo);

  return {
    label,
    type: 'property',
    detail: detailParts.join(' · ') || `${sideLabel}表列`,
    section,
    boost,
    info: buildInfoNode(label, col.primaryKey ? `PK · ${sideLabel}列` : `${sideLabel}列`, infoLines.join('\n')),
  };
}

function buildTargetTableCompletion(
  tbl: ExprTableOption,
  boost: number,
  section?: CompletionSection,
  dbSide: 'target' | 'source' = 'target'
): Completion {
  const sideText = dbSide === 'source' ? '源库表' : '目标库表';
  return {
    label: tbl.tableName,
    type: 'class',
    detail: tbl.comment ? `${tbl.comment} · ${sideText}` : sideText,
    section,
    boost,
    info: buildInfoNode(
      tbl.tableName,
      sideText,
      tbl.comment || (dbSide === 'source' ? '老库 / 源库数据表' : '新库 / 目标库数据表')
    ),
  };
}

// ==================== targetRow / sourceRow SELECT Projection Parser (for $ctx.xxx. completion) ====================
export interface SelectProjectionItem {
  wildcard?: boolean;
  tableAlias?: string;
  outputName?: string;
  sourceCol?: string;
}

function extractRowLookupSql(expr: string): { kind: 'target' | 'source'; sql: string } | null {
  if (!expr) return null;
  const m = /\b(targetRow|sourceRow)\s*\(\s*(['"])/.exec(expr);
  if (!m || m.index === undefined) return null;
  const kind: 'target' | 'source' = m[1] === 'sourceRow' ? 'source' : 'target';
  const quote = m[2];
  let i = m.index + m[0].length;
  let out = '';
  while (i < expr.length) {
    const ch = expr[i];
    if (ch === '\\' && i + 1 < expr.length) {
      out += expr[i + 1];
      i += 2;
      continue;
    }
    if (ch === quote) {
      return { kind, sql: out };
    }
    out += ch;
    i++;
  }
  return out ? { kind, sql: out } : null;
}

export function extractSelectProjections(sql: string): SelectProjectionItem[] {
  const cleaned = stripSqlCommentsAndLiterals(sql);
  // Find the top-level (depth 0) SELECT clause so WITH CTEs like `WITH cte AS (SELECT ...) SELECT a, b FROM cte` resolve the outer projection.
  let start = -1;
  let scanDepth = 0;
  for (let i = 0; i < cleaned.length; i++) {
    const ch = cleaned[i];
    if (ch === '(') {
      scanDepth++;
    } else if (ch === ')') {
      scanDepth = Math.max(0, scanDepth - 1);
    } else if (scanDepth === 0) {
      const prevOk = i === 0 || /[\s);]/.test(cleaned[i - 1]);
      if (prevOk) {
        const m = /^SELECT\b(?:\s+(?:DISTINCT|ALL))?(?:\s+TOP\s+\d+)?\s+/i.exec(cleaned.slice(i));
        if (m) {
          start = i + m[0].length;
          break;
        }
      }
    }
  }
  if (start < 0) return [];

  // Locate top-level FROM (depth 0)
  let depth = 0;
  let fromPos = -1;
  for (let i = start; i < cleaned.length; i++) {
    const ch = cleaned[i];
    if (ch === '(') {
      depth++;
    } else if (ch === ')') {
      depth = Math.max(0, depth - 1);
    } else if (depth === 0) {
      const rest = cleaned.slice(i);
      if (/^FROM\b/i.test(rest) && (i === start || /[\s)]/.test(cleaned[i - 1]))) {
        fromPos = i;
        break;
      }
    }
  }
  if (fromPos <= start) return [];

  const projectionStr = cleaned.slice(start, fromPos);
  // Split by top-level commas
  const parts: string[] = [];
  let segStart = 0;
  depth = 0;
  for (let i = 0; i < projectionStr.length; i++) {
    const ch = projectionStr[i];
    if (ch === '(') depth++;
    else if (ch === ')') depth = Math.max(0, depth - 1);
    else if (ch === ',' && depth === 0) {
      parts.push(projectionStr.slice(segStart, i).trim());
      segStart = i + 1;
    }
  }
  const tail = projectionStr.slice(segStart).trim();
  if (tail) parts.push(tail);

  const items: SelectProjectionItem[] = [];
  for (const rawPart of parts) {
    if (!rawPart) continue;
    if (rawPart === '*') {
      items.push({ wildcard: true });
      continue;
    }
    const aliasStar = rawPart.match(/^(?:"([^"]+)"|`([^`]+)`|([A-Za-z_\u4e00-\u9fa5][A-Za-z0-9_$\u4e00-\u9fa5]*))\.\*$/);
    if (aliasStar) {
      items.push({ wildcard: true, tableAlias: aliasStar[1] || aliasStar[2] || aliasStar[3] });
      continue;
    }

    // Explicit AS alias
    const asMatch = rawPart.match(
      /^([\s\S]+?)\s+\bAS\s+(?:"([^"]+)"|`([^`]+)`|([A-Za-z_\u4e00-\u9fa5][A-Za-z0-9_$\u4e00-\u9fa5]*))$/i
    );
    if (asMatch) {
      const lhs = asMatch[1].trim();
      const alias = asMatch[2] || asMatch[3] || asMatch[4];
      const simpleCol = lhs.match(
        /^(?:(?:"([^"]+)"|`([^`]+)`|([A-Za-z_\u4e00-\u9fa5][A-Za-z0-9_$\u4e00-\u9fa5]*))\.)?(?:"([^"]+)"|`([^`]+)`|([A-Za-z_\u4e00-\u9fa5][A-Za-z0-9_$\u4e00-\u9fa5]*))$/
      );
      items.push({
        outputName: alias,
        tableAlias: simpleCol ? simpleCol[1] || simpleCol[2] || simpleCol[3] : undefined,
        sourceCol: simpleCol ? simpleCol[4] || simpleCol[5] || simpleCol[6] : undefined,
      });
      continue;
    }

    // Simple column reference without alias: [tbl.]col
    const bareCol = rawPart.match(
      /^(?:(?:"([^"]+)"|`([^`]+)`|([A-Za-z_\u4e00-\u9fa5][A-Za-z0-9_$\u4e00-\u9fa5]*))\.)?(?:"([^"]+)"|`([^`]+)`|([A-Za-z_\u4e00-\u9fa5][A-Za-z0-9_$\u4e00-\u9fa5]*))$/
    );
    if (bareCol) {
      const colName = bareCol[4] || bareCol[5] || bareCol[6];
      items.push({
        outputName: colName,
        tableAlias: bareCol[1] || bareCol[2] || bareCol[3],
        sourceCol: colName,
      });
      continue;
    }

    // Implicit alias (space separated at end): expr alias
    const implicitAlias = rawPart.match(
      /^([\s\S]+?)\s+(?:"([^"]+)"|`([^`]+)`|([A-Za-z_\u4e00-\u9fa5][A-Za-z0-9_$\u4e00-\u9fa5]*))$/
    );
    if (implicitAlias) {
      const lhs = implicitAlias[1].trim();
      const alias = implicitAlias[2] || implicitAlias[3] || implicitAlias[4];
      if (!SQL_NON_ALIAS_KEYWORDS.has(alias.toUpperCase())) {
        const simpleCol = lhs.match(
          /^(?:(?:"([^"]+)"|`([^`]+)`|([A-Za-z_\u4e00-\u9fa5][A-Za-z0-9_$\u4e00-\u9fa5]*))\.)?(?:"([^"]+)"|`([^`]+)`|([A-Za-z_\u4e00-\u9fa5][A-Za-z0-9_$\u4e00-\u9fa5]*))$/
        );
        items.push({
          outputName: alias,
          tableAlias: simpleCol ? simpleCol[1] || simpleCol[2] || simpleCol[3] : undefined,
          sourceCol: simpleCol ? simpleCol[4] || simpleCol[5] || simpleCol[6] : undefined,
        });
      }
    }
  }
  return items;
}

// ==================== Async Completion Builders ====================
async function completeLookupSqlArg(
  context: CompletionContext,
  data: ExpressionCompletionContextData,
  capture: AviatorCallArgCapture,
  dbSide: 'target' | 'source'
): Promise<CompletionResult | null> {
  const knownTables = dbSide === 'source' ? data.sourceTables : data.targetTables;
  const defaultSchema = dbSide === 'source' ? data.sourceSchema : data.targetSchema;
  const colLoader = dbSide === 'source' ? data.loadSourceTableColumns : data.loadTargetTableColumns;
  const sections = dbSide === 'source' ? SOURCE_SQL_SECTIONS : TARGET_SQL_SECTIONS;
  const sideName = dbSide === 'source' ? '源库（老库）' : '目标库';

  const tableRefs = extractSqlTableRefs(capture.fullString);
  const sqlCtx = detectSqlCursorContext(capture.beforeInString, tableRefs, {
    allowDml: false,
    defaultSchema,
    knownTables,
  });
  if (!sqlCtx) return null;

  const from = capture.contentStart + sqlCtx.fromOffset;
  const query = sqlCtx.query;

  // 1. Table name context: FROM / JOIN / SCHEMA.
  if (sqlCtx.kind === 'table') {
    if (!query && !context.explicit && !sqlCtx.afterSpace && !sqlCtx.schemaPrefix) {
      return null;
    }
    const tables = knownTables || [];
    const scored: Array<{ comp: Completion; score: number }> = [];
    for (let i = 0; i < tables.length; i++) {
      const tbl = tables[i];
      const sc = matchScore(query, tbl.tableName, tbl.comment);
      if (sc === null) continue;
      scored.push({
        score: sc + 100,
        comp: buildTargetTableCompletion(tbl, 0, query ? undefined : sections.table, dbSide),
      });
    }
    if (scored.length === 0) return null;
    scored.sort((a, b) => b.score - a.score || a.comp.label.localeCompare(b.comp.label));
    const cap = Math.min(scored.length, ACTIVE_QUERY_LIMIT);
    return {
      from,
      to: computeWordEndTo(context.state.doc, context.pos, capture.contentEnd),
      options: scored.slice(0, cap).map((s, idx) => ({ ...s.comp, boost: cap - idx })),
      filter: false,
    };
  }

  // Helper to resolve and concurrently fetch columns for a list of SqlTableRef
  const loadRefsColumns = async (refsToLoad: SqlTableRef[]) => {
    const resolved: Array<{ ref: SqlTableRef; canonical: { tableName: string; schema?: string } }> = [];
    for (const ref of refsToLoad) {
      const canonical = resolveCanonicalTable(ref.tableName, ref.schema, knownTables, defaultSchema);
      if (canonical) resolved.push({ ref, canonical });
    }
    if (resolved.length === 0 || !colLoader) return [];
    const results = await Promise.all(
      resolved.map(async ({ ref, canonical }) => {
        const cols = await loadTargetColumnsCached(
          colLoader,
          canonical.tableName,
          canonical.schema,
          defaultSchema
        );
        return { ref, canonical, cols };
      })
    );
    return results;
  };

  // 2. Alias/table dot column context: r. | LON_RATING_INFO. | schema.table.
  if (sqlCtx.kind === 'alias_column') {
    const prefixLower = sqlCtx.prefix.toLowerCase();
    const explicitSchemaLower = sqlCtx.explicitSchema?.toLowerCase();
    let matchingRefs = tableRefs.filter((r) => {
      if (explicitSchemaLower) {
        const schemaMatches = !r.schema || r.schema.toLowerCase() === explicitSchemaLower;
        return schemaMatches && r.tableName.toLowerCase() === prefixLower;
      }
      return (
        (r.alias && r.alias.toLowerCase() === prefixLower) ||
        r.tableName.toLowerCase() === prefixLower
      );
    });
    if (matchingRefs.length === 0) {
      // Prefix might be a known table (or explicit schema.table) not yet in FROM
      const direct = resolveCanonicalTable(sqlCtx.prefix, sqlCtx.explicitSchema, knownTables, defaultSchema);
      if (direct) {
        matchingRefs = [{ tableName: direct.tableName, schema: direct.schema }];
      }
    } else if (sqlCtx.explicitSchema) {
      matchingRefs = matchingRefs.map((r) => ({ ...r, schema: r.schema || sqlCtx.explicitSchema }));
    }
    const loaded = await loadRefsColumns(matchingRefs);
    if (context.aborted) return null;

    const scored: Array<{ comp: Completion; score: number }> = [];
    const seenCols = new Set<string>();
    for (const { ref, cols } of loaded) {
      const tableLabel = ref.alias ? `${ref.tableName} (${ref.alias})` : ref.tableName;
      for (let i = 0; i < cols.length; i++) {
        const col = cols[i];
        const key = col.name.toLowerCase();
        if (seenCols.has(key)) continue;
        const sc = matchScore(query, col.name, col.comment);
        if (sc === null) continue;
        seenCols.add(key);
        scored.push({
          score: sc + 100 + (col.primaryKey ? 5 : 0),
          comp: buildTargetColumnCompletion(col, tableLabel, undefined, 0, undefined, undefined, dbSide),
        });
      }
    }
    if (scored.length === 0) return null;
    scored.sort((a, b) => b.score - a.score || a.comp.label.localeCompare(b.comp.label));
    const cap = Math.min(scored.length, ACTIVE_QUERY_LIMIT);
    return {
      from,
      to: computeWordEndTo(context.state.doc, context.pos, capture.contentEnd),
      options: scored.slice(0, cap).map((s, idx) => ({ ...s.comp, boost: cap - idx })),
      filter: false,
    };
  }

  // 3. Column context or general SQL clause context
  const isColumnCtx = sqlCtx.kind === 'column';
  if (!query && !context.explicit && !(isColumnCtx && sqlCtx.afterTrigger && tableRefs.length > 0)) {
    return null;
  }

  const loaded = tableRefs.length > 0 ? await loadRefsColumns(tableRefs) : [];
  if (context.aborted) return null;

  const scored: Array<{ comp: Completion; score: number }> = [];
  const seenCols = new Set<string>();
  const useSections = !query;

  // 3a. Table aliases (e.g. r -> r.)
  for (const ref of tableRefs) {
    if (!ref.alias) continue;
    const sc = matchScore(query, ref.alias, ref.tableName);
    if (sc === null) continue;
    scored.push({
      score: sc + (isColumnCtx ? 115 : 65),
      comp: {
        label: ref.alias,
        type: 'namespace',
        detail: `${ref.tableName} 别名（输入 . 选列）`,
        section: useSections ? sections.alias : undefined,
        apply: applyTemplate(`${ref.alias}.|`, true),
        info: buildInfoNode(ref.alias, 'SQL 表别名', `指向${sideName}表 ${ref.tableName}，选中后自动弹出该表所有列。`),
      },
    });
  }

  // 3b. Columns of referenced tables
  for (const { ref, cols } of loaded) {
    const tableLabel = ref.alias ? `${ref.tableName} (${ref.alias})` : ref.tableName;
    for (let i = 0; i < cols.length; i++) {
      const col = cols[i];
      const key = `${(ref.alias || ref.tableName).toLowerCase()}::${col.name.toLowerCase()}`;
      if (seenCols.has(key)) continue;
      const sc = matchScore(query, col.name, col.comment);
      if (sc === null) continue;
      seenCols.add(key);
      scored.push({
        score: sc + (isColumnCtx ? 100 : 50) + (col.primaryKey ? 5 : 0),
        comp: buildTargetColumnCompletion(
          col,
          tableLabel,
          useSections ? sections.column : undefined,
          0,
          undefined,
          undefined,
          dbSide
        ),
      });
    }
  }

  // 3c. SQL keywords (strictly lower weight than columns & tables in column context)
  for (const kw of getSqlKeywordsForSide(dbSide)) {
    const sc = matchScore(query, kw.label, kw.desc);
    if (sc === null) continue;
    scored.push({
      score: sc + (isColumnCtx ? 20 : 60),
      comp: {
        label: kw.label,
        type: 'keyword',
        detail: kw.detail,
        section: useSections ? sections.keyword : undefined,
        info: buildInfoNode(kw.label, 'SQL 关键字', kw.desc),
      },
    });
  }

  if (scored.length === 0) return null;
  scored.sort((a, b) => b.score - a.score || a.comp.label.localeCompare(b.comp.label));
  const cap = Math.min(scored.length, ACTIVE_QUERY_LIMIT);
  return {
    from,
    to: computeWordEndTo(context.state.doc, context.pos, capture.contentEnd),
    options: scored.slice(0, cap).map((s, idx) => ({ ...s.comp, boost: cap - idx })),
    filter: false,
  };
}

async function completeDbLookupColumnArg(
  context: CompletionContext,
  data: ExpressionCompletionContextData,
  capture: AviatorCallArgCapture,
  argRole: '匹配列名' | '返回列名'
): Promise<CompletionResult | null> {
  const rawTable = capture.call?.args[0]?.stringValue;
  if (!rawTable || !data.loadTargetTableColumns) return null;
  const canonical = resolveCanonicalTargetTable(rawTable, undefined, data);
  if (!canonical) return null;

  const cols = await loadTargetColumnsCached(
    data.loadTargetTableColumns,
    canonical.tableName,
    canonical.schema,
    data.targetSchema
  );
  if (context.aborted || cols.length === 0) return null;

  const q = capture.beforeInString;
  const from = capture.contentStart;
  const scored: Array<{ comp: Completion; score: number }> = [];
  for (let i = 0; i < cols.length; i++) {
    const col = cols[i];
    const sc = matchScore(q, col.name, col.comment);
    if (sc === null) continue;
    scored.push({
      score: sc + (col.primaryKey ? 15 : 0),
      comp: buildTargetColumnCompletion(
        col,
        canonical.tableName,
        undefined,
        0,
        undefined,
        `dbLookup 参数：${argRole}`
      ),
    });
  }
  if (scored.length === 0) return null;
  scored.sort((a, b) => b.score - a.score || a.comp.label.localeCompare(b.comp.label));
  const cap = Math.min(scored.length, ACTIVE_QUERY_LIMIT);
  return {
    from,
    to: computeWordEndTo(context.state.doc, context.pos, capture.contentEnd),
    options: scored.slice(0, cap).map((s, idx) => ({ ...s.comp, boost: cap - idx })),
    filter: false,
  };
}

async function completeCtxVarProperty(
  context: CompletionContext,
  data: ExpressionCompletionContextData,
  varName: string,
  memberQ: string
): Promise<CompletionResult | null> {
  const vars = data.contextVars || [];
  const varLower = varName.toLowerCase();
  const cv =
    vars.find((v) => v.name?.trim() === varName) ||
    vars.find((v) => v.name?.trim().toLowerCase() === varLower);
  if (!cv || !cv.expr) return null;

  const rowLookup = extractRowLookupSql(cv.expr);
  if (!rowLookup) return null;
  const { kind: dbSide, sql } = rowLookup;
  const fnTag = dbSide === 'source' ? 'sourceRow' : 'targetRow';
  const knownTables = dbSide === 'source' ? data.sourceTables : data.targetTables;
  const defaultSchema = dbSide === 'source' ? data.sourceSchema : data.targetSchema;
  const colLoader = dbSide === 'source' ? data.loadSourceTableColumns : data.loadTargetTableColumns;

  const projections = extractSelectProjections(sql);
  const tableRefs = extractSqlTableRefs(sql);
  if (projections.length === 0 && tableRefs.length === 0) return null;

  // Load table column metadata for wildcard expansion & comment/type enrichment
  const tableColsByAlias = new Map<string, { tableName: string; cols: ExprSourceColumn[] }>();
  const allLoadedTables: Array<{ ref: SqlTableRef; cols: ExprSourceColumn[] }> = [];
  const colMetaByName = new Map<string, { col: ExprSourceColumn; tableName: string }>();

  if (tableRefs.length > 0 && colLoader) {
    const resolved = tableRefs
      .map((ref) => ({ ref, canonical: resolveCanonicalTable(ref.tableName, ref.schema, knownTables, defaultSchema) }))
      .filter((x): x is { ref: SqlTableRef; canonical: { tableName: string; schema?: string } } => x.canonical !== null);

    if (resolved.length > 0) {
      const loaded = await Promise.all(
        resolved.map(async ({ ref, canonical }) => {
          const cols = await loadTargetColumnsCached(
            colLoader,
            canonical.tableName,
            canonical.schema,
            defaultSchema
          );
          return { ref, tableName: canonical.tableName, cols };
        })
      );
      if (context.aborted) return null;

      for (const item of loaded) {
        allLoadedTables.push({ ref: item.ref, cols: item.cols });
        tableColsByAlias.set(item.ref.tableName.toLowerCase(), { tableName: item.tableName, cols: item.cols });
        if (item.ref.alias) {
          tableColsByAlias.set(item.ref.alias.toLowerCase(), { tableName: item.tableName, cols: item.cols });
        }
        for (const col of item.cols) {
          const k = col.name.toLowerCase();
          if (!colMetaByName.has(k)) {
            colMetaByName.set(k, { col, tableName: item.tableName });
          }
        }
      }
    }
  }

  const from = context.pos - memberQ.length;
  const scored: Array<{ comp: Completion; score: number }> = [];
  const seen = new Set<string>();

  const pushColOption = (
    outputName: string,
    meta: ExprSourceColumn | undefined,
    tableName: string | undefined,
    extraNote?: string
  ) => {
    const key = outputName.toLowerCase();
    if (seen.has(key)) return;
    const sc = matchScore(memberQ, outputName, meta?.comment);
    if (sc === null) return;
    seen.add(key);
    if (meta) {
      scored.push({
        score: sc + (meta.primaryKey ? 15 : 0) + 20,
        comp: buildTargetColumnCompletion(meta, tableName, undefined, 0, outputName, extraNote, dbSide),
      });
    } else {
      scored.push({
        score: sc + 20,
        comp: {
          label: outputName,
          type: 'property',
          detail: extraNote || `$ctx.${cv.name} 返回列`,
          info: buildInfoNode(
            `$ctx.${cv.name}.${outputName}`,
            `${fnTag} 列`,
            extraNote ? `${extraNote}\n来源公式：${cv.expr}` : `来自临时变量 $ctx.${cv.name} 的 ${fnTag} 查询列`
          ),
        },
      });
    }
  };

  for (const proj of projections) {
    if (proj.wildcard) {
      if (proj.tableAlias) {
        const hit = tableColsByAlias.get(proj.tableAlias.toLowerCase());
        if (hit) {
          for (const col of hit.cols) {
            pushColOption(col.name, col, hit.tableName, `来自 $ctx.${cv.name} (${proj.tableAlias}.*)`);
          }
        }
      } else {
        for (const { ref, cols } of allLoadedTables) {
          for (const col of cols) {
            pushColOption(col.name, col, ref.tableName, `来自 $ctx.${cv.name} (SELECT *)`);
          }
        }
      }
    } else if (proj.outputName) {
      let matchedMeta: ExprSourceColumn | undefined;
      let matchedTable: string | undefined;
      const lookupColName = (proj.sourceCol || proj.outputName).toLowerCase();
      if (proj.tableAlias) {
        const aliasEntry = tableColsByAlias.get(proj.tableAlias.toLowerCase());
        if (aliasEntry) {
          matchedMeta = aliasEntry.cols.find((c) => c.name.toLowerCase() === lookupColName);
          matchedTable = aliasEntry.tableName;
        }
      }
      if (!matchedMeta) {
        const globalHit = colMetaByName.get(lookupColName);
        if (globalHit) {
          matchedMeta = globalHit.col;
          matchedTable = globalHit.tableName;
        }
      }
      const aliasHint =
        proj.sourceCol && proj.sourceCol.toLowerCase() !== proj.outputName.toLowerCase()
          ? `列别名 ← ${proj.sourceCol}`
          : undefined;
      pushColOption(proj.outputName, matchedMeta, matchedTable, aliasHint);
    }
  }

  if (scored.length === 0) return null;
  scored.sort((a, b) => b.score - a.score || a.comp.label.localeCompare(b.comp.label));
  const cap = Math.min(scored.length, ACTIVE_QUERY_LIMIT);
  return {
    from,
    to: computeWordEndTo(context.state.doc, context.pos),
    options: scored.slice(0, cap).map((s, idx) => ({ ...s.comp, boost: cap - idx })),
    filter: false,
  };
}

export function createAviatorCompletionSource(
  getContextData: () => ExpressionCompletionContextData
): CompletionSource {
  return (context: CompletionContext): CompletionResult | null | Promise<CompletionResult | null> => {
    const data = getContextData();
    const isJoin = data.sourceMode === 'JOIN';
    const docText = context.state.doc.toString();
    const line = context.state.doc.lineAt(context.pos);
    const before = line.text.slice(0, context.pos - line.from);

    // 1. Scan enclosing string literal & function call context (multi-line, single & double quotes, escaped quotes)
    const strScan = scanAviatorStringContext(docText, context.pos);
    if (strScan.inString) {
      const fnName = strScan.call?.fnName;
      const argIndex = strScan.call?.argIndex ?? -1;

      // 1a. targetRow/targetSql & sourceRow/sourceSql 1st argument: SQL context-aware completion
      if ((fnName === 'targetRow' || fnName === 'targetSql') && argIndex === 0) {
        return completeLookupSqlArg(context, data, strScan, 'target');
      }
      if ((fnName === 'sourceRow' || fnName === 'sourceSql') && argIndex === 0) {
        return completeLookupSqlArg(context, data, strScan, 'source');
      }

      // 1b. dict('...' / "...") 1st argument
      if (fnName === 'dict' && argIndex === 0) {
        const q = strScan.beforeInString;
        const from = strScan.contentStart;
        const options: Completion[] = [];
        for (const d of data.dicts || []) {
          const sc = matchScore(q, d.dictName, d.dictCode);
          if (sc === null) continue;
          options.push({
            label: d.dictName,
            type: 'enum',
            detail: '业务字典',
            boost: sc,
            info: buildInfoNode(d.dictName, '项目字典', `在表达式中使用 dict('${d.dictName}', 源字段, '默认值')`),
          });
        }
        if (options.length > 1) {
          options.sort((a, b) => (b.boost ?? 0) - (a.boost ?? 0) || a.label.localeCompare(b.label));
        }
        return options.length > 0
          ? { from, to: computeWordEndTo(context.state.doc, context.pos, strScan.contentEnd), options, filter: false }
          : null;
      }

      // 1c. seqNext('...' / "...") 1st argument & dbLookup('...' / "...") 1st argument -> targetTables
      if ((fnName === 'seqNext' || fnName === 'dbLookup') && argIndex === 0) {
        const q = strScan.beforeInString;
        const from = strScan.contentStart;
        const options: Completion[] = [];
        for (const tbl of data.targetTables || []) {
          const sc = matchScore(q, tbl.tableName, tbl.comment);
          if (sc === null) continue;
          options.push(buildTargetTableCompletion(tbl, sc));
        }
        if (options.length > 1) {
          options.sort((a, b) => (b.boost ?? 0) - (a.boost ?? 0) || a.label.localeCompare(b.label));
        }
        return options.length > 0
          ? { from, to: computeWordEndTo(context.state.doc, context.pos, strScan.contentEnd), options, filter: false }
          : null;
      }

      // 1c-2. tableSeq('...' / "...") 1st argument -> configured target sequence table codes
      if (fnName === 'tableSeq' && argIndex === 0) {
        const q = strScan.beforeInString;
        const from = strScan.contentStart;
        const options: Completion[] = [];
        for (const item of data.tableSequenceCodes || []) {
          const secondary = [item.prefix, item.formattedNextPreview].filter(Boolean).join(' ');
          const sc = matchScore(q, item.code, secondary || undefined);
          if (sc === null) continue;
          const previewDisplay = item.formattedNextPreview || (item.nextPreview !== undefined ? String(item.nextPreview) : undefined);
          const detailText =
            item.currentValue !== undefined && previewDisplay !== undefined
              ? `当前 ${item.currentValue} · 首条 ${previewDisplay}`
              : '业务序列编码';
          const metaParts: string[] = [];
          if (item.prefix) metaParts.push(`前缀=${item.prefix}`);
          if (item.codeLength && item.codeLength > 0) metaParts.push(`补零=${item.codeLength}位`);
          const metaHint = metaParts.length > 0 ? `（${metaParts.join('，')}）` : '';
          options.push({
            label: item.code,
            type: 'enum',
            detail: detailText,
            boost: sc,
            info: buildInfoNode(
              item.code,
              `项目业务序列表编码${metaHint}`,
              `使用 tableSeq('${item.code}') 自动发号并应用表内前缀/补零（也可传第 2 参覆盖补零位数），迁完后自动回写新库序列表。`
            ),
          });
        }
        if (options.length > 1) {
          options.sort((a, b) => (b.boost ?? 0) - (a.boost ?? 0) || a.label.localeCompare(b.label));
        }
        return options.length > 0
          ? { from, to: computeWordEndTo(context.state.doc, context.pos, strScan.contentEnd), options, filter: false }
          : null;
      }

      // 1d. dbLookup('目标表', '匹配列名', 老表字段, '返回列名'[, '默认值']) -> 2nd & 4th args: target table columns
      if (fnName === 'dbLookup' && (argIndex === 1 || argIndex === 3)) {
        return completeDbLookupColumnArg(
          context,
          data,
          strScan,
          argIndex === 1 ? '匹配列名' : '返回列名'
        );
      }

      // 1e. idLookup('...' / "...") 1st argument -> idDomains
      if (fnName === 'idLookup' && argIndex === 0) {
        const q = strScan.beforeInString;
        const from = strScan.contentStart;
        const options: Completion[] = [];
        for (const dom of data.idDomains || []) {
          const sc = matchScore(q, dom);
          if (sc === null) continue;
          options.push({
            label: dom,
            type: 'constant',
            detail: '跨任务键值对照分组',
            boost: sc,
          });
        }
        if (options.length > 1) {
          options.sort((a, b) => (b.boost ?? 0) - (a.boost ?? 0) || a.label.localeCompare(b.label));
        }
        return options.length > 0
          ? { from, to: computeWordEndTo(context.state.doc, context.pos, strScan.contentEnd), options, filter: false }
          : null;
      }

      // Inside any other generic string literal -> do not pop Aviator completions
      return null;
    }

    // 2a. Secondary property completion: $ctx.<varName>.<col> (must check BEFORE generic single-dot match!)
    const ctxPropMatch = before.match(
      /(^|[^@＠A-Za-z0-9_$])\$ctx\.([A-Za-z_][A-Za-z0-9_]*)\.([A-Za-z0-9_\u4e00-\u9fa5]*)$/
    );
    if (ctxPropMatch) {
      return completeCtxVarProperty(context, data, ctxPropMatch[2], ctxPropMatch[3]);
    }

    // 2b. Dot member completion: alias.xxx / $ctx.xxx / string.xxx / math.xxx / seq.xxx
    // Skip dot-member mode when immediately preceded by '@' / '＠' so '@t0.col' or '@string.sub' replaces the leading '@'.
    const dotMatch = before.match(/(^|[^@＠A-Za-z0-9_$])(\$?[A-Za-z_][A-Za-z0-9_]*)\.([A-Za-z0-9_\u4e00-\u9fa5]*)$/);
    if (dotMatch) {
      const owner = dotMatch[2];
      const memberQ = dotMatch[3];
      const memberQLower = memberQ.toLowerCase();
      const from = context.pos - memberQ.length;
      const options: Completion[] = [];

      const to = computeWordEndTo(context.state.doc, context.pos);
      if (owner === '$ctx') {
        for (const cv of data.contextVars || []) {
          const cvName = cv.name?.trim();
          if (!cvName) continue;
          const sc = matchScore(memberQ, cvName, cv.expr);
          if (sc === null) continue;
          const isTargetRow = Boolean(cv.expr && /\btargetRow\s*\(/.test(cv.expr));
          const isSourceRow = Boolean(cv.expr && /\bsourceRow\s*\(/.test(cv.expr));
          const isRowObj = isTargetRow || isSourceRow;
          options.push({
            label: cvName,
            type: 'variable',
            detail: isSourceRow
              ? 'sourceRow 老库行对象（输入 . 选列）'
              : isTargetRow
                ? 'targetRow 新库行对象（输入 . 选列）'
                : cv.expr || '公共临时变量',
            boost: sc + 20,
            info: buildInfoNode(
              `$ctx.${cvName}`,
              isRowObj ? '行对象变量' : '临时变量',
              `计算公式：${cv.expr || '未配置'}`
            ),
          });
        }
        return options.length > 0 ? { from, to, options, filter: false } : null;
      }

      if (owner === '$tgt') {
        if (data.mode === 'condition') return null;
        const tgtCols = data.targetColumns || [];
        const scoredTgt: Array<{ comp: Completion; score: number }> = [];
        for (let i = 0; i < tgtCols.length; i++) {
          const col = tgtCols[i];
          const colName = col.name?.trim();
          if (!colName) continue;
          const sc = matchScore(memberQ, colName, col.comment);
          if (sc === null) continue;
          scoredTgt.push({
            score: sc + (col.primaryKey ? 15 : 0) + 20,
            comp: buildTargetColumnCompletion(
              col,
              '本表目标字段 ($tgt)',
              undefined,
              0,
              colName,
              `读取本表已映射目标列 $tgt.${colName} 的最终转换值`,
              'target'
            ),
          });
        }
        if (scoredTgt.length === 0) return null;
        scoredTgt.sort((a, b) => b.score - a.score || a.comp.label.localeCompare(b.comp.label));
        const cap = Math.min(scoredTgt.length, ACTIVE_QUERY_LIMIT);
        return {
          from,
          to,
          options: scoredTgt.slice(0, cap).map((s, idx) => ({ ...s.comp, boost: cap - idx })),
          filter: false,
        };
      }

      if (owner === 'string' || owner === 'math' || owner === 'seq') {
        const nsList = NAMESPACE_FUNCS[owner];
        for (let i = 0; i < nsList.length; i++) {
          const fn = nsList[i];
          if (!fn.shortComp) continue;
          if (!memberQLower) {
            options.push(fn.shortComp);
          } else {
            const sc = scorePreLowered(memberQLower, fn.shortLower, '', fn.searchLower);
            if (sc !== null) {
              options.push({ ...fn.shortComp, boost: sc + 20 });
            }
          }
        }
        return options.length > 0 ? { from, to, options, filter: false } : null;
      }

      // Match table alias in cached column index (e.g. t0. or j1.)
      const bundle = getColumnIndexBundle(data.sourceColumns);
      const aliasCols = bundle.byAlias.get(owner.toLowerCase());
      if (aliasCols && aliasCols.length > 0) {
        for (let i = 0; i < aliasCols.length; i++) {
          const col = aliasCols[i];
          if (!memberQLower) {
            options.push(col.memberComp);
          } else {
            const sc = scorePreLowered(memberQLower, col.bareLower, '', col.commentLower);
            if (sc !== null) {
              options.push({ ...col.memberComp, boost: sc + 20 });
            }
          }
        }
        return options.length > 0 ? { from, to, options, filter: false } : null;
      }
      return null;
    }

    // 3. General completion (@ / ＠ quick trigger, identifier, $, Chinese comment search, or explicit trigger)
    const atMatch = before.match(/[@＠]([A-Za-z0-9_$.\u4e00-\u9fa5]*)$/);
    const wordMatch = atMatch ? null : before.match(/([A-Za-z0-9_$\u4e00-\u9fa5]+)$/);
    if (!atMatch && !wordMatch && !context.explicit) {
      return null;
    }
    const query = atMatch ? atMatch[1] : wordMatch ? wordMatch[1] : '';
    const qLower = query.trim().toLowerCase();
    const from = atMatch ? context.pos - atMatch[0].length : context.pos - query.length;
    const isCond = data.mode === 'condition';
    const sections = isCond ? COND_SECTIONS : EXPR_SECTIONS;
    const colBundle = getColumnIndexBundle(data.sourceColumns);

    // ==================== Fast Path A: Empty query (empty focus / '@' / 'fx') ====================
    // Zero sorting, guaranteed display of EVERY function group + top source columns, capped DOM size for 60fps!
    if (!qLower) {
      const options: Completion[] = [];

      // Context vars
      if (data.contextVars && data.contextVars.length > 0) {
        options.push({
          label: '$ctx',
          type: 'namespace',
          detail: '公共临时变量（输入 . 选择）',
          section: sections.ctx,
          boost: 200,
          apply: applyTemplate('$ctx.|', true),
        });
        for (let i = 0; i < data.contextVars.length; i++) {
          const cv = data.contextVars[i];
          if (!cv.name) continue;
          const full = `$ctx.${cv.name}`;
          options.push({
            label: full,
            type: 'variable',
            detail: cv.expr || '公共临时变量',
            section: sections.ctx,
            boost: 190 - i,
            info: buildInfoNode(full, '临时变量', `计算公式：${cv.expr || '未配置'}`),
          });
        }
      }

      // Same-table target columns ($tgt) in expr mode
      if (!isCond && data.targetColumns && data.targetColumns.length > 0) {
        options.push({
          label: '$tgt',
          type: 'namespace',
          detail: '本表目标字段（输入 . 选择）',
          section: sections.tgt,
          boost: 200,
          apply: applyTemplate('$tgt.|', true),
          info: buildInfoNode(
            '$tgt.<目标列>',
            '本表目标字段',
            '引用当前目标表内另一列已计算好的最终值（按依赖拓扑顺序自动求值，禁止循环依赖）。'
          ),
        });
        const tgtCap = Math.min(data.targetColumns.length, 12);
        for (let i = 0; i < tgtCap; i++) {
          const col = data.targetColumns[i];
          if (!col.name?.trim()) continue;
          const full = `$tgt.${col.name.trim()}`;
          options.push(
            buildTargetColumnCompletion(
              col,
              '本表目标字段',
              sections.tgt,
              190 - i,
              full,
              `读取本表目标列 ${col.name.trim()} 的最终转换值`,
              'target'
            )
          );
        }
      }

      // Explode item alias
      if (data.explodeItemAlias) {
        const alias = data.explodeItemAlias;
        options.push({
          label: alias,
          type: 'variable',
          detail: '拆行当前元素',
          section: sections.ctx,
          boost: 210,
          info: buildInfoNode(alias, '拆行变量', '当前目标表启用「一列拆多行」后，每条拆分记录对应的当前元素值。'),
        });
      }

      // Featured functions across all 7 groups (pre-compiled array, zero allocations)
      const featuredFuncs = isCond ? FEATURED_COND_FUNCS : FEATURED_EXPR_FUNCS;
      for (let i = 0; i < featuredFuncs.length; i++) {
        options.push(featuredFuncs[i]);
      }

      // Source columns (capped to keep popup snappy; typing any letter/Chinese comment searches 100% of columns)
      if (isJoin) {
        for (let i = 0; i < colBundle.aliases.length && i < 6; i++) {
          options.push(isCond ? colBundle.aliases[i].condComp : colBundle.aliases[i].exprComp);
        }
        const cap = Math.min(colBundle.joinCols.length, EMPTY_QUERY_COL_CAP);
        for (let i = 0; i < cap; i++) {
          options.push(isCond ? colBundle.joinCols[i].condComp : colBundle.joinCols[i].exprComp);
        }
      } else {
        const cap = Math.min(colBundle.bareCols.length, EMPTY_QUERY_COL_CAP);
        for (let i = 0; i < cap; i++) {
          options.push(isCond ? colBundle.bareCols[i].condComp : colBundle.bareCols[i].exprComp);
        }
      }

      // Keywords
      for (let i = 0; i < INDEXED_KEYWORDS.length; i++) {
        options.push(isCond ? INDEXED_KEYWORDS[i].condComp : INDEXED_KEYWORDS[i].exprComp);
      }

      return options.length > 0 ? { from, options, filter: false } : null;
    }

    // ==================== Fast Path B: Active search across ALL 85 functions + ALL columns ====================
    const scored: Array<{ comp: Completion; score: number }> = [];

    // 3a. Source columns (searches 100% of columns via WeakMap pre-lowercased index)
    if (isJoin) {
      for (let i = 0; i < colBundle.aliases.length; i++) {
        const al = colBundle.aliases[i];
        const sc = scorePreLowered(qLower, al.aliasLower, '', '源表别名');
        if (sc !== null) {
          scored.push({
            score: sc + (isCond ? 45 : 30),
            comp: isCond ? al.condComp : al.exprComp,
          });
        }
      }
      for (let i = 0; i < colBundle.joinCols.length; i++) {
        const col = colBundle.joinCols[i];
        const sc = scorePreLowered(qLower, col.nameLower, col.bareLower, col.commentLower);
        if (sc !== null) {
          scored.push({
            score: sc + (isCond ? 60 : 35),
            comp: isCond ? col.condComp : col.exprComp,
          });
        }
      }
    } else {
      for (let i = 0; i < colBundle.bareCols.length; i++) {
        const col = colBundle.bareCols[i];
        const sc = scorePreLowered(qLower, col.nameLower, '', col.commentLower);
        if (sc !== null) {
          scored.push({
            score: sc + (isCond ? 65 : 38),
            comp: isCond ? col.condComp : col.exprComp,
          });
        }
      }
    }

    // 3b. Explode item alias
    if (data.explodeItemAlias) {
      const alias = data.explodeItemAlias;
      const sc = matchScore(query, alias, '拆行元素');
      if (sc !== null) {
        scored.push({
          score: sc + (isCond ? 20 : 52),
          comp: {
            label: alias,
            type: 'variable',
            detail: '拆行当前元素',
            section: sections.ctx,
            info: buildInfoNode(alias, '拆行变量', '当前目标表启用「一列拆多行」后，每条拆分记录对应的当前元素值。'),
          },
        });
      }
    }

    // 3c. Context variables ($ctx and $ctx.<name>)
    if (data.contextVars && data.contextVars.length > 0) {
      const ctxRootSc = scorePreLowered(qLower, '$ctx', '', '公共临时变量');
      if (ctxRootSc !== null) {
        scored.push({
          score: ctxRootSc + 36,
          comp: {
            label: '$ctx',
            type: 'namespace',
            detail: '公共临时变量（输入 . 选择）',
            section: sections.ctx,
            apply: applyTemplate('$ctx.|', true),
          },
        });
      }
      for (let i = 0; i < data.contextVars.length; i++) {
        const cv = data.contextVars[i];
        if (!cv.name) continue;
        const full = `$ctx.${cv.name}`;
        const sc = matchScore(query, full, cv.expr);
        if (sc !== null) {
          scored.push({
            score: sc + (isCond ? 35 : 55),
            comp: {
              label: full,
              type: 'variable',
              detail: cv.expr || '公共临时变量',
              section: sections.ctx,
              info: buildInfoNode(full, '临时变量', `计算公式：${cv.expr || '未配置'}`),
            },
          });
        }
      }
    }

    // 3c-2. Same-table target columns ($tgt and $tgt.<COL>) in expr mode
    if (!isCond && data.targetColumns && data.targetColumns.length > 0) {
      const tgtRootSc = scorePreLowered(qLower, '$tgt', '', '本表目标字段 联动');
      if (tgtRootSc !== null) {
        scored.push({
          score: tgtRootSc + 40,
          comp: {
            label: '$tgt',
            type: 'namespace',
            detail: '本表目标字段（输入 . 选择）',
            section: sections.tgt,
            apply: applyTemplate('$tgt.|', true),
            info: buildInfoNode(
              '$tgt.<目标列>',
              '本表目标字段',
              '引用当前目标表内另一列已计算好的最终值（自动按拓扑顺序求值）。'
            ),
          },
        });
      }
      for (let i = 0; i < data.targetColumns.length; i++) {
        const col = data.targetColumns[i];
        const colName = col.name?.trim();
        if (!colName) continue;
        const full = `$tgt.${colName}`;
        const sc = matchScore(query, full, col.comment);
        if (sc !== null) {
          scored.push({
            score: sc + (col.primaryKey ? 5 : 0) + (qLower.startsWith('$tgt') ? 68 : 44),
            comp: buildTargetColumnCompletion(
              col,
              '本表目标字段',
              sections.tgt,
              0,
              full,
              `读取本表目标列 ${colName} 的最终转换值`,
              'target'
            ),
          });
        }
      }
    }

    // 3d. ALL 85 Functions (pre-lowercased zero-allocation scan)
    for (let i = 0; i < INDEXED_FUNCTIONS.length; i++) {
      const fn = INDEXED_FUNCTIONS[i];
      const sc = scorePreLowered(qLower, fn.nameLower, fn.shortLower !== fn.nameLower ? fn.shortLower : '', fn.searchLower);
      if (sc === null) continue;
      let priority = 30;
      if (isCond) {
        priority = fn.doc.conditionFriendly ? 48 : 16;
      } else {
        priority = fn.doc.group === 'platform' ? 60 : fn.doc.featured ? 46 : 32;
      }
      scored.push({
        score: sc + priority,
        comp: isCond ? fn.condComp : fn.exprComp,
      });
    }

    // 3e. Keywords
    for (let i = 0; i < INDEXED_KEYWORDS.length; i++) {
      const kw = INDEXED_KEYWORDS[i];
      const sc = scorePreLowered(qLower, kw.labelLower, '', kw.detailLower);
      if (sc === null) continue;
      scored.push({
        score: sc + (isCond ? 42 : 18),
        comp: isCond ? kw.condComp : kw.exprComp,
      });
    }

    if (scored.length === 0) return null;

    scored.sort((a, b) => b.score - a.score || a.comp.label.localeCompare(b.comp.label));
    const cap = Math.min(scored.length, ACTIVE_QUERY_LIMIT);
    const limited: Completion[] = new Array(cap);
    for (let i = 0; i < cap; i++) {
      // Drop section grouping during active search so exact best matches always jump to #1 (like VS Code / DataGrip).
      limited[i] = {
        ...scored[i].comp,
        section: undefined,
        boost: cap - i,
      };
    }

    return {
      from,
      to: computeWordEndTo(context.state.doc, context.pos),
      options: limited,
      filter: false,
    };
  };
}

/**
 * Cross-check variables extracted by backend Aviator compiler against current job metadata.
 * Returns unknown variable names so the editor can surface an instant warning (like DataGrip).
 */
export function findUnknownVariables(
  variables: string[],
  data: ExpressionCompletionContextData
): string[] {
  if (!variables || variables.length === 0) return [];
  const hasSourceCols = data.sourceColumns.length > 0;

  const known = new Set<string>();
  BUILTIN_IDENTIFIERS.forEach((b) => known.add(b.toLowerCase()));

  for (const col of data.sourceColumns) {
    known.add(col.name.toLowerCase());
    const dotIdx = col.name.indexOf('.');
    if (dotIdx > 0) {
      known.add(col.name.slice(0, dotIdx).toLowerCase());
      known.add(col.name.slice(dotIdx + 1).toLowerCase());
    }
  }
  if (data.explodeItemAlias) {
    known.add(data.explodeItemAlias.toLowerCase());
  }
  const declaredCtxPrefixes: string[] = [];
  for (const cv of data.contextVars || []) {
    const cvName = cv.name?.trim();
    if (cvName) {
      const base = `$ctx.${cvName}`.toLowerCase();
      known.add(base);
      declaredCtxPrefixes.push(`${base}.`);
    }
  }
  const knownTgtCols = new Set<string>();
  for (const col of data.targetColumns || []) {
    const colName = col.name?.trim();
    if (colName) {
      knownTgtCols.add(`$tgt.${colName}`.toLowerCase());
    }
  }

  const unknown: string[] = [];
  for (const v of variables) {
    const low = v.toLowerCase();
    const isCtxVar = low.startsWith('$ctx.');
    const isTgtVar = low.startsWith('$tgt.');
    if (isTgtVar) {
      if (data.mode === 'condition') {
        unknown.push(v);
      } else if (data.targetColumns !== undefined && !knownTgtCols.has(low)) {
        unknown.push(v);
      }
      continue;
    }
    if (!hasSourceCols && !isCtxVar) continue;
    if (known.has(low)) continue;
    if (declaredCtxPrefixes.some((p) => low.startsWith(p))) continue;
    if (low.startsWith('string.') || low.startsWith('math.') || low.startsWith('seq.')) continue;
    unknown.push(v);
  }
  return unknown;
}

/**
 * Format accurate warning text separating undeclared `$ctx.*` context variables,
 * unavailable `$tgt.*` target columns, and unknown source columns.
 */
export function formatUnknownVariablesWarning(unknown: string[]): string {
  if (!unknown || unknown.length === 0) return '';
  const unknownCtx: string[] = [];
  const unknownTgt: string[] = [];
  const unknownFields: string[] = [];
  for (const item of unknown) {
    if (/^\$ctx(?:\.|$)/i.test(item)) {
      unknownCtx.push(item);
    } else if (/^\$tgt(?:\.|$)/i.test(item)) {
      unknownTgt.push(item);
    } else {
      unknownFields.push(item);
    }
  }
  const fmt = (list: string[]) => `${list.slice(0, 3).join('、')}${list.length > 3 ? ' 等' : ''}`;
  const parts: string[] = [];
  if (unknownCtx.length > 0) {
    parts.push(`未声明的公共临时变量：${fmt(unknownCtx)}`);
  }
  if (unknownTgt.length > 0) {
    parts.push(`本表未映射或不可用的目标列：${fmt(unknownTgt)}`);
  }
  if (unknownFields.length > 0) {
    parts.push(`未在当前源表找到字段或别名：${fmt(unknownFields)}`);
  }
  return parts.join('；');
}
