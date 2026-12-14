package io.github.rtaylorzfin.dbsnapshot;

import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.util.Map;

/** {@code registries}: list the rules files bundled in the jar; {@code registries show NAME}: print one. No database. */
public final class RegistriesCli {
    private RegistriesCli() {
    }

    static final String USAGE = String.join("\n",
            "usage: db-snapshot-tools registries [show NAME]",
            "",
            "The rules files bundled in the jar, which --registry NAME selects (e.g. --registry zfin).",
            "  registries          list them: name, size, SHA-256 (first 12 characters), first comment line",
            "  registries show N   print bundled rules file N exactly as shipped, comments included",
            "A rules file of your own is passed as --registry FILE. Needs no database.");

    public static int run(String[] argv, Map<String, String> env, PrintStream out, PrintStream err) {
        try {
            if (argv.length == 1 && (argv[0].equals("--help") || argv[0].equals("-h"))) {
                out.println(USAGE);
                return 0;
            }
            if (argv.length == 0) {
                out.println(String.format("%-10s %8s  %-12s  %s", "name", "bytes", "sha256", "description"));
                for (String name : ChurnColumns.BUNDLED) {
                    byte[] b = ChurnColumns.bundledBytes(name);
                    out.println(String.format("%-10s %8d  %-12s  %s", name, b.length, ChurnColumns.sha256(b).substring(0, 12),
                            firstComment(b)));
                }
                out.println();
                out.println("Print one with: registries show NAME");
                return 0;
            }
            if (argv.length == 2 && argv[0].equals("show")) {
                byte[] b = ChurnColumns.bundledBytes(argv[1]);
                out.write(b, 0, b.length);
                out.flush();
                return 0;
            }
            throw new UsageException("expected no arguments, or: show NAME");
        } catch (UsageException e) {
            err.println("db-snapshot-tools registries: " + e.getMessage());
            err.println("(--help shows usage)");
            return 2;
        } catch (Exception e) {
            err.println("db-snapshot-tools registries: " + e);
            return 1;
        }
    }

    static final int MAX_DESCRIPTION = 90;

    /**
     * The first comment paragraph (consecutive '#' lines up to a blank or bare '#' line), joined on one
     * line and cut at a word boundary with an ellipsis when longer than {@value #MAX_DESCRIPTION}.
     */
    static String firstComment(byte[] yaml) {
        StringBuilder sb = new StringBuilder();
        for (String line : new String(yaml, StandardCharsets.UTF_8).split("\n")) {
            String t = line.trim();
            if (!t.startsWith("#")) {
                if (sb.length() > 0 || !t.isEmpty()) {
                    break; // the paragraph ended, or the file starts with something that is not a comment
                }
                continue;
            }
            String text = t.replaceFirst("^#+\\s*", "");
            if (text.isEmpty()) {
                if (sb.length() > 0) {
                    break;
                }
                continue;
            }
            sb.append(sb.length() > 0 ? " " : "").append(text);
        }
        String d = sb.toString();
        if (d.length() <= MAX_DESCRIPTION) {
            return d;
        }
        int cut = d.lastIndexOf(' ', MAX_DESCRIPTION - 1);
        return d.substring(0, cut > 0 ? cut : MAX_DESCRIPTION - 1).replaceAll("[\\s,;:]+$", "") + "…";
    }
}
