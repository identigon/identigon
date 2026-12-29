package org.identigon.incognito.core;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.Set;
import java.util.TreeSet;
import java.util.UUID;
import javax.sql.DataSource;
import org.identigon.incognito.api.ColumnRole;
import org.identigon.incognito.api.CompositeKey;
import org.identigon.incognito.api.IncognitoPipeline;
import org.identigon.incognito.api.KeyTranslationStore;
import org.identigon.incognito.api.PipelineStage;
import org.identigon.incognito.api.SurrogateStrategy;
import org.identigon.incognito.policy.AnonymisationPolicy;
import org.identigon.incognito.policy.ColumnPolicy;
import org.junit.jupiter.api.Test;

/**
 * Which tables' keys a run puts in the key store (SPEC Appendix C). H2 in-memory, no Docker needed.
 */
class KeysHeldInMemoryTest {

  /** {@code note.author_id} is a foreign key in the policy only, as in a database without one. */
  private static final String DDL =
      """
      CREATE TABLE "author" ("id" BIGINT PRIMARY KEY);
      CREATE TABLE "note" ("id" BIGINT PRIMARY KEY, "author_id" BIGINT NOT NULL);
      CREATE TABLE "orders" ("id" BIGINT PRIMARY KEY);
      CREATE TABLE "line" (
          "order_id" BIGINT NOT NULL REFERENCES "orders" ("id"),
          "line_no" INT NOT NULL,
          PRIMARY KEY ("order_id", "line_no"));
      CREATE TABLE "parcel" (
          "id" BIGINT PRIMARY KEY,
          "order_id" BIGINT NOT NULL,
          "line_no" INT NOT NULL,
          FOREIGN KEY ("order_id", "line_no") REFERENCES "line" ("order_id", "line_no"));
      CREATE TABLE "tag" ("a" INT NOT NULL, "b" INT NOT NULL, PRIMARY KEY ("a", "b"));
      """;

  private static final String ROWS =
      """
      INSERT INTO "author" VALUES (100);
      INSERT INTO "note" VALUES (200, 100);
      INSERT INTO "orders" VALUES (300);
      INSERT INTO "line" VALUES (300, 1);
      INSERT INTO "parcel" VALUES (400, 300, 1);
      INSERT INTO "tag" VALUES (5, 6);
      """;

  @Test
  void theRunsOwnStoreHoldsOnlyKeysAForeignKeyRefersTo() throws SQLException {
    assertEquals(Set.of("author", "line", "orders"), tablesWithKeysHeld(null));
  }

  @Test
  void aSuppliedStoreIsGivenEveryKey() throws SQLException {
    assertEquals(
        Set.of("author", "line", "note", "orders", "parcel", "tag"),
        tablesWithKeysHeld(new InMemoryKeyTranslationStore()));
  }

  private static Set<String> tablesWithKeysHeld(KeyTranslationStore supplied) throws SQLException {
    DataSource source = freshDb(DDL + ROWS);
    DataSource target = freshDb(DDL);
    Set<String> held = new TreeSet<>();
    PipelineStage lookAtStore =
        context -> {
          KeyTranslationStore store = context.keyStore();
          addIfHeld(held, store, "author", 100L);
          addIfHeld(held, store, "note", 200L);
          addIfHeld(held, store, "orders", 300L);
          addIfHeld(held, store, "line", new CompositeKey(300L, 1));
          addIfHeld(held, store, "parcel", 400L);
          addIfHeld(held, store, "tag", new CompositeKey(5, 6));
          return new PipelineStage.StageResult("LookAtStore", true, held.size(), "looked");
        };

    IncognitoPipeline.Builder builder =
        IncognitoPipeline.builder()
            .source(source)
            .target(target)
            .policy(policy())
            .stage(new SchemaDiscoveryStage())
            .stage(new TableTransformLoadStage())
            .stage(lookAtStore)
            .stage(new VerificationStage());
    if (supplied != null) {
      builder.keyStore(supplied);
    }
    assertTrue(builder.build().execute().success());

    // Every reference was rewritten to its parent's new key, whichever keys were held.
    assertEquals(
        1,
        count(
            target,
            "SELECT COUNT(*) FROM \"note\" n JOIN \"author\" a ON a.\"id\" = n.\"author_id\""));
    assertEquals(
        1,
        count(
            target,
            "SELECT COUNT(*) FROM \"parcel\" p JOIN \"line\" l ON l.\"order_id\" = p.\"order_id\""
                + " JOIN \"orders\" o ON o.\"id\" = l.\"order_id\" WHERE o.\"id\" <> 300"));
    return held;
  }

  private static void addIfHeld(
      Set<String> held, KeyTranslationStore store, String table, Object key) {
    if (store.contains(table, key)) {
      held.add(table);
    }
  }

  private static AnonymisationPolicy policy() {
    return AnonymisationPolicy.builder()
        .table(
            "author",
            t -> t.column("id", ColumnRole.PRIMARY_KEY, SurrogateStrategy.SEQUENTIAL_LONG))
        .table(
            "note",
            t ->
                t.column("id", ColumnRole.PRIMARY_KEY, SurrogateStrategy.SEQUENTIAL_LONG)
                    .column(foreignKey("author_id", "author", "id")))
        .table(
            "orders",
            t -> t.column("id", ColumnRole.PRIMARY_KEY, SurrogateStrategy.SEQUENTIAL_LONG))
        .table(
            "line",
            t ->
                t.column(foreignKey("order_id", "orders", "id"))
                    .column("line_no", ColumnRole.PAYLOAD))
        .table(
            "parcel",
            t ->
                t.column("id", ColumnRole.PRIMARY_KEY, SurrogateStrategy.SEQUENTIAL_LONG)
                    .column(foreignKey("order_id", "line", "order_id"))
                    .column(foreignKey("line_no", "line", "line_no")))
        .table("tag", t -> t.column("a", ColumnRole.PAYLOAD).column("b", ColumnRole.PAYLOAD))
        .build();
  }

  private static ColumnPolicy foreignKey(String column, String table, String parentColumn) {
    return ColumnPolicy.builder(column)
        .role(ColumnRole.FOREIGN_KEY)
        .references(table, parentColumn)
        .build();
  }

  private static long count(DataSource ds, String sql) throws SQLException {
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
