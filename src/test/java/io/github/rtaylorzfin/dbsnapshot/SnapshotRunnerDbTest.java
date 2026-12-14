package io.github.rtaylorzfin.dbsnapshot;

import org.junit.After;
import org.junit.Assert;
import org.junit.Assume;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.Statement;
import java.util.List;
import java.util.Map;

import static org.junit.Assert.*;

/**
 * Snapshots and compares tables in a scratch schema of the test database (created and
 * dropped here; nothing else is touched). Runs when SNAPSHOT_TEST_JDBC_URL is set.
 */
public class SnapshotRunnerDbTest {
    private static final String SCHEMA = "snapshot_tool_test";

    @Rule
    public TemporaryFolder tmp = new TemporaryFolder();

    private Connection conn;

    @Before
    public void setUp() throws Exception {
        String url = System.getenv("SNAPSHOT_TEST_JDBC_URL");
        if (url == null || url.isEmpty()) {
            // Needs a PostgreSQL that may be written to (a scratch schema is created and dropped).
            // CI provides one as a service container and sets SNAPSHOT_TEST_REQUIRED so a missing one fails; locally, point this at a scratch database.
            if (System.getenv("SNAPSHOT_TEST_REQUIRED") != null) {
                Assert.fail("SNAPSHOT_TEST_REQUIRED is set but SNAPSHOT_TEST_JDBC_URL is not");
            }
            Assume.assumeTrue("SNAPSHOT_TEST_JDBC_URL is not set; skipping the database tests", false);
        }
        conn = DriverManager.getConnection(url);
        exec("DROP SCHEMA IF EXISTS " + SCHEMA + " CASCADE", "CREATE SCHEMA " + SCHEMA);
    }

    @After
    public void tearDown() throws Exception {
        if (conn != null) {
            exec("DROP SCHEMA IF EXISTS " + SCHEMA + " CASCADE");
            conn.close();
        }
    }

    private void exec(String... sql) throws Exception {
        try (Statement st = conn.createStatement()) {
            for (String s : sql) {
                st.execute(s);
            }
        }
    }

    /** Set by a test that wants the catalog layer (--catalog); off by default, as in the tool. */
    private boolean catalog;
    /** --reference-depth for the content snapshots of a test. */
    private int depth = References.DEFAULT_DEPTH;

    private Path snapshot(String name, boolean rows) throws Exception {
        Path dir = tmp.getRoot().toPath().resolve(name);
        SnapshotRunner.Options o = new SnapshotRunner.Options();
        o.outdir = dir;
        o.schemas = List.of(SCHEMA);
        o.hashes = true;
        o.rows = rows;
        o.catalog = catalog;
        new SnapshotRunner(conn, o, new PrintStream(new ByteArrayOutputStream())).run();
        return dir;
    }

    private Path snapshotWithRegistry(String name, boolean across) throws Exception {
        Path reg = tmp.getRoot().toPath().resolve("registry.yaml");
        Files.write(reg, ("version: 1\ntables:\n  " + SCHEMA + ".g:\n    same-db: [grp]\n").getBytes(StandardCharsets.UTF_8));
        Path dir = tmp.getRoot().toPath().resolve(name);
        SnapshotRunner.Options o = new SnapshotRunner.Options();
        o.outdir = dir;
        o.schemas = List.of(SCHEMA);
        o.hashes = true;
        o.registry = reg.toString();
        o.acrossDatabases = across;
        new SnapshotRunner(conn, o, new PrintStream(new ByteArrayOutputStream())).run();
        return dir;
    }

    @Test
    public void acrossDatabasesLeavesOutTheSameDbColumnsAndRecordsTheMode() throws Exception {
        exec("CREATE TABLE " + SCHEMA + ".g (grp int, name text)", "INSERT INTO " + SCHEMA + ".g VALUES (1,'a'),(2,'b')");
        Path within = snapshotWithRegistry("within", false);
        Path across = snapshotWithRegistry("across", true);
        assertEquals("same-db", read(within.resolve("mode.txt")).trim());
        assertEquals("across-databases", read(across.resolve("mode.txt")).trim());
        String w = Files.readAllLines(within.resolve("summary.csv")).get(1);
        String a = Files.readAllLines(across.resolve("summary.csv")).get(1);
        assertTrue(w, w.startsWith(SCHEMA + ",g,2,"));
        assertEquals("nothing excluded within one database", "", w.split(",", -1)[4]);
        assertEquals("grp", a.split(",", -1)[4]);
        assertTrue(read(across.resolve("registry.txt")).contains("same_db_left_out=" + SCHEMA + ".g:grp\n"));
        assertTrue("nothing recorded within one database", read(within.resolve("registry.txt")).contains("same_db_left_out=\n"));
        assertEquals("the raw content hash is the same in both modes",
                w.split(",")[3], a.split(",")[3]);
        assertNotEquals("the real hash differs: it was computed over different columns", w.split(",")[5], a.split(",")[5]);
        // like with like compares; unlike modes are refused
        ByteArrayOutputStream console = new ByteArrayOutputStream();
        new CompareRunner(across, snapshotWithRegistry("across2", true), tmp.getRoot().toPath().resolve("o1"), false,
                new PrintStream(console)).run();
        assertTrue(console.toString().contains("across-databases"));
        try {
            new CompareRunner(within, across, tmp.getRoot().toPath().resolve("o2"), false, new PrintStream(console)).run();
            fail();
        } catch (UsageException e) {
            assertTrue(e.getMessage().contains("different modes"));
        }
    }

    private String rulesOutput(String... args) {
        ByteArrayOutputStream o = new ByteArrayOutputStream();
        ByteArrayOutputStream e = new ByteArrayOutputStream();
        String[] full = new String[args.length + 2];
        full[0] = "--jdbc-url";
        full[1] = System.getenv("SNAPSHOT_TEST_JDBC_URL");
        System.arraycopy(args, 0, full, 2, args.length);
        int code = RulesCli.run(full, java.util.Map.of(), new PrintStream(o), new PrintStream(e));
        assertEquals(e.toString(), 0, code);
        return o.toString();
    }

    private void catalogTables() throws Exception {
        exec("CREATE TABLE " + SCHEMA + ".parent (pk integer PRIMARY KEY, name text)",
                "CREATE SEQUENCE " + SCHEMA + ".s",
                "CREATE TABLE " + SCHEMA + ".c (serial_no integer GENERATED ALWAYS AS IDENTITY, legacy integer DEFAULT nextval('"
                        + SCHEMA + ".s'), parent_ref integer REFERENCES " + SCHEMA + ".parent (pk), tag text, other_id integer, made timestamp)");
    }

    @Test
    public void rulesShowsEachColumnsRoleAndTheRuleThatDecidedIt() throws Exception {
        catalogTables();
        String out = rulesOutput("--catalog", SCHEMA + ".c");
        assertTrue(out, out.contains("serial_no   excluded  catalog: identity column"));
        assertTrue(out, out.contains("legacy      excluded  catalog: default nextval()"));
        assertTrue(out, out.contains("parent_ref  hashed    reference -> " + SCHEMA + ".parent.pk; hashed as id (default: hashed)"));
        assertTrue(out, out.contains("tag         hashed    default: hashed"));
        assertTrue(out, out.contains("other_id    excluded  name rule: integer id"));
        assertTrue(out, out.contains("made        excluded  name rule: date/time"));
        // the default has no catalog layer: only the names count, so the generated columns are hashed (as in 0.2)
        String off = rulesOutput(SCHEMA + ".c");
        assertTrue(off, off.contains("serial_no   hashed    default: hashed"));
        assertTrue(off, off.contains("parent_ref  hashed    default: hashed"));   // and a foreign key is not shown either
        // --check lists the guesses: other_id (not generated, not an FK); not parent_ref (an FK, hashed) or serial_no (generated)
        String check = rulesOutput("--check", SCHEMA + ".c");
        assertTrue(check, check.contains(SCHEMA + ".c.other_id  integer"));
        assertFalse(check, check.contains("serial_no"));
        // the frozen rules are YAML, and loading them reproduces the effective rules with or without --catalog
        String yaml = rulesOutput("--catalog", "--format", "registry", SCHEMA + ".c");
        assertTrue(yaml, yaml.contains("  " + SCHEMA + ".c:\n    exclude: [serial_no, legacy]\n"));
        ChurnRules frozen = ChurnRules.parse(new java.io.StringReader(yaml), "frozen.yaml").catalog(false);
        assertTrue(frozen.isChurn(SCHEMA + ".c", "serial_no", "integer", false));
        assertTrue(frozen.isChurn(SCHEMA + ".c", "legacy", "integer", false));
        assertFalse(frozen.isChurn(SCHEMA + ".c", "tag", "text", false));
        // the old command still prints its old format, with a deprecation line on stderr
        ByteArrayOutputStream o = new ByteArrayOutputStream();
        ByteArrayOutputStream e = new ByteArrayOutputStream();
        ChurnColumnsCli.run(new String[]{"--jdbc-url", System.getenv("SNAPSHOT_TEST_JDBC_URL"), SCHEMA + ".c"}, java.util.Map.of(), new PrintStream(o), new PrintStream(e));
        assertEquals(SCHEMA + "|c|other_id;made|serial_no;legacy;parent_ref;tag\n", o.toString());   // 0.2's output: no catalog layer
        assertTrue(e.toString().contains("deprecated"));
    }

    @Test
    public void aSnapshotRecordsItsRulesAndTheCatalogSetting() throws Exception {
        catalogTables();
        catalog = true;
        Path on = snapshot("cat-on", false);
        catalog = false;
        List<String> lines = Files.readAllLines(on.resolve("rules.tsv"));
        assertTrue(lines.contains("# catalog=on"));
        assertTrue(lines.contains(SCHEMA + ".c\tserial_no\texcluded\tcatalog: identity column\t"));
        assertTrue(lines.contains(SCHEMA + ".c\tparent_ref\thashed\tdefault: hashed\t" + SCHEMA + ".parent.pk"));
        assertTrue(read(on.resolve("registry.txt")).contains("catalog=on\n"));
        assertTrue(read(on.resolve("summary.csv")).contains(",serial_no;legacy;other_id;made,"));
        Path off = snapshotNoCatalog("cat-off");
        assertTrue(Files.readAllLines(off.resolve("rules.tsv")).contains("# catalog=off"));
        assertTrue(read(off.resolve("summary.csv")).contains(",other_id;made,"));
        try {
            new CompareRunner(on, off, tmp.getRoot().toPath().resolve("o"), false, new PrintStream(new ByteArrayOutputStream())).run();
            fail();
        } catch (UsageException e) {
            assertTrue(e.getMessage().contains("catalog on"));
        }
    }

    private Path snapshotNoCatalog(String name) throws Exception {
        return snapshot(name, false);
    }

    private Path contentSnapshot(String name, String yaml, boolean content, String... tables) throws Exception {
        Path dir = tmp.getRoot().toPath().resolve(name);
        SnapshotRunner.Options o = new SnapshotRunner.Options();
        o.outdir = dir;
        o.schemas = List.of(SCHEMA);
        o.hashes = true;
        o.rows = true;
        o.catalog = catalog;
        o.referenceDepth = depth;
        o.referencesContent = content;
        if (tables.length > 0) {
            o.tables = java.util.Arrays.stream(tables).map(x -> SCHEMA + "." + x).collect(java.util.stream.Collectors.toList());
        }
        if (yaml != null) {
            Path reg = tmp.getRoot().toPath().resolve(name + ".yaml");
            Files.write(reg, yaml.getBytes(StandardCharsets.UTF_8));
            o.registry = reg.toString();
        }
        new SnapshotRunner(conn, o, new PrintStream(new ByteArrayOutputStream())).run();
        return dir;
    }

    private String verdict(Path b, Path a, String out) throws Exception {
        return verdict(b, a, out, false);
    }

    private String verdict(Path b, Path a, String out, boolean rows) throws Exception {
        ByteArrayOutputStream console = new ByteArrayOutputStream();
        new CompareRunner(b, a, tmp.getRoot().toPath().resolve(out), rows, new PrintStream(console)).run();
        return console.toString();
    }

    /** Two independent loads of the same content assign the parent's ids in a different order. */
    @Test
    public void contentModeSeesThroughIdsAssignedInADifferentOrderAndCatchesARepointedChild() throws Exception {
        exec("CREATE TABLE " + SCHEMA + ".par (psg_id integer PRIMARY KEY, name text)",
                "CREATE TABLE " + SCHEMA + ".chi (cid integer PRIMARY KEY, psg_id integer REFERENCES " + SCHEMA + ".par (psg_id), tag text)",
                "INSERT INTO " + SCHEMA + ".par VALUES (1,'alpha'),(2,'beta')",
                "INSERT INTO " + SCHEMA + ".chi VALUES (1,1,'x'),(2,2,'y')");
        // without --catalog the foreign key psg_id -> par is not a reference: content mode leaves it an id
        Path nocat = contentSnapshot("nocat", null, true);
        assertFalse(read(nocat.resolve("rules.tsv")).contains(SCHEMA + ".chi\tpsg_id\tresolved"));
        catalog = true;   // with --catalog the foreign key is the reference
        Path c1 = contentSnapshot("c1", null, true);
        Path i1 = contentSnapshot("i1", null, false);
        // the same content, ids swapped
        exec("DELETE FROM " + SCHEMA + ".chi", "DELETE FROM " + SCHEMA + ".par",
                "INSERT INTO " + SCHEMA + ".par VALUES (1,'beta'),(2,'alpha')",
                "INSERT INTO " + SCHEMA + ".chi VALUES (1,2,'x'),(2,1,'y')");
        Path c2 = contentSnapshot("c2", null, true);
        Path i2 = contentSnapshot("i2", null, false);
        assertTrue(verdict(c1, c2, "o1"), verdict(c1, c2, "o1b").contains("VERDICT: no content added or lost"));
        assertTrue("content mode records its setting", Files.readAllLines(c1.resolve("rules.tsv")).contains("# references=content"));
        assertTrue(read(c1.resolve("rules.tsv")).contains(SCHEMA + ".chi\tpsg_id\tresolved\t"));
        // x now points at beta instead of alpha: the id alone says nothing (psg_id is excluded by name), the content does
        exec("UPDATE " + SCHEMA + ".chi SET psg_id = 1 WHERE tag = 'x'");
        Path c3 = contentSnapshot("c3", null, true);
        Path i3 = contentSnapshot("i3", null, false);
        String v = verdict(c2, c3, "o2");
        assertTrue(v, v.contains("VERDICT: content changed in 1 table: " + SCHEMA + ".chi (+1 added, -1 lost)"));
        assertTrue("id mode cannot see a re-pointed child", verdict(i2, i3, "o3").contains("VERDICT: no content added or lost"));
        // the row file shows the value the reference contributed
        assertTrue(read(c3.resolve("rows/" + SCHEMA + ".chi.rows.tsv")).startsWith("real_hash\tcid\tpsg_id\ttag\tpsg_id__ref_hash\n"));
        // different modes are refused
        try {
            verdict(c1, i1, "o4");
            fail();
        } catch (UsageException e) {
            assertTrue(e.getMessage(), e.getMessage().contains("--references=content") && e.getMessage().contains("--references=id"));
        }
        assertTrue(read(c1.resolve("references.tsv")).contains(SCHEMA + ".chi\tpsg_id\tcatalog\t"));
        assertTrue(Files.readAllLines(c1.resolve("references.tsv")).get(1).endsWith("\t0\t0\t" + SCHEMA + ".par"));
    }

    private static final String OBJ_RULES = "version: 1\nresolvers:\n  obj:\n    lookup: " + SCHEMA + ".otype\n    pattern: '^ZDB-([A-Z]+)-'\n    key: t\n    table: home\n    column: col\n"
            + "tables:\n  " + SCHEMA + ".dbl:\n    exclude: [dblink_zdb_id, dblink_info]\n"
            + "  " + SCHEMA + ".ra:\n    references:\n      data_zdb_id: {via: obj}\n";

    private void objTables() throws Exception {
        exec("CREATE TABLE " + SCHEMA + ".otype (t text, home text, col text)",
                "INSERT INTO " + SCHEMA + ".otype VALUES ('DBLINK','dbl','dblink_zdb_id'),('GENE','gene','gene_zdb_id')",
                "CREATE TABLE " + SCHEMA + ".dbl (dblink_zdb_id text PRIMARY KEY, linked text, acc text, len integer, dblink_info text)",
                "CREATE TABLE " + SCHEMA + ".gene (gene_zdb_id text PRIMARY KEY, sym text)",
                "CREATE TABLE " + SCHEMA + ".ra (ra_pk serial PRIMARY KEY, data_zdb_id text, source text)",
                "INSERT INTO " + SCHEMA + ".gene VALUES ('ZDB-GENE-1','sox')");
    }

    @Test
    public void aResolverResolvesOnlyTheTypesWhoseKeyChurnsAndCountsWhatItCannotResolve() throws Exception {
        objTables();
        exec("INSERT INTO " + SCHEMA + ".dbl VALUES ('ZDB-DBLINK-1','L1','NM_1',10,'load 1')",
                "INSERT INTO " + SCHEMA + ".ra (data_zdb_id, source) VALUES ('ZDB-DBLINK-1','A'),('ZDB-GENE-1','A'),('ZDB-DBLINK-999','A'),('odd','A'),(NULL,'A')");
        Path s = contentSnapshot("res", OBJ_RULES, true);
        String rules = read(s.resolve("rules.tsv"));
        assertTrue(rules, rules.contains(SCHEMA + ".ra\tdata_zdb_id\tresolved\tdefault: hashed\tvia obj; resolves DBLINK (key churns: " + SCHEMA + ".dbl.dblink_zdb_id excluded); keeps 1 other type as ids (key stable)"));
        String refs = read(s.resolve("references.tsv"));
        // one dangling DBLINK id, and two values the pattern or the lookup cannot place ('odd'), NULL is neither
        assertTrue(refs, refs.contains("\t1\t1\t" + SCHEMA + ".dbl\n"));
        // GENE stays a plain id: its key is not churn
        assertFalse(refs.contains(SCHEMA + ".gene.gene_zdb_id"));
    }

    private static String chainRules() {
        StringBuilder y = new StringBuilder("version: 1\ntables:\n");
        for (int i = 0; i < 3; i++) {
            y.append("  ").append(SCHEMA).append(".t").append(i).append(":\n    references:\n      next_id: ").append(SCHEMA).append(".t").append(i + 1).append(".id\n");
        }
        return y.toString();
    }

    private void chainTables() throws Exception {
        exec("CREATE TABLE " + SCHEMA + ".t3 (id integer PRIMARY KEY, v text)");
        for (int i = 2; i >= 0; i--) {
            exec("CREATE TABLE " + SCHEMA + ".t" + i + " (id integer PRIMARY KEY, next_id integer, v text)");
        }
        for (int i = 0; i < 4; i++) {
            exec("INSERT INTO " + SCHEMA + ".t" + i + (i < 3 ? " VALUES (1,1,'v" + i + "')" : " VALUES (1,'v3')"));
        }
    }

    /** --reference-depth N follows N hops: table t0 sees t1..tN, and 0 follows nothing. */
    @Test
    public void referenceDepthIsTheNumberOfHopsAndNegativeIsRefused() throws Exception {
        chainTables();
        for (int d = 0; d <= 3; d++) {
            depth = d;
            Path before = contentSnapshot("d" + d + "b", chainRules(), true, "t0", "t1", "t2", "t3");
            for (int hop = 1; hop <= 3; hop++) {
                exec("UPDATE " + SCHEMA + ".t" + hop + " SET v = v || 'x'");
                Path after = contentSnapshot("d" + d + "a" + hop, chainRules(), true, "t0", "t1", "t2", "t3");
                String v = verdict(before, after, "dv" + d + hop);
                assertEquals("depth " + d + ", change " + hop + " hop(s) away: " + v, hop <= d, v.contains(SCHEMA + ".t0 "));
                exec("UPDATE " + SCHEMA + ".t" + hop + " SET v = left(v, length(v) - 1)");
            }
        }
        for (String bad : new String[]{"-1", "x"}) {
            try {
                References.parseDepth(bad);
                fail(bad);
            } catch (UsageException e) {
                assertTrue(e.getMessage(), e.getMessage().startsWith("--reference-depth: "));
            }
        }
        assertEquals(0, References.parseDepth("0"));
    }

    /** A parent reached at the depth limit through one column must not be reused, pruned, for another column. */
    @Test
    public void aSharedParentIsPlannedPerPathSoColumnOrderCannotChangeAHash() throws Exception {
        exec("CREATE TABLE " + SCHEMA + ".r (id integer PRIMARY KEY, v text)",
                "CREATE TABLE " + SCHEMA + ".p (id integer PRIMARY KEY, r_id integer, w text)",
                "CREATE TABLE " + SCHEMA + ".q (id integer PRIMARY KEY, p_id integer, z text)",
                "CREATE TABLE " + SCHEMA + ".ta (id integer PRIMARY KEY, a_id integer, b_id integer, t text)",
                "CREATE TABLE " + SCHEMA + ".tb (id integer PRIMARY KEY, b_id integer, a_id integer, t text)",
                "INSERT INTO " + SCHEMA + ".r VALUES (1,'r1')", "INSERT INTO " + SCHEMA + ".p VALUES (1,1,'p')", "INSERT INTO " + SCHEMA + ".q VALUES (1,1,'q')",
                "INSERT INTO " + SCHEMA + ".ta VALUES (1,1,1,'t')", "INSERT INTO " + SCHEMA + ".tb VALUES (1,1,1,'t')");
        String rules = "version: 1\ntables:\n  " + SCHEMA + ".p:\n    references:\n      r_id: " + SCHEMA + ".r.id\n"
                + "  " + SCHEMA + ".q:\n    references:\n      p_id: " + SCHEMA + ".p.id\n"
                + "  " + SCHEMA + ".ta:\n    references:\n      a_id: " + SCHEMA + ".q.id\n      b_id: " + SCHEMA + ".p.id\n"
                + "  " + SCHEMA + ".tb:\n    references:\n      a_id: " + SCHEMA + ".q.id\n      b_id: " + SCHEMA + ".p.id\n";
        depth = 2;   // ta.b_id -> p (hop 1) -> r (hop 2); ta.a_id -> q (hop 1) -> p (hop 2, so p's own reference stays an id)
        Path before = contentSnapshot("memo-b", rules, true, "ta", "tb");
        exec("UPDATE " + SCHEMA + ".r SET v = 'changed'");
        Path after = contentSnapshot("memo-a", rules, true, "ta", "tb");
        String v = verdict(before, after, "memo-o");
        // r is two hops from both tables through b_id, whichever column the planner meets first
        assertTrue(v, v.contains(SCHEMA + ".ta (") && v.contains(SCHEMA + ".tb ("));
    }

    @Test
    public void aColumnNamedLikeTheInternalSortAliasDoesNotBreakContentRows() throws Exception {
        exec("CREATE TABLE " + SCHEMA + ".par2 (id integer PRIMARY KEY, name text)",
                "CREATE TABLE " + SCHEMA + ".rk (rk text, ref_id integer, rh text, kh text)",
                "INSERT INTO " + SCHEMA + ".par2 VALUES (1,'a')", "INSERT INTO " + SCHEMA + ".rk VALUES ('x',1,'y','z')");
        String rules = "version: 1\ntables:\n  " + SCHEMA + ".rk:\n    references:\n      ref_id: " + SCHEMA + ".par2.id\n";
        Path s = contentSnapshot("rk", rules, true, "rk", "par2");
        assertTrue(read(s.resolve("rows/" + SCHEMA + ".rk.rows.tsv")).startsWith("real_hash\trk\tref_id\trh\tkh\tref_id__ref_hash\n"));
    }

    @Test
    public void aResolverWorksOnANonTextColumnAndItsPatternIsCheckedByPostgreSQL() throws Exception {
        objTables();
        exec("CREATE TABLE " + SCHEMA + ".rint (pk integer PRIMARY KEY, ref integer)", "INSERT INTO " + SCHEMA + ".rint VALUES (1,7),(2,NULL)");
        exec("INSERT INTO " + SCHEMA + ".dbl VALUES ('ZDB-DBLINK-1','L1','NM_1',10,'load 1')");
        String rules = OBJ_RULES + "  " + SCHEMA + ".rint:\n    references:\n      ref: {via: obj}\n";
        Path s = contentSnapshot("rint", rules, true, "rint", "dbl", "gene", "otype");
        assertTrue(read(s.resolve("references.tsv")), read(s.resolve("references.tsv")).contains(SCHEMA + ".rint\tref\trules file\t"));
        assertTrue(read(s.resolve("references.tsv")).contains("\t0\t1\t" + SCHEMA + ".dbl\n"));   // the integer 7 is unmatched, NULL is neither
        // Java accepts an atomic group; PostgreSQL does not, and the message names the resolver and the pattern
        try {
            contentSnapshot("badpat", rules.replace("'^ZDB-([A-Z]+)-'", "'(?>ZDB)-([A-Z]+)-'"), true, "rint", "dbl", "gene", "otype");
            fail();
        } catch (UsageException e) {
            assertTrue(e.getMessage(), e.getMessage().contains("resolver obj: pattern '(?>ZDB)-([A-Z]+)-' is not a valid PostgreSQL regular expression"));
        }
    }

    private ChurnRules loadYaml(String yaml, boolean catalogLayer) throws Exception {
        return ChurnRules.parse(new java.io.StringReader(yaml), "frozen.yaml").catalog(catalogLayer);
    }

    private static String columnsOf(Map<String, ChurnRules.TableColumns> tables, ChurnRules rules) {
        StringBuilder sb = new StringBuilder();
        for (ChurnRules.TableColumns t : tables.values()) {
            sb.append(t.fqn()).append(" key=").append(t.key).append(" excluded=").append(t.excluded).append('\n');
            for (ChurnRules.ColumnInfo c : t.columns) {
                ChurnRules.RefSpec r = rules.declaredReference(t.fqn(), c.name);
                sb.append("  ").append(c.name).append(" ").append(c.excluded).append(" dir=").append("same-db".equals(rules.directive(t.fqn(), c.name)) ? "same-db" : "-")
                        .append(" ref=").append(c.references == null && r == null ? "" : r == null ? c.references : r.target + "|" + r.via + "|" + r.resolve).append('\n');
            }
        }
        return sb.toString();
    }

    /** rules --format registry must freeze everything: same-db, key, references, resolvers, odd column names. */
    @Test
    public void theExportedRulesLoadBackAsTheSameRulesEvenWithOddNames() throws Exception {
        objTables();
        exec("CREATE TABLE " + SCHEMA + ".rt (id integer GENERATED ALWAYS AS IDENTITY PRIMARY KEY, \"a:b\" integer, \"#x\" text, \"true\" text, \"it's\" text,"
                + " grp integer, gen integer GENERATED ALWAYS AS IDENTITY, kept_id integer, ref integer, tag text, made timestamp)");
        String rules = "version: 1\nresolvers:\n  obj:\n    lookup: " + SCHEMA + ".otype\n    pattern: '^ZDB-([A-Z]+)-'\n    key: t\n    table: home\n    column: col\n"
                + "tables:\n  " + SCHEMA + ".rt:\n    key: ['#x', tag]\n    exclude: ['a:b', \"it's\"]\n    include: [kept_id]\n    same-db: [grp]\n"
                + "    references:\n      ref: {via: obj, resolve: always}\n      tag: {to: " + SCHEMA + ".dbl.linked, resolve: never}\n"
                + "  " + SCHEMA + ".ra:\n    references:\n      data_zdb_id: {via: obj}\n";
        Path reg = tmp.getRoot().toPath().resolve("orig.yaml");
        Files.write(reg, rules.getBytes(StandardCharsets.UTF_8));
        for (boolean cat : new boolean[]{true, false}) {
            String[] args = cat ? new String[]{"--catalog", "--registry", reg.toString(), "--format", "registry", SCHEMA + ".rt", SCHEMA + ".ra"}
                    : new String[]{"--registry", reg.toString(), "--format", "registry", SCHEMA + ".rt", SCHEMA + ".ra"};
            String yaml = rulesOutput(args);
            for (boolean loadCatalog : new boolean[]{true, false}) {
                ChurnRules original = loadYaml(rules, cat);
                ChurnRules frozen = loadYaml(yaml, loadCatalog && cat);
                Map<String, ChurnRules.TableColumns> a = ChurnColumns.resolve(conn, List.of(), List.of(SCHEMA + ".rt", SCHEMA + ".ra"), original);
                Map<String, ChurnRules.TableColumns> b = ChurnColumns.resolve(conn, List.of(), List.of(SCHEMA + ".rt", SCHEMA + ".ra"), frozen);
                assertEquals("catalog " + cat + ", loaded with catalog " + loadCatalog + "\n" + yaml, columnsOf(a, original), columnsOf(b, frozen));
                assertEquals(original.resolvers().keySet(), frozen.resolvers().keySet());
                assertEquals(original.resolver("obj").pattern, frozen.resolver("obj").pattern);
            }
        }
        // and the quoting itself
        assertEquals("'a:b'", RulesCli.yamlScalar("a:b"));
        assertEquals("'#x'", RulesCli.yamlScalar("#x"));
        assertEquals("'true'", RulesCli.yamlScalar("true"));
        assertEquals("'it''s'", RulesCli.yamlScalar("it's"));
        assertEquals("plain_name", RulesCli.yamlScalar("plain_name"));
    }

    /** A change of the parent's rules changes every child hash, so the child is not compared either. */
    @Test
    public void aChangeInTheParentsRulesMakesTheChildNotComparedToo() throws Exception {
        chainTables();
        String rules = "version: 1\ntables:\n  " + SCHEMA + ".t0:\n    references:\n      next_id: " + SCHEMA + ".t1.id\n";
        String parentRulesChanged = rules + "  " + SCHEMA + ".t1:\n    exclude: [v]\n";
        depth = 1;
        Path before = contentSnapshot("pr-b", rules, true, "t0", "t1");
        Path after = contentSnapshot("pr-a", parentRulesChanged, true, "t0", "t1");
        String v = verdict(before, after, "pr-o");
        assertTrue(v, v.contains("not compared (rules differ) in 1 table"));
        assertTrue(v, v.contains(SCHEMA + ".t0 (rules differ: next_id is resolved -> "));
        assertTrue(v, v.contains("parent rules"));
        // the same rules in both: the child is compared
        Path same = contentSnapshot("pr-s", rules, true, "t0", "t1");
        assertTrue(verdict(before, same, "pr-o2"), verdict(before, same, "pr-o3").contains("VERDICT: no content added or lost"));
    }

    /** A NULL in a key column is no key: those rows are matched by content; a key shared by rows is reported. */
    @Test
    public void nullKeysAreMatchedByContentAndASharedKeyIsWarnedAbout() throws Exception {
        exec("CREATE TABLE " + SCHEMA + ".nk (a integer, b text, v text)",
                "INSERT INTO " + SCHEMA + ".nk VALUES (1,'x','p'),(NULL,'y','q'),(NULL,'y','r'),(2,'z','s'),(2,'z','s2')");
        String rules = "version: 1\ntables:\n  " + SCHEMA + ".nk:\n    key: [a, b]\n";
        Path reg = tmp.getRoot().toPath().resolve("nk.yaml");
        Files.write(reg, rules.getBytes(StandardCharsets.UTF_8));
        ByteArrayOutputStream console = new ByteArrayOutputStream();
        SnapshotRunner.Options o = new SnapshotRunner.Options();
        o.outdir = tmp.getRoot().toPath().resolve("nk1");
        o.schemas = List.of(SCHEMA);
        o.hashes = true;
        o.rows = true;
        o.registry = reg.toString();
        new SnapshotRunner(conn, o, new PrintStream(console)).run();
        Path before = o.outdir;
        assertTrue(console.toString(), console.toString().contains("warning: key [a,b] of " + SCHEMA + ".nk is not a key here: 2 rows have a NULL in a key column"
                + " (matched by content, not by key); 1 keys are shared by 2 rows"));
        assertTrue(read(before.resolve("rules.tsv")).contains("# keystats." + SCHEMA + ".nk=null_rows=2,duplicate_keys=1,duplicate_rows=1\n"));
        long nullLines = Files.readAllLines(before.resolve("hashes/" + SCHEMA + ".nk.key.md5")).stream().filter(l -> l.startsWith("null:")).count();
        assertEquals(2, nullLines);
        // one NULL-key row changes, and both rows of the shared key change
        exec("UPDATE " + SCHEMA + ".nk SET v = v || '!' WHERE v IN ('q','s','s2')");
        Path after = contentSnapshot("nk2", rules, false);
        String v = verdict(before, after, "nkout", true);
        // the NULL-key row is lost and added (not an update: it has no key); the shared key is ambiguous (two rows to two rows)
        assertTrue(v, v.contains(SCHEMA + ".nk (+1 added, -1 lost, 1 ambiguous key)"));
        assertTrue(v, v.contains("rows with a NULL in a key column (before/after): 2/2"));
        assertFalse(Files.exists(tmp.getRoot().toPath().resolve("nkout/rows/" + SCHEMA + ".nk.updated.tsv")));
    }

    /** The db_link + record_attribution case: a re-numbered link is unchanged, a lost attribution and a changed link are found. */
    @Test
    public void aLinkRenumberedWithTheSameContentIsUnchangedAndAChangedLinkExplainsItsAttributions() throws Exception {
        objTables();
        exec("INSERT INTO " + SCHEMA + ".dbl VALUES ('ZDB-DBLINK-1','L1','NM_1',10,'load 1'),('ZDB-DBLINK-2','L2','NM_2',20,'load 1'),('ZDB-DBLINK-3','L3','NM_3',30,'load 1')",
                "INSERT INTO " + SCHEMA + ".ra (data_zdb_id, source) VALUES ('ZDB-DBLINK-1','A'),('ZDB-DBLINK-1','B'),('ZDB-DBLINK-2','A'),('ZDB-DBLINK-3','A')");
        Path before = contentSnapshot("before", OBJ_RULES, true);
        // a second load: every link is re-created with a new id and info; L1 loses attribution B; L3's length changes
        exec("DELETE FROM " + SCHEMA + ".ra", "DELETE FROM " + SCHEMA + ".dbl",
                "INSERT INTO " + SCHEMA + ".dbl VALUES ('ZDB-DBLINK-11','L1','NM_1',10,'load 2'),('ZDB-DBLINK-12','L2','NM_2',20,'load 2'),('ZDB-DBLINK-13','L3','NM_3',33,'load 2')",
                "INSERT INTO " + SCHEMA + ".ra (data_zdb_id, source) VALUES ('ZDB-DBLINK-11','A'),('ZDB-DBLINK-12','A'),('ZDB-DBLINK-13','A')");
        Path after = contentSnapshot("after", OBJ_RULES, true);
        String v = verdict(before, after, "out");
        // db_link: L1 and L2 unchanged, L3 changed (1 lost, 1 added)
        assertTrue(v, v.contains(SCHEMA + ".dbl (+1 added, -1 lost)"));
        // record_attribution: B of L1 lost, and L3's attribution moved with its link (explained, not a separate finding)
        assertTrue(v, v.contains(SCHEMA + ".ra [may follow from changed rows it references: data_zdb_id -> " + SCHEMA + ".dbl] (+1 added, -2 lost)"));
        List<String> csv = Files.readAllLines(tmp.getRoot().toPath().resolve("out/comparison.csv"));
        assertTrue(csv.stream().anyMatch(l -> l.startsWith(SCHEMA + ",ra,") && l.endsWith("data_zdb_id -> " + SCHEMA + ".dbl,,,,,")));
    }

    @Test
    public void aCycleOrTheDepthLimitLeavesTheReferenceAnIdAndSaysSo() throws Exception {
        catalog = true;   // the cycle is made of foreign keys
        exec("CREATE TABLE " + SCHEMA + ".a (id integer PRIMARY KEY, b_id integer, v text)",
                "CREATE TABLE " + SCHEMA + ".b (id integer PRIMARY KEY, a_id integer, w text)",
                "ALTER TABLE " + SCHEMA + ".a ADD FOREIGN KEY (b_id) REFERENCES " + SCHEMA + ".b (id)",
                "ALTER TABLE " + SCHEMA + ".b ADD FOREIGN KEY (a_id) REFERENCES " + SCHEMA + ".a (id)",
                "INSERT INTO " + SCHEMA + ".b VALUES (1,NULL,'w')", "INSERT INTO " + SCHEMA + ".a VALUES (1,1,'v')");
        Path s = contentSnapshot("cyc", null, true, "a");
        assertTrue(read(s.resolve("references.tsv")), read(s.resolve("references.tsv")).contains("# note: cycle: " + SCHEMA + ".b.a_id points back into"));
    }

    @Test
    public void explicitReferencesCanBeTurnedOffForcedAndMustPointAtAUniqueKey() throws Exception {
        catalog = true;   // some of the references here are foreign keys
        exec("CREATE TABLE " + SCHEMA + ".par (code text PRIMARY KEY, name text)", "CREATE TABLE " + SCHEMA + ".nokey (code text, name text)",
                "CREATE TABLE " + SCHEMA + ".chi (cid integer PRIMARY KEY, code text REFERENCES " + SCHEMA + ".par (code), other text)",
                "INSERT INTO " + SCHEMA + ".par VALUES ('c1','one')", "INSERT INTO " + SCHEMA + ".chi VALUES (1,'c1','o')");
        // the parent's key is text, so it is stable and the foreign key is not resolved by default ...
        assertFalse(read(contentSnapshot("auto", null, true, "chi").resolve("rules.tsv")).contains("\tresolved\t"));
        // ... resolve: always forces it, and a declared entry duplicating the foreign key is one reference
        String forced = "version: 1\ntables:\n  " + SCHEMA + ".chi:\n    references:\n      code: {to: " + SCHEMA + ".par.code, resolve: always}\n";
        String rules = read(contentSnapshot("forced", forced, true, "chi").resolve("rules.tsv"));
        assertEquals(1, rules.split("chi\tcode\tresolved", -1).length - 1);
        assertTrue(rules, rules.contains("resolve: always"));
        // never turns the foreign key off even when the key churns
        String never = "version: 1\ntables:\n  " + SCHEMA + ".chi:\n    references:\n      code: {to: " + SCHEMA + ".par.code, resolve: never}\n";
        assertFalse(read(contentSnapshot("never", never, true, "chi").resolve("rules.tsv")).contains("\tresolved\t"));
        // a target without a unique key is refused, naming it
        String bad = "version: 1\ntables:\n  " + SCHEMA + ".chi:\n    references:\n      other: " + SCHEMA + ".nokey.code\n";
        try {
            contentSnapshot("bad", bad, true, "chi");
            fail();
        } catch (UsageException e) {
            assertTrue(e.getMessage(), e.getMessage().contains(SCHEMA + ".nokey.code, which is not unique"));
        }
    }

    @Test
    public void contentModeExcludesAcrossDatabases() throws Exception {
        try {
            SnapshotRunner.Options.from(CliArgs.parse(SnapshotCli.spec(), new String[]{"--outdir", "x", "--references", "content", "--across-databases"}, java.util.Map.of()));
            fail();
        } catch (UsageException e) {
            assertTrue(e.getMessage().contains("drop --across-databases"));
        }
        try {
            SnapshotRunner.Options.from(CliArgs.parse(SnapshotCli.spec(), new String[]{"--outdir", "x", "--references", "maybe"}, java.util.Map.of()));
            fail();
        } catch (UsageException e) {
            assertTrue(e.getMessage().contains("expected id or content"));
        }
    }

    private static final String KEYED_RULES = "version: 1\nresolvers:\n  obj:\n    lookup: " + SCHEMA + ".otype\n    pattern: '^ZDB-([A-Z]+)-'\n    key: t\n    table: home\n    column: col\n"
            + "tables:\n  " + SCHEMA + ".dbl:\n    key: [linked, acc]\n    exclude: [dblink_zdb_id, dblink_info]\n"
            + "  " + SCHEMA + ".ra:\n    key: [data_zdb_id, source]\n    references:\n      data_zdb_id: {via: obj}\n";

    /** CSVDiff's db_link + record_attribution case, from the natural-keys design (acceptance test). */
    @Test
    public void naturalKeysReproduceTheCsvDiffDbLinkAndRecordAttributionCase() throws Exception {
        objTables();
        exec("INSERT INTO " + SCHEMA + ".dbl VALUES ('ZDB-DBLINK-1','L1','NM_1',10,'load 1'),('ZDB-DBLINK-2','L2','NM_2',20,'load 1'),('ZDB-DBLINK-3','L3','NM_3',30,'load 1')",
                "INSERT INTO " + SCHEMA + ".ra (data_zdb_id, source) VALUES ('ZDB-DBLINK-1','A'),('ZDB-DBLINK-1','B'),('ZDB-DBLINK-2','A'),('ZDB-DBLINK-3','A')");
        Path before = contentSnapshot("kbefore", KEYED_RULES, true);
        assertTrue(Files.isRegularFile(before.resolve("hashes/" + SCHEMA + ".dbl.key.md5")));
        assertTrue(read(before.resolve("rules.tsv")).contains("# key." + SCHEMA + ".dbl=linked,acc\n"));
        // the second load: every link gets a new id and info; L1 loses attribution B; L2 only re-numbered; L3's length changes
        exec("DELETE FROM " + SCHEMA + ".ra", "DELETE FROM " + SCHEMA + ".dbl",
                "INSERT INTO " + SCHEMA + ".dbl VALUES ('ZDB-DBLINK-11','L1','NM_1',10,'load 2'),('ZDB-DBLINK-12','L2','NM_2',20,'load 2'),('ZDB-DBLINK-13','L3','NM_3',33,'load 2')",
                "INSERT INTO " + SCHEMA + ".ra (data_zdb_id, source) VALUES ('ZDB-DBLINK-11','A'),('ZDB-DBLINK-12','A'),('ZDB-DBLINK-13','A')");
        Path after = contentSnapshot("kafter", KEYED_RULES, true);
        String v = verdict(before, after, "kout", true);
        assertTrue(v, v.contains("VERDICT: content changed in 2 tables: " + SCHEMA + ".dbl (~1 updated), " + SCHEMA + ".ra (-1 lost)"));
        Path out = tmp.getRoot().toPath().resolve("kout");
        // the length change is one updated row that names the column and shows both values
        assertEquals("linked\tacc\tcolumn\tbefore\tafter\nL3\tNM_3\tlen\t30\t33\n", read(out.resolve("rows/" + SCHEMA + ".dbl.updated.tsv")));
        // the lost attribution is B of L1 (shown with what its data id resolved to); the re-numbered link and its attribution are unchanged
        List<String> removed = Files.readAllLines(out.resolve("rows/" + SCHEMA + ".ra.removed.tsv"));
        assertEquals(2, removed.size());
        assertTrue(removed.get(1), removed.get(1).contains("\tZDB-DBLINK-1\tB\t"));
        assertFalse(Files.exists(out.resolve("rows/" + SCHEMA + ".ra.added.tsv")));
        assertFalse("L3's attribution follows its link's key, so it is not reported", Files.exists(out.resolve("rows/" + SCHEMA + ".ra.updated.tsv")));
        List<String> csv = Files.readAllLines(out.resolve("comparison.csv"));
        assertTrue(csv.stream().anyMatch(l -> l.startsWith(SCHEMA + ",dbl,") && l.endsWith(",\"linked,acc\",1,0,,")));
        assertTrue(csv.stream().anyMatch(l -> l.startsWith(SCHEMA + ",ra,") && l.endsWith(",\"data_zdb_id,source\",0,0,,")));
    }

    @Test
    public void aKeyOnAnExcludedColumnIsRefusedAndTwoRowsWithTheSameKeyAreAmbiguous() throws Exception {
        exec("CREATE TABLE " + SCHEMA + ".k (id integer PRIMARY KEY, name text, v text)", "INSERT INTO " + SCHEMA + ".k VALUES (1,'n','a'),(2,'n','b')");
        String bad = "version: 1\ntables:\n  " + SCHEMA + ".k:\n    key: [id]\n";
        try {
            contentSnapshot("badkey", bad, false);
            fail();
        } catch (UsageException e) {
            assertTrue(e.getMessage(), e.getMessage().contains("key column id is excluded (name rule: integer id)"));
        }
        // key [name] is not unique: both rows share it, so a change in both is an ambiguous group, not two guesses
        String rules = "version: 1\ntables:\n  " + SCHEMA + ".k:\n    key: [name]\n";
        Path b = contentSnapshot("amb1", rules, false);
        exec("UPDATE " + SCHEMA + ".k SET v = v || '2'");
        Path a = contentSnapshot("amb2", rules, false);
        String v = verdict(b, a, "aout", true);
        assertTrue(v, v.contains(SCHEMA + ".k (1 ambiguous key)"));
        List<String> amb = Files.readAllLines(tmp.getRoot().toPath().resolve("aout/rows/" + SCHEMA + ".k.ambiguous.tsv"));
        assertEquals(5, amb.size());
        assertTrue(amb.get(0).startsWith("side\tid\t"));
    }

    @Test
    public void snapshotKeepsAByteIdenticalCopyOfTheRulesAndPrintsTheRulesLine() throws Exception {
        exec("CREATE TABLE " + SCHEMA + ".p (v text)", "INSERT INTO " + SCHEMA + ".p VALUES ('a')");
        // a file: copied byte for byte, comments and odd spacing included
        String yaml = "# mine\nversion: 1\n\ntables:   # none\n  " + SCHEMA + ".p:\n    exclude:   [ v ]\n";
        ByteArrayOutputStream console = new ByteArrayOutputStream();
        Path dir = tmp.getRoot().toPath().resolve("file-rules");
        Path reg = tmp.getRoot().toPath().resolve("mine.yaml");
        Files.write(reg, yaml.getBytes(StandardCharsets.UTF_8));
        SnapshotRunner.Options o = new SnapshotRunner.Options();
        o.outdir = dir;
        o.schemas = List.of(SCHEMA);
        o.registry = reg.toString();
        new SnapshotRunner(conn, o, new PrintStream(console)).run();
        assertArrayEquals(Files.readAllBytes(reg), Files.readAllBytes(dir.resolve("rules.yaml")));
        String sha = ChurnColumns.sha256(Files.readAllBytes(reg)).substring(0, 12);
        assertTrue(console.toString(), console.toString().startsWith("Rules: " + reg + " (sha256 " + sha + ")\n"));
        assertTrue(read(dir.resolve("registry.txt")).contains("origin=file\n"));

        // bundled: the copy is the jar's file
        console.reset();
        dir = tmp.getRoot().toPath().resolve("bundled-rules");
        o = new SnapshotRunner.Options();
        o.outdir = dir;
        o.schemas = List.of(SCHEMA);
        o.registry = "zfin";
        new SnapshotRunner(conn, o, new PrintStream(console)).run();
        assertArrayEquals(ChurnColumns.bundledBytes("zfin"), Files.readAllBytes(dir.resolve("rules.yaml")));
        assertTrue(console.toString(), console.toString().startsWith("Rules: zfin (bundled in the jar, sha256 "
                + ChurnColumns.sha256(ChurnColumns.bundledBytes("zfin")).substring(0, 12) + "; see 'registries show zfin')\n"));
        assertTrue(read(dir.resolve("registry.txt")).contains("origin=bundled\n"));

        // none: a comment-only file and "automatic only"
        console.reset();
        dir = tmp.getRoot().toPath().resolve("no-rules");
        o = new SnapshotRunner.Options();
        o.outdir = dir;
        o.schemas = List.of(SCHEMA);
        new SnapshotRunner(conn, o, new PrintStream(console)).run();
        assertEquals(SnapshotRunner.NO_RULES_TEXT, read(dir.resolve("rules.yaml")));
        assertTrue(console.toString(), console.toString().startsWith("Rules: automatic only\n"));
    }

    private Path snapshotWithRulesFile(String name, String yaml) throws Exception {
        Path reg = tmp.getRoot().toPath().resolve(name + ".yaml");
        Files.write(reg, yaml.getBytes(StandardCharsets.UTF_8));
        Path dir = tmp.getRoot().toPath().resolve(name);
        SnapshotRunner.Options o = new SnapshotRunner.Options();
        o.outdir = dir;
        o.schemas = List.of(SCHEMA);
        o.hashes = true;
        o.registry = reg.toString();
        new SnapshotRunner(conn, o, new PrintStream(new ByteArrayOutputStream())).run();
        return dir;
    }

    /** Like public.db_link: text ids and an info text with a load timestamp, re-created by every load. */
    @Test
    public void rowsDifferingOnlyInTheExcludedLoadColumnsCompareAsIdentical() throws Exception {
        String rules = "version: 1\ntables:\n  " + SCHEMA + ".dbl:\n    exclude: [dblink_zdb_id, dblink_info]\n";
        exec("CREATE TABLE " + SCHEMA + ".dbl (dblink_zdb_id text, dblink_acc_num text, dblink_info text)",
                "INSERT INTO " + SCHEMA + ".dbl VALUES ('ZDB-DBLINK-1','NM_1','uncurated: NCBI gene load 2026-12-10 a'),"
                        + "('ZDB-DBLINK-2','NM_2','uncurated: NCBI gene load 2026-12-10 a')");
        Path before = snapshotWithRulesFile("dbl-before", rules);
        exec("DELETE FROM " + SCHEMA + ".dbl",
                "INSERT INTO " + SCHEMA + ".dbl VALUES ('ZDB-DBLINK-77','NM_1','uncurated: NCBI gene load 2026-12-11 a'),"
                        + "('ZDB-DBLINK-78','NM_2','uncurated: NCBI gene load 2026-12-11 a')");
        Path after = snapshotWithRulesFile("dbl-after", rules);
        String row = Files.readAllLines(after.resolve("summary.csv")).get(1);
        assertTrue(row, row.contains("dblink_zdb_id;dblink_info"));
        ByteArrayOutputStream console = new ByteArrayOutputStream();
        new CompareRunner(before, after, tmp.getRoot().toPath().resolve("dbl-out"), false, new PrintStream(console)).run();
        assertTrue(console.toString(), console.toString().contains("no content added or lost"));
        // a real difference in a column that still counts is found
        exec("UPDATE " + SCHEMA + ".dbl SET dblink_acc_num = 'NM_9' WHERE dblink_acc_num = 'NM_2'");
        Path changed = snapshotWithRulesFile("dbl-changed", rules);
        console.reset();
        new CompareRunner(after, changed, tmp.getRoot().toPath().resolve("dbl-out2"), false, new PrintStream(console)).run();
        assertTrue(console.toString(), console.toString().contains("content changed in 1 table"));
    }

    @Test
    public void snapshotOutputIsGroupWritableIncludingNewParents() throws Exception {
        exec("CREATE TABLE " + SCHEMA + ".p (v text)", "INSERT INTO " + SCHEMA + ".p VALUES ('a')");
        Path dir = tmp.getRoot().toPath().resolve("deep/er/snap");
        SnapshotRunner.Options o = new SnapshotRunner.Options();
        o.outdir = dir;
        o.schemas = List.of(SCHEMA);
        o.rows = true;
        o.hashes = true;
        new SnapshotRunner(conn, o, new PrintStream(new ByteArrayOutputStream())).run();
        for (Path p : new Path[]{tmp.getRoot().toPath().resolve("deep"), tmp.getRoot().toPath().resolve("deep/er"), dir,
                dir.resolve("hashes"), dir.resolve("rows"), dir.resolve("summary.csv"), dir.resolve("mode.txt"),
                dir.resolve("hashes/" + SCHEMA + ".p.md5"), dir.resolve("rows/" + SCHEMA + ".p.rows.tsv")}) {
            assertTrue(p + " should be group writable",
                    Files.getPosixFilePermissions(p).contains(java.nio.file.attribute.PosixFilePermission.GROUP_WRITE));
        }
    }

    private static List<String> sortedBody(Path p) throws Exception {
        List<String> lines = Files.readAllLines(p);
        return lines.subList(1, lines.size()).stream().sorted().collect(java.util.stream.Collectors.toList());
    }

    private static String read(Path p) throws Exception {
        return new String(Files.readAllBytes(p), StandardCharsets.UTF_8);
    }

    @Test
    public void snapshotThenCompareFindsTheRealChanges() throws Exception {
        // t has a column named x, which a row alias called x would shadow
        exec("CREATE TABLE " + SCHEMA + ".t (id serial PRIMARY KEY, created_at timestamp DEFAULT now(), name text, x text)",
                "INSERT INTO " + SCHEMA + ".t (name, x) VALUES ('a','1'),('a','1'),('b', E'tab\\there\\nnl\\\\bs'),('c','3')",
                "CREATE TABLE " + SCHEMA + ".gone (v text)", "INSERT INTO " + SCHEMA + ".gone VALUES ('g')",
                "CREATE TABLE " + SCHEMA + ".empty_t (v text)");
        Path before = snapshot("before", true);
        Path again = snapshot("again", true);

        List<String> summary = Files.readAllLines(before.resolve("summary.csv"));
        assertEquals(SnapshotRunner.SUMMARY_HEADER, summary.get(0));
        assertEquals(4, summary.size());
        assertTrue(summary.get(1).startsWith(SCHEMA + ",empty_t,0,,,"));
        assertTrue(summary.get(2).startsWith(SCHEMA + ",gone,1,"));
        assertTrue(summary.get(3).startsWith(SCHEMA + ",t,4,"));
        assertTrue("id and created_at are churn", summary.get(3).contains(",id;created_at,"));
        assertEquals("a snapshot of unchanged data is repeatable", summary, Files.readAllLines(again.resolve("summary.csv")));
        assertEquals(4, Files.readAllLines(before.resolve("hashes/" + SCHEMA + ".t.md5")).size());
        assertEquals("real_hash\tid\tcreated_at\tname\tx", Files.readAllLines(before.resolve("rows/" + SCHEMA + ".t.rows.tsv")).get(0));
        assertTrue("tab, newline and backslash are escaped in the row file",
                read(before.resolve("rows/" + SCHEMA + ".t.rows.tsv")).contains("tab\\there\\nnl\\\\bs"));

        // rebuild t with new ids and timestamps, edit one row, drop a duplicate, add a table
        exec("UPDATE " + SCHEMA + ".t SET id = id + 1000, created_at = now() + interval '1 day'",
                "UPDATE " + SCHEMA + ".t SET x = '33' WHERE name = 'c'",
                "DELETE FROM " + SCHEMA + ".t WHERE ctid = (SELECT ctid FROM " + SCHEMA + ".t WHERE name = 'a' LIMIT 1)",
                "DROP TABLE " + SCHEMA + ".gone",
                "CREATE TABLE " + SCHEMA + ".fresh (v text)", "INSERT INTO " + SCHEMA + ".fresh VALUES ('f1'),('f2')");
        Path after = snapshot("after", true);
        Path out = tmp.getRoot().toPath().resolve("out");
        new CompareRunner(before, after, out, true, new PrintStream(new ByteArrayOutputStream())).run();

        List<String> csv = Files.readAllLines(out.resolve("comparison.csv"));
        String t = csv.stream().filter(l -> l.startsWith(SCHEMA + ",t,")).findFirst().get();
        // 4 rows -> 3; every raw hash changed (new ids), but only 2 real changes: the edit (1 added, 1 removed)
        // and the lost duplicate (1 removed, a duplicate copy)
        assertEquals(SCHEMA + ",t,4,3,-1,3,4,1,2,id;created_at,changed,1,1,0,1,,,,,,,,", t);
        assertTrue(csv.contains(SCHEMA + ",gone,1,,-1,0,1,0,1,,removed,0,1,0,0,,,,,,,,"));
        assertTrue(csv.contains(SCHEMA + ",fresh,,2,2,2,0,2,0,,added,0,0,0,2,,,,,,,,"));
        assertTrue(csv.contains(SCHEMA + ",empty_t,0,0,0,0,0,0,0,,unchanged,0,0,0,0,,,,,,,,"));

        List<String> added = Files.readAllLines(out.resolve("rows/" + SCHEMA + ".t.added.tsv"));
        assertEquals(2, added.size());   // header + the edited row
        assertTrue(added.get(1).endsWith("\tc\t33"));
        List<String> removed = Files.readAllLines(out.resolve("rows/" + SCHEMA + ".t.removed.tsv"));
        assertEquals(3, removed.size()); // header + the old 'c' row + one of the two 'a' rows
        assertEquals("one of two identical rows is gone", 1, removed.stream().filter(l -> l.contains("\ta\t1")).count());
        assertEquals("the row with a tab and a newline did not change", 0, removed.stream().filter(l -> l.contains("tab\\there")).count());
        // rows are in hash order, not insertion order
        assertEquals(List.of("f1", "f2"), sortedBody(out.resolve("rows/" + SCHEMA + ".fresh.added.tsv")));
        assertEquals("v", Files.readAllLines(out.resolve("rows/" + SCHEMA + ".fresh.added.tsv")).get(0));
        assertEquals("v\ng\n", read(out.resolve("rows/" + SCHEMA + ".gone.removed.tsv")));
        assertFalse(Files.exists(out.resolve("rows/" + SCHEMA + ".empty_t.added.tsv")));
    }

    @Test
    public void unknownTableAndExistingSnapshotAreRefused() throws Exception {
        exec("CREATE TABLE " + SCHEMA + ".t (v text)");
        SnapshotRunner.Options o = new SnapshotRunner.Options();
        o.outdir = tmp.getRoot().toPath().resolve("s");
        o.tables = List.of(SCHEMA + ".nope");
        try {
            new SnapshotRunner(conn, o, new PrintStream(new ByteArrayOutputStream())).run();
            fail();
        } catch (UsageException e) {
            assertTrue(e.getMessage().contains("no such table"));
        }
        o.tables = List.of(SCHEMA + ".t");
        new SnapshotRunner(conn, o, new PrintStream(new ByteArrayOutputStream())).run();
        try {
            new SnapshotRunner(conn, o, new PrintStream(new ByteArrayOutputStream())).run();
            fail();
        } catch (UsageException e) {
            assertTrue(e.getMessage().contains("--force"));
        }
        o.force = true;
        new SnapshotRunner(conn, o, new PrintStream(new ByteArrayOutputStream())).run();
    }
}
