package org.identigon.incognito;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.Optional;
import java.util.concurrent.TimeUnit;
import javax.sql.DataSource;
import org.identigon.incognito.api.ColumnRole;
import org.identigon.incognito.api.IncognitoException;
import org.identigon.incognito.api.IncognitoPipeline;
import org.identigon.incognito.api.KeyTranslationStore;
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
 * What a run leaves in the target when it is interrupted part-way through the load (SPEC §8.1).
 * {@code parent} is loaded and committed, and {@code child} is part-way through, with batches
 * already sent and source rows still to be fetched. Requires Docker; skips gracefully otherwise.
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class InterruptedRunE2ETest {

  private static final int PARENTS = 20;
  private static final int CHILDREN = 12_000;
  private static final int INTERRUPT_AT = 1500;
  private static final String READY = "ready to be killed";

  private static final String DDL =
      """
      CREATE TABLE parent (id INT PRIMARY KEY);
      CREATE TABLE child (id INT PRIMARY KEY, parent_id INT NOT NULL REFERENCES parent (id));
      """;
  private static final String FILL =
      """
      INSERT INTO parent SELECT n FROM generate_series(1, 20) n;
      INSERT INTO child SELECT n, 1 + n % 20 FROM generate_series(1, 12000) n;
      """;
  private static final String CYCLIC_DDL =
      "CREATE TABLE emp (id INT PRIMARY KEY, boss INT REFERENCES emp (id));";
  private static final String CYCLIC_FILL = "INSERT INTO emp VALUES (1, NULL), (2, 1), (3, 1);";

  private PostgreSQLContainer pg;
  private int databases;

  @BeforeAll
  void setUp() throws SQLException {
    boolean dockerAvailable;
    try {
      dockerAvailable = org.testcontainers.DockerClientFactory.instance().isDockerAvailable();
    } catch (Exception e) {
      dockerAvailable = false;
    }
    Assumptions.assumeTrue(dockerAvailable, "Docker not available - skipping Testcontainers E2E");
    pg = new PostgreSQLContainer(TestPostgres.IMAGE);
    pg.start();
    admin("CREATE ROLE owner_role LOGIN PASSWORD 'own' NOSUPERUSER");
  }

  @AfterAll
  void tearDown() {
    if (pg != null) {
      pg.stop();
    }
  }

  @Test
  void losingTheTargetConnectionEmptiesTheTarget() throws SQLException {
    Database source = database(DDL + FILL);
    Database target = database(DDL);

    assertThrows(
        IncognitoException.class, () -> run(source, target, "child", () -> disconnect(target)));

    assertEmptyAndUsable(source, target);
  }

  @Test
  void losingTheSourceConnectionEmptiesTheTarget() throws SQLException {
    Database source = database(DDL + FILL);
    Database target = database(DDL);

    assertThrows(
        IncognitoException.class, () -> run(source, target, "child", () -> disconnect(source)));

    assertEmptyAndUsable(source, target);
  }

  /** Running out of memory is an {@code Error}, not an {@code Exception}. */
  @Test
  void anErrorEmptiesTheTarget() throws SQLException {
    Database source = database(DDL + FILL);
    Database target = database(DDL);

    assertThrows(
        OutOfMemoryError.class,
        () ->
            run(
                source,
                target,
                "child",
                () -> {
                  throw new OutOfMemoryError("simulated");
                }));

    assertEmptyAndUsable(source, target);
  }

  /** Nothing can be cleaned up here, so the failure has to say that rows were left behind. */
  @Test
  void aTargetThatStaysUnreachableIsReportedAsNotEmptied() throws SQLException {
    Database source = database(DDL + FILL);
    Database target = database(DDL);

    IncognitoException failure =
        assertThrows(
            IncognitoException.class,
            () ->
                run(
                    source,
                    target,
                    "child",
                    () -> {
                      admin("ALTER DATABASE " + target.name() + " ALLOW_CONNECTIONS false");
                      disconnect(target);
                    }));
    admin("ALTER DATABASE " + target.name() + " ALLOW_CONNECTIONS true");

    assertEquals(PARENTS, target.count("parent"));
    assertEquals(0, target.count("child"));
    assertRerunIsRefused(source, target);
    assertTrue(failure.getMessage().contains("not emptied"), failure.getMessage());
    assertInstanceOf(IncognitoException.SchemaException.class, failure);
  }

  @Test
  void aKilledRunLeavesRowsThatTheNextRunRefuses() throws Exception {
    Database source = database(DDL + FILL);
    Database target = database(DDL);

    killPartWay(source, target, "child");

    assertEquals(PARENTS, target.count("parent"));
    assertEquals(0, target.count("child"));
    assertEquals(0, target.count("pg_trigger WHERE tgenabled <> 'O'"));
    assertRerunIsRefused(source, target);
  }

  /**
   * A target owner's foreign keys are dropped before a cyclic load. A run killed before its first
   * commit leaves no rows, so the empty-target check has nothing to notice.
   */
  @Test
  void aKilledCyclicLoadDoesNotLoseTheForeignKeyUnnoticed() throws Exception {
    Database source = database(CYCLIC_DDL + CYCLIC_FILL);
    Database target = database(CYCLIC_DDL + "ALTER TABLE emp OWNER TO owner_role;");
    target.execute("GRANT ALL ON SCHEMA public TO owner_role");

    killPartWay(source, target.as("owner_role", "own"), "emp");
    assertEquals(0, target.count("emp"));

    IncognitoException refused =
        assertThrows(IncognitoException.ConfigException.class, () -> run(source, target));
    assertTrue(
        refused.getMessage().contains("no foreign key from [boss] to 'emp' [id]"),
        refused.getMessage());
  }

  /** The rows can be deleted here, but the dropped foreign key cannot be recreated. */
  @Test
  void aForeignKeyThatCannotBeRecreatedIsReported() throws SQLException {
    Database source = database(CYCLIC_DDL + CYCLIC_FILL);
    Database target = database(CYCLIC_DDL + "ALTER TABLE emp OWNER TO owner_role;");
    target.execute("GRANT ALL ON SCHEMA public TO owner_role");

    IncognitoException failure =
        assertThrows(
            IncognitoException.class,
            () ->
                run(
                    source,
                    target.as("owner_role", "own"),
                    "emp",
                    () -> {
                      disconnect(target);
                      target.execute(
                          "ALTER TABLE emp OWNER TO CURRENT_USER; GRANT ALL ON emp TO owner_role");
                    }));

    assertEquals(0, target.count("emp"));
    assertTrue(
        failure.getMessage().contains("emptied, but not all of its triggers"),
        failure.getMessage());
  }

  /** The target is as it was before the run, so running again works. */
  private static void assertEmptyAndUsable(Database source, Database target) throws SQLException {
    assertEquals(0, target.count("parent"));
    assertEquals(0, target.count("child"));
    assertEquals(0, target.count("pg_trigger WHERE tgenabled <> 'O'"));
    run(source, target);
    assertEquals(CHILDREN, target.count("child"));
  }

  private static void assertRerunIsRefused(Database source, Database target) {
    IncognitoException refused = assertThrows(IncognitoException.class, () -> run(source, target));
    assertTrue(refused.getMessage().contains("already have data"), refused.getMessage());
  }

  @FunctionalInterface
  private interface Action {
    void run() throws SQLException;
  }

  /** Runs the pipeline with no interruption. */
  private static void run(DataSource source, DataSource target) {
    run(source, target, "no table", Thread::onSpinWait);
  }

  /** Runs the pipeline, doing {@code action} once while {@code table} is being loaded. */
  private static void run(DataSource source, DataSource target, String table, Action action) {
    AnonymisationPolicy.Builder policy = AnonymisationPolicy.builder();
    if ("emp".equals(table) || isCyclic(source)) {
      policy.table(
          "emp", t -> t.column("id", ColumnRole.PRIMARY_KEY).column(foreignKey("boss", "emp")));
    } else {
      policy
          .table("parent", t -> t.column("id", ColumnRole.PRIMARY_KEY))
          .table(
              "child",
              t ->
                  t.column("id", ColumnRole.PRIMARY_KEY).column(foreignKey("parent_id", "parent")));
    }
    IncognitoPipeline.builder()
        .source(source)
        .target(target)
        .ephemeralSalt()
        .keyStore(new Interrupting(new InMemoryKeyTranslationStore(), table, action))
        .policy(policy.build())
        .build()
        .execute();
  }

  private static boolean isCyclic(DataSource source) {
    try (Connection conn = source.getConnection();
        ResultSet rs = conn.getMetaData().getTables(null, "public", "emp", null)) {
      return rs.next();
    } catch (SQLException e) {
      throw new IllegalStateException(e);
    }
  }

  private static ColumnPolicy foreignKey(String column, String parent) {
    return ColumnPolicy.builder(column)
        .role(ColumnRole.FOREIGN_KEY)
        .references(parent, "id")
        .build();
  }

  /** A key store that acts part-way through one table. */
  private record Interrupting(KeyTranslationStore store, String table, Action action)
      implements KeyTranslationStore {
    @Override
    public void put(String tableName, Object oldPk, Object newPk) {
      store.put(tableName, oldPk, newPk);
      int at = "emp".equals(table) ? 2 : INTERRUPT_AT;
      if (table.equals(tableName) && Integer.valueOf(at).equals(oldPk)) {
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

  /** Runs the pipeline in another JVM and kills that JVM while it is loading {@code table}. */
  private void killPartWay(Database source, Database target, String table) throws Exception {
    ProcessBuilder builder =
        new ProcessBuilder(
            Path.of(System.getProperty("java.home"), "bin", "java").toString(),
            KilledRun.class.getName(),
            source.url(),
            source.user(),
            source.password(),
            target.url(),
            target.user(),
            target.password(),
            table);
    // Not an argument, because the class path can be longer than Windows allows for one.
    builder.environment().put("CLASSPATH", System.getProperty("java.class.path"));
    Process process = builder.redirectErrorStream(true).start();
    try (BufferedReader output =
        new BufferedReader(
            new InputStreamReader(process.getInputStream(), StandardCharsets.UTF_8))) {
      StringBuilder seen = new StringBuilder();
      String line = output.readLine();
      while (line != null && !READY.equals(line)) {
        seen.append(line).append('\n');
        line = output.readLine();
      }
      assertEquals(READY, line, () -> "the run ended before it could be killed:\n" + seen);
    } finally {
      process.destroyForcibly();
    }
    assertTrue(process.waitFor(30, TimeUnit.SECONDS));
    awaitNoSessions(target);
  }

  /** The program that {@link #killPartWay} kills. */
  static final class KilledRun {
    private KilledRun() {}

    public static void main(String[] args) {
      run(
          new Database(args[0], args[1], args[2]),
          new Database(args[3], args[4], args[5]),
          args[6],
          () -> {
            System.out.println(READY);
            try {
              Thread.sleep(60_000);
            } catch (InterruptedException e) {
              Thread.currentThread().interrupt();
            }
          });
    }
  }

  /** PostgreSQL rolls back a dead client's transaction when it notices the lost connection. */
  private void awaitNoSessions(Database database) throws SQLException, InterruptedException {
    String sessions =
        "SELECT count(*) FROM pg_stat_activity WHERE datname = '" + database.name() + "'";
    for (int i = 0; i < 100; i++) {
      try (Connection conn = adminConnection();
          Statement stmt = conn.createStatement();
          ResultSet rs = stmt.executeQuery(sessions)) {
        rs.next();
        if (rs.getLong(1) == 0) {
          return;
        }
      }
      Thread.sleep(100);
    }
    throw new IllegalStateException("the killed run is still connected to " + database.name());
  }

  private void disconnect(Database database) throws SQLException {
    admin(
        "SELECT pg_terminate_backend(pid) FROM pg_stat_activity WHERE datname = '"
            + database.name()
            + "'");
  }

  private Database database(String sql) throws SQLException {
    databases++;
    String name = "interrupted" + databases;
    admin("CREATE DATABASE " + name);
    Database database =
        new Database(
            "jdbc:postgresql://" + pg.getHost() + ":" + pg.getFirstMappedPort() + "/" + name,
            pg.getUsername(),
            pg.getPassword());
    database.execute(sql);
    return database;
  }

  private Connection adminConnection() throws SQLException {
    return DriverManager.getConnection(pg.getJdbcUrl(), pg.getUsername(), pg.getPassword());
  }

  private void admin(String sql) throws SQLException {
    try (Connection conn = adminConnection();
        Statement stmt = conn.createStatement()) {
      stmt.execute(sql);
    }
  }

  private record Database(String url, String user, String password) implements DataSource {
    String name() {
      return url.substring(url.lastIndexOf('/') + 1);
    }

    Database as(String otherUser, String otherPassword) {
      return new Database(url, otherUser, otherPassword);
    }

    void execute(String sql) throws SQLException {
      try (Connection conn = getConnection();
          Statement stmt = conn.createStatement()) {
        stmt.execute(sql);
      }
    }

    long count(String from) throws SQLException {
      try (Connection conn = getConnection();
          Statement stmt = conn.createStatement();
          ResultSet rs = stmt.executeQuery("SELECT count(*) FROM " + from)) {
        rs.next();
        return rs.getLong(1);
      }
    }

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
