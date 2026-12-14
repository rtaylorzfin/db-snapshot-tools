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
            "usage: db-snapshot-tools churn-columns [options] [schema.table ...]   (deprecated: use rules --format pipe)",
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
        if (argv.length > 0 && !(argv.length == 1 && argv[0].equals("--help"))) {
            err.println("db-snapshot-tools churn-columns: deprecated, use 'rules --format pipe' (this alias will go in a later release)");
        }
        String[] forwarded = new String[argv.length + 2];
        forwarded[0] = "--format";
        forwarded[1] = "pipe";
        System.arraycopy(argv, 0, forwarded, 2, argv.length);
        return argv.length == 1 && argv[0].equals("--help") ? run0(argv, env, out, err) : RulesCli.run("churn-columns", forwarded, env, out, err);
    }

    private static int run0(String[] argv, Map<String, String> env, PrintStream out, PrintStream err) {
        out.println(USAGE);
        return 0;
    }

    public static void main(String[] args) {
        System.exit(run(args, System.getenv(), System.out, System.err));
    }
}
