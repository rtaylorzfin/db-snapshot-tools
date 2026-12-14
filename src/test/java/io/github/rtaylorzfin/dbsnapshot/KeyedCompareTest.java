package io.github.rtaylorzfin.dbsnapshot;

import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.IOException;
import java.io.StringReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Random;

import static org.junit.Assert.*;

public class KeyedCompareTest {
    @Rule
    public TemporaryFolder tmp = new TemporaryFolder();

    private KeyedCompare run(String before, String after, Path spill) throws IOException {
        return KeyedCompare.run(new StringReader(before), new StringReader(after), spill);
    }

    @Test
    public void exactMatchesDuplicatesUpdatesLostAddedAndAmbiguousGroups() throws IOException {
        String before = "K1\tX\nK1\tX\nK2\tA\nK3\tB\nK5\tP\nK5\tQ\nK6\tR\nK6\tR\nK6\tR\n";
        String after = "K1\tX\nK1\tZ\nK2\tA\nK4\tC\nK5\tS\nK6\tR\n";
        KeyedCompare k = run(before, after, null);
        assertEquals("K1: X,X -> X,Z is an update", 1, k.updated);
        assertEquals("K3 lost", 1, k.lost);
        assertEquals("K4 added", 1, k.added);
        assertEquals("K5: P,Q -> S cannot be paired", 1, k.ambiguousGroups);
        assertEquals("K6: two extra copies of R", 2, k.dupRemoved);
        assertEquals(0, k.dupAdded);
    }

    @Test
    public void aGroupWithRowsOfOneKindOnEachSidePairsThemOneToOneAndNotesTheSurplus() throws IOException {
        KeyedCompare k = run("K\tX\nK\tX\nK\tX\n", "K\tZ\n", null);
        assertEquals(1, k.updated);
        assertEquals("the other two X are rows lost: X is not on the other side", 2, k.lost);
        KeyedCompare j = run("K\tX\n", "K\tZ\nK\tZ\n", null);
        assertEquals(1, j.updated);
        assertEquals(1, j.added);
    }

    @Test
    public void nullKeyRowsAreClassifiedByContentAndCounted() throws IOException {
        KeyedCompare k = run("null:ra\tra\nnull:rb\trb\nnull:rb\trb\n", "null:ra\tra\nnull:rc\trc\n", null);
        assertEquals(0, k.updated);
        assertEquals(2, k.lost);
        assertEquals(1, k.added);
        assertEquals(0, k.ambiguousGroups);
        assertEquals(3, k.nullKeyBefore);
        assertEquals(2, k.nullKeyAfter);
    }

    @Test
    public void spillFilesHoldTheRealHashesOfWhatToList() throws IOException {
        Path spill = tmp.newFolder("spill").toPath();
        KeyedCompare k = run("K1\tX\nK2\tB\nK5\tP\nK5\tQ\n", "K1\tZ\nK4\tC\nK5\tS\nK5\tT\n", spill);
        assertEquals("[B]", Files.readAllLines(spill.resolve("lost.txt")).toString());
        assertEquals("[C]", Files.readAllLines(spill.resolve("added.txt")).toString());
        assertEquals("[X\tZ]", Files.readAllLines(spill.resolve("pairs.txt")).toString());
        assertEquals("[P, Q]", Files.readAllLines(spill.resolve("amb-before.txt")).toString());
        assertEquals("[S, T]", Files.readAllLines(spill.resolve("amb-after.txt")).toString());
        k.cleanup();
        assertFalse(Files.exists(spill));
    }

    @Test
    public void aGroupTooBigToListIsStillCountedExactly() throws IOException {
        StringBuilder before = new StringBuilder();
        int n = KeyedCompare.POOL_CAP + 5;
        for (int i = 0; i < n; i++) {
            before.append(String.format("K\th%07d%n", i));
        }
        Path spill = tmp.newFolder("big").toPath();
        KeyedCompare k = run(before.toString(), "", spill);
        assertEquals(n, k.lost);
        assertEquals(n, k.detailOmitted);
        assertFalse(Files.exists(spill.resolve("lost.txt")));
    }

    @Test
    public void externalSortMatchesAnInMemorySortAcrossRuns() throws IOException {
        Random rnd = new Random(7);
        List<String> lines = new ArrayList<>();
        for (int i = 0; i < 1000; i++) {
            lines.add(Long.toHexString(rnd.nextLong()) + (i % 7 == 0 ? "\tx" : ""));
        }
        Path in = tmp.newFile("in.txt").toPath();
        Files.write(in, String.join("\n", lines).concat("\n").getBytes(StandardCharsets.ISO_8859_1));
        Path out = tmp.getRoot().toPath().resolve("out.txt");
        ExternalSort.sort(in, out, 64);   // many runs, merged
        List<String> expected = new ArrayList<>(lines);
        Collections.sort(expected);
        assertEquals(expected, Files.readAllLines(out, StandardCharsets.ISO_8859_1));
        try (var s = Files.list(tmp.getRoot().toPath())) {
            assertEquals("no run files left behind", 2, s.filter(p -> !p.getFileName().toString().startsWith("spill")).count());
        }
    }

    @Test
    public void keyStatsCountNullKeysAndSharedKeysWhileStreaming() throws IOException {
        KeyStatsStream s = new KeyStatsStream(java.io.OutputStream.nullOutputStream());
        byte[] b = ("a1\tr1\na1\tr2\na1\tr3\nb2\tr4\nc3\tr5\nc3\tr6\nnull:x\tx\nnull:y\ty\n").getBytes(StandardCharsets.ISO_8859_1);
        s.write(b, 0, 7);   // split mid-line: the counts do not depend on how the bytes arrive
        s.write(b, 7, b.length - 7);
        assertEquals(8, s.rows);
        assertEquals(2, s.nullKeyRows);
        assertEquals("a1 and c3 are shared", 2, s.duplicateKeys);
        assertEquals("a1 has 2 extra rows, c3 has 1", 3, s.duplicateRows);
    }
}
