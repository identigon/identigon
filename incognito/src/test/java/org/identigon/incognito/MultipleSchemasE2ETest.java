package org.identigon.incognito;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import javax.sql.DataSource;
import org.identigon.incognito.api.ColumnRole;
import org.identigon.incognito.api.DirectIdStrategy;
import org.identigon.incognito.api.IncognitoException;
import org.identigon.incognito.api.IncognitoPipeline;
import org.identigon.incognito.api.PipelineResult;
import org.identigon.incognito.api.SurrogateStrategy;
import org.identigon.incognito.policy.AnonymisationPolicy;
import org.identigon.incognito.policy.ColumnPolicy;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.testcontainers.postgresql.PostgreSQLContainer;

/**
 * The whole pipeline over databases that hold two schemas with the same table names. The policy
 * clones {@code app}; {@code decoy} must come through untouched, whichever of them the connections'
 * {@code search_path} puts first, and whether foreign-key checks are switched off (superuser) or
 * the cyclic foreign keys are dropped and recreated (table owner). Requires Docker; skips
 * gracefully otherwise.
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class MultipleSchemasE2ETest {

  private static final String TABLES =
      """
      CREATE TABLE %1$s.person (
          id      BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
          email   VARCHAR(100) NOT NULL,
          manager BIGINT CONSTRAINT manager_fk REFERENCES %1$s.person(id)
      );
      CREATE TABLE %1$s.note (
          id     BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
          author BIGINT NOT NULL CONSTRAINT author_fk REFERENCES %1$s.person(id)
      );
      """;

  private static final String SCHEMAS =
      "CREATE SCHEMA app; CREATE SCHEMA decoy;"
          + TABLES.formatted("app")
          + TABLES.formatted("decoy");

  private static final String ROWS =
      """
      INSERT INTO %1$s.person (email, manager)
          SELECT '%1$s' || i || '@corp.invalid-source', CASE WHEN i > 1 THEN 1 END
          FROM generate_series(1, %2$d) AS i;
      INSERT INTO %1$s.note (author) SELECT i FROM generate_series(1, %2$d) AS i;
      """;

  private static final String SOURCE =
      SCHEMAS + ROWS.formatted("app", 20) + ROWS.formatted("decoy", 5);

  private static final String TARGET = SCHEMAS + ROWS.formatted("decoy", 7);

  private PostgreSQLContainer pg;
  private String jdbcBase;

  @BeforeAll
  void setUp() throws SQLException {
    boolean dockerAvailable;
    try {
      dockerAvailable = org.testcontainers.DockerClientFactory.instance().isDockerAvailable();
    } catch (Exception e) {
      dockerAvailable = false;
    }
    Assumptions.assumeTrue(dockerAvailable, "Docker not available - skipping Testcontainers E2E");
    pg =
        new PostgreSQLContainer(TestPostgres.IMAGE)
            .withDatabaseName("schemas")
            .withUsername("test")
            .withPassword("test");
    pg.start();
    jdbcBase = "jdbc:postgresql://" + pg.getHost() + ":" + pg.getFirstMappedPort() + "/";
    execute(
        new SimpleDataSource(jdbcBase + "postgres", "test"),
        "CREATE ROLE owner_role LOGIN PASSWORD 'test' NOSUPERUSER");
  }

  @AfterAll
  void tearDown() {
    if (pg != null) {
      pg.stop();
    }
  }

  @ParameterizedTest
  @CsvSource({
    "test,       'app,decoy'",
    "test,       'decoy,app'",
    "owner_role, 'app,decoy'",
    "owner_role, 'decoy,app'"
  })
  void clonesTheNamedSchemaAndLeavesTheOtherAlone(String user, String searchPath)
      throws SQLException {
    String suffix = user + "_" + searchPath.replace(',', '_');
    DataSource src = database("src_" + suffix, "test", searchPath, SOURCE);
    DataSource tgt = database("tgt_" + suffix, user, searchPath, TARGET);
    List<String> before = everythingIn(tgt, "decoy");
    List<String> constraints = constraints(tgt);

    PipelineResult result = pipeline(src, tgt, policy("app")).execute();

    assertTrue(result.success(), message(result, "VerificationStage"));
    assertEquals("All verifications passed", message(result, "VerificationStage"));
    assertEquals(before, everythingIn(tgt, "decoy"));
    assertEquals(constraints, constraints(tgt));
    assertEquals(20, scalar(tgt, "SELECT COUNT(*) FROM app.note"));
    assertEquals(19, scalar(tgt, "SELECT COUNT(manager) FROM app.person WHERE manager > 0"));
    assertEquals(
        0, scalar(tgt, "SELECT COUNT(*) FROM app.person WHERE email LIKE '%invalid-source'"));
    execute(tgt, "INSERT INTO app.person (email) VALUES ('n')");
    assertEquals(21, scalar(tgt, "SELECT MAX(id) FROM app.person"), "sequence resynced");

    assertTrue(
        message(result, "SchemaDiscoveryStage").contains("not copied: decoy (note, person)"),
        message(result, "SchemaDiscoveryStage"));
  }

  @ParameterizedTest
  @CsvSource({"test", "owner_role"})
  void failedRunLeavesTheOtherSchemaAlone(String user) throws SQLException {
    DataSource src = database("fail_src_" + user, "test", "decoy,app", SOURCE);
    DataSource tgt =
        database(
            "fail_tgt_" + user,
            user,
            "decoy,app",
            TARGET + "ALTER TABLE app.note ADD CONSTRAINT no_rows CHECK (id < 0);");
    List<String> before = everythingIn(tgt, "decoy");
    List<String> constraints = constraints(tgt);

    assertThrows(IncognitoException.class, () -> pipeline(src, tgt, policy("app")).execute());

    assertEquals(before, everythingIn(tgt, "decoy"));
    assertEquals(constraints, constraints(tgt));
    assertEquals(0, scalar(tgt, "SELECT COUNT(*) FROM app.person"));
  }

  @Test
  void withoutASchemaEachConnectionUsesItsCurrentOne() throws SQLException {
    DataSource src = database("default_src", "test", "app,decoy", SOURCE);
    DataSource tgt = database("default_tgt", "owner_role", "app,decoy", TARGET);
    List<String> before = everythingIn(tgt, "decoy");

    PipelineResult result = pipeline(src, tgt, policy(null)).execute();

    assertTrue(result.success(), message(result, "VerificationStage"));
    assertEquals(20, scalar(tgt, "SELECT COUNT(*) FROM app.person"));
    assertEquals(before, everythingIn(tgt, "decoy"));
  }

  @Test
  void targetWithoutTheSchemaIsRefused() throws SQLException {
    DataSource src = database("missing_src", "test", "app", SOURCE);
    DataSource tgt =
        database(
            "missing_tgt", "test", "decoy", "CREATE SCHEMA decoy;" + TABLES.formatted("decoy"));

    IncognitoException ex =
        assertThrows(IncognitoException.class, () -> pipeline(src, tgt, policy("app")).execute());

    assertEquals(
        "There is no schema 'app' in the target database. It has: decoy, public. Upper and lower"
            + " case must match.",
        ex.getMessage());
    assertEquals(0, scalar(tgt, "SELECT COUNT(*) FROM decoy.person"));
  }

  @Test
  void keptKeyIntoAnotherSchemaMustExistInTheTarget() throws SQLException {
    // "country" exists in both schemas, with different keys: only ref's may be consulted.
    String ddl =
        """
        CREATE SCHEMA app;
        CREATE SCHEMA ref;
        CREATE TABLE ref.country (id BIGINT PRIMARY KEY);
        CREATE TABLE app.country (id BIGINT PRIMARY KEY);
        CREATE TABLE app.site (id BIGINT PRIMARY KEY, country BIGINT REFERENCES ref.country(id));
        """;
    DataSource src =
        database(
            "ref_src",
            "test",
            "app",
            ddl + "INSERT INTO ref.country VALUES (44); INSERT INTO app.site VALUES (1, 44);");
    DataSource good =
        database("ref_good", "test", "app", ddl + "INSERT INTO ref.country VALUES (44);");
    DataSource bad = database("ref_bad", "test", "app", ddl);
    AnonymisationPolicy policy =
        AnonymisationPolicy.builder()
            .schema("app")
            .table(
                "site",
                t ->
                    t.column("id", ColumnRole.PRIMARY_KEY, SurrogateStrategy.SEQUENTIAL_LONG)
                        .column("country", ColumnRole.PAYLOAD))
            .build();

    assertTrue(pipeline(src, good, policy).execute().success());

    // A superuser load does not enforce foreign keys, so only verification can notice.
    PipelineResult result = pipeline(src, bad, policy).execute();
    assertFalse(result.success());
    assertTrue(
        message(result, "VerificationStage").contains("orphaned references to ref.country"),
        message(result, "VerificationStage"));
  }

  // --- helpers ---

  private static AnonymisationPolicy policy(String schema) {
    return AnonymisationPolicy.builder()
        .schema(schema)
        .table(
            "person",
            t ->
                t.column("id", ColumnRole.PRIMARY_KEY, SurrogateStrategy.SEQUENTIAL_LONG)
                    .column("email", ColumnRole.DIRECT_ID, DirectIdStrategy.ALTEREGO_EMAIL)
                    .column(foreignKeyToPerson("manager")))
        .table(
            "note",
            t ->
                t.column("id", ColumnRole.PRIMARY_KEY, SurrogateStrategy.SEQUENTIAL_LONG)
                    .column(foreignKeyToPerson("author")))
        .build();
  }

  private static ColumnPolicy foreignKeyToPerson(String column) {
    return ColumnPolicy.builder(column)
        .role(ColumnRole.FOREIGN_KEY)
        .references("person", "id")
        .build();
  }

  private static IncognitoPipeline pipeline(
      DataSource src, DataSource tgt, AnonymisationPolicy policy) {
    return IncognitoPipeline.builder()
        .source(src)
        .target(tgt)
        .ephemeralSalt()
        .policy(policy)
        .build();
  }

  private static String message(PipelineResult result, String stage) {
    return result.report().stageResults().stream()
        .filter(r -> r.stageName().equals(stage))
        .findFirst()
        .orElseThrow()
        .message();
  }

  private static List<String> everythingIn(DataSource ds, String schema) throws SQLException {
    List<String> rows = new ArrayList<>();
    for (String table : List.of("person", "note")) {
      rows.addAll(strings(ds, "SELECT t::text FROM " + schema + "." + table + " t ORDER BY id"));
    }
    rows.addAll(strings(ds, "SELECT last_value::text FROM " + schema + ".person_id_seq"));
    return rows;
  }

  private static List<String> constraints(DataSource ds) throws SQLException {
    return strings(
        ds,
        "SELECT conrelid::regclass || ' ' || conname || ' ' || pg_get_constraintdef(oid)"
            + " FROM pg_constraint WHERE contype = 'f' ORDER BY 1");
  }

  private DataSource database(String name, String user, String searchPath, String sql)
      throws SQLException {
    execute(
        new SimpleDataSource(jdbcBase + "postgres", "test"),
        "CREATE DATABASE " + name + " OWNER " + user);
    execute(new SimpleDataSource(jdbcBase + name, user), sql);
    return new SimpleDataSource(jdbcBase + name + "?currentSchema=" + searchPath, user);
  }

  private static void execute(DataSource ds, String sql) throws SQLException {
    try (Connection conn = ds.getConnection();
        Statement stmt = conn.createStatement()) {
      stmt.execute(sql);
    }
  }

  private static long scalar(DataSource ds, String sql) throws SQLException {
    return Long.parseLong(strings(ds, sql).getFirst());
  }

  private static List<String> strings(DataSource ds, String sql) throws SQLException {
    try (Connection conn = ds.getConnection();
        Statement stmt = conn.createStatement();
        ResultSet rs = stmt.executeQuery(sql)) {
      List<String> values = new ArrayList<>();
      while (rs.next()) {
        values.add(rs.getString(1));
      }
      return values;
    }
  }

  private record SimpleDataSource(String url, String user) implements DataSource {
    @Override
    public Connection getConnection() throws SQLException {
      return DriverManager.getConnection(url, user, "test");
    }

    @Override
    public Connection getConnection(String u, String p) throws SQLException {
      return DriverManager.getConnection(url, u, p);
    }

    @Override
    public java.io.PrintWriter getLogWriter() {
      return null;
    }

    @Override
    public void setLogWriter(java.io.PrintWriter out) {}

    @Override
    public int getLoginTimeout() {
      return 0;
    }

    @Override
    public void setLoginTimeout(int seconds) {}

    @Override
    public java.util.logging.Logger getParentLogger() {
      return java.util.logging.Logger.getGlobal();
    }

    @Override
    public <T> T unwrap(Class<T> iface) throws SQLException {
      throw new SQLException("Not a wrapper");
    }

    @Override
    public boolean isWrapperFor(Class<?> iface) {
      return false;
    }
  }
}
