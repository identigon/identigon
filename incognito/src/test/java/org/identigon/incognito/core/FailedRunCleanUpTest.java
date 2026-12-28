package org.identigon.incognito.core;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;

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
import org.identigon.incognito.api.SurrogateStrategy;
import org.identigon.incognito.policy.AnonymisationPolicy;
import org.identigon.incognito.policy.ColumnPolicy;
import org.junit.jupiter.api.Test;

/** What a run that fails while loading leaves in the target. H2 in-memory, no Docker needed. */
class FailedRunCleanUpTest {

  private static final String DDL =
      """
      CREATE TABLE "loaded" ("id" INT PRIMARY KEY);
      CREATE TABLE "failing" (
          "id" INT PRIMARY KEY,
          "loaded_id" INT REFERENCES "loaded"("id"),
          "note" VARCHAR(4) NOT NULL);
      CREATE TABLE "not_in_policy" ("id" INT PRIMARY KEY);
      """;

  @Test
  void emptiesTheTablesItLoadedAndNoOthers() throws SQLException {
    DataSource source =
        freshDb(
            DDL
                + "INSERT INTO \"loaded\" VALUES (1), (2);"
                + "INSERT INTO \"failing\" VALUES (1, 1, 'text');");
    DataSource target = freshDb(DDL + "INSERT INTO \"not_in_policy\" VALUES (7), (8), (9);");
    AnonymisationPolicy policy =
        AnonymisationPolicy.builder()
            .table(
                "loaded",
                t -> t.column("id", ColumnRole.PRIMARY_KEY, SurrogateStrategy.SEQUENTIAL_LONG))
            .table(
                "failing",
                t ->
                    t.column("id", ColumnRole.PRIMARY_KEY, SurrogateStrategy.SEQUENTIAL_LONG)
                        .column(
                            ColumnPolicy.builder("loaded_id")
                                .role(ColumnRole.FOREIGN_KEY)
                                .references("loaded", "id")
                                .build())
                        // No email address fits four characters, so this fails once "loaded" is
                        // already filled.
                        .column("note", ColumnRole.DIRECT_ID, DirectIdStrategy.ALTEREGO_EMAIL))
            .build();
    IncognitoPipeline pipeline =
        IncognitoPipeline.builder().source(source).target(target).policy(policy).build();

    IncognitoException failure = assertThrows(IncognitoException.class, pipeline::execute);
    assertFalse(
        failure instanceof IncognitoException.ConfigException,
        "must fail while loading, not before it: " + failure.getMessage());

    assertEquals(0, count(target, "loaded"));
    assertEquals(0, count(target, "failing"));
    assertEquals(3, count(target, "not_in_policy"));
  }

  private static long count(DataSource ds, String table) throws SQLException {
    try (Connection conn = ds.getConnection();
        Statement stmt = conn.createStatement();
        ResultSet rs = stmt.executeQuery("SELECT COUNT(*) FROM \"" + table + "\"")) {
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
