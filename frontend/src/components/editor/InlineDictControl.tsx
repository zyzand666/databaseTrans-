import React, { useEffect, useMemo, useRef, useState } from 'react';
import { Button, Input, Popover, Select, Space, Tooltip, message } from 'antd';
import { ArrowRight, BookOpen, Plus, Search } from 'lucide-react';
import { api } from '../../api/client';
import type { DictGroupVo } from '../../types/migrator';
import { StatusPill } from '../ui/GeistUI';

interface InlineDictControlProps {
  dictCode?: string;
  defaultVal?: string;
  dicts: DictGroupVo[];
  dictSelectOptions: Array<{ value: string; label: string }>;
  status?: 'error' | 'warning';
  prefillMissValue?: string;
  autoFocus?: boolean;
  onDeactivate?: () => void;
  onChangeDictCode: (val: string) => void;
  onChangeDefaultVal: (val: string) => void;
  onDictUpdated: (updated: DictGroupVo) => void;
  onOpenCreateDict: () => void;
}

const InlineDictControl = React.memo(function InlineDictControl({
  dictCode,
  defaultVal,
  dicts,
  dictSelectOptions,
  status,
  prefillMissValue,
  autoFocus = false,
  onDeactivate,
  onChangeDictCode,
  onChangeDefaultVal,
  onDictUpdated,
  onOpenCreateDict,
}: InlineDictControlProps) {
  const containerRef = useRef<HTMLDivElement | null>(null);
  const onDeactivateRef = useRef(onDeactivate);
  onDeactivateRef.current = onDeactivate;

  const [selectOpen, setSelectOpen] = useState(Boolean(autoFocus && !dictCode));
  const [peekOpen, setPeekOpen] = useState(false);
  const [searchKw, setSearchKw] = useState('');
  const [newSrcVal, setNewSrcVal] = useState('');
  const [newTgtVal, setNewTgtVal] = useState('');
  const [appending, setAppending] = useState(false);

  // Close composite dict cell cleanly on outside click (ignoring AntD Select dropdown / Popover / Modal portals)
  useEffect(() => {
    if (!onDeactivate) return;
    const handleMouseDown = (e: MouseEvent) => {
      const target = e.target as HTMLElement | null;
      if (!target) return;
      if (containerRef.current?.contains(target)) return;
      if (target.closest('.ant-select-dropdown, .ant-popover, .ant-modal-root')) return;
      onDeactivateRef.current?.();
    };
    document.addEventListener('mousedown', handleMouseDown, true);
    return () => document.removeEventListener('mousedown', handleMouseDown, true);
  }, [onDeactivate]);

  const selectedGroup = useMemo(() => {
    if (!dictCode) return undefined;
    const low = dictCode.trim().toLowerCase();
    return dicts.find(
      (d) =>
        (d.dictCode || '').toLowerCase() === low ||
        (d.dictName || '').toLowerCase() === low
    );
  }, [dicts, dictCode]);

  const filteredItems = useMemo(() => {
    const items = selectedGroup?.items || [];
    const q = searchKw.trim().toLowerCase();
    if (!q) return items;
    return items.filter(
      (it) =>
        String(it.sourceVal || '').toLowerCase().includes(q) ||
        String(it.targetVal || '').toLowerCase().includes(q) ||
        String(it.remark || '').toLowerCase().includes(q)
    );
  }, [selectedGroup, searchKw]);

  const handleOpenPeek = (nextOpen: boolean) => {
    setPeekOpen(nextOpen);
    if (nextOpen && prefillMissValue && !newSrcVal) {
      setNewSrcVal(prefillMissValue);
    }
  };

  const handleAppendItem = async () => {
    if (!selectedGroup || !selectedGroup.id) {
      message.warning('请先选择一个已存在的字典');
      return;
    }
    const sv = newSrcVal.trim();
    const tv = newTgtVal.trim();
    if (!sv) {
      message.warning('请输入要补录的老库源值');
      return;
    }
    const existingItems = selectedGroup.items || [];
    const dupIdx = existingItems.findIndex((it) => String(it.sourceVal) === sv);
    const nextItems =
      dupIdx >= 0
        ? existingItems.map((it, idx) => (idx === dupIdx ? { ...it, targetVal: tv } : it))
        : [
            ...existingItems,
            {
              sourceVal: sv,
              targetVal: tv,
              sortOrder: existingItems.length + 1,
            },
          ];

    setAppending(true);
    try {
      const updated = await api.updateDict(selectedGroup.id, {
        ...selectedGroup,
        items: nextItems,
      });
      onDictUpdated(updated);
      setNewSrcVal('');
      setNewTgtVal('');
      message.success(
        dupIdx >= 0
          ? `已更新字典「${updated.dictName}」码值 ${sv} → ${tv}`
          : `已原地补录码值 ${sv} → ${tv} 到字典「${updated.dictName}」`
      );
    } catch (e: unknown) {
      message.error(e instanceof Error ? e.message : '补录字典码值失败');
    } finally {
      setAppending(false);
    }
  };

  // Lazily construct Popover JSX only while open so wide tables don't allocate thousands of dict-item elements while closed
  const peekContent = peekOpen && selectedGroup ? (
    <div style={{ width: 340, display: 'flex', flexDirection: 'column', gap: 8 }}>
      <div style={{ display: 'flex', alignItems: 'center', justifyContent: 'space-between', gap: 6 }}>
        <Space size={6}>
          <span style={{ fontWeight: 600, fontSize: 'var(--fs-sm)', color: 'var(--text-primary)' }}>
            {selectedGroup.dictName}
          </span>
          <StatusPill tone="blue" mono>
            {(selectedGroup.items || []).length} 项
          </StatusPill>
        </Space>
        <span className="mono" style={{ fontSize: 11, color: 'var(--text-subtle)' }}>
          {selectedGroup.dictCode}
        </span>
      </div>

      {(selectedGroup.items || []).length > 5 && (
        <Input
          size="small"
          allowClear
          prefix={<Search size={12} color="var(--text-subtle)" />}
          placeholder="搜索源值或目标值..."
          value={searchKw}
          onChange={(e) => setSearchKw(e.target.value)}
        />
      )}

      <div
        style={{
          maxHeight: 170,
          overflowY: 'auto',
          border: '1px solid var(--border-default)',
          borderRadius: 6,
          background: 'var(--bg-canvas)',
        }}
      >
        {filteredItems.length === 0 ? (
          <div style={{ padding: 14, textAlign: 'center', fontSize: 'var(--fs-xs)', color: 'var(--text-subtle)' }}>
            暂无匹配码值
          </div>
        ) : (
          filteredItems.map((it, idx) => (
            <div
              key={`${it.sourceVal}_${idx}`}
              style={{
                display: 'flex',
                alignItems: 'center',
                justifyContent: 'space-between',
                gap: 8,
                padding: '4px 8px',
                borderBottom: idx === filteredItems.length - 1 ? 'none' : '1px solid var(--border-muted)',
                fontSize: 'var(--fs-xs)',
              }}
            >
              <span className="mono" style={{ color: 'var(--text-secondary)', wordBreak: 'break-all' }}>
                {it.sourceVal}
              </span>
              <ArrowRight size={11} color="var(--text-subtle)" style={{ flexShrink: 0 }} />
              <span className="mono" style={{ color: 'var(--accent-blue-text)', fontWeight: 550, wordBreak: 'break-all' }}>
                {it.targetVal || '""'}
              </span>
            </div>
          ))
        )}
      </div>

      {/* Inline Append Missing Code */}
      <div
        style={{
          padding: 8,
          borderRadius: 6,
          background: 'var(--bg-group, #f7f8fb)',
          border: '1px solid var(--border-default)',
          display: 'flex',
          flexDirection: 'column',
          gap: 6,
        }}
      >
        <div style={{ fontSize: 11, fontWeight: 600, color: 'var(--text-secondary)' }}>
          原地追加 / 更新码值（即时生效）
        </div>
        <div style={{ display: 'flex', gap: 6, alignItems: 'center' }}>
          <Input
            size="small"
            className="mono"
            placeholder="源值"
            value={newSrcVal}
            onChange={(e) => setNewSrcVal(e.target.value)}
            style={{ flex: 1 }}
          />
          <ArrowRight size={12} color="var(--text-subtle)" style={{ flexShrink: 0 }} />
          <Input
            size="small"
            className="mono"
            placeholder="目标值"
            value={newTgtVal}
            onChange={(e) => setNewTgtVal(e.target.value)}
            onPressEnter={() => void handleAppendItem()}
            style={{ flex: 1 }}
          />
          <Button
            size="small"
            type="primary"
            loading={appending}
            disabled={!newSrcVal.trim()}
            icon={<Plus size={12} strokeWidth={2} />}
            onClick={() => void handleAppendItem()}
          >
            补码
          </Button>
        </div>
      </div>
    </div>
  ) : (
    <div style={{ width: 240, fontSize: 'var(--fs-xs)', color: 'var(--text-muted)' }}>
      请先选择一个字典，或直接新建项目字典。
    </div>
  );

  return (
    <div
      ref={containerRef}
      style={{ width: '100%' }}
      onBlur={(e) => {
        if (!onDeactivateRef.current || selectOpen || peekOpen) return;
        const nextFocus = e.relatedTarget as HTMLElement | null;
        if (nextFocus && (containerRef.current?.contains(nextFocus) || nextFocus.closest('.ant-select-dropdown, .ant-popover, .ant-modal-root'))) {
          return;
        }
        window.setTimeout(() => {
          const active = document.activeElement as HTMLElement | null;
          if (!active || active === document.body) return;
          if (containerRef.current?.contains(active)) return;
          if (active.closest('.ant-select-dropdown, .ant-popover, .ant-modal-root')) return;
          onDeactivateRef.current?.();
        }, 80);
      }}
    >
      <Space.Compact style={{ width: '100%' }}>
        <Select
          size="small"
          showSearch
          autoFocus={autoFocus}
          open={selectOpen}
          onOpenChange={setSelectOpen}
          optionFilterProp="label"
          status={status}
          style={{ width: '56%' }}
          value={dictCode}
          placeholder="选择字典"
          popupMatchSelectWidth={false}
          styles={{ popup: { root: { minWidth: 230 } } }}
          options={dictSelectOptions}
          popupRender={(menu) => (
            <div>
              {menu}
              <div style={{ borderTop: '1px solid var(--border-default)', padding: '6px 8px' }}>
                <Button
                  size="small"
                  type="link"
                  style={{ padding: 0, height: 'auto', fontSize: 'var(--fs-xs)' }}
                  icon={<Plus size={12} strokeWidth={2} />}
                  onClick={() => {
                    setSelectOpen(false);
                    onOpenCreateDict();
                  }}
                >
                  原地新建项目字典
                </Button>
              </div>
            </div>
          )}
          onChange={(v) => {
            setSelectOpen(false);
            onChangeDictCode(v);
          }}
        />
        <Input
          size="small"
          className="mono"
          style={{ width: '28%' }}
          placeholder="默认值"
          value={defaultVal}
          onPressEnter={() => onDeactivateRef.current?.()}
          onChange={(e) => onChangeDefaultVal(e.target.value)}
        />
        <Popover
          open={peekOpen}
          onOpenChange={handleOpenPeek}
          trigger="click"
          placement="bottomRight"
          destroyOnHidden
          content={peekContent}
        >
          <Tooltip
            open={peekOpen ? false : undefined}
            title={selectedGroup ? `原地透视 / 补码：${selectedGroup.dictName} (${(selectedGroup.items || []).length} 项)` : '先选择字典即可原地透视和补码'}
          >
            <Button
              size="small"
              style={{ width: '16%', paddingInline: 4 }}
              disabled={!selectedGroup}
              aria-label="透视与补录字典码值"
              icon={<BookOpen size={12} strokeWidth={1.9} />}
            />
          </Tooltip>
        </Popover>
      </Space.Compact>
    </div>
  );
});

export default InlineDictControl;
