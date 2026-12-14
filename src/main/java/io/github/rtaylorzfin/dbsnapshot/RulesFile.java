package io.github.rtaylorzfin.dbsnapshot;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/**
 * {@code rules.tsv} in a snapshot: the rules each column actually had, not just the rules file's
 * hash. Machine-written, tab separated, one line per column after {@code # key=value} header lines:
 * {@code schema.table  column  role  source  references}. {@code compare} reads it to tell which
 * tables' rules differ between two snapshots.
 */
final class RulesFile {
    static final String NAME = "rules.tsv";

    final Map<String, String> header = new TreeMap<>();
    /** table -> column -> role (hashed or excluded), in file order. */
    final Map<String, Map<String, String>> roles = new TreeMap<>();

    static void write(Path dir, ChurnRules rules, Collection<ChurnRules.TableColumns> tables, Map<String, String> extraHeader) throws IOException {
        StringBuilder sb = new StringBuilder();
        sb.append("# db-snapshot-tools rules.tsv: the rules each column had in this snapshot\n");
        sb.append("# catalog=").append(rules.catalog() ? "on" : "off").append('\n');
        sb.append("# registry=").append(rules.registryName()).append('\n');
        sb.append("# registry_sha256=").append(rules.registrySha256()).append('\n');
        for (Map.Entry<String, String> e : extraHeader.entrySet()) {
            sb.append("# ").append(e.getKey()).append('=').append(e.getValue()).append('\n');
        }
        sb.append("table\tcolumn\trole\tsource\treferences\n");
        for (ChurnRules.TableColumns t : tables) {
            for (ChurnRules.ColumnInfo c : t.columns) {
                sb.append(t.fqn()).append('\t').append(c.name).append('\t').append(c.role()).append('\t')
                        .append(c.source).append('\t').append(c.resolution != null ? c.resolution : c.references == null ? "" : c.references).append('\n');
            }
        }
        Files.write(dir.resolve(NAME), sb.toString().getBytes(StandardCharsets.UTF_8));
    }

    /** null when the snapshot has no rules.tsv (taken by an older version). */
    static RulesFile read(Path dir) throws IOException {
        Path f = dir.resolve(NAME);
        if (!Files.isRegularFile(f)) {
            return null;
        }
        RulesFile r = new RulesFile();
        for (String line : Files.readAllLines(f, StandardCharsets.UTF_8)) {
            if (line.startsWith("# ")) {
                int eq = line.indexOf('=');
                if (eq > 0) {
                    r.header.put(line.substring(2, eq), line.substring(eq + 1));
                }
                continue;
            }
            String[] p = line.split("\t", -1);
            if (p.length < 3 || p[0].equals("table")) {
                continue;
            }
            r.roles.computeIfAbsent(p[0], k -> new java.util.LinkedHashMap<>()).put(p[1], p[2].equals("resolved") && p.length > 4 ? "resolved " + p[4] : p[2]);
        }
        return r;
    }

    /** Why the two snapshots' rules for this table differ (a column's role, the key), or null. A column on one side only is a schema difference, not this. */
    static String difference(RulesFile before, RulesFile after, String fqn) {
        Map<String, String> b = before.roles.get(fqn);
        Map<String, String> a = after.roles.get(fqn);
        String bk = before.header.getOrDefault("key." + fqn, "");
        String ak = after.header.getOrDefault("key." + fqn, "");
        if ((b == null || a == null) && bk.equals(ak)) {
            return null;   // the table is in only one snapshot
        }
        if (b == null) {
            b = new java.util.LinkedHashMap<>();
        }
        if (a == null) {
            a = new java.util.LinkedHashMap<>();
        }
        List<String> why = new ArrayList<>();
        if (!bk.equals(ak)) {
            why.add("key is [" + bk + "] in before, [" + ak + "] in after");
        }
        for (Map.Entry<String, String> e : a.entrySet()) {
            String was = b.get(e.getKey());
            if (was != null && !was.equals(e.getValue())) {
                why.add(e.getKey() + " is " + was + " in before, " + e.getValue() + " in after");
            }
        }
        if (why.isEmpty()) {
            return null;
        }
        return "rules differ: " + String.join("; ", why.size() > 3 ? why.subList(0, 3) : why) + (why.size() > 3 ? "; and " + (why.size() - 3) + " more" : "");
    }

    /**
     * "schema differs: column x only in after", or null. A column added or dropped between the snapshots is a
     * change of the data, not of the rules: the table is still compared (its rows show as lost and added), and
     * this says why. To compare only the columns both have, exclude the column in the rules file and retake both.
     */
    static String schemaDifference(RulesFile before, RulesFile after, String fqn) {
        Map<String, String> b = before.roles.get(fqn);
        Map<String, String> a = after.roles.get(fqn);
        if (b == null || a == null) {
            return null;
        }
        List<String> only = new ArrayList<>();
        for (String c : a.keySet()) {
            if (!b.containsKey(c)) {
                only.add("column " + c + " only in after");
            }
        }
        for (String c : b.keySet()) {
            if (!a.containsKey(c)) {
                only.add("column " + c + " only in before");
            }
        }
        if (only.isEmpty()) {
            return null;
        }
        return "schema differs: " + String.join("; ", only.size() > 3 ? only.subList(0, 3) : only) + (only.size() > 3 ? "; and " + (only.size() - 3) + " more" : "");
    }
}
