import type { ColumnMeta, MappingJobDsl } from '../../types/migrator';
import type { MappingValidationIssue } from './mappingValidator';
import { syncRouteGuardForTarget } from './sourceIntentCodec';

export interface QuickFixAction {
  label: string;
  description: string;
  /** True if safe to include in "One-Click Fix All Safe Issues" */
  safeForBatch: boolean;
  apply: (draft: MappingJobDsl) => boolean;
}

/**
 * Translate common SQL boolean habits inside Aviator expressions while preserving quoted strings.
 */
export function autoFixSqlHabitsToAviator(expr: string, mode: 'condition' | 'expr'): string {
  if (!expr) return expr;
  const segments: Array<{ isStr: boolean; text: string }> = [];
  const re = /('(?:\\.|''|[^'])*'|"(?:\\.|""|[^"])*")/g;
  let last = 0;
  let m: RegExpExecArray | null;
  while ((m = re.exec(expr)) !== null) {
    if (m.index > last) segments.push({ isStr: false, text: expr.slice(last, m.index) });
    segments.push({ isStr: true, text: m[0] });
    last = re.lastIndex;
  }
  if (last < expr.length) segments.push({ isStr: false, text: expr.slice(last) });

  return segments
    .map((seg) => {
      if (seg.isStr) return seg.text;
      let s = seg.text;
      s = s.replace(/\bIS\s+NOT\s+NULL\b/gi, '!= nil');
      s = s.replace(/\bIS\s+NULL\b/gi, '== nil');
      s = s.replace(/\bAND\b/gi, '&&');
      s = s.replace(/\bOR\b/gi, '||');
      if (mode === 'condition') {
        s = s.replace(/(?<![=!<>])=(?![=~])/g, '==');
      }
      return s;
    })
    .join('');
}

function getTargetColMeta(
  dsl: MappingJobDsl,
  targetIdx: number,
  targetCol: string | undefined,
  targetColsMap: Record<string, ColumnMeta[]>
): ColumnMeta | undefined {
  if (!targetCol) return undefined;
  const tbl = dsl.targets[targetIdx]?.table;
  if (!tbl) return undefined;
  const cols = targetColsMap[tbl] || [];
  const low = targetCol.toLowerCase();
  return cols.find((c) => c.name.toLowerCase() === low);
}

export function getQuickFixForIssue(
  issue: MappingValidationIssue,
  dsl: MappingJobDsl | null,
  targetColsMap: Record<string, ColumnMeta[]>
): QuickFixAction | null {
  if (!dsl) return null;
  const loc = issue.location;

  // 1. Date -> short string: add FORMAT_DATE(yyyy-MM-dd) or FORMAT_DATE(yyyyMMdd)
  if (issue.code === 'FIELD_DATE_TO_SHORT_STRING_RISK' && loc.area === 'field_mapping') {
    const fm = dsl.targets[loc.targetIdx]?.fieldMappings?.[loc.rowIdx];
    const meta = getTargetColMeta(dsl, loc.targetIdx, fm?.targetCol, targetColsMap);
    const fmt = meta?.length && meta.length < 10 ? 'FORMAT_DATE(yyyyMMdd)' : 'FORMAT_DATE(yyyy-MM-dd)';
    return {
      label: `加 ${fmt}`,
      description: `在清洗规则中追加 ${fmt}，避免 19 位默认日期超长`,
      safeForBatch: true,
      apply: (draft) => {
        const row = draft.targets[loc.targetIdx]?.fieldMappings?.[loc.rowIdx];
        if (!row) return false;
        const trs = Array.isArray(row.transforms) ? [...row.transforms] : [];
        if (trs.some((t) => t.toUpperCase().startsWith('FORMAT_DATE'))) return false;
        row.transforms = [...trs, fmt];
        return true;
      },
    };
  }

  // 2. Fixed-length CHAR trailing space risk: add TRIM
  if (issue.code === 'FIELD_CHAR_PADDING_RISK' && loc.area === 'field_mapping') {
    return {
      label: '加去空格 (TRIM)',
      description: '在清洗规则首位追加 TRIM 去除定长 CHAR 尾空格',
      safeForBatch: true,
      apply: (draft) => {
        const row = draft.targets[loc.targetIdx]?.fieldMappings?.[loc.rowIdx];
        if (!row) return false;
        const trs = Array.isArray(row.transforms) ? [...row.transforms] : [];
        if (trs.some((t) => t.toUpperCase() === 'TRIM')) return false;
        row.transforms = ['TRIM', ...trs];
        return true;
      },
    };
  }

  // 3. Length exceed / CLOB->VARCHAR / CHAR->BYTE risk: set TRUNCATE
  if (issue.code === 'FIELD_LENGTH_EXCEED_RISK' && loc.area === 'field_mapping') {
    return {
      label: '改为自动截断',
      description: '将该列超长处理策略调整为「自动截断 (TRUNCATE)」',
      safeForBatch: false, // Truncation is a data decision, let user confirm per item or explicitly click
      apply: (draft) => {
        const row = draft.targets[loc.targetIdx]?.fieldMappings?.[loc.rowIdx];
        if (!row || row.onExceedLen === 'TRUNCATE') return false;
        row.onExceedLen = 'TRUNCATE';
        return true;
      },
    };
  }

  // 4. Conflicting transforms (e.g. EMPTY_TO_NULL on NOT NULL or opposing pairs)
  if (issue.code === 'FIELD_TRANSFORM_CONFLICT' && loc.area === 'field_mapping') {
    return {
      label: '移除冲突规则',
      description: '自动移除互斥或与非空约束冲突的清洗规则',
      safeForBatch: true,
      apply: (draft) => {
        const row = draft.targets[loc.targetIdx]?.fieldMappings?.[loc.rowIdx];
        if (!row || !Array.isArray(row.transforms)) return false;
        const before = row.transforms.length;
        const up = row.transforms.map((x) => x.toUpperCase());
        let next = [...row.transforms];
        if (up.includes('EMPTY_TO_NULL')) {
          next = next.filter((x) => x.toUpperCase() !== 'EMPTY_TO_NULL');
        } else if (up.includes('UPPER') && up.includes('LOWER')) {
          next = next.filter((x) => x.toUpperCase() !== 'LOWER');
        } else if (up.includes('YUAN_TO_FEN') && up.includes('FEN_TO_YUAN')) {
          next = next.filter((x) => x.toUpperCase() !== 'FEN_TO_YUAN');
        }
        row.transforms = next;
        return next.length !== before;
      },
    };
  }

  // 5. SQL habits in Aviator expressions (IS NOT NULL / AND / OR / single =)
  if (
    issue.code === 'FIELD_EXPR_SYNTAX' &&
    loc.area === 'field_mapping'
  ) {
    const rawExpr = dsl.targets[loc.targetIdx]?.fieldMappings?.[loc.rowIdx]?.expr || '';
    const fixed = autoFixSqlHabitsToAviator(rawExpr, 'expr');
    if (fixed !== rawExpr) {
      return {
        label: '转译为 Aviator 语法',
        description: `自动替换为：${fixed}`,
        safeForBatch: true,
        apply: (draft) => {
          const row = draft.targets[loc.targetIdx]?.fieldMappings?.[loc.rowIdx];
          if (!row || !row.expr) return false;
          const next = autoFixSqlHabitsToAviator(row.expr, 'expr');
          if (next === row.expr) return false;
          row.expr = next;
          return true;
        },
      };
    }
  }

  if (issue.code === 'ROUTE_COND_SYNTAX' && loc.area === 'target') {
    const rawRc = dsl.targets[loc.targetIdx]?.routeCondition || '';
    const fixed = autoFixSqlHabitsToAviator(rawRc, 'condition');
    if (fixed !== rawRc) {
      return {
        label: '转译为 Aviator 语法',
        description: `自动替换为：${fixed}`,
        safeForBatch: true,
        apply: (draft) => {
          const tgt = draft.targets[loc.targetIdx];
          if (!tgt || !tgt.routeCondition) return false;
          const prevRc = tgt.routeCondition;
          const next = autoFixSqlHabitsToAviator(tgt.routeCondition, 'condition');
          if (next === tgt.routeCondition) return false;
          tgt.routeCondition = next;
          syncRouteGuardForTarget(draft, loc.targetIdx, next, prevRc);
          return true;
        },
      };
    }
  }

  if (issue.code === 'CTX_VAR_EXPR_SYNTAX' && loc.area === 'source_advanced' && typeof loc.index === 'number') {
    const rawExpr = dsl.contextVars?.[loc.index]?.expr || '';
    const fixed = autoFixSqlHabitsToAviator(rawExpr, 'expr');
    if (fixed !== rawExpr) {
      return {
        label: '转译为 Aviator 语法',
        description: `自动替换为：${fixed}`,
        safeForBatch: true,
        apply: (draft) => {
          const cv = draft.contextVars?.[loc.index!];
          if (!cv || !cv.expr) return false;
          const next = autoFixSqlHabitsToAviator(cv.expr, 'expr');
          if (next === cv.expr) return false;
          cv.expr = next;
          return true;
        },
      };
    }
  }

  // 6. Primary key strategy mismatch
  if (issue.code === 'PK_STRATEGY_MISMATCH' && loc.area === 'field_mapping') {
    const tgt = dsl.targets[loc.targetIdx];
    const pkMode = tgt?.pkStrategy?.mode || 'KEEP_SOURCE';
    if (pkMode === 'ALLOC_AUTO_INC') {
      const tblName = tgt?.table || 'target_table';
      return {
        label: `改为 seqNext('${tblName}')`,
        description: '将主键列切换为自定义公式并自动分配表自增序列 ID',
        safeForBatch: false,
        apply: (draft) => {
          const row = draft.targets[loc.targetIdx]?.fieldMappings?.[loc.rowIdx];
          if (!row) return false;
          row.mode = 'EXPR';
          row.expr = `seqNext('${tblName}')`;
          return true;
        },
      };
    }
    if (pkMode === 'EXPR') {
      return {
        label: '切换主键为公式模式',
        description: '将主键列取值方式切换为「自定义公式」',
        safeForBatch: false,
        apply: (draft) => {
          const row = draft.targets[loc.targetIdx]?.fieldMappings?.[loc.rowIdx];
          if (!row) return false;
          row.mode = 'EXPR';
          if (!row.expr) {
            row.expr = `seqNext('${draft.targets[loc.targetIdx]?.table || 'target_table'}')`;
          }
          return true;
        },
      };
    }
  }

  // 7. Duplicate target table with TRUNCATE on second tab
  if (issue.code === 'TARGET_DUP_TABLE_TRUNCATE' && loc.area === 'target') {
    return {
      label: '改为保留追加',
      description: '防止后续页签清空前序已写入数据',
      safeForBatch: true,
      apply: (draft) => {
        const tgt = draft.targets[loc.targetIdx];
        if (!tgt?.writeStrategy) return false;
        tgt.writeStrategy.preCleanMode = 'NONE';
        return true;
      },
    };
  }

  // 8. Empty constant on NOT NULL column
  if (issue.code === 'FIELD_CONST_EMPTY_ON_NOT_NULL' && loc.area === 'field_mapping') {
    const fm = dsl.targets[loc.targetIdx]?.fieldMappings?.[loc.rowIdx];
    const meta = getTargetColMeta(dsl, loc.targetIdx, fm?.targetCol, targetColsMap);
    const ct = (meta?.canonicalType || '').toUpperCase();
    const isNum = ['INT', 'BIGINT', 'DECIMAL', 'FLOAT', 'DOUBLE', 'NUMBER', 'SMALLINT', 'TINYINT'].includes(ct);
    const fallbackVal = isNum ? '0' : ' ';
    return {
      label: isNum ? '填默认常量 0' : '填默认空格',
      description: `为非空列填入安全默认常量（${isNum ? '0' : '单个空格'}）`,
      safeForBatch: false,
      apply: (draft) => {
        const row = draft.targets[loc.targetIdx]?.fieldMappings?.[loc.rowIdx];
        if (!row) return false;
        row.constVal = fallbackVal;
        return true;
      },
    };
  }

  // 9. Number -> String precision risk or String -> Number risk: suggest TRIM / STRIP_TRAILING_ZERO
  if (issue.code === 'FIELD_TYPE_MISMATCH_RISK' && loc.area === 'field_mapping') {
    if (issue.title.includes('文本直连数值')) {
      return {
        label: '加去空格 (TRIM)',
        description: '先去除首尾空格降低数值转换失败风险',
        safeForBatch: true,
        apply: (draft) => {
          const row = draft.targets[loc.targetIdx]?.fieldMappings?.[loc.rowIdx];
          if (!row) return false;
          const trs = Array.isArray(row.transforms) ? [...row.transforms] : [];
          if (trs.some((t) => t.toUpperCase() === 'TRIM')) return false;
          row.transforms = ['TRIM', ...trs];
          return true;
        },
      };
    }
  }

  // 10. Precision shrink on DECIMAL: add TO_DECIMAL(scale)
  if (issue.code === 'FIELD_PRECISION_SHRINK_RISK' && loc.area === 'field_mapping') {
    const fm = dsl.targets[loc.targetIdx]?.fieldMappings?.[loc.rowIdx];
    const meta = getTargetColMeta(dsl, loc.targetIdx, fm?.targetCol, targetColsMap);
    if (meta && typeof meta.scale === 'number' && meta.scale >= 0 && meta.scale <= 6) {
      const rule = meta.scale === 0 ? 'TO_LONG' : `TO_DECIMAL(${meta.scale})`;
      return {
        label: `加 ${rule}`,
        description: `按目标列小数位自动规范化数值精度`,
        safeForBatch: false,
        apply: (draft) => {
          const row = draft.targets[loc.targetIdx]?.fieldMappings?.[loc.rowIdx];
          if (!row) return false;
          const trs = Array.isArray(row.transforms) ? [...row.transforms] : [];
          if (trs.some((t) => t.toUpperCase() === rule.toUpperCase())) return false;
          row.transforms = [...trs, rule];
          return true;
        },
      };
    }
  }

  return null;
}

export function countSafeBatchFixes(
  issues: MappingValidationIssue[],
  dsl: MappingJobDsl | null,
  targetColsMap: Record<string, ColumnMeta[]>
): number {
  if (!dsl) return 0;
  let count = 0;
  for (const issue of issues) {
    const fix = getQuickFixForIssue(issue, dsl, targetColsMap);
    if (fix?.safeForBatch) count += 1;
  }
  return count;
}

export function applyAllSafeQuickFixes(
  issues: MappingValidationIssue[],
  draft: MappingJobDsl,
  targetColsMap: Record<string, ColumnMeta[]>
): number {
  let fixedCount = 0;
  for (const issue of issues) {
    const fix = getQuickFixForIssue(issue, draft, targetColsMap);
    if (fix?.safeForBatch) {
      if (fix.apply(draft)) {
        fixedCount += 1;
      }
    }
  }
  return fixedCount;
}
