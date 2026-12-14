package io.github.rtaylorzfin.dbsnapshot;

import java.io.IOException;
import java.io.Reader;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;

import org.yaml.snakeyaml.LoaderOptions;
import org.yaml.snakeyaml.Yaml;
import org.yaml.snakeyaml.error.Mark;
import org.yaml.snakeyaml.error.MarkedYAMLException;
import org.yaml.snakeyaml.error.YAMLException;
import org.yaml.snakeyaml.nodes.MappingNode;
import org.yaml.snakeyaml.nodes.Node;
import org.yaml.snakeyaml.nodes.NodeTuple;
import org.yaml.snakeyaml.nodes.ScalarNode;
import org.yaml.snakeyaml.nodes.SequenceNode;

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
 * The registry is a YAML file ({@code version: 1}, then {@code tables:} with {@code exclude},
 * {@code include} and {@code same-db} column lists per table).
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
    private String registryOrigin = ORIGIN_NONE;
    private byte[] registryBytes;

    /** Where the rules came from (recorded in registry.txt). */
    public static final String ORIGIN_NONE = "none";
    public static final String ORIGIN_BUNDLED = "bundled";
    public static final String ORIGIN_FILE = "file";

    /** {@link #ORIGIN_NONE}, {@link #ORIGIN_BUNDLED} or {@link #ORIGIN_FILE}. */
    public String registryOrigin() {
        return registryOrigin;
    }

    /** The rules file exactly as read, or null for "none". */
    public byte[] registryBytes() {
        return registryBytes;
    }

    /** Which rules file these came from: "none", a bundled name such as "zfin", or the path given. */
    public String registryName() {
        return registryName;
    }

    /** SHA-256 (hex) of the rules text; of the empty text for "none". */
    public String registrySha256() {
        return registrySha256;
    }

    ChurnRules identity(String name, String sha256, String origin, byte[] bytes) {
        this.registryName = name;
        this.registrySha256 = sha256;
        this.registryOrigin = origin;
        this.registryBytes = bytes;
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

    /** Keys allowed under a table, and the only rule types there are. */
    private static final List<String> RULE_TYPES = List.of(EXCLUDE, INCLUDE, SAME_DB);

    /**
     * Parse a rules file (YAML, see the README). Strict: an unknown key or rule type, a wrong
     * {@code version}, a tab, a scalar where a list belongs, a duplicate key or a column named under
     * two rule types is a {@link UsageException} naming {@code source} and the line. Nothing is guessed.
     */
    public static ChurnRules parse(Reader reader, String source) throws IOException {
        Node root;
        try {
            root = new Yaml(new LoaderOptions()).compose(reader);
        } catch (MarkedYAMLException e) {
            Mark m = e.getProblemMark() != null ? e.getProblemMark() : e.getContextMark();
            String problem = e.getProblem() != null ? e.getProblem() : e.getMessage();
            throw new UsageException(source + (m != null ? ":" + (m.getLine() + 1) : "") + ": " + problem
                    + (m != null ? " (column " + (m.getColumn() + 1) + ")" : ""));
        } catch (YAMLException e) {
            throw new UsageException(source + ": " + e.getMessage());
        }
        if (root == null) {
            throw new UsageException(source + ": empty file; expected 'version: 1' and 'tables:'");
        }
        MappingNode top = mapping(root, source, "the file");
        boolean sawVersion = false;
        for (NodeTuple t : top.getValue()) {
            String key = scalar(t.getKeyNode(), source, "a top-level key");
            switch (key) {
                case "version":
                    String v = scalar(t.getValueNode(), source, "version");
                    if (!v.equals("1")) {
                        throw error(source, t.getValueNode(), "unsupported version '" + v + "' (this tool reads version: 1)");
                    }
                    sawVersion = true;
                    break;
                case "tables":
                    break;
                default:
                    throw error(source, t.getKeyNode(), "unknown top-level key '" + key + "' (expected version, tables)");
            }
        }
        if (!sawVersion) {
            throw error(source, top, "missing 'version: 1'");
        }
        ChurnRules rules = new ChurnRules();
        for (NodeTuple t : top.getValue()) {
            if (!"tables".equals(((ScalarNode) t.getKeyNode()).getValue())) {
                continue;
            }
            if (t.getValueNode() instanceof ScalarNode && ((ScalarNode) t.getValueNode()).getValue().isEmpty()) {
                continue; // "tables:" with nothing under it
            }
            for (NodeTuple tt : mapping(t.getValueNode(), source, "tables").getValue()) {
                String table = scalar(tt.getKeyNode(), source, "a table name");
                if (!table.matches("[A-Za-z0-9_]+\\.[A-Za-z0-9_]+")) {
                    throw error(source, tt.getKeyNode(), "'" + table + "' is not a schema.table name");
                }
                Map<String, String> seen = new HashMap<>();
                for (NodeTuple rt : mapping(tt.getValueNode(), source, table).getValue()) {
                    String type = scalar(rt.getKeyNode(), source, "a rule type");
                    if (!RULE_TYPES.contains(type)) {
                        throw error(source, rt.getKeyNode(), "unknown rule type '" + type + "' for " + table
                                + " (expected exclude, include or same-db)");
                    }
                    if (!(rt.getValueNode() instanceof SequenceNode)) {
                        throw error(source, rt.getValueNode(), table + " " + type
                                + ": expected a list of column names, e.g. [col1, col2]");
                    }
                    for (Node cn : ((SequenceNode) rt.getValueNode()).getValue()) {
                        String col = scalar(cn, source, "a column name in " + table + " " + type);
                        String prev = seen.put(col, type);
                        if (prev != null) {
                            throw error(source, cn, table + "." + col + " is listed under " + prev
                                    + (prev.equals(type) ? " twice" : " and " + type));
                        }
                        rules.directives.put(table + "|" + col, type);
                    }
                }
            }
        }
        return rules;
    }

    private static MappingNode mapping(Node n, String source, String what) {
        if (!(n instanceof MappingNode)) {
            throw error(source, n, what + ": expected a mapping (key: value)");
        }
        java.util.Set<String> keys = new java.util.HashSet<>();
        for (NodeTuple t : ((MappingNode) n).getValue()) {
            if (t.getKeyNode() instanceof ScalarNode && !keys.add(((ScalarNode) t.getKeyNode()).getValue())) {
                throw error(source, t.getKeyNode(), "duplicate key '" + ((ScalarNode) t.getKeyNode()).getValue() + "' in " + what);
            }
        }
        return (MappingNode) n;
    }

    private static String scalar(Node n, String source, String what) {
        if (!(n instanceof ScalarNode)) {
            throw error(source, n, what + ": expected a plain value");
        }
        return ((ScalarNode) n).getValue();
    }

    private static UsageException error(String source, Node at, String message) {
        return new UsageException(source + ":" + (at.getStartMark().getLine() + 1) + ": " + message);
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

    /** Whether the PostgreSQL catalog is consulted for generated (identity / nextval) columns; default on. */
    private boolean catalog = true;

    public ChurnRules catalog(boolean on) {
        this.catalog = on;
        return this;
    }

    public boolean catalog() {
        return catalog;
    }

    /** A column's verdict: churn or meaningful, and the rule that decided it. */
    public static final class Decision {
        public final boolean churn;
        public final String source;

        Decision(boolean churn, String source) {
            this.churn = churn;
            this.source = source;
        }
    }

    /** Is this column churn? {@code type} is the {@code format_type} text. */
    public boolean isChurn(String schemaTable, String column, String type, boolean solePrimaryKey) {
        return decide(schemaTable, column, type, solePrimaryKey, null).churn;
    }

    /** The name rules only (no catalog, no rules file): used to say what a rules file adds. */
    public static Decision nameRules(String column, String type, boolean solePrimaryKey) {
        boolean isInt = INT_TYPE.matcher(type).matches();
        if (TIME_TYPE.matcher(type).matches()) {
            return new Decision(true, "name rule: date/time");
        }
        if (isInt && ID_NAME.matcher(column).find()) {
            return new Decision(true, "name rule: integer id");
        }
        if (isInt && solePrimaryKey) {
            return new Decision(true, "name rule: sole integer primary key");
        }
        return new Decision(false, "default: hashed");
    }

    /**
     * The layers in order: name rules, then the catalog ({@code generated} is "identity" or
     * "default nextval()" for a column the database generates, else null), then the rules file.
     */
    public Decision decide(String schemaTable, String column, String type, boolean solePrimaryKey, String generated) {
        Decision d = nameRules(column, type, solePrimaryKey);
        if (catalog && generated != null) {
            d = new Decision(true, d.churn ? d.source : "catalog: " + generated);
        }
        String r = directive(schemaTable, column);
        if (EXCLUDE.equals(r)) {
            d = new Decision(true, "rules file: exclude");
        } else if (SAME_DB.equals(r)) {
            d = new Decision(acrossDatabases, "rules file: same-db (" + (acrossDatabases ? "excluded across databases" : "included within one database") + ")");
        } else if (INCLUDE.equals(r)) {
            d = new Decision(false, "rules file: include");
        }
        return d;
    }

    /** One column of a table with its role: hashed or excluded, the rule that decided, and the foreign key it carries, if any. */
    public static final class ColumnInfo {
        public final String name;
        public final String type;
        public final boolean excluded;
        public final String source;
        /** "schema.table.column" this single-column foreign key points at, or null. */
        public final String references;
        public final boolean generated;
        /** The sole column of an integer primary key (what the name rules need to know). */
        public final boolean solePk;

        public ColumnInfo(String name, String type, boolean excluded, String source, String references, boolean generated, boolean solePk) {
            this.solePk = solePk;
            this.name = name;
            this.type = type;
            this.excluded = excluded;
            this.source = source;
            this.references = references;
            this.generated = generated;
        }

        public String role() {
            return excluded ? "excluded" : "hashed";
        }
    }

    /** One table's columns, split into churn and meaningful, in attnum order. */
    public static class TableColumns {
        public final String schema;
        public final String table;
        public final List<String> excluded = new ArrayList<>();
        public final List<String> meaningful = new ArrayList<>();
        /** Every column in attnum order, with its role and source. */
        public final List<ColumnInfo> columns = new ArrayList<>();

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
