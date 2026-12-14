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

    private Path snapshot(String name, boolean rows) throws Exception {
        Path dir = tmp.getRoot().toPath().resolve(name);
        SnapshotRunner.Options o = new SnapshotRunner.Options();
        o.outdir = dir;
        o.schemas = List.of(SCHEMA);
        o.hashes = true;
        o.rows = rows;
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
        String out = rulesOutput(SCHEMA + ".c");
        assertTrue(out, out.contains("serial_no   excluded  catalog: identity column"));
        assertTrue(out, out.contains("legacy      excluded  catalog: default nextval()"));
        assertTrue(out, out.contains("parent_ref  hashed    reference -> " + SCHEMA + ".parent.pk; hashed as id (default: hashed)"));
        assertTrue(out, out.contains("tag         hashed    default: hashed"));
        assertTrue(out, out.contains("other_id    excluded  name rule: integer id"));
        assertTrue(out, out.contains("made        excluded  name rule: date/time"));
        // no catalog: only the names count, so the generated columns are hashed again (as before 0.3)
        String off = rulesOutput("--no-catalog", SCHEMA + ".c");
        assertTrue(off, off.contains("serial_no   hashed    default: hashed"));
        // --check lists the guesses: other_id (not generated, not an FK); not parent_ref (an FK, hashed) or serial_no (generated)
        String check = rulesOutput("--check", SCHEMA + ".c");
        assertTrue(check, check.contains(SCHEMA + ".c.other_id  integer"));
        assertFalse(check, check.contains("serial_no"));
        // the frozen rules are YAML, and loading them with --no-catalog reproduces the effective rules
        String yaml = rulesOutput("--format", "registry", SCHEMA + ".c");
        assertTrue(yaml, yaml.contains("  " + SCHEMA + ".c:\n    exclude: [serial_no, legacy]\n"));
        ChurnRules frozen = ChurnRules.parse(new java.io.StringReader(yaml), "frozen.yaml").catalog(false);
        assertTrue(frozen.isChurn(SCHEMA + ".c", "serial_no", "integer", false));
        assertTrue(frozen.isChurn(SCHEMA + ".c", "legacy", "integer", false));
        assertFalse(frozen.isChurn(SCHEMA + ".c", "tag", "text", false));
        // the old command still prints its old format, with a deprecation line on stderr
        ByteArrayOutputStream o = new ByteArrayOutputStream();
        ByteArrayOutputStream e = new ByteArrayOutputStream();
        ChurnColumnsCli.run(new String[]{"--jdbc-url", System.getenv("SNAPSHOT_TEST_JDBC_URL"), SCHEMA + ".c"}, java.util.Map.of(), new PrintStream(o), new PrintStream(e));
        assertEquals(SCHEMA + "|c|serial_no;legacy;other_id;made|parent_ref;tag\n", o.toString());
        assertTrue(e.toString().contains("deprecated"));
    }

    @Test
    public void aSnapshotRecordsItsRulesAndTheCatalogSetting() throws Exception {
        catalogTables();
        Path on = snapshot("cat-on", false);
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
        Path dir = tmp.getRoot().toPath().resolve(name);
        SnapshotRunner.Options o = new SnapshotRunner.Options();
        o.outdir = dir;
        o.schemas = List.of(SCHEMA);
        o.hashes = true;
        o.catalog = false;
        new SnapshotRunner(conn, o, new PrintStream(new ByteArrayOutputStream())).run();
        return dir;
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
        assertEquals(SCHEMA + ",t,4,3,-1,3,4,1,2,id;created_at,changed,1,1,0,1,,", t);
        assertTrue(csv.contains(SCHEMA + ",gone,1,,-1,0,1,0,1,,removed,0,1,0,0,,"));
        assertTrue(csv.contains(SCHEMA + ",fresh,,2,2,2,0,2,0,,added,0,0,0,2,,"));
        assertTrue(csv.contains(SCHEMA + ",empty_t,0,0,0,0,0,0,0,,unchanged,0,0,0,0,,"));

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
