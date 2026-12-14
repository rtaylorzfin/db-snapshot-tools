package io.github.rtaylorzfin.dbsnapshot;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Array;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** Reads each table's columns from the database and splits them with {@link ChurnRules}. */
public final class ChurnColumns {

    /** Bundled registries, chosen by name with {@code --registry NAME}. */
    public static final String BUNDLED_ZFIN = "zfin";
    /** Every bundled rules file, by name. */
    public static final List<String> BUNDLED = List.of(BUNDLED_ZFIN);
    private static final String RESOURCE_DIR = "registries/";

    /**
     * The rules for {@code --registry SPEC}: null or empty is no registry (the auto rules only),
     * a bundled name ({@value #BUNDLED_ZFIN}) is that registry from inside the jar, and anything
     * else is the path of a file.
     */
    public static ChurnRules loadRegistry(String spec) throws IOException {
        if (spec == null || spec.isEmpty()) {
            return ChurnRules.empty();
        }
        byte[] bytes;
        if (spec.equals(BUNDLED_ZFIN)) {
            bytes = bundledBytes(spec);
        } else {
            Path path = Path.of(spec);
            if (spec.endsWith(".tsv")) {
                throw new UsageException(spec + ": TSV rules files are no longer read (since 0.2.0); rules files are YAML now, see the README");
            }
            if (!Files.isRegularFile(path)) {
                throw new UsageException("registry not found: " + spec + " (a file path, or the bundled name '" + BUNDLED_ZFIN + "')");
            }
            bytes = Files.readAllBytes(path);
        }
        String source = spec.equals(BUNDLED_ZFIN) ? "registries/" + spec + ".yaml" : spec;
        return ChurnRules.parse(new java.io.StringReader(new String(bytes, StandardCharsets.UTF_8)), source)
                .identity(spec, sha256(bytes), spec.equals(BUNDLED_ZFIN) ? ChurnRules.ORIGIN_BUNDLED : ChurnRules.ORIGIN_FILE, bytes);
    }

    /** The bundled rules file {@code name}, exactly as shipped in the jar. */
    public static byte[] bundledBytes(String name) throws IOException {
        if (!BUNDLED.contains(name)) {
            throw new UsageException("no bundled rules named '" + name + "' (bundled: " + String.join(", ", BUNDLED) + ")");
        }
        try (java.io.InputStream in = ChurnColumns.class.getResourceAsStream(RESOURCE_DIR + name + ".yaml")) {
            if (in == null) {
                throw new UsageException("bundled registry missing from the jar: " + name);
            }
            return in.readAllBytes();
        }
    }

    /** The rules line printed at the start of snapshot and compare output. */
    public static String rulesLine(String name, String sha256, String origin) {
        String sha = sha256.substring(0, Math.min(12, sha256.length()));
        switch (origin) {
            case ChurnRules.ORIGIN_BUNDLED:
                return name + " (bundled in the jar, sha256 " + sha + "; see 'registries show " + name + "')";
            case ChurnRules.ORIGIN_FILE:
                return name + " (sha256 " + sha + ")";
            default:
                return "automatic only";
        }
    }

    public static String sha256(byte[] bytes) {
        try {
            byte[] d = java.security.MessageDigest.getInstance("SHA-256").digest(bytes);
            StringBuilder sb = new StringBuilder();
            for (byte b : d) {
                sb.append(String.format("%02x", b));
            }
            return sb.toString();
        } catch (java.security.NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    /**
     * One entry per base table (relkind 'r'), schema/table order, columns in attnum
     * order. {@code schemas} empty means all user schemas; {@code tables} empty means all.
     */
    public static Map<String, ChurnRules.TableColumns> resolve(Connection conn, List<String> schemas,
                                                              List<String> tables, ChurnRules rules) throws SQLException {
        String sql = "SELECT n.nspname, c.relname, a.attname, format_type(a.atttypid, a.atttypmod),\n"
                + "       EXISTS (SELECT 1 FROM pg_index i\n"
                + "               WHERE i.indrelid = c.oid AND i.indisprimary\n"
                + "                 AND i.indnkeyatts = 1 AND i.indkey[0] = a.attnum),\n"
                + "       CASE WHEN a.attidentity <> '' THEN 'identity column'\n"
                + "            WHEN pg_get_expr(d.adbin, d.adrelid) LIKE 'nextval(%' THEN 'default nextval()' END,\n"
                + "       (SELECT fn.nspname || '.' || fc.relname || '.' || fa.attname\n"
                + "        FROM pg_constraint k\n"
                + "        JOIN pg_class fc ON fc.oid = k.confrelid\n"
                + "        JOIN pg_namespace fn ON fn.oid = fc.relnamespace\n"
                + "        JOIN pg_attribute fa ON fa.attrelid = k.confrelid AND fa.attnum = k.confkey[1]\n"
                + "        WHERE k.contype = 'f' AND k.conrelid = c.oid AND array_length(k.conkey, 1) = 1\n"
                + "          AND k.conkey[1] = a.attnum ORDER BY k.conname LIMIT 1)\n"
                + "FROM pg_class c\n"
                + "JOIN pg_namespace n ON n.oid = c.relnamespace\n"
                + "JOIN pg_attribute a ON a.attrelid = c.oid AND a.attnum > 0 AND NOT a.attisdropped\n"
                + "LEFT JOIN pg_attrdef d ON d.adrelid = c.oid AND d.adnum = a.attnum\n"
                + "WHERE c.relkind = 'r'\n"
                + SchemaFilter.sql(schemas)
                + (tables.isEmpty() ? "" : "  AND n.nspname || '.' || c.relname = ANY (?)\n")
                + "ORDER BY n.nspname, c.relname, a.attnum";
        Map<String, ChurnRules.TableColumns> out = new LinkedHashMap<>();
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            int i = 1;
            if (!schemas.isEmpty()) {
                ps.setArray(i++, conn.createArrayOf("text", schemas.toArray()));
            }
            if (!tables.isEmpty()) {
                ps.setArray(i, conn.createArrayOf("text", tables.toArray()));
            }
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    String schema = rs.getString(1);
                    String table = rs.getString(2);
                    String fqn = schema + "." + table;
                    ChurnRules.TableColumns tc = out.computeIfAbsent(fqn, k -> {
                        ChurnRules.TableColumns n = new ChurnRules.TableColumns(schema, table);
                        if (rules.keyOf(k) != null) {
                            n.key = new ArrayList<>(rules.keyOf(k));
                        }
                        return n;
                    });
                    String col = rs.getString(3);
                    String type = rs.getString(4);
                    String generated = rs.getString(6);
                    ChurnRules.Decision dec = rules.decide(fqn, col, type, rs.getBoolean(5), generated);
                    tc.columns.add(new ChurnRules.ColumnInfo(col, type, dec.churn, dec.source, rules.catalog() ? rs.getString(7) : null, declaredText(rules.declaredReference(fqn, col)), generated != null, rs.getBoolean(5)));
                    if (dec.churn) {
                        tc.excluded.add(col);
                    } else {
                        tc.meaningful.add(col);
                    }
                }
            }
        }
        return out;
    }

    private static String declaredText(ChurnRules.RefSpec d) {
        return d == null ? null : d.via != null ? "via " + d.via : d.target;
    }

    /** The schema restriction shared by the table-listing and column queries. */
    static final class SchemaFilter {
        private SchemaFilter() {
        }

        /** SQL fragment; with a non-empty list it has one {@code ?} for a text array. */
        static String sql(List<String> schemas) {
            if (!schemas.isEmpty()) {
                return "  AND n.nspname = ANY (?)\n";
            }
            return "  AND n.nspname NOT IN ('pg_catalog','information_schema')\n"
                    + "  AND n.nspname NOT LIKE 'pg_%'\n";
        }
    }
}
