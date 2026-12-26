package org.identigon.incognito.core;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.UUID;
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
import org.junit.jupiter.api.Test;

/**
 * The whole pipeline over names that only work when quoted: mixed case, reserved words, a space, an
 * embedded double quote, and two columns that differ only in case. H2 folds an unquoted name to
 * upper case, the opposite of PostgreSQL. H2 in-memory, no Docker needed; {@code
 * AwkwardIdentifiersE2ETest} covers PostgreSQL.
 */
class AwkwardIdentifiersTest {

  private static final String DDL =
      """
      CREATE TABLE "Customer" (
          "Id"     BIGINT PRIMARY KEY,
          "Name"   VARCHAR(100) NOT NULL,
          "name"   VARCHAR(100) NOT NULL,
          "select" VARCHAR(10) NOT NULL,
          "period" DATE NOT NULL
      );
      CREATE TABLE "order" (
          "Id"    BIGINT PRIMARY KEY,
          "c"     BIGINT NOT NULL REFERENCES "Customer"("Id"),
          "table" VARCHAR(100) NOT NULL
      );
      CREATE TABLE "say ""hi"" now" (
          "Region" BIGINT,
          "No"     BIGINT,
          PRIMARY KEY ("Region", "No")
      );
      CREATE TABLE "Line Item" (
          "Id"        BIGINT PRIMARY KEY,
          "Region Id" BIGINT,
          "No"        BIGINT,
          FOREIGN KEY ("Region Id", "No") REFERENCES "say ""hi"" now"("Region", "No")
      );
      """;

  private static final String ROWS =
      """
      INSERT INTO "Customer" VALUES
          (10, 'ann@corp.test-source', 'low', 'A', DATE '2020-01-05'),
          (20, 'bob@corp.test-source', 'low', 'B', DATE '2020-01-20'),
          (30, 'cat@corp.test-source', 'high', 'A', DATE '2021-06-15');
      INSERT INTO "order" VALUES
          (1, 10, 'Alpha'), (2, 10, 'Bravo'), (3, 20, 'Charlie'), (4, 30, 'Delta');
      INSERT INTO "say ""hi"" now" VALUES (7, 1), (7, 2);
      INSERT INTO "Line Item" VALUES (1, 7, 2), (2, 7, 1), (3, NULL, NULL);
      """;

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
                        ColumnPolicy.builder("select")
                            .role(ColumnRole.SENSITIVE)
                            .distinguishing(false)
                            .build())
                    .column("period", ColumnRole.QUASI_ID, QuasiIdStrategy.JITTER_WITHIN_MONTH))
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

  @Test
  void loadsAndVerifiesEveryTable() throws SQLException {
    DataSource src = freshDb(DDL + ROWS);
    DataSource tgt = freshDb(DDL);

    PipelineResult result = pipeline(src, tgt).build().execute();

    String verification =
        result.report().stageResults().stream()
            .filter(r -> r.stageName().equals("VerificationStage"))
            .findFirst()
            .orElseThrow()
            .message();
    assertTrue(result.success(), verification);
    assertEquals("All verifications passed", verification);
    assertEquals(3, scalar(tgt, "SELECT COUNT(*) FROM \"Customer\""));
    assertEquals(4, scalar(tgt, "SELECT COUNT(*) FROM \"order\""));
    assertEquals(2, scalar(tgt, "SELECT COUNT(*) FROM \"say \"\"hi\"\" now\""));
    assertEquals(3, scalar(tgt, "SELECT COUNT(*) FROM \"Line Item\""));

    // Columns differing only in case keep their own values and their own policies.
    assertEquals(
        0, scalar(tgt, "SELECT COUNT(*) FROM \"Customer\" WHERE \"Name\" LIKE '%test-source'"));
    assertEquals(2, scalar(tgt, "SELECT COUNT(*) FROM \"Customer\" WHERE \"name\" = 'low'"));

    var finding =
        result.report().structuralFindings().stream()
            .filter(f -> f.childTable().equals("order"))
            .findFirst()
            .orElseThrow();
    assertEquals(3, finding.distinctParents(), "a key column named c is not mistaken for a count");
    assertEquals(2, finding.maxChildCount());
  }

  @Test
  void keysThatDifferOnlyInCaseAreReadSeparately() throws SQLException {
    // Read by label, "ID" returns whichever of the two comes first, so the child finds no parent.
    String ddl =
        """
        CREATE TABLE PARENT ("id" VARCHAR(10) NOT NULL, "ID" BIGINT PRIMARY KEY);
        CREATE TABLE CHILD (
            "pid" BIGINT NOT NULL,
            "Seq" BIGINT NOT NULL,
            "PID" BIGINT NOT NULL REFERENCES PARENT("ID"),
            "At"  DATE NOT NULL,
            PRIMARY KEY ("PID", "Seq")
        );
        """;
    DataSource src =
        freshDb(
            ddl
                + "INSERT INTO PARENT VALUES ('x', 500), ('y', 600);"
                + "INSERT INTO CHILD VALUES (9, 1, 500, DATE '2020-01-01'),"
                + " (9, 1, 600, DATE '2020-01-01');");
    DataSource tgt = freshDb(ddl);
    AnonymisationPolicy policy =
        AnonymisationPolicy.builder()
            .table(
                "PARENT",
                t ->
                    t.column("id", ColumnRole.PAYLOAD)
                        .column("ID", ColumnRole.PRIMARY_KEY, SurrogateStrategy.SEQUENTIAL_LONG))
            .table(
                "CHILD",
                t ->
                    t.column("pid", ColumnRole.PAYLOAD)
                        .column(
                            "Seq", ColumnRole.PRIMARY_KEY, SurrogateStrategy.PASSTHROUGH_SURROGATE)
                        .column(
                            ColumnPolicy.builder("PID")
                                .role(ColumnRole.FOREIGN_KEY)
                                .references("PARENT", "ID")
                                .build())
                        .column(
                            ColumnPolicy.builder("At")
                                .role(ColumnRole.QUASI_ID)
                                .quasiIdStrategy(QuasiIdStrategy.JITTER_DAYS)
                                .jitterDays(300)
                                .coherenceGroup("g")
                                .build()))
            .build();

    PipelineResult result =
        IncognitoPipeline.builder()
            .source(src)
            .target(tgt)
            .persistentSalt(
                "a fixed salt for this test".getBytes(java.nio.charset.StandardCharsets.UTF_8))
            .policy(policy)
            .stage(new SchemaDiscoveryStage())
            .stage(new TableTransformLoadStage())
            .build()
            .execute();

    assertTrue(result.success());
    // Each child's shift comes from its own composite key. Reading "pid" (9 in both rows) for
    // "PID" would give the two rows the same key, and so the same shifted date.
    assertEquals(2, scalar(tgt, "SELECT COUNT(DISTINCT \"At\") FROM CHILD"));
    assertEquals(2, scalar(tgt, "SELECT COUNT(DISTINCT \"PID\") FROM CHILD"));
  }

  @Test
  void selfReferenceIsResolvedInTheSecondPass() throws SQLException {
    // The generic dialect cannot switch off foreign-key checks, so the constraint is absent from
    // the target. The second-pass UPDATE is the same either way.
    String columns = "\"Id\" BIGINT PRIMARY KEY, \"group\" BIGINT";
    DataSource tgt =
        freshDb(
            "CREATE TABLE \"User\" ("
                + columns
                + "); INSERT INTO \"User\" VALUES (1, -1), (2, NULL);");
    var context =
        new DefaultPipelineContext(
            tgt, tgt, new InMemoryKeyTranslationStore(), null, null, null, null);
    context.keyStore().put("User", 300L, 2L);

    BulkDatabaseLoadStage.resolveDeferredCyclicFKs(
        context,
        java.util.List.of(
            new BulkDatabaseLoadStage.DeferredUpdate("User", "Id", 1L, "group", "User", 300L)));

    assertEquals(2, scalar(tgt, "SELECT \"group\" FROM \"User\" WHERE \"Id\" = 1"));
  }

  @Test
  void failedRunEmptiesEveryTable() throws SQLException {
    DataSource src = freshDb(DDL + ROWS);
    // "Line Item" loads after "say "hi" now" and rejects every row.
    DataSource tgt =
        freshDb(DDL + "ALTER TABLE \"Line Item\" ADD CONSTRAINT \"No Rows\" CHECK (\"Id\" < 0);");

    assertThrows(IncognitoException.class, () -> pipeline(src, tgt).build().execute());

    for (String table :
        new String[] {"\"Customer\"", "\"order\"", "\"say \"\"hi\"\" now\"", "\"Line Item\""}) {
      assertEquals(0, scalar(tgt, "SELECT COUNT(*) FROM " + table), table);
    }
  }

  @Test
  void populatedTargetIsRefused() throws SQLException {
    DataSource src = freshDb(DDL + ROWS);
    DataSource tgt = freshDb(DDL + "INSERT INTO \"say \"\"hi\"\" now\" VALUES (1, 1);");

    IncognitoException ex =
        assertThrows(IncognitoException.class, () -> pipeline(src, tgt).build().execute());

    assertTrue(ex.getMessage().contains("'say \"hi\" now' has 1 row(s)"), ex.getMessage());
    assertEquals(1, scalar(tgt, "SELECT COUNT(*) FROM \"say \"\"hi\"\" now\""));
  }

  @Test
  void underscoreInTableNameIsNotAWildcard() throws SQLException {
    DataSource ds =
        freshDb("CREATE TABLE \"user_role\" (\"a\" INT); CREATE TABLE \"userXrole\" (\"b\" INT);");

    var tables = new org.identigon.incognito.engine.SchemaInspector().inspect(ds);

    for (var table : tables) {
      assertEquals(
          java.util.List.of(table.tableName().equals("user_role") ? "a" : "b"), table.columns());
    }
    assertEquals(2, tables.size());
  }

  private static IncognitoPipeline.Builder pipeline(DataSource src, DataSource tgt) {
    return IncognitoPipeline.builder()
        .source(src)
        .target(tgt)
        .ephemeralSalt()
        .policy(policy())
        .stage(new SchemaDiscoveryStage())
        .stage(new NonEmptyTargetGuardStage())
        .stage(new TableTransformLoadStage())
        .stage(new VerificationStage());
  }

  private static long scalar(DataSource ds, String sql) throws SQLException {
    try (Connection conn = ds.getConnection();
        Statement stmt = conn.createStatement();
        ResultSet rs = stmt.executeQuery(sql)) {
      rs.next();
      return rs.getLong(1);
    }
  }

  private static DataSource freshDb(String sql) throws SQLException {
    String url = "jdbc:h2:mem:" + UUID.randomUUID() + ";DB_CLOSE_DELAY=-1";
    try (Connection conn = DriverManager.getConnection(url, "sa", "");
        Statement stmt = conn.createStatement()) {
      stmt.execute(sql);
    }
    org.h2.jdbcx.JdbcDataSource ds = new org.h2.jdbcx.JdbcDataSource();
    ds.setURL(url);
    ds.setUser("sa");
    ds.setPassword("");
    return ds;
  }
}
