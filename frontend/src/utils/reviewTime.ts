/**
 * 字段审阅/批注时间戳统一工具
 *
 * 写入统一使用带本地时区偏移的 ISO-8601 字符串（例如 2026-12-22T18:30:05+08:00），
 * 与后端 OffsetDateTime.now().truncatedTo(ChronoUnit.SECONDS).toString() 保持一致；
 * 展示时兼容解析带 Z（UTC）、带偏移量（+08:00）以及历史纯本地字符串（YYYY-MM-DD HH:mm）。
 */

const pad2 = (n: number): string => String(n).padStart(2, '0');

export function nowReviewTimestamp(): string {
  const d = new Date();
  const y = d.getFullYear();
  const m = pad2(d.getMonth() + 1);
  const day = pad2(d.getDate());
  const hh = pad2(d.getHours());
  const mm = pad2(d.getMinutes());
  const ss = pad2(d.getSeconds());
  const offsetMin = -d.getTimezoneOffset();
  const sign = offsetMin >= 0 ? '+' : '-';
  const absOffset = Math.abs(offsetMin);
  const offH = pad2(Math.floor(absOffset / 60));
  const offM = pad2(absOffset % 60);
  return `${y}-${m}-${day}T${hh}:${mm}:${ss}${sign}${offH}:${offM}`;
}

export function formatReviewTimestamp(v?: string, includeSeconds = true): string {
  const raw = (v || '').trim();
  if (!raw) return '';
  // 带时区信息的 ISO 字符串（含 Z 或 +/-HH:MM）统一转本地时间显示，消除 UTC 8 小时偏差
  if (/(?:Z|[+-]\d{2}:?\d{2})$/i.test(raw)) {
    const parsed = new Date(raw);
    if (!Number.isNaN(parsed.getTime())) {
      const base = `${parsed.getFullYear()}-${pad2(parsed.getMonth() + 1)}-${pad2(parsed.getDate())} ${pad2(parsed.getHours())}:${pad2(parsed.getMinutes())}`;
      return includeSeconds ? `${base}:${pad2(parsed.getSeconds())}` : base;
    }
  }
  const normalized = raw.replace('T', ' ');
  return includeSeconds ? normalized.slice(0, 19) : normalized.slice(0, 16);
}
