package com.company.migrator.engine;

import com.company.migrator.dto.dsl.MappingJobDsl;
import com.company.migrator.spi.model.ColumnMeta;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;
import lombok.Data;

/**
 * Smart multi-table vertical merge (UNION ALL) column aligner.
 * Aligns 2..N source tables by stripping table-specific prefixes (e.g. te_/tp_),
 * comparing normalized names, domain synonyms, Chinese comments, and data types,
 * then cross-references against the target table to highlight required vs extra columns.
 */
public class UnionColumnAligner {

    private static final Pattern CAMEL_SPLIT = Pattern.compile("(?<=[a-z0-9])(?=[A-Z])|(?<=[A-Z])(?=[A-Z][a-z])");
    private static final Pattern NON_ALNUM = Pattern.compile("[^a-zA-Z0-9\\u4e00-\\u9fa5]+");
    private static final Pattern IDENTIFIER_CLEAN = Pattern.compile("[^A-Za-z0-9_]");
    private static final Pattern ORIGIN_HINT_PATTERN = Pattern.compile(
            "(?i)(channel|source|src|origin|from_tbl|bill_type|data_type|biz_type|kind|category|tag|渠道|来源|分类|类型)");

    private static final Set<String> GENERIC_PREFIXES = new HashSet<String>(Arrays.asList(
            "t", "f", "c", "col", "fld", "old", "src", "ori", "orig", "biz", "sys"
    ));

    private static final Set<String> MODIFIER_TOKENS = new HashSet<String>(Arrays.asList(
            "e", "p", "te", "tp", "elec", "electronic", "paper", "print", "printed",
            "issue", "issued", "total", "all", "new", "old", "src", "orig", "cur", "current", "main", "sub"
    ));

    private static final List<String> COMMENT_NOISE_WORDS = Arrays.asList(
            "电子票据", "纸质票据", "电子票", "纸质票", "电子", "纸质", "纸票", "电票",
            "打印", "开票", "旧版", "新版", "历史", "老表", "新表", "原始", "统一", "票面", "的"
    );

    private static final Map<String, String> SYNONYMS = new HashMap<String, String>();

    static {
        registerSynonymGroup("amount", "amt", "amount", "money", "fee", "price", "je", "jine");
        registerSynonymGroup("no", "no", "num", "number", "sn", "seq", "bh", "hm");
        registerSynonymGroup("code", "code", "cd", "bm", "dm");
        registerSynonymGroup("date", "dt", "date", "day", "rq");
        registerSynonymGroup("time", "tm", "time", "ts", "timestamp", "at", "sj");
        registerSynonymGroup("id", "id", "pk", "guid", "uuid", "zj");
        registerSynonymGroup("status", "stat", "status", "state", "sts", "zt");
        registerSynonymGroup("remark", "rem", "remark", "memo", "note", "desc", "description", "comment", "bz");
        registerSynonymGroup("count", "qty", "quantity", "cnt", "count", "sl");
        registerSynonymGroup("phone", "tel", "phone", "mobile", "cell", "sjh", "lxdh", "dh");
        registerSynonymGroup("address", "addr", "address", "dz");
        registerSynonymGroup("customer", "cust", "customer", "client", "kh");
        registerSynonymGroup("org", "org", "dept", "department", "unit", "corp", "company", "dw", "jg");
        registerSynonymGroup("user", "usr", "user", "emp", "oper", "operator", "yh", "ry");
        registerSynonymGroup("create", "crt", "create", "created", "add", "ins", "insert", "cj");
        registerSynonymGroup("update", "upd", "update", "updated", "mod", "modify", "modified", "edit", "gx");
        registerSynonymGroup("delete", "del", "delete", "deleted", "isdel", "sc");
        registerSynonymGroup("flag", "flg", "flag", "ind", "indicator", "mark", "sf");
        registerSynonymGroup("type", "typ", "type", "kind", "cat", "category", "lx");
        registerSynonymGroup("name", "nm", "name", "title", "mc");
        registerSynonymGroup("bill", "bill", "inv", "invoice", "receipt", "voucher", "pj", "fp");
        registerSynonymGroup("payer", "pay", "payer", "payment", "jkr");
        registerSynonymGroup("url", "url", "uri", "link", "path", "addr");
        registerSynonymGroup("batch", "batch", "lot", "pc");
        registerSynonymGroup("verify", "verify", "check", "valid", "validate", "antifake", "qr");
        registerSynonymGroup("channel", "channel", "ch", "source", "origin", "qd", "ly");
    }

    private static void registerSynonymGroup(String canonical, String... aliases) {
        for (String a : aliases) {
            SYNONYMS.put(a.toLowerCase(Locale.ROOT), canonical);
        }
    }

    @Data
    public static class SourceTableInput {
        private String tableName;
        private List<ColumnMeta> columns = new ArrayList<ColumnMeta>();
    }

    @Data
    public static class UnionAlignRequest {
        private List<SourceTableInput> tables = new ArrayList<SourceTableInput>();
        private String targetTableName;
        private List<ColumnMeta> targetColumns = new ArrayList<ColumnMeta>();
    }

    @Data
    public static class UnionAlignRow {
        private String outputAlias;
        private boolean included;
        private String matchKind; // exact / fuzzy / partial / conflict
        private Integer confidence;
        private String reason;
        private boolean confirmed;
        private String canonicalType; // STRING / NUMBER / DATE / BOOLEAN / BINARY
        private boolean hasTypeConflict;
        private boolean autoCast;
        private String targetCol;
        private boolean targetRequired;
        private List<MappingJobDsl.UnionCellSpec> cells = new ArrayList<MappingJobDsl.UnionCellSpec>();
    }

    @Data
    public static class UnionAlignResult {
        private List<UnionAlignRow> rows = new ArrayList<UnionAlignRow>();
        private List<String> missingRequiredTargetCols = new ArrayList<String>();
        private List<String> missingOptionalTargetCols = new ArrayList<String>();
        private String suggestedOriginCol;
    }

    private static class ColProfile {
        final ColumnMeta meta;
        final String rawLower;
        final String norm;
        final String strippedName;
        final String strippedNorm;
        final Set<String> canonicalTokens;
        final Set<String> coreTokens;
        final String cleanComment;
        final Set<String> commentBigrams;
        final String typeGroup;

        ColProfile(ColumnMeta meta, Set<String> tablePrefixes) {
            this.meta = meta;
            String name = meta.getName() != null ? meta.getName().trim() : "";
            this.rawLower = name.toLowerCase(Locale.ROOT);
            this.norm = this.rawLower.replaceAll("[_\\-\\s]", "");
            this.strippedName = stripPrefixes(name, tablePrefixes);
            this.strippedNorm = this.strippedName.toLowerCase(Locale.ROOT).replaceAll("[_\\-\\s]", "");
            List<String> rawToks = tokenizeName(this.strippedName);
            this.canonicalTokens = new LinkedHashSet<String>();
            this.coreTokens = new LinkedHashSet<String>();
            for (String tk : rawToks) {
                String syn = SYNONYMS.getOrDefault(tk, tk);
                this.canonicalTokens.add(syn);
                if (!MODIFIER_TOKENS.contains(tk)) {
                    this.coreTokens.add(syn);
                }
            }
            if (this.coreTokens.isEmpty()) {
                this.coreTokens.addAll(this.canonicalTokens);
            }
            this.cleanComment = cleanComment(meta.getComment());
            this.commentBigrams = toBigrams(this.cleanComment);
            this.typeGroup = normalizeTypeGroup(meta);
        }
    }

    private static class MatchScore {
        final int score;
        final String reason;
        final boolean exact;

        MatchScore(int score, String reason, boolean exact) {
            this.score = score;
            this.reason = reason;
            this.exact = exact;
        }
    }

    private static class Cluster {
        final ColProfile[] members;
        int minMatchScore = 100;
        boolean allExact = true;
        final List<String> matchReasons = new ArrayList<String>();
        String matchedTargetCol;
        boolean targetRequired;
        int targetMatchScore;

        Cluster(int tableCount) {
            this.members = new ColProfile[tableCount];
        }

        int presentCount() {
            int c = 0;
            for (ColProfile p : members) {
                if (p != null) c++;
            }
            return c;
        }

        ColProfile firstPresent() {
            for (ColProfile p : members) {
                if (p != null) return p;
            }
            return null;
        }
    }

    private static class CandidatePair {
        final int leftIdx;
        final int rightIdx;
        final MatchScore match;

        CandidatePair(int leftIdx, int rightIdx, MatchScore match) {
            this.leftIdx = leftIdx;
            this.rightIdx = rightIdx;
            this.match = match;
        }
    }

    public UnionAlignResult align(UnionAlignRequest req) {
        UnionAlignResult result = new UnionAlignResult();
        if (req == null || req.getTables() == null || req.getTables().isEmpty()) {
            return result;
        }
        List<SourceTableInput> tables = req.getTables();
        int nTables = tables.size();

        // 1. Detect distinctive prefixes for each source table (e.g. te_bill_info -> te, e; tp_bill_info -> tp, p)
        List<Set<String>> tablePrefixes = detectDistinctivePrefixes(tables);

        // 2. Build column profiles for each source table
        List<List<ColProfile>> profilesByTable = new ArrayList<List<ColProfile>>(nTables);
        for (int t = 0; t < nTables; t++) {
            List<ColumnMeta> cols = tables.get(t).getColumns() != null
                    ? tables.get(t).getColumns() : Collections.<ColumnMeta>emptyList();
            List<ColProfile> profs = new ArrayList<ColProfile>(cols.size());
            Set<String> prefixes = tablePrefixes.get(t);
            for (ColumnMeta cm : cols) {
                if (cm != null && cm.getName() != null && !cm.getName().trim().isEmpty()) {
                    profs.add(new ColProfile(cm, prefixes));
                }
            }
            profilesByTable.add(profs);
        }

        // 3. Seed clusters from Table 0
        List<Cluster> clusters = new ArrayList<Cluster>();
        for (ColProfile p : profilesByTable.get(0)) {
            Cluster cl = new Cluster(nTables);
            cl.members[0] = p;
            clusters.add(cl);
        }

        // 4. Iteratively align Table 1..N-1 against existing clusters via max-weight greedy bipartite matching
        for (int t = 1; t < nTables; t++) {
            List<ColProfile> rightCols = profilesByTable.get(t);
            List<CandidatePair> candidates = new ArrayList<CandidatePair>();

            for (int cIdx = 0; cIdx < clusters.size(); cIdx++) {
                Cluster cl = clusters.get(cIdx);
                if (cl.members[t] != null) continue;
                for (int rIdx = 0; rIdx < rightCols.size(); rIdx++) {
                    MatchScore best = scoreClusterVsCol(cl, rightCols.get(rIdx));
                    if (best != null && best.score >= 72) {
                        candidates.add(new CandidatePair(cIdx, rIdx, best));
                    }
                }
            }

            Collections.sort(candidates, new Comparator<CandidatePair>() {
                @Override
                public int compare(CandidatePair a, CandidatePair b) {
                    int cmp = Integer.compare(b.match.score, a.match.score);
                    if (cmp != 0) return cmp;
                    return Boolean.compare(b.match.exact, a.match.exact);
                }
            });

            Set<Integer> usedClusters = new HashSet<Integer>();
            Set<Integer> usedRight = new HashSet<Integer>();
            for (CandidatePair cp : candidates) {
                if (usedClusters.contains(cp.leftIdx) || usedRight.contains(cp.rightIdx)) {
                    continue;
                }
                usedClusters.add(cp.leftIdx);
                usedRight.add(cp.rightIdx);
                Cluster cl = clusters.get(cp.leftIdx);
                cl.members[t] = rightCols.get(cp.rightIdx);
                cl.minMatchScore = Math.min(cl.minMatchScore, cp.match.score);
                if (!cp.match.exact) {
                    cl.allExact = false;
                }
                if (cp.match.reason != null && !cl.matchReasons.contains(cp.match.reason)) {
                    cl.matchReasons.add(cp.match.reason);
                }
            }

            // Remaining unmatched columns from table t become new partial clusters
            for (int rIdx = 0; rIdx < rightCols.size(); rIdx++) {
                if (!usedRight.contains(rIdx)) {
                    Cluster cl = new Cluster(nTables);
                    cl.members[t] = rightCols.get(rIdx);
                    cl.allExact = false;
                    clusters.add(cl);
                }
            }
        }

        // 5. Cross-reference aligned clusters with Target Table columns (if provided)
        List<ColumnMeta> targetCols = req.getTargetColumns() != null
                ? req.getTargetColumns() : Collections.<ColumnMeta>emptyList();
        boolean hasTarget = !targetCols.isEmpty();

        if (hasTarget) {
            List<ColProfile> targetProfiles = new ArrayList<ColProfile>(targetCols.size());
            Set<String> emptyPrefix = Collections.emptySet();
            for (ColumnMeta tc : targetCols) {
                if (tc != null && tc.getName() != null && !tc.getName().trim().isEmpty()) {
                    targetProfiles.add(new ColProfile(tc, emptyPrefix));
                }
            }

            List<CandidatePair> tgtCandidates = new ArrayList<CandidatePair>();
            for (int cIdx = 0; cIdx < clusters.size(); cIdx++) {
                Cluster cl = clusters.get(cIdx);
                for (int tIdx = 0; tIdx < targetProfiles.size(); tIdx++) {
                    MatchScore ms = scoreClusterVsCol(cl, targetProfiles.get(tIdx));
                    if (ms != null && ms.score >= 70) {
                        tgtCandidates.add(new CandidatePair(cIdx, tIdx, ms));
                    }
                }
            }

            Collections.sort(tgtCandidates, new Comparator<CandidatePair>() {
                @Override
                public int compare(CandidatePair a, CandidatePair b) {
                    int cmp = Integer.compare(b.match.score, a.match.score);
                    if (cmp != 0) return cmp;
                    return Boolean.compare(b.match.exact, a.match.exact);
                }
            });

            Set<Integer> matchedClusterIdxs = new HashSet<Integer>();
            Set<Integer> matchedTargetIdxs = new HashSet<Integer>();
            for (CandidatePair cp : tgtCandidates) {
                if (matchedClusterIdxs.contains(cp.leftIdx) || matchedTargetIdxs.contains(cp.rightIdx)) {
                    continue;
                }
                matchedClusterIdxs.add(cp.leftIdx);
                matchedTargetIdxs.add(cp.rightIdx);
                Cluster cl = clusters.get(cp.leftIdx);
                ColumnMeta tm = targetProfiles.get(cp.rightIdx).meta;
                cl.matchedTargetCol = tm.getName();
                cl.targetRequired = !tm.isNullable();
                cl.targetMatchScore = cp.match.score;
            }

            // Uncovered target columns & suggested origin column hint
            for (int tIdx = 0; tIdx < targetProfiles.size(); tIdx++) {
                if (matchedTargetIdxs.contains(tIdx)) continue;
                ColumnMeta tm = targetProfiles.get(tIdx).meta;
                if (!tm.isNullable()) {
                    result.getMissingRequiredTargetCols().add(tm.getName());
                } else {
                    result.getMissingOptionalTargetCols().add(tm.getName());
                }
                if (result.getSuggestedOriginCol() == null && looksLikeOriginColumn(tm)) {
                    result.setSuggestedOriginCol(tm.getName());
                }
            }
        }

        // 6. Materialize UnionAlignRow list with unique output aliases
        Set<String> usedAliases = new HashSet<String>();
        List<UnionAlignRow> rows = new ArrayList<UnionAlignRow>(clusters.size());

        for (Cluster cl : clusters) {
            UnionAlignRow row = new UnionAlignRow();
            int present = cl.presentCount();
            boolean isPartial = present < nTables;

            // Detect cross-table type conflict
            Set<String> typeGroups = new LinkedHashSet<String>();
            for (ColProfile p : cl.members) {
                if (p != null) {
                    typeGroups.add(p.typeGroup);
                }
            }
            boolean hasConflict = typeGroups.size() > 1;
            row.setHasTypeConflict(hasConflict);
            row.setAutoCast(hasConflict);
            if (hasConflict) {
                row.setCanonicalType("STRING");
            } else if (!typeGroups.isEmpty()) {
                row.setCanonicalType(typeGroups.iterator().next());
            } else {
                row.setCanonicalType("STRING");
            }

            // Build cells
            List<MappingJobDsl.UnionCellSpec> cells = new ArrayList<MappingJobDsl.UnionCellSpec>(nTables);
            for (int t = 0; t < nTables; t++) {
                MappingJobDsl.UnionCellSpec cell = new MappingJobDsl.UnionCellSpec();
                if (cl.members[t] != null) {
                    cell.setKind("COLUMN");
                    cell.setValue(cl.members[t].meta.getName());
                } else {
                    cell.setKind("NULL");
                    cell.setValue("");
                }
                cells.add(cell);
            }
            row.setCells(cells);

            // Target linkage
            row.setTargetCol(cl.matchedTargetCol);
            row.setTargetRequired(cl.targetRequired);

            // Pick clean, unique outputAlias
            String alias = chooseOutputAlias(cl, usedAliases);
            row.setOutputAlias(alias);

            // Determine matchKind, confidence, confirmed, included, reason
            if (hasConflict) {
                row.setMatchKind("conflict");
                row.setConfidence(cl.minMatchScore);
                row.setConfirmed(false);
                row.setReason(buildConflictReason(cl, tables));
            } else if (isPartial) {
                row.setMatchKind("partial");
                row.setConfidence(null);
                row.setConfirmed(true);
                row.setReason(buildPartialReason(cl, tables, hasTarget));
            } else if (cl.allExact) {
                row.setMatchKind("exact");
                row.setConfidence(100);
                row.setConfirmed(true);
                row.setReason(cl.matchedTargetCol != null
                        ? "各源表列名与类型完全一致，已关联目标列 " + cl.matchedTargetCol
                        : "各源表列名与类型完全一致");
            } else {
                row.setMatchKind("fuzzy");
                row.setConfidence(cl.minMatchScore);
                row.setConfirmed(false);
                String joinedReasons = cl.matchReasons.isEmpty() ? "字段名/注释语义相似" : String.join("；", cl.matchReasons);
                row.setReason(joinedReasons);
            }

            // Default inclusion policy:
            // If target table is specified: include rows matching target; uncheck extra legacy columns by default.
            // If no target table yet: include all rows.
            if (hasTarget) {
                row.setIncluded(cl.matchedTargetCol != null);
            } else {
                row.setIncluded(true);
            }

            rows.add(row);
        }

        // 7. Sort rows by review priority so users see actionable differences first
        Collections.sort(rows, new Comparator<UnionAlignRow>() {
            @Override
            public int compare(UnionAlignRow a, UnionAlignRow b) {
                int pa = rowPriority(a);
                int pb = rowPriority(b);
                if (pa != pb) return Integer.compare(pa, pb);
                if (a.isTargetRequired() != b.isTargetRequired()) {
                    return Boolean.compare(b.isTargetRequired(), a.isTargetRequired());
                }
                return a.getOutputAlias().compareToIgnoreCase(b.getOutputAlias());
            }
        });

        result.setRows(rows);
        return result;
    }

    private int rowPriority(UnionAlignRow r) {
        boolean hasTgt = r.getTargetCol() != null && !r.getTargetCol().isEmpty();
        if (hasTgt && r.isHasTypeConflict()) return 1;
        if (hasTgt && "fuzzy".equals(r.getMatchKind())) return 2;
        if (hasTgt && "partial".equals(r.getMatchKind())) return 3;
        if (hasTgt && "exact".equals(r.getMatchKind())) return 4;
        if (!hasTgt && r.isHasTypeConflict()) return 5;
        if (!hasTgt && "fuzzy".equals(r.getMatchKind())) return 6;
        if (!hasTgt && "exact".equals(r.getMatchKind())) return 7;
        return 8; // non-target partial (extra legacy columns)
    }

    private String chooseOutputAlias(Cluster cl, Set<String> usedAliases) {
        String candidate = null;
        if (cl.matchedTargetCol != null && !cl.matchedTargetCol.trim().isEmpty()) {
            candidate = cl.matchedTargetCol.trim();
        } else {
            ColProfile first = cl.firstPresent();
            if (first != null) {
                if (!cl.allExact && cl.presentCount() > 1
                        && !first.strippedName.isEmpty()
                        && Character.isLetter(first.strippedName.charAt(0))) {
                    candidate = first.strippedName;
                } else {
                    candidate = first.meta.getName();
                }
            }
        }
        if (candidate == null || candidate.trim().isEmpty()) {
            candidate = "col";
        }
        candidate = IDENTIFIER_CLEAN.matcher(candidate.trim()).replaceAll("_");
        if (candidate.isEmpty() || Character.isDigit(candidate.charAt(0))) {
            candidate = "c_" + candidate;
        }
        String finalName = candidate;
        int seq = 2;
        while (!usedAliases.add(finalName.toLowerCase(Locale.ROOT))) {
            finalName = candidate + "_" + (seq++);
        }
        return finalName;
    }

    private String buildConflictReason(Cluster cl, List<SourceTableInput> tables) {
        List<String> parts = new ArrayList<String>();
        for (int i = 0; i < cl.members.length; i++) {
            if (cl.members[i] != null) {
                String tType = cl.members[i].meta.getNativeType();
                if (tType == null || tType.trim().isEmpty()) {
                    tType = cl.members[i].typeGroup;
                }
                parts.add(tables.get(i).getTableName() + "(" + tType + ")");
            }
        }
        return "跨表数据类型不一致：" + String.join(" vs ", parts) + "，已默认开启自动 CAST 防止 UNION ALL 报错";
    }

    private String buildPartialReason(Cluster cl, List<SourceTableInput> tables, boolean hasTarget) {
        List<String> presentNames = new ArrayList<String>();
        List<String> missingNames = new ArrayList<String>();
        for (int i = 0; i < cl.members.length; i++) {
            String tn = tables.get(i).getTableName();
            if (cl.members[i] != null) {
                presentNames.add(tn);
            } else {
                missingNames.add(tn);
            }
        }
        String base = "仅 " + String.join("、", presentNames) + " 存在，" + String.join("、", missingNames) + " 缺失";
        if (cl.matchedTargetCol != null) {
            return base + "；目标表需要此列，缺失侧已自动补 NULL";
        }
        if (hasTarget) {
            return base + "；目标表无对应列，已默认取消勾选（可按需启用）";
        }
        return base + "；缺失侧已自动补 NULL 保证列数一致";
    }

    private boolean looksLikeOriginColumn(ColumnMeta cm) {
        String text = (cm.getName() != null ? cm.getName() : "") + " "
                + (cm.getComment() != null ? cm.getComment() : "");
        return ORIGIN_HINT_PATTERN.matcher(text).find();
    }

    private MatchScore scoreClusterVsCol(Cluster cl, ColProfile right) {
        MatchScore best = null;
        for (ColProfile left : cl.members) {
            if (left == null) continue;
            MatchScore cur = scorePair(left, right);
            if (cur != null && (best == null || cur.score > best.score)) {
                best = cur;
            }
        }
        return best;
    }

    private MatchScore scorePair(ColProfile a, ColProfile b) {
        // 1. Exact case-insensitive column name match
        if (a.rawLower.equals(b.rawLower)) {
            boolean sameType = a.typeGroup.equals(b.typeGroup);
            return new MatchScore(sameType ? 100 : 95, "列名完全一致", true);
        }

        // 2. Normalized (ignoring _, -, spaces) match
        if (!a.norm.isEmpty() && a.norm.equals(b.norm)) {
            boolean sameType = a.typeGroup.equals(b.typeGroup);
            return new MatchScore(sameType ? 98 : 93, "规范化后列名一致", false);
        }

        // 3. Exact match after stripping table-specific prefixes (e.g. te_bill_no vs tp_bill_no)
        if (!a.strippedNorm.isEmpty() && a.strippedNorm.equals(b.strippedNorm) && a.strippedNorm.length() >= 2) {
            boolean sameType = a.typeGroup.equals(b.typeGroup);
            int score = sameType ? 96 : 90;
            String reason = "去除表前缀差异后同名 (" + a.strippedName + ")";
            return new MatchScore(score, reason, false);
        }

        // 4. Composite semantic matching (core tokens + synonyms + comment similarity + edit distance)
        double coreJaccard = jaccard(a.coreTokens, b.coreTokens);
        double allJaccard = jaccard(a.canonicalTokens, b.canonicalTokens);
        double tokenSim = Math.max(coreJaccard, allJaccard);

        double commentSim = 0.0;
        boolean commentExact = false;
        if (!a.cleanComment.isEmpty() && !b.cleanComment.isEmpty()) {
            if (a.cleanComment.equals(b.cleanComment) && a.cleanComment.length() >= 2) {
                commentSim = 1.0;
                commentExact = true;
            } else if (!a.commentBigrams.isEmpty() && !b.commentBigrams.isEmpty()) {
                commentSim = jaccard(a.commentBigrams, b.commentBigrams);
            }
        }

        double editSim = levenshteinSimilarity(a.strippedNorm, b.strippedNorm);

        // Check core concept containment (e.g. bill_status vs status, elec_amt vs total_amount)
        boolean coreSubset = !a.coreTokens.isEmpty() && !b.coreTokens.isEmpty()
                && (a.coreTokens.containsAll(b.coreTokens) || b.coreTokens.containsAll(a.coreTokens));

        double rawScore = 0.0;
        List<String> reasons = new ArrayList<String>();

        if (commentExact) {
            rawScore = Math.max(rawScore, 91.0);
            reasons.add("字段注释一致");
        }
        if (coreJaccard >= 0.99 && !a.coreTokens.isEmpty()) {
            rawScore = Math.max(rawScore, 89.0);
            reasons.add("核心词根同义匹配");
        } else if (coreSubset && Math.min(a.coreTokens.size(), b.coreTokens.size()) >= 1) {
            double subsetScore = 72.0 + 14.0 * coreJaccard;
            if (commentSim >= 0.35) {
                subsetScore += 12.0 * commentSim;
                reasons.add("词根包含 + 注释相似");
            } else {
                reasons.add("词根同义包含");
            }
            rawScore = Math.max(rawScore, subsetScore);
        } else if (tokenSim >= 0.5) {
            double ts = 66.0 + 22.0 * tokenSim + 12.0 * commentSim;
            rawScore = Math.max(rawScore, ts);
            reasons.add(commentSim >= 0.35 ? "词根与注释均相似" : "字段词根相似");
        }

        if (commentSim >= 0.55) {
            double cs = 68.0 + 22.0 * commentSim + 8.0 * Math.max(tokenSim, editSim);
            if (cs > rawScore) {
                rawScore = cs;
                reasons.add("中文注释高度相似");
            }
        }

        if (editSim >= 0.72 && Math.min(a.strippedNorm.length(), b.strippedNorm.length()) >= 4) {
            double es = 62.0 + 26.0 * editSim + 10.0 * commentSim;
            if (es > rawScore) {
                rawScore = es;
                reasons.add("列名拼写高度相似");
            }
        }

        if (rawScore <= 0) {
            return null;
        }

        // Type group compatibility adjustment
        if (a.typeGroup.equals(b.typeGroup)) {
            rawScore += 5.0;
        } else if (("DATE".equals(a.typeGroup) && "NUMBER".equals(b.typeGroup))
                || ("NUMBER".equals(a.typeGroup) && "DATE".equals(b.typeGroup))) {
            // Very unlikely a DATE and NUMBER are the same business field
            rawScore -= 22.0;
        } else {
            // STRING vs NUMBER (e.g. bill_status VARCHAR2 vs status NUMBER) is common in legacy DBs
            rawScore -= 4.0;
        }

        int finalScore = Math.max(0, Math.min(99, (int) Math.round(rawScore)));
        if (finalScore < 65) {
            return null;
        }
        String reasonText = reasons.isEmpty() ? "语义相似" : reasons.get(0);
        return new MatchScore(finalScore, reasonText, false);
    }

    private List<Set<String>> detectDistinctivePrefixes(List<SourceTableInput> tables) {
        List<List<String>> tableTokensList = new ArrayList<List<String>>(tables.size());
        Map<String, Integer> tokenDocFreq = new HashMap<String, Integer>();

        for (SourceTableInput t : tables) {
            String tName = t.getTableName() != null ? t.getTableName().toLowerCase(Locale.ROOT) : "";
            String[] parts = tName.split("[_\\-\\s]+");
            List<String> toks = new ArrayList<String>();
            Set<String> seenInTable = new HashSet<String>();
            for (String p : parts) {
                if (!p.isEmpty()) {
                    toks.add(p);
                    if (seenInTable.add(p)) {
                        tokenDocFreq.put(p, tokenDocFreq.getOrDefault(p, 0) + 1);
                    }
                }
            }
            tableTokensList.add(toks);
        }

        List<Set<String>> result = new ArrayList<Set<String>>(tables.size());
        for (int i = 0; i < tables.size(); i++) {
            Set<String> prefixes = new LinkedHashSet<String>();
            prefixes.addAll(GENERIC_PREFIXES);
            List<String> toks = tableTokensList.get(i);
            if (!toks.isEmpty()) {
                String first = toks.get(0);
                // Distinctive first token like "te" in te_bill_info vs "tp" in tp_bill_info
                if (tokenDocFreq.getOrDefault(first, 0) < tables.size()) {
                    prefixes.add(first);
                    // Also add trailing single char if pattern is t + char (e.g. te -> e, tp -> p)
                    if (first.length() == 2 && first.startsWith("t")) {
                        prefixes.add(first.substring(1));
                    }
                }
                // Any unique token in the table name (e.g. elec / paper)
                for (String tk : toks) {
                    if (tokenDocFreq.getOrDefault(tk, 0) < tables.size() && tk.length() >= 2) {
                        prefixes.add(tk);
                    }
                }
            }
            result.add(prefixes);
        }
        return result;
    }

    private static String stripPrefixes(String colName, Set<String> prefixes) {
        if (colName == null || colName.isEmpty()) return "";
        String lower = colName.toLowerCase(Locale.ROOT);
        int idx = lower.indexOf('_');
        if (idx > 0 && idx < lower.length() - 1) {
            String head = lower.substring(0, idx);
            if (prefixes.contains(head)) {
                return colName.substring(idx + 1);
            }
        }
        return colName;
    }

    private static List<String> tokenizeName(String name) {
        if (name == null || name.isEmpty()) return Collections.emptyList();
        String spaced = CAMEL_SPLIT.matcher(name).replaceAll("_");
        String[] parts = spaced.toLowerCase(Locale.ROOT).split("[_\\-\\s]+");
        List<String> out = new ArrayList<String>();
        for (String p : parts) {
            if (!p.isEmpty()) {
                out.add(p);
            }
        }
        return out;
    }

    private static String cleanComment(String comment) {
        if (comment == null || comment.trim().isEmpty()) return "";
        String s = comment.trim().toLowerCase(Locale.ROOT);
        // Strip parenthetical remarks like "(旧版冗余)" or "（已废弃）"
        s = s.replaceAll("[（(][^）)]*[）)]", "");
        for (String noise : COMMENT_NOISE_WORDS) {
            s = s.replace(noise, "");
        }
        s = NON_ALNUM.matcher(s).replaceAll("");
        return s.trim();
    }

    private static Set<String> toBigrams(String s) {
        Set<String> set = new HashSet<String>();
        if (s == null || s.isEmpty()) return set;
        if (s.length() == 1) {
            set.add(s);
            return set;
        }
        for (int i = 0; i < s.length() - 1; i++) {
            set.add(s.substring(i, i + 2));
        }
        return set;
    }

    private static double jaccard(Set<String> a, Set<String> b) {
        if (a.isEmpty() || b.isEmpty()) return 0.0;
        int inter = 0;
        for (String s : a) {
            if (b.contains(s)) inter++;
        }
        int union = a.size() + b.size() - inter;
        return union == 0 ? 0.0 : (double) inter / union;
    }

    private static double levenshteinSimilarity(String a, String b) {
        if (a == null || b == null || a.isEmpty() || b.isEmpty()) return 0.0;
        if (a.equals(b)) return 1.0;
        int maxLen = Math.max(a.length(), b.length());
        int dist = levenshtein(a, b);
        return 1.0 - ((double) dist / maxLen);
    }

    private static int levenshtein(String a, String b) {
        int m = a.length();
        int n = b.length();
        int[] prev = new int[n + 1];
        int[] curr = new int[n + 1];
        for (int j = 0; j <= n; j++) prev[j] = j;
        for (int i = 1; i <= m; i++) {
            curr[0] = i;
            char ca = a.charAt(i - 1);
            for (int j = 1; j <= n; j++) {
                int cost = ca == b.charAt(j - 1) ? 0 : 1;
                curr[j] = Math.min(Math.min(curr[j - 1] + 1, prev[j] + 1), prev[j - 1] + cost);
            }
            int[] tmp = prev;
            prev = curr;
            curr = tmp;
        }
        return prev[n];
    }

    private static String normalizeTypeGroup(ColumnMeta cm) {
        String c = cm.getCanonicalType() != null
                ? cm.getCanonicalType().name()
                : (cm.getNativeType() != null ? cm.getNativeType() : "");
        c = c.toUpperCase(Locale.ROOT);
        if (c.contains("INT") || c.contains("DECIMAL") || c.contains("NUMERIC") || c.contains("NUMBER")
                || c.contains("FLOAT") || c.contains("DOUBLE") || c.contains("REAL") || c.contains("MONEY")) {
            return "NUMBER";
        }
        if (c.contains("DATE") || c.contains("TIME")) {
            return "DATE";
        }
        if (c.contains("BOOL") || c.contains("BIT")) {
            return "BOOLEAN";
        }
        if (c.contains("BLOB") || c.contains("BYTE") || c.contains("BINARY") || c.contains("RAW")) {
            return "BINARY";
        }
        return "STRING";
    }
}
