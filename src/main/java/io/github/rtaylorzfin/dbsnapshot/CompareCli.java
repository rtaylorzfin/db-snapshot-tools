package io.github.rtaylorzfin.dbsnapshot;

import java.io.PrintStream;
import java.nio.file.Path;
import java.util.Map;

/** Entry point of {@code compare}. Needs no database. */
public final class CompareCli {
    private CompareCli() {
    }

    static final String USAGE = String.join("\n",
            "usage: db-snapshot-tools compare --before DIR --after DIR --out DIR [--no-rows] [--expect-no-content-change]",
            "",
            "Compare two snapshots made by db-snapshot-tools snapshot. Writes under --out:",
            "  comparison.csv, and (when both snapshots have rows/) rows/<schema>.<table>.added.tsv",
            "  and .removed.tsv for each table whose meaningful content changed.",
            "  --before DIR   the snapshot directory before the change (required)",
            "  --after DIR    the snapshot directory after the change (required)",
            "  --out DIR      where to write the report (required; created with parents)",
            "  --no-rows      do not write the changed-row files",
            "  --expect-no-content-change",
            "                 exit 1 when content was added or lost (or could not be determined);",
            "                 duplicate copies added or removed do not count. Without it the exit",
            "                 status is 0 whatever the comparison finds; the VERDICT line says what it found.",
            "",
            "The last line of the output is a VERDICT, e.g. 'no content added or lost; 199,005 duplicate",
            "copies removed (public.t)', or 'content changed in N tables: ...'. comparison.csv ends with",
            "dup_copies_removed, content_lost, dup_copies_added, content_added: of the real churn, extra",
            "copies of rows that exist on both sides versus rows whose content is on one side only.");

    static CliArgs.Spec spec() {
        return new CliArgs.Spec().value("before", null).value("after", null).value("out", null)
                .bool("no-rows", null).bool("expect-no-content-change", null).bool("help", null);
    }

    public static int run(String[] argv, Map<String, String> env, PrintStream out, PrintStream err) {
        try {
            CliArgs a = CliArgs.parse(spec(), argv, env);
            if (a.has("help")) {
                out.println(USAGE);
                return 0;
            }
            for (String req : new String[]{"before", "after", "out"}) {
                if (a.get(req) == null) {
                    throw new UsageException("--" + req + " is required");
                }
            }
            CompareRunner.Verdict v = new CompareRunner(Path.of(a.get("before")), Path.of(a.get("after")), Path.of(a.get("out")),
                    !a.has("no-rows"), out).run();
            if (a.has("expect-no-content-change") && v.contentChanged) {
                err.println("db-snapshot-tools compare: --expect-no-content-change was given and content changed (see the VERDICT line)");
                return 1;
            }
            return 0;
        } catch (UsageException e) {
            err.println("db-snapshot-tools compare: " + e.getMessage());
            err.println("(--help shows usage)");
            return 2;
        } catch (Exception e) {
            err.println("db-snapshot-tools compare: " + e);
            return 1;
        }
    }

    public static void main(String[] args) {
        System.exit(run(args, System.getenv(), System.out, System.err));
    }
}
