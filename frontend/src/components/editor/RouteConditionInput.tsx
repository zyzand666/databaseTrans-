import React, { useMemo, useRef, useState } from 'react';
import { Popconfirm, Popover, Tooltip, Typography } from 'antd';
import { BookOpen, CornerDownLeft, RotateCcw, Undo2 } from 'lucide-react';
import type { ColumnMeta } from '../../types/migrator';
import ExpressionEditor, {
  type ExpressionEditorHandle,
  type ExpressionValidationReport,
} from './ExpressionEditor';
import type {
  ExprContextVar,
  ExprDictOption,
  ExprSourceColumn,
  ExprTableOption,
  ExpressionCompletionContextData,
} from './expressionCompletions';

const { Text } = Typography;

export type RouteConditionSourceCol = ExprSourceColumn;

export interface RouteConditionInputProps {
  value?: string;
  onChange: (next: string) => void;
  onBlur?: () => void;
  sourceColumns: RouteConditionSourceCol[];
  sourceMode?: string;
  contextVars?: ExprContextVar[];
  dicts?: ExprDictOption[];
  targetTables?: ExprTableOption[];
  sourceTables?: ExprTableOption[];
  targetSchema?: string;
  sourceSchema?: string;
  loadTargetTableColumns?: (tableName: string, schema?: string) => Promise<ColumnMeta[]>;
  loadSourceTableColumns?: (tableName: string, schema?: string) => Promise<ColumnMeta[]>;
  idDomains?: string[];
  projectId?: string;
  sampleRows?: Record<string, unknown>[];
  onValidationChange?: (res: ExpressionValidationReport | null) => void;
}

interface ConditionExample {
  key: string;
  shortLabel: string;
  title: string;
  expr: string;
  desc: string;
  quick?: boolean;
}

function formatColRef(rawName: string, isJoin: boolean): string {
  if (!isJoin && rawName.includes('.')) {
    return rawName.slice(rawName.indexOf('.') + 1);
  }
  return rawName;
}

function pickSampleColumns(cols: RouteConditionSourceCol[], isJoin: boolean) {
  const findCol = (pred: (c: RouteConditionSourceCol) => boolean) => {
    const hit = cols.find(pred);
    return hit ? formatColRef(hit.name, isJoin) : undefined;
  };
  const fallbackAt = (idx: number, def: string) =>
    cols[idx] ? formatColRef(cols[idx].name, isJoin) : isJoin ? `t0.${def}` : def;

  const statusCol =
    findCol((c) => /(?:^|[._])(status|state|flag|type|kind|deleted|is_del|enable)/i.test(c.name)) ||
    findCol((c) => !c.primaryKey && c.canonicalType === 'STRING') ||
    fallbackAt(0, 'STATUS');

  const notNullCol =
    findCol((c) => /(?:^|[._])(id_card|mobile|phone|email|card|ext|remark|addr)/i.test(c.name)) ||
    findCol((c) => c.nullable !== false && !c.primaryKey) ||
    fallbackAt(1, 'ID_CARD');

  const numCol =
    findCol((c) => /(?:^|[._])(amount|amt|price|fee|money|total|count|num|qty|age|score)/i.test(c.name)) ||
    findCol(
      (c) =>
        !c.primaryKey &&
        ['INTEGER', 'BIGINT', 'DECIMAL', 'DOUBLE', 'FLOAT', 'NUMBER'].includes(
          (c.canonicalType || '').toUpperCase()
        )
    ) ||
    (isJoin ? 't0.AMOUNT' : 'AMOUNT');

  const strCol =
    findCol((c) => /(?:^|[._])(tag|tags|name|title|code|desc|remark|label)/i.test(c.name)) ||
    findCol((c) => c.canonicalType === 'STRING') ||
    fallbackAt(0, 'TAGS');

  return { statusCol, notNullCol, numCol, strCol };
}

export default function RouteConditionInput({
  value,
  onChange,
  onBlur,
  sourceColumns,
  sourceMode = 'SINGLE',
  contextVars,
  dicts,
  targetTables,
  sourceTables,
  targetSchema,
  sourceSchema,
  loadTargetTableColumns,
  loadSourceTableColumns,
  idDomains,
  projectId,
  sampleRows,
  onValidationChange,
}: RouteConditionInputProps) {
  const [popoverOpen, setPopoverOpen] = useState(false);
  const [undoValue, setUndoValue] = useState<string | null>(null);
  const editorRef = useRef<ExpressionEditorHandle | null>(null);
  const isJoin = sourceMode === 'JOIN';

  const displayColumns = useMemo(
    () =>
      sourceColumns.map((c) => ({
        ...c,
        refName: formatColRef(c.name, isJoin),
      })),
    [sourceColumns, isJoin]
  );

  const sampleCols = useMemo(() => pickSampleColumns(sourceColumns, isJoin), [sourceColumns, isJoin]);

  const editorContextData: ExpressionCompletionContextData = useMemo(
    () => ({
      mode: 'condition',
      sourceMode,
      sourceColumns,
      contextVars,
      dicts,
      targetTables,
      sourceTables,
      targetSchema,
      sourceSchema,
      loadTargetTableColumns,
      loadSourceTableColumns,
      idDomains,
    }),
    [
      sourceMode,
      sourceColumns,
      contextVars,
      dicts,
      targetTables,
      sourceTables,
      targetSchema,
      sourceSchema,
      loadTargetTableColumns,
      loadSourceTableColumns,
      idDomains,
    ]
  );

  const examples: ConditionExample[] = useMemo(
    () => [
      {
        key: 'all',
        shortLabel: '全部写入',
        title: '全部写入（默认）',
        expr: 'true',
        desc: '不筛选，所有源记录均写入当前目标表（留空效果相同）',
      },
      {
        key: 'not_null',
        shortLabel: '非空写入',
        title: '字段非空才写入',
        expr: `${sampleCols.notNullCol} != nil && ${sampleCols.notNullCol} != ''`,
        desc: '仅当字段非 NULL 且非空串时写入，常用于拆分扩展表/明细表',
        quick: true,
      },
      {
        key: 'equals',
        shortLabel: '按值筛选',
        title: '按状态 / 类型分流',
        expr: `${sampleCols.statusCol} == '1'`,
        desc: '仅写入等于指定值的记录；多表拆分时各目标表可配置互斥条件',
        quick: true,
      },
      {
        key: 'or_values',
        shortLabel: '多值满足',
        title: '多条件组合（且 / 或）',
        expr: `${sampleCols.statusCol} == '1' || ${sampleCols.statusCol} == '2'`,
        desc: '|| 表示满足任一条件，&& 表示同时满足多个条件',
        quick: true,
      },
      {
        key: 'exclude',
        shortLabel: '排除指定值',
        title: '排除作废 / 已删除记录',
        expr: `${sampleCols.statusCol} != nil && ${sampleCols.statusCol} != 'DELETED'`,
        desc: '跳过指定状态的数据，仅迁移有效记录',
      },
      {
        key: 'number_gt',
        shortLabel: '数值大于0',
        title: '数值范围过滤',
        expr: `${sampleCols.numCol} != nil && ${sampleCols.numCol} > 0`,
        desc: '支持 >、>=、<、<= 比较；建议先判断 != nil 避免空值报错',
        quick: true,
      },
      {
        key: 'contains',
        shortLabel: '包含关键字',
        title: '字符串包含匹配',
        expr: `${sampleCols.strCol} != nil && string.contains(${sampleCols.strCol}, 'VIP')`,
        desc: '支持 string.contains / string.startsWith 以及正则匹配 =~',
      },
    ],
    [sampleCols]
  );

  const quickExamples = useMemo(() => examples.filter((e) => e.quick), [examples]);

  const trimmed = (value ?? '').trim();
  const isCustomCondition = Boolean(trimmed && trimmed.toLowerCase() !== 'true');

  const handleApplyExample = (expr: string) => {
    if (isCustomCondition && trimmed !== expr.trim()) {
      setUndoValue(value ?? '');
    } else {
      setUndoValue(null);
    }
    onChange(expr);
    setPopoverOpen(false);
    window.setTimeout(() => editorRef.current?.focus(), 0);
  };

  const handleResetToAll = () => {
    if (isCustomCondition) {
      setUndoValue(value ?? '');
    }
    onChange('true');
  };

  const handleUndoOverwrite = () => {
    if (undoValue === null) return;
    const prev = undoValue;
    setUndoValue(null);
    onChange(prev);
    window.setTimeout(() => editorRef.current?.focus(), 0);
  };

  const handleEditorChange = (next: string) => {
    if (undoValue !== null && next !== value) {
      setUndoValue(null);
    }
    onChange(next);
  };

  const handleInsertColumn = (colName: string) => {
    const cur = (value ?? '').trim();
    if (!cur || cur.toLowerCase() === 'true') {
      onChange(`${colName} != nil`);
      window.setTimeout(() => editorRef.current?.focus(), 0);
    } else if (editorRef.current) {
      editorRef.current.insertAtCursor(colName);
    } else {
      onChange(`${value} ${colName}`);
    }
  };

  const popoverContent = (
    <div
      className="route-cond-popover"
      style={{ maxHeight: 'min(540px, calc(100vh - 120px))', overflowY: 'auto' }}
    >
      <div className="route-cond-popover-head">
        <div className="route-cond-popover-title">条件写入表达式样例</div>
        <div className="route-cond-popover-sub">
          返回 <span className="code-inline">true</span> 写入当前目标表，返回{' '}
          <span className="code-inline">false</span> 跳过该行；支持输入自动补全（空框聚焦即提示，也可输入{' '}
          <span className="code-inline">@</span> 或点右侧 <span className="code-inline">fx</span> 随时唤起，支持中文注释搜列）
        </div>
      </div>

      <div className="route-cond-example-list">
        {examples.map((item) => {
          const needsConfirm = isCustomCondition && trimmed !== item.expr.trim();
          const btn = (
            <button
              key={item.key}
              type="button"
              className="route-cond-example-item"
              onClick={needsConfirm ? undefined : () => handleApplyExample(item.expr)}
            >
              <div className="route-cond-example-top">
                <span className="route-cond-example-title">{item.title}</span>
                <span className="route-cond-example-action">
                  <CornerDownLeft size={11} strokeWidth={2} />
                  {needsConfirm ? '覆盖填入' : '填入'}
                </span>
              </div>
              <div className="route-cond-example-code mono">{item.expr}</div>
              <div className="route-cond-example-desc">{item.desc}</div>
            </button>
          );
          if (needsConfirm) {
            return (
              <Popconfirm
                key={item.key}
                title="将覆盖当前条件表达式"
                description="确认替换为该样例吗？覆盖后也可一键撤销。"
                okText="确认覆盖"
                cancelText="取消"
                onConfirm={() => handleApplyExample(item.expr)}
              >
                {btn}
              </Popconfirm>
            );
          }
          return btn;
        })}
      </div>

      <div className="route-cond-syntax-box">
        <div>
          <strong>语法要点：</strong>
          判空必须用 <span className="code-inline">nil</span>（而非 SQL 的{' '}
          <span className="code-inline">IS NOT NULL</span>），字符串用单引号{' '}
          <span className="code-inline">'...'</span>，逻辑用{' '}
          <span className="code-inline">&amp;&amp;</span> /{' '}
          <span className="code-inline">||</span> / <span className="code-inline">!</span>。
        </div>
        <div>
          <strong>字段引用：</strong>
          {isJoin ? (
            <>
              当前为多表关联（JOIN）模式，必须使用左侧「老库数据来源」中配置的<strong>真实表别名</strong>（如{' '}
              <span className="code-inline">{sampleCols.statusCol}</span>，输入别名和点号即可列出该表字段）；
            </>
          ) : (
            <>
              当前为{sourceMode === 'SINGLE' ? '单表' : sourceMode}模式，<strong>直接写列名即可</strong>（如{' '}
              <span className="code-inline">{sampleCols.statusCol}</span>，不区分大小写，无需表别名）；
            </>
          )}
          系统会自动校验语法并标示未识别字段。
        </div>
      </div>

      {displayColumns.length > 0 && (
        <div className="route-cond-cols-section">
          <div className="route-cond-cols-label">
            当前源表可用字段（点击插入，共 <span className="mono">{displayColumns.length}</span> 列）：
          </div>
          <div className="route-cond-cols-list">
            {displayColumns.map((c) => (
              <Tooltip
                key={c.name}
                title={c.comment ? `${c.refName}：${c.comment}（点击插入）` : `${c.refName}（点击插入）`}
              >
                <button
                  type="button"
                  className="route-cond-col-chip mono"
                  onClick={() => handleInsertColumn(c.refName)}
                >
                  {c.refName}
                </button>
              </Tooltip>
            ))}
          </div>
        </div>
      )}
    </div>
  );

  return (
    <div>
      <div className="editor-advanced-card-head">
        <div className="editor-advanced-card-title">
          <span>条件写入（分流过滤）</span>
          <span style={{ fontWeight: 400, color: 'var(--text-muted)' }}>
            默认 <span className="mono">true</span> 全部写入，支持自动补全
          </span>
        </div>
        <Popover
          open={popoverOpen}
          onOpenChange={setPopoverOpen}
          trigger="click"
          placement="bottomRight"
          styles={{ body: { padding: 0 } }}
          content={popoverContent}
        >
          <button type="button" className="route-cond-help-btn">
            <BookOpen size={12} strokeWidth={1.9} />
            <span>写法样例</span>
          </button>
        </Popover>
      </div>

      <ExpressionEditor
        ref={editorRef}
        value={value ?? ''}
        onChange={handleEditorChange}
        onBlur={onBlur}
        onValidationChange={onValidationChange}
        contextData={editorContextData}
        projectId={projectId}
        sampleRows={sampleRows}
        allowClear
        showInlineMessage
        placeholder={`留空或 true 全部写入；输入列名、@ 或点右侧 fx 提示，如 ${sampleCols.statusCol} == '1'`}
      />

      <div className="route-cond-quick-bar">
        <Text style={{ fontSize: 'var(--fs-xs)', color: 'var(--text-subtle)', flexShrink: 0 }}>快捷样例：</Text>
        {quickExamples.map((item) => {
          const needsConfirm = isCustomCondition && trimmed !== item.expr.trim();
          const chipBtn = (
            <button
              type="button"
              className="route-cond-chip"
              onClick={needsConfirm ? undefined : () => handleApplyExample(item.expr)}
            >
              {item.shortLabel}
            </button>
          );
          return (
            <Tooltip key={item.key} title={`${item.expr}（${item.desc}）`}>
              {needsConfirm ? (
                <Popconfirm
                  title={`确认覆盖为「${item.shortLabel}」？`}
                  description="当前已有自定义条件，覆盖后可通过「撤销覆盖」恢复。"
                  okText="确认覆盖"
                  cancelText="取消"
                  onConfirm={() => handleApplyExample(item.expr)}
                >
                  {chipBtn}
                </Popconfirm>
              ) : (
                chipBtn
              )}
            </Tooltip>
          );
        })}
        {isCustomCondition && (
          <Tooltip title="恢复为 true（全部写入）">
            <button
              type="button"
              className="route-cond-chip route-cond-chip-reset"
              onClick={handleResetToAll}
            >
              <RotateCcw size={10} strokeWidth={2} />
              <span>恢复全部</span>
            </button>
          </Tooltip>
        )}
        {undoValue !== null && (
          <Tooltip title={`恢复覆盖前的条件：${undoValue}`}>
            <button
              type="button"
              className="route-cond-chip"
              style={{
                borderColor: 'var(--accent-blue-border)',
                background: 'var(--accent-blue-soft)',
                color: 'var(--accent-blue-text)',
                display: 'inline-flex',
                alignItems: 'center',
                gap: 4,
              }}
              onClick={handleUndoOverwrite}
            >
              <Undo2 size={10} strokeWidth={2} />
              <span>撤销覆盖</span>
            </button>
          </Tooltip>
        )}
      </div>
    </div>
  );
}
