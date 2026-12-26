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
import java.util.List;
import javax.sql.DataSource;
import org.identigon.incognito.api.ColumnRole;
import org.identigon.incognito.api.DirectIdStrategy;
import org.identigon.incognito.api.IncognitoException;
import org.identigon.incognito.api.IncognitoPipeline;
import org.identigon.incognito.api.PipelineResult;
import org.identigon.incognito.api.QuasiIdStrategy;
import org.identigon.incognito.api.StructuralUniquenessMode;
import org.identigon.incognito.api.SurrogateStrategy;
import org.identigon.incognito.policy.AnonymisationPolicy;
import org.identigon.incognito.policy.ColumnPolicy;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.testcontainers.postgresql.PostgreSQLContainer;

/**
 * The whole pipeline over names that PostgreSQL only accepts quoted: mixed case, reserved words,
 * spaces, an embedded double quote, an apostrophe, and columns that differ only in case. Runs as a
 * superuser, who can switch off foreign-key checks, and as a plain table owner, for whom the cyclic
 * foreign keys are dropped and recreated (SPEC §9). Requires Docker; skips gracefully otherwise.
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class AwkwardIdentifiersE2ETest {

  /** Who the target connection logs in as. */
  enum TargetUser {
    SUPERUSER("test"),
    TABLE_OWNER("owner_role");

    private final String login;

    TargetUser(String login) {
      this.login = login;
    }
  }

  private static final String DDL =
      """
      CREATE TABLE "Customer" (
          "Id"       BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
          "Name"     VARCHAR(100) NOT NULL,
          name       VARCHAR(100) NOT NULL,
          "it's"     VARCHAR(20) NOT NULL,
          "select"   VARCHAR(20) NOT NULL,
          period     DATE NOT NULL,
          "Referrer" BIGINT REFERENCES "Customer"("Id")
      );
      CREATE TABLE "order" (
          "Id"    BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
          c       BIGINT NOT NULL REFERENCES "Customer"("Id"),
          "table" VARCHAR(100) NOT NULL
      );
      CREATE TABLE "say ""hi"" now" (
          "Region" BIGINT,
          "No"     BIGINT,
          PRIMARY KEY ("Region", "No")
      );
      CREATE TABLE "Line Item" (
          "Id"        BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
          "Region Id" BIGINT,
          "No"        BIGINT,
          FOREIGN KEY ("Region Id", "No") REFERENCES "say ""hi"" now"("Region", "No")
      );
      CREATE FUNCTION "Do Nothing"() RETURNS trigger LANGUAGE plpgsql AS 'BEGIN RETURN NEW; END';
      CREATE TRIGGER "On Insert" BEFORE INSERT ON "order"
          FOR EACH ROW EXECUTE FUNCTION "Do Nothing"();
      """;

  /**
   * 100 customers, each but the first referred by the first. Every {@code "it's"} value is
   * different, but the statistics are told there are three, so only a run that reads pg_stats
   * reports no misdeclaration. The first customer has five extra orders.
   */
  private static final String ROWS =
      """
      INSERT INTO "Customer" ("Name", name, "it's", "select", period, "Referrer")
          SELECT 'user' || i || '@corp.invalid-source', 'plain ' || i, 'v' || i, 'same',
              DATE '2020-01-01' + i, CASE WHEN i > 1 THEN 1 END
          FROM generate_series(1, 100) AS i;
      INSERT INTO "order" (c, "table")
          SELECT i, 'Label ' || i FROM generate_series(1, 100) AS i;
      INSERT INTO "order" (c, "table") SELECT 1, 'Extra ' || i FROM generate_series(1, 5) AS i;
      INSERT INTO "say ""hi"" now" VALUES (7, 1), (7, 2);
      INSERT INTO "Line Item" ("Region Id", "No") VALUES (7, 2), (7, 1), (NULL, NULL);
      ALTER TABLE "Customer" ALTER COLUMN "it's" SET (n_distinct = 3);
      ANALYZE "Customer";
      """;

  private static final List<String> TABLES =
      List.of("\"Customer\"", "\"order\"", "\"say \"\"hi\"\" now\"", "\"Line Item\"");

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
            .withDatabaseName("awkward")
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
  @EnumSource
  void loadsAndVerifiesEveryTable(TargetUser user) throws SQLException {
    DataSource src = database("ok_src_" + user.login, TargetUser.SUPERUSER, DDL + ROWS);
    DataSource tgt = database("ok_tgt_" + user.login, user, DDL);

    PipelineResult result = pipeline(src, tgt).build().execute();

    assertTrue(result.success(), verificationMessage(result));
    assertEquals("All verifications passed", verificationMessage(result));
    for (String table : TABLES) {
      assertEquals(
          scalar(src, "SELECT COUNT(*) FROM " + table),
          scalar(tgt, "SELECT COUNT(*) FROM " + table),
          table);
    }

    // Columns differing only in case keep their own values and their own policies.
    assertEquals(
        0, scalar(tgt, "SELECT COUNT(*) FROM \"Customer\" WHERE \"Name\" LIKE '%invalid-source'"));
    assertEquals(100, scalar(tgt, "SELECT COUNT(*) FROM \"Customer\" WHERE name LIKE 'plain %'"));

    // The second-pass UPDATE pointed all 99 referred customers at the one referrer.
    assertEquals(
        99,
        scalar(
            tgt,
            "SELECT COUNT(*) FROM \"Customer\" a JOIN \"Customer\" b ON b.\"Id\" = a.\"Referrer\""
                + " WHERE b.name = 'plain 1'"));

    var finding =
        result.report().structuralFindings().stream()
            .filter(f -> f.childTable().equals("order"))
            .findFirst()
            .orElseThrow();
    assertEquals(100, finding.distinctParents());
    assertEquals(6, finding.maxChildCount());

    assertSchemaIntact(tgt);
    execute(
        tgt,
        "INSERT INTO \"Customer\" (\"Name\", name, \"it's\", \"select\", period)"
            + " VALUES ('n', 'n', 'n', 'n', DATE '2020-01-01')");
    assertEquals(101, scalar(tgt, "SELECT MAX(\"Id\") FROM \"Customer\""), "sequence resynced");
  }

  @ParameterizedTest
  @EnumSource
  void failedRunEmptiesEveryTable(TargetUser user) throws SQLException {
    DataSource src = database("fail_src_" + user.login, TargetUser.SUPERUSER, DDL + ROWS);
    DataSource tgt =
        database(
            "fail_tgt_" + user.login,
            user,
            DDL + "ALTER TABLE \"Line Item\" ADD CONSTRAINT \"No Rows\" CHECK (\"Id\" < 0);");

    assertThrows(IncognitoException.class, () -> pipeline(src, tgt).build().execute());

    for (String table : TABLES) {
      assertEquals(0, scalar(tgt, "SELECT COUNT(*) FROM " + table), table);
    }
    assertSchemaIntact(tgt);
  }

  @Test
  void populatedTargetIsRefused() throws SQLException {
    DataSource src = database("full_src", TargetUser.SUPERUSER, DDL + ROWS);
    DataSource tgt =
        database(
            "full_tgt",
            TargetUser.SUPERUSER,
            DDL + "INSERT INTO \"say \"\"hi\"\" now\" VALUES (1, 1);");

    IncognitoException ex =
        assertThrows(IncognitoException.class, () -> pipeline(src, tgt).build().execute());

    assertTrue(ex.getMessage().contains("'say \"hi\" now' has 1 row(s)"), ex.getMessage());
    assertEquals(1, scalar(tgt, "SELECT COUNT(*) FROM \"say \"\"hi\"\" now\""));
  }

  @Test
  void statisticsFromAnotherSchemaAreIgnored() throws SQLException {
    // Only the other schema's table has statistics, and they claim few distinct values.
    String ddl =
        "CREATE TABLE \"Note\" (\"Id\" BIGINT PRIMARY KEY, \"Text\" VARCHAR(20) NOT NULL);";
    DataSource src =
        database(
            "stats_src",
            TargetUser.SUPERUSER,
            ddl
                + """
                ALTER TABLE "Note" SET (autovacuum_enabled = false);
                INSERT INTO "Note" SELECT i, 'text ' || i FROM generate_series(1, 100) AS i;
                CREATE SCHEMA other;
                CREATE TABLE other."Note" AS SELECT i AS "Id", 'same' AS "Text"
                    FROM generate_series(1, 100) AS i;
                ANALYZE other."Note";
                """);
    DataSource tgt = database("stats_tgt", TargetUser.SUPERUSER, ddl);
    AnonymisationPolicy policy =
        AnonymisationPolicy.builder()
            .table(
                "Note",
                t ->
                    t.column("Id", ColumnRole.PRIMARY_KEY, SurrogateStrategy.SEQUENTIAL_LONG)
                        .column(
                            ColumnPolicy.builder("Text")
                                .role(ColumnRole.SENSITIVE)
                                .distinguishing(false)
                                .build()))
            .build();

    PipelineResult result =
        IncognitoPipeline.builder()
            .source(src)
            .target(tgt)
            .ephemeralSalt()
            .policy(policy)
            .build()
            .execute();

    assertFalse(result.report().lintFindings().isEmpty(), verificationMessage(result));
  }

  // --- helpers ---

  private static void assertSchemaIntact(DataSource tgt) throws SQLException {
    assertEquals(
        3, scalar(tgt, "SELECT COUNT(*) FROM pg_constraint WHERE contype = 'f'"), "foreign keys");
    assertEquals(
        1,
        scalar(
            tgt, "SELECT COUNT(*) FROM pg_trigger WHERE tgname = 'On Insert' AND tgenabled = 'O'"),
        "trigger enabled");
  }

  private static String verificationMessage(PipelineResult result) {
    return result.report().stageResults().stream()
        .filter(r -> r.stageName().equals("VerificationStage"))
        .findFirst()
        .orElseThrow()
        .message();
  }

  private static IncognitoPipeline.Builder pipeline(DataSource src, DataSource tgt) {
    return IncognitoPipeline.builder().source(src).target(tgt).ephemeralSalt().policy(policy());
  }

  private static AnonymisationPolicy policy() {
    return AnonymisationPolicy.builder()
        .structuralUniqueness(StructuralUniquenessMode.REPORT)
        .table(
            "Customer",
            t ->
                t.column("Id", ColumnRole.PRIMARY_KEY, SurrogateStrategy.SEQUENTIAL_LONG)
                    .column("Name", ColumnRole.DIRECT_ID, DirectIdStrategy.ALTEREGO_EMAIL)
                    .column("name", ColumnRole.PAYLOAD)
                    .column(
                        ColumnPolicy.builder("it's")
                            .role(ColumnRole.SENSITIVE)
                            .distinguishing(false)
                            .build())
                    .column("select", ColumnRole.PAYLOAD)
                    .column("period", ColumnRole.QUASI_ID, QuasiIdStrategy.JITTER_WITHIN_MONTH)
                    .column(
                        ColumnPolicy.builder("Referrer")
                            .role(ColumnRole.FOREIGN_KEY)
                            .references("Customer", "Id")
                            .build()))
        .table(
            "order",
            t ->
                t.column("Id", ColumnRole.PRIMARY_KEY, SurrogateStrategy.SEQUENTIAL_LONG)
                    .column(
                        ColumnPolicy.builder("c")
                            .role(ColumnRole.FOREIGN_KEY)
                            .references("Customer", "Id")
                            .build())
                    .column("table", ColumnRole.DIRECT_ID, DirectIdStrategy.ALTEREGO_GENERIC))
        .table(
            "say \"hi\" now",
            t ->
                t.column("Region", ColumnRole.PRIMARY_KEY, SurrogateStrategy.SEQUENTIAL_LONG)
                    .column("No", ColumnRole.PRIMARY_KEY, SurrogateStrategy.SEQUENTIAL_LONG))
        .table(
            "Line Item",
            t ->
                t.column("Id", ColumnRole.PRIMARY_KEY, SurrogateStrategy.SEQUENTIAL_LONG)
                    .column(
                        ColumnPolicy.builder("Region Id")
                            .role(ColumnRole.FOREIGN_KEY)
                            .references("say \"hi\" now", "Region")
                            .build())
                    .column(
                        ColumnPolicy.builder("No")
                            .role(ColumnRole.FOREIGN_KEY)
                            .references("say \"hi\" now", "No")
                            .build()))
        .build();
  }

  /** Creates a database owned by {@code user} and runs {@code sql} in it as that user. */
  private DataSource database(String name, TargetUser user, String sql) throws SQLException {
    execute(
        new SimpleDataSource(jdbcBase + "postgres", "test"),
        "CREATE DATABASE " + name + " OWNER " + user.login);
    DataSource ds = new SimpleDataSource(jdbcBase + name, user.login);
    execute(ds, sql);
    return ds;
  }

  private static void execute(DataSource ds, String sql) throws SQLException {
    try (Connection conn = ds.getConnection();
        Statement stmt = conn.createStatement()) {
      stmt.execute(sql);
    }
  }

  private static long scalar(DataSource ds, String sql) throws SQLException {
    try (Connection conn = ds.getConnection();
        Statement stmt = conn.createStatement();
        ResultSet rs = stmt.executeQuery(sql)) {
      rs.next();
      return rs.getLong(1);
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
