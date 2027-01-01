import React, { createContext, useContext, useEffect, useMemo, useState } from 'react';
import { App as AntdApp, ConfigProvider, Tooltip } from 'antd';
import zhCN from 'antd/locale/zh_CN';
import { ALargeSmall } from 'lucide-react';
import {
  DEFAULT_FONT_SCALE,
  FONT_SCALE_PRESETS,
  buildGeistTheme,
  type FontScaleKey,
} from './geistTheme';

const STORAGE_KEY = 'db_migrator_font_scale';
const SCALE_KEYS: FontScaleKey[] = ['standard', 'comfort', 'large'];

function readInitialScale(): FontScaleKey {
  try {
    const saved = window.localStorage.getItem(STORAGE_KEY) as FontScaleKey | null;
    if (saved && SCALE_KEYS.includes(saved)) {
      return saved;
    }
  } catch {
    // ignore storage errors
  }
  return DEFAULT_FONT_SCALE;
}

interface FontScaleContextValue {
  scale: FontScaleKey;
  setScale: (next: FontScaleKey) => void;
}

const FontScaleContext = createContext<FontScaleContextValue>({
  scale: DEFAULT_FONT_SCALE,
  setScale: () => {},
});

export function FontScaleProvider({ children }: { children: React.ReactNode }) {
  const [scale, setScaleState] = useState<FontScaleKey>(readInitialScale);

  useEffect(() => {
    document.documentElement.dataset.fontScale = scale;
    try {
      window.localStorage.setItem(STORAGE_KEY, scale);
    } catch {
      // ignore
    }
  }, [scale]);

  const theme = useMemo(() => buildGeistTheme(scale), [scale]);
  const value = useMemo(() => ({ scale, setScale: setScaleState }), [scale]);

  return (
    <FontScaleContext.Provider value={value}>
      <ConfigProvider locale={zhCN} theme={theme}>
        <AntdApp style={{ height: '100%' }}>{children}</AntdApp>
      </ConfigProvider>
    </FontScaleContext.Provider>
  );
}

export function useFontScale() {
  return useContext(FontScaleContext);
}

export function FontScaleSwitcher() {
  const { scale, setScale } = useFontScale();

  return (
    <div className="font-scale-switcher" role="group" aria-label="界面字号切换">
      <span className="font-scale-icon" title="界面字号大小">
        <ALargeSmall size={15} strokeWidth={1.8} />
      </span>
      {SCALE_KEYS.map((key) => {
        const preset = FONT_SCALE_PRESETS[key];
        const active = scale === key;
        return (
          <Tooltip key={key} title={preset.desc} placement="bottom">
            <button
              type="button"
              className={`font-scale-btn${active ? ' is-active' : ''}`}
              onClick={() => setScale(key)}
            >
              {preset.label}
            </button>
          </Tooltip>
        );
      })}
    </div>
  );
}
