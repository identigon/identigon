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
import java.util.Optional;
import java.util.concurrent.atomic.AtomicReference;
import javax.sql.DataSource;
import org.identigon.incognito.api.ColumnRole;
import org.identigon.incognito.api.IncognitoPipeline;
import org.identigon.incognito.api.KeyTranslationStore;
import org.identigon.incognito.api.PipelineResult;
import org.identigon.incognito.api.QuasiIdStrategy;
import org.identigon.incognito.core.InMemoryKeyTranslationStore;
import org.identigon.incognito.policy.AnonymisationPolicy;
import org.identigon.incognito.policy.ColumnPolicy;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.testcontainers.postgresql.PostgreSQLContainer;

/**
 * A run reads the whole source as it was at one moment, although other sessions change it meanwhile
 * (SPEC §1.3, ADR-0040). Requires Docker; skips gracefully otherwise.
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class ConsistentSourceE2ETest {

  private static final int ROWS = 20;
  private static final String DDL =
      """
      CREATE TABLE parent (id INT PRIMARY KEY);
      CREATE TABLE child (
          id INT PRIMARY KEY,
          parent_id INT NOT NULL REFERENCES parent (id),
          made DATE NOT NULL,
          amount INT NOT NULL);
      """;
  private static final String FILL =
      """
      INSERT INTO parent SELECT n FROM generate_series(1, 20) n;
      INSERT INTO child SELECT n, n, DATE '2020-06-01', n FROM generate_series(1, 20) n;
      """;

  private PostgreSQLContainer pg;
  private int databases;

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
  void rowsCommittedDuringTheRunAreNotSeen() throws SQLException {
    DataSource source = database(DDL + FILL);
    DataSource target = database(DDL);

    PipelineResult result =
        run(
            source,
            target,
            () ->
                execute(
                    source,
                    "INSERT INTO parent VALUES (99);"
                        + "INSERT INTO child SELECT 100 + n, 99, DATE '2020-06-01', n"
                        + " FROM generate_series(1, 20) n"));

    assertTrue(result.success());
    assertEquals(ROWS, count(target, "parent"));
    assertEquals(ROWS, count(target, "child"));
    assertEquals(ROWS * 2, count(source, "child"));
    // Verification reads the source again after the load, so it must not see the new rows either.
    result
        .report()
        .stageResults()
        .forEach(stage -> assertFalse(stage.message().contains("drift"), stage.message()));
  }

  /** A rewritten table looks empty to an older snapshot, so the rewrite has to wait. */
  @Test
  void aTableRewriteWaitsForTheRun() throws SQLException {
    DataSource source = database(DDL + FILL);
    DataSource target = database(DDL);
    String rewrite =
        "SET lock_timeout = '500ms'; ALTER TABLE child ALTER COLUMN amount TYPE BIGINT";
    AtomicReference<SQLException> refused = new AtomicReference<>();

    PipelineResult result =
        run(
            source,
            target,
            () -> refused.set(assertThrows(SQLException.class, () -> execute(source, rewrite))));

    assertEquals("55P03", refused.get().getSQLState());
    assertTrue(result.success());
    assertEquals(ROWS, count(target, "child"));
    execute(source, rewrite); // the locks are released when the run ends
  }

  /**
   * The lock needs no more than {@code SELECT}, and a refused {@code pg_stats} lookup, which the
   * lint ignores, does not end the transaction that the later checks read through.
   */
  @Test
  void aSourceUserWhoCanOnlyReadTheTablesIsEnough() throws SQLException {
    DataSource source = database(DDL + FILL);
    DataSource target = database(DDL);
    execute(
        source,
        "CREATE ROLE reader LOGIN PASSWORD 'reader';"
            + "GRANT SELECT ON ALL TABLES IN SCHEMA public TO reader;"
            + "REVOKE SELECT ON pg_catalog.pg_stats FROM PUBLIC");
    DataSource asReader =
        new SimpleDataSource(((SimpleDataSource) source).url(), "reader", "reader");

    assertTrue(run(asReader, target, () -> count(asReader, "parent")).success());
    assertEquals(ROWS, count(target, "child"));
  }

  @Test
  void aFailedRunReleasesTheSource() throws SQLException {
    DataSource source = database(DDL + FILL);
    DataSource target = database(DDL);

    assertThrows(
        RuntimeException.class,
        () ->
            run(
                source,
                target,
                () -> {
                  throw new SQLException("stop here");
                }));

    execute(source, "SET lock_timeout = '500ms'; DROP TABLE child");
  }

  @FunctionalInterface
  private interface Action {
    void run() throws SQLException;
  }

  /** Runs {@code action} once, after {@code parent} was queried and before {@code child} is. */
  private static PipelineResult run(DataSource source, DataSource target, Action action) {
    return IncognitoPipeline.builder()
        .source(source)
        .target(target)
        .ephemeralSalt()
        .keyStore(new BetweenTables(new InMemoryKeyTranslationStore(), action))
        .policy(
            AnonymisationPolicy.builder()
                .table("parent", t -> t.column("id", ColumnRole.PRIMARY_KEY))
                .table(
                    "child",
                    t ->
                        t.column("id", ColumnRole.PRIMARY_KEY)
                            .column(
                                ColumnPolicy.builder("parent_id")
                                    .role(ColumnRole.FOREIGN_KEY)
                                    .references("parent", "id")
                                    .build())
                            .column(
                                ColumnPolicy.builder("made")
                                    .role(ColumnRole.QUASI_ID)
                                    .quasiIdStrategy(QuasiIdStrategy.JITTER_WITHIN_YEAR)
                                    .build())
                            .column(
                                ColumnPolicy.builder("amount")
                                    .role(ColumnRole.SENSITIVE)
                                    .distinguishing(false)
                                    .build()))
                .build())
        .build()
        .execute();
  }

  /** A key store that acts when the last parent row is recorded. */
  private record BetweenTables(KeyTranslationStore store, Action action)
      implements KeyTranslationStore {
    @Override
    public void put(String tableName, Object oldPk, Object newPk) {
      store.put(tableName, oldPk, newPk);
      if ("parent".equals(tableName) && Integer.valueOf(ROWS).equals(oldPk)) {
        try {
          action.run();
        } catch (SQLException e) {
          throw new IllegalStateException(e);
        }
      }
    }

    @Override
    public Optional<Object> get(String tableName, Object oldPk) {
      return store.get(tableName, oldPk);
    }

    @Override
    public boolean contains(String tableName, Object oldPk) {
      return store.contains(tableName, oldPk);
    }

    @Override
    public void flush() {
      store.flush();
    }

    @Override
    public void close() throws Exception {
      store.close();
    }
  }

  private DataSource database(String sql) throws SQLException {
    databases++;
    String name = "consistent" + databases;
    try (Connection conn =
            DriverManager.getConnection(pg.getJdbcUrl(), pg.getUsername(), pg.getPassword());
        Statement stmt = conn.createStatement()) {
      stmt.execute("CREATE DATABASE " + name);
    }
    DataSource ds =
        new SimpleDataSource(
            "jdbc:postgresql://" + pg.getHost() + ":" + pg.getFirstMappedPort() + "/" + name,
            pg.getUsername(),
            pg.getPassword());
    execute(ds, sql);
    return ds;
  }

  private static void execute(DataSource ds, String sql) throws SQLException {
    try (Connection conn = ds.getConnection();
        Statement stmt = conn.createStatement()) {
      stmt.execute(sql);
    }
  }

  private static long count(DataSource ds, String table) throws SQLException {
    try (Connection conn = ds.getConnection();
        Statement stmt = conn.createStatement();
        ResultSet rs = stmt.executeQuery("SELECT count(*) FROM " + table)) {
      rs.next();
      return rs.getLong(1);
    }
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
