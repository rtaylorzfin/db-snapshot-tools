package io.github.rtaylorzfin.dbsnapshot;

import java.io.PrintStream;
import java.sql.Connection;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * {@code rules}: show, per table and column, whether the real hash counts it and which rule decided.
 * Uses the same settings as {@code snapshot}, so what it prints is what a snapshot would use.
 */
public final class RulesCli {
    private RulesCli() {
    }

    static final String USAGE = String.join("\n",
            "usage: db-snapshot-tools rules [options] [schema.table ...]",
            "",
            "Show the effective rules: for each column, hashed or excluded, and the rule that decided",
            "(name rule, catalog, or rules file), with foreign keys marked. Reads the database catalog;",
            "changes nothing.",
            "  --schemas s1,s2     only these schemas (default: all user schemas)            [SCHEMAS]",
            "  --registry SPEC     rules: a file, or a bundled name such as 'zfin'           [REGISTRY]",
            "  --across-databases  resolve 'same-db' columns as for a cross-database snapshot",
            "  --references M      id (default) or content: show which references would be resolved to the",
            "                      referenced row's content, and why (see snapshot --help)",
            "  --catalog           also apply the catalog layer: generated (identity / nextval) columns and",
            "                      foreign keys (as for snapshot --catalog). --check turns it on itself, since",
            "                      the guesses it lists are the ones the catalog does not explain",
            "  --format F          table (default); registry (a YAML rules file freezing the effective",
            "                      rules, the same with or without --catalog); pipe (schema|table|excluded|meaningful)",
            "  --check             list the integer id columns the name rules only guess about:",
            "                      not generated and not a foreign key, so only their name excludes them",
            "  --db NAME  --host HOST  --user USER  --jdbc-url URL   as for snapshot");

    static CliArgs.Spec spec() {
        return new CliArgs.Spec().value("schemas", "SCHEMAS").value("registry", "REGISTRY").bool("across-databases", null)
                .bool("catalog", null).value("references", null).value("reference-depth", null).value("format", null).bool("check", null)
                .value("db", "DBNAME").value("host", "PGHOST").value("user", "PGUSER").value("jdbc-url", null)
                .bool("help", null).positionals();
    }

    public static int run(String[] argv, Map<String, String> env, PrintStream out, PrintStream err) {
        return run("rules", argv, env, out, err);
    }

    static int run(String command, String[] argv, Map<String, String> env, PrintStream out, PrintStream err) {
        try {
            CliArgs a = CliArgs.parse(spec(), argv, env);
            if (a.has("help")) {
                out.println(USAGE);
                return 0;
            }
            String format = a.get("format") == null ? "table" : a.get("format");
            if (!List.of("table", "registry", "pipe").contains(format)) {
                throw new UsageException("--format: expected table, registry or pipe, not '" + format + "'");
            }
            ChurnRules rules = ChurnColumns.loadRegistry(a.get("registry"))
                    .acrossDatabases(a.has("across-databases")).catalog(a.has("catalog") || a.has("check"));
            try (Connection c = SnapshotDb.connect(a, env)) {
                Map<String, ChurnRules.TableColumns> tables =
                        ChurnColumns.resolve(c, CliArgs.splitList(a.get("schemas")), a.positional(), rules);
                String refMode = a.get("references") == null ? "id" : a.get("references");
                if (!refMode.equals("id") && !refMode.equals("content")) {
                    throw new UsageException("--references: expected id or content, not '" + refMode + "'");
                }
                if (refMode.equals("content")) {
                    if (a.has("across-databases")) {
                        throw new UsageException("--references=content excludes --across-databases");
                    }
                    int depth = a.get("reference-depth") == null ? References.DEFAULT_DEPTH : References.parseDepth(a.get("reference-depth"));
                    References refs = new References(c, rules, depth);
                    for (ChurnRules.TableColumns t : tables.values()) {
                        References.Plan p = refs.plan(t, "snap_row", 0, new java.util.ArrayDeque<>(List.of(t.fqn())), new References.Ctx());
                        for (References.Ref r : p.refs) {
                            for (ChurnRules.ColumnInfo ci : t.columns) {
                                if (ci.name.equals(r.column)) {
                                    ci.resolution = r.describe();
                                }
                            }
                        }
                        t.excluded.clear();
                        t.meaningful.clear();
                        for (ChurnRules.ColumnInfo ci : t.columns) {
                            (p.contributing.contains(ci.name) ? t.meaningful : t.excluded).add(ci.name);
                        }
                    }
                    for (String n : refs.notes) {
                        err.println("note: " + n);
                    }
                }
                if (a.has("check")) {
                    check(tables, rules, out);
                } else if (format.equals("pipe")) {
                    for (ChurnRules.TableColumns t : tables.values()) {
                        out.println(t.schema + "|" + t.table + "|" + t.excludedList() + "|" + t.meaningfulList());
                    }
                } else if (format.equals("registry")) {
                    out.print(registryYaml(tables, rules));
                } else {
                    table(tables, out);
                }
            }
            return 0;
        } catch (UsageException e) {
            err.println("db-snapshot-tools " + command + ": " + e.getMessage());
            return 2;
        } catch (Exception e) {
            err.println("db-snapshot-tools " + command + ": " + e);
            return 1;
        }
    }

    static void table(Map<String, ChurnRules.TableColumns> tables, PrintStream out) {
        for (ChurnRules.TableColumns t : tables.values()) {
            out.println(t.fqn());
            int w = t.columns.stream().mapToInt(c -> c.name.length()).max().orElse(10);
            for (ChurnRules.ColumnInfo c : t.columns) {
                StringBuilder sb = new StringBuilder(String.format("  %-" + w + "s  %-8s  ", c.name, c.role()));
                if (c.resolution != null) {
                    sb.append("reference ").append(c.resolution);
                } else if (c.references != null) {
                    sb.append(c.references.startsWith("via ") ? "reference " : "reference -> ").append(c.references).append("; ")
                            .append(c.excluded ? "excluded" : "hashed").append(" as id (").append(c.source).append(')');
                } else {
                    sb.append(c.source);
                }
                out.println(sb);
            }
        }
    }

    /** The integer id columns that only the name rules exclude: the guesses a rules file may need to correct. */
    static void check(Map<String, ChurnRules.TableColumns> tables, ChurnRules rules, PrintStream out) {
        int n = 0;
        out.println("Integer id columns excluded only because of their name (not generated, not a foreign key,");
        out.println("no rules file entry). Confirm each is really churn, or add 'include' for it:");
        for (ChurnRules.TableColumns t : tables.values()) {
            for (ChurnRules.ColumnInfo c : t.columns) {
                if (c.excluded && c.references == null && !c.generated && c.source.startsWith("name rule: integer id")) {
                    out.println("  " + t.fqn() + "." + c.name + "  " + c.type);
                    n++;
                }
            }
        }
        out.println(n + " columns");
    }

    private static final java.util.Set<String> YAML_WORDS = java.util.Set.of("true", "false", "null", "yes", "no", "on", "off", "y", "n", "~");

    /** A YAML scalar that loads back as exactly this string: bare when plain, else single-quoted. */
    static String yamlScalar(String s) {
        if (s.matches("[A-Za-z_][A-Za-z0-9_$]*(\\.[A-Za-z_][A-Za-z0-9_$]*)*") && !YAML_WORDS.contains(s.toLowerCase())) {
            return s;
        }
        return "'" + s.replace("'", "''") + "'";
    }

    private static String yamlList(List<String> l) {
        StringBuilder sb = new StringBuilder("[");
        for (int i = 0; i < l.size(); i++) {
            sb.append(i > 0 ? ", " : "").append(yamlScalar(l.get(i)));
        }
        return sb.append(']').toString();
    }

    /**
     * A YAML rules file that freezes the effective rules: per table {@code exclude} for what is excluded
     * though the name rules alone would hash it (this includes what the catalog layer excluded), {@code include}
     * for what is hashed though the name rules (or the catalog layer) would exclude it, plus the {@code same-db}
     * columns, the {@code key}, the {@code references} (declared and, with the catalog, foreign keys) and the
     * {@code resolvers} they use. Loaded, with or without {@code --catalog}, it gives the same rules.
     */
    static String registryYaml(Map<String, ChurnRules.TableColumns> tables, ChurnRules rules) {
        StringBuilder sb = new StringBuilder("# The effective rules, exported by 'rules --format registry'.\n\nversion: 1\n");
        if (!rules.resolvers().isEmpty()) {
            sb.append("resolvers:\n");
            for (ChurnRules.Resolver r : rules.resolvers().values()) {
                sb.append("  ").append(yamlScalar(r.name)).append(":\n")
                        .append("    lookup: ").append(yamlScalar(r.lookup)).append('\n')
                        .append("    pattern: ").append(yamlScalar(r.pattern)).append('\n')
                        .append("    key: ").append(yamlScalar(r.key)).append('\n')
                        .append("    table: ").append(yamlScalar(r.table)).append('\n')
                        .append("    column: ").append(yamlScalar(r.column)).append('\n');
            }
        }
        sb.append("tables:\n");
        for (ChurnRules.TableColumns t : tables.values()) {
            List<String> ex = new ArrayList<>();
            List<String> in = new ArrayList<>();
            List<String> sameDb = new ArrayList<>();
            List<String> refs = new ArrayList<>();
            for (ChurnRules.ColumnInfo c : t.columns) {
                boolean byName = ChurnRules.nameRules(c.name, c.type, c.solePk).churn;
                if (ChurnRules.SAME_DB.equals(rules.directive(t.fqn(), c.name))) {
                    sameDb.add(c.name);
                } else if (c.excluded && !byName) {
                    ex.add(c.name);
                } else if (!c.excluded && (byName || (rules.catalog() && c.generated))) {
                    in.add(c.name);
                }
                ChurnRules.RefSpec spec = rules.declaredReference(t.fqn(), c.name);
                String ref = null;
                if (spec != null) {
                    String target = spec.via != null ? "{via: " + yamlScalar(spec.via) + (spec.resolve.equals("auto") ? "" : ", resolve: " + spec.resolve) + "}"
                            : spec.resolve.equals("auto") ? yamlScalar(spec.target) : "{to: " + yamlScalar(spec.target) + ", resolve: " + spec.resolve + "}";
                    ref = target;
                } else if (c.catalogReferences != null) {
                    ref = yamlScalar(c.catalogReferences);
                }
                if (ref != null) {
                    refs.add("      " + yamlScalar(c.name) + ": " + ref + "\n");
                }
            }
            if (ex.isEmpty() && in.isEmpty() && sameDb.isEmpty() && refs.isEmpty() && t.key.isEmpty()) {
                continue;
            }
            sb.append("  ").append(yamlScalar(t.fqn())).append(":\n");
            if (!t.key.isEmpty()) {
                sb.append("    key: ").append(yamlList(t.key)).append('\n');
            }
            if (!ex.isEmpty()) {
                sb.append("    exclude: ").append(yamlList(ex)).append('\n');
            }
            if (!in.isEmpty()) {
                sb.append("    include: ").append(yamlList(in)).append('\n');
            }
            if (!sameDb.isEmpty()) {
                sb.append("    same-db: ").append(yamlList(sameDb)).append('\n');
            }
            if (!refs.isEmpty()) {
                sb.append("    references:\n");
                refs.forEach(sb::append);
            }
        }
        return sb.toString();
    }
}
