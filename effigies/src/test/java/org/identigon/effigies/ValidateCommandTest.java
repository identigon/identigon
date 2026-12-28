package org.identigon.effigies;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.Statement;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class ValidateCommandTest {

  private record Result(int code, String out, String err) {}

  private static Result invoke(String... args) {
    ByteArrayOutputStream out = new ByteArrayOutputStream();
    ByteArrayOutputStream err = new ByteArrayOutputStream();
    int code =
        ValidateCommand.execute(
            args,
            new PrintStream(out, true, StandardCharsets.UTF_8),
            new PrintStream(err, true, StandardCharsets.UTF_8));
    return new Result(
        code, out.toString(StandardCharsets.UTF_8), err.toString(StandardCharsets.UTF_8));
  }

  @Test
  void missingArgsPrintsUsage() {
    Result r = invoke();
    assertEquals(EffigiesCli.EXIT_USAGE, r.code());
    assertTrue(r.err().contains("Usage: validate"));
  }

  @Test
  void helpFlagPrintsUsageAndSucceedsWithoutAnyOtherArgRequired() {
    Result r = invoke("--help");
    assertEquals(0, r.code());
    assertTrue(r.out().contains("Usage: validate"));
  }

  @Test
  void missingPasswordEnvVarFailsWithUsage() {
    Result r = invoke("--source-url", "jdbc:h2:mem:unused", "--source-user", "sa");
    assertEquals(EffigiesCli.EXIT_USAGE, r.code());
    assertTrue(r.err().contains("IDENTIGON_SOURCE_PASSWORD"));
  }

  @Test
  void aNonExistentPolicyFileFailsRatherThanThrowing(@TempDir Path tempDir) {
    ByteArrayOutputStream out = new ByteArrayOutputStream();
    ByteArrayOutputStream err = new ByteArrayOutputStream();
    int code =
        ValidateCommand.run(
            new SimpleDataSource("jdbc:no-such-dialect://nowhere", "u", "p"),
            tempDir.resolve("no-such-policy.yaml"),
            new PrintStream(out, true, StandardCharsets.UTF_8),
            new PrintStream(err, true, StandardCharsets.UTF_8));

    assertEquals(1, code);
    assertTrue(
        err.toString(StandardCharsets.UTF_8).contains("Error: "),
        err.toString(StandardCharsets.UTF_8));
  }

  @Test
  void anOldGeneratorNameStillPassesWithAWarning(@TempDir Path tempDir) throws Exception {
    String url = "jdbc:h2:mem:" + UUID.randomUUID() + ";DB_CLOSE_DELAY=-1";
    try (Connection conn = DriverManager.getConnection(url, "sa", "");
        Statement stmt = conn.createStatement()) {
      stmt.execute("CREATE TABLE person (email VARCHAR(100))");
    }
    Path policy = tempDir.resolve("policy.yaml");
    Files.writeString(
        policy,
        """
        tables:
          PERSON:
            columns:
              EMAIL: { role: DIRECT_ID, directIdStrategy: ALTEREGO_EMAIL }
        """);
    ByteArrayOutputStream out = new ByteArrayOutputStream();
    int code =
        ValidateCommand.run(
            new SimpleDataSource(url, "sa", ""),
            policy,
            new PrintStream(out, true, StandardCharsets.UTF_8),
            new PrintStream(new ByteArrayOutputStream(), true, StandardCharsets.UTF_8));

    assertEquals(0, code);
    String text = out.toString(StandardCharsets.UTF_8);
    assertTrue(text.contains("Warning: ") && text.contains("ALTEREGO_EMAIL with EMAIL"), text);
  }

  @Test
  void aValidPolicyPassesAgainstItsSchema(@TempDir Path tempDir) throws Exception {
    String url = "jdbc:h2:mem:" + UUID.randomUUID() + ";DB_CLOSE_DELAY=-1";
    try (Connection conn = DriverManager.getConnection(url, "sa", "");
        Statement stmt = conn.createStatement()) {
      stmt.execute("CREATE TABLE person (id BIGINT PRIMARY KEY, name VARCHAR(100))");
    }

    Path policy = tempDir.resolve("policy.yaml");
    Files.writeString(
        policy,
        """
        tables:
          PERSON:
            columns:
              ID:
                role: PRIMARY_KEY
                surrogateStrategy: SEQUENTIAL_LONG
              NAME:
                role: PAYLOAD
        """);

    ByteArrayOutputStream out = new ByteArrayOutputStream();
    ByteArrayOutputStream err = new ByteArrayOutputStream();
    int code =
        ValidateCommand.run(
            new SimpleDataSource(url, "sa", ""),
            policy,
            new PrintStream(out, true, StandardCharsets.UTF_8),
            new PrintStream(err, true, StandardCharsets.UTF_8));

    assertEquals(0, code, "err: " + err.toString(StandardCharsets.UTF_8));
    assertTrue(
        out.toString(StandardCharsets.UTF_8).contains("it covers 1 of 1 discovered table"),
        out.toString(StandardCharsets.UTF_8));
  }

  @Test
  void aColumnAddedAfterApprovalFailsAndIsNamed(@TempDir Path tempDir) throws Exception {
    String url = "jdbc:h2:mem:" + UUID.randomUUID() + ";DB_CLOSE_DELAY=-1";
    try (Connection conn = DriverManager.getConnection(url, "sa", "");
        Statement stmt = conn.createStatement()) {
      stmt.execute("CREATE TABLE person (id BIGINT PRIMARY KEY)");
      stmt.execute("ALTER TABLE person ADD COLUMN mobile VARCHAR(20)");
    }
    Path policy = tempDir.resolve("policy.yaml");
    Files.writeString(
        policy,
        """
        tables:
          PERSON:
            columns:
              ID: { role: PRIMARY_KEY, surrogateStrategy: SEQUENTIAL_LONG }
        """);
    ByteArrayOutputStream err = new ByteArrayOutputStream();
    int code =
        ValidateCommand.run(
            new SimpleDataSource(url, "sa", ""),
            policy,
            new PrintStream(new ByteArrayOutputStream(), true, StandardCharsets.UTF_8),
            new PrintStream(err, true, StandardCharsets.UTF_8));

    assertEquals(1, code);
    String text = err.toString(StandardCharsets.UTF_8);
    assertTrue(text.contains("'MOBILE'") && text.contains("no role"), text);
  }

  @Test
  void tablesMissingFromEitherSideAreNamed(@TempDir Path tempDir) throws Exception {
    String url = "jdbc:h2:mem:" + UUID.randomUUID() + ";DB_CLOSE_DELAY=-1";
    try (Connection conn = DriverManager.getConnection(url, "sa", "");
        Statement stmt = conn.createStatement()) {
      stmt.execute("CREATE TABLE person (id BIGINT PRIMARY KEY)");
      stmt.execute("CREATE TABLE audit_log (id BIGINT PRIMARY KEY)");
    }
    Path policy = tempDir.resolve("policy.yaml");
    Files.writeString(
        policy,
        """
        tables:
          PERSON:
            columns:
              ID:
                role: PRIMARY_KEY
          PRESON:
            columns:
              ID:
                role: PRIMARY_KEY
        """);

    ByteArrayOutputStream out = new ByteArrayOutputStream();
    int code =
        ValidateCommand.run(
            new SimpleDataSource(url, "sa", ""),
            policy,
            new PrintStream(out, true, StandardCharsets.UTF_8),
            new PrintStream(out, true, StandardCharsets.UTF_8));

    String outStr = out.toString(StandardCharsets.UTF_8);
    assertEquals(0, code, outStr);
    assertTrue(outStr.contains("it covers 1 of 2 discovered table"), outStr);
    assertTrue(outStr.contains("will not be copied: AUDIT_LOG"), outStr);
    assertTrue(outStr.contains("not in the source schema: PRESON"), outStr);
  }

  @Test
  void anInvalidPolicyFailsWithTheEnginesFailClosedDiagnostic(@TempDir Path tempDir)
      throws Exception {
    String url = "jdbc:h2:mem:" + UUID.randomUUID() + ";DB_CLOSE_DELAY=-1";
    try (Connection conn = DriverManager.getConnection(url, "sa", "");
        Statement stmt = conn.createStatement()) {
      // NAME is left unclassified in the policy below - must fail closed.
      stmt.execute("CREATE TABLE person (id BIGINT PRIMARY KEY, name VARCHAR(100))");
    }

    Path policy = tempDir.resolve("policy.yaml");
    Files.writeString(
        policy,
        """
        tables:
          PERSON:
            columns:
              ID:
                role: PRIMARY_KEY
                surrogateStrategy: SEQUENTIAL_LONG
        """);

    ByteArrayOutputStream out = new ByteArrayOutputStream();
    ByteArrayOutputStream err = new ByteArrayOutputStream();
    int code =
        ValidateCommand.run(
            new SimpleDataSource(url, "sa", ""),
            policy,
            new PrintStream(out, true, StandardCharsets.UTF_8),
            new PrintStream(err, true, StandardCharsets.UTF_8));

    assertEquals(1, code);
    String errStr = err.toString(StandardCharsets.UTF_8);
    assertTrue(errStr.contains("Fail-closed"), errStr);
    assertTrue(errStr.contains("NAME"), errStr);
  }

  @Test
  void reportsASchemaInspectionFailureRatherThanThrowing(@TempDir Path tempDir) throws Exception {
    Path policy = tempDir.resolve("policy.yaml");
    Files.writeString(
        policy,
        """
        tables:
          PERSON:
            columns:
              ID:
                role: PRIMARY_KEY
                surrogateStrategy: SEQUENTIAL_LONG
        """);

    ByteArrayOutputStream out = new ByteArrayOutputStream();
    ByteArrayOutputStream err = new ByteArrayOutputStream();
    int code =
        ValidateCommand.run(
            new SimpleDataSource("jdbc:no-such-dialect://nowhere", "u", "p"),
            policy,
            new PrintStream(out, true, StandardCharsets.UTF_8),
            new PrintStream(err, true, StandardCharsets.UTF_8));

    assertEquals(1, code);
    assertTrue(
        err.toString(StandardCharsets.UTF_8).contains("Error: "),
        err.toString(StandardCharsets.UTF_8));
  }
}
