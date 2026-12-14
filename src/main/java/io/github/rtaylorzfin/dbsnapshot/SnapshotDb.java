package io.github.rtaylorzfin.dbsnapshot;

import java.io.IOException;
import java.io.Reader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.util.Properties;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Opens the connection the tools use. Without {@code --jdbc-url}, the URL is the
 * {@code JDBC_URL} line of the Java properties file named by {@code ZFIN_PROPERTIES_PATH}
 * (ZFIN's stacks set it, so a run inside a stack needs no flags); with neither, {@code --db}
 * alone means a database on localhost. {@code --db}, {@code --host}
 * and {@code --jdbc-url} (or DBNAME, PGHOST)
 * override parts of it; {@code --user}/PGUSER and PGPASSWORD supply credentials
 * (otherwise the driver's defaults, including ~/.pgpass, apply).
 */
public final class SnapshotDb {
    private static final Pattern URL = Pattern.compile("^(jdbc:postgresql://)([^/:]*)(:\\d+)?(/[^?]*)?(\\?.*)?$");

    private SnapshotDb() {
    }

    /** Build the URL: base, with host and database replaced when given. Pure, for tests. */
    public static String buildUrl(String base, String host, String db) {
        Matcher m = URL.matcher(base);
        if (!m.matches()) {
            if (host != null || db != null) {
                throw new UsageException("cannot apply --host/--db to this JDBC URL: " + base);
            }
            return base;
        }
        String h = host != null ? host : m.group(2);
        String port = m.group(3) == null ? "" : m.group(3);
        String path = db != null ? "/" + db : (m.group(4) == null ? "" : m.group(4));
        return m.group(1) + h + port + path + (m.group(5) == null ? "" : m.group(5));
    }

    public static Connection connect(CliArgs args, java.util.Map<String, String> env) throws SQLException {
        String base = args.get("jdbc-url");
        if (base == null) {
            String props = env.get("ZFIN_PROPERTIES_PATH");
            if (props != null && !props.isEmpty()) {
                base = jdbcUrlFromPropertiesFile(Path.of(props));
            } else if (args.get("db") != null) {
                base = "jdbc:postgresql://localhost:5432/";   // --host and --db replace the parts
            } else {
                throw new UsageException("no database to connect to: pass --db NAME (with --host, --user as needed),"
                        + " or --jdbc-url URL, or set ZFIN_PROPERTIES_PATH to a properties file with a JDBC_URL line");
            }
        }
        String url = buildUrl(base, args.get("host"), args.get("db"));
        Properties p = new Properties();
        String user = args.get("user");
        if (user != null) {
            p.setProperty("user", user);
        }
        String pw = env.get("PGPASSWORD");
        if (pw != null && !pw.isEmpty()) {
            p.setProperty("password", pw);
        }
        return DriverManager.getConnection(url, p);
    }

    /** The JDBC_URL entry of a Java properties file. */
    static String jdbcUrlFromPropertiesFile(Path file) {
        if (!Files.isRegularFile(file)) {
            throw new UsageException("ZFIN_PROPERTIES_PATH names a file that does not exist: " + file);
        }
        Properties props = new Properties();
        try (Reader r = Files.newBufferedReader(file, StandardCharsets.UTF_8)) {
            props.load(r);
        } catch (IOException e) {
            throw new UsageException("cannot read " + file + ": " + e.getMessage());
        }
        String url = props.getProperty("JDBC_URL");
        if (url == null || url.trim().isEmpty()) {
            throw new UsageException("JDBC_URL is not set in " + file);
        }
        return url.trim();
    }
}
