import React, { useEffect, useMemo, useState } from 'react';
import { Button, Drawer, Empty, Input, Popconfirm, Space, Tooltip } from 'antd';
import { AlertCircle, ArrowRight, CheckCircle2, Plus, Search } from 'lucide-react';
import type { SourceColumnProfile } from '../../types/migrator';
import { StatusPill } from '../ui/GeistUI';
import { formatColumnType } from '../ui/MetaSelectOptions';
import type { GridSourceColMeta } from './FieldMappingGrid';

interface UnmappedSourceDrawerProps {
  open: boolean;
  onClose: () => void;
  targetTableName?: string;
  allSourceCols: GridSourceColMeta[];
  usedSourceColsLower: Set<string>;
  sourceProfileByCol: Map<string, SourceColumnProfile>;
  isSingleMode: boolean;
  onMapSourceCol: (sourceColName: string) => void;
  onMapAllUnmapped: (sourceColNames: string[]) => void;
}

const UnmappedSourceDrawer = React.memo(function UnmappedSourceDrawer({
  open,
  onClose,
  targetTableName,
  allSourceCols,
  usedSourceColsLower,
  sourceProfileByCol,
  isSingleMode,
  onMapSourceCol,
  onMapAllUnmapped,
}: UnmappedSourceDrawerProps) {
  const [keyword, setKeyword] = useState('');

  useEffect(() => {
    if (!open) {
      setKeyword('');
    }
  }, [open]);

  const unmappedCols = useMemo(() => {
    return allSourceCols.filter((c) => {
      const fullLower = c.name.toLowerCase();
      const bare = c.name.includes('.') ? c.name.slice(c.name.indexOf('.') + 1) : c.name;
      const bareLower = bare.toLowerCase();
      if (usedSourceColsLower.has(fullLower)) return false;
      if (isSingleMode && usedSourceColsLower.has(bareLower)) return false;
      return true;
    });
  }, [allSourceCols, usedSourceColsLower, isSingleMode]);

  const filtered = useMemo(() => {
    const q = keyword.trim().toLowerCase();
    if (!q) return unmappedCols;
    return unmappedCols.filter(
      (c) =>
        c.name.toLowerCase().includes(q) ||
        (c.comment || '').toLowerCase().includes(q) ||
        (c.nativeType || '').toLowerCase().includes(q)
    );
  }, [unmappedCols, keyword]);

  const consumedCount = allSourceCols.length - unmappedCols.length;
  const consumedPct = allSourceCols.length > 0 ? Math.round((consumedCount / allSourceCols.length) * 100) : 100;

  const handleBatchAppend = () => {
    onMapAllUnmapped(filtered.map((c) => c.name));
    onClose();
  };

  const targetDisplay = targetTableName?.trim() || '当前目标表';

  return (
    <Drawer
      open={open}
      onClose={onClose}
      width="min(560px, 92vw)"
      destroyOnHidden
      title={
        <Space size={8} wrap>
          <span>源表字段消费审计（防漏迁）</span>
          {targetTableName?.trim() && (
            <StatusPill tone="blue" mono>
              → {targetTableName.trim()}
            </StatusPill>
          )}
          <StatusPill tone={unmappedCols.length === 0 ? 'green' : 'amber'} mono>
            已用 {consumedCount}/{allSourceCols.length} ({consumedPct}%)
          </StatusPill>
        </Space>
      }
      extra={
        filtered.length > 0 ? (
          filtered.length > 5 ? (
            <Popconfirm
              title={`确认一次性追加 ${filtered.length} 个未用源列到「${targetDisplay}」？`}
              description="追加后会生成对应的字段映射行，支持 Ctrl+Z 一键撤销。"
              okText="确认追加"
              cancelText="取消"
              placement="bottomRight"
              onConfirm={handleBatchAppend}
            >
              <Button size="small" type="primary" icon={<Plus size={12} strokeWidth={2} />}>
                一键追加{keyword.trim() ? '当前筛选' : '全部未用'} ({filtered.length})
              </Button>
            </Popconfirm>
          ) : (
            <Button
              size="small"
              type="primary"
              icon={<Plus size={12} strokeWidth={2} />}
              onClick={handleBatchAppend}
            >
              一键追加{keyword.trim() ? '当前筛选' : '全部未用'} ({filtered.length})
            </Button>
          )
        ) : null
      }
    >
      <div style={{ display: 'flex', flexDirection: 'column', gap: 12 }}>
        <div
          style={{
            padding: '8px 12px',
            borderRadius: 8,
            background: 'var(--bg-subtle)',
            border: '1px solid var(--border-default)',
            fontSize: 'var(--fs-xs)',
            color: 'var(--text-secondary)',
            lineHeight: 1.6,
          }}
        >
          已统计当前任务所有目标表（含直取、字典、公式、临时变量）对源表字段的引用情况。当前点击映射将追加至目标表{' '}
          <span className="code-inline">{targetDisplay}</span>。
        </div>

        <Input
          size="small"
          allowClear
          value={keyword}
          onChange={(e) => setKeyword(e.target.value)}
          prefix={<Search size={13} strokeWidth={1.8} color="var(--text-subtle)" />}
          placeholder="搜索未用源列名、中文注释或数据类型..."
        />

        {unmappedCols.length === 0 ? (
          <div style={{ padding: '48px 16px', textAlign: 'center', display: 'flex', flexDirection: 'column', alignItems: 'center', gap: 8 }}>
            <CheckCircle2 size={28} color="var(--status-green)" strokeWidth={1.8} />
            <div style={{ fontWeight: 600, color: 'var(--text-primary)' }}>源表全部 {allSourceCols.length} 个字段均已被引用</div>
            <div style={{ fontSize: 'var(--fs-xs)', color: 'var(--text-muted)' }}>无漏迁风险字段</div>
          </div>
        ) : filtered.length === 0 ? (
          <Empty image={Empty.PRESENTED_IMAGE_SIMPLE} description="当前搜索词下无未用源列" />
        ) : (
          <div style={{ display: 'flex', flexDirection: 'column', gap: 6 }}>
            {filtered.map((col) => {
              const bare = col.name.includes('.') ? col.name.slice(col.name.indexOf('.') + 1) : col.name;
              const displayName = isSingleMode ? bare : col.name;
              const prof =
                sourceProfileByCol.get(col.name.toLowerCase()) ||
                sourceProfileByCol.get(bare.toLowerCase());
              const nonNullPct =
                prof && prof.totalRows > 0 ? Math.round((prof.nonNullCount / prof.totalRows) * 100) : null;
              return (
                <div
                  key={col.name}
                  style={{
                    display: 'flex',
                    alignItems: 'center',
                    justifyContent: 'space-between',
                    gap: 10,
                    padding: '8px 10px',
                    borderRadius: 8,
                    border: '1px solid var(--border-default)',
                    background: 'var(--bg-surface)',
                  }}
                >
                  <div style={{ minWidth: 0, flex: 1 }}>
                    <div style={{ display: 'flex', alignItems: 'center', gap: 6, flexWrap: 'wrap' }}>
                      <span className="mono" style={{ fontWeight: 600, fontSize: 'var(--fs-xs)', color: 'var(--text-primary)' }}>
                        {displayName}
                      </span>
                      {col.primaryKey && <span className="dual-option-badge-pk">PK</span>}
                      {formatColumnType(col) && (
                        <span className="mono" style={{ fontSize: 'var(--fs-2xs)', color: 'var(--text-subtle)' }}>
                          {formatColumnType(col)}
                        </span>
                      )}
                      {nonNullPct !== null && (
                        <Tooltip title={`抽样 ${prof?.totalRows} 行中非空率 ${nonNullPct}%，最大 ${prof?.maxUtf8Bytes}B`}>
                          <StatusPill tone={nonNullPct >= 80 ? 'amber' : 'neutral'} mono>
                            {nonNullPct >= 80 && <AlertCircle size={10} style={{ marginRight: 2 }} />}
                            非空 {nonNullPct}%
                          </StatusPill>
                        </Tooltip>
                      )}
                    </div>
                    {col.comment && (
                      <div style={{ fontSize: 'var(--fs-2xs)', color: 'var(--text-muted)', marginTop: 2 }}>
                        {col.comment}
                      </div>
                    )}
                  </div>
                  <Button
                    size="small"
                    icon={<ArrowRight size={12} strokeWidth={2} />}
                    onClick={() => onMapSourceCol(col.name)}
                  >
                    映射到当前表
                  </Button>
                </div>
              );
            })}
          </div>
        )}
      </div>
    </Drawer>
  );
});

export default UnmappedSourceDrawer;
