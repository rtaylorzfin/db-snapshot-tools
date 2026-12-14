package io.github.rtaylorzfin.dbsnapshot;

import org.apache.commons.csv.CSVFormat;
import org.apache.commons.csv.CSVParser;
import org.apache.commons.csv.CSVPrinter;
import org.apache.commons.csv.CSVRecord;

import java.io.BufferedWriter;
import java.io.IOException;
import java.io.PrintStream;
import java.io.Reader;
import java.io.StringReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/**
 * Compares two snapshot directories (from {@link SnapshotRunner}) into a per-table
 * report, {@code comparison.csv}. Row status: added / removed (table on one side only),
 * changed (row count or content hash differs), unchanged.
 * <p>
 * When both snapshots have {@code hashes/}, the report has exact raw and real
 * rows_added / rows_removed (multiset difference of the sorted per-row hash files,
 * streamed). Real churn leaves out the churn columns; it is blank when the two sides
 * left out different columns. When both also have {@code rows/}, the rows behind each
 * real change are written to {@code <out>/rows/<schema>.<table>.added.tsv} (only in
 * after) and {@code .removed.tsv} (only in before), every column, COPY text format.
 */
public class CompareRunner {
    public static final String COMPARISON = "comparison.csv";
    static final String CHURN_HEADER = "schema_name,table_name,before_count,after_count,delta,rows_added,rows_removed,"
            + "real_rows_added,real_rows_removed,excluded_cols,status,"
            + "dup_copies_removed,content_lost,dup_copies_added,content_added,judged_without,not_compared,changed_via,key,updated,ambiguous,null_key_rows,schema_note";
    static final String COUNTS_HEADER = "schema_name,table_name,before_count,after_count,delta,real_status,excluded_cols,status";

    /** One line of summary.csv. */
    static final class Snap {
        String schema;
        String table;
        long count;
        String contentHash;
        String excluded = "";
        String realHash = "";
        boolean hasReal;
    }

    /** One table's comparison. Counts are null where unknown (blank in the CSV). */
    static final class Row {
        String schema, table;
        Long before, after;
        long delta;
        String realStatus;   // changed | unchanged | n/a
        String excluded;
        String status;       // added | removed | changed | unchanged
        Long rowsAdded, rowsRemoved, realAdded, realRemoved;
        /** Of the real added / removed rows: extra or missing copies of rows that exist on both sides, versus content on one side only. */
        Long dupRemoved, lostRemoved, dupAdded, newAdded;
        /** Columns left out of the comparison only because of --across-databases (registry same-db lines); "" if none. */
        String judgedWithout = "";
        /** Why this table was not compared (its rules differ between the snapshots), or "". */
        String notCompared = "";
        /** Referenced tables whose own content changed, which may be why this table's rows changed ("column -> table"). */
        String changedVia = "";
        /** The natural key both snapshots declared for this table ("a,b"), or "". */
        String key = "";
        Long updated, ambiguous;
        /** Rows with a NULL in a key column, "before/after" (not paired by key); empty when none. */
        String nullKeys = "";
        /** "schema differs: column x only in after": a column on one side only; not a rules difference. */
        String schemaNote = "";
        KeyedCompare keyed;

        long total() {
            if (realAdded != null) {
                return realAdded + (realRemoved == null ? 0 : realRemoved);
            }
            return (rowsAdded == null ? 0 : rowsAdded) + (rowsRemoved == null ? 0 : rowsRemoved);
        }
    }

    private final Path before;
    private final Path after;
    private final Path outDir;
    private final boolean writeRows;
    private final PrintStream out;

    public CompareRunner(Path before, Path after, Path outDir, boolean writeRows, PrintStream out) {
        this.before = before;
        this.after = after;
        this.outDir = outDir;
        this.writeRows = writeRows;
        this.out = out;
    }

    static Map<String, Snap> readSummary(Path dir) throws IOException {
        Path f = dir.resolve(SnapshotRunner.SUMMARY);
        if (!Files.isRegularFile(f)) {
            throw new UsageException("not a snapshot directory (no " + SnapshotRunner.SUMMARY + "): " + dir);
        }
        Map<String, Snap> m = new TreeMap<>(CompareRunner::compareNames);
        CSVFormat in = CSVFormat.DEFAULT.builder().setHeader().setSkipHeaderRecord(true).get();
        try (CSVParser p = in.parse(Files.newBufferedReader(f, StandardCharsets.UTF_8))) {
            boolean hasReal = p.getHeaderMap().containsKey("real_hash");
            for (CSVRecord c : p) {
                Snap s = new Snap();
                s.schema = c.get("schema_name");
                s.table = c.get("table_name");
                s.count = Long.parseLong(c.get("row_count"));
                s.contentHash = c.get("content_hash");
                s.hasReal = hasReal;
                if (hasReal) {
                    s.excluded = c.get("excluded_cols");
                    s.realHash = c.get("real_hash");
                }
                m.put(s.schema + "." + s.table, s);
            }
        }
        return m;
    }

    private static String rulesFile(Path snapshotDir) {
        Path f = snapshotDir.resolve(SnapshotRunner.RULES_FILE);
        return Files.isRegularFile(f) ? f.toString() : "(no " + f + ": taken with an older version)";
    }

    private static String rulesLine(String[] reg) {
        return reg == null ? "not recorded (taken with an older version)" : ChurnColumns.rulesLine(reg[0], reg[1], reg[2]);
    }

    private static String describe(String[] reg) {
        return reg == null ? "not recorded" : reg[0] + " sha256 " + reg[1].substring(0, Math.min(12, reg[1].length()));
    }

    private static int compareNames(String a, String b) {
        return a.compareTo(b);
    }

    /** Whether keyed tables spill the rows to list (a rows comparison was asked for and both snapshots have rows). */
    private boolean spillRows;

    public Verdict run() throws IOException {
        try {
            return compare();
        } finally {
            Perms.openUp(outDir);
        }
    }

    private Verdict compare() throws IOException {
        Map<String, Snap> bs = readSummary(before);
        Map<String, Snap> as = readSummary(after);
        String bMode = SnapshotRunner.readMode(before);
        String aMode = SnapshotRunner.readMode(after);
        if (!bMode.equals(aMode)) {
            throw new UsageException("the snapshots were taken in different modes (before: " + bMode + ", after: " + aMode
                    + "), so their real hashes leave out different columns and cannot be compared."
                    + " Take both with the same setting: --across-databases when the two come from different databases,"
                    + " without it when they come from one database.");
        }
        String[] bReg = SnapshotRunner.readRegistry(before);
        String[] aReg = SnapshotRunner.readRegistry(after);
        RulesFile bRules = RulesFile.read(before);
        RulesFile aRules = RulesFile.read(after);
        boolean perTable = bRules != null && aRules != null;
        if (perTable) {
            String bc = bRules.header.getOrDefault("catalog", "off");
            String ac = aRules.header.getOrDefault("catalog", "off");
            String br = bRules.header.getOrDefault("references", "id");
            String ar = aRules.header.getOrDefault("references", "id");
            if (!br.equals(ar)) {
                throw new UsageException("the snapshots hash references differently (before: --references=" + br + ", after: --references=" + ar
                        + "), which changes how every table with a reference is read, so they cannot be compared."
                        + " Retake one of them with the same --references.");
            }
            if (!bc.equals(ac)) {
                throw new UsageException("the snapshots differ in whether the database catalog was read (before: catalog " + bc
                        + ", after: catalog " + ac + "), which changes how every table is read, so they cannot be compared."
                        + " Retake one of them with the same --catalog setting.");
            }
        }
        if (!perTable && ((bReg == null) != (aReg == null) || (bReg != null && !bReg[1].equals(aReg[1])))) {
            throw new UsageException("the snapshots were taken with different rules (before: " + describe(bReg)
                    + ", after: " + describe(aReg) + "), so their real hashes leave out different columns and cannot be compared."
                    + " Each snapshot keeps the rules it used: diff " + rulesFile(before) + " " + rulesFile(after)
                    + ". Retake one of them with the same --registry.");
        }
        out.println("Rules (before): " + rulesLine(bReg));
        out.println("Rules (after):  " + rulesLine(aReg));
        if (perTable && bReg != null && aReg != null && !bReg[1].equals(aReg[1])) {
            out.println("The rules files differ (" + rulesFile(before) + " and " + rulesFile(after)
                    + "): a table whose rules differ is not compared; the others are.");
        }
        Map<String, String> sameDb = SnapshotRunner.readSameDbLeftOut(after);
        sameDb.putAll(SnapshotRunner.readSameDbLeftOut(before));
        out.println("Churn mode: " + bMode + (bMode.equals(SnapshotRunner.MODE_ACROSS_DATABASES)
                ? " (registry 'same-db' columns are left out of the real hash)" : ""));
        boolean churn = Files.isDirectory(before.resolve(SnapshotRunner.HASHES))
                && Files.isDirectory(after.resolve(SnapshotRunner.HASHES));
        boolean rowsPossible = writeRows && churn && Files.isDirectory(before.resolve(SnapshotRunner.ROWS))
                && Files.isDirectory(after.resolve(SnapshotRunner.ROWS));
        Perms.createDirectories(outDir);
        spillRows = rowsPossible;
        Path rowsOut = outDir.resolve(SnapshotRunner.ROWS);

        TreeMap<String, Snap> keys = new TreeMap<>(CompareRunner::compareNames);
        keys.putAll(bs);
        keys.putAll(as);
        // (schema, table) order, as the SQL ORDER BY gave
        List<Row> rows = new ArrayList<>();
        for (String k : keys.keySet()) {
            Snap b = bs.get(k);
            Snap a = as.get(k);
            Snap any = a != null ? a : b;
            Row r = new Row();
            r.schema = any.schema;
            r.table = any.table;
            r.before = b == null ? null : b.count;
            r.after = a == null ? null : a.count;
            r.delta = (a == null ? 0 : a.count) - (b == null ? 0 : b.count);
            r.excluded = a != null ? a.excluded : b.excluded;
            String jb = sameDb.get(k);
            r.judgedWithout = jb == null ? "" : jb.replace(',', ';');
            if (b == null || a == null) {
                r.realStatus = "changed";
            } else if (!(b.hasReal && a.hasReal) || !b.excluded.equals(a.excluded)) {
                r.realStatus = "n/a";
            } else {
                r.realStatus = b.realHash.equals(a.realHash) ? "unchanged" : "changed";
            }
            if (perTable && b != null && a != null) {
                String why = RulesFile.difference(bRules, aRules, k);
                if (why != null) {
                    r.notCompared = why;
                }
                String schema = RulesFile.schemaDifference(bRules, aRules, k);
                if (schema != null) {
                    r.schemaNote = schema;
                }
            }
            if (perTable && r.notCompared.isEmpty()) {
                r.key = aRules.header.getOrDefault("key." + k, "");
            }
            // raw content equal but real hash different happens with --references=content: the row is the same
            // but what it points at changed
            r.status = b == null ? "added" : a == null ? "removed"
                    : !b.contentHash.equals(a.contentHash) || r.realStatus.equals("changed") ? "changed" : "unchanged";
            if (churn) {
                fillChurn(r);
                if (rowsPossible && !r.status.equals("unchanged") && r.realStatus.equals("changed")) {
                    writeChangedRows(r, rowsOut);
                }
                if (r.keyed != null) {   // release the table's state and its spill files before the next table
                    r.keyed.cleanup();
                    r.keyed = null;
                }
            }
            rows.add(r);
        }

        explainChanges(rows);
        List<Row> sorted = new ArrayList<>(rows);
        if (churn) {
            sorted.sort(Comparator.comparingLong(Row::total).reversed());   // stable: ties stay in name order
        } else {
            sorted.sort(Comparator.<Row>comparingInt(r -> r.status.equals("unchanged") ? 0 : 1).reversed()
                    .thenComparing(Comparator.comparingLong((Row r) -> Math.abs(r.delta)).reversed()));
        }
        Path csv = outDir.resolve(COMPARISON);
        try (CSVPrinter w = new CSVPrinter(Files.newBufferedWriter(csv, StandardCharsets.UTF_8), SnapshotRunner.CSV_FORMAT)) {
            w.printRecord((Object[]) (churn ? CHURN_HEADER : COUNTS_HEADER).split(","));
            for (Row r : sorted) {
                if (churn) {
                    w.printRecord(r.schema, r.table, r.before, r.after, r.delta, r.rowsAdded, r.rowsRemoved,
                            r.realAdded, r.realRemoved, r.excluded, r.status,
                            r.dupRemoved, r.lostRemoved, r.dupAdded, r.newAdded, r.judgedWithout, r.notCompared, r.changedVia, r.key, blank(r.updated), blank(r.ambiguous), r.nullKeys, r.schemaNote);
                } else {
                    w.printRecord(r.schema, r.table, r.before, r.after, r.delta, r.realStatus, r.excluded, r.status);
                }
            }
        }
        summarize(sorted, churn, csv, rowsPossible, rowsOut);
        Verdict v = Verdict.of(sorted, churn);
        out.println();
        out.println(v.line);
        return v;
    }

    /** With --references=content: say which changed rows may follow from a change in the rows they reference. */
    private void explainChanges(List<Row> rows) throws IOException {
        Path f = after.resolve(SnapshotRunner.REFERENCES_FILE);
        if (!Files.isRegularFile(f)) {
            return;
        }
        Map<String, Row> byName = new HashMap<>();
        for (Row r : rows) {
            byName.put(r.schema + "." + r.table, r);
        }
        for (String line : Files.readAllLines(f, StandardCharsets.UTF_8)) {
            String[] p = line.split("\t", -1);
            if (line.startsWith("#") || p.length < 7 || p[0].equals("table")) {
                continue;
            }
            Row child = byName.get(p[0]);
            if (child == null || child.newAdded == null || child.lostRemoved == null || child.newAdded + child.lostRemoved == 0) {
                continue;
            }
            for (String parent : p[6].split(";")) {
                Row pr = byName.get(parent);
                if (pr != null && pr.newAdded != null && pr.lostRemoved != null && pr.newAdded + pr.lostRemoved > 0) {
                    child.changedVia += (child.changedVia.isEmpty() ? "" : "; ") + p[1] + " -> " + parent;
                }
            }
        }
    }

    private static Object blank(Long v) {
        return v == null ? "" : v;
    }

    /** The one-line outcome of a comparison, for a person to read. */
    public static final class Verdict {
        /** True when content was added or lost, or could not be determined. */
        public final boolean contentChanged;
        public final String line;

        Verdict(boolean contentChanged, String line) {
            this.contentChanged = contentChanged;
            this.line = line;
        }

        static Verdict of(List<Row> rows, boolean churn) {
            List<String> changed = new ArrayList<>();
            List<String> unknown = new ArrayList<>();
            List<String> notCompared = new ArrayList<>();
            List<String> schemaDiffers = new ArrayList<>();
            List<String> dupRemoved = new ArrayList<>();
            List<String> dupAdded = new ArrayList<>();
            long dupRemovedTotal = 0;
            long dupAddedTotal = 0;
            long total = rows.size();
            boolean anyJudged = false;
            for (Row r : rows) {
                String fqn = r.schema + "." + r.table;
                if (!r.schemaNote.isEmpty() && churn) {
                    schemaDiffers.add(fqn + " (" + r.schemaNote + ")");
                }
                if (r.status.equals("unchanged")) {
                    continue;
                }
                if (!r.judgedWithout.isEmpty()) {
                    anyJudged = true;
                }
                if (!r.notCompared.isEmpty() && churn) {
                    notCompared.add(fqn + " (" + r.notCompared + ")");
                } else if (!churn) {
                    unknown.add(fqn);
                } else if (r.newAdded == null) {
                    unknown.add(fqn);
                } else if (r.lostRemoved + r.newAdded + (r.updated == null ? 0 : r.updated) + (r.ambiguous == null ? 0 : r.ambiguous) > 0) {
                    changed.add(fqn + (r.changedVia.isEmpty() ? "" : " [may follow from changed rows it references: " + r.changedVia + "]") + " (" + String.join(", ", changeParts(r)) + ")");
                } else {
                    if (r.dupRemoved > 0) {
                        dupRemoved.add(fqn + judged(r));
                        dupRemovedTotal += r.dupRemoved;
                    }
                    if (r.dupAdded > 0) {
                        dupAdded.add(fqn + judged(r));
                        dupAddedTotal += r.dupAdded;
                    }
                }
            }
            if (!churn) {
                if (unknown.isEmpty()) {
                    return new Verdict(false, "VERDICT: no table changed (counts and content hashes only; snapshots have no hashes/)");
                }
                return new Verdict(true, "VERDICT: not determined, the snapshots have no hashes/ (counts and content hashes only); "
                        + unknown.size() + " of " + total + " tables differ: " + list(unknown));
            }
            StringBuilder sb = new StringBuilder("VERDICT: ");
            if (changed.isEmpty() && unknown.isEmpty() && notCompared.isEmpty() && schemaDiffers.isEmpty()) {
                sb.append(anyJudged ? "no content added or lost at the level compared" : "no content added or lost");
                if (dupRemovedTotal > 0) {
                    sb.append(String.format(java.util.Locale.US, "; %,d duplicate %s removed (%s)", dupRemovedTotal, dupRemovedTotal == 1 ? "copy" : "copies", list(dupRemoved)));
                }
                if (dupAddedTotal > 0) {
                    sb.append(String.format(java.util.Locale.US, "; %,d duplicate %s added (%s)", dupAddedTotal, dupAddedTotal == 1 ? "copy" : "copies", list(dupAdded)));
                }
                return new Verdict(false, sb.toString());
            }
            if (!changed.isEmpty()) {
                sb.append("content changed in ").append(changed.size()).append(changed.size() == 1 ? " table: " : " tables: ").append(list(changed));
            }
            if (!unknown.isEmpty()) {
                sb.append(changed.isEmpty() ? "" : "; ").append("could not be determined for ").append(unknown.size())
                        .append(unknown.size() == 1 ? " table: " : " tables: ").append(list(unknown));
            }
            if (!notCompared.isEmpty()) {
                sb.append(changed.isEmpty() && unknown.isEmpty() ? "" : "; ").append("not compared (rules differ) in ").append(notCompared.size())
                        .append(notCompared.size() == 1 ? " table: " : " tables: ").append(list(notCompared));
            }
            if (!schemaDiffers.isEmpty()) {
                sb.append(changed.isEmpty() && unknown.isEmpty() && notCompared.isEmpty() ? "" : "; ").append("schema differs in ").append(schemaDiffers.size())
                        .append(schemaDiffers.size() == 1 ? " table: " : " tables: ").append(list(schemaDiffers));
            }
            return new Verdict(true, sb.toString());
        }

        private static List<String> changeParts(Row r) {
            java.util.Locale us = java.util.Locale.US;
            List<String> parts = new ArrayList<>();
            if (r.newAdded > 0) {
                parts.add("+" + String.format(us, "%,d", r.newAdded) + " added");
            }
            if (r.lostRemoved > 0) {
                parts.add("-" + String.format(us, "%,d", r.lostRemoved) + " lost");
            }
            if (r.updated != null && r.updated > 0) {
                parts.add("~" + String.format(us, "%,d", r.updated) + " updated");
            }
            if (r.ambiguous != null && r.ambiguous > 0) {
                parts.add(String.format(us, "%,d", r.ambiguous) + " ambiguous key" + (r.ambiguous == 1 ? "" : "s"));
            }
            // with a change the extra copies are worth a word, not a clause of their own
            if (r.updated != null && r.dupRemoved > 0) {
                parts.add(String.format(us, "%,d", r.dupRemoved) + " duplicate " + (r.dupRemoved == 1 ? "copy" : "copies") + " removed");
            }
            if (r.updated != null && r.dupAdded > 0) {
                parts.add(String.format(us, "%,d", r.dupAdded) + " duplicate " + (r.dupAdded == 1 ? "copy" : "copies") + " added");
            }
            return parts;
        }

        private static String judged(Row r) {
            return r.judgedWithout.isEmpty() ? "" : " [judged without " + r.judgedWithout.replace(";", ", ") + "]";
        }

        private static String list(List<String> names) {
            int max = 5;
            return names.size() <= max ? String.join(", ", names)
                    : String.join(", ", names.subList(0, max)) + " and " + (names.size() - max) + " more";
        }
    }

    private static Reader open(Path p) throws IOException {
        if (!Files.isRegularFile(p)) {
            return new StringReader("");
        }
        return Files.newBufferedReader(p, StandardCharsets.ISO_8859_1);
    }

    private long[] diff(String fqn, String ext) throws IOException {
        Path bf = before.resolve(SnapshotRunner.HASHES).resolve(fqn + "." + ext);
        Path af = after.resolve(SnapshotRunner.HASHES).resolve(fqn + "." + ext);
        return SortedMerge.countDifferences(open(bf), open(af));
    }

    /** The hash files the real hash is in: real.md5 when both snapshots have it (excluded columns or resolved references), else md5. */
    private String realExt(String fqn) {
        return bothExist(fqn, "real.md5") ? "real.md5" : "md5";
    }

    private boolean bothExist(String fqn, String ext) {
        return Files.isRegularFile(before.resolve(SnapshotRunner.HASHES).resolve(fqn + "." + ext))
                && Files.isRegularFile(after.resolve(SnapshotRunner.HASHES).resolve(fqn + "." + ext));
    }

    private void fillChurn(Row r) throws IOException {
        fillCounts(r);
        classify(r);
    }

    /** Splits the real churn into duplicate copies and content, from the sorted hash files. */
    private void classify(Row r) throws IOException {
        String fqn = r.schema + "." + r.table;
        switch (r.status) {
            case "added":
                r.dupRemoved = 0L;
                r.lostRemoved = 0L;
                r.dupAdded = 0L;
                r.newAdded = r.after == null ? 0 : r.after;
                return;
            case "removed":
                r.dupRemoved = 0L;
                r.lostRemoved = r.before == null ? 0 : r.before;
                r.dupAdded = 0L;
                r.newAdded = 0L;
                return;
            case "unchanged":
                r.dupRemoved = 0L;
                r.lostRemoved = 0L;
                r.dupAdded = 0L;
                r.newAdded = 0L;
                return;
            default:
        }
        if (r.realStatus.equals("unchanged")) {   // only churn columns moved
            r.dupRemoved = 0L;
            r.lostRemoved = 0L;
            r.dupAdded = 0L;
            r.newAdded = 0L;
            return;
        }
        if (!r.key.isEmpty() && r.realStatus.equals("changed") && bothExist(fqn, "key.md5")) {
            Path spill = spillRows ? Files.createTempDirectory(outDir, ".spill-") : null;
            KeyedCompare k = KeyedCompare.run(open(before.resolve(SnapshotRunner.HASHES).resolve(fqn + ".key.md5")),
                    open(after.resolve(SnapshotRunner.HASHES).resolve(fqn + ".key.md5")), spill);
            r.keyed = k;
            r.nullKeys = k.nullKeyBefore + k.nullKeyAfter == 0 ? "" : k.nullKeyBefore + "/" + k.nullKeyAfter;
            r.dupRemoved = k.dupRemoved;
            r.lostRemoved = k.lost;
            r.dupAdded = k.dupAdded;
            r.newAdded = k.added;
            r.updated = k.updated;
            r.ambiguous = k.ambiguousGroups;
            return;
        }
        String ext = realExt(fqn);
        if (r.realStatus.equals("changed") && bothExist(fqn, ext)) {
            long[] c = SortedMerge.classify(open(before.resolve(SnapshotRunner.HASHES).resolve(fqn + "." + ext)),
                    open(after.resolve(SnapshotRunner.HASHES).resolve(fqn + "." + ext)));
            r.dupRemoved = c[0];
            r.lostRemoved = c[1];
            r.dupAdded = c[2];
            r.newAdded = c[3];
        }
    }

    private void fillCounts(Row r) throws IOException {
        String fqn = r.schema + "." + r.table;
        boolean noExcl = r.excluded == null || r.excluded.isEmpty();
        switch (r.status) {
            case "changed": {
                if (bothExist(fqn, "md5")) {
                    long[] d = diff(fqn, "md5");
                    r.rowsAdded = d[0];
                    r.rowsRemoved = d[1];
                }
                if (r.realStatus.equals("unchanged")) {
                    r.realAdded = 0L;
                    r.realRemoved = 0L;
                } else if (r.realStatus.equals("changed") && bothExist(fqn, "real.md5")) {
                    long[] d = diff(fqn, "real.md5");
                    r.realAdded = d[0];
                    r.realRemoved = d[1];
                } else if (r.realStatus.equals("changed") && noExcl) {
                    r.realAdded = r.rowsAdded;
                    r.realRemoved = r.rowsRemoved;
                }
                break;
            }
            case "added":
                r.rowsAdded = r.after == null ? 0 : r.after;
                r.rowsRemoved = 0L;
                r.realAdded = r.rowsAdded;
                r.realRemoved = 0L;
                break;
            case "removed":
                r.rowsAdded = 0L;
                r.rowsRemoved = r.before == null ? 0 : r.before;
                r.realAdded = 0L;
                r.realRemoved = r.rowsRemoved;
                break;
            default:
                r.rowsAdded = 0L;
                r.rowsRemoved = 0L;
                r.realAdded = 0L;
                r.realRemoved = 0L;
        }
    }

    /** Rows whose real hash is on one side only. A table on one side only counts the other side as empty. */
    private void writeChangedRows(Row r, Path rowsOut) throws IOException {
        String fqn = r.schema + "." + r.table;
        String ext = realExt(fqn);
        Path bh = before.resolve(SnapshotRunner.HASHES).resolve(fqn + "." + ext);
        Path ah = after.resolve(SnapshotRunner.HASHES).resolve(fqn + "." + ext);
        Path brows = before.resolve(SnapshotRunner.ROWS).resolve(fqn + ".rows.tsv");
        Path arows = after.resolve(SnapshotRunner.ROWS).resolve(fqn + ".rows.tsv");
        if (!Files.isRegularFile(brows) && !Files.isRegularFile(arows)) {
            return;
        }
        if (r.keyed != null) {
            KeyedDetail.write(r.keyed, brows, arows, fqn, KeyedDetail.list(r.key),
                    new java.util.HashSet<>(java.util.Arrays.asList(r.excluded == null || r.excluded.isEmpty() ? new String[0] : r.excluded.split(";"))), rowsOut);
            return;
        }
        selectInto(ah, bh, arows, rowsOut.resolve(fqn + ".added.tsv"));
        selectInto(bh, ah, brows, rowsOut.resolve(fqn + ".removed.tsv"));
    }

    /** Rows of {@code rows} whose key is in {@code mine} more often than in {@code theirs}; no file if none. */
    private void selectInto(Path mine, Path theirs, Path rows, Path target) throws IOException {
        if (!Files.isRegularFile(rows)) {
            return;
        }
        try (SortedMerge.Surplus wanted = new SortedMerge.Surplus(open(mine), open(theirs))) {
            if (!wanted.hasNext()) {
                return;
            }
            Perms.createDirectories(target.getParent());
            try (BufferedWriter w = Files.newBufferedWriter(target, StandardCharsets.ISO_8859_1);
                 Reader in = open(rows)) {
                SortedMerge.selectRows(wanted, in, w);
            }
        }
    }

    private void summarize(List<Row> rows, boolean churn, Path csv, boolean rowsPossible, Path rowsOut) throws IOException {
        out.println();
        out.println("=== Totals by status ===");
        Map<String, long[]> byStatus = new TreeMap<>();
        for (Row r : rows) {
            long[] t = byStatus.computeIfAbsent(r.status, k -> new long[2]);
            t[0]++;
            t[1] += r.delta;
        }
        byStatus.forEach((s, t) -> out.printf("  %-10s %5d tables   net_row_delta %+d%n", s, t[0], t[1]));
        out.println();
        int n = 0;
        if (churn) {
            out.println("=== Top 40 real row churn (raw where real is n/a), changed/added/removed only ===");
            out.printf("  %-52s %11s %11s %11s %11s %9s %10s %10s %10s %10s  %s%n", "table", "real_added", "real_removed", "raw_added", "raw_removed", "delta",
                    "dup_rm", "lost", "dup_add", "new", "status / judged without");
            for (Row r : rows) {
                if (!r.status.equals("unchanged") && ++n <= 40) {
                    out.printf("  %-52s %11s %11s %11s %11s %+9d %10s %10s %10s %10s  %s%n", r.schema + "." + r.table,
                            r.realAdded == null ? "n/a" : r.realAdded, r.realRemoved == null ? "n/a" : r.realRemoved,
                            r.rowsAdded == null ? "" : r.rowsAdded, r.rowsRemoved == null ? "" : r.rowsRemoved, r.delta,
                            blank(r.dupRemoved), blank(r.lostRemoved), blank(r.dupAdded), blank(r.newAdded),
                            r.status + (r.judgedWithout.isEmpty() ? "" : "  (judged without " + r.judgedWithout + ")"));
                }
            }
        } else {
            out.println("=== Top 40 changed / added / removed tables (by |delta|) ===");
            out.printf("  %-52s %12s %12s %9s  %-9s  %s%n", "table", "before", "after", "delta", "real", "status");
            for (Row r : rows) {
                if (!r.status.equals("unchanged") && ++n <= 40) {
                    out.printf("  %-52s %12s %12s %+9d  %-9s  %s%n", r.schema + "." + r.table,
                            r.before == null ? "" : r.before, r.after == null ? "" : r.after, r.delta, r.realStatus, r.status);
                }
            }
        }
        out.println();
        out.println("wrote comparison CSV: " + csv);
        for (Row r : rows) {
            if (r.updated != null && (r.updated > 0 || (r.ambiguous != null && r.ambiguous > 0))) {
                out.println("keyed " + r.schema + "." + r.table + " [" + r.key + "]: ~" + r.updated + " updated, " + r.ambiguous
                        + " ambiguous key(s); see rows/" + r.schema + "." + r.table + ".updated.tsv and .ambiguous.tsv");
            }
            if (!r.nullKeys.isEmpty()) {
                out.println("keyed " + r.schema + "." + r.table + " [" + r.key + "]: rows with a NULL in a key column (before/after): " + r.nullKeys
                        + "; they are not paired by key, only by content");
            }
            if (!r.schemaNote.isEmpty()) {
                out.println("note " + r.schema + "." + r.table + ": " + r.schemaNote);
            }
        }
        if (churn) {
            out.println("(with exact raw + real rows_added / rows_removed churn columns, and the split of the real churn:");
            out.println(" dup_rm / dup_add = extra copies of a row that exists on both sides removed / added;");
            out.println(" lost / new = rows whose content is only in before / only in after)");
            if (rows.stream().anyMatch(r -> !r.judgedWithout.isEmpty() && !r.status.equals("unchanged"))) {
                out.println("(\"judged without\": --across-databases left these columns out of the comparison, so rows that differ only in them");
                out.println(" look identical and can pair off as duplicates; see the README)");
            }
        }
        if (rowsPossible) {
            long tables = 0;
            if (Files.isDirectory(rowsOut)) {
                try (var s = Files.list(rowsOut)) {
                    tables = s.map(p -> p.getFileName().toString().replaceAll("\\.(added|removed|updated|ambiguous)\\.tsv$", "")).distinct().count();
                }
            }
            out.println("wrote changed rows for " + tables + " table(s) to: " + rowsOut);
        }
    }
}
