package org.identigon.incognito;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.Set;
import java.util.TreeSet;
import javax.sql.DataSource;
import org.identigon.incognito.api.ColumnRole;
import org.identigon.incognito.api.DirectIdStrategy;
import org.identigon.incognito.api.IncognitoException;
import org.identigon.incognito.api.IncognitoPipeline;
import org.identigon.incognito.api.RedactionStrategy;
import org.identigon.incognito.core.SchemaDiscoveryStage;
import org.identigon.incognito.engine.SchemaInspector;
import org.identigon.incognito.policy.AnonymisationPolicy;
import org.identigon.incognito.policy.ColumnPolicy;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.testcontainers.postgresql.PostgreSQLContainer;

/**
 * Approves a policy against one schema, changes the schema as a migration would, and checks that no
 * unclassified or wrongly-typed source value then reaches the target unnoticed (SPEC §7.2).
 * Requires Docker; skips gracefully otherwise.
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class SchemaDriftE2ETest {

  private static final String DDL =
      """
      CREATE TABLE region (id INT PRIMARY KEY, name TEXT NOT NULL);
      CREATE TABLE customer (
          id INT PRIMARY KEY,
          email TEXT NOT NULL,
          town TEXT NOT NULL,
          born DATE NOT NULL,
          notes TEXT,
          region_id INT NOT NULL,
          tier INT NOT NULL);
      CREATE TABLE orders (
          id INT PRIMARY KEY,
          customer_id INT NOT NULL CONSTRAINT orders_customer_fk REFERENCES customer (id),
          amount INT NOT NULL);
      """;

  /** Keys are far from 1, 2, 3 so that a real key cannot pass for a new one. */
  private static final String ROWS =
      """
      INSERT INTO region SELECT 9000 + n, 'area ' || n FROM generate_series(1, 3) n;
      INSERT INTO customer
          SELECT 5000 + n, 'person' || n || '@real-mail.co.uk', 'Realtown' || n,
                 DATE '1970-01-01' + n * 100, 'called on day ' || n, 9001 + n % 3, n % 2
          FROM generate_series(1, 30) n;
      INSERT INTO orders SELECT 7000 + n, 5000 + n, n FROM generate_series(1, 30) n;
      """;

  private PostgreSQLContainer pg;
  private int databases;

  /** What happened when the policy met the changed schema. Errors are null on success. */
  private record Outcome(
      IncognitoException validateError,
      IncognitoException runError,
      String messages,
      DataSource target) {}

  @BeforeAll
  void setUp() {
    boolean dockerAvailable;
    try {
      dockerAvailable = org.testcontainers.DockerClientFactory.instance().isDockerAvailable();
    } catch (Exception e) {
      dockerAvailable = false;
    }
    Assumptions.assumeTrue(dockerAvailable, "Docker not available - skipping Testcontainers E2E");
    pg = new PostgreSQLContainer(TestPostgres.IMAGE);
    pg.start();
  }

  @AfterAll
  void tearDown() {
    if (pg != null) {
      pg.stop();
    }
  }

  @Test
  void theApprovedPolicyWorksBeforeAnythingChanges() throws SQLException {
    assertCloned(drift(""));
  }

  @ParameterizedTest
  @ValueSource(
      strings = {
        "mobile TEXT",
        "mobile TEXT NOT NULL DEFAULT '07700 900000'",
        "profile JSONB",
        "aliases TEXT[]",
        "last_ip INET",
        "home POINT"
      })
  void aNewColumnIsRefused(String column) throws SQLException {
    String name = column.substring(0, column.indexOf(' '));
    assertRefused(drift("ALTER TABLE customer ADD COLUMN " + column), "'" + name + "'");
  }

  @Test
  void aRenamedColumnIsRefused() throws SQLException {
    assertRefused(
        drift("ALTER TABLE customer RENAME COLUMN email TO email_address"), "'email_address'");
  }

  @Test
  void aDateThatBecomesTextIsRefused() throws SQLException {
    assertRefused(
        drift("ALTER TABLE customer ALTER COLUMN born TYPE VARCHAR(20) USING born::text"),
        "'born'",
        "directIdStrategy");
  }

  @Test
  void aNewNotNullOnAnEmptiedColumnIsRefused() throws SQLException {
    assertRefused(
        drift("ALTER TABLE customer ALTER COLUMN notes SET NOT NULL"), "'notes'", "nulls");
  }

  @Test
  void aNewForeignKeyOnAKeptColumnIsRefusedWhenItsParentGetsNewKeys() throws SQLException {
    assertRefused(
        drift("ALTER TABLE customer ADD FOREIGN KEY (region_id) REFERENCES region (id)"),
        "'region_id'",
        "FOREIGN_KEY");
  }

  @Test
  void aForeignKeyColumnIsStillTranslatedAfterItsConstraintIsDropped() throws SQLException {
    assertCloned(drift("ALTER TABLE orders DROP CONSTRAINT orders_customer_fk"));
  }

  @Test
  void aNewUniqueConstraintOnAReplacedColumnStillLoads() throws SQLException {
    Outcome outcome = drift("ALTER TABLE customer ADD UNIQUE (town)");
    assertCloned(outcome);
    assertEquals(30, values(outcome.target(), "town").size());
  }

  @Test
  void aNewGeneratedColumnIsRecomputedNotCopied() throws SQLException {
    Outcome outcome =
        drift(
            "ALTER TABLE customer ADD COLUMN contact TEXT GENERATED ALWAYS AS (lower(email))"
                + " STORED");
    assertCloned(outcome);
    values(outcome.target(), "contact")
        .forEach(value -> assertTrue(!value.contains("real-mail"), "a source value survived"));
  }

  /** Kept by design: only a person can notice that a PAYLOAD column now means something else. */
  @Test
  void aKeptColumnThatChangesTypeIsStillKept() throws SQLException {
    Outcome outcome =
        drift("ALTER TABLE customer ALTER COLUMN tier TYPE TEXT USING 'tier ' || tier");
    assertCloned(outcome);
    assertEquals(Set.of("tier 0", "tier 1"), values(outcome.target(), "tier"));
  }

  @Test
  void aNewTableIsNotCopied() throws SQLException {
    Outcome outcome =
        drift("CREATE TABLE login (email TEXT); INSERT INTO login VALUES ('a@real-mail.co.uk')");
    assertCloned(outcome);
    // The migration put one row in each database; the run must not have added the source's.
    assertEquals(1, count(outcome.target(), "login"));
  }

  @Test
  void aDroppedColumnLeavesNothingToCopy() throws SQLException {
    assertCloned(drift("ALTER TABLE customer DROP COLUMN notes"));
  }

  @Test
  void aRenamedTableIsReportedUnderBothNames() throws SQLException {
    Outcome outcome = drift("ALTER TABLE region RENAME TO area");
    assertCloned(outcome);
    assertEquals(0, count(outcome.target(), "area"));
    assertTrue(outcome.messages().contains("will not be copied: area"), outcome.messages());
    assertTrue(outcome.messages().contains("not in the source schema: region"), outcome.messages());
  }

  @ParameterizedTest
  @ValueSource(
      strings = {
        "ALTER TABLE orders DROP COLUMN amount",
        "ALTER TABLE orders ADD COLUMN placed_by TEXT",
        "DROP TABLE orders"
      })
  void aTargetThatDiffersIsRefusedBeforeLoading(String targetOnly) throws SQLException {
    Outcome outcome = drift("", targetOnly);
    assertNull(outcome.validateError());
    assertNotNull(outcome.runError(), "the run must fail");
    assertTrue(
        outcome.runError() instanceof IncognitoException.ConfigException,
        "must fail before loading: " + outcome.runError());
    assertTrue(
        outcome.runError().getMessage().contains("'orders'"), outcome.runError()::getMessage);
    assertEquals(0, count(outcome.target(), "customer"));
  }

  private static AnonymisationPolicy policy() {
    return AnonymisationPolicy.builder()
        .table(
            "region",
            t -> t.column("id", ColumnRole.PRIMARY_KEY).column("name", ColumnRole.PAYLOAD))
        .table(
            "customer",
            t ->
                t.column("id", ColumnRole.PRIMARY_KEY)
                    .column("email", ColumnRole.DIRECT_ID, DirectIdStrategy.ALTEREGO_EMAIL)
                    .column("town", ColumnRole.DIRECT_ID, DirectIdStrategy.ALTEREGO_CITY)
                    .column("born", ColumnRole.QUASI_ID)
                    .column(
                        ColumnPolicy.builder("notes")
                            .role(ColumnRole.SENSITIVE)
                            .distinguishing(true)
                            .redactionStrategy(RedactionStrategy.CLEAR)
                            .build())
                    .column("region_id", ColumnRole.PAYLOAD)
                    .column("tier", ColumnRole.PAYLOAD))
        .table(
            "orders",
            t ->
                t.column("id", ColumnRole.PRIMARY_KEY)
                    .column(
                        ColumnPolicy.builder("customer_id")
                            .role(ColumnRole.FOREIGN_KEY)
                            .references("customer", "id")
                            .build())
                    .column("amount", ColumnRole.PAYLOAD))
        .build();
  }

  /** Applies a migration to both databases. */
  private Outcome drift(String migration) throws SQLException {
    return drift(migration, migration);
  }

  private Outcome drift(String sourceMigration, String targetMigration) throws SQLException {
    databases++;
    DataSource source = database("source" + databases);
    DataSource target = database("target" + databases);
    execute(source, DDL + ROWS);
    execute(target, DDL);
    assertNull(validate(source), "the policy must pass before the change");

    execute(source, sourceMigration);
    execute(target, targetMigration);
    IncognitoException runError = null;
    StringBuilder messages = new StringBuilder();
    try {
      var report =
          IncognitoPipeline.builder()
              .source(source)
              .target(target)
              .ephemeralSalt()
              .policy(policy())
              .build()
              .execute()
              .report();
      report.stageResults().forEach(stage -> messages.append(stage.message()).append('\n'));
    } catch (IncognitoException e) {
      runError = e;
    }
    return new Outcome(validate(source), runError, messages.toString(), target);
  }

  private static IncognitoException validate(DataSource source) {
    try {
      new SchemaDiscoveryStage().validate(new SchemaInspector().inspect(source), policy());
      return null;
    } catch (IncognitoException e) {
      return e;
    }
  }

  private static void assertRefused(Outcome outcome, String... named) throws SQLException {
    for (IncognitoException error :
        new IncognitoException[] {outcome.validateError(), outcome.runError()}) {
      assertNotNull(error, "validate and run must both refuse the policy");
      assertTrue(error instanceof IncognitoException.ConfigException, error::toString);
      for (String part : named) {
        assertTrue(error.getMessage().contains(part), error::getMessage);
      }
    }
    assertEquals(0, count(outcome.target(), "customer"), "no rows written");
  }

  /** The run succeeded, copied every row, and kept no source value of a replaced column. */
  private static void assertCloned(Outcome outcome) throws SQLException {
    assertNull(outcome.validateError(), () -> outcome.validateError().getMessage());
    assertNull(outcome.runError(), () -> outcome.runError().getMessage());
    assertEquals(30, count(outcome.target(), "customer"));
    assertEquals(30, count(outcome.target(), "orders"));
    for (String email : values(outcome.target(), "email")) {
      assertTrue(!email.contains("real-mail"), "a source value survived");
    }
    for (String town : values(outcome.target(), "town")) {
      assertTrue(!town.startsWith("Realtown"), "a source value survived");
    }
    for (String id : values(outcome.target(), "id")) {
      assertTrue(Integer.parseInt(id) < 5000, "a source key survived");
    }
    assertEquals(
        30,
        single(
            outcome.target(),
            "SELECT count(*) FROM orders o JOIN customer c ON c.id = o.customer_id"));
  }

  private DataSource database(String name) throws SQLException {
    try (Connection conn =
            DriverManager.getConnection(pg.getJdbcUrl(), pg.getUsername(), pg.getPassword());
        Statement stmt = conn.createStatement()) {
      stmt.execute("CREATE DATABASE " + name);
    }
    return new SimpleDataSource(
        "jdbc:postgresql://" + pg.getHost() + ":" + pg.getFirstMappedPort() + "/" + name,
        pg.getUsername(),
        pg.getPassword());
  }

  private static void execute(DataSource ds, String sql) throws SQLException {
    if (sql.isEmpty()) {
      return;
    }
    try (Connection conn = ds.getConnection();
        Statement stmt = conn.createStatement()) {
      stmt.execute(sql);
    }
  }

  private static long count(DataSource ds, String table) throws SQLException {
    return single(ds, "SELECT count(*) FROM " + table);
  }

  private static long single(DataSource ds, String sql) throws SQLException {
    try (Connection conn = ds.getConnection();
        Statement stmt = conn.createStatement();
        ResultSet rs = stmt.executeQuery(sql)) {
      rs.next();
      return rs.getLong(1);
    }
  }

  /** The distinct values of a column of {@code customer} in the target. */
  private static Set<String> values(DataSource ds, String column) throws SQLException {
    Set<String> found = new TreeSet<>();
    try (Connection conn = ds.getConnection();
        Statement stmt = conn.createStatement();
        ResultSet rs = stmt.executeQuery("SELECT " + column + " FROM customer")) {
      while (rs.next()) {
        found.add(rs.getString(1));
      }
    }
    return found;
  }

  private record SimpleDataSource(String url, String user, String password) implements DataSource {
    @Override
    public Connection getConnection() throws SQLException {
      return DriverManager.getConnection(url, user, password);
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
