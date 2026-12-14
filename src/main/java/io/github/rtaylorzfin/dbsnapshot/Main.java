package io.github.rtaylorzfin.dbsnapshot;

import java.io.PrintStream;
import java.util.Arrays;
import java.util.Map;

/** The jar's entry point: {@code java -jar db-snapshot-tools.jar <snapshot|compare|churn-columns> [flags]}. */
public final class Main {
    private Main() {
    }

    static final String USAGE = String.join("\n",
            "usage: java -jar db-snapshot-tools.jar <command> [flags]",
            "",
            "Compare two PostgreSQL databases (or one database over time) table by table.",
            "",
            "commands:",
            "  snapshot        write each table's row count and content hash (and optionally rows) to a directory",
            "  compare         compare two snapshot directories into a per-table report",
            "  rules           show, per column, whether the real hash counts it and which rule decided",
            "  churn-columns   (deprecated: rules --format pipe) the excluded and meaningful columns per table",
            "  registries      list the rules files bundled in the jar (--registry NAME); 'registries show NAME' prints one",
            "",
            "Run a command with --help for its flags. --version prints the version.");

    public static int run(String[] argv, Map<String, String> env, PrintStream out, PrintStream err) {
        if (argv.length == 0 || argv[0].equals("--help") || argv[0].equals("-h") || argv[0].equals("help")) {
            (argv.length == 0 ? err : out).println(USAGE);
            return argv.length == 0 ? 2 : 0;
        }
        String[] rest = Arrays.copyOfRange(argv, 1, argv.length);
        switch (argv[0]) {
            case "snapshot":
                return SnapshotCli.run(rest, env, out, err);
            case "compare":
                return CompareCli.run(rest, env, out, err);
            case "registries":
                return RegistriesCli.run(rest, env, out, err);
            case "rules":
                return RulesCli.run(rest, env, out, err);
            case "churn-columns":
                return ChurnColumnsCli.run(rest, env, out, err);
            case "--version":
                String v = Main.class.getPackage().getImplementationVersion();
                out.println("db-snapshot-tools " + (v == null ? "(development build)" : v));
                return 0;
            default:
                err.println("db-snapshot-tools: unknown command '" + argv[0] + "'");
                err.println(USAGE);
                return 2;
        }
    }

    public static void main(String[] args) {
        System.exit(run(args, System.getenv(), System.out, System.err));
    }
}
