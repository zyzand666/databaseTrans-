package com.company.migrator.service;

import com.company.migrator.spi.impl.dm.Dm8Dialect;
import com.company.migrator.spi.impl.opengauss.OpenGaussDialect;
import com.company.migrator.spi.impl.oracle.OracleDialect;
import com.company.migrator.spi.model.CanonicalType;
import com.company.migrator.spi.model.ColumnMeta;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Test;

public class SchemaSyncAndQuoterTest {

    private final ObjectMapper om = new ObjectMapper();

    @Test
    void testOracleAndDm8QualifyTableNormalizesUnquotedSchemaToUpper() {
        OracleDialect oracle = new OracleDialect();
        Assertions.assertEquals("\"MIG_OLD\".\"T_USER\"",
                oracle.sqlQuoter().qualifyTable("mig_old", "T_USER"));
        Assertions.assertEquals("\"MIG_OLD\".\"T_USER\"",
                oracle.sqlQuoter().qualifyTable("  Mig_Old  ", "T_USER"));
        Assertions.assertEquals("\"custom_lower\".\"T_USER\"",
                oracle.sqlQuoter().qualifyTable("\"custom_lower\"", "T_USER"));
        Assertions.assertEquals("\"T_USER\"",
                oracle.sqlQuoter().qualifyTable("", "T_USER"));

        Dm8Dialect dm8 = new Dm8Dialect();
        Assertions.assertEquals("\"MIG_NEW\".\"T_USER\"",
                dm8.sqlQuoter().qualifyTable("mig_new", "T_USER"));
        Assertions.assertEquals("\"custom_lower\".\"T_USER\"",
                dm8.sqlQuoter().qualifyTable("\"custom_lower\"", "T_USER"));
    }

    @Test
    void testCascadeRewriteUpdatesOldAndBlankSchemasWhilePreservingCrossSchema() throws Exception {
        String dsl = "{"
                + "\"jobCode\":\"J1\","
                + "\"extraUiFlag\":true,"
                + "\"source\":{"
                + "  \"mode\":\"JOIN\","
                + "  \"baseTable\":{\"alias\":\"t0\",\"schema\":\"old_src\",\"table\":\"T_ORDER\"},"
                + "  \"joins\":["
                + "    {\"alias\":\"t1\",\"schema\":\"OLD_SRC\",\"table\":\"T_CUST\"},"
                + "    {\"alias\":\"t2\",\"schema\":\"COMMON_DICT\",\"table\":\"T_REGION\"},"
                + "    {\"alias\":\"t3\",\"schema\":\"\",\"table\":\"T_EXT\"}"
                + "  ],"
                + "  \"unionSources\":["
                + "    {\"schema\":\"old_src\",\"table\":\"T_ORDER_HIS\"}"
                + "  ]"
                + "},"
                + "\"targets\":["
                + "  {\"targetId\":\"tgt_1\",\"schema\":\"OLD_TGT\",\"table\":\"BIZ_ORDER\"},"
                + "  {\"targetId\":\"tgt_2\",\"schema\":\"OTHER_SCHEMA\",\"table\":\"BIZ_AUDIT\"}"
                + "]"
                + "}";

        String rewritten = ProjectService.rewriteDslSchemas(
                dsl, "OLD_SRC", "NEW_SRC", "OLD_TGT", "NEW_TGT", false, om);
        Assertions.assertNotNull(rewritten);

        JsonNode root = om.readTree(rewritten);
        // Preserves unknown extra fields
        Assertions.assertTrue(root.get("extraUiFlag").asBoolean());
        // Source schemas matching old_src (case-insensitive) or blank are updated
        Assertions.assertEquals("NEW_SRC", root.path("source").path("baseTable").path("schema").asText());
        Assertions.assertEquals("NEW_SRC", root.path("source").path("joins").get(0).path("schema").asText());
        // Cross-schema join preserved
        Assertions.assertEquals("COMMON_DICT", root.path("source").path("joins").get(1).path("schema").asText());
        // Blank schema filled with new schema
        Assertions.assertEquals("NEW_SRC", root.path("source").path("joins").get(2).path("schema").asText());
        Assertions.assertEquals("NEW_SRC", root.path("source").path("unionSources").get(0).path("schema").asText());
        // Target matching OLD_TGT updated; cross-schema target preserved
        Assertions.assertEquals("NEW_TGT", root.path("targets").get(0).path("schema").asText());
        Assertions.assertEquals("OTHER_SCHEMA", root.path("targets").get(1).path("schema").asText());

        // Second pass with identical schemas returns null (no-op)
        Assertions.assertNull(ProjectService.rewriteDslSchemas(
                rewritten, "NEW_SRC", "NEW_SRC", "NEW_TGT", "NEW_TGT", false, om));
    }

    @Test
    void testTemplateImportRewriteOverwritesAllSchemas() throws Exception {
        String dsl = "{"
                + "\"source\":{"
                + "  \"baseTable\":{\"alias\":\"t0\",\"schema\":\"CLIENT_A_SRC\",\"table\":\"T_A\"},"
                + "  \"joins\":[{\"alias\":\"t1\",\"schema\":\"CLIENT_A_OTHER\",\"table\":\"T_B\"}]"
                + "},"
                + "\"targets\":[{\"targetId\":\"tgt_1\",\"schema\":\"CLIENT_A_TGT\",\"table\":\"NEW_A\"}]"
                + "}";

        String rewritten = ProjectService.rewriteDslSchemas(
                dsl, null, "CLIENT_B_SRC", null, "CLIENT_B_TGT", true, om);
        Assertions.assertNotNull(rewritten);

        JsonNode root = om.readTree(rewritten);
        Assertions.assertEquals("CLIENT_B_SRC", root.path("source").path("baseTable").path("schema").asText());
        Assertions.assertEquals("CLIENT_B_SRC", root.path("source").path("joins").get(0).path("schema").asText());
        Assertions.assertEquals("CLIENT_B_TGT", root.path("targets").get(0).path("schema").asText());
    }

    @Test
    void testFilterOutPkIndexesPreservesDm8SystemNamedSecondaryIndexes() {
        MetadataService.SecondaryIndexMeta pkIdx = new MetadataService.SecondaryIndexMeta("INDEX33555432", true);
        pkIdx.getColumns().add("ID");

        MetadataService.SecondaryIndexMeta dmUniqueBizIdx = new MetadataService.SecondaryIndexMeta("INDEX33555999", true);
        dmUniqueBizIdx.getColumns().add("BIZ_CODE");

        MetadataService.SecondaryIndexMeta normalIdx = new MetadataService.SecondaryIndexMeta("IDX_ORDER_CUST", false);
        normalIdx.getColumns().add("CUST_ID");

        MetadataService.SecondaryIndexMeta mysqlPk = new MetadataService.SecondaryIndexMeta("PRIMARY", true);
        mysqlPk.getColumns().add("ID");

        Set<String> pkCols = new HashSet<String>(Collections.singletonList("id"));
        List<MetadataService.SecondaryIndexMeta> filtered = DdlMigrationService.filterOutPkIndexes(
                Arrays.asList(pkIdx, dmUniqueBizIdx, normalIdx, mysqlPk), pkCols);

        Assertions.assertEquals(2, filtered.size());
        Assertions.assertEquals("INDEX33555999", filtered.get(0).getName());
        Assertions.assertEquals("IDX_ORDER_CUST", filtered.get(1).getName());
    }

    @Test
    void testColumnDefaultConversionForDm8AndOpenGauss() {
        Dm8Dialect dm8 = new Dm8Dialect();
        OpenGaussDialect og = new OpenGaussDialect();

        ColumnMeta numCol = new ColumnMeta();
        numCol.setName("IS_DEL");
        numCol.setDefaultValue("(0)\n");
        Assertions.assertEquals("0", DdlMigrationService.formatColumnDefault(numCol, "MIG_NEW", "", "DM8", dm8.sqlQuoter(), "UPPER", null));
        Assertions.assertEquals("0", DdlMigrationService.formatColumnDefault(numCol, "mig_new", "", "OPENGAUSS", og.sqlQuoter(), "LOWER", null));

        ColumnMeta dateCol = new ColumnMeta();
        dateCol.setName("CREATE_TIME");
        dateCol.setDefaultValue("SYSDATE ");
        Assertions.assertEquals("SYSDATE", DdlMigrationService.formatColumnDefault(dateCol, "MIG_NEW", "", "DM8", dm8.sqlQuoter(), "UPPER", null));
        Assertions.assertEquals("CURRENT_TIMESTAMP", DdlMigrationService.formatColumnDefault(dateCol, "mig_new", "", "OPENGAUSS", og.sqlQuoter(), "LOWER", null));

        ColumnMeta seqCol = new ColumnMeta();
        seqCol.setName("ID");
        seqCol.setDefaultValue("\"HZYH\".\"SEQ_ORDER\".NEXTVAL");
        Assertions.assertEquals("\"MIG_NEW\".\"SEQ_ORDER\".NEXTVAL",
                DdlMigrationService.formatColumnDefault(seqCol, "MIG_NEW", "", "DM8", dm8.sqlQuoter(), "UPPER", null));
        Assertions.assertEquals("nextval('\"mig_new\".\"seq_order\"')",
                DdlMigrationService.formatColumnDefault(seqCol, "mig_new", "", "OPENGAUSS", og.sqlQuoter(), "LOWER", null));

        ColumnMeta nullCol = new ColumnMeta();
        nullCol.setName("REMARK");
        nullCol.setDefaultValue("NULL");
        Assertions.assertNull(DdlMigrationService.formatColumnDefault(nullCol, "MIG_NEW", "", "DM8", dm8.sqlQuoter(), "UPPER", null));

        ColumnMeta customCol = new ColumnMeta();
        customCol.setName("ORG_CTX");
        customCol.setDefaultValue("SYS_CONTEXT('USERENV','HOST')");
        List<String> warnings = new ArrayList<String>();
        Assertions.assertNull(DdlMigrationService.formatColumnDefault(customCol, "mig_new", "", "OPENGAUSS", og.sqlQuoter(), "LOWER", warnings));
        Assertions.assertEquals(1, warnings.size());
    }

    @Test
    void testColumnTypeFixesAndIndexDescAndSequenceDdl() {
        ColumnMeta binFloat = new ColumnMeta();
        binFloat.setNativeType("BINARY_FLOAT");
        binFloat.setCanonicalType(CanonicalType.DOUBLE);
        Assertions.assertEquals("REAL", DdlMigrationService.mapColumnType(binFloat, "DM8", 1.5, false));
        Assertions.assertEquals("REAL", DdlMigrationService.mapColumnType(binFloat, "OPENGAUSS", 1.5, false));

        ColumnMeta binDouble = new ColumnMeta();
        binDouble.setNativeType("FLOAT");
        binDouble.setCanonicalType(CanonicalType.DOUBLE);
        Assertions.assertEquals("DOUBLE PRECISION", DdlMigrationService.mapColumnType(binDouble, "DM8", 1.5, false));
        Assertions.assertEquals("DOUBLE PRECISION", DdlMigrationService.mapColumnType(binDouble, "OPENGAUSS", 1.5, false));

        ColumnMeta tzCol = new ColumnMeta();
        tzCol.setNativeType("TIMESTAMP(6) WITH TIME ZONE");
        tzCol.setCanonicalType(CanonicalType.TIMESTAMP);
        Assertions.assertEquals("TIMESTAMP(6) WITH TIME ZONE", DdlMigrationService.mapColumnType(tzCol, "OPENGAUSS", 1.5, false));

        ColumnMeta negScaleNum = new ColumnMeta();
        negScaleNum.setNativeType("NUMBER");
        negScaleNum.setCanonicalType(CanonicalType.DECIMAL);
        negScaleNum.setPrecision(10);
        negScaleNum.setScale(-2);
        Assertions.assertEquals("NUMERIC", DdlMigrationService.mapColumnType(negScaleNum, "OPENGAUSS", 1.5, false));

        ColumnMeta starScaleNum = new ColumnMeta();
        starScaleNum.setNativeType("NUMBER");
        starScaleNum.setCanonicalType(CanonicalType.DECIMAL);
        starScaleNum.setPrecision(0);
        starScaleNum.setScale(2);
        Assertions.assertEquals("NUMBER(38,2)", DdlMigrationService.mapColumnType(starScaleNum, "DM8", 1.5, false));

        ColumnMeta longVarchar = new ColumnMeta();
        longVarchar.setNativeType("VARCHAR2");
        longVarchar.setCanonicalType(CanonicalType.STRING);
        longVarchar.setCharLength(6000);
        Assertions.assertEquals("CLOB", DdlMigrationService.mapColumnType(longVarchar, "DM8", 1.5, false));
        Assertions.assertEquals("VARCHAR2(8188)", DdlMigrationService.mapColumnType(longVarchar, "DM8", 1.5, true));

        // DESC index & cross-table long index name uniqueness
        Dm8Dialect dm8 = new Dm8Dialect();
        MetadataService.SecondaryIndexMeta descIdx = new MetadataService.SecondaryIndexMeta(
                "IDX_VERY_LONG_SHARED_BUSINESS_PREFIX_FOR_MULTI_TABLE_COLLISION_TEST_01", false);
        descIdx.addColumn("CREATED_AT", true);
        descIdx.addColumn("STATUS", false);
        List<String> ddlA = DdlMigrationService.buildIndexDdls("MIG_NEW", "T_ORDER_A", "", Collections.singletonList(descIdx), "DM8", dm8.sqlQuoter(), "UPPER");
        List<String> ddlB = DdlMigrationService.buildIndexDdls("MIG_NEW", "T_ORDER_B", "", Collections.singletonList(descIdx), "DM8", dm8.sqlQuoter(), "UPPER");
        Assertions.assertTrue(ddlA.get(0).contains("\"CREATED_AT\" DESC, \"STATUS\""));
        Assertions.assertNotEquals(ddlA.get(0).substring(0, ddlA.get(0).indexOf(" ON ")),
                ddlB.get(0).substring(0, ddlB.get(0).indexOf(" ON ")));

        // Oracle 28-digit MAXVALUE sequence clamped safely for DM8 & openGauss
        MetadataService.SequenceObjectMeta seq = new MetadataService.SequenceObjectMeta();
        seq.setSequenceName("SEQ_ORDER");
        seq.setMinValue(BigDecimal.ONE);
        seq.setMaxValue(new BigDecimal("9999999999999999999999999999"));
        seq.setIncrementBy(BigDecimal.ONE);
        seq.setCacheSize(BigDecimal.valueOf(20));
        seq.setCycle(false);
        seq.setLastNumber(BigDecimal.valueOf(10500));

        String dmSeqSql = DdlMigrationService.buildCreateSequenceDdl("\"MIG_NEW\".\"SEQ_ORDER\"", seq, "DM8", 1000L);
        Assertions.assertEquals(
                "CREATE SEQUENCE \"MIG_NEW\".\"SEQ_ORDER\" INCREMENT BY 1 START WITH 11500 MINVALUE 1 NOMAXVALUE CACHE 20 NOCYCLE",
                dmSeqSql);

        String ogSeqSql = DdlMigrationService.buildCreateSequenceDdl("\"mig_new\".\"seq_order\"", seq, "OPENGAUSS", 0L);
        Assertions.assertEquals(
                "CREATE SEQUENCE \"mig_new\".\"seq_order\" INCREMENT BY 1 START WITH 10500 MINVALUE 1 NO MAXVALUE CACHE 20 NO CYCLE",
                ogSeqSql);
    }
}
