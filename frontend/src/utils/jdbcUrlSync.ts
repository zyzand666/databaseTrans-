import type { DialectDescriptor } from '../types/migrator';

export interface JdbcEndpointFields {
  dbType?: string;
  host?: string;
  port?: number | null;
  databaseName?: string;
  defaultSchema?: string;
}

export interface ParsedJdbcUrl {
  dbType?: string;
  host?: string;
  port?: number;
  databaseName?: string;
  defaultSchema?: string;
}

export type JdbcSyncTriggerField =
  | 'dbType'
  | 'host'
  | 'port'
  | 'databaseName'
  | 'defaultSchema';

export interface DatasourceFormSyncValues {
  dbType?: string;
  host?: string;
  port?: number | null;
  databaseName?: string;
  defaultSchema?: string;
  driverClass?: string;
  jdbcUrl?: string;
}

const KNOWN_DEFAULT_DBS_LOWER = new Set(['orcl', 'sysdba', 'demo', 'test', 'postgres']);

export function isValidPort(port: number | null | undefined): port is number {
  return typeof port === 'number' && Number.isInteger(port) && port >= 1 && port <= 65535;
}

export function isKnownDefaultDbName(val?: string | null): boolean {
  const s = (val || '').trim();
  if (!s) return false;
  return KNOWN_DEFAULT_DBS_LOWER.has(s.toLowerCase());
}

function parseValidPort(raw?: string): number | undefined {
  if (!raw) return undefined;
  const trimmed = raw.trim();
  if (!/^\d+$/.test(trimmed)) return undefined;
  const n = Number(trimmed);
  if (!Number.isInteger(n) || n < 1 || n > 65535) return undefined;
  return n;
}

function findDialectIgnoreCase(
  dbType: string | undefined,
  dialects: DialectDescriptor[]
): DialectDescriptor | undefined {
  const target = (dbType || '').trim().toUpperCase();
  if (!target) return undefined;
  return dialects.find((d) => d.dbType.toUpperCase() === target);
}

function getQueryParamIgnoreCase(queryStr: string | undefined, key: string): string | undefined {
  if (!queryStr) return undefined;
  const target = key.toLowerCase();
  const parts = queryStr.split('&');
  for (const part of parts) {
    if (!part) continue;
    const eqIdx = part.indexOf('=');
    const k = (eqIdx >= 0 ? part.slice(0, eqIdx) : part).trim();
    if (k.toLowerCase() === target && eqIdx >= 0) {
      const rawVal = part.slice(eqIdx + 1).trim();
      if (!rawVal) return undefined;
      try {
        return decodeURIComponent(rawVal);
      } catch {
        return rawVal;
      }
    }
  }
  return undefined;
}

function patchQueryParam(
  queryStr: string | undefined,
  paramName: string,
  nextVal: string
): string {
  const target = paramName.toLowerCase();
  const trimmedVal = nextVal.trim();
  const encodedVal = trimmedVal ? encodeURIComponent(trimmedVal) : '';
  const parts = (queryStr || '').split('&').filter((p) => p.length > 0);
  const out: string[] = [];
  let replaced = false;

  for (const part of parts) {
    const eqIdx = part.indexOf('=');
    const rawKey = eqIdx >= 0 ? part.slice(0, eqIdx) : part;
    if (rawKey.trim().toLowerCase() === target) {
      if (!replaced && encodedVal) {
        out.push(`${rawKey}=${encodedVal}`);
      }
      replaced = true;
    } else {
      out.push(part);
    }
  }

  if (!replaced && encodedVal) {
    out.push(`${paramName}=${encodedVal}`);
  }

  return out.join('&');
}

function getSemicolonParamIgnoreCase(
  semiStr: string | undefined,
  keys: string[]
): string | undefined {
  if (!semiStr) return undefined;
  const targets = new Set(keys.map((k) => k.toLowerCase()));
  const parts = semiStr.split(';');
  for (const part of parts) {
    if (!part) continue;
    const eqIdx = part.indexOf('=');
    if (eqIdx < 0) continue;
    const k = part.slice(0, eqIdx).trim().toLowerCase();
    if (targets.has(k)) {
      const rawVal = part.slice(eqIdx + 1).trim();
      if (rawVal) return rawVal;
    }
  }
  return undefined;
}

function patchSemicolonParam(
  semiStr: string | undefined,
  matchKeys: string[],
  defaultKey: string,
  nextVal: string
): string {
  const targets = new Set(matchKeys.map((k) => k.toLowerCase()));
  const trimmedVal = nextVal.trim();
  const parts = (semiStr || '').split(';').filter((p) => p.length > 0);
  const out: string[] = [];
  let replaced = false;

  for (const part of parts) {
    const eqIdx = part.indexOf('=');
    const rawKey = eqIdx >= 0 ? part.slice(0, eqIdx) : part;
    if (eqIdx >= 0 && targets.has(rawKey.trim().toLowerCase())) {
      if (!replaced && trimmedVal) {
        out.push(`${rawKey}=${trimmedVal}`);
      }
      replaced = true;
    } else {
      out.push(part);
    }
  }

  if (!replaced && trimmedVal) {
    out.push(`${defaultKey}=${trimmedVal}`);
  }

  return out.length > 0 ? `;${out.join(';')}` : '';
}

function isPathLikeH2Db(val: string): boolean {
  return /^(?:[a-zA-Z]:[\\/]|\/|~\/|\.\.?[\\/])|[\\/]/.test(val);
}

function extractH2DirPrefix(existingDb: string): string {
  const lastSep = Math.max(existingDb.lastIndexOf('/'), existingDb.lastIndexOf('\\'));
  if (lastSep >= 0) return existingDb.slice(0, lastSep + 1);
  if (/^[a-zA-Z]:/.test(existingDb)) return existingDb.slice(0, 2);
  return '';
}

function resolveDialectType(candidates: string[], dialects: DialectDescriptor[]): string | undefined {
  for (const c of candidates) {
    const found = dialects.find((d) => d.dbType.toUpperCase() === c.toUpperCase());
    if (found) return found.dbType;
  }
  return candidates[0];
}

export function defaultDbFor(dbType: string): string {
  const upper = dbType.toUpperCase();
  if (upper === 'ORACLE') return 'orcl';
  if (upper === 'DM8') return 'SYSDBA';
  if (upper === 'H2') return 'demo';
  if (upper === 'MYSQL') return 'test';
  return 'postgres';
}

/**
 * 根据数据库方言模板与上方连接参数组装标准 JDBC URL。
 */
export function buildJdbcUrlFromTemplate(
  dbType: string,
  fields: JdbcEndpointFields,
  dialects: DialectDescriptor[],
  changedField?: JdbcSyncTriggerField
): string | null {
  const desc = findDialectIgnoreCase(dbType, dialects);
  if (!desc) return null;

  const host = (fields.host || '').trim() || '127.0.0.1';
  const effectivePort = isValidPort(fields.port)
    ? fields.port
    : isValidPort(desc.defaultPort)
      ? desc.defaultPort
      : undefined;
  const rawDb = (fields.databaseName || '').trim();
  const rawSchema = (fields.defaultSchema || '').trim();

  let db: string;
  let schema: string;
  if (desc.dbType.toUpperCase() === 'DM8') {
    const dmSchema =
      changedField === 'databaseName'
        ? rawDb || rawSchema || 'SYSDBA'
        : rawSchema || rawDb || 'SYSDBA';
    db = dmSchema;
    schema = dmSchema;
  } else {
    db = rawDb || defaultDbFor(desc.dbType);
    schema = rawSchema || db;
  }

  let url = desc.jdbcUrlTemplate
    .replace(/\{host\}|<host>/g, () => host)
    .replace(/\{database\}|<db>/g, () => db)
    .replace(/\{schema\}/g, () => schema);

  if (effectivePort !== undefined) {
    url = url.replace(/\{port\}|<port>/g, () => String(effectivePort));
  } else {
    url = url.replace(/:(?:\{port\}|<port>)/g, '').replace(/\{port\}|<port>/g, '');
  }

  return url;
}

/**
 * 正向同步：上方连接参数变化时，实时更新 JDBC URL。
 * - 切换 dbType 时，按新方言模板生成对应标准 URL；
 * - 修改 host/port/databaseName/defaultSchema 时，优先在现有 URL 上做结构化增量替换，
 *   完整保留用户已追加的查询参数（如 &clobAsString=1、&serverTimezone=...）、多节点 HA 备机、
 *   Oracle SID/TNS 格式、H2 嵌入式绝对路径以及 SQL Server 分号扩展参数；
 * - 若已有非空 URL 无法匹配结构化正则，直接保留原 URL 绝不覆写破坏。
 */
export function syncJdbcUrlFromFields(params: {
  currentUrl?: string;
  fields: JdbcEndpointFields;
  changedField: JdbcSyncTriggerField;
  dialects: DialectDescriptor[];
}): string | null {
  const { fields, changedField, dialects } = params;
  const desc = findDialectIgnoreCase(fields.dbType, dialects);
  if (!desc) return null;

  if (changedField === 'dbType') {
    return buildJdbcUrlFromTemplate(desc.dbType, fields, dialects, changedField);
  }

  const currentUrl = (params.currentUrl || '').trim();
  if (!currentUrl) {
    return buildJdbcUrlFromTemplate(desc.dbType, fields, dialects, changedField);
  }

  const upper = desc.dbType.toUpperCase();
  const host = (fields.host || '').trim() || '127.0.0.1';
  const hasValidPort = isValidPort(fields.port);
  const rawDb = (fields.databaseName || '').trim();
  const rawSchema = (fields.defaultSchema || '').trim();

  const resolveNextPort = (existingPort: string | undefined, fallbackPort: number): string => {
    if (hasValidPort) return String(fields.port);
    if (existingPort && parseValidPort(existingPort) !== undefined) return existingPort;
    if (isValidPort(desc.defaultPort)) return String(desc.defaultPort);
    return String(fallbackPort);
  };

  // 1. ORACLE
  if (upper === 'ORACLE') {
    if (changedField === 'defaultSchema') {
      return currentUrl;
    }

    // 1a. Easy Connect with //: jdbc:oracle:thin:@//host[:port][/service][?params]
    const easyRe =
      /^(jdbc:oracle:[^:@\s]+:(?:[^/@\s]+(?:\/[^@\s]*)?)?@\/\/)(\[[^\]]+\]|[^/:?\s]+)(?::([^:/?#\s]*))?(?:\/([^?;#\s]*))?([?#].*)?$/i;
    const easyMatch = currentUrl.match(easyRe);
    if (easyMatch) {
      const [, prefix, , existingPort, existingDb, tail = ''] = easyMatch;
      const nextPort = resolveNextPort(existingPort, 1521);
      const nextDb =
        changedField === 'databaseName'
          ? rawDb || defaultDbFor('ORACLE')
          : rawDb || existingDb || defaultDbFor('ORACLE');
      return `${prefix}${host}:${nextPort}/${nextDb}${tail}`;
    }

    // 1b. Classic SID: jdbc:oracle:thin:@host:port:sid
    const sidRe =
      /^(jdbc:oracle:[^:@\s]+:(?:[^/@\s]+(?:\/[^@\s]*)?)?@)(?!\/\/)(?!\()(\[[^\]]+\]|[^/:?\s]+):(\d+):([^?;#\s]+)([?#].*)?$/i;
    const sidMatch = currentUrl.match(sidRe);
    if (sidMatch) {
      const [, prefix, , existingPort, existingDb, tail = ''] = sidMatch;
      const nextPort = resolveNextPort(existingPort, 1521);
      const nextDb =
        changedField === 'databaseName'
          ? rawDb || defaultDbFor('ORACLE')
          : rawDb || existingDb || defaultDbFor('ORACLE');
      return `${prefix}${host}:${nextPort}:${nextDb}${tail}`;
    }

    // 1c. Easy Connect without //: jdbc:oracle:thin:@host[:port]/service[?params]
    const easyNoSlashRe =
      /^(jdbc:oracle:[^:@\s]+:(?:[^/@\s]+(?:\/[^@\s]*)?)?@)(?!\/\/)(?!\()(\[[^\]]+\]|[^/:?\s]+)(?::([^:/?#\s]*))?\/([^?;#\s]*)([?#].*)?$/i;
    const easyNoSlashMatch = currentUrl.match(easyNoSlashRe);
    if (easyNoSlashMatch) {
      const [, prefix, , existingPort, existingDb, tail = ''] = easyNoSlashMatch;
      const nextPort = resolveNextPort(existingPort, 1521);
      const nextDb =
        changedField === 'databaseName'
          ? rawDb || defaultDbFor('ORACLE')
          : rawDb || existingDb || defaultDbFor('ORACLE');
      return `${prefix}${host}:${nextPort}/${nextDb}${tail}`;
    }

    // 1d. TNS Descriptor: jdbc:oracle:thin:@(DESCRIPTION=...)
    if (/^jdbc:oracle:[^@\s]*@\s*\(/i.test(currentUrl)) {
      let patched = currentUrl;
      if (changedField === 'host') {
        patched = patched.replace(
          /(\(\s*HOST\s*=\s*)([^)\s]+)(\s*\))/i,
          (_, p1, _p2, p3) => `${p1}${host}${p3}`
        );
      } else if (changedField === 'port' && hasValidPort) {
        patched = patched.replace(
          /(\(\s*PORT\s*=\s*)(\d+)(\s*\))/i,
          (_, p1, _p2, p3) => `${p1}${fields.port}${p3}`
        );
      } else if (changedField === 'databaseName' && rawDb) {
        if (/\(\s*SERVICE_NAME\s*=/i.test(patched)) {
          patched = patched.replace(
            /(\(\s*SERVICE_NAME\s*=\s*)([^)\s]+)(\s*\))/i,
            (_, p1, _p2, p3) => `${p1}${rawDb}${p3}`
          );
        } else if (/\(\s*SID\s*=/i.test(patched)) {
          patched = patched.replace(
            /(\(\s*SID\s*=\s*)([^)\s]+)(\s*\))/i,
            (_, p1, _p2, p3) => `${p1}${rawDb}${p3}`
          );
        }
      }
      return patched;
    }

    return currentUrl;
  }

  // 2. OPENGAUSS / POSTGRESQL / GAUSSDB
  if (upper === 'OPENGAUSS' || upper === 'POSTGRESQL' || upper === 'GAUSSDB') {
    const ogRe =
      /^(jdbc:(?:opengauss|postgresql|gaussdb):\/\/(?:[^/?#@\s]+@)?)(\[[^\]]+\]|[^/:?,\s]+)(?::([^/?,\s#]*))?((?:,[^/?\s]+)*)(?:\/([^?;#\s]*))?(?:\?([^#]*))?(#.*)?$/i;
    const m = currentUrl.match(ogRe);
    if (m) {
      const [, prefix, , existingPort, extraHosts = '', existingDb, existingQuery, hash = ''] = m;
      const nextPort = resolveNextPort(existingPort, 5432);
      const nextDb =
        changedField === 'databaseName'
          ? rawDb || defaultDbFor(upper)
          : rawDb || existingDb || defaultDbFor(upper);
      let nextQuery = existingQuery || '';
      if (changedField === 'defaultSchema') {
        nextQuery = patchQueryParam(nextQuery, 'currentSchema', rawSchema);
      } else if (rawSchema && !getQueryParamIgnoreCase(nextQuery, 'currentSchema')) {
        nextQuery = patchQueryParam(nextQuery, 'currentSchema', rawSchema);
      }
      return `${prefix}${host}:${nextPort}${extraHosts}/${nextDb}${nextQuery ? `?${nextQuery}` : ''}${hash}`;
    }
    return currentUrl;
  }

  // 3. DM8 (达梦)
  if (upper === 'DM8') {
    const dmRe =
      /^(jdbc:dm:\/\/(?:[^/?#@\s]+@)?)(\[[^\]]+\]|[^/:?,\s]+)(?::([^/?,\s#]*))?((?:,[^/?\s]+)*)(?:\/([^?;#\s]*))?(?:\?([^#]*))?(#.*)?$/i;
    const m = currentUrl.match(dmRe);
    if (m) {
      const [, prefix, , existingPort, extraHosts = '', existingPathDb, existingQuery, hash = ''] = m;
      const nextPort = resolveNextPort(existingPort, 5236);
      let nextPathDb = existingPathDb || '';
      let nextQuery = existingQuery || '';

      if (changedField === 'defaultSchema') {
        nextQuery = patchQueryParam(nextQuery, 'schema', rawSchema);
      } else if (changedField === 'databaseName') {
        if (existingPathDb) {
          nextPathDb = rawDb;
        } else {
          nextQuery = patchQueryParam(nextQuery, 'schema', rawDb);
        }
      }

      const pathPart = nextPathDb ? `/${nextPathDb}` : '';
      return `${prefix}${host}:${nextPort}${extraHosts}${pathPart}${nextQuery ? `?${nextQuery}` : ''}${hash}`;
    }
    return currentUrl;
  }

  // 4. MYSQL / MARIADB
  if (upper === 'MYSQL') {
    if (changedField === 'defaultSchema') {
      return currentUrl;
    }

    const myRe =
      /^(jdbc:(?:mysql|mariadb):\/\/(?:[^/?#@\s]+@)?)(\[[^\]]+\]|[^/:?,\s]+)(?::([^/?,\s#]*))?((?:,[^/?\s]+)*)(?:\/([^?;#\s]*))?(?:\?([^#]*))?(#.*)?$/i;
    const m = currentUrl.match(myRe);
    if (m) {
      const [, prefix, , existingPort, extraHosts = '', existingDb, existingQuery, hash = ''] = m;
      const nextPort = resolveNextPort(existingPort, 3306);
      const nextDb =
        changedField === 'databaseName'
          ? rawDb || defaultDbFor('MYSQL')
          : rawDb || existingDb || defaultDbFor('MYSQL');
      return `${prefix}${host}:${nextPort}${extraHosts}/${nextDb}${existingQuery ? `?${existingQuery}` : ''}${hash}`;
    }
    return currentUrl;
  }

  // 5. H2
  if (upper === 'H2') {
    const h2TcpRe =
      /^(jdbc:h2:(?:tcp|ssl):\/\/)(\[[^\]]+\]|[^/:;?\s]+)(?::([^/:;?\s]*))?\/([^;?]*)(.*)$/i;
    const tcpMatch = currentUrl.match(h2TcpRe);
    if (tcpMatch) {
      if (changedField === 'defaultSchema') {
        return currentUrl;
      }
      const [, prefix, , existingPort, existingDb, tail = ''] = tcpMatch;
      const portPart = hasValidPort
        ? `:${fields.port}`
        : existingPort && parseValidPort(existingPort) !== undefined
          ? `:${existingPort}`
          : '';
      const trimmedExisting = existingDb.trim();
      const nextDb =
        changedField === 'databaseName'
          ? rawDb || 'demo'
          : rawDb || trimmedExisting || 'demo';
      return `${prefix}${host}${portPart}/${nextDb}${tail}`;
    }

    // Embedded H2 (file:, mem:, ~/, ./, absolute paths):
    // host / port / defaultSchema never alter embedded H2 file/mem URLs.
    if (/^jdbc:h2:(?!tcp:\/\/)(?!ssl:\/\/)/i.test(currentUrl)) {
      if (changedField !== 'databaseName') {
        return currentUrl;
      }
      const h2EmbeddedRe = /^(jdbc:h2:(?:file:(?:\.\/data\/)?|mem:)?)([^;?]*)(.*)$/i;
      const embMatch = currentUrl.match(h2EmbeddedRe);
      if (!embMatch) {
        return currentUrl;
      }
      const [, prefix, rawExistingDb, tail = ''] = embMatch;
      const existingDb = rawExistingDb.trim();
      const lowerPrefix = prefix.toLowerCase();

      if (lowerPrefix === 'jdbc:h2:mem:') {
        const nextDb = rawDb || 'demo';
        return `${prefix}${nextDb}${tail}`;
      }

      if (lowerPrefix === 'jdbc:h2:file:./data/') {
        if (!rawDb) return `${prefix}demo${tail}`;
        if (isPathLikeH2Db(rawDb)) return `jdbc:h2:file:${rawDb}${tail}`;
        return `${prefix}${rawDb}${tail}`;
      }

      const dirPrefix = extractH2DirPrefix(existingDb);
      if (!rawDb) {
        return dirPrefix ? currentUrl : `${prefix}demo${tail}`;
      }
      if (isPathLikeH2Db(rawDb)) {
        return `${prefix}${rawDb}${tail}`;
      }
      if (dirPrefix) {
        return `${prefix}${dirPrefix}${rawDb}${tail}`;
      }
      return `${prefix}${rawDb}${tail}`;
    }

    return currentUrl;
  }

  // 6. GENERIC (supports both /db?params and semicolon ;databaseName=db;key=val such as SQL Server)
  const genericRe =
    /^(jdbc:([a-z0-9_+-]+):\/\/(?:[^/?#@;\s]+@)?)(\[[^\]]+\]|[^/:?,\s;]+)(?::([^/?,\s;#]*))?((?:,[^/?;\s]+)*)(?:\/([^?;#\s]*))?(;[^?#]*)?(?:\?([^#]*))?(#.*)?$/i;
  const gm = currentUrl.match(genericRe);
  if (gm) {
    const [
      ,
      prefix,
      vendor,
      ,
      existingPort,
      extraHosts = '',
      existingPathDb,
      semiTail = '',
      existingQuery,
      hash = '',
    ] = gm;

    const portPart = hasValidPort
      ? `:${fields.port}`
      : existingPort && parseValidPort(existingPort) !== undefined
        ? `:${existingPort}`
        : '';

    let nextPathDb = existingPathDb || '';
    let nextSemiTail = semiTail;
    let nextQuery = existingQuery || '';

    if (changedField === 'defaultSchema') {
      if (getQueryParamIgnoreCase(nextQuery, 'currentSchema') !== undefined) {
        nextQuery = patchQueryParam(nextQuery, 'currentSchema', rawSchema);
      } else if (getQueryParamIgnoreCase(nextQuery, 'schema') !== undefined) {
        nextQuery = patchQueryParam(nextQuery, 'schema', rawSchema);
      } else {
        return currentUrl;
      }
    } else {
      const hasSemiDb =
        Boolean(semiTail) &&
        getSemicolonParamIgnoreCase(semiTail, ['databaseName', 'database']) !== undefined;
      const isSemicolonDbStyle =
        hasSemiDb || (Boolean(semiTail) && !existingPathDb && vendor.toLowerCase() === 'sqlserver');

      if (isSemicolonDbStyle) {
        if (changedField === 'databaseName') {
          nextSemiTail = patchSemicolonParam(
            semiTail,
            ['databaseName', 'database'],
            'databaseName',
            rawDb
          );
        }
      } else {
        nextPathDb = changedField === 'databaseName' ? rawDb : rawDb || existingPathDb || '';
      }
    }

    const pathPart = nextPathDb ? `/${nextPathDb}` : '';
    return `${prefix}${host}${portPart}${extraHosts}${pathPart}${nextSemiTail}${nextQuery ? `?${nextQuery}` : ''}${hash}`;
  }

  return currentUrl;
}

/**
 * 反向解析：当用户手工编辑或粘贴 JDBC URL 时，实时解析其中的数据库类型、主机、端口、库名与默认 Schema。
 * 输入未完成或格式暂不合法时，仅返回成功解析出的有效字段，不破坏已有输入。
 */
export function parseJdbcUrl(
  rawUrl: string,
  dialects: DialectDescriptor[]
): ParsedJdbcUrl | null {
  const url = (rawUrl || '').trim();
  if (!url || !/^jdbc:/i.test(url)) return null;

  // 1. ORACLE
  if (/^jdbc:oracle:/i.test(url)) {
    const out: ParsedJdbcUrl = {
      dbType: resolveDialectType(['ORACLE'], dialects),
    };

    // 1a. Easy Connect with //: jdbc:oracle:thin:@//host[:port][/service][?params]
    const easyRe =
      /^jdbc:oracle:[^:@\s]+:(?:[^/@\s]+(?:\/[^@\s]*)?)?@\/\/(\[[^\]]+\]|[^/:?\s]+)(?::([^:/?#\s]*))?(?:\/([^?;#\s]*))?(?:[?#].*)?$/i;
    const easyMatch = url.match(easyRe);
    if (easyMatch) {
      const [, host, portStr, db] = easyMatch;
      if (host && host !== '{host}') out.host = host.trim();
      const port = parseValidPort(portStr);
      if (port !== undefined) out.port = port;
      if (db && db !== '{database}') out.databaseName = db.trim();
      return out;
    }

    // 1b. Classic SID: jdbc:oracle:thin:@host:port:sid
    const sidRe =
      /^jdbc:oracle:[^:@\s]+:(?:[^/@\s]+(?:\/[^@\s]*)?)?@(?!\/\/)(?!\()(\[[^\]]+\]|[^/:?\s]+):([^:/?#\s]+):([^?;#\s]+)(?:[?#].*)?$/i;
    const sidMatch = url.match(sidRe);
    if (sidMatch) {
      const [, host, portStr, sid] = sidMatch;
      if (host && host !== '{host}') out.host = host.trim();
      const port = parseValidPort(portStr);
      if (port !== undefined) out.port = port;
      if (sid && sid !== '{database}') out.databaseName = sid.trim();
      return out;
    }

    // 1c. Easy Connect without //: jdbc:oracle:thin:@host[:port]/service[?params]
    const easyNoSlashRe =
      /^jdbc:oracle:[^:@\s]+:(?:[^/@\s]+(?:\/[^@\s]*)?)?@(?!\/\/)(?!\()(\[[^\]]+\]|[^/:?\s]+)(?::([^:/?#\s]*))?\/([^?;#\s]*)(?:[?#].*)?$/i;
    const easyNoSlashMatch = url.match(easyNoSlashRe);
    if (easyNoSlashMatch) {
      const [, host, portStr, db] = easyNoSlashMatch;
      if (host && host !== '{host}') out.host = host.trim();
      const port = parseValidPort(portStr);
      if (port !== undefined) out.port = port;
      if (db && db !== '{database}') out.databaseName = db.trim();
      return out;
    }

    // 1d. TNS Descriptor: (HOST=...)(PORT=...)(SERVICE_NAME=... | SID=...)
    if (/^jdbc:oracle:[^@\s]*@\s*\(/i.test(url)) {
      const hostM = url.match(/\(\s*HOST\s*=\s*([^)\s]+)\s*\)/i);
      const portM = url.match(/\(\s*PORT\s*=\s*(\d+)\s*\)/i);
      const svcM = url.match(/\(\s*(?:SERVICE_NAME|SID)\s*=\s*([^)\s]+)\s*\)/i);
      if (hostM?.[1]) out.host = hostM[1].trim();
      const port = parseValidPort(portM?.[1]);
      if (port !== undefined) out.port = port;
      if (svcM?.[1]) out.databaseName = svcM[1].trim();
      return out;
    }

    return out;
  }

  // 2. OPENGAUSS / GAUSSDB / POSTGRESQL
  if (/^jdbc:(?:opengauss|postgresql|gaussdb):/i.test(url)) {
    const isPg = /^jdbc:postgresql:/i.test(url);
    const out: ParsedJdbcUrl = {
      dbType: resolveDialectType(
        isPg ? ['POSTGRESQL', 'OPENGAUSS'] : ['OPENGAUSS', 'POSTGRESQL'],
        dialects
      ),
    };
    const re =
      /^jdbc:(?:opengauss|postgresql|gaussdb):\/\/(?:[^/?#@\s]+@)?(\[[^\]]+\]|[^/:?,\s]+)(?::([^/?,\s#]*))?(?:,[^/?\s]+)*(?:\/([^?;#\s]*))?(?:\?([^#]*))?/i;
    const m = url.match(re);
    if (m) {
      const [, host, portStr, db, query] = m;
      if (host && host !== '{host}') out.host = host.trim();
      const port = parseValidPort(portStr);
      if (port !== undefined) out.port = port;
      if (db && db !== '{database}') out.databaseName = db.trim();
      const schema = getQueryParamIgnoreCase(query, 'currentSchema');
      if (schema && schema !== '{schema}') out.defaultSchema = schema;
    }
    return out;
  }

  // 3. DM8 (达梦)：按确认约定，?schema= 同时回填「库名」与「默认 Schema」
  if (/^jdbc:dm:/i.test(url)) {
    const out: ParsedJdbcUrl = {
      dbType: resolveDialectType(['DM8'], dialects),
    };
    const re =
      /^jdbc:dm:\/\/(?:[^/?#@\s]+@)?(\[[^\]]+\]|[^/:?,\s]+)(?::([^/?,\s#]*))?(?:,[^/?\s]+)*(?:\/([^?;#\s]*))?(?:\?([^#]*))?/i;
    const m = url.match(re);
    if (m) {
      const [, host, portStr, pathDb, query] = m;
      if (host && host !== '{host}') out.host = host.trim();
      const port = parseValidPort(portStr);
      if (port !== undefined) out.port = port;
      const cleanPathDb = pathDb && pathDb !== '{database}' ? pathDb.trim() : undefined;
      const schemaParam = getQueryParamIgnoreCase(query, 'schema');
      const cleanSchema =
        schemaParam && schemaParam !== '{schema}' && schemaParam !== '{database}'
          ? schemaParam
          : undefined;
      if (cleanPathDb && cleanSchema) {
        out.databaseName = cleanPathDb;
        out.defaultSchema = cleanSchema;
      } else if (cleanSchema) {
        out.databaseName = cleanSchema;
        out.defaultSchema = cleanSchema;
      } else if (cleanPathDb) {
        out.databaseName = cleanPathDb;
        out.defaultSchema = cleanPathDb;
      }
    }
    return out;
  }

  // 4. MYSQL / MARIADB
  if (/^jdbc:(?:mysql|mariadb):/i.test(url)) {
    const out: ParsedJdbcUrl = {
      dbType: resolveDialectType(['MYSQL'], dialects),
    };
    const re =
      /^jdbc:(?:mysql|mariadb):\/\/(?:[^/?#@\s]+@)?(\[[^\]]+\]|[^/:?,\s]+)(?::([^/?,\s#]*))?(?:,[^/?\s]+)*(?:\/([^?;#\s]*))?(?:\?([^#]*))?/i;
    const m = url.match(re);
    if (m) {
      const [, host, portStr, db] = m;
      if (host && host !== '{host}') out.host = host.trim();
      const port = parseValidPort(portStr);
      if (port !== undefined) out.port = port;
      if (db && db !== '{database}') out.databaseName = db.trim();
    }
    return out;
  }

  // 5. H2
  if (/^jdbc:h2:/i.test(url)) {
    const out: ParsedJdbcUrl = {
      dbType: resolveDialectType(['H2'], dialects),
    };
    const tcpMatch = url.match(
      /^jdbc:h2:(?:tcp|ssl):\/\/(\[[^\]]+\]|[^/:;?\s]+)(?::([^/:;?\s]*))?\/([^;?]+)/i
    );
    if (tcpMatch) {
      const [, host, portStr, db] = tcpMatch;
      if (host) out.host = host.trim();
      const port = parseValidPort(portStr);
      if (port !== undefined) out.port = port;
      const trimmedDb = db.trim();
      if (trimmedDb && trimmedDb !== '{database}') out.databaseName = trimmedDb;
      return out;
    }
    const embMatch = url.match(
      /^jdbc:h2:(?!tcp:\/\/)(?!ssl:\/\/)(?:file:(?:\.\/data\/)?|mem:)?([^;?]+)/i
    );
    const trimmedEmbDb = embMatch?.[1]?.trim();
    if (trimmedEmbDb && trimmedEmbDb !== '{database}') {
      out.databaseName = trimmedEmbDb;
    }
    return out;
  }

  // 6. GENERIC: jdbc:<vendor>://host[:port][/db][;key=val][?params]
  const genericMatch = url.match(
    /^jdbc:([a-z0-9_+-]+):\/\/(?:[^/?#@;\s]+@)?(\[[^\]]+\]|[^/:?,\s;]+)(?::([^/?,\s;#]*))?(?:,[^/?;\s]+)*(?:\/([^?;#\s]*))?(;[^?#]*)?(?:\?([^#]*))?/i
  );
  if (genericMatch) {
    const [, vendor, host, portStr, pathDb, semiTail, query] = genericMatch;
    if (vendor === '<vendor>') return null;
    const out: ParsedJdbcUrl = {};
    if (host && host !== '<host>' && host !== '{host}') out.host = host.trim();
    const port = parseValidPort(portStr);
    if (port !== undefined) out.port = port;
    const semiDb = getSemicolonParamIgnoreCase(semiTail, ['databaseName', 'database']);
    const resolvedDb =
      pathDb && pathDb !== '<db>' && pathDb !== '{database}'
        ? pathDb.trim()
        : semiDb && semiDb !== '<db>' && semiDb !== '{database}'
          ? semiDb.trim()
          : undefined;
    if (resolvedDb) out.databaseName = resolvedDb;
    const schema =
      getQueryParamIgnoreCase(query, 'currentSchema') || getQueryParamIgnoreCase(query, 'schema');
    if (schema && schema !== '{schema}') out.defaultSchema = schema;
    return Object.keys(out).length > 0 ? out : null;
  }

  return null;
}

/**
 * 计算数据源表单双向实时同步需要回写的字段补丁（供 DatasourcesPage 与单测共用）。
 */
export function computeDatasourceFormSyncPatch(params: {
  changedValues: Record<string, unknown>;
  allValues: DatasourceFormSyncValues;
  dialects: DialectDescriptor[];
}): Partial<DatasourceFormSyncValues> {
  const { changedValues, allValues, dialects } = params;
  if (dialects.length === 0) return {};

  // Reverse sync: JDBC URL edited or pasted -> auto-fill dbType / driverClass / host / port / databaseName / defaultSchema
  if ('jdbcUrl' in changedValues) {
    const rawUrl = String(changedValues.jdbcUrl ?? '');
    const parsed = parseJdbcUrl(rawUrl, dialects);
    if (!parsed) return {};

    const patch: Partial<DatasourceFormSyncValues> = {};
    const prevDbType = String(allValues.dbType || '');
    let dbTypeChanged = false;
    let nextDesc: DialectDescriptor | undefined;

    if (parsed.dbType && parsed.dbType.toUpperCase() !== prevDbType.toUpperCase()) {
      const prevDesc = findDialectIgnoreCase(prevDbType, dialects);
      nextDesc = findDialectIgnoreCase(parsed.dbType, dialects);
      if (nextDesc) {
        dbTypeChanged = true;
        patch.dbType = nextDesc.dbType;
        const curDriver = String(allValues.driverClass || '').trim();
        const isBuiltInDriver =
          !curDriver ||
          (prevDesc && curDriver === prevDesc.defaultDriverClass) ||
          dialects.some((d) => d.defaultDriverClass && d.defaultDriverClass === curDriver);
        if (isBuiltInDriver) {
          patch.driverClass = nextDesc.defaultDriverClass;
        }
      }
    }

    if (parsed.host !== undefined && parsed.host !== allValues.host) {
      patch.host = parsed.host;
    }

    if (parsed.port !== undefined) {
      if (parsed.port !== allValues.port) {
        patch.port = parsed.port;
      }
    } else if (dbTypeChanged && nextDesc) {
      const fallbackPort = isValidPort(nextDesc.defaultPort) ? nextDesc.defaultPort : undefined;
      if (fallbackPort !== allValues.port) {
        patch.port = fallbackPort;
      }
    }

    if (parsed.databaseName !== undefined && parsed.databaseName !== allValues.databaseName) {
      patch.databaseName = parsed.databaseName;
    }

    const effectiveDbTypeUpper = (nextDesc?.dbType || prevDbType).toUpperCase();
    const dialectUsesUrlSchema =
      effectiveDbTypeUpper === 'OPENGAUSS' ||
      effectiveDbTypeUpper === 'POSTGRESQL' ||
      effectiveDbTypeUpper === 'GAUSSDB' ||
      effectiveDbTypeUpper === 'DM8';

    if (parsed.defaultSchema !== undefined) {
      if (parsed.defaultSchema !== allValues.defaultSchema) {
        patch.defaultSchema = parsed.defaultSchema;
      }
    } else if ((dbTypeChanged || dialectUsesUrlSchema) && allValues.defaultSchema) {
      patch.defaultSchema = '';
    }

    return patch;
  }

  // Forward sync: dbType / host / port / databaseName / defaultSchema changed -> real-time assemble or patch JDBC URL
  const triggerKeys: JdbcSyncTriggerField[] = [
    'dbType',
    'host',
    'port',
    'databaseName',
    'defaultSchema',
  ];
  const triggerField = triggerKeys.find((k) => k in changedValues);
  if (!triggerField) return {};

  const desc = findDialectIgnoreCase(allValues.dbType, dialects);
  if (!desc) return {};

  const patch: Partial<DatasourceFormSyncValues> = {};
  let effectivePort = allValues.port;
  let effectiveDb = allValues.databaseName;
  let effectiveSchema = allValues.defaultSchema;

  if (triggerField === 'dbType') {
    const nextPort = isValidPort(desc.defaultPort) ? desc.defaultPort : undefined;
    effectivePort = nextPort;
    patch.port = nextPort;

    const curDriver = String(allValues.driverClass || '').trim();
    const isBuiltInDriver =
      !curDriver ||
      dialects.some((d) => d.defaultDriverClass && d.defaultDriverClass === curDriver);
    if (isBuiltInDriver) {
      patch.driverClass = desc.defaultDriverClass;
    }

    const trimmedDb = String(allValues.databaseName ?? '').trim();
    if (!trimmedDb || isKnownDefaultDbName(trimmedDb)) {
      effectiveDb = defaultDbFor(desc.dbType);
      patch.databaseName = effectiveDb;
    }

    const trimmedSchema = String(allValues.defaultSchema ?? '').trim();
    if (desc.dbType.toUpperCase() === 'DM8') {
      if (!trimmedSchema || isKnownDefaultDbName(trimmedSchema)) {
        effectiveSchema = String(effectiveDb || '').trim() || 'SYSDBA';
        patch.defaultSchema = effectiveSchema;
      }
    } else if (trimmedSchema && isKnownDefaultDbName(trimmedSchema)) {
      effectiveSchema = '';
      patch.defaultSchema = '';
    }
  } else if (
    desc.dbType.toUpperCase() === 'DM8' &&
    (triggerField === 'defaultSchema' || triggerField === 'databaseName')
  ) {
    const currentUrlStr = String(allValues.jdbcUrl || '').trim();
    const hasDmPathDb =
      /^jdbc:dm:\/\/(?:[^/?#@\s]+@)?(?:\[[^\]]+\]|[^/:?,\s]+)(?::[^/?,\s#]*)?(?:,[^/?\s]+)*\/[^?;#\s]+/i.test(
        currentUrlStr
      );
    if (!hasDmPathDb) {
      if (triggerField === 'defaultSchema') {
        const nextSchema = String(allValues.defaultSchema ?? '');
        if (nextSchema !== String(allValues.databaseName ?? '')) {
          effectiveDb = nextSchema;
          patch.databaseName = nextSchema;
        }
      } else if (triggerField === 'databaseName') {
        const nextDb = String(allValues.databaseName ?? '');
        if (nextDb !== String(allValues.defaultSchema ?? '')) {
          effectiveSchema = nextDb;
          patch.defaultSchema = nextDb;
        }
      }
    }
  }

  const nextUrl = syncJdbcUrlFromFields({
    currentUrl: String(allValues.jdbcUrl || ''),
    fields: {
      dbType: desc.dbType,
      host: allValues.host,
      port: effectivePort,
      databaseName: effectiveDb,
      defaultSchema: effectiveSchema,
    },
    changedField: triggerField,
    dialects,
  });

  if (nextUrl && nextUrl !== String(allValues.jdbcUrl || '')) {
    patch.jdbcUrl = nextUrl;
  }

  return patch;
}
