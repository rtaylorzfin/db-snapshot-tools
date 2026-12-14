package io.github.rtaylorzfin.dbsnapshot;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Deque;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;

/**
 * {@code --references=content}: a column that points at another table's key is hashed as the content
 * of the row it points at (the parent's real hash) instead of as the id, so ids assigned in a different
 * order by another load do not show as change. See docs/design-hash-referenced-row.md.
 * <p>
 * Which columns are references: those the rules file declares ({@code references:}), and single-column
 * foreign keys from the catalog; the rules file wins. A reference is resolved only when the target's key
 * churns, i.e. the target table's own rules exclude its key column ({@code resolve: auto}); {@code always}
 * and {@code never} override that. A reference through a resolver (ids of any object type) resolves each
 * type that qualifies and keeps the others as ids.
 */
final class References {
    static final int DEFAULT_DEPTH = 3;
    static final String DANGLING = "dangling";

    /** --reference-depth N: a non-negative number of hops (0 follows no reference). */
    static int parseDepth(String s) {
        int n;
        try {
            n = Integer.parseInt(s);
        } catch (NumberFormatException e) {
            throw new UsageException("--reference-depth: not a number: " + s);
        }
        if (n < 0) {
            throw new UsageException("--reference-depth: must be 0 or more (0 follows no reference), not " + n);
        }
        return n;
    }
    private static final Pattern IDENT = Pattern.compile("[A-Za-z_][A-Za-z0-9_]*");

    private final Connection conn;
    private final ChurnRules rules;
    private final int maxDepth;
    private final Map<String, ChurnRules.TableColumns> base = new HashMap<>();
    private final Map<String, Map<String, String[]>> lookups = new HashMap<>();
    private final Map<String, Boolean> uniqueCache = new HashMap<>();
    /** Things the reader of a snapshot should know: cycles and depth limits that left a reference as an id. */
    final List<String> notes = new ArrayList<>();

    References(Connection conn, ChurnRules rules, int maxDepth) {
        this.conn = conn;
        this.rules = rules;
        this.maxDepth = maxDepth;
    }

    /** One value a resolved column can point at. */
    static final class Target {
        final String table;
        final String key;
        final String why;
        /** The parent's effective signature (set when its CTE is planned): what its hash depends on, recursively. */
        String sig;

        Target(String table, String key, String why) {
            this.table = table;
            this.key = key;
            this.why = why;
        }
    }

    /** A column that references another table and resolves to at least one target. */
    static final class Ref {
        String column;
        String source;                 // "rules file" or "catalog"
        String resolver;               // null for a direct reference
        String pattern;                // resolver's type pattern
        final Map<String, Target> resolves = new LinkedHashMap<>();   // type ("" when direct) -> target
        final List<String> keepsTypes = new ArrayList<>();            // types kept as ids (via only)
        String keepsReason = "";
        List<String> allTypes = new ArrayList<>();

        /** What this reference's hash depends on in the targets: each target's signature, recursively. */
        String refSig() {
            StringBuilder sb = new StringBuilder();
            for (Map.Entry<String, Target> e : resolves.entrySet()) {
                sb.append(e.getKey()).append(':').append(e.getValue().table).append('.').append(e.getValue().key)
                        .append('{').append(e.getValue().sig).append('}');
            }
            return sb.toString();
        }

        String describe() {
            String text = describeTargets();
            if (resolves.values().stream().anyMatch(t -> t.sig == null)) {
                return text;
            }
            // the child's hash also depends on the parent's rules: a change there must show as a rules difference here
            return text + "; parent rules " + ChurnColumns.sha256(refSig().getBytes(java.nio.charset.StandardCharsets.UTF_8)).substring(0, 12);
        }

        private String describeTargets() {
            StringBuilder sb = new StringBuilder();
            if (resolver == null) {
                Target t = resolves.get("");
                sb.append("-> ").append(t.table).append('.').append(t.key).append("; resolved (").append(t.why).append(')');
            } else {
                sb.append("via ").append(resolver).append("; resolves ").append(String.join(", ", resolves.keySet()));
                String why = resolves.values().iterator().next().why;
                sb.append(" (").append(why).append(')');
                if (!keepsTypes.isEmpty()) {
                    sb.append("; keeps ").append(keepsTypes.size()).append(" other type").append(keepsTypes.size() == 1 ? "" : "s")
                            .append(" as ids (").append(keepsReason).append(')');
                }
            }
            return sb.toString();
        }
    }

    ChurnRules.TableColumns base(String fqn) throws SQLException {
        if (!base.containsKey(fqn)) {
            base.put(fqn, ChurnColumns.resolve(conn, List.of(), List.of(fqn), rules).get(fqn));
        }
        return base.get(fqn);
    }

    private static boolean keyChurns(ChurnRules.TableColumns t, String key) {
        for (ChurnRules.ColumnInfo c : t.columns) {
            if (c.name.equals(key)) {
                return c.excluded;
            }
        }
        return false;
    }

    private boolean isUnique(String table, String key) throws SQLException {
        String k = table + "." + key;
        Boolean u = uniqueCache.get(k);
        if (u == null) {
            String sql = "SELECT EXISTS (SELECT 1 FROM pg_index i JOIN pg_class c ON c.oid = i.indrelid JOIN pg_namespace n ON n.oid = c.relnamespace\n"
                    + " JOIN pg_attribute a ON a.attrelid = c.oid AND a.attnum = i.indkey[0]\n"
                    + " WHERE i.indisunique AND i.indnkeyatts = 1 AND i.indpred IS NULL AND i.indexprs IS NULL\n"
                    + " AND n.nspname || '.' || c.relname = ? AND a.attname = ?)";
            try (PreparedStatement ps = conn.prepareStatement(sql)) {
                ps.setString(1, table);
                ps.setString(2, key);
                try (ResultSet rs = ps.executeQuery()) {
                    rs.next();
                    u = rs.getBoolean(1);
                }
            }
            uniqueCache.put(k, u);
        }
        return u;
    }

    private Map<String, String[]> lookup(ChurnRules.Resolver r) throws SQLException {
        Map<String, String[]> m = lookups.get(r.name);
        if (m == null) {
            for (String id : new String[]{r.key, r.table, r.column}) {
                if (!IDENT.matcher(id).matches()) {
                    throw new UsageException("resolver " + r.name + ": '" + id + "' is not a plain column name");
                }
            }
            try (PreparedStatement ps = conn.prepareStatement("SELECT substring('' from ?)")) {
                ps.setString(1, r.pattern);
                ps.execute();
            } catch (SQLException e) {
                throw new UsageException("resolver " + r.name + ": pattern '" + r.pattern + "' is not a valid PostgreSQL regular expression: "
                        + e.getMessage().split("\n")[0].replaceFirst("^ERROR:\\s*", ""));
            }
            m = new LinkedHashMap<>();
            String lookupSchema = r.lookup.substring(0, r.lookup.indexOf('.'));
            String sql = "SELECT " + SnapshotRunner.ident(r.key) + ", " + SnapshotRunner.ident(r.table) + ", " + SnapshotRunner.ident(r.column)
                    + " FROM " + SnapshotRunner.quoteTable(r.lookup) + " ORDER BY 1";
            try (java.sql.Statement st = conn.createStatement(); ResultSet rs = st.executeQuery(sql)) {
                while (rs.next()) {
                    String table = rs.getString(2);
                    String column = rs.getString(3);
                    if (rs.getString(1) == null || table == null || column == null) {
                        continue;
                    }
                    m.put(rs.getString(1), new String[]{table.contains(".") ? table : lookupSchema + "." + table, column});
                }
            } catch (SQLException e) {
                throw new UsageException("resolver " + r.name + ": cannot read " + r.lookup + ": " + e.getMessage().split("\n")[0]);
            }
            lookups.put(r.name, m);
        }
        return m;
    }

    /** The references of this table that resolve to something under the current rules. */
    List<Ref> refsFor(ChurnRules.TableColumns tc) throws SQLException {
        List<Ref> out = new ArrayList<>();
        for (ChurnRules.ColumnInfo c : tc.columns) {
            ChurnRules.RefSpec spec = rules.declaredReference(tc.fqn(), c.name);
            boolean declared = spec != null;
            if (spec == null) {
                String fk = c.catalogReferences;
                if (fk == null) {
                    continue;
                }
                spec = new ChurnRules.RefSpec(fk, null, "auto");
            }
            if (spec.resolve.equals("never")) {
                continue;
            }
            Ref ref = new Ref();
            ref.column = c.name;
            ref.source = declared ? "rules file" : "catalog";
            if (spec.via == null) {
                String t = spec.target.substring(0, spec.target.lastIndexOf('.'));
                String k = spec.target.substring(spec.target.lastIndexOf('.') + 1);
                ChurnRules.TableColumns tgt = base(t);
                if (tgt == null) {
                    throw new UsageException(tc.fqn() + "." + c.name + " references " + spec.target + ": no such table");
                }
                if (tgt.columns.stream().noneMatch(x -> x.name.equals(k))) {
                    throw new UsageException(tc.fqn() + "." + c.name + " references " + spec.target + ": no such column");
                }
                if (!isUnique(t, k)) {
                    throw new UsageException(tc.fqn() + "." + c.name + " references " + spec.target
                            + ", which is not unique (no primary key or unique index on it), so the join would multiply rows");
                }
                boolean qualifies = spec.resolve.equals("always") || keyChurns(tgt, k);
                if (qualifies) {
                    ref.resolves.put("", new Target(t, k, spec.resolve.equals("always") ? "resolve: always"
                            : "key churns: " + t + "." + k + " excluded"));
                    out.add(ref);
                }
            } else {
                ChurnRules.Resolver r = rules.resolver(spec.via);
                ref.resolver = r.name;
                ref.pattern = r.pattern;
                for (Map.Entry<String, String[]> e : lookup(r).entrySet()) {
                    ref.allTypes.add(e.getKey());
                    String t = e.getValue()[0];
                    String k = e.getValue()[1];
                    ChurnRules.TableColumns tgt = IDENT.matcher(t.substring(t.indexOf('.') + 1)).matches() && IDENT.matcher(t.substring(0, t.indexOf('.'))).matches()
                            ? base(t) : null;
                    boolean usable = tgt != null && tgt.columns.stream().anyMatch(x -> x.name.equals(k)) && isUnique(t, k);
                    boolean qualifies = usable && (spec.resolve.equals("always") || keyChurns(tgt, k));
                    if (qualifies) {
                        ref.resolves.put(e.getKey(), new Target(t, k, spec.resolve.equals("always") ? "resolve: always"
                                : "key churns: " + t + "." + k + " excluded"));
                    } else {
                        ref.keepsTypes.add(e.getKey());
                    }
                }
                ref.keepsReason = spec.resolve.equals("always") ? "no usable unique key" : "key stable";
                if (!ref.resolves.isEmpty()) {
                    out.add(ref);
                }
            }
        }
        return out;
    }

    /** SQL pieces for one table's real hash in content mode. */
    static final class Plan {
        /** Contributing columns in attnum order (meaningful ones plus resolved references). */
        final List<String> contributing = new ArrayList<>();
        final Map<String, String> expr = new HashMap<>();       // column -> SQL expression
        final List<String> joins = new ArrayList<>();
        final List<Ref> refs = new ArrayList<>();
        final Map<String, String> danglingSql = new LinkedHashMap<>();   // column -> count query (without WITH)
        final Map<String, String> unmatchedSql = new LinkedHashMap<>();
        boolean resolved() {
            return !refs.isEmpty();
        }
    }

    /** Shared CTEs of a statement. */
    static final class Ctx {
        final LinkedHashMap<String, String> ctes = new LinkedHashMap<>();
        final Map<String, String> byTarget = new HashMap<>();
        final Map<String, String> sigs = new HashMap<>();
        int n;

        String with() {
            if (ctes.isEmpty()) {
                return "";
            }
            StringBuilder sb = new StringBuilder("WITH ");
            boolean first = true;
            for (Map.Entry<String, String> e : ctes.entrySet()) {
                sb.append(first ? "" : ",\n     ").append(e.getKey()).append(" AS (").append(e.getValue()).append(")");
                first = false;
            }
            return sb.append('\n').toString();
        }
    }

    Plan plan(ChurnRules.TableColumns tc, String alias, int depth, Deque<String> chain, Ctx ctx) throws SQLException {
        Plan p = new Plan();
        // --reference-depth N means N hops: the table at depth N is hashed, but its own references stay ids
        boolean allowed = depth < maxDepth;
        List<Ref> refs = allowed ? refsFor(tc) : new ArrayList<>();
        if (!allowed && hasReferenceColumns(tc)) {
            String note = "depth limit " + maxDepth + " reached at " + tc.fqn() + ": its references stay ids";
            if (!notes.contains(note)) {
                notes.add(note);
            }
        }
        Map<String, Ref> byCol = new HashMap<>();
        for (Ref r : refs) {
            // a reference whose every target is already on the chain would loop
            boolean loops = r.resolves.values().stream().anyMatch(t -> chain.contains(t.table));
            if (loops) {
                notes.add("cycle: " + tc.fqn() + "." + r.column + " points back into " + chain + ": stays an id");
                continue;
            }
            byCol.put(r.column, r);
        }
        int jn = 0;
        for (ChurnRules.ColumnInfo c : tc.columns) {
            Ref r = byCol.get(c.name);
            String plain = alias + "." + SnapshotRunner.ident(c.name);
            if (r == null) {
                if (!c.excluded) {
                    p.contributing.add(c.name);
                    p.expr.put(c.name, plain);
                }
                continue;
            }
            p.contributing.add(c.name);
            p.refs.add(r);
            StringBuilder cs = new StringBuilder();
            List<String> unmatchedTypes = new ArrayList<>();
            if (r.resolver == null) {
                Target t = r.resolves.get("");
                String cte = cte(t, depth, chain, ctx, tc);
                String ja = alias + "_r" + (++jn) + "_" + c.name.replaceAll("[^A-Za-z0-9_]", "_");
                p.joins.add("LEFT JOIN " + cte + " " + ja + " ON " + ja + ".k = " + plain);
                cs.append("CASE WHEN ").append(plain).append(" IS NULL THEN NULL ELSE COALESCE(").append(ja).append(".h, '").append(DANGLING).append("') END");
                p.danglingSql.put(c.name, "SELECT count(*) FROM " + SnapshotRunner.quoteTable(tc.fqn()) + " " + alias + " LEFT JOIN " + cte + " " + ja
                        + " ON " + ja + ".k = " + plain + " WHERE " + plain + " IS NOT NULL AND " + ja + ".k IS NULL");
            } else {
                String typeOf = "substring(" + plain + "::text from '" + r.pattern.replace("'", "''") + "')";
                cs.append("CASE ").append(typeOf);
                StringBuilder danglingWhere = new StringBuilder();
                StringBuilder dj = new StringBuilder();
                for (Map.Entry<String, Target> e : r.resolves.entrySet()) {
                    String cte = cte(e.getValue(), depth, chain, ctx, tc);
                    String ja = alias + "_r" + (++jn);
                    String lit = "'" + e.getKey().replace("'", "''") + "'";
                    p.joins.add("LEFT JOIN " + cte + " " + ja + " ON " + typeOf + " = " + lit + " AND " + ja + ".k::text = " + plain + "::text");
                    dj.append("LEFT JOIN ").append(cte).append(' ').append(ja).append(" ON ").append(typeOf).append(" = ").append(lit)
                            .append(" AND ").append(ja).append(".k::text = ").append(plain).append("::text ");
                    cs.append(" WHEN ").append(lit).append(" THEN COALESCE(").append(ja).append(".h, '").append(DANGLING).append("')");
                    danglingWhere.append(danglingWhere.length() > 0 ? " OR " : "").append('(').append(typeOf).append(" = ").append(lit)
                            .append(" AND ").append(ja).append(".k IS NULL)");
                }
                cs.append(" ELSE ").append(plain).append("::text END");
                p.danglingSql.put(c.name, "SELECT count(*) FROM " + SnapshotRunner.quoteTable(tc.fqn()) + " " + alias + " " + dj + "WHERE " + danglingWhere);
                StringBuilder known = new StringBuilder();
                for (String t : r.allTypes) {
                    known.append(known.length() > 0 ? "," : "").append('\'').append(t.replace("'", "''")).append('\'');
                }
                p.unmatchedSql.put(c.name, "SELECT count(*) FROM " + SnapshotRunner.quoteTable(tc.fqn()) + " " + alias + " WHERE " + plain + " IS NOT NULL AND ("
                        + typeOf + " IS NULL OR " + typeOf + " NOT IN (" + (known.length() == 0 ? "''" : known) + "))");
            }
            p.expr.put(c.name, cs.toString());
        }
        return p;
    }

    /** What a reference to this table hashes: its key when it declares one, else its contributing columns, recursively. */
    private static String signature(ChurnRules.TableColumns parent, Plan pp) {
        List<String> cols = parent.key.isEmpty() ? pp.contributing : parent.key;
        StringBuilder sb = new StringBuilder(parent.key.isEmpty() ? "cols(" : "key(");
        for (String c : cols) {
            sb.append(c);
            for (Ref r : pp.refs) {
                if (r.column.equals(c)) {
                    sb.append("=>").append(r.refSig());
                }
            }
            sb.append(';');
        }
        return sb.append(')').toString();
    }

    private boolean hasReferenceColumns(ChurnRules.TableColumns tc) {
        for (ChurnRules.ColumnInfo c : tc.columns) {
            ChurnRules.RefSpec spec = rules.declaredReference(tc.fqn(), c.name);
            if (spec != null ? !spec.resolve.equals("never") : c.catalogReferences != null) {
                return true;
            }
        }
        return false;
    }

    /** The CTE {@code SELECT key AS k, <parent real hash> AS h FROM parent}, created once per statement. */
    private String cte(Target t, int depth, Deque<String> chain, Ctx ctx, ChurnRules.TableColumns child) throws SQLException {
        // the plan of the parent depends on how deep it is reached and on which tables are above it (cycles),
        // so two paths share a CTE only when both are the same
        java.util.TreeSet<String> above = new java.util.TreeSet<>(chain);
        String memo = t.table + "|" + t.key + "|" + (depth + 1) + "|" + above;
        String name = ctx.byTarget.get(memo);
        if (name != null) {
            t.sig = ctx.sigs.get(memo);
            return name;
        }
        ChurnRules.TableColumns parent = base(t.table);
        chain.push(t.table);
        Plan pp;
        try {
            pp = plan(parent, "p", depth + 1, chain, ctx);
        } finally {
            chain.pop();
        }
        String real;
        if (!pp.resolved() && pp.contributing.size() == parent.columns.size()) {
            real = "md5(p::text)";
        } else {
            StringBuilder row = new StringBuilder("md5(ROW(");
            for (int i = 0; i < pp.contributing.size(); i++) {
                row.append(i > 0 ? "," : "").append(pp.expr.get(pp.contributing.get(i)));
            }
            real = row.append(")::text)").toString();
        }
        String hash = real;
        if (!parent.key.isEmpty()) {
            // the parent declares a natural key: a reference stands for the key, so a changed non-key column
            // of the parent is an update of that row and not a different thing for every row that points at it.
            // A parent row with a NULL in a key column has no key: it stands for its content (as in key.md5).
            StringBuilder row = new StringBuilder("md5(ROW(");
            StringBuilder anyNull = new StringBuilder();
            for (int i = 0; i < parent.key.size(); i++) {
                String e = pp.expr.get(parent.key.get(i));
                if (e == null) {
                    throw new UsageException(parent.fqn() + " key column " + parent.key.get(i) + " does not count towards the real hash, so it cannot identify a row");
                }
                row.append(i > 0 ? "," : "").append(e);
                anyNull.append(i > 0 ? " OR " : "").append('(').append(e).append(") IS NULL");
            }
            hash = "CASE WHEN " + anyNull + " THEN 'null:' || " + real + " ELSE " + row.append(")::text)") + " END";
        }
        t.sig = signature(parent, pp);
        ctx.sigs.put(memo, t.sig);
        name = "ref_" + (++ctx.n);
        ctx.ctes.put(name, "SELECT p." + SnapshotRunner.ident(t.key) + " AS k, " + hash + " AS h FROM " + SnapshotRunner.quoteTable(t.table) + " p "
                + String.join(" ", pp.joins));
        ctx.byTarget.put(memo, name);
        return name;
    }
}
