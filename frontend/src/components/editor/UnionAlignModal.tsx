import React, { useCallback, useEffect, useMemo, useRef, useState } from 'react';
import { Button, Checkbox, Drawer, Empty, Input, Modal, Popconfirm, Segmented, Select, Spin, Tooltip, message } from 'antd';
import {
  AlertTriangle,
  Check,
  CheckCircle2,
  Code2,
  Copy,
  GitMerge,
  Layers,
  Plus,
  RefreshCw,
  Search,
  Sparkles,
  Split,
  Tag,
  Trash2,
  Undo2,
} from 'lucide-react';
import { api } from '../../api/client';
import type {
  ColumnMeta,
  UnionAlignRow,
  UnionCellSpec,
  UnionColumnSpec,
} from '../../types/migrator';
import { KpiCard, StatusPill, type PillTone } from '../ui/GeistUI';
import { formatColumnType } from '../ui/MetaSelectOptions';

const IDENTIFIER_RE = /^[A-Za-z_][A-Za-z0-9_]*$/;

export interface UnionSourceTableEntry {
  table: string;
  schema?: string;
  whereClause?: string;
}

interface AlignRowState {
  uid: number;
  outputAlias: string;
  included: boolean;
  matchKind: 'exact' | 'fuzzy' | 'partial' | 'conflict' | 'const';
  confidence?: number | null;
  reason?: string;
  confirmed: boolean;
  canonicalType: string;
  autoCast: boolean;
  targetCol?: string | null;
  targetRequired: boolean;
  cells: UnionCellSpec[];
}

export interface UnionAlignModalProps {
  open: boolean;
  onClose: () => void;
  unionSources: UnionSourceTableEntry[];
  unionTableColsMap: Record<string, ColumnMeta[]>;
  existingUnionColumns?: UnionColumnSpec[];
  targetTableName?: string;
  targetColumns?: ColumnMeta[];
  sourceDbType?: string;
  onApply: (unionColumns: UnionColumnSpec[], options: { autoMatchTarget: boolean }) => void;
}

type FilterKey = 'all' | 'attention' | 'partial' | 'extra' | 'exact';
type IncludeFilterKey = 'all' | 'included' | 'excluded';

function normalizeTypeGroup(cm?: ColumnMeta): string {
  const c = (cm?.canonicalType || cm?.nativeType || '').toUpperCase();
  if (!c) return 'STRING';
  if (/(INT|DECIMAL|NUMERIC|NUMBER|FLOAT|DOUBLE|REAL|MONEY)/.test(c)) return 'NUMBER';
  if (/(DATE|TIME)/.test(c)) return 'DATE';
  if (/(BOOL|BIT)/.test(c)) return 'BOOLEAN';
  if (/(BLOB|BYTE|BINARY|RAW)/.test(c)) return 'BINARY';
  return 'STRING';
}

function sqlCastTypeForPreview(group: string, dbType?: string): string {
  const db = (dbType || '').toUpperCase();
  const g = (group || 'STRING').toUpperCase();
  if (db.includes('ORACLE') || db.includes('DM')) {
    if (g === 'NUMBER') return 'NUMBER';
    if (g === 'DATE') return 'TIMESTAMP';
    if (g === 'BOOLEAN') return 'NUMBER(1)';
    if (g === 'BINARY') return 'RAW(2000)';
    return 'VARCHAR2(4000)';
  }
  if (db.includes('MYSQL') || db.includes('MARIADB')) {
    if (g === 'NUMBER') return 'DECIMAL(38,6)';
    if (g === 'DATE') return 'DATETIME';
    if (g === 'BOOLEAN') return 'SIGNED';
    return 'CHAR(1024)';
  }
  if (db.includes('OPENGAUSS') || db.includes('POSTGRES') || db.includes('KINGBASE')) {
    if (g === 'NUMBER') return 'NUMERIC';
    if (g === 'DATE') return 'TIMESTAMP';
    if (g === 'BOOLEAN') return 'BOOLEAN';
    if (g === 'BINARY') return 'BYTEA';
    return 'VARCHAR';
  }
  if (g === 'NUMBER') return 'DECIMAL(38,6)';
  if (g === 'DATE') return 'TIMESTAMP';
  if (g === 'BOOLEAN') return 'BOOLEAN';
  if (g === 'BINARY') return 'VARBINARY(2000)';
  return 'VARCHAR(4000)';
}

function quoteIdentPreview(name: string, dbType?: string): string {
  const db = (dbType || '').toUpperCase();
  if (db.includes('MYSQL') || db.includes('MARIADB')) {
    return `\`${name}\``;
  }
  return `"${name}"`;
}

function defaultTagForTable(tableName: string, idx: number): string {
  const cleaned = (tableName || `SRC_${idx + 1}`).trim().toUpperCase();
  return cleaned;
}

export default function UnionAlignModal({
  open,
  onClose,
  unionSources,
  unionTableColsMap,
  existingUnionColumns,
  targetTableName,
  targetColumns = [],
  sourceDbType,
  onApply,
}: UnionAlignModalProps) {
  const [rows, setRows] = useState<AlignRowState[]>([]);
  const [loading, setLoading] = useState(false);
  const [dirty, setDirty] = useState(false);
  const [filterKey, setFilterKey] = useState<FilterKey>('all');
  const [includeFilter, setIncludeFilter] = useState<IncludeFilterKey>('all');
  const [searchText, setSearchText] = useState('');
  const [showSql, setShowSql] = useState(false);
  const [suggestedOriginCol, setSuggestedOriginCol] = useState<string | null>(null);
  const [flashUid, setFlashUid] = useState<number | null>(null);
  const [mergeUndoState, setMergeUndoState] = useState<{ prevRows: AlignRowState[]; desc: string } | null>(null);
  const [activeCellKey, setActiveCellKey] = useState<string | null>(null);

  const validSources = useMemo(
    () => unionSources.filter((u) => Boolean(u.table?.trim())),
    [unionSources]
  );

  // Per-table column lookup map: tableIndex -> Map<lowerName, ColumnMeta>
  const tableColMaps = useMemo(() => {
    return validSources.map((u) => {
      const m = new Map<string, ColumnMeta>();
      (unionTableColsMap[u.table] || []).forEach((c) => {
        m.set(c.name.toLowerCase(), c);
      });
      return m;
    });
  }, [validSources, unionTableColsMap]);

  const targetColMap = useMemo(() => {
    const m = new Map<string, ColumnMeta>();
    targetColumns.forEach((c) => m.set(c.name.toLowerCase(), c));
    return m;
  }, [targetColumns]);

  const triggerFlash = (uid: number) => {
    setFlashUid(uid);
    window.setTimeout(() => {
      setFlashUid((prev) => (prev === uid ? null : prev));
    }, 1200);
  };

  const runSmartAlign = useCallback(
    async (hydrateExisting: boolean) => {
      if (validSources.length < 2) {
        setRows([]);
        return;
      }
      setLoading(true);
      try {
        const res = await api.unionAlign({
          tables: validSources.map((u) => ({
            tableName: u.table,
            columns: unionTableColsMap[u.table] || [],
          })),
          targetTableName,
          targetColumns,
        });
        setSuggestedOriginCol(res.suggestedOriginCol || null);

        let uidSeq = 1;
        const canHydrate =
          hydrateExisting &&
          existingUnionColumns &&
          existingUnionColumns.length > 0 &&
          existingUnionColumns.every((uc) => (uc.cells?.length || 0) === validSources.length);

        if (canHydrate) {
          // Map target match info from smart align result by alias or source column signature
          const smartTargetByAlias = new Map<string, UnionAlignRow>();
          const smartTargetByCellSig = new Map<string, UnionAlignRow>();
          res.rows.forEach((sr) => {
            smartTargetByAlias.set(sr.outputAlias.toLowerCase(), sr);
            sr.cells.forEach((c, idx) => {
              if (c.kind === 'COLUMN' && c.value) {
                smartTargetByCellSig.set(`${idx}:${c.value.toLowerCase()}`, sr);
              }
            });
          });

          const usedPerTable: Array<Set<string>> = validSources.map(() => new Set<string>());
          const hydrated: AlignRowState[] = existingUnionColumns!.map((uc) => {
            const cells: UnionCellSpec[] = validSources.map((_, idx) => {
              const raw = uc.cells[idx];
              const kind = raw?.kind || 'NULL';
              const value = raw?.value || '';
              if (kind === 'COLUMN' && value) {
                usedPerTable[idx].add(value.toLowerCase());
              }
              return { kind, value };
            });

            // Resolve target match
            const directTgt = targetColMap.get((uc.outputAlias || '').toLowerCase());
            let matchedTgtName: string | null = directTgt ? directTgt.name : null;
            let matchedTgtReq = directTgt ? !directTgt.nullable : false;
            if (!matchedTgtName) {
              const byAlias = smartTargetByAlias.get((uc.outputAlias || '').toLowerCase());
              if (byAlias?.targetCol) {
                matchedTgtName = byAlias.targetCol;
                matchedTgtReq = byAlias.targetRequired;
              } else {
                for (let i = 0; i < cells.length; i++) {
                  if (cells[i].kind === 'COLUMN' && cells[i].value) {
                    const hit = smartTargetByCellSig.get(`${i}:${cells[i].value!.toLowerCase()}`);
                    if (hit?.targetCol) {
                      matchedTgtName = hit.targetCol;
                      matchedTgtReq = hit.targetRequired;
                      break;
                    }
                  }
                }
              }
            }

            const allConst = cells.every((c) => c.kind === 'CONST');
            const hasNull = cells.some((c) => c.kind === 'NULL');
            const colNames = cells.filter((c) => c.kind === 'COLUMN' && c.value).map((c) => c.value!.toLowerCase());
            const allSameColName = colNames.length === validSources.length && new Set(colNames).size === 1;

            return {
              uid: uidSeq++,
              outputAlias: uc.outputAlias,
              included: true,
              matchKind: allConst ? 'const' : hasNull ? 'partial' : allSameColName ? 'exact' : 'fuzzy',
              confidence: allSameColName ? 100 : null,
              reason: allConst ? '已保存的常量/来源标识列' : '已保存的对齐配置',
              confirmed: true,
              canonicalType: uc.canonicalType || 'STRING',
              autoCast: Boolean(uc.autoCast),
              targetCol: matchedTgtName,
              targetRequired: matchedTgtReq,
              cells,
            };
          });

          // Append any remaining source columns that were NOT in existingUnionColumns (unchecked so user can pick them)
          const existingAliasSet = new Set(hydrated.map((r) => r.outputAlias.toLowerCase()));
          res.rows.forEach((sr) => {
            const remainingCells: UnionCellSpec[] = sr.cells.map((c, idx) => {
              if (c.kind === 'COLUMN' && c.value && usedPerTable[idx].has(c.value.toLowerCase())) {
                return { kind: 'NULL', value: '' };
              }
              return { kind: c.kind, value: c.value || '' };
            });
            const hasAnyPhysical = remainingCells.some((c) => c.kind === 'COLUMN' && c.value);
            if (!hasAnyPhysical) return;

            let alias = sr.outputAlias;
            let n = 2;
            while (existingAliasSet.has(alias.toLowerCase())) {
              alias = `${sr.outputAlias}_${n++}`;
            }
            existingAliasSet.add(alias.toLowerCase());

            remainingCells.forEach((c, idx) => {
              if (c.kind === 'COLUMN' && c.value) {
                usedPerTable[idx].add(c.value.toLowerCase());
              }
            });

            hydrated.push({
              uid: uidSeq++,
              outputAlias: alias,
              included: false,
              matchKind: remainingCells.some((c) => c.kind === 'NULL') ? 'partial' : sr.matchKind,
              confidence: sr.confidence,
              reason: '未启用的源表候选列（勾选即可纳入合并）',
              confirmed: true,
              canonicalType: sr.canonicalType || 'STRING',
              autoCast: sr.autoCast,
              targetCol: sr.targetCol || null,
              targetRequired: sr.targetRequired,
              cells: remainingCells,
            });
          });

          setRows(hydrated);
        } else {
          const fresh: AlignRowState[] = res.rows.map((sr) => ({
            uid: uidSeq++,
            outputAlias: sr.outputAlias,
            included: sr.included,
            matchKind: sr.matchKind,
            confidence: sr.confidence,
            reason: sr.reason,
            confirmed: sr.confirmed,
            canonicalType: sr.canonicalType || 'STRING',
            autoCast: sr.autoCast,
            targetCol: sr.targetCol || null,
            targetRequired: sr.targetRequired,
            cells: sr.cells.map((c) => ({ kind: c.kind, value: c.value || '' })),
          }));
          setRows(fresh);
        }
      } catch (e: unknown) {
        message.error(e instanceof Error ? e.message : '智能字段识别失败');
      } finally {
        setLoading(false);
      }
    },
    [validSources, unionTableColsMap, targetTableName, targetColumns, existingUnionColumns, targetColMap]
  );

  const prevOpenRef = useRef(false);
  useEffect(() => {
    const wasOpen = prevOpenRef.current;
    prevOpenRef.current = open;
    if (open && !wasOpen) {
      setFilterKey('all');
      setIncludeFilter('all');
      setSearchText('');
      setDirty(false);
      setMergeUndoState(null);
      runSmartAlign(true);
    }
  }, [open, runSmartAlign]);

  // Derived row status computation
  const computeRowMeta = useCallback(
    (row: AlignRowState) => {
      const groups = new Set<string>();
      let colCount = 0;
      let nullCount = 0;
      let constCount = 0;
      const colNamesLower = new Set<string>();
      const missingTables: string[] = [];

      row.cells.forEach((cell, idx) => {
        if (cell.kind === 'COLUMN' && cell.value) {
          colCount += 1;
          colNamesLower.add(cell.value.toLowerCase());
          const meta = tableColMaps[idx]?.get(cell.value.toLowerCase());
          if (meta) {
            groups.add(normalizeTypeGroup(meta));
          }
        } else if (cell.kind === 'CONST') {
          constCount += 1;
        } else {
          nullCount += 1;
          if (validSources[idx]?.table) {
            missingTables.push(validSources[idx].table);
          }
        }
      });

      const hasConflict = groups.size > 1;
      const unifiedGroup = hasConflict
        ? row.autoCast
          ? 'STRING'
          : Array.from(groups)[0] || 'STRING'
        : groups.size === 1
          ? Array.from(groups)[0]
          : 'STRING';

      let code: 'exact' | 'fuzzy' | 'partial' | 'conflict' | 'const' = 'exact';
      let label = '完全对齐';
      let tone: PillTone = 'green';
      let needsReview = false;

      if (constCount === row.cells.length) {
        code = 'const';
        label = '常量/标识列';
        tone = 'violet';
      } else if (hasConflict) {
        code = 'conflict';
        label = row.autoCast ? '类型差异 · 已CAST' : '类型冲突';
        tone = 'red';
        needsReview = !row.confirmed || !row.autoCast;
      } else if (nullCount > 0) {
        code = 'partial';
        label = missingTables.length === 1 ? `${missingTables[0]} 缺` : `${nullCount} 张表缺列`;
        tone = 'amber';
      } else if (colCount === row.cells.length && colNamesLower.size === 1) {
        code = 'exact';
        label = '完全对齐';
        tone = 'green';
      } else if (colCount === row.cells.length) {
        if (row.confirmed) {
          code = 'exact';
          label = '已确认对齐';
          tone = 'green';
        } else {
          code = 'fuzzy';
          label = `智能推荐${row.confidence ? ` ${row.confidence}%` : ''}`;
          tone = 'blue';
          needsReview = true;
        }
      } else {
        code = 'const';
        label = '混合常量';
        tone = 'violet';
      }

      return { code, label, tone, hasConflict, needsReview, unifiedGroup, missingTables };
    },
    [tableColMaps, validSources]
  );

  // Memoize rowMeta per row uid so stats, visibleRows, previewSql, and table cells do O(1) lookup
  const rowMetaMap = useMemo(() => {
    const m = new Map<number, ReturnType<typeof computeRowMeta>>();
    rows.forEach((r) => {
      m.set(r.uid, computeRowMeta(r));
    });
    return m;
  }, [rows, computeRowMeta]);

  // Duplicate alias detection among included rows
  const aliasCounts = useMemo(() => {
    const m = new Map<string, number>();
    rows.forEach((r) => {
      if (!r.included) return;
      const k = (r.outputAlias || '').trim().toLowerCase();
      if (k) m.set(k, (m.get(k) || 0) + 1);
    });
    return m;
  }, [rows]);

  // Summary metrics
  const stats = useMemo(() => {
    const activeRows = rows.filter((r) => r.included);
    let attentionCount = 0;
    let fuzzyCount = 0;
    let conflictCount = 0;
    let uncastConflictCount = 0;
    let partialActiveCount = 0;
    let invalidAliasCount = 0;

    activeRows.forEach((r) => {
      const m = rowMetaMap.get(r.uid) || computeRowMeta(r);
      if (m.code === 'fuzzy') fuzzyCount += 1;
      if (m.hasConflict) {
        conflictCount += 1;
        if (!r.autoCast) uncastConflictCount += 1;
      }
      if (m.code === 'partial') partialActiveCount += 1;
      if (m.needsReview) attentionCount += 1;

      const a = (r.outputAlias || '').trim();
      if (!a || !IDENTIFIER_RE.test(a) || (aliasCounts.get(a.toLowerCase()) || 0) > 1) {
        invalidAliasCount += 1;
      }
    });

    const activeTargetSet = new Set(
      activeRows
        .map((r) => (r.targetCol || r.outputAlias || '').trim().toLowerCase())
        .filter(Boolean)
    );
    const reqCols = targetColumns.filter((c) => !c.nullable);
    const missingReqCols = reqCols.filter((c) => !activeTargetSet.has(c.name.toLowerCase()));
    const coveredTotal = targetColumns.filter((c) => activeTargetSet.has(c.name.toLowerCase())).length;

    const filterCounts = {
      all: rows.length,
      attention: rows.filter((r) => {
        const m = rowMetaMap.get(r.uid) || computeRowMeta(r);
        return m.code === 'fuzzy' || m.hasConflict || (m.code === 'partial' && Boolean(r.targetCol));
      }).length,
      partial: rows.filter((r) => (rowMetaMap.get(r.uid) || computeRowMeta(r)).code === 'partial').length,
      extra: rows.filter((r) => !r.targetCol).length,
      exact: rows.filter((r) => (rowMetaMap.get(r.uid) || computeRowMeta(r)).code === 'exact').length,
    };

    return {
      activeCount: activeRows.length,
      excludedCount: rows.length - activeRows.length,
      attentionCount,
      fuzzyCount,
      conflictCount,
      uncastConflictCount,
      partialActiveCount,
      invalidAliasCount,
      reqTotal: reqCols.length,
      missingReqCols,
      coveredTotal,
      targetTotal: targetColumns.length,
      filterCounts,
    };
  }, [rows, rowMetaMap, computeRowMeta, aliasCounts, targetColumns]);

  // Used column stats per table (for header readout)
  const usedColsPerTable = useMemo(() => {
    return validSources.map((_, tIdx) => {
      const s = new Set<string>();
      rows.forEach((r) => {
        if (!r.included) return;
        const c = r.cells[tIdx];
        if (c?.kind === 'COLUMN' && c.value) {
          s.add(c.value.toLowerCase());
        }
      });
      return s.size;
    });
  }, [rows, validSources]);

  // Live SQL Preview (skipped while collapsed so alias/cell edits incur zero SQL generation work)
  const previewSql = useMemo(() => {
    if (!showSql) return '';
    const active = rows.filter((r) => r.included);
    if (active.length === 0 || validSources.length === 0) {
      return '-- 请至少勾选 1 个合并输出字段';
    }
    const dbUpper = (sourceDbType || '').toUpperCase();
    const isMysql = dbUpper.includes('MYSQL') || dbUpper.includes('MARIADB');
    const isPg = dbUpper.includes('OPENGAUSS') || dbUpper.includes('POSTGRES') || dbUpper.includes('KINGBASE');

    return validSources
      .map((u, tIdx) => {
        const selectItems = active.map((r) => {
          const meta = rowMetaMap.get(r.uid) || computeRowMeta(r);
          const alias = quoteIdentPreview((r.outputAlias || 'unnamed').trim(), sourceDbType);
          const cell = r.cells[tIdx] || { kind: 'NULL', value: '' };
          if (cell.kind === 'COLUMN' && cell.value) {
            const cm = tableColMaps[tIdx]?.get(cell.value.toLowerCase());
            const quotedCol = quoteIdentPreview(cell.value, sourceDbType);
            const needCast = r.autoCast && cm && normalizeTypeGroup(cm) !== meta.unifiedGroup;
            if (needCast) {
              return `  CAST(${quotedCol} AS ${sqlCastTypeForPreview(meta.unifiedGroup, sourceDbType)}) AS ${alias}`;
            }
            return `  ${quotedCol} AS ${alias}`;
          }
          if (cell.kind === 'CONST') {
            const val = cell.value || '';
            if (meta.unifiedGroup === 'NUMBER' && !r.autoCast && /^[+-]?\d+(\.\d+)?$/.test(val.trim())) {
              return `  ${val.trim()} AS ${alias}`;
            }
            const escaped = val.replace(/'/g, "''");
            return isPg
              ? `  CAST('${escaped}' AS VARCHAR) AS ${alias}`
              : `  '${escaped}' AS ${alias}`;
          }
          if (isMysql) {
            return `  NULL AS ${alias}`;
          }
          const repMeta = r.cells
            .map((c, ci) => (c.kind === 'COLUMN' && c.value ? tableColMaps[ci]?.get(c.value.toLowerCase()) : undefined))
            .find(Boolean);
          const repNative = (repMeta?.nativeType || '').toUpperCase();
          const repCanonical = (repMeta?.canonicalType || '').toUpperCase();
          if (!r.autoCast && repMeta) {
            if (dbUpper.includes('ORACLE') || dbUpper.includes('DM')) {
              if (repNative.includes('NCLOB')) return `  TO_NCLOB(NULL) AS ${alias}`;
              if (repNative.includes('CLOB') || repCanonical === 'TEXT') return `  TO_CLOB(NULL) AS ${alias}`;
              if (repNative.includes('BLOB') || repCanonical === 'BLOB') return `  TO_BLOB(NULL) AS ${alias}`;
              if (repNative === 'DATE' || repCanonical === 'DATE') return `  CAST(NULL AS DATE) AS ${alias}`;
            } else if (repCanonical === 'DATE') {
              return `  CAST(NULL AS DATE) AS ${alias}`;
            }
          }
          return `  CAST(NULL AS ${sqlCastTypeForPreview(meta.unifiedGroup, sourceDbType)}) AS ${alias}`;
        });
        const tblRef = u.schema
          ? `${quoteIdentPreview(u.schema, sourceDbType)}.${quoteIdentPreview(u.table, sourceDbType)}`
          : quoteIdentPreview(u.table, sourceDbType);
        const wherePart = u.whereClause?.trim() ? `\nWHERE ${u.whereClause.trim()}` : '';
        return `SELECT\n${selectItems.join(',\n')}\nFROM ${tblRef}${wherePart}`;
      })
      .join('\nUNION ALL\n');
  }, [showSql, rows, validSources, sourceDbType, computeRowMeta, tableColMaps]);

  // Filtered rows
  const visibleRows = useMemo(() => {
    const q = searchText.trim().toLowerCase();
    return rows.filter((r) => {
      if (includeFilter === 'included' && !r.included) return false;
      if (includeFilter === 'excluded' && r.included) return false;

      const m = rowMetaMap.get(r.uid) || computeRowMeta(r);
      if (filterKey === 'attention' && !(m.code === 'fuzzy' || m.hasConflict || (m.code === 'partial' && Boolean(r.targetCol)))) {
        return false;
      }
      if (filterKey === 'partial' && m.code !== 'partial') return false;
      if (filterKey === 'extra' && r.targetCol) return false;
      if (filterKey === 'exact' && m.code !== 'exact') return false;

      if (q) {
        const parts: string[] = [r.outputAlias || '', r.targetCol || ''];
        r.cells.forEach((c, idx) => {
          if (c.value) parts.push(c.value);
          if (c.kind === 'COLUMN' && c.value) {
            const cm = tableColMaps[idx]?.get(c.value.toLowerCase());
            if (cm?.comment) parts.push(cm.comment);
          }
        });
        if (!parts.join(' ').toLowerCase().includes(q)) return false;
      }
      return true;
    });
  }, [rows, filterKey, includeFilter, searchText, rowMetaMap, computeRowMeta, tableColMaps]);

  const allVisibleIncluded = visibleRows.length > 0 && visibleRows.every((r) => r.included);
  const someVisibleIncluded = visibleRows.some((r) => r.included) && !allVisibleIncluded;

  // ==================== Row Mutation Handlers ====================
  const nextUid = () => rows.reduce((mx, r) => Math.max(mx, r.uid), 0) + 1;

  const handleRequestClose = () => {
    if (!dirty) {
      onClose();
      return;
    }
    Modal.confirm({
      title: '放弃未保存的列对齐修改？',
      content: '当前字段对齐方案尚未应用，关闭弹窗将丢失本次修改。',
      okText: '放弃修改',
      okButtonProps: { danger: true },
      cancelText: '继续编辑',
      onOk: () => {
        setDirty(false);
        onClose();
      },
    });
  };

  const handleToggleIncludeAllVisible = () => {
    const visibleUidSet = new Set(visibleRows.map((r) => r.uid));
    const nextIncluded = !allVisibleIncluded;
    setDirty(true);
    setRows((prev) =>
      prev.map((r) => (visibleUidSet.has(r.uid) ? { ...r, included: nextIncluded } : r))
    );
  };

  const handleToggleInclude = (uid: number) => {
    setDirty(true);
    setRows((prev) => prev.map((r) => (r.uid === uid ? { ...r, included: !r.included } : r)));
  };

  const handleAliasChange = (uid: number, val: string) => {
    setDirty(true);
    setRows((prev) =>
      prev.map((r) => {
        if (r.uid !== uid) return r;
        const hitTgt = targetColMap.get(val.trim().toLowerCase());
        return {
          ...r,
          outputAlias: val,
          targetCol: hitTgt ? hitTgt.name : null,
          targetRequired: hitTgt ? !hitTgt.nullable : false,
        };
      })
    );
  };

  const handleConfirmRow = (uid: number) => {
    setDirty(true);
    setRows((prev) => prev.map((r) => (r.uid === uid ? { ...r, confirmed: true } : r)));
    triggerFlash(uid);
  };

  const handleToggleAutoCast = (uid: number, checked: boolean) => {
    setDirty(true);
    setRows((prev) => prev.map((r) => (r.uid === uid ? { ...r, autoCast: checked } : r)));
  };

  const handleSplitRow = (uid: number) => {
    setDirty(true);
    setRows((prev) => {
      const idx = prev.findIndex((r) => r.uid === uid);
      if (idx < 0) return prev;
      const target = prev[idx];
      const physicalIdxs = target.cells
        .map((c, i) => (c.kind === 'COLUMN' && c.value ? i : -1))
        .filter((i) => i >= 0);
      if (physicalIdxs.length < 2) return prev;

      const usedAliases = new Set(prev.map((r) => r.outputAlias.toLowerCase()));
      const baseUid = prev.reduce((mx, r) => Math.max(mx, r.uid), 0);
      let offset = 1;

      const replacementRows: AlignRowState[] = physicalIdxs.map((tIdx, pos) => {
        const colName = target.cells[tIdx].value || '';
        const newCells: UnionCellSpec[] = validSources.map((_, i) =>
          i === tIdx ? { kind: 'COLUMN', value: colName } : { kind: 'NULL', value: '' }
        );
        let alias = pos === 0 ? target.outputAlias : colName;
        if (pos > 0) {
          let suffix = 2;
          while (usedAliases.has(alias.toLowerCase())) {
            alias = `${colName}_${suffix++}`;
          }
          usedAliases.add(alias.toLowerCase());
        }
        const hitTgt = targetColMap.get(alias.toLowerCase());
        return {
          uid: pos === 0 ? target.uid : baseUid + offset++,
          outputAlias: alias,
          included: target.included,
          matchKind: 'partial',
          confidence: null,
          reason: `已拆分为独立列（仅 ${validSources[tIdx]?.table} 有值，其余表补 NULL）`,
          confirmed: true,
          canonicalType: normalizeTypeGroup(tableColMaps[tIdx]?.get(colName.toLowerCase())),
          autoCast: false,
          targetCol: pos === 0 ? target.targetCol : hitTgt?.name || null,
          targetRequired: pos === 0 ? target.targetRequired : Boolean(hitTgt && !hitTgt.nullable),
          cells: newCells,
        };
      });

      const next = [...prev];
      next.splice(idx, 1, ...replacementRows);
      return next;
    });
    message.info('已将该行拆分为独立列，缺失源表自动补 NULL');
  };

  const handleCellChange = (uid: number, tIdx: number, encodedVal: string) => {
    setDirty(true);
    let mergedInfo: { prevRows: AlignRowState[]; desc: string } | null = null;

    setRows((prev) => {
      const rowIdx = prev.findIndex((r) => r.uid === uid);
      if (rowIdx < 0) return prev;
      const cur = prev[rowIdx];
      const nextCells = cur.cells.map((c, i) => {
        if (i !== tIdx) return c;
        if (encodedVal === '__NULL__') return { kind: 'NULL' as const, value: '' };
        if (encodedVal === '__CONST__') {
          return {
            kind: 'CONST' as const,
            value: defaultTagForTable(validSources[tIdx]?.table || '', tIdx),
          };
        }
        return { kind: 'COLUMN' as const, value: encodedVal };
      });

      // Check type conflict after change
      const groups = new Set<string>();
      nextCells.forEach((c, i) => {
        if (c.kind === 'COLUMN' && c.value) {
          const cm = tableColMaps[i]?.get(c.value.toLowerCase());
          if (cm) groups.add(normalizeTypeGroup(cm));
        }
      });
      const hasConflict = groups.size > 1;

      const updatedRow: AlignRowState = {
        ...cur,
        cells: nextCells,
        confirmed: true,
        autoCast: hasConflict ? true : cur.autoCast,
        canonicalType: hasConflict ? 'STRING' : groups.size === 1 ? Array.from(groups)[0] : cur.canonicalType,
      };

      // Smart auto-merge: if user picked a physical column that was solo in another partial row, merge it!
      if (encodedVal !== '__NULL__' && encodedVal !== '__CONST__') {
        const soloIdx = prev.findIndex((other) => {
          if (other.uid === uid) return false;
          const cellAtT = other.cells[tIdx];
          if (cellAtT?.kind !== 'COLUMN' || (cellAtT.value || '').toLowerCase() !== encodedVal.toLowerCase()) {
            return false;
          }
          // Every other table in `other` is NULL
          return other.cells.every((oc, oi) => oi === tIdx || oc.kind === 'NULL');
        });
        if (soloIdx >= 0) {
          const mergedFrom = prev[soloIdx];
          mergedInfo = {
            prevRows: prev,
            desc: `已将独立列「${encodedVal}」自动并入「${updatedRow.outputAlias}」`,
          };
          const next = prev
            .map((r) =>
              r.uid === uid
                ? {
                    ...updatedRow,
                    included: true,
                    reason: `已手动对齐并自动合并原独立行 ${mergedFrom.outputAlias}`,
                  }
                : r
            )
            .filter((_, idx) => idx !== soloIdx);
          return next;
        }
      }

      return prev.map((r) => (r.uid === uid ? updatedRow : r));
    });

    if (mergedInfo) {
      const info: { prevRows: AlignRowState[]; desc: string } = mergedInfo;
      setMergeUndoState(info);
      triggerFlash(uid);
      message.success(`智能合并：${info.desc}（可在上方一键撤销）`);
    }
  };

  const handleUndoMerge = () => {
    if (!mergeUndoState) return;
    setRows(mergeUndoState.prevRows);
    setMergeUndoState(null);
    message.info('已撤销上次自动合并');
  };

  const handleConstValueChange = (uid: number, tIdx: number, val: string) => {
    setDirty(true);
    setRows((prev) =>
      prev.map((r) => {
        if (r.uid !== uid) return r;
        const nextCells = r.cells.map((c, i) => (i === tIdx ? { ...c, value: val } : c));
        return { ...r, cells: nextCells };
      })
    );
  };

  const handleRemoveRow = (uid: number) => {
    setDirty(true);
    setRows((prev) => prev.filter((r) => r.uid !== uid));
  };

  // ==================== Preset Handlers ====================
  const applyPresetTargetNeeded = () => {
    if (targetColumns.length === 0) {
      message.warning('请先在右侧选择目标表，系统才能判断哪些列是目标表需要的');
      return;
    }
    setDirty(true);
    setRows((prev) => prev.map((r) => ({ ...r, included: Boolean(r.targetCol) })));
    message.success(`已按目标表 ${targetTableName} 筛选：仅保留目标表需要的列`);
  };

  const applyPresetIntersection = () => {
    setDirty(true);
    setRows((prev) =>
      prev.map((r) => ({
        ...r,
        included: r.cells.every((c) => c.kind === 'COLUMN' && Boolean(c.value)),
      }))
    );
    message.success('已切换为「仅保留各源表共有列」');
  };

  const applyPresetUnionAll = () => {
    setDirty(true);
    setRows((prev) => prev.map((r) => ({ ...r, included: true })));
    message.success('已启用全部并集字段，缺失侧自动补 NULL');
  };

  const handleConfirmAllFuzzy = () => {
    setDirty(true);
    let cnt = 0;
    setRows((prev) =>
      prev.map((r) => {
        if (!r.confirmed) {
          cnt += 1;
          return { ...r, confirmed: true };
        }
        return r;
      })
    );
    message.success(cnt > 0 ? `已批量确认 ${cnt} 项智能推荐对齐` : '当前无待确认项');
  };

  const handleAddOriginColumn = (forcedName?: string) => {
    const alias = forcedName || suggestedOriginCol || 'src_table_tag';
    const existing = rows.find((r) => r.outputAlias.toLowerCase() === alias.toLowerCase());
    setDirty(true);
    if (existing) {
      setRows((prev) => prev.map((r) => (r.uid === existing.uid ? { ...r, included: true } : r)));
      triggerFlash(existing.uid);
      message.info(`来源标识列「${alias}」已存在并已启用`);
      return;
    }
    const uid = nextUid();
    const hitTgt = targetColMap.get(alias.toLowerCase());
    const newRow: AlignRowState = {
      uid,
      outputAlias: alias,
      included: true,
      matchKind: 'const',
      confidence: null,
      reason: '来源标识列：合表后区分每行数据来自哪张源表（常量值可按需修改）',
      confirmed: true,
      canonicalType: 'STRING',
      autoCast: false,
      targetCol: hitTgt?.name || null,
      targetRequired: Boolean(hitTgt && !hitTgt.nullable),
      cells: validSources.map((u, idx) => ({
        kind: 'CONST',
        value: defaultTagForTable(u.table, idx),
      })),
    };
    setRows((prev) => [newRow, ...prev]);
    triggerFlash(uid);
    message.success(`已添加来源标识列「${alias}」`);
  };

  const handleAddConstColumn = () => {
    setDirty(true);
    const used = new Set(rows.map((r) => r.outputAlias.toLowerCase()));
    let seq = 1;
    let alias = 'const_col_1';
    while (used.has(alias)) {
      alias = `const_col_${++seq}`;
    }
    const uid = nextUid();
    const newRow: AlignRowState = {
      uid,
      outputAlias: alias,
      included: true,
      matchKind: 'const',
      confidence: null,
      reason: '自定义常量列：可分别为每张源表指定不同常量值',
      confirmed: true,
      canonicalType: 'STRING',
      autoCast: false,
      targetCol: null,
      targetRequired: false,
      cells: validSources.map((_, idx) => ({
        kind: 'CONST',
        value: String(idx + 1),
      })),
    };
    setRows((prev) => [newRow, ...prev]);
    triggerFlash(uid);
  };

  const handleApplyClick = (autoMatchTarget: boolean) => {
    const active = rows.filter((r) => r.included);
    if (active.length === 0) {
      message.warning('请至少勾选 1 个合并输出字段');
      return;
    }
    if (stats.invalidAliasCount > 0) {
      message.error('存在为空、格式不合法或重复的输出列名，请修正后再应用');
      return;
    }
    const result: UnionColumnSpec[] = active.map((r) => {
      const m = rowMetaMap.get(r.uid) || computeRowMeta(r);
      return {
        outputAlias: r.outputAlias.trim(),
        canonicalType: m.unifiedGroup,
        autoCast: r.autoCast,
        cells: r.cells.map((c) => ({
          kind: c.kind,
          value: c.kind === 'NULL' ? '' : c.value || '',
        })),
      };
    });
    setDirty(false);
    onApply(result, { autoMatchTarget });
  };

  const tableBaseColInfo = useMemo(() => {
    return validSources.map((u) => {
      const tblCols = unionTableColsMap[u.table] || [];
      return tblCols.map((c) => ({
        col: c,
        lower: c.name.toLowerCase(),
        baseLabel: `${c.name} [${formatColumnType(c)}]${c.comment ? ` · ${c.comment}` : ''}`,
        baseSearch: `${c.name} ${c.comment || ''} ${c.nativeType || ''}`,
      }));
    });
  }, [validSources, unionTableColsMap]);

  // Compute Select options ONLY for the single activeClick-to-Edit cell (avoids allocating rows*tables*cols = 160k+ objects per keystroke)
  const activeCellOptions = useMemo(() => {
    if (!activeCellKey) return [];
    const sep = activeCellKey.indexOf(':');
    if (sep < 0) return [];
    const activeUid = Number(activeCellKey.slice(0, sep));
    const tIdx = Number(activeCellKey.slice(sep + 1));
    if (Number.isNaN(activeUid) || Number.isNaN(tIdx)) return [];

    const baseCols = tableBaseColInfo[tIdx] || [];
    const assignedMap = new Map<string, { uid: number; outputAlias: string; canAutoMerge: boolean }>();
    rows.forEach((r) => {
      const c = r.cells[tIdx];
      if (c?.kind === 'COLUMN' && c.value) {
        const canAutoMerge = r.cells.every((oc, oi) => oi === tIdx || oc.kind === 'NULL');
        assignedMap.set(c.value.toLowerCase(), { uid: r.uid, outputAlias: r.outputAlias, canAutoMerge });
      }
    });

    const unassignedOpts: Array<{ value: string; label: string; search: string }> = [];
    const otherAssignedOpts: Array<{ value: string; label: string; search: string }> = [];
    for (const info of baseCols) {
      const owner = assignedMap.get(info.lower);
      if (!owner || owner.uid === activeUid) {
        unassignedOpts.push({
          value: info.col.name,
          label: info.baseLabel,
          search: info.baseSearch,
        });
      } else {
        otherAssignedOpts.push({
          value: info.col.name,
          label: `${info.col.name} (${owner.canAutoMerge ? '可自动合并' : `已在 ${owner.outputAlias}`})${info.col.comment ? ` · ${info.col.comment}` : ''}`,
          search: `${info.baseSearch} ${owner.outputAlias}`,
        });
      }
    }

    return [
      {
        label: '缺失 / 常量策略',
        options: [
          { value: '__NULL__', label: '∅ 补 NULL（缺失安全占位）', search: 'null 补空 缺失' },
          { value: '__CONST__', label: "'abc' 固定常量...", search: 'const 固定常量 标识' },
        ],
      },
      {
        label: `未分配的源列 (${unassignedOpts.length})`,
        options: unassignedOpts,
      },
      ...(otherAssignedOpts.length > 0
        ? [
            {
              label: '已在其他行的源列（选择可自动合并）',
              options: otherAssignedOpts,
            },
          ]
        : []),
    ];
  }, [activeCellKey, rows, tableBaseColInfo]);

  const filterTabs: Array<{ key: FilterKey; label: string }> = [
    { key: 'all', label: `全部字段 (${stats.filterCounts.all})` },
    { key: 'attention', label: `重点核对 (${stats.filterCounts.attention})` },
    { key: 'partial', label: `单表缺列 (${stats.filterCounts.partial})` },
    { key: 'extra', label: `目标无此列 (${stats.filterCounts.extra})` },
    { key: 'exact', label: `已对齐 (${stats.filterCounts.exact})` },
  ];

  return (
    <Drawer
      open={open}
      onClose={handleRequestClose}
      width="min(1320px, 96vw)"
      destroyOnClose
      styles={{ body: { padding: '14px 20px 16px' } }}
      title={
        <div style={{ display: 'flex', alignItems: 'center', justifyContent: 'space-between', paddingRight: 12 }}>
          <div style={{ display: 'flex', alignItems: 'center', gap: 10, flexWrap: 'wrap' }}>
            <GitMerge size={16} strokeWidth={2} color="var(--status-violet)" />
            <span style={{ fontWeight: 600, fontSize: 'var(--fs-md)' }}>纵向合并 · 智能字段对齐工作台</span>
            <StatusPill tone="violet" mono>
              UNION ALL
            </StatusPill>
            <span style={{ fontSize: 'var(--fs-xs)', color: 'var(--text-muted)' }}>
              {validSources.map((u) => u.table).join(' + ')}
              {targetTableName ? ` → ${targetTableName}` : ''}
            </span>
          </div>
        </div>
      }
      footer={
        <div style={{ display: 'flex', alignItems: 'center', justifyContent: 'space-between', gap: 12, flexWrap: 'wrap' }}>
          <div style={{ display: 'flex', alignItems: 'center', gap: 8 }}>
            <Button
              size="small"
              icon={<Code2 size={13} strokeWidth={1.9} style={{ verticalAlign: '-2px' }} />}
              onClick={() => setShowSql((v) => !v)}
            >
              {showSql ? '收起 SQL 预览' : '预览 UNION SQL'}
            </Button>
            {stats.invalidAliasCount > 0 ? (
              <StatusPill tone="red" dot>
                {stats.invalidAliasCount} 个输出列名无效或重复
              </StatusPill>
            ) : stats.uncastConflictCount > 0 ? (
              <StatusPill tone="amber" dot>
                {stats.uncastConflictCount} 处类型冲突未开启 CAST
              </StatusPill>
            ) : (
              <StatusPill tone="green" dot mono>
                每分支已对齐 {stats.activeCount} 列
              </StatusPill>
            )}
          </div>
          <div style={{ display: 'flex', alignItems: 'center', gap: 8 }}>
            <Button onClick={handleRequestClose}>取消</Button>
            <Button onClick={() => handleApplyClick(false)} disabled={stats.activeCount === 0}>
              仅应用对齐方案 ({stats.activeCount} 列)
            </Button>
            {targetTableName && targetColumns.length > 0 && (
              <Button
                type="primary"
                icon={<Sparkles size={14} strokeWidth={1.9} style={{ verticalAlign: '-2px' }} />}
                onClick={() => handleApplyClick(true)}
                disabled={stats.activeCount === 0}
              >
                应用并自动匹配目标表
              </Button>
            )}
          </div>
        </div>
      }
    >
      <Spin spinning={loading} tip="正在智能分析源表字段与目标表结构...">
        <div style={{ display: 'flex', flexDirection: 'column', gap: 12 }}>
          {/* 4-Card KPI Strip */}
          <div className="geist-kpi-grid" style={{ marginBottom: 0 }}>
            <KpiCard
              label="合并输出列数"
              value={stats.activeCount}
              sub={`已排除 ${stats.excludedCount} 列`}
              dotTone="blue"
            />
            <KpiCard
              label="重点核对项"
              value={stats.filterCounts.attention}
              sub={`${stats.fuzzyCount} 智能推荐 · ${stats.conflictCount} 类型差异`}
              dotTone={stats.filterCounts.attention > 0 ? 'amber' : 'green'}
              valueTone={stats.conflictCount > 0 ? 'amber' : 'default'}
            />
            <KpiCard
              label="单表缺列（补 NULL）"
              value={stats.partialActiveCount}
              sub="自动补位保证列数一致"
              dotTone={stats.partialActiveCount > 0 ? 'violet' : 'neutral'}
            />
            <KpiCard
              label={targetTableName ? `目标表 ${targetTableName} 覆盖` : '目标表覆盖'}
              value={targetColumns.length > 0 ? `${stats.coveredTotal}/${stats.targetTotal}` : '未选目标表'}
              sub={
                targetColumns.length > 0
                  ? `必填列 ${stats.reqTotal - stats.missingReqCols.length}/${stats.reqTotal}`
                  : '选定目标表后可智能标出所需列'
              }
              dotTone={stats.missingReqCols.length > 0 ? 'red' : 'green'}
              valueTone={stats.missingReqCols.length > 0 ? 'red' : 'green'}
            />
          </div>

          {/* Target Coverage Banner */}
          {targetColumns.length > 0 && stats.missingReqCols.length > 0 && (
            <div
              style={{
                display: 'flex',
                alignItems: 'center',
                justifyContent: 'space-between',
                gap: 12,
                flexWrap: 'wrap',
                padding: '8px 12px',
                borderRadius: 8,
                background: 'var(--status-amber-soft)',
                border: '1px solid var(--status-amber-border)',
                color: 'var(--status-amber-text)',
                fontSize: 'var(--fs-xs)',
              }}
            >
              <div style={{ display: 'flex', alignItems: 'center', gap: 6, flexWrap: 'wrap' }}>
                <AlertTriangle size={14} strokeWidth={2} />
                <strong>目标表必填列尚未覆盖：</strong>
                {stats.missingReqCols.map((c) => (
                  <span key={c.name} className="code-inline">
                    {c.name}
                    {c.comment ? ` (${c.comment})` : ''}
                  </span>
                ))}
              </div>
              {suggestedOriginCol && (
                <Button
                  size="small"
                  type="primary"
                  icon={<Tag size={12} strokeWidth={2} style={{ verticalAlign: '-1px' }} />}
                  onClick={() => handleAddOriginColumn(suggestedOriginCol)}
                >
                  一键补齐来源标识列 ({suggestedOriginCol})
                </Button>
              )}
            </div>
          )}

          {/* Toolbar: Presets & Filters */}
          <div
            style={{
              background: 'var(--bg-subtle)',
              border: '1px solid var(--border-default)',
              borderRadius: 8,
              padding: '10px 12px',
              display: 'flex',
              flexDirection: 'column',
              gap: 8,
            }}
          >
            <div style={{ display: 'flex', alignItems: 'center', justifyContent: 'space-between', flexWrap: 'wrap', gap: 8 }}>
              <div style={{ display: 'flex', alignItems: 'center', flexWrap: 'wrap', gap: 6 }}>
                <span style={{ fontSize: 'var(--fs-xs)', color: 'var(--text-muted)', fontWeight: 500 }}>一键策略：</span>
                {dirty ? (
                  <Popconfirm
                    title="重新智能识别将覆盖当前手工调整，确认继续？"
                    okText="确认重置"
                    cancelText="取消"
                    onConfirm={() => {
                      setDirty(true);
                      runSmartAlign(false);
                    }}
                  >
                    <Button size="small" icon={<RefreshCw size={12} strokeWidth={1.9} />}>
                      重新智能识别
                    </Button>
                  </Popconfirm>
                ) : (
                  <Button
                    size="small"
                    icon={<RefreshCw size={12} strokeWidth={1.9} />}
                    onClick={() => {
                      setDirty(true);
                      runSmartAlign(false);
                    }}
                  >
                    重新智能识别
                  </Button>
                )}
                {targetColumns.length > 0 &&
                  (dirty ? (
                    <Popconfirm
                      title="仅保留目标表需要的列将调整当前启用勾选状态，确认应用？"
                      okText="确认应用"
                      cancelText="取消"
                      onConfirm={applyPresetTargetNeeded}
                    >
                      <Button size="small">仅留目标表需要的列</Button>
                    </Popconfirm>
                  ) : (
                    <Button size="small" onClick={applyPresetTargetNeeded}>
                      仅留目标表需要的列
                    </Button>
                  ))}
                {dirty ? (
                  <Popconfirm
                    title="仅保留各表共有列将取消单表独有列的勾选，确认应用？"
                    okText="确认应用"
                    cancelText="取消"
                    onConfirm={applyPresetIntersection}
                  >
                    <Button size="small">仅留各表共有列</Button>
                  </Popconfirm>
                ) : (
                  <Button size="small" onClick={applyPresetIntersection}>
                    仅留各表共有列
                  </Button>
                )}
                <Button size="small" onClick={applyPresetUnionAll}>
                  保留全部并集 (缺列补 NULL)
                </Button>
                {stats.fuzzyCount > 0 && (
                  <Button
                    size="small"
                    icon={<CheckCircle2 size={12} strokeWidth={2} style={{ verticalAlign: '-1px' }} />}
                    onClick={handleConfirmAllFuzzy}
                  >
                    全部确认推荐 ({stats.fuzzyCount})
                  </Button>
                )}
              </div>
              <div style={{ display: 'flex', alignItems: 'center', gap: 6 }}>
                <Button
                  size="small"
                  icon={<Tag size={12} strokeWidth={1.9} style={{ verticalAlign: '-1px' }} />}
                  onClick={() => handleAddOriginColumn()}
                >
                  + 来源标识列
                </Button>
                <Button
                  size="small"
                  icon={<Plus size={12} strokeWidth={2} style={{ verticalAlign: '-1px' }} />}
                  onClick={handleAddConstColumn}
                >
                  常量列
                </Button>
              </div>
            </div>

            <div style={{ display: 'flex', alignItems: 'center', justifyContent: 'space-between', flexWrap: 'wrap', gap: 8 }}>
              <div style={{ display: 'flex', alignItems: 'center', flexWrap: 'wrap', gap: 6 }}>
                {filterTabs.map((t) => {
                  const active = filterKey === t.key;
                  return (
                    <button
                      key={t.key}
                      type="button"
                      onClick={() => setFilterKey(t.key)}
                      style={{
                        fontSize: 'var(--fs-xs)',
                        padding: '3px 10px',
                        borderRadius: 6,
                        cursor: 'pointer',
                        border: active ? '1px solid var(--brand-primary)' : '1px solid var(--border-default)',
                        background: active ? 'var(--brand-primary)' : 'var(--bg-surface)',
                        color: active ? 'var(--bg-canvas)' : 'var(--text-secondary)',
                        fontWeight: active ? 500 : 400,
                        transition: 'all 0.15s ease',
                      }}
                    >
                      {t.label}
                    </button>
                  );
                })}
              </div>
              <div style={{ display: 'flex', alignItems: 'center', gap: 8, flexWrap: 'wrap' }}>
                <Segmented
                  size="small"
                  value={includeFilter}
                  onChange={(v) => setIncludeFilter(v as IncludeFilterKey)}
                  options={[
                    { value: 'all', label: '全部' },
                    { value: 'included', label: `已启用 (${stats.activeCount})` },
                    { value: 'excluded', label: `已排除 (${stats.excludedCount})` },
                  ]}
                />
                <Input
                  size="small"
                  allowClear
                  value={searchText}
                  onChange={(e) => setSearchText(e.target.value)}
                  prefix={<Search size={13} strokeWidth={1.8} color="var(--text-subtle)" />}
                  placeholder="搜索列名、中文注释或目标列..."
                  style={{ width: 220 }}
                />
              </div>
            </div>
          </div>

          {mergeUndoState && (
            <div
              style={{
                display: 'flex',
                alignItems: 'center',
                justifyContent: 'space-between',
                gap: 10,
                padding: '6px 12px',
                borderRadius: 8,
                background: 'var(--accent-blue-soft)',
                border: '1px solid var(--accent-blue-border)',
                color: 'var(--accent-blue-text)',
                fontSize: 'var(--fs-xs)',
              }}
            >
              <span>智能合并：{mergeUndoState.desc}</span>
              <Button
                size="small"
                icon={<Undo2 size={12} strokeWidth={2} />}
                onClick={handleUndoMerge}
              >
                撤销合并
              </Button>
            </div>
          )}

          {/* Alignment Matrix Table (full-height Drawer viewport + sticky left/right columns) */}
          <div
            style={{
              border: '1px solid var(--border-default)',
              borderRadius: 8,
              background: 'var(--bg-surface)',
              overflow: 'auto',
              maxHeight: showSql ? 'max(300px, calc(100vh - 510px))' : 'max(380px, calc(100vh - 340px))',
            }}
          >
            {visibleRows.length === 0 ? (
              <div style={{ padding: '42px 0' }}>
                <Empty description="当前筛选条件下无字段" />
              </div>
            ) : (
              <table
                style={{
                  width: '100%',
                  tableLayout: 'fixed',
                  borderCollapse: 'collapse',
                  minWidth: 530 + validSources.length * 255,
                  fontSize: 'var(--fs-xs)',
                }}
              >
                <colgroup>
                  <col style={{ width: 62 }} />
                  <col style={{ width: 215 }} />
                  <col style={{ width: 175 }} />
                  {validSources.map((u, tIdx) => (
                    <col key={`col_${u.table}_${tIdx}`} style={{ width: 255 }} />
                  ))}
                  <col style={{ width: 88 }} />
                </colgroup>
                <thead>
                  <tr
                    style={{
                      position: 'sticky',
                      top: 0,
                      zIndex: 4,
                      background: 'var(--bg-subtle)',
                      borderBottom: '1px solid var(--border-default)',
                      color: 'var(--text-muted)',
                      textAlign: 'left',
                    }}
                  >
                    <th className="union-sticky-l1 union-matrix-head-sticky" style={{ padding: '9px 10px', fontWeight: 500, whiteSpace: 'nowrap' }}>
                      <Tooltip title={allVisibleIncluded ? '取消全选当前列表' : '全选当前列表'}>
                        <Checkbox
                          checked={allVisibleIncluded}
                          indeterminate={someVisibleIncluded}
                          onChange={handleToggleIncludeAllVisible}
                        >
                          <span style={{ fontSize: 'var(--fs-xs)', color: 'var(--text-muted)' }}>启用</span>
                        </Checkbox>
                      </Tooltip>
                    </th>
                    <th className="union-sticky-l2 union-matrix-head-sticky" style={{ padding: '9px 10px', fontWeight: 500, whiteSpace: 'nowrap' }}>对齐状态 &amp; 目标需求</th>
                    <th className="union-sticky-l3 union-matrix-head-sticky" style={{ padding: '9px 10px', fontWeight: 500, whiteSpace: 'nowrap' }}>合并输出列名</th>
                    {validSources.map((u, tIdx) => (
                      <th key={`${u.table}_${tIdx}`} style={{ padding: '9px 10px', fontWeight: 500, whiteSpace: 'nowrap' }}>
                        <div style={{ display: 'flex', alignItems: 'center', justifyContent: 'space-between', gap: 6 }}>
                          <span style={{ display: 'inline-flex', alignItems: 'center', gap: 5, minWidth: 0 }}>
                            <StatusPill tone="violet" mono>
                              #{tIdx + 1}
                            </StatusPill>
                            <span
                              className="mono"
                              style={{
                                color: 'var(--text-primary)',
                                fontWeight: 600,
                                overflow: 'hidden',
                                textOverflow: 'ellipsis',
                                whiteSpace: 'nowrap',
                              }}
                              title={u.table}
                            >
                              {u.table}
                            </span>
                          </span>
                          <span className="mono" style={{ color: 'var(--text-subtle)', flexShrink: 0 }}>
                            {usedColsPerTable[tIdx]}/{(unionTableColsMap[u.table] || []).length}
                          </span>
                        </div>
                      </th>
                    ))}
                    <th className="union-sticky-r union-matrix-head-sticky" style={{ padding: '9px 10px', fontWeight: 500, textAlign: 'right', whiteSpace: 'nowrap' }}>操作</th>
                  </tr>
                </thead>
                <tbody>
                  {visibleRows.map((row, rowVisIdx) => {
                    const meta = rowMetaMap.get(row.uid) || computeRowMeta(row);
                    const trimmedAlias = (row.outputAlias || '').trim();
                    const aliasDup = row.included && trimmedAlias && (aliasCounts.get(trimmedAlias.toLowerCase()) || 0) > 1;
                    const aliasInvalid = row.included && (!trimmedAlias || !IDENTIFIER_RE.test(trimmedAlias));
                    const physicalCount = row.cells.filter((c) => c.kind === 'COLUMN' && Boolean(c.value)).length;
                    const isFlashing = flashUid === row.uid;

                    return (
                      <tr
                        key={row.uid}
                        style={{
                          borderBottom: '1px solid var(--border-muted)',
                          opacity: row.included ? 1 : 0.48,
                          background: isFlashing ? 'var(--accent-blue-soft)' : 'transparent',
                          transition: 'background 0.35s ease, opacity 0.15s ease',
                          verticalAlign: 'top',
                        }}
                      >
                        {/* Include checkbox */}
                        <td className="union-sticky-l1" style={{ padding: '10px 10px' }}>
                          <div style={{ display: 'flex', alignItems: 'center', gap: 6, paddingTop: 4 }}>
                            <Checkbox checked={row.included} onChange={() => handleToggleInclude(row.uid)} />
                            <span className="mono" style={{ color: 'var(--text-subtle)' }}>
                              {rowVisIdx + 1}
                            </span>
                          </div>
                        </td>

                        {/* Status + Target badge + Reason */}
                        <td className="union-sticky-l2" style={{ padding: '10px 10px' }}>
                          <div style={{ display: 'flex', flexDirection: 'column', gap: 5 }}>
                            <div>
                              <StatusPill tone={meta.tone} dot={meta.hasConflict || meta.code === 'fuzzy'}>
                                {meta.label}
                              </StatusPill>
                            </div>
                            {targetColumns.length > 0 && (
                              <div>
                                {row.targetCol ? (
                                  <StatusPill tone={row.targetRequired ? 'red' : 'green'} mono>
                                    {row.targetRequired ? '目标必填' : '目标需要'} · {row.targetCol}
                                  </StatusPill>
                                ) : (
                                  <StatusPill tone="neutral">目标无此列 · 可跳过</StatusPill>
                                )}
                              </div>
                            )}
                            {row.reason && (
                              <div style={{ color: 'var(--text-muted)', lineHeight: 1.45 }}>{row.reason}</div>
                            )}
                          </div>
                        </td>

                        {/* Output Alias */}
                        <td className="union-sticky-l3" style={{ padding: '10px 10px' }}>
                          <Input
                            size="small"
                            className="mono"
                            status={aliasInvalid || aliasDup ? 'error' : undefined}
                            value={row.outputAlias}
                            onChange={(e) => handleAliasChange(row.uid, e.target.value)}
                            placeholder="输出列名"
                          />
                          {aliasInvalid && (
                            <div style={{ color: 'var(--status-red-text)', marginTop: 4 }}>列名需为合法标识符</div>
                          )}
                          {aliasDup && (
                            <div style={{ color: 'var(--status-red-text)', marginTop: 4 }}>输出列名重复</div>
                          )}
                          {meta.hasConflict && (
                            <div style={{ marginTop: 6 }}>
                              <Checkbox
                                checked={row.autoCast}
                                onChange={(e) => handleToggleAutoCast(row.uid, e.target.checked)}
                              >
                                <span style={{ fontSize: 'var(--fs-xs)', color: 'var(--status-red-text)' }}>
                                  自动 CAST 对齐类型
                                </span>
                              </Checkbox>
                            </div>
                          )}
                        </td>

                        {/* Source Table Cells (Click-to-Edit Select to eliminate 400+ mounted Selects) */}
                        {validSources.map((_u, tIdx) => {
                          const cell = row.cells[tIdx] || { kind: 'NULL', value: '' };
                          const curVal =
                            cell.kind === 'COLUMN' ? cell.value || '__NULL__' : cell.kind === 'CONST' ? '__CONST__' : '__NULL__';
                          const colMeta =
                            cell.kind === 'COLUMN' && cell.value
                              ? tableColMaps[tIdx]?.get(cell.value.toLowerCase())
                              : undefined;
                          const cellKey = `${row.uid}:${tIdx}`;
                          const isCellEditing = activeCellKey === cellKey;
                          const selectOptions = isCellEditing ? activeCellOptions : [];

                          return (
                            <td key={`${row.uid}_${tIdx}`} style={{ padding: '10px 10px' }}>
                              {isCellEditing ? (
                                <Select
                                  size="small"
                                  showSearch
                                  autoFocus
                                  defaultOpen
                                  style={{ width: '100%' }}
                                  className="mono"
                                  popupMatchSelectWidth={false}
                                  dropdownStyle={{ minWidth: 320, maxWidth: 440 }}
                                  value={curVal}
                                  options={selectOptions}
                                  filterOption={(input, opt) => {
                                    const s = (opt as { search?: string; label?: string })?.search || String(opt?.label || '');
                                    return s.toLowerCase().includes(input.trim().toLowerCase());
                                  }}
                                  onBlur={() => setActiveCellKey(null)}
                                  onChange={(val) => {
                                    handleCellChange(row.uid, tIdx, val);
                                    setActiveCellKey(null);
                                  }}
                                />
                              ) : (
                                <div
                                  className={`fm-light-box${cell.kind === 'NULL' ? ' is-warning' : ''}`}
                                  onClick={() => setActiveCellKey(cellKey)}
                                  title="点击切换该源表映射列 / 补 NULL / 常量"
                                >
                                  <span className={`mono fm-light-text${cell.kind === 'NULL' ? ' is-placeholder' : ''}`}>
                                    {cell.kind === 'COLUMN'
                                      ? cell.value || 'NULL (缺失补空)'
                                      : cell.kind === 'CONST'
                                        ? `常量: ${cell.value || '(空)'}`
                                        : 'NULL (缺失补空)'}
                                  </span>
                                </div>
                              )}
                              {cell.kind === 'COLUMN' && colMeta && (
                                <div
                                  style={{
                                    display: 'flex',
                                    alignItems: 'center',
                                    justifyContent: 'space-between',
                                    gap: 6,
                                    marginTop: 4,
                                    color: 'var(--text-muted)',
                                  }}
                                >
                                  <span
                                    style={{
                                      overflow: 'hidden',
                                      textOverflow: 'ellipsis',
                                      whiteSpace: 'nowrap',
                                      maxWidth: 150,
                                    }}
                                    title={colMeta.comment}
                                  >
                                    {colMeta.comment || '—'}
                                  </span>
                                  <span className="mono" style={{ color: 'var(--text-subtle)', flexShrink: 0 }}>
                                    {formatColumnType(colMeta)}
                                  </span>
                                </div>
                              )}
                              {cell.kind === 'NULL' && (
                                <div style={{ marginTop: 4, color: 'var(--status-amber-text)' }}>
                                  该表无此列 · SQL 自动补 NULL
                                </div>
                              )}
                              {cell.kind === 'CONST' && (
                                <div style={{ marginTop: 6 }}>
                                  <Input
                                    size="small"
                                    className="mono"
                                    addonBefore="常量"
                                    value={cell.value}
                                    placeholder="输入常量值"
                                    onChange={(e) => handleConstValueChange(row.uid, tIdx, e.target.value)}
                                  />
                                </div>
                              )}
                            </td>
                          );
                        })}

                        {/* Row Actions */}
                        <td className="union-sticky-r" style={{ padding: '10px 10px', textAlign: 'right' }}>
                          <div style={{ display: 'flex', flexDirection: 'column', alignItems: 'flex-end', gap: 5 }}>
                            {meta.needsReview && (
                              <Button
                                size="small"
                                icon={<Check size={12} strokeWidth={2.2} style={{ verticalAlign: '-1px' }} />}
                                onClick={() => handleConfirmRow(row.uid)}
                              >
                                确认
                              </Button>
                            )}
                            {physicalCount >= 2 && (
                              <Tooltip title="将各源表字段拆成独立行（缺失侧自动补 NULL）">
                                <Button
                                  size="small"
                                  icon={<Split size={12} strokeWidth={1.9} style={{ verticalAlign: '-1px' }} />}
                                  onClick={() => handleSplitRow(row.uid)}
                                >
                                  拆分
                                </Button>
                              </Tooltip>
                            )}
                            {meta.code === 'const' && (
                              <Popconfirm
                                title={`确认删除常量列「${row.outputAlias || '未命名'}」？`}
                                okText="确认删除"
                                cancelText="取消"
                                okButtonProps={{ danger: true }}
                                placement="topRight"
                                onConfirm={() => handleRemoveRow(row.uid)}
                              >
                                <Tooltip title="删除常量列" placement="bottom">
                                  <Button
                                    size="small"
                                    danger
                                    type="text"
                                    aria-label={`删除常量列 ${row.outputAlias || ''}`}
                                    icon={<Trash2 size={13} strokeWidth={1.8} style={{ verticalAlign: '-2px' }} />}
                                  />
                                </Tooltip>
                              </Popconfirm>
                            )}
                          </div>
                        </td>
                      </tr>
                    );
                  })}
                </tbody>
              </table>
            )}
          </div>

          {/* Subtle Interaction Hint */}
          <div style={{ display: 'flex', alignItems: 'center', gap: 6, color: 'var(--text-subtle)', fontSize: 'var(--fs-xs)' }}>
            <Layers size={13} strokeWidth={1.8} />
            <span>
              提示：若算法未自动配对某两个不同名字段，直接在其中一行的空白源表下拉框里选择另一张表的字段，系统会自动把两行合并对齐；若误配，点击「拆分」即可分开。
            </span>
          </div>

          {/* Collapsible Real-time SQL Preview */}
          {showSql && (
            <div style={{ position: 'relative' }}>
              <div style={{ display: 'flex', justifyContent: 'space-between', alignItems: 'center', marginBottom: 6 }}>
                <span style={{ fontSize: 'var(--fs-xs)', fontWeight: 600, color: 'var(--text-secondary)' }}>
                  实时 UNION ALL SQL 预览（{sourceDbType || 'ANSI SQL'}）
                </span>
                <Button
                  size="small"
                  icon={<Copy size={12} strokeWidth={1.8} style={{ verticalAlign: '-1px' }} />}
                  onClick={() => {
                    if (navigator.clipboard && window.isSecureContext) {
                      navigator.clipboard.writeText(previewSql).then(() => message.success('SQL 已复制')).catch(() => message.error('复制失败'));
                    } else {
                      const ta = document.createElement('textarea');
                      ta.value = previewSql;
                      ta.style.position = 'fixed';
                      ta.style.opacity = '0';
                      document.body.appendChild(ta);
                      ta.select();
                      document.execCommand('copy');
                      document.body.removeChild(ta);
                      message.success('SQL 已复制');
                    }
                  }}
                >
                  复制 SQL
                </Button>
              </div>
              <pre
                className="terminal-box mono"
                style={{
                  margin: 0,
                  maxHeight: 190,
                  overflow: 'auto',
                  whiteSpace: 'pre',
                  fontSize: 'var(--fs-xs)',
                  lineHeight: 1.55,
                }}
              >
                {previewSql}
              </pre>
            </div>
          )}
        </div>
      </Spin>
    </Drawer>
  );
}
