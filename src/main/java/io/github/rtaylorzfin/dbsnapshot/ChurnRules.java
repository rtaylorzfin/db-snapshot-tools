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
                case "resolvers":
                    break;
                default:
                    throw error(source, t.getKeyNode(), "unknown top-level key '" + key + "' (expected version, tables, resolvers)");
            }
        }
        if (!sawVersion) {
            throw error(source, top, "missing 'version: 1'");
        }
        ChurnRules rules = new ChurnRules();
        for (NodeTuple t : top.getValue()) {
            if ("resolvers".equals(((ScalarNode) t.getKeyNode()).getValue())) {
                parseResolvers(t.getValueNode(), source, rules);
                continue;
            }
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
                    if (type.equals("references")) {
                        parseReferences(rt.getValueNode(), source, table, rules);
                        continue;
                    }
                    if (type.equals("key")) {
                        if (!(rt.getValueNode() instanceof SequenceNode)) {
                            throw error(source, rt.getValueNode(), table + " key: expected a list of column names, e.g. [col1, col2]");
                        }
                        List<String> key = new ArrayList<>();
                        for (Node cn : ((SequenceNode) rt.getValueNode()).getValue()) {
                            String col = scalar(cn, source, "a column name in " + table + " key");
                            if (key.contains(col)) {
                                throw error(source, cn, table + " key lists " + col + " twice");
                            }
                            key.add(col);
                        }
                        if (key.isEmpty()) {
                            throw error(source, rt.getValueNode(), table + " key: the list is empty");
                        }
                        rules.keys.put(table, key);
                        continue;
                    }
                    if (!RULE_TYPES.contains(type)) {
                        throw error(source, rt.getKeyNode(), "unknown rule type '" + type + "' for " + table
                                + " (expected exclude, include, same-db, references or key)");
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
        for (Map.Entry<String, RefSpec> e : rules.refs.entrySet()) {
            RefSpec r = e.getValue();
            if (r.via != null && !rules.resolvers.containsKey(r.via)) {
                throw new UsageException(source + ": " + e.getKey().replace('|', '.') + ": via '" + r.via + "' names no resolver (resolvers: "
                        + (rules.resolvers.isEmpty() ? "none defined" : String.join(", ", rules.resolvers.keySet())) + ")");
            }
        }
        return rules;
    }

    private static final List<String> RESOLVE_MODES = List.of("auto", "always", "never");
    private static final Pattern QUALIFIED_COLUMN = Pattern.compile("[A-Za-z_][A-Za-z0-9_]*\\.[A-Za-z_][A-Za-z0-9_]*\\.[A-Za-z_][A-Za-z0-9_]*");

    /** A declared reference: a column whose value points at another table's key. */
    public static final class RefSpec {
        /** "schema.table.column" the value points at, or null when {@link #via} is set. */
        public final String target;
        /** Name of a resolver (ids of any object type), or null. */
        public final String via;
        /** auto (resolve when the target's key churns), always or never. */
        public final String resolve;

        RefSpec(String target, String via, String resolve) {
            this.target = target;
            this.via = via;
            this.resolve = resolve;
        }
    }

    /** A named lookup that maps an id's type to the table and column that hold ids of that type. */
    public static final class Resolver {
        public final String name;
        public final String lookup;
        public final String pattern;
        public final String key;
        public final String table;
        public final String column;

        Resolver(String name, String lookup, String pattern, String key, String table, String column) {
            this.name = name;
            this.lookup = lookup;
            this.pattern = pattern;
            this.key = key;
            this.table = table;
            this.column = column;
        }
    }

    private final Map<String, List<String>> keys = new java.util.LinkedHashMap<>();

    /** The natural key the rules file declares for this table, or null. */
    public List<String> keyOf(String schemaTable) {
        return keys.get(schemaTable);
    }

    private final Map<String, RefSpec> refs = new java.util.LinkedHashMap<>();
    private final Map<String, Resolver> resolvers = new java.util.LinkedHashMap<>();

    /** The reference the rules file declares for this column, or null. */
    public RefSpec declaredReference(String schemaTable, String column) {
        return refs.get(schemaTable + "|" + column);
    }

    public Resolver resolver(String name) {
        return resolvers.get(name);
    }

    public Map<String, Resolver> resolvers() {
        return resolvers;
    }

    private static void parseReferences(Node node, String source, String table, ChurnRules rules) {
        for (NodeTuple t : mapping(node, source, table + " references").getValue()) {
            String col = scalar(t.getKeyNode(), source, "a column name in " + table + " references");
            Node v = t.getValueNode();
            RefSpec spec;
            if (v instanceof ScalarNode) {
                spec = new RefSpec(qualified(source, v, ((ScalarNode) v).getValue()), null, "auto");
            } else {
                String to = null;
                String via = null;
                String resolve = "auto";
                for (NodeTuple f : mapping(v, source, table + "." + col).getValue()) {
                    String fk = scalar(f.getKeyNode(), source, "a key of " + table + "." + col);
                    String fv = scalar(f.getValueNode(), source, table + "." + col + " " + fk);
                    switch (fk) {
                        case "to":
                            to = qualified(source, f.getValueNode(), fv);
                            break;
                        case "via":
                            via = fv;
                            break;
                        case "resolve":
                            if (!RESOLVE_MODES.contains(fv)) {
                                throw error(source, f.getValueNode(), "resolve: expected auto, always or never, not '" + fv + "'");
                            }
                            resolve = fv;
                            break;
                        default:
                            throw error(source, f.getKeyNode(), "unknown key '" + fk + "' in " + table + "." + col + " (expected to, via, resolve)");
                    }
                }
                if ((to == null) == (via == null)) {
                    throw error(source, v, table + "." + col + ": give exactly one of 'to: schema.table.column' or 'via: resolver'");
                }
                spec = new RefSpec(to, via, resolve);
            }
            rules.refs.put(table + "|" + col, spec);
        }
    }

    private static String qualified(String source, Node at, String s) {
        if (!QUALIFIED_COLUMN.matcher(s).matches()) {
            throw error(source, at, "'" + s + "' is not schema.table.column");
        }
        return s;
    }

    private static void parseResolvers(Node node, String source, ChurnRules rules) {
        if (node instanceof ScalarNode && ((ScalarNode) node).getValue().isEmpty()) {
            return;
        }
        for (NodeTuple t : mapping(node, source, "resolvers").getValue()) {
            String name = scalar(t.getKeyNode(), source, "a resolver name");
            Map<String, String> f = new HashMap<>();
            for (NodeTuple ft : mapping(t.getValueNode(), source, "resolver " + name).getValue()) {
                String k = scalar(ft.getKeyNode(), source, "a key of resolver " + name);
                if (!List.of("lookup", "pattern", "key", "table", "column").contains(k)) {
                    throw error(source, ft.getKeyNode(), "unknown key '" + k + "' in resolver " + name
                            + " (expected lookup, pattern, key, table, column)");
                }
                f.put(k, scalar(ft.getValueNode(), source, "resolver " + name + " " + k));
            }
            for (String k : List.of("lookup", "pattern", "key", "table", "column")) {
                if (!f.containsKey(k)) {
                    throw error(source, t.getValueNode(), "resolver " + name + " is missing '" + k + "'");
                }
            }
            if (!f.get("lookup").matches("[A-Za-z0-9_]+\\.[A-Za-z0-9_]+")) {
                throw error(source, t.getValueNode(), "resolver " + name + ": lookup '" + f.get("lookup") + "' is not a schema.table name");
            }
            try {
                Pattern.compile(f.get("pattern"));
            } catch (java.util.regex.PatternSyntaxException e) {
                throw error(source, t.getValueNode(), "resolver " + name + ": bad pattern: " + e.getDescription());
            }
            // the pattern runs in PostgreSQL, not Java: refuse the Java-only syntax PostgreSQL would reject
            String javaOnly = javaOnlySyntax(f.get("pattern"));
            if (javaOnly != null) {
                throw error(source, t.getValueNode(), "resolver " + name + ": pattern uses " + javaOnly + ", which is Java syntax; the pattern runs as a PostgreSQL regular expression");
            }
            rules.resolvers.put(name, new Resolver(name, f.get("lookup"), f.get("pattern"), f.get("key"), f.get("table"), f.get("column")));
        }
    }

    /** Names the first thing in a regex that Java accepts and PostgreSQL does not (the database check is the final word). */
    static String javaOnlySyntax(String pattern) {
        java.util.regex.Matcher m = Pattern.compile("\\\\.|\\(\\?<[A-Za-z]|[*+?}]\\+").matcher(pattern);
        while (m.find()) {
            String g = m.group();
            if (g.startsWith("\\")) {
                if ("pPhHRXQEGzZ".indexOf(g.charAt(1)) >= 0) {
                    return "the escape " + g;
                }
            } else if (g.startsWith("(?<")) {
                return "a named group (" + g + "...)";
            } else {
                return "the possessive quantifier " + g;
            }
        }
        return null;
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

    /**
     * Whether the PostgreSQL catalog is consulted: generated (identity / nextval) columns are excluded and
     * single-column foreign keys count as references. Opt-in ({@code --catalog}); off is the 0.2 behaviour.
     */
    private boolean catalog = false;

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
        public final boolean generated;
        /** The foreign key from the catalog: "schema.table.column", or null. {@link #references} says what is shown. */
        public final String catalogReferences;
        /** What the column references, as shown by {@code rules} and recorded in rules.tsv; null if nothing. */
        public final String references;
        /** Set when --references=content hashes this column as the referenced row's content. */
        public String resolution;
        /** The sole column of an integer primary key (what the name rules need to know). */
        public final boolean solePk;

        public ColumnInfo(String name, String type, boolean excluded, String source, String catalogReferences, String declared, boolean generated, boolean solePk) {
            this.solePk = solePk;
            this.name = name;
            this.type = type;
            this.excluded = excluded;
            this.source = source;
            this.catalogReferences = catalogReferences;
            this.references = declared != null ? declared : catalogReferences;
            this.generated = generated;
        }

        public String role() {
            return resolution != null ? "resolved" : excluded ? "excluded" : "hashed";
        }
    }

    /** One table's columns, split into churn and meaningful, in attnum order. */
    public static class TableColumns {
        public final String schema;
        public final String table;
        public final List<String> excluded = new ArrayList<>();
        public final List<String> meaningful = new ArrayList<>();
        /** The natural key columns declared for this table (empty when none). */
        public List<String> key = new ArrayList<>();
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
