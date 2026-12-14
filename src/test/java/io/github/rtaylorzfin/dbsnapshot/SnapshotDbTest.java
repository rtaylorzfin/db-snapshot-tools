package io.github.rtaylorzfin.dbsnapshot;

import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.Assert.*;

public class SnapshotDbTest {
    @Rule
    public TemporaryFolder tmp = new TemporaryFolder();

    private Path props(String content) throws Exception {
        Path f = tmp.newFile("x.properties").toPath();
        Files.writeString(f, content);
        return f;
    }

    @Test
    public void readsJdbcUrlFromAJavaPropertiesFile() throws Exception {
        assertEquals("jdbc:postgresql://db:5432/zfindb",
                SnapshotDb.jdbcUrlFromPropertiesFile(props("DBNAME=zfindb\n# comment\nJDBC_URL = jdbc:postgresql://db:5432/zfindb \nPGHOST=db\n")));
    }

    @Test
    public void aMissingFileOrKeyIsAUsageError() throws Exception {
        try {
            SnapshotDb.jdbcUrlFromPropertiesFile(props("DBNAME=zfindb\n"));
            fail();
        } catch (UsageException e) {
            assertTrue(e.getMessage().contains("JDBC_URL is not set"));
        }
        try {
            SnapshotDb.jdbcUrlFromPropertiesFile(tmp.getRoot().toPath().resolve("nope"));
            fail();
        } catch (UsageException e) {
            assertTrue(e.getMessage().contains("does not exist"));
        }
    }
}
