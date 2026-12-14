package io.github.rtaylorzfin.dbsnapshot;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.Reader;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;

/**
 * Which columns are "churn": left out of the meaningful-content (real) hash.
 * <p>
 * A column is excluded when an auto rule matches and the registry does not rescue it
 * with {@code include}:
 * <ul>
 * <li>date / time / timestamp typed columns;</li>
 * <li>integer, bigint or smallint columns named {@code id} or {@code *_id} (ZFIN's real
 * identifiers are text ZDB IDs, so an integer id is a regenerated surrogate);</li>
 * <li>a single-column integer primary key, whatever its name;</li>
 * <li>anything the registry lists as {@code exclude} for the table.</li>
 * </ul>
 * Registry lines: {@code <schema.table> exclude|include|same-db col1,col2}, whitespace
 * separated, {@code #} comments. Later lines override earlier ones for the same column.
 * {@code same-db} is {@code include} when the two snapshots come from one database and
 * {@code exclude} when they come from two ({@link #acrossDatabases(boolean)}): for ids that
 * are stable across reruns of one database but assigned afresh in each independent load.
 */
public class ChurnRules {

    private static final Pattern TIME_TYPE = Pattern.compile("^(date|time|timestamp).*");
    private static final Pattern INT_TYPE = Pattern.compile("^(integer|bigint|smallint).*");
    private static final Pattern ID_NAME = Pattern.compile("(^id$|_id$)");

    /** Registry line kinds. */
    public static final String EXCLUDE = "exclude";
    public static final String INCLUDE = "include";
    public static final String SAME_DB = "same-db";

    private final Map<String, String> directives = new HashMap<>();
    private boolean acrossDatabases;
    private String registryName = "none";
    private String registrySha256 = ChurnColumns.sha256(new byte[0]);

    /** Which rules file these came from: "none", a bundled name such as "zfin", or the path given. */
    public String registryName() {
        return registryName;
    }

    /** SHA-256 (hex) of the rules text; of the empty text for "none". */
    public String registrySha256() {
        return registrySha256;
    }

    ChurnRules identity(String name, String sha256) {
        this.registryName = name;
        this.registrySha256 = sha256;
        return this;
    }

    /** Resolve {@code same-db} lines for a comparison between two databases (true) or within one (false, default). */
    public ChurnRules acrossDatabases(boolean across) {
        this.acrossDatabases = across;
        return this;
    }

    public static ChurnRules empty() {
        return new ChurnRules();
    }

    public static ChurnRules parse(Reader reader) throws IOException {
        ChurnRules rules = new ChurnRules();
        BufferedReader in = new BufferedReader(reader);
        String line;
        while ((line = in.readLine()) != null) {
            int hash = line.indexOf('#');
            if (hash >= 0) {
                line = line.substring(0, hash);
            }
            line = line.trim();
            if (line.isEmpty()) {
                continue;
            }
            String[] f = line.split("[ \\t]+");
            if (f.length < 3) {
                continue;
            }
            if (!f[1].equals(EXCLUDE) && !f[1].equals(INCLUDE) && !f[1].equals(SAME_DB)) {
                throw new UsageException("registry: unknown line type '" + f[1] + "' (expected exclude, include or same-db): " + line);
            }
            for (String col : f[2].split(",")) {
                if (!col.isEmpty()) {
                    rules.directives.put(f[0] + "|" + col, f[1]);
                }
            }
        }
        return rules;
    }

    /** The excluded columns of this table that are left out only because of a same-db line (in across-databases mode). */
    public List<String> sameDbLeftOut(String schemaTable, List<String> excluded) {
        List<String> out = new ArrayList<>();
        if (acrossDatabases) {
            for (String c : excluded) {
                if (SAME_DB.equals(directive(schemaTable, c))) {
                    out.add(c);
                }
            }
        }
        return out;
    }

    /** "exclude", "include", "same-db" or null. */
    public String directive(String schemaTable, String column) {
        return directives.get(schemaTable + "|" + column);
    }

    /** Is this column churn? {@code type} is the {@code format_type} text. */
    public boolean isChurn(String schemaTable, String column, String type, boolean solePrimaryKey) {
        boolean isInt = INT_TYPE.matcher(type).matches();
        boolean ex = TIME_TYPE.matcher(type).matches()
                || (isInt && ID_NAME.matcher(column).find())
                || (isInt && solePrimaryKey);
        String d = directive(schemaTable, column);
        if (EXCLUDE.equals(d) || (SAME_DB.equals(d) && acrossDatabases)) {
            ex = true;
        }
        if (INCLUDE.equals(d) || (SAME_DB.equals(d) && !acrossDatabases)) {
            ex = false;
        }
        return ex;
    }

    /** One table's columns, split into churn and meaningful, in attnum order. */
    public static class TableColumns {
        public final String schema;
        public final String table;
        public final List<String> excluded = new ArrayList<>();
        public final List<String> meaningful = new ArrayList<>();

        public TableColumns(String schema, String table) {
            this.schema = schema;
            this.table = table;
        }

        public String fqn() {
            return schema + "." + table;
        }

        /** ';'-separated, as stored in summary.csv. */
        public String excludedList() {
            return String.join(";", excluded);
        }

        public String meaningfulList() {
            return String.join(";", meaningful);
        }
    }
}
