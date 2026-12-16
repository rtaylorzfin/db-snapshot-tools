package io.github.rtaylorzfin.dbsnapshot;

import org.junit.Test;

import java.io.StringReader;

import static org.junit.Assert.*;

public class ChurnRulesTest {

    /** Rules from a YAML body; the header is added so tests only show the tables. */
    private static ChurnRules rules(String tables) throws Exception {
        return ChurnRules.parse(new StringReader("version: 1\ntables:\n" + tables), "test.yaml");
    }

    private static String error(String yaml) throws Exception {
        try {
            ChurnRules.parse(new StringReader(yaml), "bad.yaml");
            fail("expected an error for: " + yaml);
            return null;
        } catch (UsageException e) {
            return e.getMessage();
        }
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
        ChurnRules r = rules("  public.t:\n    exclude: [load_name, batch]\n    include: [other_id]   # keep this one\n");
        assertTrue(r.isChurn("public.t", "load_name", "text", false));
        assertTrue(r.isChurn("public.t", "batch", "text", false));
        assertFalse(r.isChurn("public.t", "other_id", "integer", false));
        assertTrue("other tables are not affected", r.isChurn("public.u", "other_id", "integer", false));
    }

    @Test
    public void includeBeatsExcludeAndAutoRules() throws Exception {
        ChurnRules r = rules("  public.t:\n    include: [col]\n");
        assertFalse(r.isChurn("public.t", "col", "text", false));
        r = rules("  public.t:\n    include: [created_at]\n");
        assertFalse("include beats the date rule", r.isChurn("public.t", "created_at", "timestamp without time zone", false));
    }

    @Test
    public void aColumnUnderTwoRuleTypesIsAnErrorNotAGuess() throws Exception {
        String m = error("version: 1\ntables:\n  public.t:\n    exclude: [col]\n    include: [col]\n");
        assertEquals("bad.yaml:5: public.t.col is listed under exclude and include", m);
        assertTrue(error("version: 1\ntables:\n  public.t:\n    exclude: [col, col]\n").contains("exclude twice"));
    }

    @Test
    public void yamlSyntaxCommentsAndBlockLists() throws Exception {
        ChurnRules r = rules("# comment\n  public.t:   # trailing\n    exclude:\n      - a\n      - b\n    same-db: [c]\n");
        assertEquals("exclude", r.directive("public.t", "a"));
        assertEquals("exclude", r.directive("public.t", "b"));
        assertEquals("same-db", r.directive("public.t", "c"));
        assertNull(r.directive("public.t", "d"));
        assertNull(rules("").directive("public.t", "a"));
    }

    @Test
    public void strictParsingNamesTheFileAndLine() throws Exception {
        assertEquals("bad.yaml:5: unknown rule type 'exlcude' for public.t (expected exclude, include, same-db, references or key)",
                error("version: 1\ntables:\n  public.t:\n    include: [a]\n    exlcude: [b]\n"));
        assertEquals("bad.yaml:4: public.t exclude: expected a list of column names, e.g. [col1, col2]",
                error("version: 1\ntables:\n  public.t:\n    exclude: col\n"));
        assertEquals("bad.yaml:1: unsupported version '2' (this tool reads version: 1)", error("version: 2\ntables:\n"));
        assertTrue(error("tables:\n  public.t:\n    exclude: [a]\n").contains("missing 'version: 1'"));
        assertEquals("bad.yaml:3: unknown top-level key 'rulez' (expected version, tables, resolvers)",
                error("version: 1\ntables:\nrulez: {}\n"));
        assertEquals("bad.yaml:3: 'marker' is not a schema.table name", error("version: 1\ntables:\n  marker:\n    exclude: [a]\n"));
        assertEquals("bad.yaml:3: public.t: expected a mapping (key: value)", error("version: 1\ntables:\n  public.t: [a]\n"));
        assertTrue(error("").contains("empty file"));
    }

    @Test
    public void aTabAndADuplicateKeyAreErrors() throws Exception {
        String tab = error("version: 1\ntables:\n  public.t:\n\texclude: [a]\n");
        assertTrue(tab, tab.startsWith("bad.yaml:4:") && tab.contains("\\t"));
        String dup = error("version: 1\ntables:\n  public.t:\n    exclude: [a]\n  public.t:\n    exclude: [b]\n");
        assertTrue(dup, dup.startsWith("bad.yaml:") && dup.contains("duplicate"));
    }

    @Test
    public void aTsvFileIsRefusedWithAPointerToTheYamlFormat() throws Exception {
        java.nio.file.Path f = java.nio.file.Files.createTempFile("old", ".tsv");
        try {
            ChurnColumns.loadRegistry(f.toString());
            fail();
        } catch (UsageException e) {
            assertTrue(e.getMessage().contains("TSV") && e.getMessage().contains("YAML"));
        } finally {
            java.nio.file.Files.delete(f);
        }
    }

    @Test
    public void bundledRegistryExcludesTheDbLinkLoadColumns() throws Exception {
        ChurnRules r = ChurnColumns.loadRegistry("zfin");
        assertTrue(r.isChurn("public.db_link", "dblink_zdb_id", "text", false));
        assertTrue(r.isChurn("public.db_link", "dblink_info", "text", false));
        assertFalse(r.isChurn("public.db_link", "dblink_acc_num", "text", false));
        assertFalse(r.isChurn("public.db_link", "dblink_linked_recid", "text", false));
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
        String reg = "  public.ptfs:\n    same-db: [ptfs_psg_id]\n";
        ChurnRules within = rules(reg);
        assertFalse(within.isChurn("public.ptfs", "ptfs_psg_id", "integer", false));
        assertTrue(rules(reg).acrossDatabases(true).isChurn("public.ptfs", "ptfs_psg_id", "integer", false));
        assertTrue("other tables are not affected", rules(reg).acrossDatabases(true).isChurn("public.u", "x_id", "integer", false));
        assertFalse("other columns are not affected", rules(reg).acrossDatabases(true).isChurn("public.ptfs", "term", "text", false));
    }

    @Test
    public void sameDbBeatsAnAutoRuleBothWays() throws Exception {
        // an integer *_id the auto rule would drop: kept within one database, dropped across two either way
        ChurnRules r = rules("  public.t:\n    same-db: [a_id]\n");
        assertFalse(r.isChurn("public.t", "a_id", "integer", false));
        assertTrue(r.acrossDatabases(true).isChurn("public.t", "a_id", "integer", false));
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
        java.nio.file.Path f = java.nio.file.Files.createTempFile("registry", ".yaml");
        try {
            byte[] bytes = "version: 1\ntables:\n  public.t:\n    exclude: [load_name]\n".getBytes(java.nio.charset.StandardCharsets.UTF_8);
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
            ChurnColumns.loadRegistry("/no/such/registry.yaml");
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
        String reg = "  public.t:\n    same-db: [a, b]\n    exclude: [c]\n";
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

    @Test
    public void everyDecisionNamesTheRuleThatMadeIt() throws Exception {
        ChurnRules r = rules("  public.t:\n    exclude: [load]\n    include: [kept_id]\n    same-db: [grp]\n");
        assertEquals("name rule: date/time", r.decide("public.t", "d", "date", false, null).source);
        assertEquals("name rule: integer id", r.decide("public.t", "x_id", "integer", false, null).source);
        assertEquals("name rule: sole integer primary key", r.decide("public.t", "n", "integer", true, null).source);
        assertEquals("default: hashed", r.decide("public.t", "name", "text", false, null).source);
        assertEquals("rules file: exclude", r.decide("public.t", "load", "text", false, null).source);
        assertEquals("rules file: include", r.decide("public.t", "kept_id", "integer", false, null).source);
        assertTrue(r.decide("public.t", "grp", "text", false, null).source.startsWith("rules file: same-db (included within one database"));
        assertTrue(r.acrossDatabases(true).decide("public.t", "grp", "text", false, null).churn);
    }

    @Test
    public void theCatalogExcludesGeneratedColumnsTheNamesMiss() throws Exception {
        ChurnRules r = rules("");
        assertFalse("the catalog layer is opt-in", r.catalog());
        assertFalse(r.decide("public.t", "serial_no", "integer", false, "identity column").churn);
        r.catalog(true);
        ChurnRules.Decision d = r.decide("public.t", "serial_no", "integer", false, "identity column");
        assertTrue(d.churn);
        assertEquals("catalog: identity column", d.source);
        // a name rule that already caught it keeps its own source, so ZFIN's 241 nextval columns read as before
        assertEquals("name rule: integer id", r.decide("public.t", "psg_id", "integer", false, "default nextval()").source);
        // off: as in 0.2
        assertFalse(r.catalog(false).decide("public.t", "serial_no", "integer", false, "identity column").churn);
        // the rules file still has the last word
        ChurnRules keep = rules("  public.t:\n    include: [serial_no]\n");
        assertFalse(keep.decide("public.t", "serial_no", "integer", false, "identity column").churn);
    }

    private static final String RESOLVER = "resolvers:\n  obj:\n    lookup: public.otype\n    pattern: '^ZDB-([A-Z]+)-'\n    key: t\n    table: home\n    column: col\n";

    @Test
    public void referencesAndResolversAreParsed() throws Exception {
        ChurnRules r = ChurnRules.parse(new StringReader("version: 1\n" + RESOLVER + "tables:\n  public.t:\n    references:\n"
                + "      a_id: public.p.id\n      b_zdb_id: {via: obj}\n      c_id: {to: public.q.id, resolve: always}\n      d_id: {via: obj, resolve: never}\n"), "r.yaml");
        assertEquals("public.p.id", r.declaredReference("public.t", "a_id").target);
        assertEquals("auto", r.declaredReference("public.t", "a_id").resolve);
        assertEquals("obj", r.declaredReference("public.t", "b_zdb_id").via);
        assertEquals("always", r.declaredReference("public.t", "c_id").resolve);
        assertEquals("never", r.declaredReference("public.t", "d_id").resolve);
        assertNull(r.declaredReference("public.t", "zzz"));
        ChurnRules.Resolver rs = r.resolver("obj");
        assertEquals("public.otype", rs.lookup);
        assertEquals("^ZDB-([A-Z]+)-", rs.pattern);
    }

    @Test
    public void badReferencesAndResolversAreErrorsWithTheLine() throws Exception {
        String head = "version: 1\n" + RESOLVER + "tables:\n  public.t:\n    references:\n";
        assertEquals("bad.yaml:12: 'p.id' is not schema.table.column", error(head + "      a_id: p.id\n"));
        assertTrue(error(head + "      a_id: {via: nope}\n").contains("via 'nope' names no resolver (resolvers: obj)"));
        assertEquals("bad.yaml:12: public.t.a_id: give exactly one of 'to: schema.table.column' or 'via: resolver'",
                error(head + "      a_id: {to: public.p.id, via: obj}\n"));
        assertEquals("bad.yaml:12: resolve: expected auto, always or never, not 'sometimes'", error(head + "      a_id: {via: obj, resolve: sometimes}\n"));
        assertEquals("bad.yaml:12: unknown key 'so' in public.t.a_id (expected to, via, resolve)", error(head + "      a_id: {so: x}\n"));
        assertTrue(error("version: 1\nresolvers:\n  obj:\n    lookup: public.otype\n").contains("resolver obj is missing 'pattern'"));
        assertTrue(error("version: 1\nresolvers:\n  obj: {lookup: public.o, pattern: '(', key: t, table: h, column: c}\n").contains("bad pattern"));
        assertTrue(error("version: 1\nresolvers:\n  obj: {lookup: public.o, pattern: x, key: t, table: h, column: c, extra: 1}\n").contains("unknown key 'extra'"));
    }

    @Test
    public void theBundledZfinRulesDeclareTheResolverAndTheGffsReferences() throws Exception {
        ChurnRules r = ChurnColumns.loadRegistry("zfin");
        assertEquals("public.zdb_object_type", r.resolver("zfin-object").lookup);
        assertEquals("zfin-object", r.declaredReference("public.record_attribution", "recattrib_data_zdb_id").via);
        assertEquals("zfin-object", r.declaredReference("public.zdb_active_data", "zactvd_zdb_id").via);
        assertEquals("public.phenotype_observation_generated.psg_id", r.declaredReference("public.genotype_figure_fast_search", "gffs_psg_id").target);
        assertEquals("public.phenotype_source_generated.pg_id", r.declaredReference("public.genotype_figure_fast_search", "gffs_pg_id").target);
    }

    @Test
    public void aKeyIsAListOfColumnsPerTable() throws Exception {
        ChurnRules r = rules("  public.t:\n    key: [a, b]\n    exclude: [a_id]\n");
        assertEquals(java.util.List.of("a", "b"), r.keyOf("public.t"));
        assertNull(r.keyOf("public.u"));
        assertEquals("bad.yaml:4: public.t key: expected a list of column names, e.g. [col1, col2]", error("version: 1\ntables:\n  public.t:\n    key: a\n"));
        assertEquals("bad.yaml:4: public.t key lists a twice", error("version: 1\ntables:\n  public.t:\n    key: [a, a]\n"));
        assertEquals("bad.yaml:4: public.t key: the list is empty", error("version: 1\ntables:\n  public.t:\n    key: []\n"));
        ChurnRules zfin = ChurnColumns.loadRegistry("zfin");
        assertEquals(java.util.List.of("dblink_linked_recid", "dblink_acc_num", "dblink_fdbcont_zdb_id"), zfin.keyOf("public.db_link"));
        assertEquals(java.util.List.of("recattrib_data_zdb_id", "recattrib_source_zdb_id", "recattrib_source_type"), zfin.keyOf("public.record_attribution"));
    }

    @Test
    public void aResolverPatternWithJavaOnlySyntaxIsRefusedAtLoad() throws Exception {
        for (String[] c : new String[][]{{"(?<t>[A-Z]+)", "a named group"}, {"\\p{Lu}+", "the escape \\p"}, {"[A-Z]*+", "the possessive quantifier *+"}}) {
            String yaml = "version: 1\nresolvers:\n  r:\n    lookup: public.l\n    pattern: '" + c[0] + "'\n    key: k\n    table: t\n    column: c\n";
            String m = error(yaml);
            assertTrue(c[0] + ": " + m, m.contains("which is Java syntax") && m.contains(c[1]));
        }
        assertNull(ChurnRules.javaOnlySyntax("^ZDB-([A-Z]+)-"));
        assertNull(ChurnRules.javaOnlySyntax("\\d+\\+"));   // an escaped plus is not a possessive quantifier
        assertNull(ChurnRules.javaOnlySyntax("(?<=a)b"));       // lookbehind is PostgreSQL syntax too
    }

    @Test
    public void theBundledZfinRulesCountTheAssemblyColumnsAndFollowTheLinkReference() throws Exception {
        ChurnRules r = ChurnRules.parse(new StringReader(new String(ChurnColumns.bundledBytes("zfin"), java.nio.charset.StandardCharsets.UTF_8)), "zfin");
        // integer *_id columns are churn by the name rules; the bundled file makes these two content
        assertEquals("include", r.directive("public.db_link_assembly", "dbla_a_pk_id"));
        assertFalse(r.decide("public.db_link_assembly", "dbla_a_pk_id", "bigint", false, null).churn);
        assertEquals("include", r.directive("public.marker_assembly", "ma_a_pk_id"));
        assertFalse(r.decide("public.marker_assembly", "ma_a_pk_id", "bigint", false, null).churn);
        // the same column on another table is still churn
        assertTrue(r.decide("public.other_assembly", "oa_a_pk_id", "bigint", false, null).churn);
        // the link id is churn, and it points at db_link's key
        assertTrue(r.decide("public.db_link_assembly", "dbla_pk_id", "bigint", true, null).churn);
        ChurnRules.RefSpec ref = r.declaredReference("public.db_link_assembly", "dbla_dblink_zdb_id");
        assertNotNull(ref);
        assertEquals("public.db_link.dblink_zdb_id", ref.target);
        assertEquals("auto", ref.resolve);
        assertNull(r.declaredReference("public.marker_assembly", "ma_a_pk_id"));
    }
}
