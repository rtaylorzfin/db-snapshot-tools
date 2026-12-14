package io.github.rtaylorzfin.dbsnapshot;

import java.io.PrintStream;
import java.sql.Connection;
import java.util.Map;

/** Entry point of {@code snapshot}. */
public final class SnapshotCli {
    private SnapshotCli() {
    }

    static final String USAGE = String.join("\n",
            "usage: db-snapshot-tools snapshot --outdir DIR [options]",
            "",
            "Snapshot every table's row count and content hash. Writes under DIR:",
            "  summary.csv, hashes/<schema>.<table>.md5 (with --with-hashes or --with-rows),",
            "  rows/<schema>.<table>.rows.tsv (with --with-rows)",
            "",
            "  --outdir DIR       where to write (required; created with parents)       [OUTDIR]",
            "  --tables a.b,c.d   only these schema.table names                         [TABLES]",
            "  --schemas s1,s2    only these schemas (default: all user schemas)        [SCHEMAS]",
            "  --exclude REGEX    skip tables whose schema.table matches                [EXCLUDE]",
            "  --with-hashes      also write sorted per-row hashes",
            "  --with-rows        also write every table's rows (implies --with-hashes) [ROWS=1]",
            "  --force            replace an existing snapshot in DIR",
            "  --registry SPEC    churn column rules: a file, or a bundled name such as 'zfin' (default: none,",
            "                     the automatic rules only). 'registries' lists the bundled ones and",
            "                     'registries show zfin' prints one. A copy is kept as rules.yaml  [REGISTRY]",
            "  --catalog          also read the database catalog: columns the database generates (identity or",
            "                     nextval() default) count as churn, and single-column foreign keys count as",
            "                     references for --references content. Off by default: the name rules and the",
            "                     rules file alone decide, as in 0.2. Recorded in the snapshot; two snapshots",
            "                     must agree on it to be compared",
            "  --references M     id (default): a column that points at another table is hashed as its id;",
            "                     content: as the content of the row it points at, when the target's key churns",
            "                     (the rules file's 'references'; with --catalog also foreign keys). Right across",
            "                     databases; excludes --across-databases.",
            "                     --reference-depth N  hops to follow, 0 = none (default 3)",
            "  --across-databases leave out ids that differ between independent loads (registry 'same-db'",
            "                     lines); use when the other snapshot is from another database",
            "  --db NAME          database (default: from JDBC_URL, see --jdbc-url)         [DBNAME]",
            "  --host HOST        database host                                         [PGHOST]",
            "  --user USER        database user                                         [PGUSER]",
            "  --jdbc-url URL     full JDBC URL (default: JDBC_URL in the properties file named by",
            "                     ZFIN_PROPERTIES_PATH; with neither, --db means localhost)",
            "A flag wins over its environment variable (shown in brackets). PGPASSWORD is used if set.");

    static CliArgs.Spec spec() {
        return new CliArgs.Spec()
                .value("outdir", "OUTDIR").value("tables", "TABLES").value("schemas", "SCHEMAS")
                .value("exclude", "EXCLUDE").bool("with-hashes", null).bool("with-rows", "ROWS")
                .bool("force", null).bool("across-databases", null).bool("catalog", null).value("references", null).value("reference-depth", null).value("registry", "REGISTRY").value("db", "DBNAME")
                .value("host", "PGHOST").value("user", "PGUSER").value("jdbc-url", null)
                .bool("help", null);
    }

    /** @return exit code: 0 ok, 1 failure, 2 usage error */
    public static int run(String[] argv, Map<String, String> env, PrintStream out, PrintStream err) {
        try {
            CliArgs a = CliArgs.parse(spec(), argv, env);
            if (a.has("help")) {
                out.println(USAGE);
                return 0;
            }
            SnapshotRunner.Options o = SnapshotRunner.Options.from(a);
            try (Connection c = SnapshotDb.connect(a, env)) {
                new SnapshotRunner(c, o, out).run();
            }
            return 0;
        } catch (UsageException e) {
            err.println("db-snapshot-tools snapshot: " + e.getMessage());
            err.println("(--help shows usage)");
            return 2;
        } catch (Exception e) {
            err.println("db-snapshot-tools snapshot: " + e);
            return 1;
        }
    }

    public static void main(String[] args) {
        System.exit(run(args, System.getenv(), System.out, System.err));
    }
}
