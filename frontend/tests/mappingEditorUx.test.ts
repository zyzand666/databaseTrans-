import assert from 'node:assert/strict';
import { existsSync, readFileSync } from 'node:fs';
import { registerHooks } from 'node:module';
import path from 'node:path';
import test from 'node:test';
import { fileURLToPath, pathToFileURL } from 'node:url';
import esbuild from '../node_modules/esbuild/lib/main.js';
import React from '../node_modules/react/index.js';
import { renderToStaticMarkup } from '../node_modules/react-dom/server.node.js';

import {
  applyFieldIntent,
  buildDslCtxIndex,
  classifyContextVars,
  cleanupManagedContextVarsAfterTargetRemoval,
  decodeFieldIntent,
  detachFieldFromRichIntent,
  discoverReusableLookups,
  discoverShareableSplitFields,
  isRichSourceIntent,
  lookupSignature,
  summarizeGenExpr,
  syncRouteGuardForTarget,
  type SourceIntent,
} from '../src/components/editor/sourceIntentCodec.ts';
import type {
  ColumnMeta,
  DryRunResult,
  FieldMappingSpec,
  IdMapProviderVo,
  LookupDiagnosticsItem,
  MappingJobDsl,
  TargetTableSpec,
} from '../src/types/migrator.ts';

// ---------------------------------------------------------------------------
// Module Loader Hook for Extensionless TS + TSX Production Modules
// ---------------------------------------------------------------------------
// Node 25 strips TS natively for direct .ts files, while Vite frontend modules
// use extensionless relative imports and .tsx JSX files. Register a lightweight
// in-process hook backed by Vite's installed esbuild so we test the REAL,
// unmodified mappingValidator.ts, SourceIntentPill.tsx, and DryRunDrawer.tsx.

const testDir = path.dirname(fileURLToPath(import.meta.url));
const frontendRoot = path.resolve(testDir, '..');
const antdLibUrl = pathToFileURL(path.resolve(frontendRoot, 'node_modules/antd/lib/index.js')).href;
const reactLibUrl = pathToFileURL(path.resolve(frontendRoot, 'node_modules/react/index.js')).href;

registerHooks({
  resolve(specifier, context, nextResolve) {
    // Ant Design Drawer uses createPortal (renders empty in SSR). Intercept only
    // DryRunDrawer's antd import so its real diagnostics JSX renders inline via SSR,
    // and Tooltip exposes its title text via data-tooltip for exact assertions.
    if (specifier === 'antd' && context.parentURL?.endsWith('DryRunDrawer.tsx')) {
      return { url: 'virtual:antd-ssr-dryrun-drawer', shortCircuit: true };
    }
    if ((specifier.startsWith('./') || specifier.startsWith('../')) && context.parentURL) {
      const parentPath = fileURLToPath(context.parentURL);
      const candidate = path.resolve(path.dirname(parentPath), specifier);
      if (!existsSync(candidate)) {
        for (const ext of ['.ts', '.tsx']) {
          if (existsSync(candidate + ext)) {
            return { url: pathToFileURL(candidate + ext).href, shortCircuit: true };
          }
        }
      }
    }
    return nextResolve(specifier, context);
  },
  load(url, context, nextLoad) {
    if (url === 'virtual:antd-ssr-dryrun-drawer') {
      return {
        format: 'module',
        shortCircuit: true,
        source: [
          `import React from ${JSON.stringify(reactLibUrl)};`,
          `import antd from ${JSON.stringify(antdLibUrl)};`,
          'export const { Alert, Button, Card, Input, Segmented, Select, Space, Spin, Switch, Tabs, message } = antd;',
          'export function Drawer({ open, title, extra, children }) {',
          '  if (!open) return null;',
          '  return React.createElement("div", { "data-testid": "dryrun-drawer" }, title, extra, children);',
          '}',
          'export function Tooltip({ title, children }) {',
          '  const text = typeof title === "string" ? title : "";',
          '  return React.createElement("span", { "data-tooltip": text }, children);',
          '}',
          'export function Table() {',
          '  return React.createElement("div", { "data-testid": "mock-table" });',
          '}',
        ].join('\n'),
      };
    }
    if (url.endsWith('.tsx')) {
      const code = readFileSync(fileURLToPath(url), 'utf8');
      const out = esbuild.transformSync(code, {
        loader: 'tsx',
        format: 'esm',
        jsx: 'automatic',
      });
      return { format: 'module', source: out.code, shortCircuit: true };
    }
    return nextLoad(url, context);
  },
});

// Dynamically import extensionless-TS / TSX production modules after hook registration
const { validateMappingDsl } = (await import(
  '../src/components/editor/mappingValidator.ts'
)) as typeof import('../src/components/editor/mappingValidator.ts');

const {
  default: SourceIntentPill,
  getSemanticBridgeDisplay,
  isRichVisualIntent,
} = (await import(
  '../src/components/editor/SourceIntentPill.tsx'
)) as typeof import('../src/components/editor/SourceIntentPill.tsx');

const { default: DryRunDrawer } = (await import(
  '../src/components/editor/DryRunDrawer.tsx'
)) as typeof import('../src/components/editor/DryRunDrawer.tsx');

// ---------------------------------------------------------------------------
// Test DSL & Fixture Factories
// ---------------------------------------------------------------------------

function makeTarget(
  table: string,
  fieldMappings: FieldMappingSpec[],
  overrides: Partial<TargetTableSpec> = {}
): TargetTableSpec {
  return {
    targetId: overrides.targetId || `t_${table.toLowerCase()}`,
    schema: overrides.schema,
    table,
    pkStrategy: overrides.pkStrategy || {
      mode: 'KEEP_SOURCE',
      autoSyncSeq: false,
    },
    writeStrategy: overrides.writeStrategy || {
      writeMode: 'AUTO',
      preCleanMode: 'NONE',
      batchSize: 1000,
    },
    routeCondition: overrides.routeCondition,
    rowExplode: overrides.rowExplode,
    fieldMappings,
    postSqls: overrides.postSqls,
  };
}

function makeDsl(
  targets: TargetTableSpec[],
  overrides: Partial<MappingJobDsl> = {}
): MappingJobDsl {
  return {
    jobCode: overrides.jobCode ?? 'JOB_TEST',
    jobName: overrides.jobName ?? '测试迁移任务',
    dependsOn: overrides.dependsOn ? [...overrides.dependsOn] : [],
    source: overrides.source || {
      mode: 'SINGLE',
      baseTable: { alias: 't0', table: 'OLD_ORDER', pkColumns: ['ID'] },
      splitConfig: { strategy: 'AUTO', shardCount: 4 },
    },
    contextVars: overrides.contextVars ? overrides.contextVars.map((c) => ({ ...c })) : [],
    idMappingOutput: overrides.idMappingOutput ? { ...overrides.idMappingOutput } : undefined,
    targets,
    runtimePolicy: overrides.runtimePolicy || {
      maxDirtyRows: 1000,
      maxDirtyRatio: 0.05,
      stripNul: true,
      parallelShards: 4,
      fetchSize: 1000,
    },
  };
}

function makeColMeta(name: string, overrides: Partial<ColumnMeta> = {}): ColumnMeta {
  return {
    name,
    nativeType: overrides.nativeType ?? 'VARCHAR2',
    canonicalType: overrides.canonicalType ?? 'STRING',
    length: overrides.length ?? 64,
    precision: overrides.precision ?? 0,
    scale: overrides.scale ?? 0,
    nullable: overrides.nullable ?? true,
    primaryKey: overrides.primaryKey ?? false,
    autoIncrement: overrides.autoIncrement ?? false,
    defaultValue: overrides.defaultValue,
    comment: overrides.comment,
    charUsed: overrides.charUsed,
  };
}

function renderDryRunDiagnosticsHtml(
  lookupDiagnostics: LookupDiagnosticsItem[]
): string {
  const result: DryRunResult = {
    sampleSql: 'SELECT ID, DEPT_ID FROM OLD_ORDER',
    sourceColumns: ['ID', 'DEPT_ID'],
    sourceRows: [{ ID: 1, DEPT_ID: 10 }],
    targets: {},
    errors: [],
    lookupDiagnostics,
  };
  return renderToStaticMarkup(
    React.createElement(DryRunDrawer, {
      open: true,
      loading: false,
      result,
      sampleSize: 20,
      sandboxWrite: false,
      onToggleSandboxWrite: () => {},
      onClose: () => {},
    })
  );
}

const ALL_DETACH_MODES: Array<FieldMappingSpec['mode']> = ['EXPR', 'DIRECT', 'DICT', 'CONST'];

// ===========================================================================
// 1. ISSUE 1 — Rich Intent Detach & Orphan $ctx GC Matrix
//    (ALL 8 Rich Intents x ALL 4 Target Modes)
// ===========================================================================

interface RichDetachScenario {
  label: string;
  expectedKind: SourceIntent['kind'];
  build: () => {
    dsl: MappingJobDsl;
    tIdx: number;
    fIdx: number;
    expectedGcVar?: string;
    expectedPreservedVars?: string[];
    expectedDisableIdMap?: boolean;
    expectedSurvivingCtxGuard?: { varName: string; expectedExpr: string };
  };
}

const RICH_DETACH_SCENARIOS: RichDetachScenario[] = [
  // 1a. TARGET_LOOKUP (dbLookup standalone)
  {
    label: '1a. TARGET_LOOKUP (dbLookup standalone)',
    expectedKind: 'TARGET_LOOKUP',
    build: () => ({
      dsl: makeDsl([
        makeTarget('T_ORDER', [
          {
            targetCol: 'DEPT_NAME',
            mode: 'EXPR',
            expr: "dbLookup('T_DEPT', 'ID', DEPT_ID, 'DEPT_NAME', '未知')",
            transforms: ['TRIM'],
          },
        ]),
      ]),
      tIdx: 0,
      fIdx: 0,
    }),
  },
  // 1b. TARGET_LOOKUP ($ctx._lkp_* sole owner -> GCs _lkp_*)
  {
    label: '1b. TARGET_LOOKUP ($ctx._lkp_* sole owner)',
    expectedKind: 'TARGET_LOOKUP',
    build: () => ({
      dsl: makeDsl(
        [
          makeTarget('T_ORDER', [
            {
              targetCol: 'DEPT_NAME',
              mode: 'EXPR',
              expr: '$ctx._lkp_t_dept != nil ? $ctx._lkp_t_dept.DEPT_NAME : nil',
              transforms: ['TRIM'],
            },
          ]),
        ],
        {
          contextVars: [
            {
              name: '_lkp_t_dept',
              expr: 'DEPT_ID != nil ? targetRow("SELECT DEPT_NAME FROM T_DEPT WHERE ID = ?", DEPT_ID) : nil',
            },
            { name: 'myCustomVar', expr: "concat(A, '-', B)" },
          ],
        }
      ),
      tIdx: 0,
      fIdx: 0,
      expectedGcVar: '_lkp_t_dept',
      expectedPreservedVars: ['myCustomVar'],
    }),
  },
  // 1c. TARGET_LOOKUP ($ctx._lkp_* shared with sibling -> preserves _lkp_*)
  {
    label: '1c. TARGET_LOOKUP ($ctx._lkp_* shared with sibling)',
    expectedKind: 'TARGET_LOOKUP',
    build: () => ({
      dsl: makeDsl(
        [
          makeTarget('T_ORDER', [
            {
              targetCol: 'DEPT_NAME',
              mode: 'EXPR',
              expr: '$ctx._lkp_t_dept != nil ? $ctx._lkp_t_dept.DEPT_NAME : nil',
            },
            {
              targetCol: 'DEPT_CODE',
              mode: 'EXPR',
              expr: '$ctx._lkp_t_dept != nil ? $ctx._lkp_t_dept.DEPT_CODE : nil',
            },
          ]),
        ],
        {
          contextVars: [
            {
              name: '_lkp_t_dept',
              expr: 'DEPT_ID != nil ? targetRow("SELECT DEPT_NAME, DEPT_CODE FROM T_DEPT WHERE ID = ?", DEPT_ID) : nil',
            },
          ],
        }
      ),
      tIdx: 0,
      fIdx: 0,
      expectedPreservedVars: ['_lkp_t_dept'],
    }),
  },
  // 2a. TARGET_LOOKUP_SQL (targetRow via $ctx._lkp_* sole owner)
  {
    label: '2a. TARGET_LOOKUP_SQL (targetRow via $ctx._lkp_*)',
    expectedKind: 'TARGET_LOOKUP_SQL',
    build: () => ({
      dsl: makeDsl(
        [
          makeTarget('T_ORDER', [
            {
              targetCol: 'ORG_PATH',
              mode: 'EXPR',
              expr: "$ctx._lkp_org_sql != nil ? $ctx._lkp_org_sql.ORG_PATH : 'ROOT'",
            },
          ]),
        ],
        {
          contextVars: [
            {
              name: '_lkp_org_sql',
              expr: 'targetRow("SELECT a.ORG_PATH FROM T_ORG a JOIN T_TREE b ON a.ID = b.ORG_ID WHERE b.CODE = ?", ORG_CODE)',
            },
          ],
        }
      ),
      tIdx: 0,
      fIdx: 0,
      expectedGcVar: '_lkp_org_sql',
    }),
  },
  // 2b. TARGET_LOOKUP_SQL (targetSql direct standalone)
  {
    label: '2b. TARGET_LOOKUP_SQL (targetSql standalone)',
    expectedKind: 'TARGET_LOOKUP_SQL',
    build: () => ({
      dsl: makeDsl([
        makeTarget('T_ORDER', [
          {
            targetCol: 'ORG_CNT',
            mode: 'EXPR',
            expr: 'coalesce(targetSql("SELECT COUNT(1) FROM T_ORG WHERE CODE LIKE ?", ORG_CODE), 0)',
          },
        ]),
      ]),
      tIdx: 0,
      fIdx: 0,
    }),
  },
  // 3a. SOURCE_LOOKUP (sourceSql standalone)
  {
    label: '3a. SOURCE_LOOKUP (sourceSql standalone)',
    expectedKind: 'SOURCE_LOOKUP',
    build: () => ({
      dsl: makeDsl([
        makeTarget('T_ORDER', [
          {
            targetCol: 'OLD_CUST_NAME',
            mode: 'EXPR',
            expr: 'CUST_ID != nil ? sourceSql("SELECT CUST_NAME FROM OLD_CUST WHERE ID = ?", CUST_ID) : nil',
          },
        ]),
      ]),
      tIdx: 0,
      fIdx: 0,
    }),
  },
  // 3b. SOURCE_LOOKUP ($ctx._src_* sole owner -> GCs _src_*)
  {
    label: '3b. SOURCE_LOOKUP ($ctx._src_* sole owner)',
    expectedKind: 'SOURCE_LOOKUP',
    build: () => ({
      dsl: makeDsl(
        [
          makeTarget('T_ORDER', [
            {
              targetCol: 'OLD_CUST_NAME',
              mode: 'EXPR',
              expr: '$ctx._src_old_cust != nil ? $ctx._src_old_cust.CUST_NAME : nil',
            },
          ]),
        ],
        {
          contextVars: [
            {
              name: '_src_old_cust',
              expr: 'CUST_ID != nil ? sourceRow("SELECT CUST_NAME FROM OLD_CUST WHERE ID = ?", CUST_ID) : nil',
            },
          ],
        }
      ),
      tIdx: 0,
      fIdx: 0,
      expectedGcVar: '_src_old_cust',
    }),
  },
  // 3c. SOURCE_LOOKUP ($ctx._src_* shared with sibling -> preserves _src_*)
  {
    label: '3c. SOURCE_LOOKUP ($ctx._src_* shared with sibling)',
    expectedKind: 'SOURCE_LOOKUP',
    build: () => ({
      dsl: makeDsl(
        [
          makeTarget('T_ORDER', [
            {
              targetCol: 'OLD_CUST_NAME',
              mode: 'EXPR',
              expr: '$ctx._src_old_cust != nil ? $ctx._src_old_cust.CUST_NAME : nil',
            },
            {
              targetCol: 'OLD_CUST_TEL',
              mode: 'EXPR',
              expr: '$ctx._src_old_cust != nil ? $ctx._src_old_cust.CUST_TEL : nil',
            },
          ]),
        ],
        {
          contextVars: [
            {
              name: '_src_old_cust',
              expr: 'CUST_ID != nil ? sourceRow("SELECT CUST_NAME, CUST_TEL FROM OLD_CUST WHERE ID = ?", CUST_ID) : nil',
            },
          ],
        }
      ),
      tIdx: 0,
      fIdx: 0,
      expectedPreservedVars: ['_src_old_cust'],
    }),
  },
  // 4a. SOURCE_LOOKUP_SQL (sourceRow via $ctx._src_* sole owner)
  {
    label: '4a. SOURCE_LOOKUP_SQL (sourceRow via $ctx._src_*)',
    expectedKind: 'SOURCE_LOOKUP_SQL',
    build: () => ({
      dsl: makeDsl(
        [
          makeTarget('T_ORDER', [
            {
              targetCol: 'SUM_AMT',
              mode: 'EXPR',
              expr: '$ctx._src_old_sum != nil ? $ctx._src_old_sum.SUM_AMT : 0',
            },
          ]),
        ],
        {
          contextVars: [
            {
              name: '_src_old_sum',
              expr: 'sourceRow("SELECT SUM(AMT) AS SUM_AMT FROM OLD_ITEM WHERE ORD_ID = ? GROUP BY ORD_ID", ID)',
            },
          ],
        }
      ),
      tIdx: 0,
      fIdx: 0,
      expectedGcVar: '_src_old_sum',
    }),
  },
  // 4b. SOURCE_LOOKUP_SQL (sourceSql complex standalone)
  {
    label: '4b. SOURCE_LOOKUP_SQL (sourceSql standalone)',
    expectedKind: 'SOURCE_LOOKUP_SQL',
    build: () => ({
      dsl: makeDsl([
        makeTarget('T_ORDER', [
          {
            targetCol: 'MAX_VER',
            mode: 'EXPR',
            expr: 'coalesce(sourceSql("SELECT MAX(VER) FROM OLD_LOG WHERE ORD_ID = ? OR REF_ID = ?", ID, ID), 1)',
          },
        ]),
      ]),
      tIdx: 0,
      fIdx: 0,
    }),
  },
  // 5a. PARENT_PK (idLookup bare)
  {
    label: '5a. PARENT_PK (idLookup without trim/coalesce)',
    expectedKind: 'PARENT_PK',
    build: () => ({
      dsl: makeDsl([
        makeTarget('T_ORDER_ITEM', [
          {
            targetCol: 'ORDER_ID',
            mode: 'EXPR',
            expr: "idLookup('MAP_ORDER', OLD_ORD_ID)",
          },
        ]),
      ]),
      tIdx: 0,
      fIdx: 0,
    }),
  },
  // 5b. PARENT_PK (idLookup with trim & coalesce)
  {
    label: '5b. PARENT_PK (idLookup with trim & coalesce)',
    expectedKind: 'PARENT_PK',
    build: () => ({
      dsl: makeDsl([
        makeTarget('T_ORDER_ITEM', [
          {
            targetCol: 'ORDER_ID',
            mode: 'EXPR',
            expr: "coalesce(idLookup('MAP_ORDER', trim(OLD_ORD_ID)), '0')",
          },
        ]),
      ]),
      tIdx: 0,
      fIdx: 0,
    }),
  },
  // 6a. SHARED_SPLIT_PK (split consumer referencing $ctx._pk_* + route guard restoration)
  {
    label: '6a. SHARED_SPLIT_PK (consumer of $ctx._pk_* restores owner route guard)',
    expectedKind: 'SHARED_SPLIT_PK',
    build: () => ({
      dsl: makeDsl(
        [
          makeTarget(
            'T_ORDER_MAIN',
            [{ targetCol: 'ID', mode: 'EXPR', expr: '$ctx._pk_t_order_main' }],
            { routeCondition: "TYPE == 'A'", pkStrategy: { mode: 'EXPR', autoSyncSeq: false } }
          ),
          makeTarget(
            'T_ORDER_EXT',
            [{ targetCol: 'MAIN_ID', mode: 'EXPR', expr: '$ctx._pk_t_order_main' }],
            // Unconditional consumer kept _pk_t_order_main unguarded; detaching it restores guard!
            { routeCondition: '' }
          ),
        ],
        {
          contextVars: [{ name: '_pk_t_order_main', expr: "tableSeq('ORD')" }],
        }
      ),
      tIdx: 1,
      fIdx: 0,
      expectedPreservedVars: ['_pk_t_order_main'],
      expectedSurvivingCtxGuard: {
        varName: '_pk_t_order_main',
        expectedExpr: "isTruthy(TYPE == 'A') ? (tableSeq('ORD')) : nil",
      },
    }),
  },
  // 6b. SHARED_SPLIT_PK (split consumer referencing $ctx._share_* + union guard shrinks)
  {
    label: '6b. SHARED_SPLIT_PK (consumer of $ctx._share_* shrinks union route guard)',
    expectedKind: 'SHARED_SPLIT_PK',
    build: () => ({
      dsl: makeDsl(
        [
          makeTarget(
            'T_ORDER_MAIN',
            [{ targetCol: 'BIZ_NO', mode: 'EXPR', expr: '$ctx._share_t_order_main_biz_no' }],
            { routeCondition: "BIZ == '1'" }
          ),
          makeTarget(
            'T_ORDER_EXT',
            [{ targetCol: 'BIZ_NO', mode: 'EXPR', expr: '$ctx._share_t_order_main_biz_no' }],
            { routeCondition: "BIZ == '2'" }
          ),
        ],
        {
          contextVars: [
            {
              name: '_share_t_order_main_biz_no',
              expr: "isTruthy((BIZ == '1') || (BIZ == '2')) ? (concat('NO-', tableSeq('BIZ', 6))) : nil",
            },
          ],
        }
      ),
      tIdx: 1,
      fIdx: 0,
      expectedPreservedVars: ['_share_t_order_main_biz_no'],
      expectedSurvivingCtxGuard: {
        varName: '_share_t_order_main_biz_no',
        expectedExpr: "isTruthy(BIZ == '1') ? (concat('NO-', tableSeq('BIZ', 6))) : nil",
      },
    }),
  },
  // 7a. ID_GEN direct (tableSeq)
  {
    label: '7a. ID_GEN direct (tableSeq)',
    expectedKind: 'ID_GEN',
    build: () => ({
      dsl: makeDsl([
        makeTarget('T_ORDER', [
          { targetCol: 'ID', mode: 'EXPR', expr: "tableSeq('ORD', 8)" },
        ]),
      ]),
      tIdx: 0,
      fIdx: 0,
    }),
  },
  // 7b. ID_GEN direct (uuid7_32)
  {
    label: '7b. ID_GEN direct (uuid7_32)',
    expectedKind: 'ID_GEN',
    build: () => ({
      dsl: makeDsl([
        makeTarget('T_ORDER', [
          { targetCol: 'ID', mode: 'EXPR', expr: 'uuid7_32()' },
        ]),
      ]),
      tIdx: 0,
      fIdx: 0,
    }),
  },
  // 7c. ID_GEN hoisted $ctx._pk_* with sole-owner idMappingOutput
  {
    label: '7c. ID_GEN hoisted $ctx._pk_* with sole-owner idMappingOutput',
    expectedKind: 'ID_GEN',
    build: () => ({
      dsl: makeDsl(
        [
          makeTarget(
            'T_ORDER',
            [{ targetCol: 'ID', mode: 'EXPR', expr: '$ctx._pk_t_order' }],
            { pkStrategy: { mode: 'EXPR', autoSyncSeq: false } }
          ),
        ],
        {
          contextVars: [
            { name: '_pk_t_order', expr: 'uuid7_32()' },
            { name: 'myCustomVar', expr: 'upper(CODE)' },
          ],
          idMappingOutput: {
            enabled: true,
            domain: 'MAP_T_ORDER',
            oldKeyExpr: 'ID',
            newKeyExpr: '$ctx._pk_t_order',
          },
        }
      ),
      tIdx: 0,
      fIdx: 0,
      expectedGcVar: '_pk_t_order',
      expectedPreservedVars: ['myCustomVar'],
      expectedDisableIdMap: true,
    }),
  },
  // 7d. ID_GEN hoisted with route guard & idMappingOutput
  {
    label: '7d. ID_GEN hoisted with route guard & idMappingOutput',
    expectedKind: 'ID_GEN',
    build: () => ({
      dsl: makeDsl(
        [
          makeTarget(
            'T_ORDER',
            [{ targetCol: 'ID', mode: 'EXPR', expr: '$ctx._pk_t_order' }],
            {
              routeCondition: "ACTIVE == '1'",
              pkStrategy: { mode: 'EXPR', autoSyncSeq: false },
            }
          ),
        ],
        {
          contextVars: [
            {
              name: '_pk_t_order',
              expr: "isTruthy(ACTIVE == '1') ? (tableSeq('ORD')) : nil",
            },
          ],
          idMappingOutput: {
            enabled: true,
            domain: 'MAP_T_ORDER',
            oldKeyExpr: 'ID',
            newKeyExpr: '$ctx._pk_t_order',
          },
        }
      ),
      tIdx: 0,
      fIdx: 0,
      expectedGcVar: '_pk_t_order',
      expectedDisableIdMap: true,
    }),
  },
  // 8a. Shared RAW_EXPR ($ctx._share_* sole owner -> GCs _share_*)
  {
    label: '8a. Shared RAW_EXPR ($ctx._share_* sole owner)',
    expectedKind: 'RAW_EXPR',
    build: () => ({
      dsl: makeDsl(
        [
          makeTarget('T_ORDER', [
            {
              targetCol: 'FULL_CODE',
              mode: 'EXPR',
              expr: '$ctx._share_t_order_full_code',
            },
          ]),
        ],
        {
          contextVars: [
            { name: '_share_t_order_full_code', expr: "concat(ORG_CODE, '-', ORD_NO)" },
          ],
        }
      ),
      tIdx: 0,
      fIdx: 0,
      expectedGcVar: '_share_t_order_full_code',
    }),
  },
  // 8b. Shared RAW_EXPR ($ctx._share_* with sibling -> preserves _share_*)
  {
    label: '8b. Shared RAW_EXPR ($ctx._share_* with sibling)',
    expectedKind: 'RAW_EXPR',
    build: () => ({
      dsl: makeDsl(
        [
          makeTarget('T_ORDER_MAIN', [
            {
              targetCol: 'FULL_CODE',
              mode: 'EXPR',
              expr: '$ctx._share_t_order_main_full_code',
            },
          ]),
          makeTarget('T_ORDER_EXT', [
            {
              targetCol: 'REF_CODE',
              mode: 'EXPR',
              expr: '$ctx._share_t_order_main_full_code',
            },
          ]),
        ],
        {
          contextVars: [
            { name: '_share_t_order_main_full_code', expr: "concat(ORG_CODE, '-', ORD_NO)" },
          ],
        }
      ),
      tIdx: 0,
      fIdx: 0,
      expectedPreservedVars: ['_share_t_order_main_full_code'],
    }),
  },
];

test('Issue 1 Matrix: ALL 8 Rich Intents x ALL 4 Target Modes detach cleanly, GC orphans, sync guards & never snap back', () => {
  for (const scenario of RICH_DETACH_SCENARIOS) {
    for (const nextMode of ALL_DETACH_MODES) {
      const ctxTag = `[${scenario.label} -> ${nextMode}]`;
      const {
        dsl,
        tIdx,
        fIdx,
        expectedGcVar,
        expectedPreservedVars,
        expectedDisableIdMap,
        expectedSurvivingCtxGuard,
      } = scenario.build();

      const fm = dsl.targets[tIdx].fieldMappings[fIdx];
      const beforeIntent = decodeFieldIntent(dsl, tIdx, fIdx, fm);
      assert.equal(beforeIntent.kind, scenario.expectedKind, `${ctxTag} pre-condition kind`);
      assert.equal(isRichSourceIntent(beforeIntent), true, `${ctxTag} isRichSourceIntent`);
      assert.equal(isRichVisualIntent(beforeIntent), true, `${ctxTag} isRichVisualIntent`);

      const outcome = detachFieldFromRichIntent(dsl, tIdx, fIdx, nextMode);
      assert.equal(outcome.detachedFromRichIntent, true, `${ctxTag} detachedFromRichIntent`);
      assert.equal(fm.mode, nextMode, `${ctxTag} fm.mode`);

      if (nextMode === 'EXPR') {
        assert.equal(fm.expr, '', `${ctxTag} expr cleared to empty string`);
        assert.equal(fm.sourceCol, undefined, `${ctxTag} sourceCol cleared`);
        assert.equal(fm.constVal, undefined, `${ctxTag} constVal cleared`);
        const afterIntent = decodeFieldIntent(dsl, tIdx, fIdx, fm);
        assert.equal(afterIntent.kind, 'UNMAPPED', `${ctxTag} decoded as clean empty UNMAPPED`);
        assert.equal(isRichSourceIntent(afterIntent), false, `${ctxTag} no longer rich`);
        assert.deepEqual(getSemanticBridgeDisplay(afterIntent, 'EXPR'), {
          label: '公式',
          tone: 'violet',
        });
      } else {
        assert.equal(fm.expr, undefined, `${ctxTag} stale expr cleared to undefined`);
        if (nextMode === 'CONST') {
          assert.deepEqual(fm.transforms, [], `${ctxTag} CONST clears transforms`);
        }

        // Critical snap-back check: DIRECT/DICT/CONST -> EXPR must NOT snap back to old rich intent!
        const followUp = detachFieldFromRichIntent(dsl, tIdx, fIdx, 'EXPR');
        assert.equal(followUp.detachedFromRichIntent, false, `${ctxTag} follow-up EXPR not rich`);
        assert.equal(fm.mode, 'EXPR', `${ctxTag} follow-up mode is EXPR`);
        assert.ok(!fm.expr, `${ctxTag} follow-up expr remains empty/undefined`);
        const afterFollowUp = decodeFieldIntent(dsl, tIdx, fIdx, fm);
        assert.equal(afterFollowUp.kind, 'UNMAPPED', `${ctxTag} follow-up never snaps back`);
        assert.equal(isRichSourceIntent(afterFollowUp), false, `${ctxTag} follow-up isRich=false`);
      }

      if (expectedGcVar) {
        assert.equal(outcome.gcClearedCtxVar, expectedGcVar, `${ctxTag} expected GC var`);
        assert.equal(
          dsl.contextVars.some((c) => c.name.toLowerCase() === expectedGcVar.toLowerCase()),
          false,
          `${ctxTag} GC'd var removed from contextVars`
        );
      } else {
        assert.equal(outcome.gcClearedCtxVar, undefined, `${ctxTag} should not GC any var`);
      }

      for (const kept of expectedPreservedVars || []) {
        assert.equal(
          dsl.contextVars.some((c) => c.name.toLowerCase() === kept.toLowerCase()),
          true,
          `${ctxTag} preserved var ${kept}`
        );
      }

      if (expectedDisableIdMap) {
        assert.equal(outcome.disabledIdMappingOutput, true, `${ctxTag} disabled sole-owner idMap`);
        assert.equal(dsl.idMappingOutput?.enabled, false, `${ctxTag} idMappingOutput.enabled=false`);
      }

      if (expectedSurvivingCtxGuard) {
        const surviving = dsl.contextVars.find(
          (c) => c.name.toLowerCase() === expectedSurvivingCtxGuard.varName.toLowerCase()
        );
        assert.ok(surviving, `${ctxTag} surviving ctx var exists`);
        assert.equal(
          surviving.expr,
          expectedSurvivingCtxGuard.expectedExpr,
          `${ctxTag} surviving ctx route guard re-synced`
        );
      }
    }
  }
});

test('Issue 1: Route-guarded hoisted $ctx._pk_* is GCed across detach, applyFieldIntent & target removal', () => {
  // 1. applyFieldIntent switching route-guarded tableSeq ID_GEN -> DIRECT must GC _pk_* (no sequence leak!)
  const dslApply = makeDsl(
    [
      makeTarget(
        'T_ORDER',
        [{ targetCol: 'ID', mode: 'EXPR', expr: '$ctx._pk_t_order' }],
        { routeCondition: "ACTIVE == '1'", pkStrategy: { mode: 'EXPR', autoSyncSeq: false } }
      ),
    ],
    {
      contextVars: [
        { name: '_pk_t_order', expr: "isTruthy(ACTIVE == '1') ? (tableSeq('ORD')) : nil" },
      ],
      idMappingOutput: {
        enabled: true,
        domain: 'MAP_T_ORDER',
        oldKeyExpr: 'ID',
        newKeyExpr: '$ctx._pk_t_order',
      },
    }
  );
  applyFieldIntent(dslApply, 0, 0, { kind: 'DIRECT', sourceCol: 'OLD_ID' });
  assert.equal(dslApply.idMappingOutput?.enabled, false);
  assert.deepEqual(dslApply.contextVars, [], 'applyFieldIntent must GC orphaned route-guarded _pk_*');

  // 2. cleanupManagedContextVarsAfterTargetRemoval must GC orphaned route-guarded _pk_* (UUID7_32)
  const dslRemove = makeDsl(
    [
      makeTarget(
        'T_ORDER',
        [{ targetCol: 'ID', mode: 'EXPR', expr: '$ctx._pk_t_order' }],
        { routeCondition: "ACTIVE == '1'", pkStrategy: { mode: 'EXPR', autoSyncSeq: false } }
      ),
    ],
    {
      contextVars: [
        { name: '_pk_t_order', expr: "isTruthy(ACTIVE == '1') ? (uuid7_32()) : nil" },
      ],
      idMappingOutput: {
        enabled: true,
        domain: 'MAP_T_ORDER',
        oldKeyExpr: 'ID',
        newKeyExpr: '$ctx._pk_t_order',
      },
    }
  );
  dslRemove.targets.splice(0, 1);
  cleanupManagedContextVarsAfterTargetRemoval(dslRemove);
  assert.equal(dslRemove.idMappingOutput?.enabled, false);
  assert.deepEqual(
    dslRemove.contextVars,
    [],
    'cleanupManagedContextVarsAfterTargetRemoval must GC orphaned route-guarded _pk_*'
  );
});

test('Issue 1: Detaching ID_GEN owner when split consumer remains preserves $ctx and idMappingOutput', () => {
  const dsl = makeDsl(
    [
      makeTarget(
        'T_MAIN',
        [{ targetCol: 'ID', mode: 'EXPR', expr: '$ctx._pk_t_main' }],
        { routeCondition: "FLAG == '1'", pkStrategy: { mode: 'EXPR', autoSyncSeq: false } }
      ),
      makeTarget(
        'T_CHILD',
        [{ targetCol: 'MAIN_ID', mode: 'EXPR', expr: '$ctx._pk_t_main' }],
        { routeCondition: "FLAG == '2'" }
      ),
    ],
    {
      contextVars: [
        {
          name: '_pk_t_main',
          expr: "isTruthy((FLAG == '1') || (FLAG == '2')) ? (tableSeq('MAIN')) : nil",
        },
      ],
      idMappingOutput: {
        enabled: true,
        domain: 'MAP_T_MAIN',
        oldKeyExpr: 'OLD_ID',
        newKeyExpr: '$ctx._pk_t_main',
      },
    }
  );

  const outcome = detachFieldFromRichIntent(dsl, 0, 0, 'DIRECT');
  assert.equal(outcome.detachedFromRichIntent, true);
  assert.equal(outcome.gcClearedCtxVar, undefined);
  assert.equal(outcome.disabledIdMappingOutput, false);
  assert.equal(dsl.idMappingOutput?.enabled, true);
  assert.equal(dsl.contextVars.length, 1);
  // Surviving consumer (T_CHILD) route guard shrinks from union to FLAG == '2'
  assert.equal(dsl.contextVars[0].expr, "isTruthy(FLAG == '2') ? (tableSeq('MAIN')) : nil");
});

test('Issue 1: Legacy dormant rich expr on DIRECT row switched to EXPR strips expr, GCs $ctx & disables dormant idMap', () => {
  // Case A: dormant dbLookup on DIRECT row
  const dslA = makeDsl([
    makeTarget('T_ORDER', [
      {
        targetCol: 'DEPT_NAME',
        mode: 'DIRECT',
        sourceCol: 'OLD_DEPT',
        expr: "dbLookup('T_DEPT', 'ID', DEPT_ID, 'DEPT_NAME')",
      },
    ]),
  ]);
  const resA = detachFieldFromRichIntent(dslA, 0, 0, 'EXPR');
  assert.equal(resA.detachedFromRichIntent, true);
  assert.equal(dslA.targets[0].fieldMappings[0].mode, 'EXPR');
  assert.equal(dslA.targets[0].fieldMappings[0].expr, '');
  assert.equal(decodeFieldIntent(dslA, 0, 0, dslA.targets[0].fieldMappings[0]).kind, 'UNMAPPED');

  // Case B: dormant $ctx._lkp_* on DIRECT row -> GCs dormant unreferenced _lkp_*
  const dslB = makeDsl(
    [
      makeTarget('T_ORDER', [
        {
          targetCol: 'DEPT_NAME',
          mode: 'DIRECT',
          sourceCol: 'OLD_DEPT',
          expr: '$ctx._lkp_t_dept != nil ? $ctx._lkp_t_dept.DEPT_NAME : nil',
        },
      ]),
    ],
    {
      contextVars: [
        {
          name: '_lkp_t_dept',
          expr: 'DEPT_ID != nil ? targetRow("SELECT DEPT_NAME FROM T_DEPT WHERE ID = ?", DEPT_ID) : nil',
        },
        { name: 'myCustomVar', expr: 'lower(CODE)' },
      ],
    }
  );
  const resB = detachFieldFromRichIntent(dslB, 0, 0, 'EXPR');
  assert.equal(resB.detachedFromRichIntent, true);
  assert.equal(resB.gcClearedCtxVar, '_lkp_t_dept');
  assert.equal(dslB.targets[0].fieldMappings[0].expr, '');
  assert.deepEqual(
    dslB.contextVars.map((c) => c.name),
    ['myCustomVar']
  );

  // Case C: dormant $ctx._pk_* with idMappingOutput on DIRECT row -> disables idMap & GCs _pk_*
  const dslC = makeDsl(
    [
      makeTarget('T_ORDER', [
        {
          targetCol: 'ID',
          mode: 'DIRECT',
          sourceCol: 'OLD_ID',
          expr: '$ctx._pk_t_order',
        },
      ]),
    ],
    {
      contextVars: [{ name: '_pk_t_order', expr: 'uuid7_32()' }],
      idMappingOutput: {
        enabled: true,
        domain: 'MAP_ORDER',
        oldKeyExpr: 'OLD_ID',
        newKeyExpr: '$ctx._pk_t_order',
      },
    }
  );
  const resC = detachFieldFromRichIntent(dslC, 0, 0, 'EXPR');
  assert.equal(resC.detachedFromRichIntent, true);
  assert.equal(resC.gcClearedCtxVar, '_pk_t_order');
  assert.equal(resC.disabledIdMappingOutput, true);
  assert.equal(dslC.idMappingOutput?.enabled, false);
  assert.equal(dslC.contextVars.length, 0);

  // Case D: dormant plain non-rich formula on DIRECT row is PRESERVED when switching to EXPR
  const dslD = makeDsl([
    makeTarget('T_ORDER', [
      {
        targetCol: 'LABEL',
        mode: 'DIRECT',
        sourceCol: 'OLD_LABEL',
        expr: "concat(A, '_', B)",
      },
    ]),
  ]);
  const resD = detachFieldFromRichIntent(dslD, 0, 0, 'EXPR');
  assert.equal(resD.detachedFromRichIntent, false);
  assert.equal(dslD.targets[0].fieldMappings[0].mode, 'EXPR');
  assert.equal(dslD.targets[0].fieldMappings[0].expr, "concat(A, '_', B)");
});

test('Issue 1: Non-rich transitions (DIRECT <-> DICT <-> EXPR(custom) <-> CONST) preserve user-typed fields', () => {
  const dsl = makeDsl([
    makeTarget('T_ORDER', [
      {
        targetCol: 'STATUS',
        mode: 'DIRECT',
        sourceCol: 'OLD_STATUS',
        dictCode: 'DICT_STATUS',
        expr: "upper(OLD_STATUS)",
        constVal: 'ACTIVE',
        transforms: ['TRIM'],
      },
    ]),
  ]);
  const fm = dsl.targets[0].fieldMappings[0];

  // DIRECT -> DICT
  const r1 = detachFieldFromRichIntent(dsl, 0, 0, 'DICT');
  assert.equal(r1.detachedFromRichIntent, false);
  assert.equal(fm.mode, 'DICT');
  assert.equal(fm.sourceCol, 'OLD_STATUS');
  assert.equal(fm.dictCode, 'DICT_STATUS');
  assert.deepEqual(fm.transforms, ['TRIM']);

  // DICT -> EXPR (custom non-rich formula preserved!)
  const r2 = detachFieldFromRichIntent(dsl, 0, 0, 'EXPR');
  assert.equal(r2.detachedFromRichIntent, false);
  assert.equal(fm.mode, 'EXPR');
  assert.equal(fm.expr, 'upper(OLD_STATUS)');
  assert.equal(fm.sourceCol, 'OLD_STATUS');
  assert.equal(fm.dictCode, 'DICT_STATUS');
  assert.deepEqual(fm.transforms, ['TRIM']);

  // EXPR(custom) -> CONST (preserves constVal & expr, clears transforms)
  const r3 = detachFieldFromRichIntent(dsl, 0, 0, 'CONST');
  assert.equal(r3.detachedFromRichIntent, false);
  assert.equal(fm.mode, 'CONST');
  assert.equal(fm.constVal, 'ACTIVE');
  assert.equal(fm.expr, 'upper(OLD_STATUS)');
  assert.deepEqual(fm.transforms, []);

  // CONST -> DIRECT (also verify legacy TRANSFORM normalizes to DIRECT)
  const r4 = detachFieldFromRichIntent(dsl, 0, 0, 'TRANSFORM');
  assert.equal(r4.detachedFromRichIntent, false);
  assert.equal(fm.mode, 'DIRECT');
  assert.equal(fm.sourceCol, 'OLD_STATUS');
  assert.equal(fm.constVal, 'ACTIVE');
});

test('Issue 1: Custom (non-managed) $ctx.myCustomVar is NEVER deleted by GC across detach, applyFieldIntent & target removal', () => {
  // 1. Consumer of custom $ctx.myCustomVar across split tables detaches
  const dsl = makeDsl(
    [
      makeTarget('T_MAIN', [
        { targetCol: 'TAG', mode: 'EXPR', expr: '$ctx.myCustomVar' },
      ]),
      makeTarget('T_EXT', [
        { targetCol: 'TAG_COPY', mode: 'EXPR', expr: '$ctx.myCustomVar' },
      ]),
    ],
    {
      contextVars: [
        { name: 'myCustomVar', expr: "concat('PRE_', CODE)" },
        { name: 'orphanCustomVar', expr: 'trim(REMARK)' },
      ],
    }
  );

  // Detach split consumer on T_EXT
  const decExt = decodeFieldIntent(dsl, 1, 0, dsl.targets[1].fieldMappings[0]);
  assert.equal(decExt.kind, 'SHARED_SPLIT_PK');
  assert.equal(decExt.sourceKind, 'CTX_VAR');
  const rExt = detachFieldFromRichIntent(dsl, 1, 0, 'DIRECT');
  assert.equal(rExt.detachedFromRichIntent, true);
  assert.equal(rExt.gcClearedCtxVar, undefined);

  // Detach remaining owner on T_MAIN via applyFieldIntent -> UNMAPPED (zero refs remain!)
  applyFieldIntent(dsl, 0, 0, { kind: 'UNMAPPED' });
  assert.deepEqual(
    dsl.contextVars.map((c) => c.name),
    ['myCustomVar', 'orphanCustomVar'],
    'Custom contextVars must never be GCed even with zero references'
  );

  // Target removal cleanup also preserves custom vars (including hand-written ternaries) while GCing orphaned managed vars
  dsl.contextVars.push(
    { name: 'handWrittenCondId', expr: 'AMT > 100 ? uuid7_32() : nil' },
    { name: '_lkp_orphan', expr: 'targetRow("SELECT A FROM T_X WHERE ID = ?", ID)' },
    { name: '_pk_orphan_legacy', expr: "(TYPE == 'A') ? (tableSeq('ORD')) : nil" }
  );
  cleanupManagedContextVarsAfterTargetRemoval(dsl);
  assert.deepEqual(
    dsl.contextVars.map((c) => c.name),
    ['myCustomVar', 'orphanCustomVar', 'handWrittenCondId']
  );
});

// ===========================================================================
// 2. ISSUE 2 & UUIDv7 Round-Trip Matrix
// ===========================================================================

test('Issue 2: applyFieldIntent with empty RAW_EXPR keeps mode=EXPR, expr="" cleanly & detaches shared $ctx without blanking peers', () => {
  // 1. Plain DIRECT -> empty RAW_EXPR
  const dslPlain = makeDsl([
    makeTarget('T_ORDER', [
      { targetCol: 'NOTE', mode: 'DIRECT', sourceCol: 'OLD_NOTE', constVal: 'X' },
    ]),
  ]);
  applyFieldIntent(dslPlain, 0, 0, { kind: 'RAW_EXPR', expr: '' });
  const fmPlain = dslPlain.targets[0].fieldMappings[0];
  assert.equal(fmPlain.mode, 'EXPR');
  assert.equal(fmPlain.expr, '');
  assert.equal(fmPlain.sourceCol, undefined);
  assert.equal(fmPlain.constVal, undefined);
  const decPlain = decodeFieldIntent(dslPlain, 0, 0, fmPlain);
  assert.equal(decPlain.kind, 'UNMAPPED');
  assert.deepEqual(getSemanticBridgeDisplay(decPlain, 'EXPR'), { label: '公式', tone: 'violet' });

  // 2. Owner of shared $ctx._share_* with sibling peers -> empty RAW_EXPR under BOTH ALL_SHARED and SELF_ONLY
  for (const scope of ['ALL_SHARED', 'SELF_ONLY'] as const) {
    const dslShared = makeDsl(
      [
        makeTarget(
          'T_MAIN',
          [{ targetCol: 'CODE', mode: 'EXPR', expr: '$ctx._share_t_main_code' }],
          { routeCondition: '' }
        ),
        makeTarget(
          'T_EXT',
          [{ targetCol: 'CODE', mode: 'EXPR', expr: '$ctx._share_t_main_code' }],
          { routeCondition: "EXT_FLAG == '1'" }
        ),
      ],
      {
        contextVars: [
          { name: '_share_t_main_code', expr: "concat('ORD-', tableSeq('ORD', 6))" },
        ],
      }
    );

    const outcome = applyFieldIntent(
      dslShared,
      0,
      0,
      { kind: 'RAW_EXPR', expr: '' },
      { sharedEditScope: scope }
    );
    assert.equal(dslShared.targets[0].fieldMappings[0].mode, 'EXPR');
    assert.equal(dslShared.targets[0].fieldMappings[0].expr, '');
    // Sibling peer & shared $ctx formula MUST NOT be blanked!
    assert.equal(dslShared.targets[1].fieldMappings[0].expr, '$ctx._share_t_main_code');
    assert.equal(dslShared.contextVars.length, 1);
    assert.equal(
      dslShared.contextVars[0].expr,
      "isTruthy(EXT_FLAG == '1') ? (concat('ORD-', tableSeq('ORD', 6))) : nil",
      `scope=${scope}: sibling route guard restored and formula preserved`
    );
    if (scope === 'SELF_ONLY') {
      assert.equal(outcome.splitFromSharedCtx, true);
    }
  }

  // 3. Sole owner of $ctx._share_* -> empty RAW_EXPR GCs the orphaned _share_*
  const dslSole = makeDsl(
    [
      makeTarget('T_MAIN', [
        { targetCol: 'CODE', mode: 'EXPR', expr: '$ctx._share_t_main_code' },
      ]),
    ],
    {
      contextVars: [{ name: '_share_t_main_code', expr: 'upper(CODE)' }],
    }
  );
  applyFieldIntent(dslSole, 0, 0, { kind: 'RAW_EXPR', expr: '' });
  assert.equal(dslSole.targets[0].fieldMappings[0].mode, 'EXPR');
  assert.equal(dslSole.targets[0].fieldMappings[0].expr, '');
  assert.equal(dslSole.contextVars.length, 0);
});

test('UUIDv7 Round-Trip: UUID7_32 & UUID7 direct, hoisted + idMappingOutput, shared split PK & route-guarded split', () => {
  for (const genType of ['UUID7_32', 'UUID7'] as const) {
    const expectedExpr = genType === 'UUID7_32' ? 'uuid7_32()' : 'uuid7()';
    const expectedSummary = genType === 'UUID7_32' ? '32位有序 UUIDv7' : '有序 UUIDv7';
    assert.equal(summarizeGenExpr(genType), expectedSummary);

    // 1. Direct encode/decode
    const dslDirect = makeDsl([
      makeTarget('T_ORDER', [{ targetCol: 'ID', mode: 'DIRECT', sourceCol: 'OLD_ID' }]),
    ]);
    const outDirect = applyFieldIntent(
      dslDirect,
      0,
      0,
      { kind: 'ID_GEN', genType, exposeForChildren: false },
      { isTargetPkCol: true }
    );
    assert.equal(outDirect.autoSyncedPkStrategy, true);
    assert.equal(dslDirect.targets[0].pkStrategy.mode, 'EXPR');
    assert.equal(dslDirect.targets[0].fieldMappings[0].expr, expectedExpr);
    assert.equal(dslDirect.contextVars.length, 0);

    const decDirect = decodeFieldIntent(dslDirect, 0, 0, dslDirect.targets[0].fieldMappings[0]);
    assert.deepEqual(decDirect, {
      kind: 'ID_GEN',
      genType,
      seqCode: undefined,
      padWidth: undefined,
      seqTargetTable: undefined,
      exposeForChildren: false,
    });

    // 2. Hoisted with exposeForChildren: true + idMappingOutput
    const dslHoist = makeDsl([
      makeTarget('T_ORDER', [{ targetCol: 'ID', mode: 'DIRECT', sourceCol: 'OLD_ID' }]),
    ]);
    const outHoist = applyFieldIntent(
      dslHoist,
      0,
      0,
      {
        kind: 'ID_GEN',
        genType,
        exposeForChildren: true,
        oldKeyCol: 'OLD_ID',
        trimOldKey: true,
        domain: 'MAP_ORDERS',
      },
      { isTargetPkCol: true }
    );
    assert.equal(outHoist.mergedIntoCtxVar, '_pk_t_order');
    assert.equal(dslHoist.targets[0].fieldMappings[0].expr, '$ctx._pk_t_order');
    assert.deepEqual(dslHoist.contextVars, [{ name: '_pk_t_order', expr: expectedExpr }]);
    assert.deepEqual(dslHoist.idMappingOutput, {
      enabled: true,
      domain: 'MAP_ORDERS',
      oldKeyExpr: 'trim(OLD_ID)',
      newKeyExpr: '$ctx._pk_t_order',
    });

    const decHoist = decodeFieldIntent(dslHoist, 0, 0, dslHoist.targets[0].fieldMappings[0]);
    assert.equal(decHoist.kind, 'ID_GEN');
    assert.equal(decHoist.genType, genType);
    assert.equal(decHoist.exposeForChildren, true);
    assert.equal(decHoist.oldKeyCol, 'OLD_ID');
    assert.equal(decHoist.trimOldKey, true);
    assert.equal(decHoist.domain, 'MAP_ORDERS');
    assert.equal(decHoist.backedByCtxVar, '_pk_t_order');

    // 3. Shared split PK across 2 targets (auto-hoists direct UUIDv7 on target 0)
    const dslSplit = makeDsl([
      makeTarget('T_ORDER', [{ targetCol: 'ID', mode: 'EXPR', expr: expectedExpr }], {
        pkStrategy: { mode: 'EXPR', autoSyncSeq: false },
      }),
      makeTarget('T_ORDER_DETAIL', [{ targetCol: 'ORDER_ID', mode: 'DIRECT' }]),
    ]);
    const shareDiscovery = discoverShareableSplitFields(dslSplit, 1, 0);
    assert.equal(shareDiscovery.candidates.length, 1);
    assert.equal(shareDiscovery.candidates[0].summary, expectedSummary);

    const outSplit = applyFieldIntent(dslSplit, 1, 0, {
      kind: 'SHARED_SPLIT_PK',
      primaryTargetIdx: 0,
      primaryFieldIdx: 0,
      primaryTable: 'T_ORDER',
      primaryTargetCol: 'ID',
    });
    assert.equal(outSplit.mergedIntoCtxVar, '_pk_t_order');
    assert.equal(dslSplit.targets[0].fieldMappings[0].expr, '$ctx._pk_t_order');
    assert.equal(dslSplit.targets[1].fieldMappings[0].expr, '$ctx._pk_t_order');

    const decOwner = decodeFieldIntent(dslSplit, 0, 0, dslSplit.targets[0].fieldMappings[0]);
    assert.equal(decOwner.kind, 'ID_GEN');
    assert.equal(decOwner.genType, genType);
    assert.equal(decOwner.backedByCtxVar, '_pk_t_order');

    const decConsumer = decodeFieldIntent(dslSplit, 1, 0, dslSplit.targets[1].fieldMappings[0]);
    assert.equal(decConsumer.kind, 'SHARED_SPLIT_PK');
    assert.equal(decConsumer.ctxVarName, '_pk_t_order');
    assert.equal(decConsumer.genSummary, expectedSummary);
    assert.equal(decConsumer.sourceKind, 'ID_GEN');
    assert.equal(decConsumer.isPkShare, true);

    // 4. Route-guarded split table with exposeForChildren: true
    const dslGuarded = makeDsl([
      makeTarget('T_ORDER', [{ targetCol: 'ID', mode: 'DIRECT' }], {
        routeCondition: "BIZ_TYPE == 'VIP'",
      }),
      makeTarget('T_ORDER_DETAIL', [{ targetCol: 'ORDER_ID', mode: 'DIRECT' }], {
        routeCondition: "BIZ_TYPE == 'VIP' && HAS_DETAIL == 1",
      }),
    ]);
    const outGuardOwner = applyFieldIntent(
      dslGuarded,
      0,
      0,
      {
        kind: 'ID_GEN',
        genType,
        exposeForChildren: true,
        oldKeyCol: 'OLD_ID',
        domain: 'MAP_VIP',
      },
      { isTargetPkCol: true }
    );
    assert.equal(outGuardOwner.routeGuarded, true);
    assert.equal(
      dslGuarded.contextVars[0].expr,
      `isTruthy(BIZ_TYPE == 'VIP') ? (${expectedExpr}) : nil`
    );

    const outGuardConsumer = applyFieldIntent(dslGuarded, 1, 0, {
      kind: 'SHARED_SPLIT_PK',
      ctxVarName: '_pk_t_order',
    });
    assert.equal(outGuardConsumer.routeGuarded, true);
    assert.equal(
      dslGuarded.contextVars[0].expr,
      `isTruthy((BIZ_TYPE == 'VIP') || (BIZ_TYPE == 'VIP' && HAS_DETAIL == 1)) ? (${expectedExpr}) : nil`
    );

    const decGuardOwner = decodeFieldIntent(dslGuarded, 0, 0, dslGuarded.targets[0].fieldMappings[0]);
    assert.equal(decGuardOwner.kind, 'ID_GEN');
    assert.equal(decGuardOwner.genType, genType);
    assert.equal(decGuardOwner.routeGuarded, true);

    const decGuardConsumer = decodeFieldIntent(dslGuarded, 1, 0, dslGuarded.targets[1].fieldMappings[0]);
    assert.equal(decGuardConsumer.kind, 'SHARED_SPLIT_PK');
    assert.equal(decGuardConsumer.routeGuarded, true);

    // 5. Row-explode target must NEVER hoist UUIDv7 to row-level $ctx even if exposeForChildren=true
    const dslExplode = makeDsl([
      makeTarget('T_TAGS', [{ targetCol: 'ID', mode: 'DIRECT' }], {
        rowExplode: {
          enabled: true,
          mode: 'SPLIT_STR',
          sourceCols: ['TAGS'],
          delimiter: ',',
          itemAlias: 'tag',
          skipEmpty: true,
        },
      }),
    ]);
    applyFieldIntent(
      dslExplode,
      0,
      0,
      { kind: 'ID_GEN', genType, exposeForChildren: true, oldKeyCol: 'ID', domain: 'MAP_TAGS' },
      { isTargetPkCol: true }
    );
    assert.equal(dslExplode.targets[0].fieldMappings[0].expr, expectedExpr);
    assert.equal(dslExplode.contextVars.length, 0);
    assert.equal(dslExplode.idMappingOutput, undefined);
  }
});

test('UUIDv7 Switch: UUID7_32 <-> UUID7 preserves exposeForChildren, oldKeyCol, trimOldKey, domain, $ctx var & route guard', () => {
  const dsl = makeDsl([
    makeTarget('T_USER', [{ targetCol: 'ID', mode: 'DIRECT' }], {
      routeCondition: "STATUS == '1'",
    }),
    makeTarget('T_USER_PROFILE', [{ targetCol: 'USER_ID', mode: 'DIRECT' }], {
      routeCondition: "STATUS == '1'",
    }),
  ]);

  applyFieldIntent(
    dsl,
    0,
    0,
    {
      kind: 'ID_GEN',
      genType: 'UUID7_32',
      exposeForChildren: true,
      oldKeyCol: 'OLD_USER_ID',
      trimOldKey: true,
      domain: 'MAP_USER_V7',
    },
    { isTargetPkCol: true }
  );
  applyFieldIntent(dsl, 1, 0, {
    kind: 'SHARED_SPLIT_PK',
    ctxVarName: '_pk_t_user',
  });

  // Switch UUID7_32 -> UUID7
  const beforeSwitch = decodeFieldIntent(dsl, 0, 0, dsl.targets[0].fieldMappings[0]);
  assert.equal(beforeSwitch.kind, 'ID_GEN');
  const outTo36 = applyFieldIntent(
    dsl,
    0,
    0,
    { ...beforeSwitch, genType: 'UUID7' },
    { isTargetPkCol: true }
  );
  assert.equal(outTo36.mergedIntoCtxVar, '_pk_t_user');
  assert.equal(outTo36.routeGuarded, true);
  assert.equal(dsl.contextVars.length, 1);
  assert.equal(dsl.contextVars[0].name, '_pk_t_user');
  assert.equal(dsl.contextVars[0].expr, "isTruthy(STATUS == '1') ? (uuid7()) : nil");
  assert.deepEqual(dsl.idMappingOutput, {
    enabled: true,
    domain: 'MAP_USER_V7',
    oldKeyExpr: 'trim(OLD_USER_ID)',
    newKeyExpr: '$ctx._pk_t_user',
  });

  const decAfter36 = decodeFieldIntent(dsl, 0, 0, dsl.targets[0].fieldMappings[0]);
  assert.equal(decAfter36.kind, 'ID_GEN');
  assert.equal(decAfter36.genType, 'UUID7');
  assert.equal(decAfter36.exposeForChildren, true);
  assert.equal(decAfter36.oldKeyCol, 'OLD_USER_ID');
  assert.equal(decAfter36.trimOldKey, true);
  assert.equal(decAfter36.domain, 'MAP_USER_V7');
  assert.equal(decAfter36.backedByCtxVar, '_pk_t_user');
  assert.equal(decAfter36.routeGuarded, true);

  const decPeer36 = decodeFieldIntent(dsl, 1, 0, dsl.targets[1].fieldMappings[0]);
  assert.equal(decPeer36.kind, 'SHARED_SPLIT_PK');
  assert.equal(decPeer36.genSummary, '有序 UUIDv7');

  // Switch back UUID7 -> UUID7_32
  const outTo32 = applyFieldIntent(
    dsl,
    0,
    0,
    { ...decAfter36, genType: 'UUID7_32' },
    { isTargetPkCol: true }
  );
  assert.equal(outTo32.mergedIntoCtxVar, '_pk_t_user');
  assert.equal(dsl.contextVars[0].name, '_pk_t_user');
  assert.equal(dsl.contextVars[0].expr, "isTruthy(STATUS == '1') ? (uuid7_32()) : nil");
  assert.equal(dsl.idMappingOutput?.domain, 'MAP_USER_V7');
  assert.equal(dsl.idMappingOutput?.oldKeyExpr, 'trim(OLD_USER_ID)');
  const decPeer32 = decodeFieldIntent(dsl, 1, 0, dsl.targets[1].fieldMappings[0]);
  assert.equal(decPeer32.kind, 'SHARED_SPLIT_PK');
  assert.equal(decPeer32.genSummary, '32位有序 UUIDv7');
});

test('mappingValidator: recognizes uuid7() / uuid7_32() on row-explode PK columns without false warnings or errors', () => {
  const srcColumns = [
    { name: 'OLD_ID', canonicalType: 'STRING', nativeType: 'VARCHAR2', length: 32 },
    { name: 'TAGS', canonicalType: 'STRING', nativeType: 'VARCHAR2', length: 200 },
  ];
  const targetColsMap: Record<string, ColumnMeta[]> = {
    T_ITEM_TAG: [
      makeColMeta('ID', { primaryKey: true, nullable: false, length: 36 }),
      makeColMeta('TAG_VAL', { nullable: false, length: 64 }),
    ],
  };
  const tgtTables = [{ schema: 'PUBLIC', tableName: 'T_ITEM_TAG' }];

  const buildExplodeDsl = (pkExpr: string, contextVars: Array<{ name: string; expr: string }> = []) =>
    makeDsl(
      [
        makeTarget(
          'T_ITEM_TAG',
          [
            { targetCol: 'ID', mode: 'EXPR', expr: pkExpr },
            { targetCol: 'TAG_VAL', mode: 'EXPR', expr: 'tagItem' },
          ],
          {
            pkStrategy: { mode: 'EXPR', autoSyncSeq: false },
            rowExplode: {
              enabled: true,
              mode: 'SPLIT_STR',
              sourceCols: ['TAGS'],
              delimiter: ',',
              itemAlias: 'tagItem',
              skipEmpty: true,
            },
          }
        ),
      ],
      { contextVars }
    );

  // 1. Direct uuid7_32() -> zero errors, zero warnings
  const res32 = validateMappingDsl({
    dsl: buildExplodeDsl('uuid7_32()'),
    srcColumns,
    targetColsMap,
    unionTableColsMap: {},
    tgtTables,
    dicts: [],
  });
  assert.deepEqual(res32.errors, []);
  assert.deepEqual(res32.warnings, []);

  // 2. Direct uuid7() -> zero errors, zero warnings
  const res36 = validateMappingDsl({
    dsl: buildExplodeDsl('uuid7()'),
    srcColumns,
    targetColsMap,
    unionTableColsMap: {},
    tgtTables,
    dicts: [],
  });
  assert.deepEqual(res36.errors, []);
  assert.deepEqual(res36.warnings, []);

  // 3. Combined $ctx prefix + uuid7_32() / uuid7() -> per-explode-row variance recognized!
  for (const expr of ["concat($ctx.prefix, '_', uuid7_32())", "concat($ctx.prefix, '_', uuid7())"]) {
    const resCombined = validateMappingDsl({
      dsl: buildExplodeDsl(expr, [{ name: 'prefix', expr: "'TAG'" }]),
      srcColumns,
      targetColsMap,
      unionTableColsMap: {},
      tgtTables,
      dicts: [],
    });
    assert.deepEqual(resCombined.errors, [], `Expected 0 errors for ${expr}`);
    assert.deepEqual(resCombined.warnings, [], `Expected 0 warnings for ${expr}`);
  }

  // 4. Negative control: bare $ctx._pk_main without per-row variance MUST error with ROW_EXPLODE_PK_CTX_REF
  const resBad = validateMappingDsl({
    dsl: buildExplodeDsl('$ctx._pk_main', [{ name: '_pk_main', expr: 'uuid7_32()' }]),
    srcColumns,
    targetColsMap,
    unionTableColsMap: {},
    tgtTables,
    dicts: [],
  });
  assert.ok(
    resBad.errors.some((e) => e.code === 'ROW_EXPLODE_PK_CTX_REF'),
    'Expected ROW_EXPLODE_PK_CTX_REF error for bare $ctx PK on row-explode target'
  );
});

test('SourceIntentPill: getSemanticBridgeDisplay, isRichVisualIntent & rendered pill HTML across ALL intents', () => {
  const cases: Array<{
    name: string;
    intent: SourceIntent;
    mode: string;
    expectedBridge: { label: string; tone: string };
    expectedRich: boolean;
  }> = [
    {
      name: 'DIRECT',
      intent: { kind: 'DIRECT', sourceCol: 'USER_NAME' },
      mode: 'DIRECT',
      expectedBridge: { label: '直连', tone: 'neutral' },
      expectedRich: false,
    },
    {
      name: 'UNMAPPED in DIRECT mode',
      intent: { kind: 'UNMAPPED' },
      mode: 'DIRECT',
      expectedBridge: { label: '直连', tone: 'neutral' },
      expectedRich: false,
    },
    {
      name: 'DICT mode with DIRECT intent',
      intent: { kind: 'DIRECT', sourceCol: 'GENDER' },
      mode: 'DICT',
      expectedBridge: { label: '字典翻译', tone: 'blue' },
      expectedRich: false,
    },
    {
      name: 'CONST intent',
      intent: { kind: 'CONST', constVal: '1' },
      mode: 'CONST',
      expectedBridge: { label: '固定值', tone: 'slate' },
      expectedRich: false,
    },
    {
      name: 'Empty CONST (UNMAPPED intent + CONST mode)',
      intent: { kind: 'UNMAPPED' },
      mode: 'CONST',
      expectedBridge: { label: '固定值', tone: 'slate' },
      expectedRich: false,
    },
    {
      name: 'Empty EXPR (UNMAPPED intent + EXPR mode)',
      intent: { kind: 'UNMAPPED' },
      mode: 'EXPR',
      expectedBridge: { label: '公式', tone: 'violet' },
      expectedRich: false,
    },
    {
      name: 'Non-empty plain RAW_EXPR',
      intent: { kind: 'RAW_EXPR', expr: 'upper(NAME)' },
      mode: 'EXPR',
      expectedBridge: { label: '公式', tone: 'violet' },
      expectedRich: false,
    },
    {
      name: 'Shared RAW_EXPR (backedByCtxVar)',
      intent: { kind: 'RAW_EXPR', expr: 'upper(NAME)', backedByCtxVar: '_share_t_name', sharedPeerCount: 1 },
      mode: 'EXPR',
      expectedBridge: { label: '共享公式', tone: 'violet' },
      expectedRich: true,
    },
    {
      name: 'PARENT_PK',
      intent: { kind: 'PARENT_PK', domain: 'MAP_ORDER', localCol: 'ORD_ID', trimKey: false },
      mode: 'EXPR',
      expectedBridge: { label: '关联主表', tone: 'blue' },
      expectedRich: true,
    },
    {
      name: 'SHARED_SPLIT_PK (PK share)',
      intent: { kind: 'SHARED_SPLIT_PK', ctxVarName: '_pk_t_main', isPkShare: true },
      mode: 'EXPR',
      expectedBridge: { label: '共用主键', tone: 'blue' },
      expectedRich: true,
    },
    {
      name: 'SHARED_SPLIT_PK (formula share, isPkShare=false)',
      intent: { kind: 'SHARED_SPLIT_PK', ctxVarName: '_share_t_code', isPkShare: false, sourceKind: 'FORMULA' },
      mode: 'EXPR',
      expectedBridge: { label: '引用拆表', tone: 'blue' },
      expectedRich: true,
    },
    {
      name: 'TARGET_LOOKUP',
      intent: { kind: 'TARGET_LOOKUP', table: 'T_DEPT', conditions: [{ col: 'ID', valType: 'SOURCE_COL', val: 'DEPT_ID' }], returnCol: 'NAME' },
      mode: 'EXPR',
      expectedBridge: { label: '查新库', tone: 'green' },
      expectedRich: true,
    },
    {
      name: 'TARGET_LOOKUP_SQL',
      intent: { kind: 'TARGET_LOOKUP_SQL', sql: 'SELECT NAME FROM T_DEPT WHERE ID = ?', args: ['DEPT_ID'], isRowMode: false },
      mode: 'EXPR',
      expectedBridge: { label: '查新库', tone: 'green' },
      expectedRich: true,
    },
    {
      name: 'SOURCE_LOOKUP',
      intent: { kind: 'SOURCE_LOOKUP', table: 'OLD_DEPT', conditions: [{ col: 'ID', valType: 'SOURCE_COL', val: 'DEPT_ID' }], returnCol: 'NAME' },
      mode: 'EXPR',
      expectedBridge: { label: '查老库', tone: 'amber' },
      expectedRich: true,
    },
    {
      name: 'SOURCE_LOOKUP_SQL',
      intent: { kind: 'SOURCE_LOOKUP_SQL', sql: 'SELECT NAME FROM OLD_DEPT WHERE ID = ?', args: ['DEPT_ID'], isRowMode: true },
      mode: 'EXPR',
      expectedBridge: { label: '查老库', tone: 'amber' },
      expectedRich: true,
    },
    {
      name: 'ID_GEN UUID7_32',
      intent: { kind: 'ID_GEN', genType: 'UUID7_32', exposeForChildren: false },
      mode: 'EXPR',
      expectedBridge: { label: '生成ID', tone: 'violet' },
      expectedRich: true,
    },
    {
      name: 'ID_GEN UUID7',
      intent: { kind: 'ID_GEN', genType: 'UUID7', exposeForChildren: true, oldKeyCol: 'ID' },
      mode: 'EXPR',
      expectedBridge: { label: '生成ID', tone: 'violet' },
      expectedRich: true,
    },
    {
      name: 'ID_GEN TABLE_SEQ',
      intent: { kind: 'ID_GEN', genType: 'TABLE_SEQ', seqCode: 'ORD', exposeForChildren: false },
      mode: 'EXPR',
      expectedBridge: { label: '生成ID', tone: 'violet' },
      expectedRich: true,
    },
    {
      name: 'ID_GEN SNOWFLAKE',
      intent: { kind: 'ID_GEN', genType: 'SNOWFLAKE', exposeForChildren: false },
      mode: 'EXPR',
      expectedBridge: { label: '生成ID', tone: 'violet' },
      expectedRich: true,
    },
  ];

  for (const tc of cases) {
    assert.deepEqual(
      getSemanticBridgeDisplay(tc.intent, tc.mode),
      tc.expectedBridge,
      `Bridge mismatch for ${tc.name}`
    );
    assert.equal(isRichVisualIntent(tc.intent), tc.expectedRich, `isRichVisualIntent mismatch for ${tc.name}`);
    assert.equal(isRichSourceIntent(tc.intent), tc.expectedRich, `isRichSourceIntent mismatch for ${tc.name}`);
  }

  // Verify real SourceIntentPill JSX rendering for UUID7_32, UUID7, TARGET_LOOKUP shared & SHARED_SPLIT_PK guarded
  const pillUuid732 = renderToStaticMarkup(
    React.createElement(SourceIntentPill, {
      intent: { kind: 'ID_GEN', genType: 'UUID7_32', exposeForChildren: true, oldKeyCol: 'OLD_ID' },
      onClick: () => {},
    })
  );
  assert.ok(pillUuid732.includes('UUIDv7'));
  assert.ok(pillUuid732.includes('32位有序随机ID'));
  assert.ok(pillUuid732.includes('可供子表关联（按 OLD_ID）'));

  const pillUuid736 = renderToStaticMarkup(
    React.createElement(SourceIntentPill, {
      intent: { kind: 'ID_GEN', genType: 'UUID7', exposeForChildren: false },
      onClick: () => {},
    })
  );
  assert.ok(pillUuid736.includes('UUIDv7'));
  assert.ok(pillUuid736.includes('36位有序随机ID'));

  const pillSharedLkp = renderToStaticMarkup(
    React.createElement(SourceIntentPill, {
      intent: {
        kind: 'TARGET_LOOKUP',
        table: 'T_DEPT',
        conditions: [{ col: 'ID', valType: 'SOURCE_COL', val: 'DEPT_ID' }],
        returnCol: 'DEPT_NAME',
        backedByCtxVar: '_lkp_t_dept',
        sharedPeerCount: 2,
      },
      onClick: () => {},
    })
  );
  assert.ok(pillSharedLkp.includes('查新库'));
  assert.ok(pillSharedLkp.includes('T_DEPT.DEPT_NAME'));
  assert.ok(pillSharedLkp.includes('共用×3列'));

  const pillGuardedSplit = renderToStaticMarkup(
    React.createElement(SourceIntentPill, {
      intent: {
        kind: 'SHARED_SPLIT_PK',
        ctxVarName: '_pk_t_order',
        primaryTable: 'T_ORDER',
        primaryTargetIdx: 0,
        primaryTargetCol: 'ID',
        genSummary: '32位有序 UUIDv7',
        isPkShare: true,
        routeGuarded: true,
      },
      onClick: () => {},
    })
  );
  assert.ok(pillGuardedSplit.includes('共用主键'));
  assert.ok(pillGuardedSplit.includes('分流守卫'));
  assert.ok(pillGuardedSplit.includes('32位有序 UUIDv7'));
});

// ===========================================================================
// 3. DryRun Diagnostics & Lookup Reuse Edge Cases
// ===========================================================================

test('Lookup Reuse: Multi-column TARGET_LOOKUP & SOURCE_LOOKUP auto-merge into single $ctx._lkp_* / $ctx._src_*', () => {
  const dsl = makeDsl([
    makeTarget('T_ORDER', [
      { targetCol: 'DEPT_NAME', mode: 'DIRECT' },
      { targetCol: 'DEPT_CODE', mode: 'DIRECT' },
      { targetCol: 'DEPT_MGR', mode: 'DIRECT' },
      { targetCol: 'OLD_CUST_NAME', mode: 'DIRECT' },
      { targetCol: 'OLD_CUST_TEL', mode: 'DIRECT' },
      { targetCol: 'OLD_CUST_ADDR', mode: 'DIRECT' },
    ]),
  ]);

  // --- TARGET_LOOKUP: col 0 standalone dbLookup ---
  const tOut0 = applyFieldIntent(
    dsl,
    0,
    0,
    {
      kind: 'TARGET_LOOKUP',
      table: 'T_DEPT',
      conditions: [{ col: 'ID', valType: 'SOURCE_COL', val: 'DEPT_ID' }],
      returnCol: 'DEPT_NAME',
      defaultVal: '未知部门',
    },
    { targetSchema: 'NEW_DB', addDependsOnJobCode: 'JOB_DEPT', currentJobCode: 'JOB_TEST' }
  );
  assert.equal(tOut0.mergedIntoCtxVar, undefined);
  assert.equal(tOut0.addedDependsOn, 'JOB_DEPT');
  assert.deepEqual(dsl.dependsOn, ['JOB_DEPT']);
  assert.equal(dsl.targets[0].fieldMappings[0].expr, "dbLookup('T_DEPT', 'ID', DEPT_ID, 'DEPT_NAME', '未知部门')");

  // --- TARGET_LOOKUP: col 1 matches col 0 -> promotes BOTH to 1 shared $ctx._lkp_t_dept ---
  const tOut1 = applyFieldIntent(
    dsl,
    0,
    1,
    {
      kind: 'TARGET_LOOKUP',
      table: 'T_DEPT',
      conditions: [{ col: 'ID', valType: 'SOURCE_COL', val: 'DEPT_ID' }],
      returnCol: 'DEPT_CODE',
      defaultVal: '0',
      defaultValIsNumeric: true,
    },
    { targetSchema: 'NEW_DB', addDependsOnJobCode: 'JOB_DEPT', currentJobCode: 'JOB_TEST' }
  );
  assert.equal(tOut1.mergedIntoCtxVar, '_lkp_t_dept');
  assert.equal(tOut1.addedDependsOn, undefined, 'Already in dependsOn -> no duplicate');
  assert.equal(dsl.contextVars.length, 1);
  assert.equal(dsl.contextVars[0].name, '_lkp_t_dept');
  assert.ok(dsl.contextVars[0].expr.includes('SELECT DEPT_NAME, DEPT_CODE FROM NEW_DB.T_DEPT WHERE ID = ?'));
  assert.equal(
    dsl.targets[0].fieldMappings[0].expr,
    "$ctx._lkp_t_dept != nil ? $ctx._lkp_t_dept.DEPT_NAME : '未知部门'"
  );
  assert.equal(
    dsl.targets[0].fieldMappings[1].expr,
    '$ctx._lkp_t_dept != nil ? $ctx._lkp_t_dept.DEPT_CODE : 0'
  );

  // --- TARGET_LOOKUP: col 2 merges into existing $ctx._lkp_t_dept ---
  const tOut2 = applyFieldIntent(
    dsl,
    0,
    2,
    {
      kind: 'TARGET_LOOKUP',
      table: 'T_DEPT',
      conditions: [{ col: 'ID', valType: 'SOURCE_COL', val: 'DEPT_ID' }],
      returnCol: 'MGR_NAME',
    },
    { targetSchema: 'NEW_DB' }
  );
  assert.equal(tOut2.mergedIntoCtxVar, '_lkp_t_dept');
  assert.equal(dsl.contextVars.length, 1);
  assert.ok(dsl.contextVars[0].expr.includes('SELECT DEPT_NAME, DEPT_CODE, MGR_NAME FROM NEW_DB.T_DEPT WHERE ID = ?'));

  const decT0 = decodeFieldIntent(dsl, 0, 0, dsl.targets[0].fieldMappings[0]);
  assert.equal(decT0.kind, 'TARGET_LOOKUP');
  assert.equal(decT0.backedByCtxVar, '_lkp_t_dept');
  assert.equal(decT0.sharedPeerCount, 2);
  assert.equal(decT0.defaultVal, '未知部门');

  // --- SOURCE_LOOKUP: col 3 standalone sourceSql ---
  const sOut3 = applyFieldIntent(
    dsl,
    0,
    3,
    {
      kind: 'SOURCE_LOOKUP',
      table: 'OLD_CUST',
      conditions: [{ col: 'CUST_ID', valType: 'SOURCE_COL', val: 'C_ID' }],
      returnCol: 'CUST_NAME',
    },
    { sourceSchema: 'OLD_DB' }
  );
  assert.equal(sOut3.mergedIntoCtxVar, undefined);
  assert.ok(dsl.targets[0].fieldMappings[3].expr?.includes('sourceSql("SELECT CUST_NAME FROM OLD_DB.OLD_CUST WHERE CUST_ID = ?", C_ID)'));

  // --- SOURCE_LOOKUP: col 4 promotes both to $ctx._src_old_cust ---
  const sOut4 = applyFieldIntent(
    dsl,
    0,
    4,
    {
      kind: 'SOURCE_LOOKUP',
      table: 'OLD_CUST',
      conditions: [{ col: 'CUST_ID', valType: 'SOURCE_COL', val: 'C_ID' }],
      returnCol: 'CUST_TEL',
    },
    { sourceSchema: 'OLD_DB' }
  );
  assert.equal(sOut4.mergedIntoCtxVar, '_src_old_cust');
  assert.equal(dsl.contextVars.length, 2);
  assert.ok(dsl.contextVars[1].expr.includes('sourceRow("SELECT CUST_NAME, CUST_TEL FROM OLD_DB.OLD_CUST WHERE CUST_ID = ?", C_ID)'));

  // --- SOURCE_LOOKUP: col 5 merges into $ctx._src_old_cust ---
  const sOut5 = applyFieldIntent(
    dsl,
    0,
    5,
    {
      kind: 'SOURCE_LOOKUP',
      table: 'OLD_CUST',
      conditions: [{ col: 'CUST_ID', valType: 'SOURCE_COL', val: 'C_ID' }],
      returnCol: 'CUST_ADDR',
    },
    { sourceSchema: 'OLD_DB' }
  );
  assert.equal(sOut5.mergedIntoCtxVar, '_src_old_cust');
  assert.equal(dsl.contextVars.length, 2);
  assert.ok(dsl.contextVars[1].expr.includes('SELECT CUST_NAME, CUST_TEL, CUST_ADDR FROM OLD_DB.OLD_CUST WHERE CUST_ID = ?'));

  const decS5 = decodeFieldIntent(dsl, 0, 5, dsl.targets[0].fieldMappings[5]);
  assert.equal(decS5.kind, 'SOURCE_LOOKUP');
  assert.equal(decS5.backedByCtxVar, '_src_old_cust');
  assert.equal(decS5.sharedPeerCount, 2);
});

test('Lookup Reuse: SELF_ONLY split vs ALL_SHARED update on shared lookups & shared formulas', () => {
  const buildSharedLookupDsl = () =>
    makeDsl(
      [
        makeTarget('T_ORDER', [
          {
            targetCol: 'DEPT_NAME',
            mode: 'EXPR',
            expr: '$ctx._lkp_t_dept != nil ? $ctx._lkp_t_dept.DEPT_NAME : nil',
          },
          {
            targetCol: 'DEPT_CODE',
            mode: 'EXPR',
            expr: '$ctx._lkp_t_dept != nil ? $ctx._lkp_t_dept.DEPT_CODE : nil',
          },
        ]),
      ],
      {
        contextVars: [
          {
            name: '_lkp_t_dept',
            expr: 'DEPT_ID != nil ? targetRow("SELECT DEPT_NAME, DEPT_CODE FROM T_DEPT WHERE ID = ?", DEPT_ID) : nil',
          },
        ],
      }
    );

  // 1. SELF_ONLY split: leaves sibling untouched on _lkp_t_dept
  const dslSplit = buildSharedLookupDsl();
  const splitOut = applyFieldIntent(
    dslSplit,
    0,
    1,
    {
      kind: 'TARGET_LOOKUP',
      table: 'T_DEPT',
      conditions: [{ col: 'CODE', valType: 'SOURCE_COL', val: 'ALT_CODE' }],
      returnCol: 'DEPT_CODE',
    },
    { sharedEditScope: 'SELF_ONLY' }
  );
  assert.equal(splitOut.splitFromSharedCtx, true);
  assert.equal(dslSplit.targets[0].fieldMappings[0].expr, '$ctx._lkp_t_dept != nil ? $ctx._lkp_t_dept.DEPT_NAME : nil');
  assert.equal(dslSplit.targets[0].fieldMappings[1].expr, "dbLookup('T_DEPT', 'CODE', ALT_CODE, 'DEPT_CODE')");
  assert.equal(dslSplit.contextVars.length, 1);
  assert.ok(dslSplit.contextVars[0].expr.includes('WHERE ID = ?'), 'Original shared $ctx condition unchanged');

  // 2. ALL_SHARED update: updates _lkp_t_dept in place while preserving BOTH peer columns
  const dslAll = buildSharedLookupDsl();
  const allOut = applyFieldIntent(
    dslAll,
    0,
    1,
    {
      kind: 'TARGET_LOOKUP',
      table: 'T_DEPT',
      conditions: [
        { col: 'CODE', valType: 'SOURCE_COL', val: 'ALT_CODE' },
        { col: 'DEL_FLAG', valType: 'CONST', val: '0' },
      ],
      orderByCol: 'UPDATED_AT',
      orderDir: 'DESC',
      returnCol: 'DEPT_CODE',
    },
    { sharedEditScope: 'ALL_SHARED' }
  );
  assert.equal(allOut.mergedIntoCtxVar, '_lkp_t_dept');
  assert.equal(allOut.splitFromSharedCtx, undefined);
  assert.equal(dslAll.contextVars.length, 1);
  const updatedSql = dslAll.contextVars[0].expr;
  assert.ok(updatedSql.includes('DEPT_NAME'), 'Preserves sibling return column');
  assert.ok(updatedSql.includes('DEPT_CODE'), 'Includes edited return column');
  assert.ok(updatedSql.includes("WHERE CODE = ? AND DEL_FLAG = ? ORDER BY UPDATED_AT DESC"));
  assert.ok(updatedSql.includes("ALT_CODE, '0'"));

  // 3. Shared RAW_EXPR: ALL_SHARED updates in place, SELF_ONLY splits out
  const dslFormula = makeDsl(
    [
      makeTarget('T_MAIN', [{ targetCol: 'CODE', mode: 'EXPR', expr: '$ctx._share_t_main_code' }]),
      makeTarget('T_EXT', [{ targetCol: 'CODE', mode: 'EXPR', expr: '$ctx._share_t_main_code' }]),
    ],
    {
      contextVars: [{ name: '_share_t_main_code', expr: "concat('A-', ID)" }],
    }
  );
  const fAll = applyFieldIntent(
    dslFormula,
    0,
    0,
    { kind: 'RAW_EXPR', expr: "concat('B-', ID)" },
    { sharedEditScope: 'ALL_SHARED' }
  );
  assert.equal(fAll.sharedFormulaUpdatedAll, true);
  assert.equal(dslFormula.contextVars[0].expr, "concat('B-', ID)");
  assert.equal(dslFormula.targets[0].fieldMappings[0].expr, '$ctx._share_t_main_code');

  const fSelf = applyFieldIntent(
    dslFormula,
    0,
    0,
    { kind: 'RAW_EXPR', expr: "concat('C-', ID)" },
    { sharedEditScope: 'SELF_ONLY' }
  );
  assert.equal(fSelf.splitFromSharedCtx, true);
  assert.equal(dslFormula.targets[0].fieldMappings[0].expr, "concat('C-', ID)");
  assert.equal(dslFormula.contextVars[0].expr, "concat('B-', ID)", 'Peer keeps B- formula');
  assert.equal(dslFormula.targets[1].fieldMappings[0].expr, '$ctx._share_t_main_code');
});

test('Lookup Reuse: discoverReusableLookups, classifyContextVars, buildDslCtxIndex & syncRouteGuardForTarget', () => {
  const dsl = makeDsl(
    [
      makeTarget(
        'T_ORDER',
        [
          { targetCol: 'ID', mode: 'EXPR', expr: '$ctx._pk_t_order' },
          { targetCol: 'TAG', mode: 'EXPR', expr: '$ctx._share_t_order_tag' },
          { targetCol: 'DEPT_NAME', mode: 'EXPR', expr: '$ctx._lkp_t_dept != nil ? $ctx._lkp_t_dept.DEPT_NAME : nil' },
          { targetCol: 'DEPT_CODE', mode: 'EXPR', expr: '$ctx._lkp_t_dept != nil ? $ctx._lkp_t_dept.DEPT_CODE : nil' },
          { targetCol: 'ROLE_NAME', mode: 'EXPR', expr: "dbLookup('T_ROLE', 'ID', ROLE_ID, 'ROLE_NAME')" },
          { targetCol: 'OLD_CUST', mode: 'EXPR', expr: '$ctx._src_old_cust != nil ? $ctx._src_old_cust.NAME : nil' },
          { targetCol: 'CUSTOM_OUT', mode: 'EXPR', expr: '$ctx.myCustom' },
        ],
        {
          routeCondition: "STATE == '1'",
          pkStrategy: { mode: 'EXPR', autoSyncSeq: false },
        }
      ),
    ],
    {
      contextVars: [
        { name: '_pk_t_order', expr: "isTruthy(STATE == '1') ? (tableSeq('ORD')) : nil" },
        { name: '_share_t_order_tag', expr: "concat('T-', ID)" },
        { name: '_lkp_t_dept', expr: 'DEPT_ID != nil ? targetRow("SELECT DEPT_NAME, DEPT_CODE FROM T_DEPT WHERE ID = ?", DEPT_ID) : nil' },
        { name: '_src_old_cust', expr: 'CUST_ID != nil ? sourceRow("SELECT NAME FROM OLD_CUST WHERE ID = ?", CUST_ID) : nil' },
        { name: 'myCustom', expr: 'trim(REMARK)' },
      ],
      idMappingOutput: {
        enabled: true,
        domain: 'MAP_ORDER',
        oldKeyExpr: 'OLD_ID',
        newKeyExpr: '$ctx._pk_t_order',
      },
    }
  );

  const ctxIdx = buildDslCtxIndex(dsl);

  // discoverReusableLookups: deduplicates _lkp_t_dept (2 cols -> 1 candidate) + includes standalone dbLookup T_ROLE
  const tgtReusables = discoverReusableLookups(dsl, 'TARGET_LOOKUP', undefined, undefined, ctxIdx);
  assert.equal(tgtReusables.length, 2);
  assert.deepEqual(
    tgtReusables.map((r) => r.table).sort(),
    ['T_DEPT', 'T_ROLE']
  );
  // Excluding standalone T_ROLE field (0, 4) leaves only T_DEPT
  const tgtReusablesExcl = discoverReusableLookups(dsl, 'TARGET_LOOKUP', 0, 4, ctxIdx);
  assert.deepEqual(
    tgtReusablesExcl.map((r) => r.table),
    ['T_DEPT']
  );

  // SOURCE_LOOKUP discovery returns OLD_CUST only
  const srcReusables = discoverReusableLookups(dsl, 'SOURCE_LOOKUP', undefined, undefined, ctxIdx);
  assert.equal(srcReusables.length, 1);
  assert.equal(srcReusables[0].table, 'OLD_CUST');
  assert.equal(srcReusables[0].ctxVarName, '_src_old_cust');

  // lookupSignature normalizes condition order & case
  const sig1 = lookupSignature('TARGET_LOOKUP', 't_dept', [
    { col: 'b', valType: 'CONST', val: '1' },
    { col: 'a', valType: 'SOURCE_COL', val: 'ID' },
  ]);
  const sig2 = lookupSignature('TARGET_LOOKUP', 'T_DEPT', [
    { col: 'A', valType: 'SOURCE_COL', val: 'ID' },
    { col: 'B', valType: 'CONST', val: '1' },
  ]);
  assert.equal(sig1, sig2);

  // classifyContextVars verifies all 5 categories & consumer tracking
  const classified = classifyContextVars(dsl, ctxIdx);
  assert.equal(classified.length, 5);
  assert.equal(classified[0].category, 'MANAGED_GEN');
  assert.ok(classified[0].summary.includes('分流守卫'));
  assert.ok(classified[0].consumers.includes('T_ORDER.ID'));
  assert.ok(classified[0].consumers.includes('跨任务对照(MAP_ORDER)'));

  assert.equal(classified[1].category, 'MANAGED_SHARED_FIELD');
  assert.equal(classified[2].category, 'MANAGED_TARGET_LOOKUP');
  assert.deepEqual(classified[2].consumers, ['T_ORDER.DEPT_NAME', 'T_ORDER.DEPT_CODE']);
  assert.equal(classified[3].category, 'MANAGED_SOURCE_LOOKUP');
  assert.equal(classified[4].category, 'CUSTOM');

  // syncRouteGuardForTarget: ignores unbalanced intermediate keystroke, then updates on balanced condition
  const skipped = syncRouteGuardForTarget(dsl, 0, "STATE == '2", "STATE == '1'");
  assert.equal(skipped, false);
  assert.equal(dsl.contextVars[0].expr, "isTruthy(STATE == '1') ? (tableSeq('ORD')) : nil");

  const synced = syncRouteGuardForTarget(dsl, 0, "STATE == '2'", "STATE == '1'");
  assert.equal(synced, true);
  assert.equal(dsl.contextVars[0].expr, "isTruthy(STATE == '2') ? (tableSeq('ORD')) : nil");

  // Clearing routeCondition removes the guard cleanly
  const cleared = syncRouteGuardForTarget(dsl, 0, '', "STATE == '2'");
  assert.equal(cleared, true);
  assert.equal(dsl.contextVars[0].expr, "tableSeq('ORD')");
});

test('DryRunDrawer: lookupDiagnostics L1/L2 subset hit-rate (zero double-counting) & preloaded table deduplication', () => {
  // 1. Pure L1 in-memory preload (no L2 off-heap)
  const htmlL1 = renderDryRunDiagnosticsHtml([
    {
      side: 'TARGET',
      totalRequests: 100,
      cacheHits: 0,
      preloadHits: 100,
      offHeapPreloadHits: 0,
      batchSqlCount: 0,
      batchPrefetchedKeys: 0,
      pointSqlCount: 0,
      preloadedTables: ['DIM_DEPT'],
      offHeapPreloadedTables: [],
      avgQueryMs: 0.4,
      maxQueryMs: 1.2,
      totalQueryMs: 40,
      slowQueryCount: 0,
      errorCount: 0,
      warnings: [],
    },
  ]);
  assert.ok(htmlL1.includes('查表性能诊断'));
  assert.ok(htmlL1.includes('查新库'));
  assert.ok(htmlL1.includes('>全量预热<'), 'Pure L1 should render 全量预热 pill');
  assert.ok(!htmlL1.includes('>内存预热<'), 'Pure L1 should not render 内存预热 pill');
  assert.ok(!htmlL1.includes('>堆外预热 (MapDB)<'), 'Pure L1 should not render MapDB pill');
  assert.ok(htmlL1.includes('>100%<'));
  assert.ok(htmlL1.includes('已预热小表：'));
  assert.ok(!htmlL1.includes('堆外预热表 (MapDB)：'));
  assert.equal(htmlL1.split('DIM_DEPT').length - 1, 1);

  // 2. Pure L2 off-heap MapDB preload (subset semantics: offHeapPreloadHits === preloadHits,
  //    offHeapPreloadedTables is subset of preloadedTables) -> NO double-count, NO duplicate table chip!
  const htmlL2Pure = renderDryRunDiagnosticsHtml([
    {
      side: 'TARGET',
      totalRequests: 100,
      cacheHits: 0,
      preloadHits: 40,
      offHeapPreloadHits: 40,
      batchSqlCount: 1,
      batchPrefetchedKeys: 60,
      pointSqlCount: 0,
      preloadedTables: ['DIM_BIG'],
      offHeapPreloadedTables: ['DIM_BIG'],
      avgQueryMs: 2,
      maxQueryMs: 5,
      totalQueryMs: 20,
      slowQueryCount: 0,
      errorCount: 0,
      warnings: [],
    },
  ]);
  assert.ok(htmlL2Pure.includes('>40%<'), 'Subset hit rate must be 40%, NOT double-counted 80%');
  assert.ok(!htmlL2Pure.includes('>80%<'), 'Must never double-count preloadHits + offHeapPreloadHits');
  assert.ok(htmlL2Pure.includes('>堆外预热 (MapDB)<'));
  assert.ok(!htmlL2Pure.includes('>内存预热<'), 'When all preload hits are L2, do not render 内存预热 pill');
  assert.ok(!htmlL2Pure.includes('>全量预热<'), 'When all preload hits are L2, do not render 全量预热 pill');
  assert.ok(htmlL2Pure.includes('批量预取 IN'));
  assert.ok(!htmlL2Pure.includes('已预热小表：'), 'Deduplicated in-memory table list is empty');
  assert.ok(htmlL2Pure.includes('堆外预热表 (MapDB)：'));
  assert.equal(htmlL2Pure.split('DIM_BIG').length - 1, 1, 'DIM_BIG must appear once, never duplicated');

  // 3. Combined L1 + L2 + cache hits + case-insensitive table deduplication
  //    totalRequests=200, cacheHits=20, preloadHits=140 (includes 90 off-heap) -> totalHits=160 -> 80%
  //    If double-counted: 20 + 140 + 90 = 250 -> wrongly clamped to 100%!
  const htmlCombined = renderDryRunDiagnosticsHtml([
    {
      side: 'TARGET',
      totalRequests: 200,
      cacheHits: 20,
      preloadHits: 140,
      offHeapPreloadHits: 90,
      batchSqlCount: 2,
      batchPrefetchedKeys: 40,
      pointSqlCount: 0,
      preloadedTables: ['DIM_SMALL', 'dim_big'],
      offHeapPreloadedTables: ['DIM_BIG'],
      avgQueryMs: 1.5,
      maxQueryMs: 4,
      totalQueryMs: 15,
      slowQueryCount: 0,
      errorCount: 0,
      warnings: [],
    },
  ]);
  assert.ok(htmlCombined.includes('>80%<'), 'Combined L1+L2+cache hit rate must be 80% (not 100%)');
  assert.ok(!htmlCombined.includes('>100%<'), 'Must not double-count offHeapPreloadHits into 100%');
  assert.ok(htmlCombined.includes('>内存预热<'), 'Combined mode renders 内存预热 pill');
  assert.ok(!htmlCombined.includes('>全量预热<'), 'Combined mode uses 内存预热 instead of 全量预热');
  assert.ok(htmlCombined.includes('>堆外预热 (MapDB)<'));
  assert.ok(htmlCombined.includes('批量预取 IN'));
  assert.ok(htmlCombined.includes('已预热小表：'));
  assert.ok(htmlCombined.includes('堆外预热表 (MapDB)：'));
  assert.equal(htmlCombined.split('DIM_SMALL').length - 1, 1);
  assert.equal(htmlCombined.split('DIM_BIG').length - 1, 1);
  assert.equal(htmlCombined.split('dim_big').length - 1, 0, 'Case-insensitive dedup strips lowercase dim_big from L1 row');
  assert.ok(
    htmlCombined.includes('预热命中: 140（含堆外 MapDB 命中 90）'),
    'Tooltip clearly breaks down subset L2 hits inside total preload hits'
  );

  // 4. Defensive guard when offHeapPreloadHits > preloadHits & decimal hit rate & SOURCE warnings
  const htmlEdge = renderDryRunDiagnosticsHtml([
    {
      side: 'SOURCE',
      totalRequests: 3,
      cacheHits: 0,
      preloadHits: 0,
      offHeapPreloadHits: 2,
      batchSqlCount: 0,
      batchPrefetchedKeys: 0,
      pointSqlCount: 1,
      preloadedTables: [],
      offHeapPreloadedTables: ['OLD_BIG'],
      avgQueryMs: 120,
      maxQueryMs: 120,
      totalQueryMs: 120,
      slowQueryCount: 1,
      errorCount: 0,
      warnings: [],
    },
  ]);
  assert.ok(htmlEdge.includes('查老库'));
  assert.ok(htmlEdge.includes('>66.7%<'), 'Decimal hit rate uses 1 decimal place & Math.max(preloadHits, offHeapHits)');
  assert.ok(htmlEdge.includes('慢查询 1'));
  assert.ok(htmlEdge.includes('[查老库] 检测到 1 次慢查询'));
  assert.equal(htmlEdge.split('OLD_BIG').length - 1, 1);

  // 5. Inactive diagnostics (totalRequests === 0) hides the section cleanly
  const htmlZero = renderDryRunDiagnosticsHtml([
    {
      side: 'TARGET',
      totalRequests: 0,
      cacheHits: 0,
      preloadHits: 0,
      batchSqlCount: 0,
      batchPrefetchedKeys: 0,
      pointSqlCount: 0,
      preloadedTables: [],
      avgQueryMs: 0,
      maxQueryMs: 0,
      totalQueryMs: 0,
      slowQueryCount: 0,
      errorCount: 0,
      warnings: [],
    },
  ]);
  assert.ok(!htmlZero.includes('查表性能诊断'));
});

test('PARENT_PK decode enriches parent metadata from IdMapProviderVo list', () => {
  const providers: IdMapProviderVo[] = [
    {
      jobId: 'job-1',
      jobCode: 'JOB_ORDER',
      jobName: '主订单迁移',
      enabled: 1,
      sourcePkCols: ['ID'],
      targetTables: ['T_ORDER'],
      primaryTargetTable: 'T_ORDER',
      idMappingEnabled: true,
      domain: 'MAP_ORDER',
      canAutoEnable: true,
    },
  ];
  const dsl = makeDsl([
    makeTarget('T_ORDER_ITEM', [
      {
        targetCol: 'ORDER_ID',
        mode: 'EXPR',
        expr: "coalesce(idLookup('MAP_ORDER', trim(OLD_ORD_ID)), -1)",
      },
    ]),
  ]);

  const dec = decodeFieldIntent(dsl, 0, 0, dsl.targets[0].fieldMappings[0], providers);
  assert.equal(dec.kind, 'PARENT_PK');
  assert.equal(dec.domain, 'MAP_ORDER');
  assert.equal(dec.localCol, 'OLD_ORD_ID');
  assert.equal(dec.trimKey, true);
  assert.equal(dec.defaultVal, '-1');
  assert.equal(dec.defaultValIsNumeric, true);
  assert.equal(dec.parentJobId, 'job-1');
  assert.equal(dec.parentJobCode, 'JOB_ORDER');
  assert.equal(dec.parentJobName, '主订单迁移');
  assert.equal(dec.parentTargetTable, 'T_ORDER');
});

// ===========================================================================
// 4. Exhaustive Stress & Regression Tests (All 6+1 ID Gen Types, Payload Cleanliness,
//    1:3 Split + Route Conditions, 4-Column Composite Lookup, Row-Explode + Lookup,
//    Empty-EXPR -> Lookup Instant Validation Clear, DryRun Mixed/Zero-Hit Diagnostics)
// ===========================================================================

test('All 7 ID_GEN variants (TABLE_SEQ, SEQ_NEXT, SNOWFLAKE, UUID7_32, UUID7, UUID32, UUID) round-trip & detach cleanly', () => {
  const variants: Array<{
    intent: Extract<SourceIntent, { kind: 'ID_GEN' }>;
    expectedDirectExpr: string;
  }> = [
    {
      intent: { kind: 'ID_GEN', genType: 'TABLE_SEQ', seqCode: 'ORD_SEQ', padWidth: 8, exposeForChildren: false },
      expectedDirectExpr: "tableSeq('ORD_SEQ', 8)",
    },
    {
      intent: { kind: 'ID_GEN', genType: 'TABLE_SEQ', seqCode: 'ORD_SEQ', exposeForChildren: false },
      expectedDirectExpr: "tableSeq('ORD_SEQ')",
    },
    {
      intent: { kind: 'ID_GEN', genType: 'SEQ_NEXT', seqTargetTable: 'T_ORDER', exposeForChildren: false },
      expectedDirectExpr: "seqNext('T_ORDER')",
    },
    {
      intent: { kind: 'ID_GEN', genType: 'SNOWFLAKE', exposeForChildren: false },
      expectedDirectExpr: 'snowflake()',
    },
    {
      intent: { kind: 'ID_GEN', genType: 'UUID7_32', exposeForChildren: false },
      expectedDirectExpr: 'uuid7_32()',
    },
    {
      intent: { kind: 'ID_GEN', genType: 'UUID7', exposeForChildren: false },
      expectedDirectExpr: 'uuid7()',
    },
    {
      intent: { kind: 'ID_GEN', genType: 'UUID32', exposeForChildren: false },
      expectedDirectExpr: 'uuid32()',
    },
    {
      intent: { kind: 'ID_GEN', genType: 'UUID', exposeForChildren: false },
      expectedDirectExpr: 'uuid()',
    },
  ];

  for (const v of variants) {
    const dsl = makeDsl([
      makeTarget('T_ORDER', [
        { targetCol: 'ID', mode: 'DICT', sourceCol: 'OLD_ID', dictCode: 'STALE_DICT', transforms: ['TRIM'] },
      ]),
    ]);

    // Direct mode
    applyFieldIntent(dsl, 0, 0, v.intent, { isTargetPkCol: true });
    const fm = dsl.targets[0].fieldMappings[0];
    assert.equal(fm.mode, 'EXPR');
    assert.equal(fm.expr, v.expectedDirectExpr);
    assert.equal(fm.dictCode, undefined, `${v.intent.genType}: clears stale dictCode`);
    assert.equal(dsl.targets[0].pkStrategy.mode, 'EXPR');

    const dec = decodeFieldIntent(dsl, 0, 0, fm);
    assert.equal(dec.kind, 'ID_GEN');
    assert.equal(dec.genType, v.intent.genType);
    assert.equal(dec.seqCode, v.intent.seqCode);
    assert.equal(dec.padWidth, v.intent.padWidth);
    assert.equal(dec.seqTargetTable, v.intent.seqTargetTable);
    assert.equal(dec.exposeForChildren, false);

    // Expose for children -> hoists to $ctx._pk_t_order + enables idMappingOutput
    applyFieldIntent(
      dsl,
      0,
      0,
      { ...v.intent, exposeForChildren: true, oldKeyCol: 'OLD_ID', trimOldKey: true, domain: 'MAP_ORD' },
      { isTargetPkCol: true }
    );
    assert.equal(fm.expr, '$ctx._pk_t_order');
    assert.equal(dsl.contextVars.length, 1);
    assert.equal(dsl.contextVars[0].expr, v.expectedDirectExpr);
    assert.equal(dsl.idMappingOutput?.enabled, true);

    // Detach to CONST -> clears expr, transforms, GCs _pk_t_order & disables idMappingOutput
    const detachRes = detachFieldFromRichIntent(dsl, 0, 0, 'CONST');
    assert.equal(detachRes.detachedFromRichIntent, true);
    assert.equal(detachRes.gcClearedCtxVar, '_pk_t_order');
    assert.equal(detachRes.disabledIdMappingOutput, true);
    assert.equal(fm.mode, 'CONST');
    assert.equal(fm.expr, undefined);
    assert.deepEqual(fm.transforms, []);
    assert.equal(dsl.contextVars.length, 0);
    assert.equal(dsl.idMappingOutput?.enabled, false);
  }
});

test('Payload Cleanliness: applyFieldIntent CONST clears hidden transforms & dictCode; DICT -> DIRECT preserves dictCode', () => {
  // 1. DICT row with transforms -> apply CONST via SmartSourcePicker
  const dsl = makeDsl([
    makeTarget('T_ORDER', [
      {
        targetCol: 'STATUS',
        mode: 'DICT',
        sourceCol: 'OLD_STATUS',
        dictCode: 'DICT_STATUS',
        transforms: ['TRIM', 'UPPER'],
      },
    ]),
  ]);

  // Changing sourceCol while in DICT keeps DICT mode & dictCode
  applyFieldIntent(dsl, 0, 0, { kind: 'DIRECT', sourceCol: 'NEW_OLD_STATUS' });
  assert.equal(dsl.targets[0].fieldMappings[0].mode, 'DICT');
  assert.equal(dsl.targets[0].fieldMappings[0].sourceCol, 'NEW_OLD_STATUS');
  assert.equal(dsl.targets[0].fieldMappings[0].dictCode, 'DICT_STATUS');

  // Switching to CONST via applyFieldIntent MUST clear transforms & dictCode & sourceCol & expr
  applyFieldIntent(dsl, 0, 0, { kind: 'CONST', constVal: '1' });
  const fm = dsl.targets[0].fieldMappings[0];
  assert.equal(fm.mode, 'CONST');
  assert.equal(fm.constVal, '1');
  assert.deepEqual(fm.transforms, [], 'CONST mode must clear hidden transforms');
  assert.equal(fm.dictCode, undefined, 'CONST mode must clear stale dictCode');
  assert.equal(fm.sourceCol, undefined);
  assert.equal(fm.expr, undefined);

  // Switching from DICT to TARGET_LOOKUP / SOURCE_LOOKUP / RAW_EXPR / PARENT_PK clears dictCode
  const intentsToCheck: SourceIntent[] = [
    {
      kind: 'TARGET_LOOKUP',
      table: 'T_DEPT',
      conditions: [{ col: 'ID', valType: 'SOURCE_COL', val: 'DEPT_ID' }],
      returnCol: 'NAME',
    },
    {
      kind: 'SOURCE_LOOKUP',
      table: 'OLD_DEPT',
      conditions: [{ col: 'ID', valType: 'SOURCE_COL', val: 'DEPT_ID' }],
      returnCol: 'NAME',
    },
    { kind: 'PARENT_PK', domain: 'MAP_CUST', localCol: 'CUST_ID', trimKey: false },
    { kind: 'RAW_EXPR', expr: 'upper(CODE)' },
  ];
  for (const nextIntent of intentsToCheck) {
    const d = makeDsl([
      makeTarget('T_ORDER', [
        { targetCol: 'COL', mode: 'DICT', sourceCol: 'SRC', dictCode: 'GHOST_DICT' },
      ]),
    ]);
    applyFieldIntent(d, 0, 0, nextIntent);
    assert.equal(
      d.targets[0].fieldMappings[0].dictCode,
      undefined,
      `${nextIntent.kind} must clear stale dictCode`
    );
  }
});

test('1:3 Split Stress: shared _pk_*, _lkp_*, _src_* across 3 targets, SELF_ONLY returnCol reuse, detaching & target removal', () => {
  const dsl = makeDsl([
    makeTarget(
      'T_MAIN',
      [
        { targetCol: 'ID', mode: 'DIRECT' },
        { targetCol: 'DEPT_NAME', mode: 'DIRECT' },
        { targetCol: 'OLD_RATE', mode: 'DIRECT' },
      ],
      { routeCondition: "BIZ == 'A'" }
    ),
    makeTarget(
      'T_DETAIL',
      [
        { targetCol: 'MAIN_ID', mode: 'DIRECT' },
        { targetCol: 'DEPT_CODE', mode: 'DIRECT' },
        { targetCol: 'OLD_CCY', mode: 'DIRECT' },
      ],
      { routeCondition: "BIZ == 'B'" }
    ),
    makeTarget(
      'T_AUDIT',
      [
        { targetCol: 'REF_ID', mode: 'DIRECT' },
        { targetCol: 'DEPT_MGR', mode: 'DIRECT' },
      ],
      { routeCondition: "BIZ == 'C'" }
    ),
  ]);

  // 1. T_MAIN generates PK (tableSeq + exposeForChildren) -> guarded by BIZ == 'A'
  applyFieldIntent(
    dsl,
    0,
    0,
    { kind: 'ID_GEN', genType: 'TABLE_SEQ', seqCode: 'MAIN', exposeForChildren: true, oldKeyCol: 'OLD_ID', domain: 'MAP_MAIN' },
    { isTargetPkCol: true }
  );
  // T_DETAIL & T_AUDIT share T_MAIN's PK -> union guard across A || B || C
  applyFieldIntent(dsl, 1, 0, { kind: 'SHARED_SPLIT_PK', ctxVarName: '_pk_t_main' });
  applyFieldIntent(dsl, 2, 0, { kind: 'SHARED_SPLIT_PK', ctxVarName: '_pk_t_main' });
  const pkVar = dsl.contextVars.find((c) => c.name === '_pk_t_main');
  assert.ok(pkVar);
  assert.equal(pkVar.expr, "isTruthy((BIZ == 'A') || (BIZ == 'B') || (BIZ == 'C')) ? (tableSeq('MAIN')) : nil");

  // 2. Shared TARGET_LOOKUP across all 3 targets (T_DEPT)
  const deptConds = [{ col: 'ID', valType: 'SOURCE_COL' as const, val: 'DEPT_ID' }];
  applyFieldIntent(dsl, 0, 1, { kind: 'TARGET_LOOKUP', table: 'T_DEPT', conditions: deptConds, returnCol: 'DEPT_NAME' });
  applyFieldIntent(dsl, 1, 1, { kind: 'TARGET_LOOKUP', table: 'T_DEPT', conditions: deptConds, returnCol: 'DEPT_CODE' });
  applyFieldIntent(dsl, 2, 1, { kind: 'TARGET_LOOKUP', table: 'T_DEPT', conditions: deptConds, returnCol: 'MGR' });
  assert.ok(dsl.contextVars.some((c) => c.name === '_lkp_t_dept'));

  // 3. Shared SOURCE_LOOKUP across T_MAIN and T_DETAIL (OLD_FX)
  const fxConds = [{ col: 'CCY', valType: 'SOURCE_COL' as const, val: 'CURRENCY' }];
  applyFieldIntent(dsl, 0, 2, { kind: 'SOURCE_LOOKUP', table: 'OLD_FX', conditions: fxConds, returnCol: 'RATE' });
  applyFieldIntent(dsl, 1, 2, { kind: 'SOURCE_LOOKUP', table: 'OLD_FX', conditions: fxConds, returnCol: 'CCY_NAME' });
  assert.ok(dsl.contextVars.some((c) => c.name === '_src_old_fx'));

  // 4. SELF_ONLY editing ONLY returnCol on shared _lkp_t_dept merges back cleanly (no misleading splitFromSharedCtx)
  const sameCondEdit = applyFieldIntent(
    dsl,
    2,
    1,
    { kind: 'TARGET_LOOKUP', table: 'T_DEPT', conditions: deptConds, returnCol: 'MGR_PHONE' },
    { sharedEditScope: 'SELF_ONLY' }
  );
  assert.equal(sameCondEdit.mergedIntoCtxVar, '_lkp_t_dept');
  assert.equal(sameCondEdit.splitFromSharedCtx, undefined, 'Re-merging into same $ctx must not claim split');

  // 5. Delete target T_AUDIT (index 2) -> union guard shrinks to A || B; _lkp_t_dept preserved for T_MAIN & T_DETAIL
  dsl.targets.splice(2, 1);
  cleanupManagedContextVarsAfterTargetRemoval(dsl);
  assert.equal(
    dsl.contextVars.find((c) => c.name === '_pk_t_main')?.expr,
    "isTruthy((BIZ == 'A') || (BIZ == 'B')) ? (tableSeq('MAIN')) : nil"
  );
  assert.ok(dsl.contextVars.some((c) => c.name === '_lkp_t_dept'));

  // 6. Delete T_DETAIL (index 1) -> union guard shrinks to A; _src_old_fx preserved for T_MAIN
  dsl.targets.splice(1, 1);
  cleanupManagedContextVarsAfterTargetRemoval(dsl);
  assert.equal(
    dsl.contextVars.find((c) => c.name === '_pk_t_main')?.expr,
    "isTruthy(BIZ == 'A') ? (tableSeq('MAIN')) : nil"
  );
  assert.ok(dsl.contextVars.some((c) => c.name === '_src_old_fx'));

  // 7. Detach all 3 fields on last remaining target T_MAIN -> ALL managed $ctx GCed & idMappingOutput disabled
  detachFieldFromRichIntent(dsl, 0, 0, 'DIRECT');
  detachFieldFromRichIntent(dsl, 0, 1, 'DIRECT');
  detachFieldFromRichIntent(dsl, 0, 2, 'DIRECT');
  assert.deepEqual(dsl.contextVars, [], 'All managed $ctx vars cleaned up when last consumer detaches');
  assert.equal(dsl.idMappingOutput?.enabled, false);
});

test('Composite 4-column lookup (2 source + 2 const + orderBy + fallback) reuse & sibling switch-out', () => {
  const dsl = makeDsl([
    makeTarget('T_ORDER', [
      { targetCol: 'DIM_NAME', mode: 'DIRECT' },
      { targetCol: 'DIM_LEVEL', mode: 'DIRECT' },
    ]),
  ]);

  const compositeConds = [
    { col: 'ORG_ID', valType: 'SOURCE_COL' as const, val: 't0.ORG_ID' },
    { col: 'BIZ_CODE', valType: 'SOURCE_COL' as const, val: 't0.BIZ_CODE' },
    { col: 'DEL_FLAG', valType: 'CONST' as const, val: '0' },
    { col: 'TENANT', valType: 'CONST' as const, val: 'T01' },
  ];

  // Field 0 creates _lkp_t_dim (4 conditions + orderBy)
  const out0 = applyFieldIntent(
    dsl,
    0,
    0,
    {
      kind: 'TARGET_LOOKUP',
      table: 'T_DIM',
      conditions: compositeConds,
      orderByCol: 'EFF_DATE',
      orderDir: 'DESC',
      returnCol: 'DIM_NAME',
      defaultVal: '未匹配',
    },
    { targetSchema: 'NEW_SCH' }
  );
  assert.equal(out0.mergedIntoCtxVar, '_lkp_t_dim');
  assert.equal(dsl.contextVars.length, 1);

  // Field 1 with same 4 conditions (in different order!) auto-merges into _lkp_t_dim
  const out1 = applyFieldIntent(
    dsl,
    0,
    1,
    {
      kind: 'TARGET_LOOKUP',
      table: 'T_DIM',
      conditions: [compositeConds[3], compositeConds[1], compositeConds[2], compositeConds[0]],
      orderByCol: 'EFF_DATE',
      orderDir: 'DESC',
      returnCol: 'DIM_LEVEL',
      defaultVal: '0',
      defaultValIsNumeric: true,
    },
    { targetSchema: 'NEW_SCH' }
  );
  assert.equal(out1.mergedIntoCtxVar, '_lkp_t_dim');
  assert.equal(dsl.contextVars.length, 1);
  assert.ok(dsl.contextVars[0].expr.includes('SELECT DIM_NAME, DIM_LEVEL FROM NEW_SCH.T_DIM'));

  // Decode both fields back with full fidelity
  const dec0 = decodeFieldIntent(dsl, 0, 0, dsl.targets[0].fieldMappings[0]);
  assert.equal(dec0.kind, 'TARGET_LOOKUP');
  assert.equal(dec0.conditions.length, 4);
  assert.equal(dec0.orderByCol, 'EFF_DATE');
  assert.equal(dec0.orderDir, 'DESC');
  assert.equal(dec0.defaultVal, '未匹配');
  assert.equal(dec0.sharedPeerCount, 1);

  const dec1 = decodeFieldIntent(dsl, 0, 1, dsl.targets[0].fieldMappings[1]);
  assert.equal(dec1.kind, 'TARGET_LOOKUP');
  assert.equal(dec1.defaultVal, '0');
  assert.equal(dec1.defaultValIsNumeric, true);

  // Switch Field 0 out to DIRECT -> Field 1 remains intact on _lkp_t_dim
  const det0 = detachFieldFromRichIntent(dsl, 0, 0, 'DIRECT');
  assert.equal(det0.detachedFromRichIntent, true);
  assert.equal(det0.gcClearedCtxVar, undefined);
  assert.equal(dsl.contextVars.length, 1);
  const dec1After = decodeFieldIntent(dsl, 0, 1, dsl.targets[0].fieldMappings[1]);
  assert.equal(dec1After.kind, 'TARGET_LOOKUP');
  assert.equal(dec1After.sharedPeerCount, 0);
  assert.equal(dec1After.returnCol, 'DIM_LEVEL');
});

test('Row-explode with UUIDv7 PK + TARGET_LOOKUP + SOURCE_LOOKUP validates cleanly & excludes exploded target from split sharing', () => {
  const dsl = makeDsl([
    makeTarget(
      'T_MAIN',
      [{ targetCol: 'ID', mode: 'EXPR', expr: 'uuid7_32()' }],
      { pkStrategy: { mode: 'EXPR', autoSyncSeq: false } }
    ),
    makeTarget(
      'T_EXPLODE_ITEMS',
      [
        { targetCol: 'ID', mode: 'DIRECT' },
        { targetCol: 'TAG_VAL', mode: 'EXPR', expr: 'tagItem' },
        { targetCol: 'DEPT_NAME', mode: 'DIRECT' },
        { targetCol: 'OLD_LABEL', mode: 'DIRECT' },
      ],
      {
        pkStrategy: { mode: 'EXPR', autoSyncSeq: false },
        rowExplode: {
          enabled: true,
          mode: 'SPLIT_STR',
          sourceCols: ['TAGS'],
          delimiter: ',',
          itemAlias: 'tagItem',
          skipEmpty: true,
        },
      }
    ),
  ]);

  // Apply uuid7_32() PK (even with exposeForChildren: true -> must NOT hoist!), TARGET_LOOKUP, SOURCE_LOOKUP
  applyFieldIntent(dsl, 1, 0, { kind: 'ID_GEN', genType: 'UUID7_32', exposeForChildren: true }, { isTargetPkCol: true });
  applyFieldIntent(dsl, 1, 2, {
    kind: 'TARGET_LOOKUP',
    table: 'T_DEPT',
    conditions: [
      { col: 'ID', valType: 'SOURCE_COL', val: 'DEPT_ID' },
      { col: 'STATUS', valType: 'CONST', val: '1' },
    ],
    returnCol: 'DEPT_NAME',
  });
  applyFieldIntent(dsl, 1, 3, {
    kind: 'SOURCE_LOOKUP',
    table: 'OLD_DICT',
    conditions: [{ col: 'CODE', valType: 'SOURCE_COL', val: 'TYPE_CODE' }],
    returnCol: 'LABEL',
  });

  assert.equal(dsl.targets[1].fieldMappings[0].expr, 'uuid7_32()');
  assert.equal(dsl.idMappingOutput, undefined);

  // Exploded target must be excluded as a share source for T_MAIN
  const discovery = discoverShareableSplitFields(dsl, 0, 0);
  assert.equal(discovery.candidates.length, 0);
  assert.equal(discovery.excludedExplodeTables.length, 1);
  assert.equal(discovery.excludedExplodeTables[0].table, 'T_EXPLODE_ITEMS');

  // Full validator run -> 0 errors, 0 warnings!
  const valRes = validateMappingDsl({
    dsl,
    srcColumns: [
      { name: 'OLD_ID', canonicalType: 'STRING', nativeType: 'VARCHAR2', length: 32 },
      { name: 'TAGS', canonicalType: 'STRING', nativeType: 'VARCHAR2', length: 200 },
      { name: 'DEPT_ID', canonicalType: 'STRING', nativeType: 'VARCHAR2', length: 32 },
      { name: 'TYPE_CODE', canonicalType: 'STRING', nativeType: 'VARCHAR2', length: 32 },
    ],
    targetColsMap: {
      T_MAIN: [makeColMeta('ID', { primaryKey: true, nullable: false, length: 36 })],
      T_EXPLODE_ITEMS: [
        makeColMeta('ID', { primaryKey: true, nullable: false, length: 36 }),
        makeColMeta('TAG_VAL', { nullable: false, length: 64 }),
        makeColMeta('DEPT_NAME', { nullable: true, length: 64 }),
        makeColMeta('OLD_LABEL', { nullable: true, length: 64 }),
      ],
    },
    unionTableColsMap: {},
    tgtTables: [
      { schema: 'PUBLIC', tableName: 'T_MAIN' },
      { schema: 'PUBLIC', tableName: 'T_EXPLODE_ITEMS' },
    ],
    dicts: [],
  });
  assert.deepEqual(valRes.errors, []);
  assert.deepEqual(valRes.warnings, []);
});

test('Regression: Empty EXPR validation error (FIELD_EXPR_EMPTY) clears immediately on applying lookup / mode switch', () => {
  const srcColumns = [
    { name: 'OLD_DEPT_ID', canonicalType: 'STRING', nativeType: 'VARCHAR2', length: 32 },
  ];
  const targetColsMap: Record<string, ColumnMeta[]> = {
    T_ORDER: [makeColMeta('DEPT_NAME', { nullable: true, length: 64 })],
  };
  const tgtTables = [{ schema: 'PUBLIC', tableName: 'T_ORDER' }];

  const dsl = makeDsl([
    makeTarget('T_ORDER', [{ targetCol: 'DEPT_NAME', mode: 'EXPR', expr: '' }]),
  ]);

  const before = validateMappingDsl({
    dsl,
    srcColumns,
    targetColsMap,
    unionTableColsMap: {},
    tgtTables,
    dicts: [],
  });
  assert.ok(
    before.errors.some((e) => e.code === 'FIELD_EXPR_EMPTY'),
    'Empty EXPR must produce FIELD_EXPR_EMPTY'
  );

  // Apply TARGET_LOOKUP -> immediately clears FIELD_EXPR_EMPTY (0 errors)
  applyFieldIntent(dsl, 0, 0, {
    kind: 'TARGET_LOOKUP',
    table: 'T_DEPT',
    conditions: [{ col: 'ID', valType: 'SOURCE_COL', val: 'OLD_DEPT_ID' }],
    returnCol: 'DEPT_NAME',
  });
  const afterLookup = validateMappingDsl({
    dsl,
    srcColumns,
    targetColsMap,
    unionTableColsMap: {},
    tgtTables,
    dicts: [],
  });
  assert.deepEqual(afterLookup.errors, [], 'Applying lookup must immediately resolve FIELD_EXPR_EMPTY');

  // Switch back to empty EXPR -> FIELD_EXPR_EMPTY appears again; switch to CONST -> clears immediately
  detachFieldFromRichIntent(dsl, 0, 0, 'EXPR');
  const afterEmpty = validateMappingDsl({
    dsl,
    srcColumns,
    targetColsMap,
    unionTableColsMap: {},
    tgtTables,
    dicts: [],
  });
  assert.ok(afterEmpty.errors.some((e) => e.code === 'FIELD_EXPR_EMPTY'));

  detachFieldFromRichIntent(dsl, 0, 0, 'CONST');
  const afterConst = validateMappingDsl({
    dsl,
    srcColumns,
    targetColsMap,
    unionTableColsMap: {},
    tgtTables,
    dicts: [],
  });
  assert.deepEqual(afterConst.errors, []);
});

test('DryRunDrawer: 0-hit point queries, chunk batch IN, mixed SOURCE+TARGET diagnostics & null-safe tooltips', () => {
  // 1. 0 hits (pure point queries)
  const htmlZeroHits = renderDryRunDiagnosticsHtml([
    {
      side: 'TARGET',
      totalRequests: 5,
      cacheHits: 0,
      preloadHits: 0,
      offHeapPreloadHits: 0,
      batchSqlCount: 0,
      batchPrefetchedKeys: 0,
      pointSqlCount: 5,
      preloadedTables: [],
      offHeapPreloadedTables: [],
      avgQueryMs: 3.2,
      maxQueryMs: 6.5,
      totalQueryMs: 16,
      slowQueryCount: 0,
      errorCount: 0,
      warnings: [],
    },
  ]);
  assert.ok(htmlZeroHits.includes('>0%<'));
  assert.ok(htmlZeroHits.includes('单点查询'));
  assert.ok(htmlZeroHits.includes('实际查库'));

  // 2. Mixed SOURCE (chunk batch IN) + TARGET (L1 + L2 off-heap)
  const htmlMixed = renderDryRunDiagnosticsHtml([
    {
      side: 'SOURCE',
      totalRequests: 150,
      cacheHits: 120,
      preloadHits: 0,
      offHeapPreloadHits: 0,
      batchSqlCount: 3,
      batchPrefetchedKeys: 150,
      pointSqlCount: 0,
      preloadedTables: [],
      offHeapPreloadedTables: [],
      avgQueryMs: 8.4,
      maxQueryMs: 14,
      totalQueryMs: 25,
      slowQueryCount: 0,
      errorCount: 0,
      warnings: [],
    },
    {
      side: 'TARGET',
      totalRequests: 100,
      cacheHits: 10,
      preloadHits: 70,
      offHeapPreloadHits: 50,
      batchSqlCount: 1,
      batchPrefetchedKeys: 20,
      pointSqlCount: 0,
      preloadedTables: ['T_SMALL', 'T_BIG'],
      offHeapPreloadedTables: ['T_BIG'],
      avgQueryMs: 1.1,
      maxQueryMs: 3.0,
      totalQueryMs: 11,
      slowQueryCount: 0,
      errorCount: 1,
      warnings: [],
    },
  ]);
  assert.ok(htmlMixed.includes('查老库'));
  assert.ok(htmlMixed.includes('查新库'));
  assert.ok(htmlMixed.includes('批量预取 IN'));
  assert.ok(htmlMixed.includes('堆外预热 (MapDB)'));
  assert.ok(htmlMixed.includes('>80%<'));
  assert.ok(htmlMixed.includes('异常 1'));
  assert.ok(htmlMixed.includes('[查新库] 查表失败 1 次'));
  const extractDiagSlice = (html: string) => {
    const start = html.indexOf('查表性能诊断');
    const end = html.indexOf('生成的老库查询 SQL');
    assert.ok(start >= 0 && end > start, 'Diagnostics section must be present');
    return html.slice(start, end);
  };
  const mixedDiagSlice = extractDiagSlice(htmlMixed);
  assert.ok(!mixedDiagSlice.includes('undefined'), 'Diagnostics HTML/tooltips must never contain literal undefined');
  assert.ok(!mixedDiagSlice.includes('NaN'), 'Diagnostics HTML/tooltips must never contain NaN');

  // 3. Partial legacy payload with undefined optional fields -> zero NaN / undefined
  const htmlPartial = renderDryRunDiagnosticsHtml([
    {
      side: 'TARGET',
      totalRequests: 10,
      cacheHits: undefined as unknown as number,
      preloadHits: undefined as unknown as number,
      batchSqlCount: undefined as unknown as number,
      batchPrefetchedKeys: undefined as unknown as number,
      pointSqlCount: 2,
      preloadedTables: [],
      avgQueryMs: undefined as unknown as number,
      maxQueryMs: undefined as unknown as number,
      totalQueryMs: undefined as unknown as number,
      slowQueryCount: 0,
      errorCount: 0,
      warnings: [],
    },
  ]);
  const partialDiagSlice = extractDiagSlice(htmlPartial);
  assert.ok(partialDiagSlice.includes('>0%<'));
  assert.ok(partialDiagSlice.includes('批量 IN SQL: 0 次（预取 0 个键）· 单点 SQL: 2 次 · 缓存命中: 0'));
  assert.ok(!partialDiagSlice.includes('NaN'));
  assert.ok(!partialDiagSlice.includes('undefined'));
});
