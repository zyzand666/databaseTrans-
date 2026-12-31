import type { ModuleColorTone } from '../../types/migrator';

export interface ModuleColorMeta {
  key: ModuleColorTone;
  label: string;
  hex: string;
  soft: string;
  border: string;
  text: string;
}

export const MODULE_COLOR_PALETTE: ModuleColorMeta[] = [
  {
    key: 'indigo',
    label: '靛蓝',
    hex: '#4f46e5',
    soft: '#eef2ff',
    border: '#c7d2fe',
    text: '#4338ca',
  },
  {
    key: 'blue',
    label: '钴蓝',
    hex: '#2563eb',
    soft: '#eff6ff',
    border: '#bfdbfe',
    text: '#1d4ed8',
  },
  {
    key: 'green',
    label: '翠绿',
    hex: '#10b981',
    soft: '#ecfdf5',
    border: '#a7f3d0',
    text: '#047857',
  },
  {
    key: 'amber',
    label: '琥珀',
    hex: '#f59e0b',
    soft: '#fffbeb',
    border: '#fde68a',
    text: '#b45309',
  },
  {
    key: 'violet',
    label: '紫罗兰',
    hex: '#7c3aed',
    soft: '#f5f3ff',
    border: '#ddd6fe',
    text: '#6d28d9',
  },
  {
    key: 'rose',
    label: '玫瑰红',
    hex: '#e11d48',
    soft: '#fff1f2',
    border: '#fecdd3',
    text: '#be123c',
  },
];

const MODULE_COLOR_MAP = new Map<string, ModuleColorMeta>(
  MODULE_COLOR_PALETTE.map((item) => [item.key, item])
);

export function getModuleColorMeta(tone?: string): ModuleColorMeta {
  const normalized = (tone || 'indigo').trim().toLowerCase();
  return MODULE_COLOR_MAP.get(normalized) ?? MODULE_COLOR_PALETTE[0];
}
