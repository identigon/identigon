package org.identigon.incognito.core;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.function.Consumer;
import javax.sql.DataSource;
import org.identigon.incognito.api.ColumnRole;
import org.identigon.incognito.api.DirectIdStrategy;
import org.identigon.incognito.api.IncognitoException;
import org.identigon.incognito.api.IncognitoPipeline;
import org.identigon.incognito.api.RedactionStrategy;
import org.identigon.incognito.api.SurrogateStrategy;
import org.identigon.incognito.engine.SchemaInspector;
import org.identigon.incognito.policy.AnonymisationPolicy;
import org.identigon.incognito.policy.ColumnPolicy;
import org.junit.jupiter.api.Test;

/**
 * Choosing one schema of several: discovery, foreign keys that leave the schema, and loading. H2
 * in-memory, no Docker needed; {@code MultipleSchemasE2ETest} covers PostgreSQL.
 */
class MultipleSchemasTest {

  @Test
  void discoversOnlyTheRequestedSchemaAndNamesTheRest() throws SQLException {
    // "_" is a wildcard in JDBC metadata patterns, so "my_app" also matches "myXapp".
    DataSource ds =
        freshDb(
            """
            CREATE SCHEMA "my_app";
            CREATE SCHEMA "myXapp";
            CREATE TABLE "my_app"."t" ("a" INT);
            CREATE TABLE "myXapp"."t" ("b" INT);
            CREATE TABLE "elsewhere" ("c" INT);
            """);

    SchemaInspector.Discovery discovery = new SchemaInspector().discover(ds, "my_app");

    assertEquals("my_app", discovery.schema());
    assertEquals(1, discovery.tables().size());
    assertEquals(List.of("a"), discovery.tables().getFirst().columns());
    assertEquals(
        Map.of("PUBLIC", List.of("elsewhere"), "myXapp", List.of("t")),
        discovery.tablesInOtherSchemas());
    assertEquals("PUBLIC (elsewhere), myXapp (t)", discovery.otherTables().orElseThrow());
  }

  @Test
  void aSchemaThatDoesNotExistIsRefused() throws SQLException {
    DataSource ds = freshDb("CREATE SCHEMA \"app\";");

    IncognitoException ex =
        assertThrows(IncognitoException.class, () -> new SchemaInspector().discover(ds, "App"));

    assertEquals(
        "There is no schema 'App' in the source database. It has: PUBLIC, app. Upper and lower"
            + " case must match.",
        ex.getMessage());
  }

  @Test
  void foreignKeyToAnotherSchemaIsNotTakenForALocalTable() throws SQLException {
    var table = siteTable();

    assertTrue(table.foreignKeys().isEmpty());
    assertTrue(table.foreignKeyConstraints().isEmpty());
    var fk = table.foreignKeyToOtherSchema("country").orElseThrow();
    assertEquals("ref", fk.parentSchema());
    assertEquals("country", fk.constraint().parentTable());
  }

  @Test
  void newValueInAForeignKeyToAnotherSchemaIsRefused() throws SQLException {
    var table = siteTable();
    List<Consumer<ColumnPolicy.Builder>> refused =
        List.of(
            c -> c.role(ColumnRole.FOREIGN_KEY).references("country", "id"),
            c -> c.role(ColumnRole.PRIMARY_KEY),
            c -> c.role(ColumnRole.DIRECT_ID).directIdStrategy(DirectIdStrategy.ALTEREGO_GENERIC),
            c ->
                c.role(ColumnRole.SENSITIVE)
                    .distinguishing(true)
                    .redactionStrategy(RedactionStrategy.CONSTANT));

    for (var column : refused) {
      IncognitoException ex =
          assertThrows(
              IncognitoException.class,
              () -> new SchemaDiscoveryStage().validate(List.of(table), sitePolicy(column)));
      assertTrue(
          ex.getMessage()
              .contains(
                  "'country' in table 'site' is a foreign key to table 'country' in another"
                      + " schema, 'ref'"),
          ex.getMessage());
    }
  }

  @Test
  void realOrEmptyValueInAForeignKeyToAnotherSchemaIsAllowed() throws SQLException {
    var table = siteTable();
    List<Consumer<ColumnPolicy.Builder>> allowed =
        List.of(
            c -> c.role(ColumnRole.PAYLOAD),
            c -> c.role(ColumnRole.SENSITIVE).distinguishing(false),
            c ->
                c.role(ColumnRole.PRIMARY_KEY)
                    .surrogateStrategy(SurrogateStrategy.PASSTHROUGH_SURROGATE),
            c ->
                c.role(ColumnRole.SENSITIVE)
                    .distinguishing(true)
                    .redactionStrategy(RedactionStrategy.CLEAR));

    for (var column : allowed) {
      assertDoesNotThrow(
          () -> new SchemaDiscoveryStage().validate(List.of(table), sitePolicy(column)));
    }
  }

  @Test
  void loadsTheNamedSchemaNotTheCurrentOne() throws SQLException {
    String ddl =
        "CREATE SCHEMA \"app\"; CREATE TABLE \"app\".\"t\" (\"id\" INT PRIMARY KEY);"
            + "CREATE TABLE \"t\" (\"id\" INT PRIMARY KEY); INSERT INTO \"t\" VALUES (99);";
    DataSource src = freshDb(ddl + "INSERT INTO \"app\".\"t\" VALUES (1), (2);");
    DataSource tgt = freshDb(ddl);
    AnonymisationPolicy policy =
        AnonymisationPolicy.builder()
            .schema("app")
            .table(
                "t", t -> t.column("id", ColumnRole.PRIMARY_KEY, SurrogateStrategy.SEQUENTIAL_LONG))
            .build();

    assertTrue(
        IncognitoPipeline.builder()
            .source(src)
            .target(tgt)
            .policy(policy)
            .build()
            .execute()
            .success());

    assertEquals(2, count(tgt, "\"app\".\"t\""));
    assertEquals(1, count(tgt, "\"t\""));
  }

  private static SchemaInspector.TableMetadata siteTable() throws SQLException {
    DataSource ds =
        freshDb(
            """
            CREATE SCHEMA "app";
            CREATE SCHEMA "ref";
            CREATE TABLE "ref"."country" ("id" BIGINT PRIMARY KEY);
            CREATE TABLE "app"."country" ("id" BIGINT PRIMARY KEY);
            CREATE TABLE "app"."site" ("country" BIGINT REFERENCES "ref"."country"("id"));
            """);
    return new SchemaInspector()
        .discover(ds, "app").tables().stream()
            .filter(t -> t.tableName().equals("site"))
            .findFirst()
            .orElseThrow();
  }

  private static AnonymisationPolicy sitePolicy(Consumer<ColumnPolicy.Builder> column) {
    ColumnPolicy.Builder builder = ColumnPolicy.builder("country");
    column.accept(builder);
    return AnonymisationPolicy.builder().table("site", t -> t.column(builder.build())).build();
  }

  private static long count(DataSource ds, String table) throws SQLException {
    try (Connection conn = ds.getConnection();
        Statement stmt = conn.createStatement();
        ResultSet rs = stmt.executeQuery("SELECT COUNT(*) FROM " + table)) {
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
