package io.github.rtaylorzfin.dbsnapshot;

import org.junit.Test;

import java.io.StringReader;

import static org.junit.Assert.*;

public class ChurnRulesTest {

    private static ChurnRules rules(String registry) throws Exception {
        return ChurnRules.parse(new StringReader(registry));
    }

    @Test
    public void autoRules() throws Exception {
        ChurnRules r = rules("");
        assertTrue(r.isChurn("public.t", "created", "timestamp without time zone", false));
        assertTrue(r.isChurn("public.t", "d", "date", false));
        assertTrue(r.isChurn("public.t", "tm", "time with time zone", false));
        assertTrue(r.isChurn("public.t", "id", "integer", false));
        assertTrue(r.isChurn("public.t", "other_id", "bigint", false));
        assertTrue(r.isChurn("public.t", "anything", "integer", true));        // sole integer PK
        assertFalse(r.isChurn("public.t", "anything", "text", true));          // text PK is a real key
        assertFalse(r.isChurn("public.t", "mrkr_zdb_id", "text", false));
        assertFalse(r.isChurn("public.t", "other_id", "text", false));         // ZDB ids are text
        assertFalse(r.isChurn("public.t", "identity", "integer", false));      // not id / *_id
        assertFalse(r.isChurn("public.t", "paid", "integer", false));          // ends in "id" without underscore
    }

    @Test
    public void registryExcludeAddsAndIncludeRescues() throws Exception {
        ChurnRules r = rules("public.t exclude load_name,batch\npublic.t include other_id # keep this one\n");
        assertTrue(r.isChurn("public.t", "load_name", "text", false));
        assertTrue(r.isChurn("public.t", "batch", "text", false));
        assertFalse(r.isChurn("public.t", "other_id", "integer", false));
        assertTrue("other tables are not affected", r.isChurn("public.u", "other_id", "integer", false));
    }

    @Test
    public void includeBeatsExcludeAndAutoRules() throws Exception {
        ChurnRules r = rules("public.t exclude col\npublic.t include col\n");
        assertFalse(r.isChurn("public.t", "col", "text", false));
        r = rules("public.t include created_at\n");
        assertFalse("include beats the date rule", r.isChurn("public.t", "created_at", "timestamp without time zone", false));
        // the same column listed both ways: the later line wins
        r = rules("public.t include col\npublic.t exclude col\n");
        assertTrue(r.isChurn("public.t", "col", "text", false));
    }

    @Test
    public void registrySyntax() throws Exception {
        ChurnRules r = rules("# comment only\n\n   \npublic.t\texclude\ta,b   # trailing comment\nbadline exclude\n");
        assertEquals("exclude", r.directive("public.t", "a"));
        assertEquals("exclude", r.directive("public.t", "b"));
        assertNull(r.directive("badline", "exclude"));
    }

    @Test
    public void bundledRegistryLoads() throws Exception {
        // ZFIN's registry is bundled in the jar as "zfin"
        ChurnRules r = ChurnColumns.loadRegistry("zfin");
        assertEquals("include", r.directive("public.entrez_gene", "eg_acc_num"));
        assertFalse(r.isChurn("public.entrez_gene", "eg_acc_num", "integer", true));
    }

    @Test
    public void tableColumnsListsAreSemicolonSeparated() {
        ChurnRules.TableColumns tc = new ChurnRules.TableColumns("public", "t");
        tc.excluded.add("id");
        tc.excluded.add("created");
        tc.meaningful.add("name");
        assertEquals("id;created", tc.excludedList());
        assertEquals("name", tc.meaningfulList());
        assertEquals("public.t", tc.fqn());
    }

    @Test
    public void sameDbLineIsIncludedWithinOneDatabaseAndExcludedAcrossDatabases() throws Exception {
        String reg = "public.ptfs same-db ptfs_psg_id\n";
        ChurnRules within = rules(reg);
        assertFalse(within.isChurn("public.ptfs", "ptfs_psg_id", "integer", false));
        assertTrue(rules(reg).acrossDatabases(true).isChurn("public.ptfs", "ptfs_psg_id", "integer", false));
        assertTrue("other tables are not affected", rules(reg).acrossDatabases(true).isChurn("public.u", "x_id", "integer", false));
        assertFalse("other columns are not affected", rules(reg).acrossDatabases(true).isChurn("public.ptfs", "term", "text", false));
    }

    @Test
    public void sameDbBeatsAnAutoRuleBothWays() throws Exception {
        // an integer *_id the auto rule would drop: kept within one database, dropped across two either way
        ChurnRules r = rules("public.t same-db a_id\n");
        assertFalse(r.isChurn("public.t", "a_id", "integer", false));
        assertTrue(r.acrossDatabases(true).isChurn("public.t", "a_id", "integer", false));
    }

    @Test
    public void aLaterLineOverridesSameDb() throws Exception {
        ChurnRules r = rules("public.t same-db c\npublic.t exclude c\n").acrossDatabases(false);
        assertTrue(r.isChurn("public.t", "c", "text", false));
        ChurnRules r2 = rules("public.t same-db c\npublic.t include c\n").acrossDatabases(true);
        assertFalse(r2.isChurn("public.t", "c", "text", false));
    }

    @Test
    public void anUnknownLineTypeIsAnErrorNotSilentlyIgnored() throws Exception {
        try {
            rules("public.t samedb c\n");
            fail();
        } catch (UsageException e) {
            assertTrue(e.getMessage().contains("samedb"));
        }
    }

    @Test
    public void theBundledRegistryTreatsThePhenotypeIdsAsDescribed() throws Exception {
        ChurnRules within = ChurnColumns.loadRegistry("zfin");
        assertFalse(within.isChurn("public.pheno_term_fast_search", "ptfs_psg_id", "integer", false));
        assertTrue("gffs ids are churn by the auto rule in every mode",
                within.isChurn("public.genotype_figure_fast_search", "gffs_psg_id", "integer", false));
        assertTrue(within.isChurn("public.genotype_figure_fast_search", "gffs_pg_id", "integer", false));
        ChurnRules across = ChurnColumns.loadRegistry("zfin").acrossDatabases(true);
        assertTrue(across.isChurn("public.pheno_term_fast_search", "ptfs_psg_id", "integer", false));
        assertTrue(across.isChurn("public.genotype_figure_fast_search", "gffs_psg_id", "integer", false));
        assertFalse("the other registry includes are unaffected",
                across.isChurn("public.expression_term_fast_search", "etfs_xpatres_pk_id", "integer", false));
    }

    @Test
    public void noRegistryMeansTheAutomaticRulesOnly() throws Exception {
        ChurnRules r = ChurnColumns.loadRegistry(null);
        assertEquals("none", r.registryName());
        assertEquals(ChurnColumns.sha256(new byte[0]), r.registrySha256());
        assertNull(r.directive("public.entrez_gene", "eg_acc_num"));
        assertTrue("auto rules still apply", r.isChurn("public.entrez_gene", "eg_acc_num", "integer", true));
        assertEquals("none", ChurnColumns.loadRegistry("").registryName());
    }

    @Test
    public void aRegistryRecordsItsNameAndTheHashOfItsContents() throws Exception {
        ChurnRules zfin = ChurnColumns.loadRegistry("zfin");
        assertEquals("zfin", zfin.registryName());
        assertTrue(zfin.registrySha256().matches("[0-9a-f]{64}"));
        java.nio.file.Path f = java.nio.file.Files.createTempFile("registry", ".tsv");
        try {
            byte[] bytes = "public.t exclude load_name\n".getBytes(java.nio.charset.StandardCharsets.UTF_8);
            java.nio.file.Files.write(f, bytes);
            ChurnRules r = ChurnColumns.loadRegistry(f.toString());
            assertEquals(f.toString(), r.registryName());
            assertEquals(ChurnColumns.sha256(bytes), r.registrySha256());
            assertNotEquals(zfin.registrySha256(), r.registrySha256());
            assertTrue(r.isChurn("public.t", "load_name", "text", false));
        } finally {
            java.nio.file.Files.delete(f);
        }
    }

    @Test
    public void aMissingRegistryFileIsAUsageError() throws Exception {
        try {
            ChurnColumns.loadRegistry("/no/such/registry.tsv");
            fail();
        } catch (UsageException e) {
            assertTrue(e.getMessage().contains("registry not found"));
        }
    }

    @Test
    public void theBundledZfinRegistryIsTheOneShippedWithTheOriginalTools() throws Exception {
        // pinned: changing ZFIN's rules is a new release, and this reminds whoever does it
        assertEquals("include", ChurnColumns.loadRegistry("zfin").directive("public.sequence_feature_chromosome_location_generated", "sfclg_fdb_db_id"));
        assertEquals("same-db", ChurnColumns.loadRegistry("zfin").directive("public.pheno_term_fast_search", "ptfs_psg_id"));
    }

    @Test
    public void sameDbLeftOutListsOnlyThoseColumnsAndOnlyAcrossDatabases() throws Exception {
        String reg = "public.t same-db a,b\npublic.t exclude c\n";
        java.util.List<String> excluded = java.util.List.of("a", "c", "x");
        assertTrue(rules(reg).sameDbLeftOut("public.t", excluded).isEmpty());
        assertEquals(java.util.List.of("a"), rules(reg).acrossDatabases(true).sameDbLeftOut("public.t", excluded));
    }

    @Test
    public void theColumnSeamDecidesHowAMeaningfulColumnEntersTheHash() {
        assertEquals("ROW(\"a\",\"b\")", SnapshotRunner.rowExpr("public.t", java.util.List.of("a", "b"), ColumnSql.PLAIN));
        assertEquals("ROW(lookup(public.t.a),lookup(public.t.b))", SnapshotRunner.rowExpr("public.t", java.util.List.of("a", "b"),
                (table, col) -> "lookup(" + table + "." + col + ")"));
    }
}
