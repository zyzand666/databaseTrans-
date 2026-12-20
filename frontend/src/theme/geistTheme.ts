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
 * Vercel Geist / shadcn (New York · Zinc) Design System Theme for Ant Design 5
 */
export function buildGeistTheme(scale: FontScaleKey = DEFAULT_FONT_SCALE): ThemeConfig {
  const p = FONT_SCALE_PRESETS[scale] || FONT_SCALE_PRESETS.comfort;

  return {
    token: {
      // Brand & Accent
      colorPrimary: '#18181b',
      colorInfo: '#2563eb',
      colorSuccess: '#10b981',
      colorWarning: '#f59e0b',
      colorError: '#ef4444',
      colorLink: '#2563eb',
      colorLinkHover: '#1d4ed8',
      colorLinkActive: '#1e40af',

      // Surfaces & Borders
      colorBgBase: '#ffffff',
      colorBgLayout: '#fafafa',
      colorBgContainer: '#ffffff',
      colorBgElevated: '#ffffff',
      colorBorder: '#e4e4e7',
      colorBorderSecondary: '#e4e4e7',
      colorSplit: '#f4f4f5',

      // Text (enhanced contrast for 1080p Windows displays)
      colorTextBase: '#09090b',
      colorText: '#09090b',
      colorTextSecondary: '#3f3f46',
      colorTextTertiary: '#52525b',
      colorTextQuaternary: '#71717a',
      colorTextPlaceholder: '#8b8b94',

      // Typography
      fontFamily:
        "Inter, 'Segoe UI', -apple-system, BlinkMacSystemFont, 'PingFang SC', 'Microsoft YaHei UI', 'Microsoft YaHei', 'Hiragino Sans GB', sans-serif",
      fontFamilyCode:
        "'Cascadia Mono', 'JetBrains Mono', Consolas, 'SF Mono', ui-monospace, monospace",
      fontSize: p.fontSize,
      fontSizeHeading1: p.heading1,
      fontSizeHeading2: p.heading2,
      fontSizeHeading3: p.heading3,

      // Geometry & Elevation
      borderRadius: 7,
      borderRadiusLG: 10,
      borderRadiusSM: 5,
      controlHeight: p.controlHeight,
      controlHeightSM: p.controlHeightSM,
      controlHeightLG: p.controlHeightLG,
      boxShadow: '0 1px 2px rgba(9, 9, 11, 0.04)',
      boxShadowSecondary:
        '0 10px 30px -10px rgba(9, 9, 11, 0.12), 0 2px 6px rgba(9, 9, 11, 0.05)',
    },
    components: {
      Layout: {
        bodyBg: '#fafafa',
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
        headerHeight: 48,
        headerHeightSM: 44,
        paddingLG: 20,
        boxShadowTertiary: '0 1px 2px rgba(9, 9, 11, 0.03)',
      },
      Button: {
        fontWeight: 500,
        borderRadius: 7,
        borderRadiusSM: 6,
        borderRadiusLG: 8,
        primaryShadow: '0 1px 2px rgba(9, 9, 11, 0.14)',
        defaultShadow: '0 1px 2px rgba(9, 9, 11, 0.03)',
        defaultBorderColor: '#e4e4e7',
        defaultColor: '#18181b',
        defaultHoverBorderColor: '#d4d4d8',
        defaultHoverColor: '#09090b',
        defaultHoverBg: '#f4f4f5',
        primaryColor: '#fafafa',
        colorPrimaryHover: '#27272a',
        colorPrimaryActive: '#09090b',
      },
      Table: {
        headerBg: '#fafafa',
        headerColor: '#3f3f46',
        headerSplitColor: 'transparent',
        borderColor: '#f1f1f4',
        rowHoverBg: '#fafafa',
        rowSelectedBg: '#eff6ff',
        rowSelectedHoverBg: '#dbeafe',
        cellPaddingBlock: 13,
        cellPaddingInline: 14,
        cellPaddingBlockSM: 10,
        cellPaddingInlineSM: 12,
        fontSize: p.tableFontSize,
        headerBorderRadius: 8,
      },
      Input: {
        borderRadius: 8,
        borderRadiusSM: 7,
        colorBgContainer: '#f4f4f5',
        hoverBg: '#ececf0',
        activeBg: '#ffffff',
        activeBorderColor: '#2563eb',
        hoverBorderColor: '#d4d4d8',
        activeShadow: '0 0 0 3.5px rgba(37, 99, 235, 0.14)',
        addonBg: '#ececf0',
      },
      InputNumber: {
        borderRadius: 8,
        borderRadiusSM: 7,
        colorBgContainer: '#f4f4f5',
        hoverBg: '#ececf0',
        activeBg: '#ffffff',
        activeBorderColor: '#2563eb',
        hoverBorderColor: '#d4d4d8',
        activeShadow: '0 0 0 3.5px rgba(37, 99, 235, 0.14)',
        handleBg: 'transparent',
        handleHoverColor: '#2563eb',
        handleBorderColor: '#e4e4e7',
        handleWidth: 26,
      },
      Select: {
        borderRadius: 8,
        borderRadiusSM: 7,
        selectorBg: '#f4f4f5',
        activeBorderColor: '#2563eb',
        hoverBorderColor: '#d4d4d8',
        activeOutlineColor: 'rgba(37, 99, 235, 0.14)',
        optionSelectedBg: '#eff6ff',
        optionSelectedColor: '#1d4ed8',
        optionSelectedFontWeight: 600,
        optionActiveBg: '#f4f4f5',
        optionPadding: '7px 10px',
        multipleItemBg: '#ffffff',
        multipleItemBorderColor: '#bfdbfe',
      },
      DatePicker: {
        borderRadius: 8,
        borderRadiusSM: 7,
        colorBgContainer: '#f4f4f5',
        hoverBg: '#ececf0',
        activeBg: '#ffffff',
        activeBorderColor: '#2563eb',
        hoverBorderColor: '#d4d4d8',
        activeShadow: '0 0 0 3.5px rgba(37, 99, 235, 0.14)',
        cellHoverBg: '#f4f4f5',
        cellActiveWithRangeBg: '#eff6ff',
        cellHoverWithRangeBg: '#dbeafe',
      },
      Cascader: {
        optionSelectedBg: '#eff6ff',
        optionSelectedFontWeight: 600,
      },
      Segmented: {
        trackBg: '#f4f4f5',
        itemSelectedBg: '#ffffff',
        itemSelectedColor: '#09090b',
        itemColor: '#52525b',
        itemHoverColor: '#18181b',
        borderRadius: 7,
        borderRadiusSM: 6,
      },
      Tabs: {
        inkBarColor: '#18181b',
        itemActiveColor: '#09090b',
        itemSelectedColor: '#09090b',
        itemColor: '#52525b',
        itemHoverColor: '#18181b',
        cardBg: '#fafafa',
        cardGutter: 4,
      },
      Tag: {
        borderRadiusSM: 6,
        defaultBg: '#f4f4f5',
        defaultColor: '#3f3f46',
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
        colorInfoBg: '#fafafa',
        colorInfoBorder: '#e4e4e7',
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
        colorPrimary: '#18181b',
        colorPrimaryHover: '#27272a',
      },
      Progress: {
        defaultColor: '#18181b',
        remainingColor: '#f4f4f5',
      },
    },
  };
}

export const geistTheme: ThemeConfig = buildGeistTheme(DEFAULT_FONT_SCALE);
