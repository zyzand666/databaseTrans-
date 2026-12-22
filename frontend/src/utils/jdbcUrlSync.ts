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

function parseValidPort(raw?: string): number | undefined {
  if (!raw) return undefined;
  const trimmed = raw.trim();
  if (!/^\d+$/.test(trimmed)) return undefined;
  const n = Number(trimmed);
  if (!Number.isInteger(n) || n < 1 || n > 65535) return undefined;
  return n;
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
  const parts = (queryStr || '').split('&').filter((p) => p.length > 0);
  const out: string[] = [];
  let replaced = false;

  for (const part of parts) {
    const eqIdx = part.indexOf('=');
    const rawKey = eqIdx >= 0 ? part.slice(0, eqIdx) : part;
    if (rawKey.trim().toLowerCase() === target) {
      if (!replaced && trimmedVal) {
        out.push(`${rawKey}=${trimmedVal}`);
      }
      replaced = true;
    } else {
      out.push(part);
    }
  }

  if (!replaced && trimmedVal) {
    out.push(`${paramName}=${trimmedVal}`);
  }

  return out.join('&');
}

function resolveDialectType(candidates: string[], dialects: DialectDescriptor[]): string | undefined {
  for (const c of candidates) {
    const found = dialects.find((d) => d.dbType.toUpperCase() === c.toUpperCase());
    if (found) return found.dbType;
  }
  return candidates[0];
}

function defaultDbFor(dbType: string): string {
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
  const desc = dialects.find((d) => d.dbType === dbType);
  if (!desc) return null;

  const host = (fields.host || '').trim() || '127.0.0.1';
  const port =
    fields.port !== undefined && fields.port !== null && Number.isFinite(fields.port)
      ? fields.port
      : desc.defaultPort;
  const rawDb = (fields.databaseName || '').trim();
  const rawSchema = (fields.defaultSchema || '').trim();

  let db: string;
  let schema: string;
  if (dbType.toUpperCase() === 'DM8') {
    const dmSchema =
      changedField === 'databaseName'
        ? rawDb || rawSchema || 'SYSDBA'
        : rawSchema || rawDb || 'SYSDBA';
    db = dmSchema;
    schema = dmSchema;
  } else {
    db = rawDb || defaultDbFor(dbType);
    schema = rawSchema || db;
  }

  return desc.jdbcUrlTemplate
    .replace(/\{host\}|<host>/g, host)
    .replace(/\{port\}|<port>/g, String(port))
    .replace(/\{database\}|<db>/g, db)
    .replace(/\{schema\}/g, schema);
}

/**
 * 正向同步：上方连接参数变化时，实时更新 JDBC URL。
 * - 切换 dbType 时，按新方言模板生成对应标准 URL；
 * - 修改 host/port/databaseName/defaultSchema 时，优先在现有 URL 上做结构化增量替换，
 *   完整保留用户已追加的查询参数（如 &clobAsString=1、&serverTimezone=...）及 Oracle SID/TNS 格式。
 */
export function syncJdbcUrlFromFields(params: {
  currentUrl?: string;
  fields: JdbcEndpointFields;
  changedField: JdbcSyncTriggerField;
  dialects: DialectDescriptor[];
}): string | null {
  const { fields, changedField, dialects } = params;
  const dbType = (fields.dbType || '').trim();
  if (!dbType) return null;
  const desc = dialects.find((d) => d.dbType === dbType);
  if (!desc) return null;

  if (changedField === 'dbType') {
    return buildJdbcUrlFromTemplate(dbType, fields, dialects, changedField);
  }

  const currentUrl = (params.currentUrl || '').trim();
  if (!currentUrl) {
    return buildJdbcUrlFromTemplate(dbType, fields, dialects, changedField);
  }

  const upper = dbType.toUpperCase();
  const host = (fields.host || '').trim() || '127.0.0.1';
  const hasPort =
    fields.port !== undefined && fields.port !== null && Number.isFinite(fields.port);
  const rawDb = (fields.databaseName || '').trim();
  const rawSchema = (fields.defaultSchema || '').trim();

  // 1. ORACLE
  if (upper === 'ORACLE') {
    // 1a. Easy Connect: jdbc:oracle:thin:@//host:port/service?params
    const easyRe =
      /^(jdbc:oracle:[^:@\s]+:(?:[^/@\s]+(?:\/[^@\s]*)?)?@\/\/)([^/:?\s]+)(?::(\d+))?(?:\/([^?;#\s]*))?([?#].*)?$/i;
    const easyMatch = currentUrl.match(easyRe);
    if (easyMatch) {
      const [, prefix, , existingPort, existingDb, tail = ''] = easyMatch;
      const nextPort = hasPort ? String(fields.port) : existingPort || String(desc.defaultPort || 1521);
      const nextDb =
        changedField === 'databaseName'
          ? rawDb || defaultDbFor('ORACLE')
          : rawDb || existingDb || defaultDbFor('ORACLE');
      return `${prefix}${host}:${nextPort}/${nextDb}${tail}`;
    }

    // 1b. Classic SID: jdbc:oracle:thin:@host:port:sid
    const sidRe =
      /^(jdbc:oracle:[^:@\s]+:(?:[^/@\s]+(?:\/[^@\s]*)?)?@)(?!\/\/)(?!\()([^/:?\s]+):(\d+):([^?;#\s]+)([?#].*)?$/i;
    const sidMatch = currentUrl.match(sidRe);
    if (sidMatch) {
      const [, prefix, , existingPort, existingDb, tail = ''] = sidMatch;
      const nextPort = hasPort ? String(fields.port) : existingPort || String(desc.defaultPort || 1521);
      const nextDb =
        changedField === 'databaseName'
          ? rawDb || defaultDbFor('ORACLE')
          : rawDb || existingDb || defaultDbFor('ORACLE');
      return `${prefix}${host}:${nextPort}:${nextDb}${tail}`;
    }

    // 1c. TNS Descriptor: jdbc:oracle:thin:@(DESCRIPTION=...)
    if (/^jdbc:oracle:[^@\s]*@\s*\(/i.test(currentUrl)) {
      let patched = currentUrl;
      if (changedField === 'host') {
        patched = patched.replace(/(\(\s*HOST\s*=\s*)([^)\s]+)(\s*\))/i, `$1${host}$3`);
      } else if (changedField === 'port' && hasPort) {
        patched = patched.replace(/(\(\s*PORT\s*=\s*)(\d+)(\s*\))/i, `$1${fields.port}$3`);
      } else if (changedField === 'databaseName' && rawDb) {
        if (/\(\s*SERVICE_NAME\s*=/i.test(patched)) {
          patched = patched.replace(/(\(\s*SERVICE_NAME\s*=\s*)([^)\s]+)(\s*\))/i, `$1${rawDb}$3`);
        } else if (/\(\s*SID\s*=/i.test(patched)) {
          patched = patched.replace(/(\(\s*SID\s*=\s*)([^)\s]+)(\s*\))/i, `$1${rawDb}$3`);
        }
      }
      return patched;
    }

    return buildJdbcUrlFromTemplate(dbType, fields, dialects, changedField);
  }

  // 2. OPENGAUSS / POSTGRESQL / GAUSSDB
  if (upper === 'OPENGAUSS' || upper === 'POSTGRESQL' || upper === 'GAUSSDB') {
    const ogRe =
      /^(jdbc:(?:opengauss|postgresql|gaussdb):\/\/(?:[^/?#@\s]+@)?)([^/:?\s,]+)(?::(\d+))?(?:\/([^?;#\s]*))?(?:\?([^#]*))?(#.*)?$/i;
    const m = currentUrl.match(ogRe);
    if (m) {
      const [, prefix, , existingPort, existingDb, existingQuery, hash = ''] = m;
      const nextPort = hasPort ? String(fields.port) : existingPort || String(desc.defaultPort || 5432);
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
      return `${prefix}${host}:${nextPort}/${nextDb}${nextQuery ? `?${nextQuery}` : ''}${hash}`;
    }
    return buildJdbcUrlFromTemplate(dbType, fields, dialects, changedField);
  }

  // 3. DM8 (达梦)
  if (upper === 'DM8') {
    const dmRe =
      /^(jdbc:dm:\/\/(?:[^/?#@\s]+@)?)([^/:?\s,]+)(?::(\d+))?(?:\/([^?;#\s]*))?(?:\?([^#]*))?(#.*)?$/i;
    const m = currentUrl.match(dmRe);
    if (m) {
      const [, prefix, , existingPort, existingPathDb, existingQuery, hash = ''] = m;
      const nextPort = hasPort ? String(fields.port) : existingPort || String(desc.defaultPort || 5236);
      let nextPathDb = existingPathDb || '';
      let nextQuery = existingQuery || '';

      if (changedField === 'defaultSchema') {
        const targetSchema = rawSchema || rawDb;
        nextQuery = patchQueryParam(nextQuery, 'schema', targetSchema);
      } else if (changedField === 'databaseName') {
        if (existingPathDb) {
          nextPathDb = rawDb;
        } else {
          const targetSchema = rawDb || rawSchema;
          nextQuery = patchQueryParam(nextQuery, 'schema', targetSchema);
        }
      }

      const pathPart = nextPathDb ? `/${nextPathDb}` : '';
      return `${prefix}${host}:${nextPort}${pathPart}${nextQuery ? `?${nextQuery}` : ''}${hash}`;
    }
    return buildJdbcUrlFromTemplate(dbType, fields, dialects, changedField);
  }

  // 4. MYSQL / MARIADB
  if (upper === 'MYSQL') {
    const myRe =
      /^(jdbc:(?:mysql|mariadb):\/\/(?:[^/?#@\s]+@)?)([^/:?\s,]+)(?::(\d+))?(?:\/([^?;#\s]*))?(?:\?([^#]*))?(#.*)?$/i;
    const m = currentUrl.match(myRe);
    if (m) {
      const [, prefix, , existingPort, existingDb, existingQuery, hash = ''] = m;
      const nextPort = hasPort ? String(fields.port) : existingPort || String(desc.defaultPort || 3306);
      const nextDb =
        changedField === 'databaseName'
          ? rawDb || defaultDbFor('MYSQL')
          : rawDb || existingDb || defaultDbFor('MYSQL');
      return `${prefix}${host}:${nextPort}/${nextDb}${existingQuery ? `?${existingQuery}` : ''}${hash}`;
    }
    return buildJdbcUrlFromTemplate(dbType, fields, dialects, changedField);
  }

  // 5. H2
  if (upper === 'H2') {
    const h2TcpRe = /^(jdbc:h2:tcp:\/\/)([^/:;?\s]+)(?::(\d+))?\/([^;?\s]*)(.*)$/i;
    const tcpMatch = currentUrl.match(h2TcpRe);
    if (tcpMatch) {
      const [, prefix, , existingPort, existingDb, tail = ''] = tcpMatch;
      const portPart = hasPort
        ? `:${fields.port}`
        : existingPort
          ? `:${existingPort}`
          : '';
      const nextDb = rawDb || existingDb || 'demo';
      return `${prefix}${host}${portPart}/${nextDb}${tail}`;
    }
    const h2EmbeddedRe = /^(jdbc:h2:(?:file:(?:\.\/data\/)?|mem:))([^;?\s]*)(.*)$/i;
    const embMatch = currentUrl.match(h2EmbeddedRe);
    if (embMatch) {
      const [, prefix, existingDb, tail = ''] = embMatch;
      const nextDb = rawDb || existingDb || 'demo';
      return `${prefix}${nextDb}${tail}`;
    }
    return buildJdbcUrlFromTemplate(dbType, fields, dialects, changedField);
  }

  // 6. GENERIC (or any other standard jdbc:<vendor>://host:port/db?params)
  const genericRe =
    /^(jdbc:[a-z0-9_+-]+:\/\/(?:[^/?#@\s]+@)?)([^/:?\s,]+)(?::(\d+))?(?:\/([^?;#\s]*))?(?:\?([^#]*))?(#.*)?$/i;
  const gm = currentUrl.match(genericRe);
  if (gm) {
    const [, prefix, , existingPort, existingDb, existingQuery, hash = ''] = gm;
    const nextPort = hasPort ? String(fields.port) : existingPort || String(desc.defaultPort || 3306);
    const nextDb = rawDb || existingDb || '';
    const pathPart = nextDb ? `/${nextDb}` : '';
    return `${prefix}${host}:${nextPort}${pathPart}${existingQuery ? `?${existingQuery}` : ''}${hash}`;
  }

  return buildJdbcUrlFromTemplate(dbType, fields, dialects, changedField);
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

    // 1a. Easy Connect: jdbc:oracle:thin:@//host[:port][/service][?params]
    const easyRe =
      /^jdbc:oracle:[^:@\s]+:(?:[^/@\s]+(?:\/[^@\s]*)?)?@\/\/([^/:?\s]+)(?::(\d+))?(?:\/([^?;#\s]*))?(?:[?#].*)?$/i;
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
      /^jdbc:oracle:[^:@\s]+:(?:[^/@\s]+(?:\/[^@\s]*)?)?@(?!\/\/)(?!\()([^/:?\s]+):(\d+):([^?;#\s]+)(?:[?#].*)?$/i;
    const sidMatch = url.match(sidRe);
    if (sidMatch) {
      const [, host, portStr, sid] = sidMatch;
      if (host && host !== '{host}') out.host = host.trim();
      const port = parseValidPort(portStr);
      if (port !== undefined) out.port = port;
      if (sid && sid !== '{database}') out.databaseName = sid.trim();
      return out;
    }

    // 1c. TNS Descriptor: (HOST=...)(PORT=...)(SERVICE_NAME=... | SID=...)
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
      /^jdbc:(?:opengauss|postgresql|gaussdb):\/\/(?:[^/?#@\s]+@)?([^/:?\s,]+)(?::(\d+))?(?:,[^/?\s]+)?(?:\/([^?;#\s]*))?(?:\?([^#]*))?/i;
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
      /^jdbc:dm:\/\/(?:[^/?#@\s]+@)?([^/:?\s,]+)(?::(\d+))?(?:,[^/?\s]+)?(?:\/([^?;#\s]*))?(?:\?([^#]*))?/i;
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
      /^jdbc:(?:mysql|mariadb):\/\/(?:[^/?#@\s]+@)?([^/:?\s,]+)(?::(\d+))?(?:,[^/?\s]+)?(?:\/([^?;#\s]*))?(?:\?([^#]*))?/i;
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
    const tcpMatch = url.match(/^jdbc:h2:tcp:\/\/([^/:;?\s]+)(?::(\d+))?\/([^;?\s]+)/i);
    if (tcpMatch) {
      const [, host, portStr, db] = tcpMatch;
      if (host) out.host = host.trim();
      const port = parseValidPort(portStr);
      if (port !== undefined) out.port = port;
      if (db) out.databaseName = db.trim();
      return out;
    }
    const embMatch = url.match(/^jdbc:h2:(?:file:(?:\.\/data\/)?|mem:)([^;?\s]+)/i);
    if (embMatch?.[1] && embMatch[1] !== '{database}') {
      out.databaseName = embMatch[1].trim();
    }
    return out;
  }

  // 6. GENERIC: jdbc:<vendor>://host[:port][/db][?params]
  const genericMatch = url.match(
    /^jdbc:([a-z0-9_+-]+):\/\/(?:[^/?#@\s]+@)?([^/:?\s,]+)(?::(\d+))?(?:\/([^?;#\s]*))?(?:\?([^#]*))?/i
  );
  if (genericMatch) {
    const [, vendor, host, portStr, db, query] = genericMatch;
    if (vendor === '<vendor>') return null;
    const out: ParsedJdbcUrl = {};
    if (host && host !== '<host>' && host !== '{host}') out.host = host.trim();
    const port = parseValidPort(portStr);
    if (port !== undefined) out.port = port;
    if (db && db !== '<db>' && db !== '{database}') out.databaseName = db.trim();
    const schema =
      getQueryParamIgnoreCase(query, 'currentSchema') || getQueryParamIgnoreCase(query, 'schema');
    if (schema && schema !== '{schema}') out.defaultSchema = schema;
    return Object.keys(out).length > 0 ? out : null;
  }

  return null;
}
