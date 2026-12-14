package io.github.rtaylorzfin.dbsnapshot;

import java.io.BufferedReader;
import java.io.BufferedWriter;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Turns the spill files of a {@link KeyedCompare} into the row files a reader looks at: {@code removed},
 * {@code added}, {@code updated} and {@code ambiguous}. The spill files hold real hashes in key order; each
 * is sorted on disk and joined with the (real-hash sorted) rows files by streaming, so nothing is held in memory.
 */
final class KeyedDetail {
    private KeyedDetail() {
    }

    /** A wanted line is {@code hash} or {@code hash TAB payload}; called for each wanted line that has a row. */
    interface Emit {
        void row(String payload, String rowRest) throws IOException;
    }

    /** Joins a sorted wanted-file with a rows file (header, then {@code real_hash TAB rest}); returns the rows file's header minus real_hash. */
    static String join(Path sortedWanted, Path rows, Emit emit) throws IOException {
        String header = "";
        try (BufferedReader w = Files.newBufferedReader(sortedWanted, StandardCharsets.ISO_8859_1);
             BufferedReader r = Files.newBufferedReader(rows, StandardCharsets.ISO_8859_1)) {
            String h = r.readLine();
            header = h == null ? "" : h.substring(h.indexOf('\t') + 1);
            String want = w.readLine();
            String row = r.readLine();
            while (want != null && row != null) {
                int wt = want.indexOf('\t');
                String wh = wt < 0 ? want : want.substring(0, wt);
                int rt = row.indexOf('\t');
                String rh = rt < 0 ? row : row.substring(0, rt);
                int c = rh.compareTo(wh);
                if (c < 0) {
                    row = r.readLine();
                } else if (c > 0) {
                    want = w.readLine();   // a wanted hash with no row: skip
                } else {
                    emit.row(wt < 0 ? "" : want.substring(wt + 1), rt < 0 ? "" : row.substring(rt + 1));
                    want = w.readLine();
                    row = r.readLine();
                }
            }
        }
        return header;
    }

    private static Path sorted(KeyedCompare k, String spillFile) throws IOException {
        Path out = k.spillDir.resolve(spillFile + ".sorted");
        ExternalSort.sort(k.spillDir.resolve(spillFile), out);
        return out;
    }

    /** Writes the detail files for a keyed table into {@code rowsOut}; then removes the spill files. */
    static void write(KeyedCompare k, Path brows, Path arows, String fqn, List<String> keyCols, Set<String> excluded, Path rowsOut) throws IOException {
        try {
            if (k.has("lost.txt") && Files.isRegularFile(brows)) {
                Perms.createDirectories(rowsOut);
                copy(sorted(k, "lost.txt"), brows, rowsOut.resolve(fqn + ".removed.tsv"), null);
            }
            if (k.has("added.txt") && Files.isRegularFile(arows)) {
                Perms.createDirectories(rowsOut);
                copy(sorted(k, "added.txt"), arows, rowsOut.resolve(fqn + ".added.tsv"), null);
            }
            if ((k.has("amb-before.txt") && Files.isRegularFile(brows)) || (k.has("amb-after.txt") && Files.isRegularFile(arows))) {
                Perms.createDirectories(rowsOut);
                Path amb = rowsOut.resolve(fqn + ".ambiguous.tsv");
                if (k.has("amb-before.txt") && Files.isRegularFile(brows)) {
                    copy(sorted(k, "amb-before.txt"), brows, amb, "before");
                }
                if (k.has("amb-after.txt") && Files.isRegularFile(arows)) {
                    copy(sorted(k, "amb-after.txt"), arows, amb, "after");
                }
            }
            if (k.has("pairs.txt") && Files.isRegularFile(brows) && Files.isRegularFile(arows)) {
                Perms.createDirectories(rowsOut);
                updated(k, brows, arows, fqn, keyCols, excluded, rowsOut);
            }
        } finally {
            k.cleanup();
        }
    }

    private static String header(Path rows) throws IOException {
        try (BufferedReader r = Files.newBufferedReader(rows, StandardCharsets.ISO_8859_1)) {
            String h = r.readLine();
            return h == null ? "" : h.substring(h.indexOf('\t') + 1);
        }
    }

    /** Rows of {@code rows} for the sorted wanted hashes, without the real_hash column; {@code side} adds a first column. */
    private static void copy(Path sortedWanted, Path rows, Path target, String side) throws IOException {
        boolean append = side != null && Files.exists(target);
        try (BufferedWriter w = Files.newBufferedWriter(target, StandardCharsets.ISO_8859_1,
                append ? new java.nio.file.OpenOption[]{java.nio.file.StandardOpenOption.APPEND} : new java.nio.file.OpenOption[0])) {
            if (!append) {
                w.write((side == null ? "" : "side\t") + header(rows) + "\n");
            }
            join(sortedWanted, rows, (payload, rest) -> w.write((side == null ? "" : side + "\t") + rest + "\n"));
        }
    }

    /** {@code updated.tsv}: key columns, column, before, after: one line per changed column of each updated row. */
    private static void updated(KeyedCompare k, Path brows, Path arows, String fqn, List<String> keyCols, Set<String> excluded, Path rowsOut) throws IOException {
        Path pairs = sorted(k, "pairs.txt");
        Path withBefore = k.spillDir.resolve("pairs-before.txt");
        String[] hb = new String[1];
        try (BufferedWriter w = Files.newBufferedWriter(withBefore, StandardCharsets.ISO_8859_1)) {
            // wanted = hb TAB ha ; emit ha TAB before-row
            hb[0] = join(pairs, brows, (ha, rest) -> w.write(ha + "\t" + rest + "\n"));
        }
        Path byAfter = k.spillDir.resolve("pairs-before.sorted");
        ExternalSort.sort(withBefore, byAfter);
        String[] beforeCols = hb[0].split("\t", -1);
        Map<String, Integer> bi = index(beforeCols);
        Path target = rowsOut.resolve(fqn + ".updated.tsv");
        try (BufferedWriter w = Files.newBufferedWriter(target, StandardCharsets.ISO_8859_1)) {
            StringBuilder head = new StringBuilder();
            for (String c : keyCols) {
                head.append(c).append('\t');
            }
            w.write(head + "column\tbefore\tafter\n");
            String[][] afterCols = new String[1][];
            // wanted = ha TAB before-row ; the after row is the rows file's row
            Path wanted = byAfter;
            String[] ah = new String[1];
            Map<String, Integer>[] ai = new Map[1];
            try (BufferedReader wr = Files.newBufferedReader(wanted, StandardCharsets.ISO_8859_1);
                 BufferedReader rr = Files.newBufferedReader(arows, StandardCharsets.ISO_8859_1)) {
                String h = rr.readLine();
                afterCols[0] = (h == null ? "" : h.substring(h.indexOf('\t') + 1)).split("\t", -1);
                ai[0] = index(afterCols[0]);
                String want = wr.readLine();
                String row = rr.readLine();
                while (want != null && row != null) {
                    int wt = want.indexOf('\t');
                    String wh = want.substring(0, wt);
                    int rt = row.indexOf('\t');
                    String rh = rt < 0 ? row : row.substring(0, rt);
                    int c = rh.compareTo(wh);
                    if (c < 0) {
                        row = rr.readLine();
                    } else if (c > 0) {
                        want = wr.readLine();
                    } else {
                        writeDiff(w, want.substring(wt + 1).split("\t", -1), beforeCols, bi,
                                (rt < 0 ? "" : row.substring(rt + 1)).split("\t", -1), afterCols[0], ai[0], keyCols, excluded);
                        want = wr.readLine();
                        row = rr.readLine();
                    }
                }
            }
        }
    }

    private static void writeDiff(BufferedWriter w, String[] fb, String[] colsB, Map<String, Integer> bi, String[] fa, String[] colsA,
                                  Map<String, Integer> ai, List<String> keyCols, Set<String> excluded) throws IOException {
        StringBuilder key = new StringBuilder();
        for (String kc : keyCols) {
            Integer i = bi.get(kc);
            key.append(i == null || i >= fb.length ? "" : fb[i]).append('\t');
        }
        for (int i = 0; i < colsB.length; i++) {
            String c = colsB[i];
            if (c.endsWith("__ref_hash") || excluded.contains(c)) {
                continue;
            }
            Integer j = ai.get(c);
            if (j == null || j >= fa.length || i >= fb.length) {
                continue;
            }
            Integer rb = bi.get(c + "__ref_hash");
            Integer ra = ai.get(c + "__ref_hash");
            boolean differs = rb != null && ra != null ? !fb[rb].equals(fa[ra]) : !fb[i].equals(fa[j]);
            if (differs) {
                w.write(key + c + "\t" + fb[i] + "\t" + fa[j] + "\n");
            }
        }
    }

    private static Map<String, Integer> index(String[] cols) {
        Map<String, Integer> m = new HashMap<>();
        for (int i = 0; i < cols.length; i++) {
            m.put(cols[i], i);
        }
        return m;
    }

    static List<String> list(String commaSeparated) {
        return Arrays.asList(commaSeparated.split(","));
    }
}
