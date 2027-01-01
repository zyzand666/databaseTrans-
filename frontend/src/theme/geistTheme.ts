import type { ThemeConfig } from 'antd';

export type FontScaleKey = 'standard' | 'comfort' | 'large';

export interface FontScalePreset {
  key: FontScaleKey;
  label: string;
  desc: string;
  fontSize: number;
  tableFontSize: number;
  heading1: number;
  heading2: number;
  heading3: number;
  cardHeader: number;
  cardHeaderSM: number;
  cardHeaderHeight: number;
  cardHeaderHeightSM: number;
  modalTitle: number;
  controlHeight: number;
  controlHeightSM: number;
  controlHeightLG: number;
  headerHeight: number;
  statTitle: number;
  statContent: number;
}

export const FONT_SCALE_PRESETS: Record<FontScaleKey, FontScalePreset> = {
  standard: {
    key: 'standard',
    label: '标准',
    desc: '14px · 适合笔记本 / 高分屏',
    fontSize: 14,
    tableFontSize: 13.5,
    heading1: 22,
    heading2: 19,
    heading3: 16,
    cardHeader: 15,
    cardHeaderSM: 14,
    cardHeaderHeight: 44,
    cardHeaderHeightSM: 40,
    modalTitle: 16,
    controlHeight: 36,
    controlHeightSM: 30,
    controlHeightLG: 42,
    headerHeight: 56,
    statTitle: 13,
    statContent: 26,
  },
  comfort: {
    key: 'comfort',
    label: '大号',
    desc: '15px · 1080p 24寸推荐默认',
    fontSize: 15,
    tableFontSize: 14.5,
    heading1: 24,
    heading2: 20,
    heading3: 17,
    cardHeader: 16,
    cardHeaderSM: 15,
    cardHeaderHeight: 48,
    cardHeaderHeightSM: 44,
    modalTitle: 17,
    controlHeight: 38,
    controlHeightSM: 32,
    controlHeightLG: 44,
    headerHeight: 58,
    statTitle: 13.5,
    statContent: 30,
  },
  large: {
    key: 'large',
    label: '超大',
    desc: '16px · 大屏监控 / 远距离阅读',
    fontSize: 16,
    tableFontSize: 15.5,
    heading1: 26,
    heading2: 22,
    heading3: 18,
    cardHeader: 17,
    cardHeaderSM: 16,
    cardHeaderHeight: 52,
    cardHeaderHeightSM: 48,
    modalTitle: 18,
    controlHeight: 42,
    controlHeightSM: 36,
    controlHeightLG: 48,
    headerHeight: 62,
    statTitle: 14.5,
    statContent: 34,
  },
};

export const DEFAULT_FONT_SCALE: FontScaleKey = 'comfort';

/**
 * Linear / Catalyst (Cool Slate + Indigo) Design System Theme for Ant Design 5
 */
export function buildGeistTheme(scale: FontScaleKey = DEFAULT_FONT_SCALE): ThemeConfig {
  const p = FONT_SCALE_PRESETS[scale] || FONT_SCALE_PRESETS.comfort;

  return {
    token: {
      // Brand & Accent (Indigo Anchor)
      colorPrimary: '#4f46e5',
      colorInfo: '#2563eb',
      colorSuccess: '#10b981',
      colorWarning: '#f59e0b',
      colorError: '#ef4444',
      colorLink: '#4f46e5',
      colorLinkHover: '#4338ca',
      colorLinkActive: '#3730a3',

      // Surfaces & Borders (Cool Slate)
      colorBgBase: '#ffffff',
      colorBgLayout: '#f2f4f8',
      colorBgContainer: '#ffffff',
      colorBgElevated: '#ffffff',
      colorBorder: '#dde2eb',
      colorBorderSecondary: '#e8ecf4',
      colorSplit: '#e8ecf4',

      // Text (Cool Slate hierarchy for 1080p Windows displays)
      colorTextBase: '#0f172a',
      colorText: '#0f172a',
      colorTextSecondary: '#334155',
      colorTextTertiary: '#475569',
      colorTextQuaternary: '#64748b',
      colorTextPlaceholder: '#94a3b8',

      // Typography
      fontFamily:
        "Inter, 'Segoe UI', -apple-system, BlinkMacSystemFont, 'PingFang SC', 'Microsoft YaHei UI', 'Microsoft YaHei', 'Hiragino Sans GB', sans-serif",
      fontFamilyCode:
        "'Cascadia Mono', 'JetBrains Mono', Consolas, 'SF Mono', ui-monospace, monospace",
      fontSize: p.fontSize,
      fontSizeHeading1: p.heading1,
      fontSizeHeading2: p.heading2,
      fontSizeHeading3: p.heading3,

      // Geometry & Elevation (aligned with styles.css --radius-sm/md/lg)
      borderRadius: 8,
      borderRadiusLG: 10,
      borderRadiusSM: 6,
      controlHeight: p.controlHeight,
      controlHeightSM: p.controlHeightSM,
      controlHeightLG: p.controlHeightLG,
      boxShadow: '0 1px 2px rgba(15, 23, 42, 0.05)',
      boxShadowSecondary:
        '0 10px 30px -10px rgba(15, 23, 42, 0.14), 0 2px 6px rgba(15, 23, 42, 0.06)',
    },
    components: {
      Layout: {
        bodyBg: '#f2f4f8',
        headerBg: '#ffffff',
        siderBg: '#ffffff',
        headerHeight: p.headerHeight,
        headerPadding: '0 24px',
      },
      Card: {
        borderRadiusLG: 10,
        headerBg: 'transparent',
        headerFontSize: p.cardHeader,
        headerFontSizeSM: p.cardHeaderSM,
        headerHeight: p.cardHeaderHeight,
        headerHeightSM: p.cardHeaderHeightSM,
        paddingLG: 20,
        boxShadowTertiary: '0 1px 2px rgba(15, 23, 42, 0.04)',
      },
      Button: {
        fontWeight: 500,
        borderRadius: 8,
        borderRadiusSM: 6,
        borderRadiusLG: 10,
        primaryShadow: '0 1px 2px rgba(79, 70, 229, 0.24)',
        defaultShadow: '0 1px 2px rgba(15, 23, 42, 0.04)',
        defaultBorderColor: '#dde2eb',
        defaultColor: '#0f172a',
        defaultHoverBorderColor: '#c2cad8',
        defaultHoverColor: '#0f172a',
        defaultHoverBg: '#f4f6fa',
        primaryColor: '#ffffff',
        colorPrimaryHover: '#4338ca',
        colorPrimaryActive: '#3730a3',
      },
      Table: {
        headerBg: '#f4f6fa',
        headerColor: '#334155',
        headerSplitColor: 'transparent',
        borderColor: '#e8ecf4',
        rowHoverBg: '#f4f6fa',
        rowSelectedBg: '#eef2ff',
        rowSelectedHoverBg: '#e0e7ff',
        cellPaddingBlock: 13,
        cellPaddingInline: 14,
        cellPaddingBlockSM: 10,
        cellPaddingInlineSM: 12,
        fontSize: p.tableFontSize,
        headerBorderRadius: 8,
      },
      Input: {
        borderRadius: 8,
        borderRadiusSM: 6,
        colorBgContainer: '#ffffff',
        hoverBg: '#ffffff',
        activeBg: '#ffffff',
        colorBorder: '#c5cedd',
        activeBorderColor: '#4f46e5',
        hoverBorderColor: '#6366f1',
        activeShadow: '0 0 0 3.5px rgba(79, 70, 229, 0.16)',
        addonBg: '#f1f3f8',
      },
      InputNumber: {
        borderRadius: 8,
        borderRadiusSM: 6,
        colorBgContainer: '#ffffff',
        hoverBg: '#ffffff',
        activeBg: '#ffffff',
        colorBorder: '#c5cedd',
        activeBorderColor: '#4f46e5',
        hoverBorderColor: '#6366f1',
        activeShadow: '0 0 0 3.5px rgba(79, 70, 229, 0.16)',
        handleBg: 'transparent',
        handleHoverColor: '#4f46e5',
        handleBorderColor: '#dde2eb',
        handleWidth: 26,
      },
      Select: {
        borderRadius: 8,
        borderRadiusSM: 6,
        selectorBg: '#ffffff',
        activeBorderColor: '#4f46e5',
        hoverBorderColor: '#6366f1',
        activeOutlineColor: 'rgba(79, 70, 229, 0.16)',
        optionSelectedBg: '#eff6ff',
        optionSelectedColor: '#1d4ed8',
        optionSelectedFontWeight: 600,
        optionActiveBg: '#f4f6fa',
        optionPadding: '7px 10px',
        multipleItemBg: '#ffffff',
        multipleItemBorderColor: '#c7d2fe',
      },
      DatePicker: {
        borderRadius: 8,
        borderRadiusSM: 6,
        colorBgContainer: '#ffffff',
        hoverBg: '#ffffff',
        activeBg: '#ffffff',
        colorBorder: '#c5cedd',
        activeBorderColor: '#4f46e5',
        hoverBorderColor: '#6366f1',
        activeShadow: '0 0 0 3.5px rgba(79, 70, 229, 0.16)',
        cellHoverBg: '#f4f6fa',
        cellActiveWithRangeBg: '#eef2ff',
        cellHoverWithRangeBg: '#e0e7ff',
      },
      Cascader: {
        optionSelectedBg: '#eff6ff',
        optionSelectedFontWeight: 600,
      },
      Segmented: {
        trackBg: '#f1f3f8',
        itemSelectedBg: '#ffffff',
        itemSelectedColor: '#0f172a',
        itemColor: '#475569',
        itemHoverColor: '#0f172a',
        borderRadius: 8,
        borderRadiusSM: 6,
      },
      Tabs: {
        inkBarColor: '#4f46e5',
        itemActiveColor: '#4338ca',
        itemSelectedColor: '#4f46e5',
        itemColor: '#475569',
        itemHoverColor: '#4338ca',
        cardBg: '#f4f6fa',
        cardGutter: 4,
      },
      Tag: {
        borderRadiusSM: 6,
        defaultBg: '#f1f3f8',
        defaultColor: '#334155',
      },
      Modal: {
        borderRadiusLG: 12,
        titleFontSize: p.modalTitle,
        headerBg: '#ffffff',
        contentBg: '#ffffff',
      },
      Drawer: {
        colorBgElevated: '#ffffff',
      },
      Alert: {
        borderRadiusLG: 8,
        colorInfoBg: '#f4f6fa',
        colorInfoBorder: '#dde2eb',
        colorSuccessBg: '#ecfdf5',
        colorSuccessBorder: '#a7f3d0',
        colorWarningBg: '#fffbeb',
        colorWarningBorder: '#fde68a',
        colorErrorBg: '#fef2f2',
        colorErrorBorder: '#fecaca',
      },
      Statistic: {
        titleFontSize: p.statTitle,
        contentFontSize: p.statContent,
      },
      Switch: {
        colorPrimary: '#4f46e5',
        colorPrimaryHover: '#4338ca',
        colorTextQuaternary: '#cbd5e1',
        colorTextTertiary: '#94a3b8',
      },
      Progress: {
        defaultColor: '#4f46e5',
        remainingColor: '#e8ecf4',
      },
    },
  };
}

export const geistTheme: ThemeConfig = buildGeistTheme(DEFAULT_FONT_SCALE);
