package org.identigon.effigies;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.PrintStream;
import java.io.StringReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.util.UUID;
import org.h2.tools.RunScript;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** A run that did not produce a finished, verified copy must not look like one that did. */
class RunCommandFailureTest {

  private static final String TABLES =
      """
      CREATE SCHEMA ref;
      CREATE SCHEMA app;
      CREATE TABLE ref.country (id BIGINT PRIMARY KEY);
      """;
  private static final String POLICY =
      """
      schema: APP
      tables:
        SITE:
          columns:
            ID:
              role: PRIMARY_KEY
            COUNTRY:
              role: PAYLOAD
      """;

  private static final String KEY = "country BIGINT REFERENCES ref.country (id)";

  @TempDir private Path dir;

  private final ByteArrayOutputStream out = new ByteArrayOutputStream();
  private final ByteArrayOutputStream err = new ByteArrayOutputStream();

  @Test
  void aCopyThatFailsVerificationIsNotReportedAsASuccess() throws Exception {
    // The target does not enforce its keys and has no country 44, so verification finds an orphan.
    int code = run(source(), target(KEY, "SET REFERENTIAL_INTEGRITY FALSE;"));

    assertTrue(
        Files.readString(dir.resolve("dpia-report.md")).contains("orphaned references"),
        "verification must have failed for this test to prove anything");
    assertNotEquals(0, code, out.toString(StandardCharsets.UTF_8));
    assertFalse(out.toString(StandardCharsets.UTF_8).contains("completed successfully"));
    assertTrue(err.toString(StandardCharsets.UTF_8).contains("orphaned references"));
  }

  @Test
  void aFailedRunDoesNotLeaveAnEarlierReportInPlace() throws Exception {
    assertEquals(0, run(source(), target(KEY, "INSERT INTO ref.country VALUES (44);")));
    assertTrue(Files.exists(dir.resolve("dpia-report.html")));

    // A target that rejects every row makes the load fail.
    assertEquals(1, run(source(), target(KEY + " CHECK (country < 0)", "")));

    assertFalse(
        Files.exists(dir.resolve("dpia-report.html")),
        "the report beside a failed run describes some other run");
    assertTrue(Files.exists(dir.resolve("dpia-report.previous.html")));
  }

  @Test
  void aTargetWithoutOneOfTheForeignKeysIsRefused() throws Exception {
    assertEquals(
        1, run(source(), target("country BIGINT", "INSERT INTO ref.country VALUES (44);")));

    String message = err.toString(StandardCharsets.UTF_8);
    assertTrue(
        message.contains("no foreign key from [COUNTRY] to 'REF.COUNTRY' [ID] in table 'SITE'"),
        message);
  }

  private int run(String sourceUrl, String targetUrl) throws IOException {
    Path policy = dir.resolve("policy.yaml");
    Files.writeString(policy, POLICY);
    return RunCommand.run(
        new SimpleDataSource(sourceUrl, "sa", ""),
        new SimpleDataSource(targetUrl, "sa", ""),
        policy,
        "ephemeral",
        null,
        null,
        false,
        dir,
        new PrintStream(out, true, StandardCharsets.UTF_8),
        new PrintStream(err, true, StandardCharsets.UTF_8));
  }

  private static String source() throws SQLException {
    return database(
        TABLES
            + "CREATE TABLE app.site (id BIGINT PRIMARY KEY, "
            + KEY
            + ");"
            + "INSERT INTO ref.country VALUES (44); INSERT INTO app.site VALUES (1, 44);");
  }

  private static String target(String countryColumn, String rows) throws SQLException {
    return database(
        TABLES + "CREATE TABLE app.site (id BIGINT PRIMARY KEY, " + countryColumn + ");" + rows);
  }

  private static String database(String sql) throws SQLException {
    String url = "jdbc:h2:mem:" + UUID.randomUUID() + ";DB_CLOSE_DELAY=-1";
    try (Connection conn = DriverManager.getConnection(url, "sa", "")) {
      RunScript.execute(conn, new StringReader(sql));
    }
    return url;
  }
}
