package io.github.rtaylorzfin.dbsnapshot;

import org.junit.Test;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.util.Map;

import static org.junit.Assert.*;

public class MainTest {
    private final ByteArrayOutputStream out = new ByteArrayOutputStream();
    private final ByteArrayOutputStream err = new ByteArrayOutputStream();

    private int run(String... args) {
        return Main.run(args, Map.of(), new PrintStream(out), new PrintStream(err));
    }

    @Test
    public void noArgumentsPrintsUsageAndFails() {
        assertEquals(2, run());
        assertTrue(err.toString().contains("snapshot"));
    }

    @Test
    public void everyCommandHasHelp() {
        for (String c : new String[]{"snapshot", "compare", "churn-columns", "registries"}) {
            out.reset();
            assertEquals(c, 0, run(c, "--help"));
            assertTrue(c, out.toString().contains("usage: db-snapshot-tools " + c));
        }
    }

    @Test
    public void unknownCommandIsAUsageError() {
        assertEquals(2, run("frobnicate"));
        assertTrue(err.toString().contains("unknown command 'frobnicate'"));
    }

    @Test
    public void helpAndVersionExitZero() {
        assertEquals(0, run("--help"));
        assertTrue(out.toString().contains("commands:"));
        out.reset();
        assertEquals(0, run("--version"));
        assertTrue(out.toString().startsWith("db-snapshot-tools"));
    }

    @Test
    public void snapshotWithoutADatabaseSaysHowToConnect() {
        assertEquals(2, run("snapshot", "--outdir", "x"));
        assertTrue(err.toString().contains("--db NAME"));
        assertTrue(err.toString().contains("ZFIN_PROPERTIES_PATH"));
    }

    @Test
    public void registriesListsTheBundledRulesWithoutADatabase() throws Exception {
        assertEquals(0, run("registries"));
        String text = out.toString();
        byte[] zfin = ChurnColumns.bundledBytes("zfin");
        String line = text.lines().filter(l -> l.startsWith("zfin")).findFirst().orElseThrow();
        assertTrue(line, line.contains(String.valueOf(zfin.length)));
        assertTrue(line, line.contains(ChurnColumns.sha256(zfin).substring(0, 12)));
        assertTrue(line, line.endsWith("ZFIN's rules for which columns count as content (bundled as --registry zfin)."));
        assertTrue(text, text.contains("registries show NAME"));
        assertEquals("", err.toString());
    }

    @Test
    public void registriesShowPrintsTheBundledFileExactly() throws Exception {
        ByteArrayOutputStream raw = new ByteArrayOutputStream();
        assertEquals(0, Main.run(new String[]{"registries", "show", "zfin"}, Map.of(), new PrintStream(raw), new PrintStream(err)));
        assertArrayEquals(ChurnColumns.bundledBytes("zfin"), raw.toByteArray());
        assertTrue(raw.toString("UTF-8").contains("# Text columns the auto rules cannot see."));
        assertEquals(2, run("registries", "show", "nope"));
        assertTrue(err.toString(), err.toString().contains("no bundled rules named 'nope' (bundled: zfin)"));
        err.reset();
        assertEquals(2, run("registries", "bogus"));
    }

    @Test
    public void theTopLevelHelpMentionsRegistries() {
        run("--help");
        assertTrue(out.toString().contains("registries") && out.toString().contains("registries show NAME"));
        out.reset();
        run("snapshot", "--help");
        assertTrue(out.toString().contains("registries show zfin") && out.toString().contains("rules.yaml"));
    }

    @Test
    public void theDescriptionIsTheFirstCommentParagraphOnOneLineAndNeverBreaksOffMidSentence() {
        java.util.function.Function<String, String> d = y -> RegistriesCli.firstComment(y.getBytes(java.nio.charset.StandardCharsets.UTF_8));
        assertEquals("Short and complete.", d.apply("# Short and complete.\n#\n# More.\nversion: 1\n"));
        assertEquals("Two lines joined.", d.apply("\n# Two lines\n# joined.\n\nversion: 1\n"));
        assertEquals("", d.apply("version: 1\n# later comment\n"));
        String longText = d.apply("# " + "word ".repeat(40) + "\nversion: 1\n");
        assertTrue(longText, longText.endsWith("word…") && longText.length() <= RegistriesCli.MAX_DESCRIPTION);
    }
}
