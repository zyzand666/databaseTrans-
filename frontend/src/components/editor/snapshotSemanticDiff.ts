import type { FieldMappingSpec, MappingJobDsl, TargetTableSpec } from '../../types/migrator';

export interface DiffToken {
  type: 'same' | 'removed' | 'added';
  text: string;
}

export interface GlobalSemanticChange {
  key: string;
  section: string;
  label: string;
  status: 'added' | 'removed' | 'modified';
  leftText: string;
  rightText: string;
  tokenDiff?: DiffToken[];
  applyLeftToDraft?: (draft: MappingJobDsl) => MappingJobDsl;
}

export interface TargetPolicyChange {
  key: string;
  label: string;
  leftText: string;
  rightText: string;
  tokenDiff?: DiffToken[];
  applyLeftToDraft?: (draft: MappingJobDsl) => MappingJobDsl;
}

export interface FieldAttrDiff {
  attr: string;
  leftVal: string;
  rightVal: string;
}

export interface FieldSemanticDiff {
  key: string;
  targetTable: string;
  targetIdx: number;
  targetCol: string;
  status: 'added' | 'removed' | 'modified' | 'unchanged';
  leftSpec?: FieldMappingSpec;
  rightSpec?: FieldMappingSpec;
  attrChanges: FieldAttrDiff[];
  exprTokenDiff?: DiffToken[];
  applyLeftToDraft?: (draft: MappingJobDsl) => MappingJobDsl;
}

export interface TargetGroupSemanticDiff {
  key: string;
  targetIdx: number;
  tableName: string;
  displayName: string;
  status: 'added' | 'removed' | 'modified' | 'unchanged';
  leftTarget?: TargetTableSpec;
  rightTarget?: TargetTableSpec;
  policyChanges: TargetPolicyChange[];
  fieldDiffs: FieldSemanticDiff[];
  addedFieldCount: number;
  removedFieldCount: number;
  modifiedFieldCount: number;
  unchangedFieldCount: number;
  applyLeftTargetToDraft?: (draft: MappingJobDsl) => MappingJobDsl;
}

export interface SemanticDiffSummary {
  totalChanges: number;
  globalChanges: number;
  targetPolicyChanges: number;
  addedTargets: number;
  removedTargets: number;
  addedFields: number;
  removedFields: number;
  modifiedFields: number;
  unchangedFields: number;
}

export interface SemanticDslDiffResult {
  summary: SemanticDiffSummary;
  globalChanges: GlobalSemanticChange[];
  targetGroups: TargetGroupSemanticDiff[];
}

const FIELD_MODE_LABELS: Record<string, string> = {
  DIRECT: '源字段',
  TRANSFORM: '源字段',
  DICT: '字典翻译',
  EXPR: '自定义公式',
  CONST: '固定常量',
};

const PK_MODE_LABELS: Record<string, string> = {
  KEEP_SOURCE: '沿用老表 ID',
  ALLOC_AUTO_INC: '重新生成自增 ID',
  EXPR: '按公式自定义',
};

const PRE_CLEAN_LABELS: Record<string, string> = {
  NONE: '保留追加',
  TRUNCATE: '先清空目标表 (TRUNCATE)',
};

const REVIEW_STATUS_LABELS: Record<string, string> = {
  CONFIRMED: '已确认',
  PENDING: '待确认',
  AI_DRAFT: 'AI待核',
};

function normReviewStatus(fm?: FieldMappingSpec): 'CONFIRMED' | 'PENDING' | 'AI_DRAFT' {
  const raw = (fm?.reviewStatus || '').trim().toUpperCase();
  if (raw === 'PENDING') return 'PENDING';
  if (raw === 'AI_DRAFT') return 'AI_DRAFT';
  return 'CONFIRMED';
}

function deepClone<T>(val: T): T {
  return JSON.parse(JSON.stringify(val)) as T;
}

/**
 * Tokenizes expressions / SQL into meaningful segments (identifiers, quoted literals, operators, whitespace)
 * and runs LCS diff to produce clean word/token-level inline highlights.
 */
export function computeTokenDiff(oldStr: string, newStr: string): DiffToken[] {
  if (oldStr === newStr) {
    return oldStr ? [{ type: 'same', text: oldStr }] : [];
  }
  const tokenize = (s: string): string[] => {
    if (!s) return [];
    const tokens = s.match(/'(?:\\.|[^'])*'|"(?:\\.|[^"])*"|\$[A-Za-z0-9_.]+|[A-Za-z0-9_]+|\s+|[^\sA-Za-z0-9_'"]+/g);
    return tokens || [s];
  };

  const a = tokenize(oldStr);
  const b = tokenize(newStr);

  // Guard against extreme pathological inputs
  if (a.length * b.length > 40000) {
    const out: DiffToken[] = [];
    if (oldStr) out.push({ type: 'removed', text: oldStr });
    if (newStr) out.push({ type: 'added', text: newStr });
    return out;
  }

  const m = a.length;
  const n = b.length;
  const dp: number[][] = Array.from({ length: m + 1 }, () => new Array<number>(n + 1).fill(0));
  for (let i = m - 1; i >= 0; i--) {
    for (let j = n - 1; j >= 0; j--) {
      if (a[i] === b[j]) {
        dp[i][j] = dp[i + 1][j + 1] + 1;
      } else {
        dp[i][j] = dp[i + 1][j] >= dp[i][j + 1] ? dp[i + 1][j] : dp[i][j + 1];
      }
    }
  }

  const raw: DiffToken[] = [];
  let i = 0;
  let j = 0;
  while (i < m && j < n) {
    if (a[i] === b[j]) {
      raw.push({ type: 'same', text: a[i] });
      i++;
      j++;
    } else if (dp[i + 1][j] >= dp[i][j + 1]) {
      raw.push({ type: 'removed', text: a[i] });
      i++;
    } else {
      raw.push({ type: 'added', text: b[j] });
      j++;
    }
  }
  while (i < m) raw.push({ type: 'removed', text: a[i++] });
  while (j < n) raw.push({ type: 'added', text: b[j++] });

  // Merge adjacent tokens of the same type
  const merged: DiffToken[] = [];
  for (const tok of raw) {
    const last = merged[merged.length - 1];
    if (last && last.type === tok.type) {
      last.text += tok.text;
    } else {
      merged.push({ ...tok });
    }
  }
  return merged;
}

function normMode(fm?: FieldMappingSpec): string {
  if (!fm) return '';
  return fm.mode === 'TRANSFORM' ? 'DIRECT' : fm.mode || 'DIRECT';
}

function formatJoins(joins?: MappingJobDsl['source']['joins']): string {
  if (!joins || joins.length === 0) return '';
  return joins
    .map((j) => `${(j.type || 'LEFT_JOIN').replace('_JOIN', ' JOIN')} ${j.table || '(未选)'} ${j.alias || ''} ON ${j.on || '(空)'}`)
    .join('\n');
}

function formatUnionSources(sources?: MappingJobDsl['source']['unionSources']): string {
  if (!sources || sources.length === 0) return '';
  return sources
    .map((u, idx) => `#${idx + 1} ${u.table || '(未选)'}${u.whereClause?.trim() ? ` WHERE ${u.whereClause.trim()}` : ''}`)
    .join('\nUNION ALL ');
}

function formatUnionColumns(cols?: MappingJobDsl['source']['unionColumns']): string {
  if (!cols || cols.length === 0) return '';
  return cols
    .map((uc) => {
      const cellsStr = (uc.cells || [])
        .map((c) => (c.kind === 'NULL' ? 'NULL' : c.kind === 'CONST' ? `'${c.value || ''}'` : c.value || ''))
        .join(', ');
      return `${uc.outputAlias}: [${cellsStr}]${uc.autoCast ? ' (CAST)' : ''}`;
    })
    .join(' ; ');
}

function formatIncremental(inc?: MappingJobDsl['source']['incremental']): string {
  if (!inc || !inc.enabled) return '未启用';
  return `已启用 · 列 ${inc.watermarkColumn || '(未选)'} (${inc.watermarkType || 'TIMESTAMP'})${inc.initialValue ? ` · 初始值 ${inc.initialValue}` : ''}`;
}

function formatSplit(split?: MappingJobDsl['source']['splitConfig']): string {
  if (!split) return 'AUTO (自动分片)';
  return `${split.strategy || 'AUTO'}${split.splitColumn ? ` · 列 ${split.splitColumn}` : ''} · 分片数 ${split.shardCount ?? 0}`;
}

function formatIdMapping(idOut?: MappingJobDsl['idMappingOutput']): string {
  if (!idOut || !idOut.enabled) return '未启用';
  return `分组 ${idOut.domain || '(空)'} · ${idOut.oldKeyExpr || '(空)'} -> ${idOut.newKeyExpr || '(空)'}`;
}

function formatRuntimePolicy(rp?: MappingJobDsl['runtimePolicy']): string {
  if (!rp) return '';
  return `并发分片=${rp.parallelShards}, fetchSize=${rp.fetchSize}, 脏数据上限=${rp.maxDirtyRows} (${(rp.maxDirtyRatio * 100).toFixed(1)}%), 剔除NUL=${rp.stripNul ? '开' : '关'}`;
}

function formatPkStrategy(pk?: TargetTableSpec['pkStrategy']): string {
  if (!pk) return '沿用老表 ID';
  const mode = PK_MODE_LABELS[pk.mode] || pk.mode || '沿用老表 ID';
  const seq =
    pk.autoSyncSeq === false
      ? '关闭序列同步'
      : pk.sequenceName?.trim()
        ? `同步序列 ${pk.sequenceName.trim()}`
        : '自动识别序列';
  return `${mode}${pk.pkColumn ? ` (${pk.pkColumn})` : ''} · ${seq}`;
}

function formatWriteStrategy(ws?: TargetTableSpec['writeStrategy']): string {
  if (!ws) return 'AUTO · 保留追加 · batch=5000';
  return `${ws.writeMode || 'AUTO'} · ${PRE_CLEAN_LABELS[ws.preCleanMode] || ws.preCleanMode || '保留追加'} · batch=${ws.batchSize ?? 5000}`;
}

function formatExplode(ex?: TargetTableSpec['rowExplode']): string {
  if (!ex || !ex.enabled) return '未启用';
  return `${ex.mode || 'COLUMNS'} · 列[${(ex.sourceCols || []).join(',')}] 分隔「${ex.delimiter || ','}」 -> ${ex.itemAlias || 'item'}${ex.skipEmpty ? ' (跳过空值)' : ''}`;
}

function compareFieldSpecs(left: FieldMappingSpec, right: FieldMappingSpec): {
  attrChanges: FieldAttrDiff[];
  exprTokenDiff?: DiffToken[];
} {
  const attrs: FieldAttrDiff[] = [];
  const lm = normMode(left);
  const rm = normMode(right);

  if (lm !== rm) {
    attrs.push({
      attr: '取值方式',
      leftVal: FIELD_MODE_LABELS[lm] || lm,
      rightVal: FIELD_MODE_LABELS[rm] || rm,
    });
  }

  const lSrc = (left.sourceCol || '').trim();
  const rSrc = (right.sourceCol || '').trim();
  if ((lm === 'DIRECT' || lm === 'DICT' || rm === 'DIRECT' || rm === 'DICT') && lSrc !== rSrc) {
    attrs.push({ attr: '来源列', leftVal: lSrc || '(空)', rightVal: rSrc || '(空)' });
  }

  const lDict = (left.dictCode || '').trim();
  const rDict = (right.dictCode || '').trim();
  if (lDict !== rDict) {
    attrs.push({ attr: '代码字典', leftVal: lDict || '(无)', rightVal: rDict || '(无)' });
  }

  const lConst = left.constVal ?? '';
  const rConst = right.constVal ?? '';
  if ((lm === 'CONST' || rm === 'CONST') && lConst !== rConst) {
    attrs.push({ attr: '固定常量', leftVal: lConst || '""', rightVal: rConst || '""' });
  }

  const lDef = left.defaultVal ?? '';
  const rDef = right.defaultVal ?? '';
  if (lDef !== rDef) {
    attrs.push({ attr: '空值/兜底默认', leftVal: lDef || '(无)', rightVal: rDef || '(无)' });
  }

  const lTr = (left.transforms || []).join(', ');
  const rTr = (right.transforms || []).join(', ');
  if (lTr !== rTr) {
    attrs.push({ attr: '字段清洗', leftVal: lTr || '(无)', rightVal: rTr || '(无)' });
  }

  const lEx = left.onExceedLen || 'ERROR';
  const rEx = right.onExceedLen || 'ERROR';
  if (lEx !== rEx) {
    attrs.push({
      attr: '超长处理',
      leftVal: lEx === 'TRUNCATE' ? '自动截断' : '报错留存',
      rightVal: rEx === 'TRUNCATE' ? '自动截断' : '报错留存',
    });
  }

  const lExpr = (left.expr || '').trim();
  const rExpr = (right.expr || '').trim();
  let exprTokenDiff: DiffToken[] | undefined;
  if ((lm === 'EXPR' || rm === 'EXPR') && lExpr !== rExpr) {
    exprTokenDiff = computeTokenDiff(lExpr, rExpr);
    attrs.push({
      attr: 'Aviator 表达式',
      leftVal: lExpr || '(空)',
      rightVal: rExpr || '(空)',
    });
  }

  const lRev = normReviewStatus(left);
  const rRev = normReviewStatus(right);
  if (lRev !== rRev) {
    attrs.push({
      attr: '审阅状态',
      leftVal: REVIEW_STATUS_LABELS[lRev] || lRev,
      rightVal: REVIEW_STATUS_LABELS[rRev] || rRev,
    });
  }

  const lRemark = (left.remark || '').trim();
  const rRemark = (right.remark || '').trim();
  if (lRemark !== rRemark) {
    attrs.push({
      attr: '字段备注',
      leftVal: lRemark || '(无)',
      rightVal: rRemark || '(无)',
    });
  }

  return { attrChanges: attrs, exprTokenDiff };
}

export function buildSemanticDslDiff(
  left: MappingJobDsl | null,
  right: MappingJobDsl | null
): SemanticDslDiffResult {
  const emptySummary: SemanticDiffSummary = {
    totalChanges: 0,
    globalChanges: 0,
    targetPolicyChanges: 0,
    addedTargets: 0,
    removedTargets: 0,
    addedFields: 0,
    removedFields: 0,
    modifiedFields: 0,
    unchangedFields: 0,
  };
  if (!left || !right) {
    return { summary: emptySummary, globalChanges: [], targetGroups: [] };
  }

  const globalChanges: GlobalSemanticChange[] = [];
  const pushGlobal = (
    key: string,
    section: string,
    label: string,
    lVal: string,
    rVal: string,
    withTokenDiff: boolean,
    applyLeftToDraft?: (draft: MappingJobDsl) => MappingJobDsl
  ) => {
    if (lVal === rVal) return;
    const status: GlobalSemanticChange['status'] = !lVal ? 'added' : !rVal ? 'removed' : 'modified';
    globalChanges.push({
      key,
      section,
      label,
      status,
      leftText: lVal || '（空）',
      rightText: rVal || '（空）',
      tokenDiff: withTokenDiff ? computeTokenDiff(lVal, rVal) : undefined,
      applyLeftToDraft,
    });
  };

  pushGlobal('jobName', '基础配置', '任务名称', left.jobName || '', right.jobName || '', false, (d) => {
    d.jobName = left.jobName;
    return d;
  });
  pushGlobal(
    'source.mode',
    '来源配置',
    '来源读取模式',
    left.source?.mode || 'SINGLE',
    right.source?.mode || 'SINGLE',
    false,
    (d) => {
      d.source.mode = left.source.mode;
      return d;
    }
  );
  pushGlobal(
    'source.baseTable',
    '来源配置',
    '主源表',
    left.source?.baseTable ? `${left.source.baseTable.table} (${left.source.baseTable.alias || 't0'})` : '',
    right.source?.baseTable ? `${right.source.baseTable.table} (${right.source.baseTable.alias || 't0'})` : '',
    false,
    (d) => {
      d.source.baseTable = left.source.baseTable ? deepClone(left.source.baseTable) : undefined;
      return d;
    }
  );
  pushGlobal(
    'source.whereClause',
    '来源配置',
    'WHERE 过滤条件',
    (left.source?.whereClause || '').trim(),
    (right.source?.whereClause || '').trim(),
    true,
    (d) => {
      d.source.whereClause = left.source?.whereClause;
      return d;
    }
  );
  pushGlobal(
    'source.customSql',
    '来源配置',
    '自定义 SQL',
    (left.source?.customSql || '').trim(),
    (right.source?.customSql || '').trim(),
    true,
    (d) => {
      d.source.customSql = left.source?.customSql;
      return d;
    }
  );
  pushGlobal(
    'source.joins',
    '来源配置',
    'JOIN 关联表配置',
    formatJoins(left.source?.joins),
    formatJoins(right.source?.joins),
    true,
    (d) => {
      d.source.joins = left.source?.joins ? deepClone(left.source.joins) : [];
      return d;
    }
  );
  pushGlobal(
    'source.unionSources',
    '来源配置',
    'UNION 源表清单',
    formatUnionSources(left.source?.unionSources),
    formatUnionSources(right.source?.unionSources),
    true,
    (d) => {
      d.source.unionSources = left.source?.unionSources ? deepClone(left.source.unionSources) : [];
      return d;
    }
  );
  pushGlobal(
    'source.unionColumns',
    '来源配置',
    'UNION 列对齐方案',
    formatUnionColumns(left.source?.unionColumns),
    formatUnionColumns(right.source?.unionColumns),
    false,
    (d) => {
      d.source.unionColumns = left.source?.unionColumns ? deepClone(left.source.unionColumns) : [];
      return d;
    }
  );
  pushGlobal(
    'source.splitConfig',
    '来源配置',
    '分片并行策略',
    formatSplit(left.source?.splitConfig),
    formatSplit(right.source?.splitConfig),
    false,
    (d) => {
      if (left.source?.splitConfig) d.source.splitConfig = deepClone(left.source.splitConfig);
      return d;
    }
  );
  pushGlobal(
    'source.incremental',
    '来源配置',
    '增量水位线同步',
    formatIncremental(left.source?.incremental),
    formatIncremental(right.source?.incremental),
    false,
    (d) => {
      d.source.incremental = left.source?.incremental ? deepClone(left.source.incremental) : undefined;
      return d;
    }
  );
  pushGlobal(
    'dependsOn',
    '编排依赖',
    '前置依赖任务',
    (left.dependsOn || []).join(', '),
    (right.dependsOn || []).join(', '),
    false,
    (d) => {
      d.dependsOn = [...(left.dependsOn || [])];
      return d;
    }
  );
  pushGlobal(
    'contextVars',
    '高级变量',
    '公共临时变量 ($ctx)',
    (left.contextVars || []).map((c) => `$ctx.${c.name} = ${c.expr}`).join('\n'),
    (right.contextVars || []).map((c) => `$ctx.${c.name} = ${c.expr}`).join('\n'),
    true,
    (d) => {
      d.contextVars = deepClone(left.contextVars || []);
      return d;
    }
  );
  pushGlobal(
    'idMappingOutput',
    '高级变量',
    '新旧主键对照输出 (idMap)',
    formatIdMapping(left.idMappingOutput),
    formatIdMapping(right.idMappingOutput),
    false,
    (d) => {
      d.idMappingOutput = left.idMappingOutput ? deepClone(left.idMappingOutput) : undefined;
      return d;
    }
  );
  pushGlobal(
    'runtimePolicy',
    '运行策略',
    '并发与容错策略',
    formatRuntimePolicy(left.runtimePolicy),
    formatRuntimePolicy(right.runtimePolicy),
    false,
    (d) => {
      if (left.runtimePolicy) d.runtimePolicy = deepClone(left.runtimePolicy);
      return d;
    }
  );

  // Target groups comparison
  const targetKeyOf = (t: TargetTableSpec, idx: number) => `${idx}:${(t.table || t.targetId || '').toLowerCase()}`;
  const leftTargets = new Map<string, { spec: TargetTableSpec; idx: number }>();
  const rightTargets = new Map<string, { spec: TargetTableSpec; idx: number }>();
  (left.targets || []).forEach((t, i) => leftTargets.set(targetKeyOf(t, i), { spec: t, idx: i }));
  (right.targets || []).forEach((t, i) => rightTargets.set(targetKeyOf(t, i), { spec: t, idx: i }));

  const hasDupName = (list?: TargetTableSpec[]) => {
    const s = new Set<string>();
    for (const item of list || []) {
      const k = (item.table || '').toLowerCase();
      if (!k) continue;
      if (s.has(k)) return true;
      s.add(k);
    }
    return false;
  };
  const showIdxSuffix = hasDupName(left.targets) || hasDupName(right.targets);

  const allKeys = Array.from(new Set([...leftTargets.keys(), ...rightTargets.keys()]));
  const targetGroups: TargetGroupSemanticDiff[] = [];

  let totalPolicyChanges = 0;
  let addedTargets = 0;
  let removedTargets = 0;
  let addedFields = 0;
  let removedFields = 0;
  let modifiedFields = 0;
  let unchangedFields = 0;

  for (const tk of allKeys) {
    const lEntry = leftTargets.get(tk);
    const rEntry = rightTargets.get(tk);
    const lt = lEntry?.spec;
    const rt = rEntry?.spec;
    const tIdx = rEntry?.idx ?? lEntry?.idx ?? 0;
    const rawName = rt?.table || lt?.table || `目标表#${tIdx + 1}`;
    const displayName = showIdxSuffix ? `${rawName} (#${tIdx + 1})` : rawName;

    if (lt && !rt) {
      removedTargets++;
      const fDiffs: FieldSemanticDiff[] = (lt.fieldMappings || []).map((fm, fi) => ({
        key: `${tk}::${fm.targetCol?.trim() || `__row_${fi}`}`,
        targetTable: rawName,
        targetIdx: tIdx,
        targetCol: fm.targetCol?.trim() || `(待评估 #${fi + 1})`,
        status: 'removed',
        leftSpec: fm,
        attrChanges: [],
      }));
      removedFields += fDiffs.length;
      targetGroups.push({
        key: tk,
        targetIdx: tIdx,
        tableName: rawName,
        displayName,
        status: 'removed',
        leftTarget: lt,
        policyChanges: [],
        fieldDiffs: fDiffs,
        addedFieldCount: 0,
        removedFieldCount: fDiffs.length,
        modifiedFieldCount: 0,
        unchangedFieldCount: 0,
        applyLeftTargetToDraft: (draft) => {
          draft.targets.push(deepClone(lt));
          return draft;
        },
      });
      continue;
    }

    if (!lt && rt) {
      addedTargets++;
      const fDiffs: FieldSemanticDiff[] = (rt.fieldMappings || []).map((fm, fi) => ({
        key: `${tk}::${fm.targetCol?.trim() || `__row_${fi}`}`,
        targetTable: rawName,
        targetIdx: tIdx,
        targetCol: fm.targetCol?.trim() || `(待评估 #${fi + 1})`,
        status: 'added',
        rightSpec: fm,
        attrChanges: [],
      }));
      addedFields += fDiffs.length;
      targetGroups.push({
        key: tk,
        targetIdx: tIdx,
        tableName: rawName,
        displayName,
        status: 'added',
        rightTarget: rt,
        policyChanges: [],
        fieldDiffs: fDiffs,
        addedFieldCount: fDiffs.length,
        removedFieldCount: 0,
        modifiedFieldCount: 0,
        unchangedFieldCount: 0,
      });
      continue;
    }

    if (!lt || !rt) continue;

    const policyChanges: TargetPolicyChange[] = [];
    const pushPolicy = (
      pKey: string,
      label: string,
      lVal: string,
      rVal: string,
      withTokens: boolean,
      applyLeft?: (draft: MappingJobDsl) => MappingJobDsl
    ) => {
      if (lVal === rVal) return;
      policyChanges.push({
        key: `${tk}::policy::${pKey}`,
        label,
        leftText: lVal,
        rightText: rVal,
        tokenDiff: withTokens ? computeTokenDiff(lVal, rVal) : undefined,
        applyLeftToDraft: applyLeft,
      });
    };

    const findTargetInDraft = (draft: MappingJobDsl): TargetTableSpec | undefined => {
      return draft.targets[tIdx] || draft.targets.find((x) => x.table?.toLowerCase() === rawName.toLowerCase());
    };

    pushPolicy('pkStrategy', '主键与序列策略', formatPkStrategy(lt.pkStrategy), formatPkStrategy(rt.pkStrategy), false, (draft) => {
      const target = findTargetInDraft(draft);
      if (target && lt.pkStrategy) target.pkStrategy = deepClone(lt.pkStrategy);
      return draft;
    });
    pushPolicy('writeStrategy', '写入与清空策略', formatWriteStrategy(lt.writeStrategy), formatWriteStrategy(rt.writeStrategy), false, (draft) => {
      const target = findTargetInDraft(draft);
      if (target && lt.writeStrategy) target.writeStrategy = deepClone(lt.writeStrategy);
      return draft;
    });
    const lRoute = (lt.routeCondition || 'true').trim() || 'true';
    const rRoute = (rt.routeCondition || 'true').trim() || 'true';
    pushPolicy('routeCondition', '条件路由写入', lRoute, rRoute, true, (draft) => {
      const target = findTargetInDraft(draft);
      if (target) target.routeCondition = lt.routeCondition || 'true';
      return draft;
    });
    pushPolicy('rowExplode', '一列拆多行 (Explode)', formatExplode(lt.rowExplode), formatExplode(rt.rowExplode), false, (draft) => {
      const target = findTargetInDraft(draft);
      if (target) target.rowExplode = lt.rowExplode ? deepClone(lt.rowExplode) : undefined;
      return draft;
    });

    totalPolicyChanges += policyChanges.length;

    // Field mappings diff
    const lFmMap = new Map<string, FieldMappingSpec>();
    const rFmMap = new Map<string, FieldMappingSpec>();
    (lt.fieldMappings || []).forEach((f, fi) => lFmMap.set((f.targetCol?.trim() || `__row_${fi}`).toLowerCase(), f));
    (rt.fieldMappings || []).forEach((f, fi) => rFmMap.set((f.targetCol?.trim() || `__row_${fi}`).toLowerCase(), f));
    const allColKeys = Array.from(new Set([...lFmMap.keys(), ...rFmMap.keys()]));

    const fieldDiffs: FieldSemanticDiff[] = [];
    let gAdded = 0;
    let gRemoved = 0;
    let gModified = 0;
    let gUnchanged = 0;

    for (const ck of allColKeys) {
      const lf = lFmMap.get(ck);
      const rf = rFmMap.get(ck);
      const isPendingKey = ck.startsWith('__row_');
      const pendingIdx = isPendingKey ? Number(ck.slice(6)) : -1;
      const colName =
        rf?.targetCol?.trim() ||
        lf?.targetCol?.trim() ||
        (isPendingKey && Number.isFinite(pendingIdx) ? `(待评估 #${pendingIdx + 1})` : ck);

      const pendingFingerprint = (spec: FieldMappingSpec): string =>
        [
          (spec.sourceCol || '').trim(),
          (spec.mode || 'DIRECT').trim().toUpperCase(),
          (spec.expr || '').trim(),
          spec.constVal ?? '',
          (spec.remark || '').trim(),
        ].join('|');

      const findFieldIdxInDraft = (
        target: TargetTableSpec,
        matchSpec?: FieldMappingSpec,
        allowIndexFallback = true
      ): number => {
        if (!isPendingKey) {
          return target.fieldMappings.findIndex(
            (x) => (x.targetCol || '').trim().toLowerCase() === colName.toLowerCase()
          );
        }
        if (matchSpec) {
          const targetFp = pendingFingerprint(matchSpec);
          const fpIdx = target.fieldMappings.findIndex(
            (x) => !(x.targetCol || '').trim() && pendingFingerprint(x) === targetFp
          );
          if (fpIdx >= 0) return fpIdx;
        }
        if (
          allowIndexFallback &&
          pendingIdx >= 0 &&
          pendingIdx < target.fieldMappings.length &&
          !(target.fieldMappings[pendingIdx]?.targetCol || '').trim()
        ) {
          return pendingIdx;
        }
        return -1;
      };

      if (lf && !rf) {
        gRemoved++;
        removedFields++;
        fieldDiffs.push({
          key: `${tk}::fm::${ck}`,
          targetTable: rawName,
          targetIdx: tIdx,
          targetCol: colName,
          status: 'removed',
          leftSpec: lf,
          attrChanges: [],
          applyLeftToDraft: (draft) => {
            const target = findTargetInDraft(draft);
            if (!target) return draft;
            const existIdx = findFieldIdxInDraft(target, lf, false);
            if (existIdx >= 0) target.fieldMappings[existIdx] = deepClone(lf);
            else target.fieldMappings.push(deepClone(lf));
            return draft;
          },
        });
      } else if (!lf && rf) {
        gAdded++;
        addedFields++;
        fieldDiffs.push({
          key: `${tk}::fm::${ck}`,
          targetTable: rawName,
          targetIdx: tIdx,
          targetCol: colName,
          status: 'added',
          rightSpec: rf,
          attrChanges: [],
          applyLeftToDraft: (draft) => {
            const target = findTargetInDraft(draft);
            if (!target) return draft;
            if (!isPendingKey) {
              target.fieldMappings = target.fieldMappings.filter(
                (x) => (x.targetCol || '').trim().toLowerCase() !== colName.toLowerCase()
              );
            } else {
              const existIdx = findFieldIdxInDraft(target, rf);
              if (existIdx >= 0) {
                target.fieldMappings.splice(existIdx, 1);
              }
            }
            return draft;
          },
        });
      } else if (lf && rf) {
        const { attrChanges, exprTokenDiff } = compareFieldSpecs(lf, rf);
        if (attrChanges.length > 0) {
          gModified++;
          modifiedFields++;
          fieldDiffs.push({
            key: `${tk}::fm::${ck}`,
            targetTable: rawName,
            targetIdx: tIdx,
            targetCol: colName,
            status: 'modified',
            leftSpec: lf,
            rightSpec: rf,
            attrChanges,
            exprTokenDiff,
            applyLeftToDraft: (draft) => {
              const target = findTargetInDraft(draft);
              if (!target) return draft;
              const existIdx = findFieldIdxInDraft(target, rf);
              if (existIdx >= 0) target.fieldMappings[existIdx] = deepClone(lf);
              else target.fieldMappings.push(deepClone(lf));
              return draft;
            },
          });
        } else {
          gUnchanged++;
          unchangedFields++;
          fieldDiffs.push({
            key: `${tk}::fm::${ck}`,
            targetTable: rawName,
            targetIdx: tIdx,
            targetCol: colName,
            status: 'unchanged',
            leftSpec: lf,
            rightSpec: rf,
            attrChanges: [],
          });
        }
      }
    }

    const groupChanged = policyChanges.length > 0 || gAdded > 0 || gRemoved > 0 || gModified > 0;
    targetGroups.push({
      key: tk,
      targetIdx: tIdx,
      tableName: rawName,
      displayName,
      status: groupChanged ? 'modified' : 'unchanged',
      leftTarget: lt,
      rightTarget: rt,
      policyChanges,
      fieldDiffs,
      addedFieldCount: gAdded,
      removedFieldCount: gRemoved,
      modifiedFieldCount: gModified,
      unchangedFieldCount: gUnchanged,
    });
  }

  const totalChanges =
    globalChanges.length +
    totalPolicyChanges +
    addedTargets +
    removedTargets +
    addedFields +
    removedFields +
    modifiedFields;

  return {
    summary: {
      totalChanges,
      globalChanges: globalChanges.length,
      targetPolicyChanges: totalPolicyChanges,
      addedTargets,
      removedTargets,
      addedFields,
      removedFields,
      modifiedFields,
      unchangedFields,
    },
    globalChanges,
    targetGroups,
  };
}

function formatFieldReviewSuffix(fm?: FieldMappingSpec, includeConfirmedStatus = false): string {
  if (!fm) return '';
  const parts: string[] = [];
  const rev = normReviewStatus(fm);
  if (rev !== 'CONFIRMED' || includeConfirmedStatus) {
    parts.push(`[${REVIEW_STATUS_LABELS[rev] || rev}]`);
  }
  const rem = (fm.remark || '').trim().replace(/\s+/g, ' ');
  if (rem) {
    const shortRem = rem.length > 60 ? `${rem.slice(0, 58)}…` : rem;
    parts.push(`备注:${shortRem}`);
  }
  return parts.length > 0 ? ` · ${parts.join(' ')}` : '';
}

export function formatFieldShort(
  fm?: FieldMappingSpec,
  options?: { includeConfirmedStatus?: boolean }
): string {
  if (!fm) return '（无）';
  const mode = normMode(fm);
  const label = FIELD_MODE_LABELS[mode] || mode;
  const reviewSuffix = formatFieldReviewSuffix(fm, Boolean(options?.includeConfirmedStatus));
  if (mode === 'EXPR') return `[${label}] ${fm.expr || '(空)'}${reviewSuffix}`;
  if (mode === 'CONST') return `[${label}] "${fm.constVal ?? ''}"${reviewSuffix}`;
  if (mode === 'DICT') {
    return `[${label}] ${fm.sourceCol || '(空)'} -> ${fm.dictCode || '(未选)'}${fm.defaultVal ? ` (默认:${fm.defaultVal})` : ''}${reviewSuffix}`;
  }
  const clean = fm.transforms && fm.transforms.length > 0 ? ` · 清洗:${fm.transforms.join(',')}` : '';
  const exceed = fm.onExceedLen === 'TRUNCATE' ? ' · 自动截断' : '';
  return `[${label}] ${fm.sourceCol || '(空)'}${clean}${exceed}${reviewSuffix}`;
}

export function generateSemanticDiffMarkdown(
  jobName: string,
  leftLabel: string,
  rightLabel: string,
  result: SemanticDslDiffResult
): string {
  const lines: string[] = [];
  lines.push(`# 映射配置变更评审单 · ${jobName || '未命名任务'}`);
  lines.push('');
  lines.push(`- **基准版本（左）**：${leftLabel}`);
  lines.push(`- **对比版本（右）**：${rightLabel}`);
  lines.push(
    `- **变更概览**：共 ${result.summary.totalChanges} 处变更（+${result.summary.addedFields} 新增字段 / -${result.summary.removedFields} 删除字段 / ~${result.summary.modifiedFields} 修改字段 / ${result.summary.globalChanges + result.summary.targetPolicyChanges} 策略变更）`
  );
  lines.push('');

  if (result.globalChanges.length > 0) {
    lines.push('## 1. 来源与全局策略变更');
    lines.push('');
    lines.push('| 分类 | 配置项 | 变更前 | 变更后 |');
    lines.push('| --- | --- | --- | --- |');
    result.globalChanges.forEach((g) => {
      const esc = (s: string) => s.replace(/\|/g, '\\|').replace(/\n/g, ' ');
      lines.push(`| ${g.section} | ${g.label} | \`${esc(g.leftText)}\` | \`${esc(g.rightText)}\` |`);
    });
    lines.push('');
  }

  result.targetGroups.forEach((tg) => {
    if (tg.status === 'unchanged') return;
    lines.push(`## 目标表：\`${tg.displayName}\` (${tg.status})`);
    lines.push('');
    if (tg.policyChanges.length > 0) {
      lines.push('### 表级策略变更');
      tg.policyChanges.forEach((p) => {
        lines.push(`- **${p.label}**：\`${p.leftText}\` → \`${p.rightText}\``);
      });
      lines.push('');
    }
    const changedFields = tg.fieldDiffs.filter((f) => f.status !== 'unchanged');
    if (changedFields.length > 0) {
      lines.push('### 字段映射变更');
      lines.push('');
      lines.push('| 目标列 | 变更类型 | 变更前 | 变更后 |');
      lines.push('| --- | --- | --- | --- |');
      changedFields.forEach((f) => {
        const esc = (s: string) => s.replace(/\|/g, '\\|').replace(/\n/g, ' ');
        const tag = f.status === 'added' ? '新增' : f.status === 'removed' ? '删除' : '修改';
        const includeConfirmedStatus =
          f.status === 'modified' && f.attrChanges.some((a) => a.attr === '审阅状态');
        const leftShort = formatFieldShort(f.leftSpec, { includeConfirmedStatus });
        const rightShort = formatFieldShort(f.rightSpec, { includeConfirmedStatus });
        lines.push(`| \`${f.targetCol}\` | ${tag} | \`${esc(leftShort)}\` | \`${esc(rightShort)}\` |`);
      });
      lines.push('');
    }
  });

  return lines.join('\n');
}
