package io.github.rtaylorzfin.dbsnapshot;

import java.io.PrintStream;
import java.nio.file.Path;
import java.sql.Connection;
import java.util.Map;

/** Entry point of {@code churn-columns}: show which columns the real hash leaves out. */
public final class ChurnColumnsCli {
    private ChurnColumnsCli() {
    }

    static final String USAGE = String.join("\n",
            "usage: db-snapshot-tools churn-columns [options] [schema.table ...]",
            "",
            "Print one line per table: schema|table|excluded_cols|meaningful_cols (columns ';'-separated).",
            "  --schemas s1,s2   only these schemas (default: all user schemas)   [SCHEMAS]",
            "  --registry SPEC   rules: a file, or a bundled name such as 'zfin' (see 'registries') (default: none)  [REGISTRY]",
            "  --across-databases  resolve registry 'same-db' lines as exclude (default: as include)",
            "  --db NAME  --host HOST  --user USER  --jdbc-url URL   as for snapshot");

    static CliArgs.Spec spec() {
        return new CliArgs.Spec().value("schemas", "SCHEMAS").value("registry", "REGISTRY").bool("across-databases", null)
                .value("db", "DBNAME").value("host", "PGHOST").value("user", "PGUSER").value("jdbc-url", null)
                .bool("help", null).positionals();
    }

    public static int run(String[] argv, Map<String, String> env, PrintStream out, PrintStream err) {
        try {
            CliArgs a = CliArgs.parse(spec(), argv, env);
            if (a.has("help")) {
                out.println(USAGE);
                return 0;
            }
            ChurnRules rules = ChurnColumns.loadRegistry(a.get("registry"))
                    .acrossDatabases(a.has("across-databases"));
            try (Connection c = SnapshotDb.connect(a, env)) {
                for (ChurnRules.TableColumns t : ChurnColumns.resolve(c, CliArgs.splitList(a.get("schemas")), a.positional(), rules).values()) {
                    out.println(t.schema + "|" + t.table + "|" + t.excludedList() + "|" + t.meaningfulList());
                }
            }
            return 0;
        } catch (UsageException e) {
            err.println("db-snapshot-tools churn-columns: " + e.getMessage());
            return 2;
        } catch (Exception e) {
            err.println("db-snapshot-tools churn-columns: " + e);
            return 1;
        }
    }

    public static void main(String[] args) {
        System.exit(run(args, System.getenv(), System.out, System.err));
    }
}
