package com.company.migrator.engine;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import lombok.Data;

/**
 * Unified zero-dependency metadata matcher for both table-level (batch 1:1 preview)
 * and column-level (auto-match & batch-generate) matching.
 *
 * <p>Combines four signals:
 * 1. Exact & multi-layer prefix/suffix/plural/abbreviation/table-context normalization;
 * 2. Token Jaccard + length-pruned Levenshtein edit similarity (with semantic role suffix & antonym guards);
 * 3. Chinese/bilingual comment normalization + 2-gram (Bigram) Dice + zero-alloc char Dice similarity;
 * 4. Column canonical data-type compatibility bonus / mismatch penalty.
 *
 * <p>Resolves conflicts via global greedy 1:1 assignment and emits Top-K ranked candidates.
 */
public final class SmartMetadataMatcher {

    public enum Mode {
        TABLE,
        COLUMN
    }

    public static final int TABLE_AUTO_THRESHOLD = 60;
    public static final int TABLE_CANDIDATE_THRESHOLD = 45;
    public static final int TABLE_HIGH_CONFIDENCE = 85;
    public static final int COLUMN_AUTO_THRESHOLD = 65;

    private static final String[] TABLE_PREFIXES = {
            "old_", "new_", "mig_", "bak_", "temp_", "tmp_",
            "ods_", "dwd_", "dws_", "dim_", "ads_", "sys_", "biz_", "bus_",
            "pub_", "comm_", "base_", "cfg_", "tbl_", "tb_", "te_", "tp_", "t_", "v_", "m_"
    };

    private static final String[] TABLE_SUFFIXES = {
            "_table", "_info", "_data", "_tbl", "_bak", "_old", "_new", "_temp", "_tmp", "_v1", "_v2", "_v3"
    };

    /**
     * Safe engineering column prefixes only (avoids stripping single-letter business initials
     * like c_id / s_id / d_date that could falsely collapse foreign keys into pk "id").
     */
    private static final String[] COLUMN_PREFIXES = {
            "col_", "fld_", "is_", "has_", "f_"
    };

    private static final Set<String> TABLE_STOP_TOKENS = new HashSet<String>(Arrays.asList(
            "t", "tb", "tbl", "table", "te", "tp", "old", "new", "mig", "bak",
            "tmp", "temp", "ods", "dwd", "dws", "dim", "ads", "sys", "biz", "bus", "pub",
            "info", "data", "base", "v1", "v2", "v3"
    ));

    private static final Set<String> COLUMN_STOP_TOKENS = new HashSet<String>(Arrays.asList(
            "f", "col", "fld", "is", "has", "the"
    ));

    private static final Set<String> SINGULAR_S_EXCEPTIONS = new HashSet<String>(Arrays.asList(
            "status", "address", "class", "alias", "bus", "his", "ods", "dws", "ads", "sys",
            "business", "process", "access", "goods", "news", "details", "series", "basis"
    ));

    /**
     * Semantic role suffixes for columns: if both columns end with different role words
     * (e.g. create_time vs create_by, user_id vs user_name), penalize heavily across ALL signals.
     */
    private static final Set<String> COLUMN_ROLE_SUFFIXES = new HashSet<String>(Arrays.asList(
            "id", "name", "code", "number", "time", "date", "by", "status", "type",
            "amount", "count", "rate", "flag", "phone", "address", "email", "remark", "description", "url"
    ));

    /**
     * Mutually exclusive semantic modifier pairs in COLUMN mode (e.g. min_amount vs max_amount,
     * create_time vs update_time, start_date vs end_date, old_val vs new_val).
     */
    private static final String[][] COLUMN_ANTONYM_PAIRS = {
            {"create", "update"},
            {"create", "delete"},
            {"update", "delete"},
            {"start", "end"},
            {"begin", "end"},
            {"from", "to"},
            {"minimum", "maximum"},
            {"old", "new"},
            {"source", "target"},
            {"in", "out"},
            {"input", "output"},
            {"debit", "credit"},
            {"payer", "payee"},
            {"buyer", "seller"},
            {"buy", "sell"},
            {"sender", "receiver"},
            {"send", "recv"},
            {"before", "after"},
            {"prev", "next"},
            {"previous", "next"},
            {"left", "right"},
            {"parent", "child"},
            {"first", "last"},
            {"open", "close"}
    };

    private static final Map<String, Set<String>> ANTONYM_INDEX = new HashMap<String, Set<String>>();

    /**
     * Compound agent nouns expanded into action + role pairs so creator <-> created_by
     * and updater/modifier <-> updated_by without colliding with each other.
     */
    private static final Map<String, String[]> COMPOUND_TOKEN_EXPANSIONS = new HashMap<String, String[]>();

    private static final String[] TABLE_COMMENT_NOISE = {
            "基本信息表", "基础信息表", "业务信息表", "数据信息表", "明细信息表", "历史信息表",
            "信息表", "数据表", "基础表", "明细表", "记录表", "档案表", "配置表", "流水表", "汇总表", "主表", "附表", "表"
    };

    private static final String[] COLUMN_COMMENT_NOISE = {
            "字段", "数据列", "列"
    };

    private static final Map<String, String> ABBREV_MAP = new HashMap<String, String>();

    static {
        for (String[] pair : COLUMN_ANTONYM_PAIRS) {
            ANTONYM_INDEX.computeIfAbsent(pair[0], k -> new HashSet<String>()).add(pair[1]);
            ANTONYM_INDEX.computeIfAbsent(pair[1], k -> new HashSet<String>()).add(pair[0]);
        }

        COMPOUND_TOKEN_EXPANSIONS.put("creator", new String[]{"create", "by"});
        COMPOUND_TOKEN_EXPANSIONS.put("updater", new String[]{"update", "by"});
        COMPOUND_TOKEN_EXPANSIONS.put("modifier", new String[]{"update", "by"});
        COMPOUND_TOKEN_EXPANSIONS.put("deleter", new String[]{"delete", "by"});

        // People / org / audit
        putAbbrev("customer", "cust", "cst", "client", "cli");
        putAbbrev("user", "usr", "uid");
        putAbbrev("employee", "emp", "staff");
        putAbbrev("organization", "org", "inst", "organ");
        putAbbrev("department", "dept", "dpt");
        putAbbrev("branch", "brch", "br");
        putAbbrev("manager", "mgr");
        putAbbrev("operator", "oper", "opr");
        putAbbrev("create", "crt", "cre", "created", "add");
        putAbbrev("update", "upd", "mod", "modify", "modified", "chg", "updated");
        putAbbrev("delete", "del", "rmv", "deleted");

        // Identity / naming / status
        putAbbrev("name", "nm", "nam", "title");
        putAbbrev("code", "cd", "cod");
        putAbbrev("number", "no", "num", "nbr", "sn");
        putAbbrev("sequence", "seq");
        putAbbrev("type", "typ", "kind");
        putAbbrev("category", "cat", "ctg", "cate");
        putAbbrev("class", "cls");
        putAbbrev("level", "lvl", "grade");
        putAbbrev("status", "sts", "stat", "sta", "state");
        putAbbrev("flag", "flg", "ind");
        putAbbrev("description", "dsc", "descr");
        putAbbrev("remark", "rmk", "memo", "cmt", "note", "comment");

        // Finance / business
        putAbbrev("account", "acct", "acc");
        putAbbrev("amount", "amt", "amnt", "money");
        putAbbrev("balance", "bal");
        putAbbrev("price", "prc");
        putAbbrev("count", "cnt", "qty", "quantity");
        putAbbrev("currency", "ccy", "curr", "cur");
        putAbbrev("rate", "rt", "ratio");
        putAbbrev("interest", "intr");
        putAbbrev("discount", "disc", "dsct");
        putAbbrev("bill", "bil");
        putAbbrev("order", "ord");
        putAbbrev("product", "prod", "prd");
        putAbbrev("invoice", "inv");
        putAbbrev("payment", "pay", "pmt");
        putAbbrev("transaction", "txn", "trxn", "trans");
        putAbbrev("contract", "ctr", "cntrct", "cont");

        // Contact / geo
        putAbbrev("phone", "mob", "mobile", "tel", "telephone", "phn", "cell", "cellphone");
        putAbbrev("address", "addr", "adr");
        putAbbrev("email", "eml", "mail");
        putAbbrev("province", "prov");
        putAbbrev("city", "cty");
        putAbbrev("postcode", "zip", "pcode");

        // Time / date
        putAbbrev("date", "dt", "dat", "ymd");
        putAbbrev("time", "tm", "ts", "dttm", "timestamp", "at");
        putAbbrev("year", "yr");
        putAbbrev("month", "mon", "mth");
        putAbbrev("effective", "eff");
        putAbbrev("expire", "exp", "expiry");

        // General / system
        putAbbrev("history", "his", "hist");
        putAbbrev("config", "cfg", "conf", "setting");
        putAbbrev("parameter", "prm", "param");
        putAbbrev("dictionary", "dic", "dict");
        putAbbrev("message", "msg");
        putAbbrev("error", "err");
        putAbbrev("source", "src");
        putAbbrev("target", "tgt", "dst", "dest");
        putAbbrev("relation", "rel");
        putAbbrev("reference", "ref");
        putAbbrev("extension", "ext");
        putAbbrev("attachment", "att", "atch");
        putAbbrev("version", "ver");
        putAbbrev("password", "pwd", "passwd");
        putAbbrev("image", "img", "pic", "photo");
        putAbbrev("value", "val");
        putAbbrev("minimum", "min");
        putAbbrev("maximum", "max");
        putAbbrev("average", "avg");
        putAbbrev("total", "tot", "sum");
        putAbbrev("percent", "pct");
        putAbbrev("length", "len");
        putAbbrev("business", "biz", "bus");
        putAbbrev("detail", "dtl", "det");
        putAbbrev("summary", "summ");
        putAbbrev("record", "rec", "rcd");
        putAbbrev("log", "lg");
        putAbbrev("task", "tsk");
        putAbbrev("batch", "bat", "bch");
        putAbbrev("holiday", "hol", "hldy");
        putAbbrev("id", "pk", "uuid");
    }

    private static void putAbbrev(String canonical, String... aliases) {
        ABBREV_MAP.put(canonical, canonical);
        for (String a : aliases) {
            if (!ABBREV_MAP.containsKey(a)) {
                ABBREV_MAP.put(a, canonical);
            }
        }
    }

    private SmartMetadataMatcher() {
    }

    @Data
    public static class MatchItem {
        private String rawName;
        private String shortName;
        private String comment;
        private String canonicalType;

        public MatchItem() {
        }

        public MatchItem(String rawName, String shortName, String comment, String canonicalType) {
            this.rawName = rawName;
            this.shortName = shortName;
            this.comment = comment;
            this.canonicalType = canonicalType;
        }
    }

    @Data
    public static class CandidateMatch {
        private int sourceIndex;
        private int targetIndex;
        private String targetName;
        private String targetComment;
        private int score;
        private String reason;
        private String detail;
        private int priority;
    }

    @Data
    public static class BatchMatchOutcome {
        private Map<Integer, CandidateMatch> bestBySource = new HashMap<Integer, CandidateMatch>();
        private Map<Integer, List<CandidateMatch>> topCandidatesBySource = new HashMap<Integer, List<CandidateMatch>>();
    }

    private static class PreparedItem {
        final int index;
        final MatchItem raw;
        final String lowerShort;
        final String strippedCompact;
        final List<String> canonicalTokens;
        final Set<String> canonicalTokenSet;
        final String canonicalCompact;
        final String tableStrippedCompact;
        final String roleSuffix;
        final String cleanComment;
        final Set<String> commentBigrams;
        final char[] uniqueCommentChars;
        final String typeGroup;
        final boolean hasAntonymToken;

        PreparedItem(int index, MatchItem raw, Mode mode, Set<String> tableRootTokens) {
            this.index = index;
            this.raw = raw;
            String sn = (raw != null && raw.getShortName() != null) ? raw.getShortName().trim() : "";
            this.lowerShort = sn.toLowerCase();
            this.strippedCompact = normalizeCompact(sn, mode);
            this.canonicalTokens = extractCanonicalTokens(sn, mode);
            this.canonicalTokenSet = this.canonicalTokens.isEmpty()
                    ? Collections.<String>emptySet()
                    : new HashSet<String>(this.canonicalTokens);
            StringBuilder sb = new StringBuilder();
            for (String tk : this.canonicalTokens) {
                sb.append(tk);
            }
            this.canonicalCompact = sb.toString();
            this.tableStrippedCompact = (mode == Mode.COLUMN && tableRootTokens != null && !tableRootTokens.isEmpty())
                    ? buildTableStrippedCompact(this.canonicalTokens, tableRootTokens)
                    : "";
            this.roleSuffix = mode == Mode.COLUMN ? extractColumnRoleSuffix(sn) : "";
            String cmt = raw != null ? raw.getComment() : null;
            this.cleanComment = cleanComment(cmt, mode);
            this.commentBigrams = buildBigrams(this.cleanComment);
            this.uniqueCommentChars = buildSortedUniqueChars(this.cleanComment);
            this.typeGroup = classifyTypeGroup(raw != null ? raw.getCanonicalType() : null);

            boolean ant = false;
            if (mode == Mode.COLUMN && !this.canonicalTokenSet.isEmpty()) {
                for (String tk : this.canonicalTokenSet) {
                    if (ANTONYM_INDEX.containsKey(tk)) {
                        ant = true;
                        break;
                    }
                }
            }
            this.hasAntonymToken = ant;
        }
    }

    /**
     * Reusable scratch buffers for zero-allocation Levenshtein computation inside a single matchAll call.
     */
    private static class EditBuffers {
        int[] prev = new int[64];
        int[] curr = new int[64];

        void ensureCapacity(int n) {
            if (prev.length <= n) {
                int cap = Math.max(n + 1, prev.length * 2);
                prev = new int[cap];
                curr = new int[cap];
            }
        }
    }

    /**
     * Runs global 1:1 matching from sources -> targets, plus Top-K candidate suggestions per source.
     */
    public static BatchMatchOutcome matchAll(List<MatchItem> sources,
                                             List<MatchItem> targets,
                                             Mode mode,
                                             int autoThreshold,
                                             int candidateThreshold,
                                             int topK) {
        return matchAll(sources, targets, mode, autoThreshold, candidateThreshold, topK, null, null);
    }

    /**
     * Context-aware overload: in COLUMN mode, optionally strips source/target table root tokens
     * (e.g. DICT_KEY -> KEY on NEW_SYS_DICT) to boost recall without hurting precision.
     */
    public static BatchMatchOutcome matchAll(List<MatchItem> sources,
                                             List<MatchItem> targets,
                                             Mode mode,
                                             int autoThreshold,
                                             int candidateThreshold,
                                             int topK,
                                             String sourceTableContext,
                                             String targetTableContext) {
        BatchMatchOutcome outcome = new BatchMatchOutcome();
        if (sources == null || sources.isEmpty() || targets == null || targets.isEmpty()) {
            return outcome;
        }
        int safeTopK = Math.max(0, topK);
        int perSourceEligibleCap = Math.max(safeTopK, 8);

        Set<String> srcTableRoots = mode == Mode.COLUMN ? extractTableRootTokens(sourceTableContext) : Collections.<String>emptySet();
        Set<String> tgtTableRoots = mode == Mode.COLUMN ? extractTableRootTokens(targetTableContext) : Collections.<String>emptySet();

        List<PreparedItem> prepSrc = new ArrayList<PreparedItem>(sources.size());
        Set<String> srcExactSet = new HashSet<String>(sources.size() * 2);
        Map<String, Integer> srcStrippedCounts = new HashMap<String, Integer>(sources.size() * 2);
        Map<String, Integer> srcCanonicalCounts = new HashMap<String, Integer>(sources.size() * 2);
        for (int i = 0; i < sources.size(); i++) {
            PreparedItem ps = new PreparedItem(i, sources.get(i), mode, srcTableRoots);
            prepSrc.add(ps);
            if (!ps.lowerShort.isEmpty()) {
                srcExactSet.add(ps.lowerShort);
            }
            if (!ps.strippedCompact.isEmpty()) {
                Integer prev = srcStrippedCounts.get(ps.strippedCompact);
                srcStrippedCounts.put(ps.strippedCompact, prev == null ? 1 : prev + 1);
            }
            if (!ps.canonicalCompact.isEmpty()) {
                Integer prev = srcCanonicalCounts.get(ps.canonicalCompact);
                srcCanonicalCounts.put(ps.canonicalCompact, prev == null ? 1 : prev + 1);
            }
        }
        List<PreparedItem> prepTgt = new ArrayList<PreparedItem>(targets.size());
        Map<String, List<PreparedItem>> exactTgtIndex = new HashMap<String, List<PreparedItem>>(targets.size() * 2);
        Map<String, List<PreparedItem>> strippedTgtIndex = new HashMap<String, List<PreparedItem>>(targets.size() * 2);
        Map<String, List<PreparedItem>> canonicalTgtIndex = new HashMap<String, List<PreparedItem>>(targets.size() * 2);
        for (int j = 0; j < targets.size(); j++) {
            PreparedItem pt = new PreparedItem(j, targets.get(j), mode, tgtTableRoots);
            prepTgt.add(pt);
            if (!pt.lowerShort.isEmpty()) {
                exactTgtIndex.computeIfAbsent(pt.lowerShort, k -> new ArrayList<PreparedItem>(1)).add(pt);
            }
            if (!pt.strippedCompact.isEmpty()) {
                strippedTgtIndex.computeIfAbsent(pt.strippedCompact, k -> new ArrayList<PreparedItem>(1)).add(pt);
            }
            if (!pt.canonicalCompact.isEmpty()) {
                canonicalTgtIndex.computeIfAbsent(pt.canonicalCompact, k -> new ArrayList<PreparedItem>(1)).add(pt);
            }
        }

        List<CandidateMatch> allEligible = new ArrayList<CandidateMatch>(Math.min(sources.size() * 4, 4096));
        EditBuffers editBuf = new EditBuffers();

        for (PreparedItem s : prepSrc) {
            if (s.lowerShort.isEmpty()) {
                outcome.getTopCandidatesBySource().put(s.index, Collections.<CandidateMatch>emptyList());
                continue;
            }

            // O(1) fast path 1: exact name match resolves immediately (even when topK > 1), skipping O(T) Levenshtein
            List<PreparedItem> exactHits = exactTgtIndex.get(s.lowerShort);
            if (exactHits != null && !exactHits.isEmpty()) {
                List<CandidateMatch> exactCands = new ArrayList<CandidateMatch>(Math.min(exactHits.size(), Math.max(1, safeTopK)));
                for (int h = 0; h < exactHits.size(); h++) {
                    CandidateMatch exactCm = buildCandidate(s, exactHits.get(h), 100, "EXACT", "名称完全一致", 100);
                    if (exactCm.getScore() >= autoThreshold && h < perSourceEligibleCap) {
                        allEligible.add(exactCm);
                    }
                    if (safeTopK > 0 && exactCm.getScore() >= candidateThreshold && exactCands.size() < safeTopK) {
                        exactCands.add(exactCm);
                    }
                }
                outcome.getTopCandidatesBySource().put(s.index, exactCands);
                continue;
            }

            // O(1) fast path 2: unique conflict-free normalized name match (strippedCompact or canonicalCompact)
            CandidateMatch fastNorm = tryUniqueNormalizedMatch(
                    s, mode, autoThreshold, srcExactSet, srcStrippedCounts, srcCanonicalCounts,
                    strippedTgtIndex, canonicalTgtIndex, editBuf);
            if (fastNorm != null) {
                allEligible.add(fastNorm);
                if (safeTopK > 0 && fastNorm.getScore() >= candidateThreshold) {
                    outcome.getTopCandidatesBySource().put(s.index, Collections.singletonList(fastNorm));
                } else {
                    outcome.getTopCandidatesBySource().put(s.index, Collections.<CandidateMatch>emptyList());
                }
                continue;
            }

            List<CandidateMatch> rowCandidates = new ArrayList<CandidateMatch>();
            List<CandidateMatch> rowEligible = new ArrayList<CandidateMatch>();
            for (PreparedItem t : prepTgt) {
                CandidateMatch cm = scorePair(s, t, mode, editBuf);
                if (cm == null) continue;
                if (cm.getScore() >= candidateThreshold) {
                    rowCandidates.add(cm);
                }
                if (cm.getScore() >= autoThreshold) {
                    rowEligible.add(cm);
                }
            }

            if (rowCandidates.size() > 1) {
                Collections.sort(rowCandidates, CANDIDATE_COMPARATOR);
            }
            if (safeTopK == 0) {
                outcome.getTopCandidatesBySource().put(s.index, Collections.<CandidateMatch>emptyList());
            } else if (rowCandidates.size() > safeTopK) {
                outcome.getTopCandidatesBySource().put(s.index, new ArrayList<CandidateMatch>(rowCandidates.subList(0, safeTopK)));
            } else {
                outcome.getTopCandidatesBySource().put(s.index, rowCandidates);
            }

            if (!rowEligible.isEmpty()) {
                if (rowEligible.size() > perSourceEligibleCap) {
                    Collections.sort(rowEligible, CANDIDATE_COMPARATOR);
                    allEligible.addAll(rowEligible.subList(0, perSourceEligibleCap));
                } else {
                    allEligible.addAll(rowEligible);
                }
            }
        }

        // Global greedy 1:1 assignment by highest score then highest rule priority
        Collections.sort(allEligible, CANDIDATE_COMPARATOR);
        Set<Integer> usedSrc = new HashSet<Integer>();
        Set<Integer> usedTgt = new HashSet<Integer>();
        for (CandidateMatch cm : allEligible) {
            if (usedSrc.contains(cm.getSourceIndex()) || usedTgt.contains(cm.getTargetIndex())) {
                continue;
            }
            usedSrc.add(cm.getSourceIndex());
            usedTgt.add(cm.getTargetIndex());
            outcome.getBestBySource().put(cm.getSourceIndex(), cm);
        }
        return outcome;
    }

    /**
     * Resolves an unambiguous, conflict-free normalized name match (strippedCompact or canonicalCompact)
     * in O(1) without running O(T) Levenshtein across all targets. Falls back to full scan whenever
     * another source could compete for the same target or when role/antonym/type guards lower the score.
     */
    private static CandidateMatch tryUniqueNormalizedMatch(PreparedItem s,
                                                           Mode mode,
                                                           int autoThreshold,
                                                           Set<String> srcExactSet,
                                                           Map<String, Integer> srcStrippedCounts,
                                                           Map<String, Integer> srcCanonicalCounts,
                                                           Map<String, List<PreparedItem>> strippedTgtIndex,
                                                           Map<String, List<PreparedItem>> canonicalTgtIndex,
                                                           EditBuffers editBuf) {
        if (!s.strippedCompact.isEmpty() && Integer.valueOf(1).equals(srcStrippedCounts.get(s.strippedCompact))) {
            List<PreparedItem> hits = strippedTgtIndex.get(s.strippedCompact);
            if (hits != null && hits.size() == 1) {
                PreparedItem t = hits.get(0);
                if (!srcExactSet.contains(t.lowerShort)
                        && !hasConflictingRoleSuffix(s, t, mode)
                        && !hasConflictingAntonymTokens(s, t, mode)) {
                    CandidateMatch cm = scorePair(s, t, mode, editBuf);
                    if (cm != null && cm.getScore() >= autoThreshold) {
                        return cm;
                    }
                }
            }
        }
        if (!s.canonicalCompact.isEmpty() && Integer.valueOf(1).equals(srcCanonicalCounts.get(s.canonicalCompact))) {
            List<PreparedItem> hits = canonicalTgtIndex.get(s.canonicalCompact);
            if (hits != null && hits.size() == 1) {
                PreparedItem t = hits.get(0);
                boolean strippedClaimedByOther = !t.strippedCompact.isEmpty()
                        && !t.strippedCompact.equals(s.strippedCompact)
                        && srcStrippedCounts.containsKey(t.strippedCompact);
                if (!srcExactSet.contains(t.lowerShort)
                        && !strippedClaimedByOther
                        && !hasConflictingRoleSuffix(s, t, mode)
                        && !hasConflictingAntonymTokens(s, t, mode)) {
                    CandidateMatch cm = scorePair(s, t, mode, editBuf);
                    if (cm != null && cm.getScore() >= autoThreshold) {
                        return cm;
                    }
                }
            }
        }
        return null;
    }

    private static final Comparator<CandidateMatch> CANDIDATE_COMPARATOR = new Comparator<CandidateMatch>() {
        @Override
        public int compare(CandidateMatch a, CandidateMatch b) {
            int c = Integer.compare(b.getScore(), a.getScore());
            if (c != 0) return c;
            c = Integer.compare(b.getPriority(), a.getPriority());
            if (c != 0) return c;
            return Integer.compare(a.getTargetIndex(), b.getTargetIndex());
        }
    };

    private static CandidateMatch scorePair(PreparedItem s, PreparedItem t, Mode mode, EditBuffers editBuf) {
        if (s.lowerShort.isEmpty() || t.lowerShort.isEmpty()) {
            return null;
        }

        // 1. Exact name match
        if (s.lowerShort.equals(t.lowerShort)) {
            return buildCandidate(s, t, 100, "EXACT", "名称完全一致", 100);
        }

        boolean roleConflict = hasConflictingRoleSuffix(s, t, mode);
        boolean antonymConflict = hasConflictingAntonymTokens(s, t, mode);

        // 2. Normalized name score
        int nameScore = 0;
        String nameReason = null;
        String nameDetail = null;
        int namePriority = 0;

        if (!s.strippedCompact.isEmpty() && s.strippedCompact.equals(t.strippedCompact)
                && !roleConflict && !antonymConflict) {
            nameScore = 95;
            nameReason = mode == Mode.TABLE ? "PREFIX_NORM" : "NORM";
            nameDetail = mode == Mode.TABLE ? "去前后缀与符号后同名一致" : "去除下划线与前缀后同名一致";
            namePriority = 90;
        } else if (!s.canonicalCompact.isEmpty() && s.canonicalCompact.equals(t.canonicalCompact)
                && !roleConflict && !antonymConflict) {
            nameScore = 90;
            nameReason = mode == Mode.TABLE ? "PREFIX_NORM" : "NORM";
            nameDetail = "词元/缩写规范化同名匹配";
            namePriority = 85;
        } else if (mode == Mode.COLUMN && !roleConflict && !antonymConflict
                && matchesTableStrippedCompact(s, t)) {
            nameScore = 88;
            nameReason = "NORM";
            nameDetail = "去除表名前缀词根后同名匹配";
            namePriority = 82;
        } else {
            double nameSim = computeNameSimilarity(s, t, editBuf);
            if (nameSim >= 0.42) {
                nameScore = (int) Math.round(nameSim * 88.0);
                nameReason = "NAME_FUZZY";
                nameDetail = "名称相似度 " + Math.round(nameSim * 100) + "%";
                namePriority = 50;
            }
        }

        // 3. Comment similarity score
        int commentScore = 0;
        String commentReason = null;
        String commentDetail = null;
        int commentPriority = 0;

        if (!s.cleanComment.isEmpty() && !t.cleanComment.isEmpty()) {
            if (s.cleanComment.equals(t.cleanComment)) {
                commentScore = 92;
                commentReason = "COMMENT_EXACT";
                commentDetail = "注释精准一致「" + abbreviate(s.cleanComment, 18) + "」";
                commentPriority = 80;
            } else {
                double cSim = computeCommentSimilarity(s, t);
                if (cSim >= 0.45) {
                    commentScore = (int) Math.round(cSim * 88.0);
                    commentReason = "COMMENT_FUZZY";
                    commentDetail = "注释相似度 " + Math.round(cSim * 100) + "%";
                    commentPriority = 55;
                }
            }
        }

        // 4. Combine signals
        int finalScore;
        String finalReason;
        String finalDetail;
        int finalPriority;

        boolean hasName = nameScore >= 45;
        boolean hasComment = commentScore >= 48;

        if (nameScore >= 88) {
            finalScore = hasComment ? Math.min(98, nameScore + 2) : nameScore;
            finalReason = nameReason;
            finalDetail = hasComment ? (nameDetail + " · " + commentDetail) : nameDetail;
            finalPriority = namePriority + (hasComment ? 5 : 0);
        } else if (hasName && hasComment) {
            int bonus = (nameScore >= 55 && commentScore >= 55) ? 10 : 6;
            finalScore = Math.min(96, Math.max(nameScore, commentScore) + bonus);
            finalReason = "COMBINED";
            finalDetail = nameDetail + " + " + commentDetail;
            finalPriority = 75;
        } else if (commentScore >= nameScore && commentScore > 0) {
            finalScore = commentScore;
            finalReason = commentReason;
            finalDetail = commentDetail;
            finalPriority = commentPriority;
        } else if (nameScore > 0) {
            finalScore = nameScore;
            finalReason = nameReason;
            finalDetail = nameDetail;
            finalPriority = namePriority;
        } else {
            return null;
        }

        // 5. Semantic conflict guards applied across ALL signals (name + comment)
        if (roleConflict) {
            finalScore = Math.max(0, finalScore - 38);
            finalDetail = finalDetail + " · 语义角色冲突降权";
        }
        if (antonymConflict) {
            finalScore = Math.max(0, finalScore - 36);
            finalDetail = finalDetail + " · 反义词元冲突降权";
        }

        // 6. Column canonical data type adjustment
        if (mode == Mode.COLUMN && !s.typeGroup.isEmpty() && !t.typeGroup.isEmpty()) {
            int typeAdj = computeTypeAdjustment(s.typeGroup, t.typeGroup, nameScore >= 88);
            if (typeAdj != 0) {
                finalScore = Math.max(0, Math.min(98, finalScore + typeAdj));
                if (typeAdj > 0 && !"EXACT".equals(finalReason) && !"NORM".equals(finalReason)) {
                    finalDetail = finalDetail + " · 类型兼容";
                } else if (typeAdj < 0) {
                    finalDetail = finalDetail + " · 类型差异降权";
                }
            }
        }

        if (finalScore <= 0) {
            return null;
        }
        return buildCandidate(s, t, finalScore, finalReason, finalDetail, finalPriority);
    }

    private static boolean matchesTableStrippedCompact(PreparedItem s, PreparedItem t) {
        if (!s.tableStrippedCompact.isEmpty() && s.tableStrippedCompact.equals(t.canonicalCompact)) {
            return true;
        }
        if (!t.tableStrippedCompact.isEmpty() && t.tableStrippedCompact.equals(s.canonicalCompact)) {
            return true;
        }
        if (!s.tableStrippedCompact.isEmpty() && s.tableStrippedCompact.equals(t.tableStrippedCompact)) {
            return true;
        }
        return false;
    }

    private static CandidateMatch buildCandidate(PreparedItem s,
                                                 PreparedItem t,
                                                 int score,
                                                 String reason,
                                                 String detail,
                                                 int priority) {
        CandidateMatch cm = new CandidateMatch();
        cm.setSourceIndex(s.index);
        cm.setTargetIndex(t.index);
        cm.setTargetName(t.raw.getRawName());
        cm.setTargetComment(t.raw.getComment());
        cm.setScore(score);
        cm.setReason(reason);
        cm.setDetail(detail);
        cm.setPriority(priority);
        return cm;
    }

    private static double computeNameSimilarity(PreparedItem s, PreparedItem t, EditBuffers editBuf) {
        double tokenSim = 0.0;
        Set<String> setA = s.canonicalTokenSet;
        Set<String> setB = t.canonicalTokenSet;
        if (!setA.isEmpty() && !setB.isEmpty()) {
            // Iterate over the smaller set for faster lookup
            Set<String> small = setA.size() <= setB.size() ? setA : setB;
            Set<String> large = small == setA ? setB : setA;
            int inter = 0;
            for (String a : small) {
                if (large.contains(a)) {
                    inter++;
                }
            }
            if (inter > 0) {
                int union = setA.size() + setB.size() - inter;
                double jaccard = (double) inter / union;
                double overlap = (double) inter / small.size();
                // Reward clean subset match (e.g. bill_info -> disc_bill_info) while avoiding over-scoring 1-word hits
                tokenSim = inter >= 2 ? (0.65 * jaccard + 0.35 * overlap) : (0.85 * jaccard + 0.15 * overlap);
            }
        }

        double editSim = 0.0;
        String a = !s.canonicalCompact.isEmpty() ? s.canonicalCompact : s.strippedCompact;
        String b = !t.canonicalCompact.isEmpty() ? t.canonicalCompact : t.strippedCompact;
        int lenA = a.length();
        int lenB = b.length();
        if (lenA >= 3 && lenB >= 3) {
            int maxLen = Math.max(lenA, lenB);
            int minLen = Math.min(lenA, lenB);

            // Check clean substring containment first (O(N), avoids DP when already strong)
            if (lenA >= 4 && lenB >= 4 && (a.contains(b) || b.contains(a))) {
                double ratio = (double) minLen / maxLen;
                editSim = 0.58 + 0.35 * ratio;
            }

            // Determine minimum editSim needed to clear the 0.42 name similarity threshold
            double minNeededEditSim = Math.max(editSim, (0.42 - 0.55 * tokenSim) / 0.45);
            if (minNeededEditSim <= 1.0) {
                // Upper bound on editSim from string length difference alone
                double upperBoundEditSim = 1.0 - ((double) (maxLen - minLen) / maxLen);
                if (upperBoundEditSim >= minNeededEditSim) {
                    int maxDist = (int) Math.floor((1.0 - Math.max(0.0, minNeededEditSim)) * maxLen) + 1;
                    int dist = levenshteinBounded(a, b, maxDist, editBuf);
                    if (dist <= maxDist) {
                        double computed = 1.0 - ((double) dist / maxLen);
                        if (computed > editSim) {
                            editSim = computed;
                        }
                    }
                }
            }
        }

        return Math.max(tokenSim, 0.55 * tokenSim + 0.45 * editSim);
    }

    private static boolean hasConflictingRoleSuffix(PreparedItem s, PreparedItem t, Mode mode) {
        if (mode != Mode.COLUMN) return false;
        if (s.roleSuffix.isEmpty() || t.roleSuffix.isEmpty() || s.roleSuffix.equals(t.roleSuffix)) {
            return false;
        }
        // If either item's tokens already contain the other's role suffix (e.g. mobile_no -> [phone, number] vs phone),
        // it is a modifier refinement rather than a semantic role conflict.
        if (s.canonicalTokenSet.contains(t.roleSuffix) || t.canonicalTokenSet.contains(s.roleSuffix)) {
            return false;
        }
        return true;
    }

    private static boolean hasConflictingAntonymTokens(PreparedItem s, PreparedItem t, Mode mode) {
        if (mode != Mode.COLUMN) return false;
        if (!s.hasAntonymToken || !t.hasAntonymToken) return false;
        for (String tk : s.canonicalTokenSet) {
            Set<String> opposites = ANTONYM_INDEX.get(tk);
            if (opposites == null) continue;
            for (String opp : opposites) {
                if (t.canonicalTokenSet.contains(opp)
                        && !s.canonicalTokenSet.contains(opp)
                        && !t.canonicalTokenSet.contains(tk)) {
                    return true;
                }
            }
        }
        return false;
    }

    private static double computeCommentSimilarity(PreparedItem s, PreparedItem t) {
        String a = s.cleanComment;
        String b = t.cleanComment;
        if (a.isEmpty() || b.isEmpty()) return 0.0;

        double dice = 0.0;
        if (!s.commentBigrams.isEmpty() && !t.commentBigrams.isEmpty()) {
            Set<String> small = s.commentBigrams.size() <= t.commentBigrams.size() ? s.commentBigrams : t.commentBigrams;
            Set<String> large = small == s.commentBigrams ? t.commentBigrams : s.commentBigrams;
            int inter = 0;
            for (String bg : small) {
                if (large.contains(bg)) {
                    inter++;
                }
            }
            if (inter > 0) {
                dice = (2.0 * inter) / (s.commentBigrams.size() + t.commentBigrams.size());
            }
        }

        double containSim = 0.0;
        int minLen = Math.min(a.length(), b.length());
        int maxLen = Math.max(a.length(), b.length());
        if (minLen >= 2 && (a.contains(b) || b.contains(a))) {
            containSim = 0.72 + 0.24 * ((double) minLen / maxLen);
        }

        // Zero-allocation character overlap (unigram Dice) helps transposed short Chinese phrases (e.g. 票据贴现 vs 贴现票据)
        double charDice = computeCharDiceSorted(s.uniqueCommentChars, t.uniqueCommentChars);
        double blended = Math.max(dice, 0.65 * dice + 0.35 * charDice);
        return Math.max(blended, containSim);
    }

    private static double computeCharDiceSorted(char[] a, char[] b) {
        if (a.length == 0 || b.length == 0) return 0.0;
        int i = 0;
        int j = 0;
        int inter = 0;
        while (i < a.length && j < b.length) {
            char ca = a[i];
            char cb = b[j];
            if (ca == cb) {
                inter++;
                i++;
                j++;
            } else if (ca < cb) {
                i++;
            } else {
                j++;
            }
        }
        return (2.0 * inter) / (a.length + b.length);
    }

    private static char[] buildSortedUniqueChars(String s) {
        if (s == null || s.isEmpty()) {
            return new char[0];
        }
        char[] arr = s.toCharArray();
        Arrays.sort(arr);
        int w = 1;
        for (int r = 1; r < arr.length; r++) {
            if (arr[r] != arr[w - 1]) {
                arr[w++] = arr[r];
            }
        }
        return w == arr.length ? arr : Arrays.copyOf(arr, w);
    }

    private static int computeTypeAdjustment(String g1, String g2, boolean isExactOrNormName) {
        if (g1.equals(g2)) {
            return 4;
        }
        if (("INT".equals(g1) && "NUM".equals(g2)) || ("NUM".equals(g1) && "INT".equals(g2))) {
            return 2;
        }
        if (("TEXT".equals(g1) && ("INT".equals(g2) || "NUM".equals(g2)))
                || ("TEXT".equals(g2) && ("INT".equals(g1) || "NUM".equals(g1)))) {
            return isExactOrNormName ? 0 : -4;
        }
        if ("TIME".equals(g1) || "TIME".equals(g2) || "BIN".equals(g1) || "BIN".equals(g2)) {
            return isExactOrNormName ? 0 : -24;
        }
        return isExactOrNormName ? 0 : -8;
    }

    private static String classifyTypeGroup(String canonicalType) {
        if (canonicalType == null || canonicalType.trim().isEmpty()) {
            return "";
        }
        String t = canonicalType.trim().toUpperCase();
        if (t.contains("CHAR") || t.contains("TEXT") || t.contains("STRING") || t.contains("CLOB")) {
            return "TEXT";
        }
        if (t.contains("TIMESTAMP") || t.contains("DATE") || t.contains("TIME")) {
            return "TIME";
        }
        if (t.contains("DECIMAL") || t.contains("NUMERIC") || t.contains("FLOAT") || t.contains("DOUBLE") || t.contains("NUMBER")) {
            return "NUM";
        }
        if (t.contains("INT") || t.contains("LONG") || t.contains("SHORT") || t.contains("BIGINT")) {
            return "INT";
        }
        if (t.contains("BOOL") || t.contains("BIT")) {
            return "BOOL";
        }
        if (t.contains("BLOB") || t.contains("BIN") || t.contains("BYTE") || t.contains("RAW")) {
            return "BIN";
        }
        return "";
    }

    public static String normalizeCompact(String rawName, Mode mode) {
        if (rawName == null) return "";
        String s = rawName.trim().toLowerCase();
        String[] prefixes = mode == Mode.TABLE ? TABLE_PREFIXES : COLUMN_PREFIXES;
        for (int round = 0; round < 3; round++) {
            boolean changed = false;
            for (String p : prefixes) {
                if (s.startsWith(p) && s.length() > p.length() + 1) {
                    s = s.substring(p.length());
                    changed = true;
                    break;
                }
            }
            if (!changed) break;
        }
        if (mode == Mode.TABLE) {
            for (int round = 0; round < 2; round++) {
                boolean changed = false;
                for (String suf : TABLE_SUFFIXES) {
                    if (s.endsWith(suf) && s.length() > suf.length() + 1) {
                        s = s.substring(0, s.length() - suf.length());
                        changed = true;
                        break;
                    }
                }
                if (!changed) break;
            }
        }
        s = s.replaceAll("[_\\-\\s]", "");
        if (mode == Mode.TABLE) {
            s = singularize(s);
        }
        return s;
    }

    private static Set<String> extractTableRootTokens(String tableName) {
        if (tableName == null || tableName.trim().isEmpty()) {
            return Collections.emptySet();
        }
        List<String> rawTokens = splitIdentifierTokens(tableName);
        Set<String> roots = new HashSet<String>();
        for (String tk : rawTokens) {
            String lower = tk.toLowerCase();
            if (lower.length() < 2 || TABLE_STOP_TOKENS.contains(lower)) continue;
            String sing = singularize(lower);
            String canon = ABBREV_MAP.getOrDefault(sing, ABBREV_MAP.getOrDefault(lower, sing));
            if (!TABLE_STOP_TOKENS.contains(canon) && canon.length() >= 2) {
                roots.add(canon);
            }
        }
        return roots;
    }

    private static String buildTableStrippedCompact(List<String> canonicalTokens, Set<String> tableRootTokens) {
        if (canonicalTokens.size() < 2) {
            return "";
        }
        String first = canonicalTokens.get(0);
        if (!tableRootTokens.contains(first)) {
            return "";
        }
        StringBuilder sb = new StringBuilder();
        for (int i = 1; i < canonicalTokens.size(); i++) {
            sb.append(canonicalTokens.get(i));
        }
        String stripped = sb.toString();
        return stripped.length() >= 2 ? stripped : "";
    }

    private static List<String> extractCanonicalTokens(String rawName, Mode mode) {
        List<String> rawTokens = splitIdentifierTokens(rawName);
        Set<String> stopWords = mode == Mode.TABLE ? TABLE_STOP_TOKENS : COLUMN_STOP_TOKENS;
        List<String> result = new ArrayList<String>();
        for (int idx = 0; idx < rawTokens.size(); idx++) {
            String lower = rawTokens.get(idx).toLowerCase();
            if (lower.isEmpty()) continue;
            // Avoid dropping prefix stop-word "f" when followed by a single-char identifier (e.g. f_a)
            if (mode == Mode.COLUMN && "f".equals(lower) && rawTokens.size() == 2 && rawTokens.get(1).length() <= 1) {
                result.add(lower);
                continue;
            }
            if (stopWords.contains(lower)) continue;

            String[] expanded = COMPOUND_TOKEN_EXPANSIONS.get(lower);
            if (expanded != null) {
                for (String ex : expanded) {
                    result.add(ex);
                }
                continue;
            }

            String sing = singularize(lower);
            String canon = ABBREV_MAP.getOrDefault(sing, ABBREV_MAP.getOrDefault(lower, sing));
            if (stopWords.contains(canon)) continue;
            result.add(canon);
        }
        // Collapse redundant modifier pairs (e.g. phone + number -> phone) for cleaner column canonicalization
        if (mode == Mode.COLUMN && result.size() >= 2) {
            List<String> collapsed = new ArrayList<String>(result.size());
            for (int i = 0; i < result.size(); i++) {
                String cur = result.get(i);
                if (i > 0 && "number".equals(cur) && "phone".equals(result.get(i - 1))) {
                    continue;
                }
                collapsed.add(cur);
            }
            result = collapsed;
        }
        // Fallback if all tokens were stop words (e.g. a table literally named "INFO" or "DATA")
        if (result.isEmpty()) {
            for (String tk : rawTokens) {
                String lower = tk.toLowerCase();
                if (!lower.isEmpty()) {
                    result.add(singularize(lower));
                }
            }
        }
        return result;
    }

    private static String extractColumnRoleSuffix(String rawName) {
        List<String> tokens = splitIdentifierTokens(rawName);
        if (tokens.isEmpty()) return "";
        String last = tokens.get(tokens.size() - 1).toLowerCase();
        String[] expanded = COMPOUND_TOKEN_EXPANSIONS.get(last);
        if (expanded != null && expanded.length > 0) {
            String tail = expanded[expanded.length - 1];
            return COLUMN_ROLE_SUFFIXES.contains(tail) ? tail : "";
        }
        String sing = singularize(last);
        String canon = ABBREV_MAP.getOrDefault(sing, ABBREV_MAP.getOrDefault(last, sing));
        return COLUMN_ROLE_SUFFIXES.contains(canon) ? canon : "";
    }

    private static List<String> splitIdentifierTokens(String name) {
        if (name == null || name.trim().isEmpty()) {
            return Collections.emptyList();
        }
        // Insert separator on camelCase boundaries before splitting by non-alphanumeric
        String separated = name.trim()
                .replaceAll("([a-z0-9])([A-Z])", "$1_$2")
                .replaceAll("([A-Z]+)([A-Z][a-z])", "$1_$2");
        String[] parts = separated.split("[^A-Za-z0-9]+");
        List<String> list = new ArrayList<String>();
        for (String p : parts) {
            if (!p.isEmpty()) {
                list.add(p);
            }
        }
        return list;
    }

    private static String singularize(String word) {
        if (word == null || word.length() <= 3 || SINGULAR_S_EXCEPTIONS.contains(word)) {
            return word;
        }
        if (word.endsWith("ies") && word.length() > 4) {
            return word.substring(0, word.length() - 3) + "y";
        }
        if (word.endsWith("ses") || word.endsWith("xes") || word.endsWith("ches") || word.endsWith("shes")) {
            return word.substring(0, word.length() - 2);
        }
        if (word.endsWith("s") && !word.endsWith("ss") && !word.endsWith("us") && !word.endsWith("is")) {
            return word.substring(0, word.length() - 1);
        }
        return word;
    }

    private static String cleanComment(String comment, Mode mode) {
        if (comment == null || comment.trim().isEmpty()) {
            return "";
        }
        String c = comment.trim().toLowerCase();
        // Remove parenthesized annotations such as (老), （新）, [废弃], (v2)
        c = c.replaceAll("[（(\\[【][^）)\\]】]{0,20}[）)\\]】]", "");
        // Keep CJK, letters, and digits only
        c = c.replaceAll("[^\\u4e00-\\u9fa5a-z0-9]", "");
        if (c.isEmpty()) {
            return "";
        }
        // Normalize common Chinese business synonyms in comments before bigram matching (longest first)
        c = c.replace("手机号码", "电话").replace("手机号", "电话").replace("移动电话", "电话").replace("联系电话", "电话")
                .replace("全称", "名称").replace("姓名", "名称")
                .replace("编码", "编号").replace("代码", "编号");
        String[] noiseList = mode == Mode.TABLE ? TABLE_COMMENT_NOISE : COLUMN_COMMENT_NOISE;
        for (String noise : noiseList) {
            if (c.endsWith(noise) && c.length() > noise.length() + 1) {
                c = c.substring(0, c.length() - noise.length());
                break;
            }
        }
        return c;
    }

    private static Set<String> buildBigrams(String s) {
        if (s == null || s.isEmpty()) {
            return Collections.emptySet();
        }
        Set<String> set = new LinkedHashSet<String>();
        if (s.length() == 1) {
            set.add(s);
            return set;
        }
        for (int i = 0; i < s.length() - 1; i++) {
            set.add(s.substring(i, i + 2));
        }
        return set;
    }

    private static int levenshteinBounded(String a, String b, int maxDist, EditBuffers buf) {
        int m = a.length();
        int n = b.length();
        if (Math.abs(m - n) > maxDist) {
            return maxDist + 1;
        }
        buf.ensureCapacity(n);
        int[] prev = buf.prev;
        int[] curr = buf.curr;
        for (int j = 0; j <= n; j++) prev[j] = j;
        for (int i = 1; i <= m; i++) {
            curr[0] = i;
            int rowMin = i;
            char ca = a.charAt(i - 1);
            for (int j = 1; j <= n; j++) {
                int cost = (ca == b.charAt(j - 1)) ? 0 : 1;
                int v = Math.min(Math.min(curr[j - 1] + 1, prev[j] + 1), prev[j - 1] + cost);
                curr[j] = v;
                if (v < rowMin) {
                    rowMin = v;
                }
            }
            if (rowMin > maxDist) {
                return maxDist + 1;
            }
            int[] tmp = prev;
            prev = curr;
            curr = tmp;
        }
        buf.prev = prev;
        buf.curr = curr;
        return prev[n];
    }

    private static String abbreviate(String s, int maxLen) {
        if (s == null || s.length() <= maxLen) return s;
        return s.substring(0, maxLen) + "…";
    }
}
