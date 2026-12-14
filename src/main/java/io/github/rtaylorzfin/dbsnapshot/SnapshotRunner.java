package io.github.rtaylorzfin.dbsnapshot;

import org.apache.commons.csv.CSVFormat;
import org.apache.commons.csv.CSVPrinter;
import org.apache.commons.csv.QuoteMode;
import org.postgresql.PGConnection;
import org.postgresql.copy.CopyManager;

import java.io.BufferedOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;

/**
 * One CSV row per table (row count, content hash, real hash), optionally with each
 * table's sorted per-row hashes and rows. Layout under the output directory:
 * <pre>
 * summary.csv
 * mode.txt                                 same-db or across-databases: how the churn columns were resolved
 * hashes/&lt;schema&gt;.&lt;table&gt;.md5        sorted per-row hashes
 * hashes/&lt;schema&gt;.&lt;table&gt;.real.md5   same over the meaningful columns (tables with churn columns only)
 * rows/&lt;schema&gt;.&lt;table&gt;.rows.tsv      header, then real hash + every column, COPY text format
 * </pre>
 * The hashing and sorting happen in Postgres; the rows come back through COPY ... TO
 * STDOUT straight into files, so nothing a table-size is held in the JVM.
 * content_hash is md5 of the per-row hashes concatenated in hash (C) order.
 */
public class SnapshotRunner {
    public static final String SUMMARY = "summary.csv";
    public static final String HASHES = "hashes";
    public static final String ROWS = "rows";
    /** Small file next to summary.csv naming the churn mode the excluded sets were resolved in. */
    public static final String MODE_FILE = "mode.txt";
    /** name= and sha256= of the registry the excluded sets came from, next to mode.txt. */
    public static final String REGISTRY_FILE = "registry.txt";
    /** A copy of the rules file the snapshot used, byte for byte (a one-line comment when there was none). */
    public static final String RULES_FILE = "rules.yaml";
    /** With --references=content: each resolved column, what it resolves to, and the dangling and unmatched counts. */
    public static final String REFERENCES_FILE = "references.tsv";
    static final String NO_RULES_TEXT = "# automatic rules only: this snapshot was taken without --registry\n";
    public static final String MODE_SAME_DB = "same-db";
    public static final String MODE_ACROSS_DATABASES = "across-databases";
    /** How both tools write CSV: comma, quote only when needed, "\n" line ends (Commons CSV defaults to "\r\n"). */
    static final CSVFormat CSV_FORMAT = CSVFormat.DEFAULT.builder()
            .setQuoteMode(QuoteMode.MINIMAL)
            .setRecordSeparator("\n")
            .get();

    public static final String SUMMARY_HEADER = "schema_name,table_name,row_count,content_hash,excluded_cols,real_hash";
    static final Pattern TABLE_NAME = Pattern.compile("^[A-Za-z_][A-Za-z0-9_]*\\.[A-Za-z_][A-Za-z0-9_]*$");

    public static class Options {
        public Path outdir;
        public List<String> tables = new ArrayList<>();
        public List<String> schemas = new ArrayList<>();
        public Pattern exclude;
        public boolean hashes;
        public boolean rows;
        public boolean force;
        public String registry;   // null: no registry; "zfin": bundled; else a file path
        public boolean acrossDatabases;
        /** --catalog: also read generated (identity / nextval) columns and foreign keys from the database catalog. */
        public boolean catalog;
        /** "id" (default) hashes a reference as its id; "content" as the referenced row's content. */
        public boolean referencesContent;
        public int referenceDepth = References.DEFAULT_DEPTH;

        /** Build from parsed flags (and their env fallbacks). Throws UsageException. */
        public static Options from(CliArgs a) {
            Options o = new Options();
            String outdir = a.get("outdir");
            if (outdir == null) {
                throw new UsageException("--outdir is required (there is no default output location)");
            }
            o.outdir = Path.of(outdir);
            o.tables = CliArgs.splitList(a.get("tables"));
            for (String t : o.tables) {
                if (!TABLE_NAME.matcher(t).matches()) {
                    throw new UsageException("--tables: not a schema.table name: " + t);
                }
            }
            o.schemas = CliArgs.splitList(a.get("schemas"));
            String ex = a.get("exclude");
            if (ex != null) {
                try {
                    o.exclude = Pattern.compile(ex);
                } catch (java.util.regex.PatternSyntaxException e) {
                    throw new UsageException("--exclude: bad regex: " + e.getMessage());
                }
            }
            o.rows = a.has("with-rows");
            o.hashes = a.has("with-hashes") || o.rows;   // rows are keyed by hash
            o.force = a.has("force");
            o.acrossDatabases = a.has("across-databases");
            o.catalog = a.has("catalog");
            String refs = a.get("references") == null ? "id" : a.get("references");
            if (!refs.equals("id") && !refs.equals("content")) {
                throw new UsageException("--references: expected id or content, not '" + refs + "'");
            }
            o.referencesContent = refs.equals("content");
            if (o.referencesContent && o.acrossDatabases) {
                throw new UsageException("--references=content is right across databases already (ids no longer count); drop --across-databases");
            }
            if (a.get("reference-depth") != null) {
                try {
                    o.referenceDepth = References.parseDepth(a.get("reference-depth"));
                } catch (NumberFormatException e) {
                    throw new UsageException("--reference-depth: not a number: " + a.get("reference-depth"));
                }
            }
            o.registry = a.get("registry");
            return o;
        }
    }

    private static final class TableRef {
        final String schema;
        final String table;
        final long oid;

        TableRef(String schema, String table, long oid) {
            this.schema = schema;
            this.table = table;
            this.oid = oid;
        }

        String fqn() {
            return schema + "." + table;
        }

        String quoted() {
            return ident(schema) + "." + ident(table);
        }
    }

    /** The churn mode a snapshot was taken in; snapshots from before the mode existed are same-db. */
    static String readMode(Path dir) throws IOException {
        Path f = dir.resolve(MODE_FILE);
        return Files.isRegularFile(f) ? new String(Files.readAllBytes(f), StandardCharsets.UTF_8).trim() : MODE_SAME_DB;
    }

    /** {name, sha256} of the registry a snapshot used, or null for a snapshot that did not record one. */
    static String[] readRegistry(Path dir) throws IOException {
        Path f = dir.resolve(REGISTRY_FILE);
        if (!Files.isRegularFile(f)) {
            return null;
        }
        String name = "";
        String sha = "";
        String origin = null;
        for (String line : Files.readAllLines(f, StandardCharsets.UTF_8)) {
            if (line.startsWith("name=")) {
                name = line.substring(5);
            } else if (line.startsWith("sha256=")) {
                sha = line.substring(7);
            } else if (line.startsWith("origin=")) {
                origin = line.substring(7);
            }
        }
        if (origin == null) { // written by 0.1.x / early 0.2: infer
            origin = name.equals("none") ? ChurnRules.ORIGIN_NONE
                    : ChurnColumns.BUNDLED.contains(name) ? ChurnRules.ORIGIN_BUNDLED : ChurnRules.ORIGIN_FILE;
        }
        return new String[]{name, sha, origin};
    }

    /** table -> same-db columns that a snapshot (taken with --across-databases) left out of its real hash. */
    static java.util.Map<String, String> readSameDbLeftOut(Path dir) throws IOException {
        java.util.Map<String, String> m = new java.util.HashMap<>();
        Path f = dir.resolve(REGISTRY_FILE);
        if (Files.isRegularFile(f)) {
            for (String line : Files.readAllLines(f, StandardCharsets.UTF_8)) {
                if (line.startsWith("same_db_left_out=")) {
                    for (String e : line.substring("same_db_left_out=".length()).split(";")) {
                        int colon = e.indexOf(':');
                        if (colon > 0) {
                            m.put(e.substring(0, colon), e.substring(colon + 1));
                        }
                    }
                }
            }
        }
        return m;
    }

    /** {@code schema.table} with both parts quoted. */
    static String quoteTable(String fqn) {
        int dot = fqn.indexOf('.');
        return ident(fqn.substring(0, dot)) + "." + ident(fqn.substring(dot + 1));
    }

    static String ident(String s) {
        return '"' + s.replace("\"", "\"\"") + '"';
    }

    /** ';'-separated column names -> a quoted ROW(...) expression. */
    static String rowExpr(List<String> cols) {
        return rowExpr(null, cols, ColumnSql.PLAIN);
    }

    static String rowExpr(String schemaTable, List<String> cols, ColumnSql columnSql) {
        StringBuilder sb = new StringBuilder("ROW(");
        for (int i = 0; i < cols.size(); i++) {
            if (i > 0) {
                sb.append(',');
            }
            sb.append(columnSql.of(schemaTable, cols.get(i)));
        }
        return sb.append(')').toString();
    }

    /** How meaningful columns enter the real hash; see {@link ColumnSql}. */
    ColumnSql columnSql = ColumnSql.PLAIN;

    /** table -> {rows with a NULL key column, duplicate keys, rows beyond the first of a duplicated key}, from writing key files. */
    private final Map<String, long[]> keyStats = new java.util.TreeMap<>();

    private final Connection conn;
    private final Options opt;
    private final PrintStream out;

    public SnapshotRunner(Connection conn, Options opt, PrintStream out) {
        this.conn = conn;
        this.opt = opt;
        this.out = out;
    }

    public void run() throws IOException, SQLException {
        try {
            runSnapshot();
        } finally {
            Perms.openUp(opt.outdir);   // also after a failure: a half-made snapshot should still be removable by the host user
        }
    }

    private void runSnapshot() throws IOException, SQLException {
        Path summary = opt.outdir.resolve(SUMMARY);
        if (Files.exists(summary)) {
            if (!opt.force) {
                throw new UsageException(summary + " already exists; use --force to replace that snapshot");
            }
            clearOldFiles();
        }
        Perms.createDirectories(opt.outdir);
        if (opt.hashes) {
            Perms.createDirectories(opt.outdir.resolve(HASHES));
        }
        if (opt.rows) {
            Perms.createDirectories(opt.outdir.resolve(ROWS));
        }

        List<TableRef> tables = listTables();
        for (String t : opt.tables) {
            if (tables.stream().noneMatch(r -> r.fqn().equals(t))) {
                throw new UsageException("--tables: no such table: " + t);
            }
        }
        ChurnRules rules = ChurnColumns.loadRegistry(opt.registry).acrossDatabases(opt.acrossDatabases).catalog(opt.catalog);
        Map<String, ChurnRules.TableColumns> cols = ChurnColumns.resolve(conn, opt.schemas, opt.tables, rules);

        Map<String, PlanInfo> plans = new java.util.HashMap<>();
        References refs = null;
        if (opt.referencesContent) {
            refs = new References(conn, rules, opt.referenceDepth);
            for (ChurnRules.TableColumns tc : cols.values()) {
                if (opt.exclude != null && opt.exclude.matcher(tc.fqn()).find()) {
                    continue;
                }
                References.Ctx ctx = new References.Ctx();
                java.util.ArrayDeque<String> chain = new java.util.ArrayDeque<>();
                chain.push(tc.fqn());
                References.Plan plan = refs.plan(tc, "snap_row", 0, chain, ctx);
                if (!plan.resolved()) {
                    continue;
                }
                for (References.Ref r : plan.refs) {
                    for (ChurnRules.ColumnInfo ci : tc.columns) {
                        if (ci.name.equals(r.column)) {
                            ci.resolution = r.describe();
                        }
                    }
                }
                tc.excluded.clear();
                tc.meaningful.clear();
                for (ChurnRules.ColumnInfo ci : tc.columns) {
                    (plan.contributing.contains(ci.name) ? tc.meaningful : tc.excluded).add(ci.name);
                }
                plans.put(tc.fqn(), new PlanInfo(plan, ctx));
            }
        }
        java.util.Map<String, String> header = new java.util.TreeMap<>();
        header.put("mode", opt.acrossDatabases ? MODE_ACROSS_DATABASES : MODE_SAME_DB);
        header.put("references", opt.referencesContent ? "content" : "id");
        for (ChurnRules.TableColumns tc : cols.values()) {
            if (tc.key.isEmpty() || (opt.exclude != null && opt.exclude.matcher(tc.fqn()).find())) {
                continue;
            }
            for (String k : tc.key) {
                ChurnRules.ColumnInfo ci = tc.columns.stream().filter(x -> x.name.equals(k)).findFirst().orElse(null);
                if (ci == null) {
                    throw new UsageException(tc.fqn() + " key: no such column: " + k);
                }
                if (!tc.meaningful.contains(k)) {
                    throw new UsageException(tc.fqn() + " key column " + k + " is excluded (" + ci.source
                            + "): a key must be made of columns that count towards the real hash");
                }
            }
            header.put("key." + tc.fqn(), String.join(",", tc.key));
        }
        out.println("Rules: " + ChurnColumns.rulesLine(rules.registryName(), rules.registrySha256(), rules.registryOrigin()));
        out.println("Snapshotting " + tables.size() + " tables to " + opt.outdir);
        Files.write(opt.outdir.resolve(RULES_FILE),
                rules.registryBytes() != null ? rules.registryBytes() : NO_RULES_TEXT.getBytes(StandardCharsets.UTF_8));
        Files.write(opt.outdir.resolve(MODE_FILE),
                ((opt.acrossDatabases ? MODE_ACROSS_DATABASES : MODE_SAME_DB) + "\n").getBytes(StandardCharsets.UTF_8));
        StringBuilder leftOut = new StringBuilder();
        for (ChurnRules.TableColumns tc : cols.values()) {
            List<String> l = rules.sameDbLeftOut(tc.fqn(), tc.excluded);
            if (!l.isEmpty()) {
                leftOut.append(leftOut.length() > 0 ? ";" : "").append(tc.fqn()).append(':').append(String.join(",", l));
            }
        }
        Files.write(opt.outdir.resolve(REGISTRY_FILE),
                ("name=" + rules.registryName() + "\nsha256=" + rules.registrySha256() + "\norigin=" + rules.registryOrigin() + "\ncatalog=" + (rules.catalog() ? "on" : "off") + "\nreferences=" + (opt.referencesContent ? "content" : "id")
                        + "\nsame_db_left_out=" + leftOut + "\n").getBytes(StandardCharsets.UTF_8));
        List<String[]> refRows = new ArrayList<>();
        Path tmp = opt.outdir.resolve(SUMMARY + ".tmp");
        try (CSVPrinter printer = new CSVPrinter(Files.newBufferedWriter(tmp, StandardCharsets.UTF_8), CSV_FORMAT)) {
            printer.printRecord((Object[]) SUMMARY_HEADER.split(","));
            for (TableRef t : tables) {
                if (opt.exclude != null && opt.exclude.matcher(t.fqn()).find()) {
                    out.println("skip   " + t.fqn());
                    continue;
                }
                ChurnRules.TableColumns tc = cols.get(t.fqn());
                List<String> excluded = tc == null ? List.of() : tc.excluded;
                List<String> meaningful = tc == null ? List.of() : tc.meaningful;
                PlanInfo pi = plans.get(t.fqn());
                String[] r = snapshot(t, excluded, meaningful, tc == null ? List.of() : tc.key, pi);
                out.println("snap   " + t.fqn() + "  (rows=" + r[0] + ")");
                if (pi != null) {
                    for (References.Ref ref : pi.plan.refs) {
                        long dangling = count(pi.ctx.with() + pi.plan.danglingSql.get(ref.column));
                        long unmatched = ref.resolver == null ? 0 : count(pi.ctx.with() + pi.plan.unmatchedSql.get(ref.column));
                        refRows.add(new String[]{t.fqn(), ref.column, ref.source, ref.describe(), String.valueOf(dangling), String.valueOf(unmatched),
                                ref.resolves.values().stream().map(x -> x.table).distinct().collect(java.util.stream.Collectors.joining(";"))});
                        if (dangling > 0 || unmatched > 0) {
                            out.println("       " + ref.column + ": " + dangling + " dangling, " + unmatched + " unmatched");
                        }
                    }
                }
                printer.printRecord(t.schema, t.table, r[0], r[1], String.join(";", excluded), r[2]);
            }
        }
        for (Map.Entry<String, long[]> e : keyStats.entrySet()) {
            header.put("keystats." + e.getKey(), "null_rows=" + e.getValue()[0] + ",duplicate_keys=" + e.getValue()[1] + ",duplicate_rows=" + e.getValue()[2]);
        }
        RulesFile.write(opt.outdir, rules, cols.values(), header);
        if (opt.referencesContent) {
            StringBuilder sb = new StringBuilder("table\tcolumn\tsource\tresolved\tdangling\tunmatched\ttargets\n");
            for (String[] r : refRows) {
                sb.append(String.join("\t", r)).append('\n');
            }
            for (String n : refs.notes) {
                sb.append("# note: ").append(n).append('\n');
            }
            Files.write(opt.outdir.resolve(REFERENCES_FILE), sb.toString().getBytes(StandardCharsets.UTF_8));
            for (String n : refs.notes) {
                out.println("note: " + n);
            }
        }
        Files.move(tmp, summary, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        out.println("done. " + tables.size() + " tables in " + summary);
    }

    private long count(String sql) throws SQLException {
        try (Statement st = conn.createStatement(); ResultSet rs = st.executeQuery(sql)) {
            rs.next();
            return rs.getLong(1);
        }
    }

    /** What --references=content adds to one table's queries. */
    private static final class PlanInfo {
        final References.Plan plan;
        final References.Ctx ctx;

        PlanInfo(References.Plan plan, References.Ctx ctx) {
            this.plan = plan;
            this.ctx = ctx;
        }
    }

    /** --force: remove the previous snapshot's files so none are left over to mislead a comparison. */
    private void clearOldFiles() throws IOException {
        for (String sub : new String[]{HASHES, ROWS}) {
            Path d = opt.outdir.resolve(sub);
            if (Files.isDirectory(d)) {
                try (DirectoryStream<Path> ds = Files.newDirectoryStream(d)) {
                    for (Path p : ds) {
                        String n = p.getFileName().toString();
                        if (n.endsWith(".md5") || n.endsWith(".rows.tsv")) {
                            Files.delete(p);
                        }
                    }
                }
            }
        }
    }

    private List<TableRef> listTables() throws SQLException {
        String sql = "SELECT n.nspname, c.relname, c.oid FROM pg_class c\n"
                + "JOIN pg_namespace n ON n.oid = c.relnamespace\n"
                + "WHERE c.relkind = 'r'\n"
                + ChurnColumns.SchemaFilter.sql(opt.schemas)
                + (opt.tables.isEmpty() ? "" : "  AND n.nspname || '.' || c.relname = ANY (?)\n")
                + "ORDER BY 1, 2";
        List<TableRef> out = new ArrayList<>();
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            int i = 1;
            if (!opt.schemas.isEmpty()) {
                ps.setArray(i++, conn.createArrayOf("text", opt.schemas.toArray()));
            }
            if (!opt.tables.isEmpty()) {
                ps.setArray(i, conn.createArrayOf("text", opt.tables.toArray()));
            }
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    out.add(new TableRef(rs.getString(1), rs.getString(2), rs.getLong(3)));
                }
            }
        }
        return out;
    }

    /** @return {row_count, content_hash, real_hash} */
    private String[] snapshot(TableRef t, List<String> excluded, List<String> meaningful, List<String> keyCols, PlanInfo pi) throws IOException, SQLException {
        String realExpr = excluded.isEmpty() ? null : "md5(" + rowExpr(t.fqn(), meaningful, columnSql) + "::text)";
        String with = "";
        String joins = "";
        if (pi != null) {   // --references=content: a resolved reference enters the hash as the referenced row's hash
            realExpr = "md5(" + rowExpr(t.fqn(), meaningful, (st, c) -> pi.plan.expr.get(c)) + "::text)";
            with = pi.ctx.with();
            joins = " " + String.join(" ", pi.plan.joins);
        }
        String q = t.quoted();
        if (!opt.hashes) {
            // count + content hash in one pass, hashing and ordering inside Postgres.
            String sql = with + "SELECT count(*), coalesce(md5(string_agg(h, '' ORDER BY h COLLATE \"C\")), ''),\n"
                    + "       coalesce(md5(string_agg(r, '' ORDER BY r COLLATE \"C\")), '')\n"
                    + "FROM (SELECT md5(snap_row::text) AS h, " + (realExpr == null ? "NULL::text" : realExpr) + " AS r FROM " + q + " snap_row" + joins + ") s";
            try (Statement st = conn.createStatement(); ResultSet rs = st.executeQuery(sql)) {
                rs.next();
                String hash = rs.getString(2);
                return new String[]{String.valueOf(rs.getLong(1)), hash, realExpr == null ? hash : rs.getString(3)};
            }
        }
        CopyManager cm = ((PGConnection) conn.unwrap(PGConnection.class)).getCopyAPI();
        Path hashes = opt.outdir.resolve(HASHES);
        long count;
        String hash;
        DigestCountingStream ds;
        try (OutputStream os = new BufferedOutputStream(Files.newOutputStream(hashes.resolve(t.fqn() + ".md5")), 1 << 16)) {
            ds = new DigestCountingStream(os);
            cm.copyOut("COPY (SELECT md5(snap_row::text) FROM " + q + " snap_row ORDER BY md5(snap_row::text) COLLATE \"C\") TO STDOUT", ds);
            ds.flush();
        }
        count = ds.lines();
        hash = ds.hexDigest();
        String realHash = hash;
        if (realExpr != null) {
            DigestCountingStream rd;
            try (OutputStream os = new BufferedOutputStream(Files.newOutputStream(hashes.resolve(t.fqn() + ".real.md5")), 1 << 16)) {
                rd = new DigestCountingStream(os);
                cm.copyOut(pi == null
                        ? "COPY (SELECT " + realExpr + " FROM " + q + " ORDER BY " + realExpr + " COLLATE \"C\") TO STDOUT"
                        : "COPY (" + with + "SELECT rh FROM (SELECT " + realExpr + " AS rh FROM " + q + " snap_row" + joins + ") s ORDER BY rh COLLATE \"C\") TO STDOUT", rd);
                rd.flush();
            }
            realHash = count == 0 ? "" : rd.hexDigest();
        }
        if (!keyCols.isEmpty()) {
            // key_hash <TAB> real_hash, sorted: lets compare tell an updated row from one lost plus one added.
            // A row with a NULL in a key column has no key: its key hash is 'null:' + its real hash, so such rows
            // are matched by content (as without a key) and not lumped into one group.
            StringBuilder inner = new StringBuilder();
            StringBuilder keyList = new StringBuilder();
            StringBuilder anyNull = new StringBuilder();
            for (int i = 0; i < keyCols.size(); i++) {
                String e = pi != null && pi.plan.expr.containsKey(keyCols.get(i)) ? pi.plan.expr.get(keyCols.get(i)) : "snap_row." + ident(keyCols.get(i));
                inner.append(", ").append(e).append(" AS snap_k").append(i);
                keyList.append(i > 0 ? "," : "").append("s.snap_k").append(i);
                anyNull.append(i > 0 ? " OR " : "").append("s.snap_k").append(i).append(" IS NULL");
            }
            KeyStatsStream ks;
            try (OutputStream os = new BufferedOutputStream(Files.newOutputStream(hashes.resolve(t.fqn() + ".key.md5")), 1 << 16)) {
                ks = new KeyStatsStream(os);
                cm.copyOut("COPY (" + with + "SELECT kh, rh FROM (SELECT CASE WHEN " + anyNull + " THEN 'null:' || s.snap_rh ELSE md5(ROW(" + keyList + ")::text) END AS kh, s.snap_rh AS rh"
                        + " FROM (SELECT " + (realExpr != null ? realExpr : "md5(snap_row::text)") + " AS snap_rh" + inner
                        + " FROM " + q + " snap_row" + joins + ") s) t ORDER BY kh COLLATE \"C\", rh COLLATE \"C\") TO STDOUT", ks);
                ks.flush();
            }
            keyStats.put(t.fqn(), new long[]{ks.nullKeyRows, ks.duplicateKeys, ks.duplicateRows});
            if (ks.nullKeyRows > 0 || ks.duplicateRows > 0) {
                out.println("       warning: key [" + String.join(",", keyCols) + "] of " + t.fqn() + " is not a key here: "
                        + (ks.nullKeyRows > 0 ? ks.nullKeyRows + " rows have a NULL in a key column (matched by content, not by key)" : "")
                        + (ks.nullKeyRows > 0 && ks.duplicateRows > 0 ? "; " : "")
                        + (ks.duplicateRows > 0 ? ks.duplicateKeys + " keys are shared by " + (ks.duplicateRows + ks.duplicateKeys) + " rows (changes under a shared key are reported as ambiguous)" : ""));
            }
        }
        if (opt.rows) {
            String key = realExpr != null ? realExpr : "md5(snap_row::text)";
            String header;
            try (Statement st = conn.createStatement();
                 ResultSet rs = st.executeQuery("SELECT 'real_hash' || string_agg(E'\\t' || attname, '' ORDER BY attnum)"
                         + " FROM pg_attribute WHERE attrelid = " + t.oid + " AND attnum > 0 AND NOT attisdropped")) {
                rs.next();
                header = rs.getString(1);
            }
            try (OutputStream os = new BufferedOutputStream(Files.newOutputStream(opt.outdir.resolve(ROWS).resolve(t.fqn() + ".rows.tsv")), 1 << 16)) {
                if (pi == null) {
                    os.write(((header == null ? "" : header) + "\n").getBytes(StandardCharsets.UTF_8));
                    cm.copyOut("COPY (SELECT " + key + ", snap_row.* FROM " + q + " snap_row ORDER BY " + key + " COLLATE \"C\") TO STDOUT", os);
                } else {
                    // the value each resolved column contributed is written too, so a reviewer can see why two rows differ
                    StringBuilder extraCols = new StringBuilder();
                    StringBuilder extraHeader = new StringBuilder();
                    for (References.Ref r : pi.plan.refs) {
                        extraCols.append(", ").append(pi.plan.expr.get(r.column)).append(" AS ").append(ident(r.column + "__ref_hash"));
                        extraHeader.append('\t').append(r.column).append("__ref_hash");
                    }
                    os.write(((header == null ? "" : header) + extraHeader + "\n").getBytes(StandardCharsets.UTF_8));
                    // ordered by the expression itself, not by an alias a table column could share
                    cm.copyOut("COPY (" + with + "SELECT " + realExpr + ", snap_row.*" + extraCols + " FROM " + q + " snap_row" + joins
                            + " ORDER BY " + realExpr + " COLLATE \"C\") TO STDOUT", os);
                }
            }
        }
        return new String[]{String.valueOf(count), hash, realHash};
    }
}
