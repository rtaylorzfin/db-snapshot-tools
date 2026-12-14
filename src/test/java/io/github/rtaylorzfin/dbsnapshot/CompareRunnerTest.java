package io.github.rtaylorzfin.dbsnapshot;

import org.apache.commons.csv.CSVFormat;
import org.apache.commons.csv.CSVParser;
import org.apache.commons.csv.CSVPrinter;
import org.apache.commons.csv.CSVRecord;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.StringWriter;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.Assert.*;

/** Compares hand-made snapshot directories; no database needed. */
public class CompareRunnerTest {

    @Rule
    public TemporaryFolder tmp = new TemporaryFolder();

    private static void write(Path p, String s) throws IOException {
        Files.createDirectories(p.getParent());
        Files.write(p, s.getBytes(StandardCharsets.ISO_8859_1));
    }

    private Path snapshot(String name, String summaryRows, String... fileAndContent) throws IOException {
        Path d = tmp.getRoot().toPath().resolve(name);
        write(d.resolve("summary.csv"), SnapshotRunner.SUMMARY_HEADER + "\n" + summaryRows);
        Files.createDirectories(d.resolve("hashes"));
        for (int i = 0; i < fileAndContent.length; i += 2) {
            write(d.resolve(fileAndContent[i]), fileAndContent[i + 1]);
        }
        return d;
    }

    private List<String> compare(Path before, Path after, Path out, boolean rows) throws IOException {
        ByteArrayOutputStream console = new ByteArrayOutputStream();
        new CompareRunner(before, after, out, rows, new PrintStream(console)).run();
        return Files.readAllLines(out.resolve("comparison.csv"));
    }

    @Test
    public void realChurnIgnoresRowsThatOnlyGotNewIds() throws IOException {
        // t: 3 rows each side. Raw hashes all differ (new ids), real hashes differ in one row.
        Path b = snapshot("b",
                "public,t,3,rawB,id,realB\npublic,same,2,h,,h\n",
                "hashes/public.t.md5", "r1\nr2\nr3\n",
                "hashes/public.t.real.md5", "k1\nk2\nk3\n",
                "rows/public.t.rows.tsv", "real_hash\tid\tname\nk1\t1\talpha\nk2\t2\tbeta\nk3\t3\tgamma\n",
                "hashes/public.same.md5", "h1\nh2\n");
        Path a = snapshot("a",
                "public,t,3,rawA,id,realA\npublic,same,2,h,,h\n",
                "hashes/public.t.md5", "s1\ns2\ns3\n",
                "hashes/public.t.real.md5", "k1\nk2\nk4\n",
                "rows/public.t.rows.tsv", "real_hash\tid\tname\nk1\t11\talpha\nk2\t12\tbeta\nk4\t14\tdelta\n",
                "hashes/public.same.md5", "h1\nh2\n");
        Path out = tmp.getRoot().toPath().resolve("out");
        List<String> csv = compare(b, a, out, true);

        assertEquals("schema_name,table_name,before_count,after_count,delta,rows_added,rows_removed,"
                + "real_rows_added,real_rows_removed,excluded_cols,status,"
                + "dup_copies_removed,content_lost,dup_copies_added,content_added,judged_without,not_compared,changed_via,key,updated,ambiguous,null_key_rows,schema_note", csv.get(0));
        assertEquals("changed table sorts first", "public,t,3,3,0,3,3,1,1,id,changed,0,1,0,1,,,,,,,,", csv.get(1));
        assertEquals("public,same,2,2,0,0,0,0,0,,unchanged,0,0,0,0,,,,,,,,", csv.get(2));
        assertEquals("id\tname\n14\tdelta\n", read(out.resolve("rows/public.t.added.tsv")));
        assertEquals("id\tname\n3\tgamma\n", read(out.resolve("rows/public.t.removed.tsv")));
        assertFalse(Files.exists(out.resolve("rows/public.same.added.tsv")));
    }

    @Test
    public void losingOneOfTwoIdenticalRowsListsOneRow() throws IOException {
        Path b = snapshot("b", "public,d,2,x,,x\n",
                "hashes/public.d.md5", "aa\naa\n",
                "rows/public.d.rows.tsv", "real_hash\tv\naa\tsame\naa\tsame\n");
        Path a = snapshot("a", "public,d,1,y,,y\n",
                "hashes/public.d.md5", "aa\n",
                "rows/public.d.rows.tsv", "real_hash\tv\naa\tsame\n");
        Path out = tmp.getRoot().toPath().resolve("out");
        List<String> csv = compare(b, a, out, true);
        assertEquals("public,d,2,1,-1,0,1,0,1,,changed,1,0,0,0,,,,,,,,", csv.get(1));
        assertEquals("v\nsame\n", read(out.resolve("rows/public.d.removed.tsv")));
        assertFalse(Files.exists(out.resolve("rows/public.d.added.tsv")));
    }

    @Test
    public void aTableOnOneSideOnlyIsAddedOrRemoved() throws IOException {
        Path b = snapshot("b", "public,gone,2,g,,g\n",
                "hashes/public.gone.md5", "g1\ng2\n",
                "rows/public.gone.rows.tsv", "real_hash\tv\ng1\tone\ng2\ttwo\n");
        Path a = snapshot("a", "public,new,1,n,,n\n",
                "hashes/public.new.md5", "n1\n",
                "rows/public.new.rows.tsv", "real_hash\tv\nn1\tfresh\n");
        Path out = tmp.getRoot().toPath().resolve("out");
        List<String> csv = compare(b, a, out, true);
        assertEquals("public,gone,2,,-2,0,2,0,2,,removed,0,2,0,0,,,,,,,,", csv.get(1));
        assertEquals("public,new,,1,1,1,0,1,0,,added,0,0,0,1,,,,,,,,", csv.get(2));
        assertEquals("v\none\ntwo\n", read(out.resolve("rows/public.gone.removed.tsv")));
        assertEquals("v\nfresh\n", read(out.resolve("rows/public.new.added.tsv")));
    }

    @Test
    public void differentExcludedColumnsMakeRealChurnUnavailable() throws IOException {
        Path b = snapshot("b", "public,t,1,x,id,r1\n", "hashes/public.t.md5", "a\n", "hashes/public.t.real.md5", "k\n");
        Path a = snapshot("a", "public,t,1,y,id;ts,r2\n", "hashes/public.t.md5", "b\n", "hashes/public.t.real.md5", "k\n");
        List<String> csv = compare(b, a, tmp.getRoot().toPath().resolve("out"), true);
        assertEquals("public,t,1,1,0,1,1,,,id;ts,changed,,,,,,,,,,,,", csv.get(1));
    }

    @Test
    public void withoutHashDirsTheReportIsCountsOnly() throws IOException {
        Path b = tmp.getRoot().toPath().resolve("b");
        Path a = tmp.getRoot().toPath().resolve("a");
        write(b.resolve("summary.csv"), SnapshotRunner.SUMMARY_HEADER + "\npublic,t,5,x,,x\npublic,u,1,q,,q\n");
        write(a.resolve("summary.csv"), SnapshotRunner.SUMMARY_HEADER + "\npublic,t,9,y,,y\npublic,u,1,q,,q\n");
        List<String> csv = compare(b, a, tmp.getRoot().toPath().resolve("out"), true);
        assertEquals("schema_name,table_name,before_count,after_count,delta,real_status,excluded_cols,status", csv.get(0));
        assertEquals("public,t,5,9,4,changed,,changed", csv.get(1));
        assertEquals("public,u,1,1,0,unchanged,,unchanged", csv.get(2));
    }

    @Test
    public void csvIsWrittenWithNewlinesAndQuotesOnlyWhenNeeded() throws IOException {
        StringWriter sw = new StringWriter();
        try (CSVPrinter p = new CSVPrinter(sw, SnapshotRunner.CSV_FORMAT)) {
            p.printRecord("public", "marker", 12L, null, "", "id;created", "with,comma", "say \"hi\"", "l1\nl2");
        }
        assertEquals("public,marker,12,,,id;created,\"with,comma\",\"say \"\"hi\"\"\",\"l1\nl2\"\n", sw.toString());
    }

    @Test
    public void summaryFieldsWithCommaQuoteAndLineBreakSurviveTheRoundTrip() throws IOException {
        String awkward = "a,b \"q\"\nz";
        Path b = tmp.getRoot().toPath().resolve("b");
        Path a = tmp.getRoot().toPath().resolve("a");
        for (Path d : new Path[]{b, a}) {
            StringWriter sw = new StringWriter();
            try (CSVPrinter p = new CSVPrinter(sw, SnapshotRunner.CSV_FORMAT)) {
                p.printRecord((Object[]) SnapshotRunner.SUMMARY_HEADER.split(","));
                p.printRecord("public", "t", 5, "x", awkward, "x");
                p.printRecord("public", "u", 1, "q", "", "q");
            }
            write(d.resolve("summary.csv"), sw.toString());
        }
        Path out = tmp.getRoot().toPath().resolve("out");
        compare(b, a, out, false);
        String raw = read(out.resolve("comparison.csv"));
        assertFalse("no carriage returns", raw.contains("\r"));
        assertTrue(raw.contains("\"a,b \"\"q\"\"\nz\""));
        try (CSVParser p = CSVFormat.DEFAULT.builder().setHeader().setSkipHeaderRecord(true).get().parse(new java.io.StringReader(raw))) {
            List<CSVRecord> recs = p.getRecords();
            assertEquals(2, recs.size());
            assertEquals(awkward, recs.get(0).get("excluded_cols"));
            assertEquals("", recs.get(1).get("excluded_cols"));
        }
    }

    @Test
    public void summaryColumnsAreReadByNameNotPosition() throws IOException {
        Path b = tmp.getRoot().toPath().resolve("b");
        Path a = tmp.getRoot().toPath().resolve("a");
        write(b.resolve("summary.csv"), "table_name,schema_name,content_hash,row_count\nt,public,x,5\n");
        write(a.resolve("summary.csv"), "table_name,schema_name,content_hash,row_count\nt,public,y,9\n");
        List<String> csv = compare(b, a, tmp.getRoot().toPath().resolve("out"), false);
        assertEquals("public,t,5,9,4,n/a,,changed", csv.get(1));
    }

    @Test
    public void snapshotsTakenInDifferentModesAreRefusedAndNothingIsWritten() throws IOException {
        Path b = snapshot("b", "public,t,1,x,,x\n");
        Path a = snapshot("a", "public,t,1,x,,x\n");
        write(a.resolve("mode.txt"), "across-databases\n");
        Path out = tmp.getRoot().toPath().resolve("out");
        try {
            compare(b, a, out, true);
            fail();
        } catch (UsageException e) {
            assertTrue(e.getMessage().contains("before: same-db"));
            assertTrue(e.getMessage().contains("after: across-databases"));
        }
        assertFalse(Files.exists(out.resolve("comparison.csv")));
    }

    @Test
    public void matchingModesCompareAndASnapshotWithoutModeFileIsSameDb() throws IOException {
        Path b = snapshot("b", "public,t,1,x,,x\n");               // no mode.txt: an older snapshot
        Path a = snapshot("a", "public,t,1,x,,x\n");
        write(a.resolve("mode.txt"), "same-db\n");
        assertEquals("same-db", SnapshotRunner.readMode(b));
        assertEquals(2, compare(b, a, tmp.getRoot().toPath().resolve("out"), true).size());
        Path c = snapshot("c", "public,t,1,x,,x\n");
        Path d = snapshot("d", "public,t,1,x,,x\n");
        write(c.resolve("mode.txt"), "across-databases\n");
        write(d.resolve("mode.txt"), "across-databases\n");
        assertEquals(2, compare(c, d, tmp.getRoot().toPath().resolve("out2"), true).size());
    }

    @Test
    public void snapshotsTakenWithDifferentRegistriesAreRefused() throws IOException {
        Path b = snapshot("b", "public,t,1,x,,x\n");
        Path a = snapshot("a", "public,t,1,x,,x\n");
        write(b.resolve("registry.txt"), "name=zfin\nsha256=aaaaaaaaaaaaaaaaaaaaaaaa\n");
        write(a.resolve("registry.txt"), "name=my.tsv\nsha256=bbbbbbbbbbbbbbbbbbbbbbbb\n");
        write(b.resolve("rules.yaml"), "version: 1\n");
        Path out = tmp.getRoot().toPath().resolve("out");
        try {
            compare(b, a, out, true);
            fail();
        } catch (UsageException e) {
            // names both snapshots' rules.yaml, so they can be diffed; one is missing here (an older snapshot)
            assertTrue(e.getMessage(), e.getMessage().contains("diff " + b.resolve("rules.yaml") + " (no " + a.resolve("rules.yaml") + ": taken with an older version)"));
            assertTrue(e.getMessage(), e.getMessage().contains("different rules"));
            assertTrue(e.getMessage().contains("zfin sha256 aaaaaaaaaaaa"));
            assertTrue(e.getMessage().contains("my.tsv sha256 bbbbbbbbbbbb"));
        }
        assertFalse(Files.exists(out.resolve("comparison.csv")));
    }

    @Test
    public void oneSnapshotWithoutARecordedRegistryIsRefusedButTwoWithoutAreCompared() throws IOException {
        Path b = snapshot("b", "public,t,1,x,,x\n");
        Path a = snapshot("a", "public,t,1,x,,x\n");
        assertEquals(2, compare(b, a, tmp.getRoot().toPath().resolve("out"), true).size());
        write(a.resolve("registry.txt"), "name=none\nsha256=e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855\n");
        try {
            compare(b, a, tmp.getRoot().toPath().resolve("out2"), true);
            fail();
        } catch (UsageException e) {
            assertTrue(e.getMessage().contains("before: not recorded"));
        }
    }

    @Test
    public void theSameRegistryContentsUnderDifferentNamesCompare() throws IOException {
        Path b = snapshot("b", "public,t,1,x,,x\n");
        Path a = snapshot("a", "public,t,1,x,,x\n");
        write(b.resolve("registry.txt"), "name=zfin\nsha256=abc123\n");
        write(a.resolve("registry.txt"), "name=/tmp/copy.tsv\nsha256=abc123\n");
        assertEquals(2, compare(b, a, tmp.getRoot().toPath().resolve("out"), true).size());
    }

    private static String lines(String key, int n) {
        return (key + "\n").repeat(n);
    }

    private String verdictOf(Path b, Path a) throws IOException {
        ByteArrayOutputStream console = new ByteArrayOutputStream();
        new CompareRunner(b, a, tmp.newFolder().toPath().resolve("o"), true, new PrintStream(console)).run();
        String[] l = console.toString().trim().split("\n");
        return l[l.length - 1];
    }

    @Test
    public void realChurnIsSplitIntoDuplicateCopiesAndContent() throws IOException {
        Path b = snapshot("b", "public,t,6,x,,x\n",
                "hashes/public.t.md5", lines("k1", 3) + "k2\nk3\nk5\n");
        Path a = snapshot("a", "public,t,4,y,,y\n",
                "hashes/public.t.md5", "k1\nk5\n" + lines("k4", 2));
        List<String> csv = compare(b, a, tmp.getRoot().toPath().resolve("out"), false);
        assertTrue(csv.get(0).endsWith(",dup_copies_removed,content_lost,dup_copies_added,content_added,judged_without,not_compared,changed_via,key,updated,ambiguous,null_key_rows,schema_note"));
        // k1 lost 2 of 3 copies (duplicate), k2 and k3 are gone (content lost), k4 x2 is new content
        assertEquals("public,t,6,4,-2,2,4,2,4,,changed,2,2,0,2,,,,,,,,", csv.get(1));
        assertEquals("VERDICT: content changed in 1 table: public.t (+2 added, -2 lost)", verdictOf(b, a));
    }

    @Test
    public void onlyDuplicateCopiesMeansNoContentChange() throws IOException {
        Path b = snapshot("b", "public,t,4,x,,x\n", "hashes/public.t.md5", lines("a", 3) + "b\n");
        Path a = snapshot("a", "public,t,2,y,,y\n", "hashes/public.t.md5", "a\nb\n");
        assertEquals("VERDICT: no content added or lost; 2 duplicate copies removed (public.t)", verdictOf(b, a));
        assertEquals("VERDICT: no content added or lost; 2 duplicate copies added (public.t)", verdictOf(a, b));
        Path same = snapshot("same", "public,t,2,y,,y\n", "hashes/public.t.md5", "a\nb\n");
        assertEquals("VERDICT: no content added or lost", verdictOf(a, same));
    }

    @Test
    public void aTableAddedOrRemovedIsContentChange() throws IOException {
        Path b = snapshot("b", "public,t,1,x,,x\n", "hashes/public.t.md5", "a\n");
        Path a = snapshot("a", "public,t,1,x,,x\npublic,u,3,z,,z\n", "hashes/public.t.md5", "a\n", "hashes/public.u.md5", "1\n2\n3\n");
        assertEquals("VERDICT: content changed in 1 table: public.u (+3 added)", verdictOf(b, a));
        assertEquals("VERDICT: content changed in 1 table: public.u (-3 lost)", verdictOf(a, b));
    }

    @Test
    public void withoutHashesTheVerdictSaysItCannotTell() throws IOException {
        Path b = tmp.getRoot().toPath().resolve("b");
        Path a = tmp.getRoot().toPath().resolve("a");
        write(b.resolve("summary.csv"), SnapshotRunner.SUMMARY_HEADER + "\npublic,t,5,x,,x\n");
        write(a.resolve("summary.csv"), SnapshotRunner.SUMMARY_HEADER + "\npublic,t,9,y,,y\n");
        assertTrue(verdictOf(b, a).startsWith("VERDICT: not determined, the snapshots have no hashes/"));
        assertEquals("VERDICT: no table changed (counts and content hashes only; snapshots have no hashes/)", verdictOf(b, b));
    }

    @Test
    public void expectNoContentChangeDecidesTheExitStatus() throws IOException {
        Path lost = snapshot("lost", "public,t,2,x,,x\n", "hashes/public.t.md5", "a\nb\n");
        Path less = snapshot("less", "public,t,1,y,,y\n", "hashes/public.t.md5", "a\n");
        Path dups = snapshot("dups", "public,t,3,x,,x\n", "hashes/public.t.md5", "a\na\nb\n");
        Path out = tmp.getRoot().toPath().resolve("out");
        java.util.function.BiFunction<Path[], Boolean, Integer> run = (p, expect) -> {
            java.util.List<String> args = new java.util.ArrayList<>(List.of("--before", p[0].toString(), "--after", p[1].toString(), "--out", out.toString()));
            if (expect) {
                args.add("--expect-no-content-change");
            }
            return CompareCli.run(args.toArray(new String[0]), java.util.Map.of(), new PrintStream(new ByteArrayOutputStream()), new PrintStream(new ByteArrayOutputStream()));
        };
        assertEquals("content lost, flag given", Integer.valueOf(1), run.apply(new Path[]{lost, less}, true));
        assertEquals("content lost, no flag: information, not a test", Integer.valueOf(0), run.apply(new Path[]{lost, less}, false));
        assertEquals("only duplicate copies, flag given", Integer.valueOf(0), run.apply(new Path[]{dups, lost}, true));
    }

    @Test
    public void acrossDatabasesVerdictAdmitsWhatItCouldNotSee() throws IOException {
        // ptfs-like table: with the same-db id left out, a row lost from one statement pairs off with another
        Path b = snapshot("b", "public.t,3,x,ptfs_psg_id,x\n".replace("public.t,", "public,t,"),
                "hashes/public.t.md5", "r1\nr2\nr3\n", "hashes/public.t.real.md5", lines("k", 199) + "j\n");
        Path a = snapshot("a", "public,t,3,y,ptfs_psg_id,y\n",
                "hashes/public.t.md5", "s1\ns2\ns3\n", "hashes/public.t.real.md5", "k\nj\n");
        for (Path d : new Path[]{b, a}) {
            write(d.resolve("mode.txt"), "across-databases\n");
            write(d.resolve("registry.txt"), "name=zfin\nsha256=abc\nsame_db_left_out=public.t:ptfs_psg_id\n");
        }
        List<String> csv = compare(b, a, tmp.getRoot().toPath().resolve("out"), false);
        assertTrue(csv.get(1), csv.get(1).endsWith(",198,0,0,0,ptfs_psg_id,,,,,,,"));
        assertEquals("VERDICT: no content added or lost at the level compared; 198 duplicate copies removed (public.t [judged without ptfs_psg_id])",
                verdictOf(b, a));
        ByteArrayOutputStream console = new ByteArrayOutputStream();
        new CompareRunner(b, a, tmp.getRoot().toPath().resolve("out3"), false, new PrintStream(console)).run();
        assertTrue(console.toString().contains("judged without ptfs_psg_id"));
        // the same data from a same-db pair carries no such qualification
        Path b2 = snapshot("b2", "public,t,3,x,ptfs_psg_id,x\n", "hashes/public.t.md5", "r1\nr2\nr3\n", "hashes/public.t.real.md5", lines("k", 199) + "j\n");
        Path a2 = snapshot("a2", "public,t,3,y,ptfs_psg_id,y\n", "hashes/public.t.md5", "s1\ns2\ns3\n", "hashes/public.t.real.md5", "k\nj\n");
        assertEquals("VERDICT: no content added or lost; 198 duplicate copies removed (public.t)", verdictOf(b2, a2));
    }

    @Test
    public void outputIsWritableByTheGroupIncludingNewParents() throws IOException {
        Path b = snapshot("b", "public,t,2,x,,x\n", "hashes/public.t.md5", "a\nb\n", "rows/public.t.rows.tsv", "real_hash\tv\na\t1\nb\t2\n");
        Path a = snapshot("a", "public,t,1,y,,y\n", "hashes/public.t.md5", "a\n", "rows/public.t.rows.tsv", "real_hash\tv\na\t1\n");
        Path out = tmp.getRoot().toPath().resolve("deep/er/out");
        compare(b, a, out, true);
        for (Path d : new Path[]{tmp.getRoot().toPath().resolve("deep"), tmp.getRoot().toPath().resolve("deep/er"), out, out.resolve("rows")}) {
            assertTrue(d + " should be group writable", Files.getPosixFilePermissions(d).contains(java.nio.file.attribute.PosixFilePermission.GROUP_WRITE));
        }
        assertTrue(Files.getPosixFilePermissions(out.resolve("comparison.csv")).contains(java.nio.file.attribute.PosixFilePermission.GROUP_WRITE));
        assertTrue(Files.getPosixFilePermissions(out.resolve("rows/public.t.removed.tsv")).contains(java.nio.file.attribute.PosixFilePermission.GROUP_WRITE));
    }

    @Test
    public void aDirectoryWithoutASummaryIsRefused() throws IOException {
        Path empty = tmp.newFolder("empty").toPath();
        Path ok = snapshot("ok", "");
        try {
            compare(empty, ok, tmp.getRoot().toPath().resolve("out"), true);
            fail();
        } catch (UsageException e) {
            assertTrue(e.getMessage().contains("not a snapshot directory"));
        }
    }

    private static String read(Path p) throws IOException {
        return new String(Files.readAllBytes(p), StandardCharsets.ISO_8859_1);
    }

    @Test
    public void compareStatesTheRulesOfBothSidesAndTheMismatchNamesTheFiles() throws IOException {
        Path b = snapshot("b", "public,t,1,x,,x\n");
        Path a = snapshot("a", "public,t,1,x,,x\n");
        String sha = "47b1396578681bde0dd26ed40e698067bd4ba0592a320edce9608cdaf1aa1841";
        write(b.resolve("registry.txt"), "name=zfin\nsha256=" + sha + "\norigin=bundled\n");
        write(a.resolve("registry.txt"), "name=zfin\nsha256=" + sha + "\norigin=bundled\n");
        ByteArrayOutputStream console = new ByteArrayOutputStream();
        new CompareRunner(b, a, tmp.getRoot().toPath().resolve("o"), true, new PrintStream(console)).run();
        String text = console.toString();
        assertTrue(text, text.contains("Rules (before): zfin (bundled in the jar, sha256 47b139657868; see 'registries show zfin')"));
        assertTrue(text, text.contains("Rules (after):  zfin (bundled in the jar, sha256 47b139657868; see 'registries show zfin')"));

        // a file and no rules at all
        write(a.resolve("registry.txt"), "name=/p/mine.yaml\nsha256=" + "b".repeat(64) + "\norigin=file\n");
        write(b.resolve("registry.txt"), "name=none\nsha256=" + "c".repeat(64) + "\norigin=none\n");
        write(a.resolve("rules.yaml"), "version: 1\n");
        write(b.resolve("rules.yaml"), "# automatic rules only\n");
        try {
            new CompareRunner(b, a, tmp.getRoot().toPath().resolve("o2"), true, new PrintStream(console)).run();
            fail();
        } catch (UsageException e) {
            assertTrue(e.getMessage(), e.getMessage().contains("before: none sha256 cccccccccccc, after: /p/mine.yaml sha256 bbbbbbbbbbbb"));
            assertTrue(e.getMessage(), e.getMessage().contains("diff " + b.resolve("rules.yaml") + " " + a.resolve("rules.yaml")));
        }
        // old snapshots without origin= are still understood
        write(a.resolve("registry.txt"), "name=zfin\nsha256=" + sha + "\n");
        assertEquals("bundled", SnapshotRunner.readRegistry(a)[2]);
        write(a.resolve("registry.txt"), "name=my.yaml\nsha256=" + sha + "\n");
        assertEquals("file", SnapshotRunner.readRegistry(a)[2]);
    }

    private static String rulesTsv(String catalog, String registrySha, String... lines) {
        return "# db-snapshot-tools rules.tsv\n# catalog=" + catalog + "\n# registry_sha256=" + registrySha + "\n"
                + "table\tcolumn\trole\tsource\treferences\n" + String.join("\n", lines) + "\n";
    }

    private ByteArrayOutputStream console = new ByteArrayOutputStream();

    @Test
    public void aTableWhoseRulesDifferIsNotComparedAndTheOthersAre() throws IOException {
        String rows = "public,a,1,x,,x\npublic,b,1,x,,x\n";
        String changedRows = "public,a,1,y,,y\npublic,b,1,y,,y\n";
        Path b = snapshot("b", rows, "hashes/public.a.md5", "h1\n", "hashes/public.b.md5", "h1\n");
        Path a = snapshot("a", changedRows, "hashes/public.a.md5", "h2\n", "hashes/public.b.md5", "h2\n");
        write(b.resolve("registry.txt"), "name=zfin\nsha256=" + "a".repeat(64) + "\n");
        write(a.resolve("registry.txt"), "name=zfin\nsha256=" + "b".repeat(64) + "\n");
        write(b.resolve("rules.tsv"), rulesTsv("on", "a".repeat(64), "public.a\tv\thashed\tdefault\t", "public.b\tv\thashed\tdefault\t"));
        write(a.resolve("rules.tsv"), rulesTsv("on", "b".repeat(64), "public.a\tv\texcluded\trules file: exclude\t", "public.b\tv\thashed\tdefault\t"));
        CompareRunner.Verdict v = new CompareRunner(b, a, tmp.getRoot().toPath().resolve("o"), false, new PrintStream(console)).run();
        String text = console.toString();
        // a registry SHA mismatch does not refuse when both snapshots recorded their rules
        assertTrue(text, text.contains("a table whose rules differ is not compared"));
        assertTrue(text, text.contains("VERDICT: content changed in 1 table: public.b (+1 added, -1 lost); not compared (rules differ) in 1 table: "
                + "public.a (rules differ: v is hashed in before, excluded in after)"));
        assertTrue(v.contentChanged);
        List<String> csv = Files.readAllLines(tmp.getRoot().toPath().resolve("o/comparison.csv"));
        assertTrue(csv.stream().anyMatch(l -> l.startsWith("public,a,") && l.endsWith("\"rules differ: v is hashed in before, excluded in after\",,,,,,")));
    }

    @Test
    public void aTableWithIdenticalRawContentIsUnchangedWhateverItsRules() throws IOException {
        Path b = snapshot("b", "public,a,1,x,,x\n", "hashes/public.a.md5", "h1\n");
        Path a = snapshot("a", "public,a,1,x,,x\n", "hashes/public.a.md5", "h1\n");
        write(b.resolve("rules.tsv"), rulesTsv("on", "a".repeat(64), "public.a\tv\thashed\tdefault\t"));
        write(a.resolve("rules.tsv"), rulesTsv("on", "b".repeat(64), "public.a\tv\texcluded\trules file: exclude\t"));
        CompareRunner.Verdict v = new CompareRunner(b, a, tmp.getRoot().toPath().resolve("o"), false, new PrintStream(console)).run();
        assertFalse(v.contentChanged);
        assertTrue(console.toString(), console.toString().contains("VERDICT: no content added or lost"));
    }

    @Test
    public void snapshotsThatDifferInTheCatalogSettingAreRefusedAsAWhole() throws IOException {
        Path b = snapshot("b", "public,a,1,x,,x\n");
        Path a = snapshot("a", "public,a,1,x,,x\n");
        write(b.resolve("rules.tsv"), rulesTsv("on", "a".repeat(64), "public.a\tv\thashed\tdefault\t"));
        write(a.resolve("rules.tsv"), rulesTsv("off", "a".repeat(64), "public.a\tv\thashed\tdefault\t"));
        try {
            new CompareRunner(b, a, tmp.getRoot().toPath().resolve("o"), false, new PrintStream(console)).run();
            fail();
        } catch (UsageException e) {
            assertTrue(e.getMessage(), e.getMessage().contains("before: catalog on, after: catalog off"));
        }
    }

    private Path keyedSnapshot(String name, String hash, String keyLines, String rows) throws IOException {
        Path d = snapshot(name, "public,t,3," + hash + ",," + hash + "\n", "hashes/public.t.md5", "a\nb\n",
                "hashes/public.t.key.md5", keyLines, "rows/public.t.rows.tsv", rows);
        write(d.resolve("rules.tsv"), "# catalog=on\n# key.public.t=k\ntable\tcolumn\trole\tsource\treferences\n");
        return d;
    }

    @Test
    public void aKeyedTableReportsUpdatedLostAddedAndAmbiguousApart() throws IOException {
        String head = "real_hash\tk\tv\tw\n";
        // keys: K1 same; K2 updated (v changes); K3 lost; K4 added; K5 ambiguous (2 before-rows, 1 after-row, all different)
        Path b = keyedSnapshot("b", "x", "K1\tr1\nK2\tr2\nK3\tr3\nK5\tr5a\nK5\tr5b\n",
                head + "r1\t1\ta\tx\nr2\t2\tbefore\ty\nr3\t3\tgone\tz\nr5a\t5\tp\tq\nr5b\t5\tr\ts\n");
        Path a = keyedSnapshot("a", "y", "K1\tr1\nK2\tr2x\nK4\tr4\nK5\tr5c\n",
                head + "r1\t1\ta\tx\nr2x\t2\tafter\ty\nr4\t4\tnew\tn\nr5c\t5\tt\tu\n");
        write(b.resolve("hashes/public.t.real.md5"), "r1\nr2\nr3\nr5a\nr5b\n");
        write(a.resolve("hashes/public.t.real.md5"), "r1\nr2x\nr4\nr5c\n");
        Path out = tmp.getRoot().toPath().resolve("o");
        CompareRunner.Verdict v = new CompareRunner(b, a, out, true, new PrintStream(console)).run();
        assertTrue(console.toString(), console.toString().contains("VERDICT: content changed in 1 table: public.t (+1 added, -1 lost, ~1 updated, 1 ambiguous key)"));
        assertTrue(v.contentChanged);
        List<String> csv = Files.readAllLines(out.resolve("comparison.csv"));
        assertTrue(csv.get(0), csv.get(0).endsWith(",not_compared,changed_via,key,updated,ambiguous,null_key_rows,schema_note"));
        assertTrue(csv.get(1), csv.get(1).endsWith(",,,k,1,1,,"));
        assertEquals("k\tcolumn\tbefore\tafter\n2\tv\tbefore\tafter\n", new String(Files.readAllBytes(out.resolve("rows/public.t.updated.tsv")), StandardCharsets.ISO_8859_1));
        assertEquals("k\tv\tw\n3\tgone\tz\n", new String(Files.readAllBytes(out.resolve("rows/public.t.removed.tsv")), StandardCharsets.ISO_8859_1));
        assertEquals("k\tv\tw\n4\tnew\tn\n", new String(Files.readAllBytes(out.resolve("rows/public.t.added.tsv")), StandardCharsets.ISO_8859_1));
        List<String> amb = Files.readAllLines(out.resolve("rows/public.t.ambiguous.tsv"));
        assertEquals(List.of("side\tk\tv\tw", "before\t5\tp\tq", "before\t5\tr\ts", "after\t5\tt\tu"), amb);
    }

    @Test
    public void extraCopiesOfAKeyedRowAreDuplicateCopiesNotUpdates() throws IOException {
        Path b = keyedSnapshot("b", "x", "K1\tr1\nK1\tr1\nK1\tr1\nK2\tr2\n", "real_hash\tk\tv\nr1\t1\ta\nr1\t1\ta\nr1\t1\ta\nr2\t2\tb\n");
        Path a = keyedSnapshot("a", "y", "K1\tr1\nK2\tr2\nK2\tr2\n", "real_hash\tk\tv\nr1\t1\ta\nr2\t2\tb\nr2\t2\tb\n");
        write(b.resolve("hashes/public.t.real.md5"), "r1\nr1\nr1\nr2\n");
        write(a.resolve("hashes/public.t.real.md5"), "r1\nr2\nr2\n");
        new CompareRunner(b, a, tmp.getRoot().toPath().resolve("o"), true, new PrintStream(console)).run();
        assertTrue(console.toString(), console.toString().contains("VERDICT: no content added or lost; 2 duplicate copies removed (public.t); 1 duplicate copy added (public.t)"));
    }

    @Test
    public void aKeyThatDiffersBetweenTheSnapshotsMakesTheTableNotCompared() throws IOException {
        Path b = keyedSnapshot("b", "x", "K1\tr1\n", "real_hash\tk\nr1\t1\n");
        Path a = keyedSnapshot("a", "y", "K1\tr1x\n", "real_hash\tk\nr1x\t1\n");
        write(a.resolve("rules.tsv"), "# catalog=on\n# key.public.t=k,v\ntable\tcolumn\trole\tsource\treferences\n");
        new CompareRunner(b, a, tmp.getRoot().toPath().resolve("o"), true, new PrintStream(console)).run();
        assertTrue(console.toString(), console.toString().contains("not compared (rules differ) in 1 table: public.t (rules differ: key is [k] in before, [k,v] in after)"));
    }

    @Test
    public void duplicateCopiesDoNotHideAnUpdate() throws IOException {
        // K1 had two identical rows X; one of them became Z: one update X -> Z, the other X is unchanged
        Path b = keyedSnapshot("b", "x", "K1\tX\nK1\tX\n", "real_hash\tk\tv\nX\t1\ta\nX\t1\ta\n");
        Path a = keyedSnapshot("a", "y", "K1\tX\nK1\tZ\n", "real_hash\tk\tv\nX\t1\ta\nZ\t1\tb\n");
        write(b.resolve("hashes/public.t.real.md5"), "X\nX\n");
        write(a.resolve("hashes/public.t.real.md5"), "X\nZ\n");
        Path out = tmp.getRoot().toPath().resolve("o");
        new CompareRunner(b, a, out, true, new PrintStream(console)).run();
        assertTrue(console.toString(), console.toString().contains("VERDICT: content changed in 1 table: public.t (~1 updated)"));
        assertEquals("k\tcolumn\tbefore\tafter\n1\tv\ta\tb\n", new String(Files.readAllBytes(out.resolve("rows/public.t.updated.tsv")), StandardCharsets.ISO_8859_1));
        // three copies of X become X and Z: the update, and the third copy is noted
        Path b3 = keyedSnapshot("b3", "x", "K1\tX\nK1\tX\nK1\tX\n", "real_hash\tk\tv\nX\t1\ta\nX\t1\ta\nX\t1\ta\n");
        write(b3.resolve("hashes/public.t.real.md5"), "X\nX\nX\n");
        console.reset();
        new CompareRunner(b3, a, tmp.getRoot().toPath().resolve("o3"), false, new PrintStream(console)).run();
        assertTrue(console.toString(), console.toString().contains("public.t (~1 updated, 1 duplicate copy removed)"));
    }

    @Test
    public void rowsWithANullKeyAreMatchedByContentAndCounted() throws IOException {
        // four rows with a NULL key column: ra stays, rb is gone, rc is new; no key group pairs rb with rc
        Path b = keyedSnapshot("b", "x", "null:ra\tra\nnull:rb\trb\n", "real_hash\tk\tv\nra\t\\N\ta\nrb\t\\N\tb\n");
        Path a = keyedSnapshot("a", "y", "null:ra\tra\nnull:rc\trc\n", "real_hash\tk\tv\nra\t\\N\ta\nrc\t\\N\tc\n");
        write(b.resolve("hashes/public.t.real.md5"), "ra\nrb\n");
        write(a.resolve("hashes/public.t.real.md5"), "ra\nrc\n");
        Path out = tmp.getRoot().toPath().resolve("o");
        List<String> csv = compare(b, a, out, true);
        assertTrue(console.toString() + csv, csv.get(1).endsWith(",k,0,0,2/2,"));
        assertTrue(csv.get(1), csv.get(1).contains(",1,1,"));   // content lost 1, content added 1
        assertFalse(Files.exists(out.resolve("rows/public.t.updated.tsv")));
        assertEquals("k\tv\n\\N\tb\n", new String(Files.readAllBytes(out.resolve("rows/public.t.removed.tsv")), StandardCharsets.ISO_8859_1));
    }

    @Test
    public void aColumnOnOneSideOnlyIsASchemaDifferenceNotARulesDifference() throws IOException {
        String rows = "public,a,1,x,,x\n";
        Path b = snapshot("b", rows, "hashes/public.a.md5", "h1\n");
        Path a = snapshot("a", "public,a,1,y,,y\n", "hashes/public.a.md5", "h2\n");
        write(b.resolve("rules.tsv"), rulesTsv("off", "a".repeat(64), "public.a\tv\thashed\tdefault\t"));
        write(a.resolve("rules.tsv"), rulesTsv("off", "a".repeat(64), "public.a\tv\thashed\tdefault\t", "public.a\tw\thashed\tdefault\t"));
        CompareRunner.Verdict v = new CompareRunner(b, a, tmp.getRoot().toPath().resolve("o"), false, new PrintStream(console)).run();
        String text = console.toString();
        // still compared (its row shows as lost and added), and the schema difference is named
        assertTrue(text, text.contains("VERDICT: content changed in 1 table: public.a (+1 added, -1 lost); schema differs in 1 table: public.a (schema differs: column w only in after)"));
        assertFalse(text, text.contains("not compared"));
        assertTrue(v.contentChanged);
        List<String> csv = Files.readAllLines(tmp.getRoot().toPath().resolve("o/comparison.csv"));
        assertTrue(csv.get(1), csv.get(1).endsWith(",schema differs: column w only in after"));
        // an added column that changes no hash is still a change, so --expect-no-content-change stays honest
        Path b2 = snapshot("b2", rows, "hashes/public.a.md5", "h1\n");
        Path a2 = snapshot("a2", rows, "hashes/public.a.md5", "h1\n");
        write(b2.resolve("rules.tsv"), rulesTsv("off", "a".repeat(64), "public.a\tv\thashed\tdefault\t"));
        write(a2.resolve("rules.tsv"), rulesTsv("off", "a".repeat(64), "public.a\tv\thashed\tdefault\t", "public.a\tnew_id\texcluded\tname rule\t"));
        console.reset();
        assertTrue(new CompareRunner(b2, a2, tmp.getRoot().toPath().resolve("o2"), false, new PrintStream(console)).run().contentChanged);
    }
}
