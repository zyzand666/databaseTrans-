import assert from 'node:assert/strict';
import test from 'node:test';
import { inferFlashFillRulesV2, selectDiverseSampleRows } from '../src/components/editor/flashFillEngine.ts';
import type { FieldMappingSpec } from '../src/types/migrator.ts';

function makeFm(sourceCol: string, targetCol = 'TARGET_COL'): FieldMappingSpec {
  return {
    targetCol,
    mode: 'DIRECT',
    sourceCol,
    transforms: [],
  };
}

test('selectDiverseSampleRows detects homogeneous samples and prioritizes shape diversity', () => {
  const sameRows = [{ C: 'A-001' }, { C: 'A-001' }, { C: 'A-001' }];
  const resSame = selectDiverseSampleRows(sameRows, sameRows[0], 'C', 3);
  assert.equal(resSame.hasHomogeneousSamples, true);

  const mixedRows = [
    { C: 'A-001' },
    { C: 'A-001' }, // duplicate
    { C: 'B-002' }, // same shape, different value
    { C: 'DEPT-22' }, // different shape AND value
    { C: null }, // NULL boundary
  ];
  const resMixed = selectDiverseSampleRows(mixedRows, mixedRows[0], 'C', 3);
  assert.equal(resMixed.hasHomogeneousSamples, false);
  assert.equal(resMixed.rows.length, 3);
  // Diverse shapes (DEPT-22 and NULL) should be picked ahead of duplicate A-001
  const picked = resMixed.rows.map((r) => r.srcText);
  assert.ok(picked.includes('DEPT-22'));
  assert.ok(picked.includes('NULL'));
  assert.ok(!picked.includes('A-001'));
});

test('Multi-example LPAD disambiguates lpad(col, 4, "0") from fixed prefix', () => {
  const res = inferFlashFillRulesV2({
    fm: makeFm('EMP_NO'),
    rawSourceVal: '7',
    desiredText: '0007',
    extraExamples: [
      { id: 'c1', isCustom: true, rawSourceVal: '42', desiredText: '0042' },
    ],
    isJoinMode: false,
  });
  assert.ok(res.candidates.length > 0);
  assert.equal(res.candidates[0].previewFormula, "lpad(EMP_NO, 4, '0')");
  assert.equal(res.candidates[0].matchedExamples, 2);
  assert.equal(res.candidates[0].totalExamples, 2);
});

test('Multi-example splitGet forward & reverse (-1) beats fixed substring', () => {
  const fwd = inferFlashFillRulesV2({
    fm: makeFm('CODE'),
    rawSourceVal: 'A-001',
    desiredText: '001',
    extraExamples: [
      { id: 'c1', isCustom: true, rawSourceVal: 'DEPT-22', desiredText: '22' },
    ],
    isJoinMode: false,
  });
  assert.ok(fwd.candidates[0].previewFormula.startsWith("splitGet(CODE, '-'"));
  assert.equal(fwd.candidates[0].matchedExamples, 2);

  // Variable segment count: a/b/c -> c, x/y -> y => must lock splitGet(..., '/', -1)
  const rev = inferFlashFillRulesV2({
    fm: makeFm('PATH'),
    rawSourceVal: '北京市/朝阳区/望京',
    desiredText: '望京',
    extraExamples: [
      { id: 'c1', isCustom: true, rawSourceVal: '浙江省/杭州市', desiredText: '杭州市' },
    ],
    isJoinMode: false,
  });
  assert.equal(rev.candidates[0].previewFormula, "splitGet(PATH, '/', -1)");
  assert.equal(rev.candidates[0].matchedExamples, 2);
});

test('right(col, 4) and strip prefix/suffix work across variable-length examples', () => {
  const rightRes = inferFlashFillRulesV2({
    fm: makeFm('CARD_NO'),
    rawSourceVal: '6222021008899',
    desiredText: '8899',
    extraExamples: [
      { id: 'c1', isCustom: true, rawSourceVal: '123456', desiredText: '3456' },
    ],
    isJoinMode: false,
  });
  assert.equal(rightRes.candidates[0].previewFormula, 'right(CARD_NO, 4)');

  const sufRes = inferFlashFillRulesV2({
    fm: makeFm('PRICE_TXT'),
    rawSourceVal: '100.5元',
    desiredText: '100.5',
    extraExamples: [
      { id: 'c1', isCustom: true, rawSourceVal: '25元', desiredText: '25' },
    ],
    isJoinMode: false,
  });
  assert.ok(sufRes.candidates[0].previewFormula.includes('regexReplace(PRICE_TXT') || sufRes.candidates[0].previewFormula.includes("replace(PRICE_TXT, '元', '')"));
  assert.equal(sufRes.candidates[0].matchedExamples, 2);
});

test('Generic mask(col, head, tail) handles names and bank cards', () => {
  const nameRes = inferFlashFillRulesV2({
    fm: makeFm('USER_NAME'),
    rawSourceVal: '张三丰',
    desiredText: '张*丰',
    extraExamples: [
      { id: 'c1', isCustom: true, rawSourceVal: '欧阳娜娜', desiredText: '欧**娜' },
    ],
    isJoinMode: false,
  });
  assert.equal(nameRes.candidates[0].previewFormula, 'mask(USER_NAME, 1, 1)');
  assert.equal(nameRes.candidates[0].matchedExamples, 2);
});

test('jsonGet extracts nested JSON properties', () => {
  const res = inferFlashFillRulesV2({
    fm: makeFm('EXT_JSON'),
    rawSourceVal: '{"user":{"city":"杭州","zip":310000}}',
    desiredText: '杭州',
    extraExamples: [
      { id: 'c1', isCustom: true, rawSourceVal: '{"user":{"city":"成都"}}', desiredText: '成都' },
    ],
    isJoinMode: false,
  });
  assert.equal(res.candidates[0].previewFormula, "jsonGet(EXT_JSON, 'user.city')");
  assert.equal(res.candidates[0].matchedExamples, 2);
});

test('Strip leading zeros respects target column type affinity and currency cleanup', () => {
  // VARCHAR target: string leading-zero strip ranks #1 over TO_INT
  const lzStr = inferFlashFillRulesV2({
    fm: makeFm('SEQ_CODE'),
    rawSourceVal: '000123',
    desiredText: '123',
    extraExamples: [
      { id: 'c1', isCustom: true, rawSourceVal: '0000', desiredText: '0' },
    ],
    targetMeta: { name: 'SEQ_CODE', canonicalType: 'STRING', nullable: true },
    isJoinMode: false,
  });
  assert.equal(lzStr.candidates[0].previewFormula, "regexReplace(SEQ_CODE, '^0+(?=\\\\d)', '')");

  // INT target: built-in TO_INT ranks #1
  const lzInt = inferFlashFillRulesV2({
    fm: makeFm('SEQ_CODE'),
    rawSourceVal: '000123',
    desiredText: '123',
    targetMeta: { name: 'SEQ_NO', canonicalType: 'INT', nullable: true },
    isJoinMode: false,
  });
  assert.equal(lzInt.candidates[0].previewFormula, 'TO_INT');

  // Alphanumeric code with leading zeros
  const lzAlpha = inferFlashFillRulesV2({
    fm: makeFm('DEPT_CODE'),
    rawSourceVal: '000A12',
    desiredText: 'A12',
    isJoinMode: false,
  });
  assert.equal(lzAlpha.candidates[0].previewFormula, "regexReplace(DEPT_CODE, '^0+(?=[A-Za-z0-9])', '')");

  const money = inferFlashFillRulesV2({
    fm: makeFm('AMT'),
    rawSourceVal: '¥1,234.50',
    desiredText: '1234.50',
    isJoinMode: false,
  });
  assert.equal(money.candidates[0].previewFormula, "regexReplace(AMT, '[^0-9.\\\\-]', '')");
});

test('Date features: null-safe fromTimestamp, year(), timezone +8h dateAdd', () => {
  const ts = inferFlashFillRulesV2({
    fm: makeFm('CREATED_TS'),
    rawSourceVal: '1704067200',
    desiredText: '2024-01-01',
    isJoinMode: false,
  });
  assert.equal(ts.candidates[0].previewFormula, "formatDate(fromTimestamp(CREATED_TS), 'yyyy-MM-dd')");

  const yr = inferFlashFillRulesV2({
    fm: makeFm('BIZ_DATE'),
    rawSourceVal: '2024-05-08',
    desiredText: '2024',
    extraExamples: [
      { id: 'c1', isCustom: true, rawSourceVal: '2023-12-31', desiredText: '2023' },
    ],
    targetMeta: { name: 'BIZ_YEAR', canonicalType: 'INT', nullable: true },
    isJoinMode: false,
  });
  assert.equal(yr.candidates[0].previewFormula, 'year(BIZ_DATE)');

  const tz = inferFlashFillRulesV2({
    fm: makeFm('UTC_TIME'),
    rawSourceVal: '2024-05-01 08:00:00',
    desiredText: '2024-05-01 16:00:00',
    isJoinMode: false,
  });
  assert.equal(tz.candidates[0].previewFormula, "formatDate(dateAdd(UTC_TIME, 8, 'HOURS'), 'yyyy-MM-dd HH:mm:ss')");
});

test('Numeric features: HALF_UP round and multi-example linear solver', () => {
  const rnd = inferFlashFillRulesV2({
    fm: makeFm('SCORE'),
    rawSourceVal: '12.6',
    desiredText: '13',
    extraExamples: [
      { id: 'c1', isCustom: true, rawSourceVal: '12.4', desiredText: '12' },
    ],
    isJoinMode: false,
  });
  assert.ok(
    rnd.candidates[0].previewFormula === 'TO_DECIMAL(0)' || rnd.candidates[0].previewFormula === 'round(SCORE, 0)'
  );

  const tax = inferFlashFillRulesV2({
    fm: makeFm('NET_AMT'),
    rawSourceVal: '100',
    desiredText: '113',
    extraExamples: [
      { id: 'c1', isCustom: true, rawSourceVal: '200', desiredText: '226' },
    ],
    isJoinMode: false,
  });
  assert.equal(tax.candidates[0].previewFormula, 'NET_AMT != nil ? toDecimal(NET_AMT) * 1.13M : nil');
  assert.equal(tax.candidates[0].matchedExamples, 2);
});

test('Primary row NULL or unchanged still synthesizes rules from extra examples (critical regression fix)', () => {
  // Primary row is NULL -> '0', extra row has real value with trailing zeros
  const res1 = inferFlashFillRulesV2({
    fm: makeFm('AMT'),
    rawSourceVal: null,
    desiredText: '0',
    extraExamples: [
      { id: 'c1', isCustom: true, rawSourceVal: '12.50', desiredText: '12.5' },
    ],
    isJoinMode: false,
  });
  assert.equal(res1.candidates[0].previewFormula, 'STRIP_TRAILING_ZERO → NULL_TO_ZERO');
  assert.equal(res1.candidates[0].matchedExamples, 2);

  // Primary row unchanged ("100" -> "100"), extra row trimmed (" 200 " -> "200")
  const res2 = inferFlashFillRulesV2({
    fm: makeFm('CODE'),
    rawSourceVal: '100',
    desiredText: '100',
    extraExamples: [
      { id: 'c1', isCustom: true, rawSourceVal: ' 200 ', desiredText: '200' },
    ],
    isJoinMode: false,
  });
  assert.equal(res2.candidates[0].previewFormula, 'TRIM');
  assert.equal(res2.candidates[0].matchedExamples, 2);
});

test('Cross-column: 3-column concat, single-char concat, coalesce, arithmetic', () => {
  const row3 = { PROV: '浙江省', CITY: '杭州市', DIST: '西湖区', LAST: '张', FIRST: '三', MOBILE: null, TEL: '0571-8888', PRICE: 12, QTY: 5 };

  const c3 = inferFlashFillRulesV2({
    fm: makeFm('PROV'),
    rawSourceVal: '浙江省',
    sourceRow: row3,
    desiredText: '浙江省-杭州市-西湖区',
    isJoinMode: false,
  });
  assert.equal(c3.candidates[0].previewFormula, "concat(PROV, '-', CITY, '-', DIST)");

  const c1 = inferFlashFillRulesV2({
    fm: makeFm('LAST'),
    rawSourceVal: '张',
    sourceRow: row3,
    desiredText: '张三',
    isJoinMode: false,
  });
  assert.equal(c1.candidates[0].previewFormula, 'concat(LAST, FIRST)');

  const xCoal = inferFlashFillRulesV2({
    fm: makeFm('MOBILE'),
    rawSourceVal: null,
    sourceRow: row3,
    desiredText: '0571-8888',
    isJoinMode: false,
  });
  assert.equal(xCoal.candidates[0].previewFormula, 'coalesce(MOBILE, TEL)');

  const xMul = inferFlashFillRulesV2({
    fm: makeFm('PRICE'),
    rawSourceVal: 12,
    sourceRow: row3,
    desiredText: '60',
    isJoinMode: false,
  });
  assert.ok(xMul.candidates.some((c) => c.previewFormula === '(PRICE != nil && QTY != nil) ? toDecimal(PRICE) * toDecimal(QTY) : nil'));
});

test('Inline decode() and dictSeedItems for small enum mapping', () => {
  const res = inferFlashFillRulesV2({
    fm: makeFm('GENDER'),
    rawSourceVal: 'M',
    desiredText: '1',
    extraExamples: [
      { id: 'c1', isCustom: true, rawSourceVal: 'F', desiredText: '0' },
    ],
    isJoinMode: false,
  });
  assert.equal(res.dictSeedItems.length, 2);
  assert.equal(res.candidates[0].previewFormula, "decode(GENDER, 'M', '1', 'F', '0', GENDER)");
});

test('Performance guardrail: 200-column wide row completes in < 15ms', () => {
  const wideRow: Record<string, unknown> = { MAIN_COL: 'DEPT-001-CN' };
  for (let i = 0; i < 200; i++) {
    wideRow[`COL_${i}`] = `VAL_${i}_DATA`;
  }
  const res = inferFlashFillRulesV2({
    fm: makeFm('MAIN_COL'),
    rawSourceVal: 'DEPT-001-CN',
    sourceRow: wideRow,
    desiredText: '001',
    extraExamples: [
      { id: 'c1', isCustom: true, rawSourceVal: 'HR-22-US', desiredText: '22' },
    ],
    allSampleRows: [wideRow, wideRow, wideRow, wideRow],
    isJoinMode: false,
  });
  assert.ok((res.elapsedMs ?? 0) < 15, `Expected <15ms, got ${res.elapsedMs}ms`);
  assert.equal(res.candidates[0].previewFormula, "splitGet(MAIN_COL, '-', 1)");
});
