import React from 'react';
import type { TableSummary } from '../../types/migrator';

export interface DualSelectOption {
  value: string;
  label: string;
  metaType?: string;
  comment?: string;
  primaryKey?: boolean;
  nullable?: boolean;
  plainFont?: boolean;
  alreadyUsed?: boolean;
  searchText: string;
}

export interface GroupedDualSelectOption {
  label: React.ReactNode;
  title: string;
  options: DualSelectOption[];
}

export interface ColumnOptionInput {
  value: string;
  displayName: string;
  nativeType?: string;
  canonicalType?: string;
  length?: number;
  precision?: number;
  scale?: number;
  nullable?: boolean;
  primaryKey?: boolean;
  comment?: string;
}

const NO_LENGTH_TYPES = [
  'DATE',
  'DATETIME',
  'TIME',
  'TIMESTAMP',
  'CLOB',
  'NCLOB',
  'BLOB',
  'TEXT',
  'MEDIUMTEXT',
  'LONGTEXT',
  'LONG',
  'BIGINT',
  'INT',
  'INTEGER',
  'SMALLINT',
  'TINYINT',
  'INT2',
  'INT4',
  'INT8',
  'BOOLEAN',
  'BOOL',
  'BIT',
  'FLOAT',
  'FLOAT4',
  'FLOAT8',
  'DOUBLE',
  'REAL',
  'JSON',
  'JSONB',
  'UUID',
  'BYTEA',
  'XMLTYPE',
];

export function formatColumnType(col?: {
  nativeType?: string;
  canonicalType?: string;
  length?: number;
  precision?: number;
  scale?: number;
}): string {
  if (!col) return '';
  const nt = (col.nativeType || col.canonicalType || '').trim();
  if (!nt) return '';
  if (nt.includes('(')) {
    return nt;
  }
  const upper = nt.toUpperCase();
  if (col.precision && col.precision > 0 && col.scale && col.scale > 0) {
    return `${nt}(${col.precision},${col.scale})`;
  }
  if (NO_LENGTH_TYPES.some((t) => upper === t || upper.startsWith('TIMESTAMP'))) {
    return nt;
  }
  if (
    (upper.startsWith('NUMBER') || upper.startsWith('DEC') || upper.startsWith('NUMERIC')) &&
    col.precision &&
    col.precision > 0
  ) {
    return `${nt}(${col.precision})`;
  }
  if (col.length && col.length > 0) {
    return `${nt}(${col.length})`;
  }
  return nt;
}

export function buildTableSelectOptions(tables: TableSummary[]): DualSelectOption[] {
  return tables.map((t) => {
    const metaType =
      typeof t.estimatedRows === 'number' && t.estimatedRows >= 0
        ? `约 ${t.estimatedRows.toLocaleString()} 行`
        : undefined;
    return {
      value: t.tableName,
      label: t.tableName,
      metaType,
      comment: t.comment || undefined,
      searchText: `${t.tableName} ${t.comment || ''}`.toLowerCase(),
    };
  });
}

export function buildColumnSelectOptions(cols: ColumnOptionInput[]): DualSelectOption[] {
  return cols.map((c) => {
    const metaType = formatColumnType(c);
    return {
      value: c.value,
      label: c.displayName,
      metaType: metaType || undefined,
      comment: c.comment || undefined,
      primaryKey: c.primaryKey,
      nullable: c.nullable,
      searchText: `${c.displayName} ${c.value} ${c.comment || ''} ${metaType}${c.primaryKey ? ' pk 主键' : ''}`.toLowerCase(),
    };
  });
}

const FUZZY_SEP_RE = /[\s_\-./\\:,;()[\]{}<>→|]+/g;

export function matchesFuzzyFields(
  fields: Array<string | undefined | null>,
  rawQuery: string
): boolean {
  const q = rawQuery.trim().toLowerCase();
  if (!q) return true;
  const prepared = fields
    .filter((f): f is string => typeof f === 'string' && f.length > 0)
    .map((f) => {
      const lower = f.toLowerCase();
      return { lower, compact: lower.replace(FUZZY_SEP_RE, '') };
    });
  if (prepared.length === 0) return false;

  const matchToken = (tok: string): boolean => {
    const compactTok = tok.replace(FUZZY_SEP_RE, '');
    return prepared.some(
      (f) => f.lower.includes(tok) || (compactTok.length > 0 && f.compact.includes(compactTok))
    );
  };

  if (matchToken(q)) {
    return true;
  }

  const tokens = q.split(/\s+/).filter(Boolean);
  if (tokens.length > 1) {
    return tokens.every(matchToken);
  }
  return false;
}

export function buildGroupedTargetColumnOptions(
  cols: ColumnOptionInput[],
  mappedColNamesLower: Set<string>
): GroupedDualSelectOption[] {
  const unmappedReq: DualSelectOption[] = [];
  const unmappedOpt: DualSelectOption[] = [];
  const mapped: DualSelectOption[] = [];

  for (const c of cols) {
    const metaType = formatColumnType(c);
    const isMapped = mappedColNamesLower.has(c.value.toLowerCase());
    const opt: DualSelectOption = {
      value: c.value,
      label: c.displayName,
      metaType: metaType || undefined,
      comment: c.comment || undefined,
      primaryKey: c.primaryKey,
      nullable: c.nullable,
      alreadyUsed: isMapped,
      searchText: `${c.displayName} ${c.value} ${c.comment || ''} ${metaType}${c.primaryKey ? ' pk 主键' : ''}`.toLowerCase(),
    };
    if (isMapped) {
      mapped.push(opt);
    } else if (c.nullable === false) {
      unmappedReq.push(opt);
    } else {
      unmappedOpt.push(opt);
    }
  }

  const groups: GroupedDualSelectOption[] = [];
  if (unmappedReq.length > 0) {
    groups.push({
      title: '未映射 · 必填列',
      label: (
        <span style={{ color: 'var(--status-red-text)', fontWeight: 600, fontSize: 'var(--fs-2xs)' }}>
          未映射 · 必填列 ({unmappedReq.length})
        </span>
      ),
      options: unmappedReq,
    });
  }
  if (unmappedOpt.length > 0) {
    groups.push({
      title: '未映射 · 可选列',
      label: (
        <span style={{ color: 'var(--text-secondary)', fontWeight: 600, fontSize: 'var(--fs-2xs)' }}>
          未映射 · 可选列 ({unmappedOpt.length})
        </span>
      ),
      options: unmappedOpt,
    });
  }
  if (mapped.length > 0) {
    groups.push({
      title: '已映射列',
      label: (
        <span style={{ color: 'var(--text-subtle)', fontWeight: 500, fontSize: 'var(--fs-2xs)' }}>
          已映射列 ({mapped.length})
        </span>
      ),
      options: mapped,
    });
  }
  return groups;
}

export function filterDualOption(input: string, option?: DualSelectOption | GroupedDualSelectOption): boolean {
  if (!option || !('value' in option)) return false;
  return matchesFuzzyFields(
    [
      option.label,
      option.value,
      option.comment,
      option.metaType,
      option.searchText,
      option.primaryKey ? 'pk 主键' : undefined,
    ],
    input
  );
}

export function renderDualOption(opt: { data: DualSelectOption | GroupedDualSelectOption }) {
  const raw = opt.data;
  if (!raw || !('value' in raw)) return null;
  const d: DualSelectOption = raw;
  const isPromoted = !!d.metaType && d.metaType.startsWith('★');
  return (
    <div className="dual-option" style={d.alreadyUsed ? { opacity: 0.62 } : undefined}>
      <div className="dual-option-top">
        <span className={`dual-option-primary${d.plainFont ? ' is-plain' : ''}`} title={d.label}>
          {d.label}
        </span>
        <span className="dual-option-meta">
          {d.alreadyUsed && <span className="dual-option-badge-used">已用</span>}
          {d.primaryKey && <span className="dual-option-badge-pk">PK</span>}
          {d.nullable === false && (
            <span className="dual-option-badge-req" title="必填 (NOT NULL)">
              *
            </span>
          )}
          {d.metaType && (
            <span
              style={
                isPromoted
                  ? { color: 'var(--accent-blue-text)', fontWeight: 600 }
                  : undefined
              }
            >
              {d.metaType}
            </span>
          )}
        </span>
      </div>
      {d.comment && <div className="dual-option-secondary">{d.comment}</div>}
    </div>
  );
}

/**
 * Ant Design 5 Select `labelRender` factory that displays `tableName · 中文注释`
 * inside the closed Select box whenever the selected table has a comment.
 */
export function createTableLabelRender(commentMap: Record<string, string>) {
  return (props: { label: React.ReactNode; value: string | number }) => {
    const valStr = props.value !== undefined && props.value !== null ? String(props.value) : '';
    const comment = valStr ? commentMap[valStr.toLowerCase()] : undefined;
    if (!comment) {
      return (
        <span className="mono" title={valStr}>
          {props.label ?? valStr}
        </span>
      );
    }
    return (
      <span className="table-selected-label" title={`${valStr} · ${comment}`}>
        <span className="mono" style={{ flexShrink: 0 }}>
          {valStr}
        </span>
        <span className="table-selected-comment">· {comment}</span>
      </span>
    );
  };
}
