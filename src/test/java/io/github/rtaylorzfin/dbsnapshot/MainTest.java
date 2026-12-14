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
        for (String c : new String[]{"snapshot", "compare", "churn-columns"}) {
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
}
