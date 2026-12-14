package io.github.rtaylorzfin.dbsnapshot;

import java.io.BufferedReader;
import java.io.BufferedWriter;
import java.io.IOException;
import java.io.Reader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Classification of a table that declares a natural key, from two sorted {@code key_hash TAB real_hash}
 * files. Per key, after exact matches are removed:
 * <ul>
 * <li>one row left on each side: <b>updated</b> (same key, other columns changed);</li>
 * <li>rows on one side only: <b>lost</b> or <b>added</b>;</li>
 * <li>more than one left on a side and some on the other: <b>ambiguous</b>: which row became which is a
 * guess, so the group is reported and not paired;</li>
 * <li>extra copies of a row that exists on both sides: duplicate copies, as without a key.</li>
 * </ul>
 * Memory is proportional to the changed rows (their real hashes), not to the table.
 */
final class KeyedCompare {
    /** Updated pairs kept for the detail file; the count is exact beyond it. */
    static final int DETAIL_CAP = 100_000;

    long unchanged;
    long updated;
    long lost;
    long added;
    long dupRemoved;
    long dupAdded;
    long ambiguousGroups;
    final Set<String> lostHashes = new HashSet<>();
    final Set<String> addedHashes = new HashSet<>();
    final List<String[]> updatedPairs = new ArrayList<>();
    final Set<String> ambiguousBefore = new HashSet<>();
    final Set<String> ambiguousAfter = new HashSet<>();

    static KeyedCompare run(Reader before, Reader after) throws IOException {
        KeyedCompare r = new KeyedCompare();
        try (BufferedReader b = new BufferedReader(before); BufferedReader a = new BufferedReader(after)) {
            String lb = b.readLine();
            String la = a.readLine();
            while (lb != null || la != null) {
                String kb = lb == null ? null : lb.substring(0, lb.indexOf('\t'));
                String ka = la == null ? null : la.substring(0, la.indexOf('\t'));
                int c = kb == null ? 1 : ka == null ? -1 : kb.compareTo(ka);
                Map<String, int[]> nb = new HashMap<>();
                Map<String, int[]> na = new HashMap<>();
                if (c <= 0) {
                    while (lb != null && lb.startsWith(kb + "\t")) {
                        nb.computeIfAbsent(lb.substring(kb.length() + 1), k -> new int[1])[0]++;
                        lb = b.readLine();
                    }
                }
                if (c >= 0) {
                    while (la != null && la.startsWith(ka + "\t")) {
                        na.computeIfAbsent(la.substring(ka.length() + 1), k -> new int[1])[0]++;
                        la = a.readLine();
                    }
                }
                r.group(nb, na);
            }
        }
        return r;
    }

    private void group(Map<String, int[]> nb, Map<String, int[]> na) {
        List<String> leftB = new ArrayList<>();
        List<String> leftA = new ArrayList<>();
        Set<String> all = new HashSet<>(nb.keySet());
        all.addAll(na.keySet());
        for (String h : all) {
            int cb = nb.containsKey(h) ? nb.get(h)[0] : 0;
            int ca = na.containsKey(h) ? na.get(h)[0] : 0;
            int m = Math.min(cb, ca);
            unchanged += m;
            if (cb > ca) {
                if (ca > 0) {
                    dupRemoved += cb - ca;
                } else {
                    for (int i = 0; i < cb; i++) {
                        leftB.add(h);
                    }
                }
            } else if (ca > cb) {
                if (cb > 0) {
                    dupAdded += ca - cb;
                } else {
                    for (int i = 0; i < ca; i++) {
                        leftA.add(h);
                    }
                }
            }
        }
        if (leftB.isEmpty() && leftA.isEmpty()) {
            return;
        }
        if (leftA.isEmpty()) {
            lost += leftB.size();
            lostHashes.addAll(leftB);
        } else if (leftB.isEmpty()) {
            added += leftA.size();
            addedHashes.addAll(leftA);
        } else if (leftB.size() == 1 && leftA.size() == 1) {
            updated++;
            if (updatedPairs.size() < DETAIL_CAP) {
                updatedPairs.add(new String[]{leftB.get(0), leftA.get(0)});
            }
        } else {
            ambiguousGroups++;
            ambiguousBefore.addAll(leftB);
            ambiguousAfter.addAll(leftA);
        }
    }

    /** Streams a rows file and returns its header and the first line of each wanted real hash. */
    static String readRows(Path rowsFile, Set<String> wanted, Map<String, String> into) throws IOException {
        String header = null;
        if (!Files.isRegularFile(rowsFile) || wanted.isEmpty()) {
            if (Files.isRegularFile(rowsFile)) {
                try (BufferedReader r = Files.newBufferedReader(rowsFile, StandardCharsets.ISO_8859_1)) {
                    header = r.readLine();
                }
            }
            return header;
        }
        try (BufferedReader r = Files.newBufferedReader(rowsFile, StandardCharsets.ISO_8859_1)) {
            header = r.readLine();
            int left = wanted.size();
            String line;
            while ((line = r.readLine()) != null && left > 0) {
                int tab = line.indexOf('\t');
                String h = tab < 0 ? line : line.substring(0, tab);
                if (wanted.contains(h) && !into.containsKey(h)) {
                    into.put(h, line);
                    left--;
                }
            }
        }
        return header;
    }

    /** Writes the rows whose real hash is in {@code hashes}, header first (all copies, as in the rows file). */
    static void selectRows(Path rowsFile, Set<String> hashes, Path out, String prefix, boolean writeHeader) throws IOException {
        if (!Files.isRegularFile(rowsFile)) {
            return;
        }
        try (BufferedReader r = Files.newBufferedReader(rowsFile, StandardCharsets.ISO_8859_1);
             BufferedWriter w = Files.newBufferedWriter(out, StandardCharsets.ISO_8859_1,
                     prefix == null || writeHeader ? new java.nio.file.OpenOption[0] : new java.nio.file.OpenOption[]{java.nio.file.StandardOpenOption.CREATE, java.nio.file.StandardOpenOption.APPEND})) {
            String header = r.readLine();
            if (writeHeader) {
                w.write((prefix == null ? "" : "side\t") + (header == null ? "" : header) + "\n");
            }
            String line;
            while ((line = r.readLine()) != null) {
                int tab = line.indexOf('\t');
                if (hashes.contains(tab < 0 ? line : line.substring(0, tab))) {
                    w.write((prefix == null ? "" : prefix + "\t") + line + "\n");
                }
            }
        }
    }

    /**
     * {@code updated.tsv}: one line per changed column of each updated row: the key columns, the column,
     * its value before and after. Columns the rules leave out are not compared; a resolved reference is
     * compared by what it resolved to ({@code <column>__ref_hash}), not by its raw id.
     */
    void writeUpdated(Path beforeRows, Path afterRows, List<String> keyCols, Set<String> excluded, Path out) throws IOException {
        Set<String> wb = new HashSet<>();
        Set<String> wa = new HashSet<>();
        for (String[] p : updatedPairs) {
            wb.add(p[0]);
            wa.add(p[1]);
        }
        Map<String, String> rb = new HashMap<>();
        Map<String, String> ra = new HashMap<>();
        String hb = readRows(beforeRows, wb, rb);
        String ha = readRows(afterRows, wa, ra);
        if (hb == null || ha == null) {
            return;
        }
        String[] cols = hb.split("\t", -1);
        String[] colsA = ha.split("\t", -1);
        Map<String, Integer> idxB = index(cols);
        Map<String, Integer> idxA = index(colsA);
        try (BufferedWriter w = Files.newBufferedWriter(out, StandardCharsets.ISO_8859_1)) {
            StringBuilder head = new StringBuilder();
            for (String k : keyCols) {
                head.append(k).append('\t');
            }
            w.write(head + "column\tbefore\tafter\n");
            if (updated > updatedPairs.size()) {
                w.write("# truncated: the first " + updatedPairs.size() + " of " + updated + " updated rows\n");
            }
            for (String[] p : updatedPairs) {
                String lineB = rb.get(p[0]);
                String lineA = ra.get(p[1]);
                if (lineB == null || lineA == null) {
                    continue;
                }
                String[] fb = lineB.split("\t", -1);
                String[] fa = lineA.split("\t", -1);
                StringBuilder key = new StringBuilder();
                for (String k : keyCols) {
                    Integer i = idxB.get(k);
                    key.append(i == null || i >= fb.length ? "" : fb[i]).append('\t');
                }
                for (int i = 1; i < cols.length; i++) {
                    String c = cols[i];
                    if (c.endsWith("__ref_hash") || excluded.contains(c)) {
                        continue;
                    }
                    Integer j = idxA.get(c);
                    if (j == null || j >= fa.length || i >= fb.length) {
                        continue;
                    }
                    Integer rbIdx = idxB.get(c + "__ref_hash");
                    Integer raIdx = idxA.get(c + "__ref_hash");
                    boolean differs = rbIdx != null && raIdx != null
                            ? !fb[rbIdx].equals(fa[raIdx])
                            : !fb[i].equals(fa[j]);
                    if (differs) {
                        w.write(key + c + "\t" + fb[i] + "\t" + fa[j] + "\n");
                    }
                }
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
}
