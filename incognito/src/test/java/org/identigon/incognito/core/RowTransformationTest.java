package org.identigon.incognito.core;

import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.OffsetDateTime;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import javax.sql.DataSource;
import org.identigon.incognito.api.ColumnRole;
import org.identigon.incognito.api.DirectIdStrategy;
import org.identigon.incognito.api.IncognitoException;
import org.identigon.incognito.api.IncognitoPipeline;
import org.identigon.incognito.api.QuasiIdStrategy;
import org.identigon.incognito.api.RedactionStrategy;
import org.identigon.incognito.api.SurrogateStrategy;
import org.identigon.incognito.policy.AnonymisationPolicy;
import org.identigon.incognito.policy.ColumnPolicy;
import org.junit.jupiter.api.Test;

/**
 * How {@link TableTransformLoadStage} transforms nulls, references that cannot be followed, and
 * linked timestamps. H2 in-memory, no Docker needed.
 */
class RowTransformationTest {

  private static final String LINES_AND_PARCELS =
      """
      CREATE TABLE "line" (
          "order_no" INT NOT NULL,
          "line_no" INT NOT NULL,
          PRIMARY KEY ("order_no", "line_no"));
      CREATE TABLE "parcel" (
          "id" BIGINT PRIMARY KEY,
          "order_no" INT,
          "line_no" INT,
          FOREIGN KEY ("order_no", "line_no") REFERENCES "line" ("order_no", "line_no"));
      """;

  @Test
  void aForeignKeyOfSeveralColumnsWithoutItsParentRowEndsTheRun() throws SQLException {
    DataSource source =
        freshDb(
            LINES_AND_PARCELS
                + """
                SET REFERENTIAL_INTEGRITY FALSE;
                INSERT INTO "line" VALUES (300, 1);
                INSERT INTO "parcel" VALUES (1, 300, 2);
                """);
    DataSource target = freshDb(LINES_AND_PARCELS);

    IncognitoException e =
        assertThrows(
            IncognitoException.ConstraintException.class,
            () -> load(source, target, linesAndParcels()));

    assertEquals(
        "No key translation for a value of composite FOREIGN_KEY [order_no, line_no] in table"
            + " 'parcel': no row with that key was loaded into referenced table 'line'",
        e.getMessage());
  }

  /** The database does not check such a key either, so it refers to nothing. */
  @Test
  void aForeignKeyOfSeveralColumnsWithANullIsKept() throws SQLException {
    DataSource source =
        freshDb(
            LINES_AND_PARCELS
                + """
                INSERT INTO "line" VALUES (300, 1);
                INSERT INTO "parcel" VALUES (1, NULL, 7);
                """);
    DataSource target = freshDb(LINES_AND_PARCELS);

    load(source, target, linesAndParcels());

    Map<String, Object> parcel = row(target, "parcel", 1);
    assertNull(parcel.get("order_no"));
    assertEquals(7, parcel.get("line_no"));
  }

  @Test
  void linkedTimestampsMoveByTheSameWholeDays() throws SQLException {
    String ddl =
        """
        CREATE TABLE "stay" ("id" BIGINT PRIMARY KEY, "arrived" TIMESTAMP, "left" TIMESTAMP);
        """;
    DataSource source =
        freshDb(
            ddl
                + """
                INSERT INTO "stay"
                    SELECT X, TIMESTAMP '2024-06-15 10:30:00', TIMESTAMP '2024-06-16 22:30:00'
                    FROM SYSTEM_RANGE(1, 20);
                """);
    DataSource target = freshDb(ddl);

    load(
        source,
        target,
        AnonymisationPolicy.builder()
            .table("stay", t -> t.column(id()).column(linked("arrived")).column(linked("left")))
            .build());

    String shift = "DATEDIFF('DAY', TIMESTAMP '2024-06-15 10:30:00', \"arrived\")";
    assertEquals(
        20,
        count(
            target,
            "\"stay\" WHERE DATEDIFF('MINUTE', \"arrived\", \"left\") = 2160"
                + " AND CAST(\"arrived\" AS TIME) = TIME '10:30:00' AND ABS("
                + shift
                + ") <= 14"));
    assertTrue(count(target, "\"stay\" WHERE " + shift + " <> 0") > 0, "no date moved");
  }

  /** H2 returns these as {@code OffsetDateTime}, unlike PostgreSQL's driver. */
  @Test
  void timestampsWithATimeZoneMoveAndKeepTheirTimeAndOffset() throws SQLException {
    List<String> columns =
        List.of("within_month", "within_year", "by_days", "linked", "synthesised");
    String ddl =
        "CREATE TABLE \"event\" (\"id\" BIGINT PRIMARY KEY, \""
            + String.join("\" TIMESTAMP WITH TIME ZONE, \"", columns)
            + "\" TIMESTAMP WITH TIME ZONE);";
    String value = "DATEADD('DAY', X, TIMESTAMP WITH TIME ZONE '2024-06-01 10:30:00+05:00')";
    DataSource source =
        freshDb(
            ddl
                + "INSERT INTO \"event\" SELECT X, "
                + String.join(", ", Collections.nCopies(columns.size(), value))
                + " FROM SYSTEM_RANGE(1, 20);");
    DataSource target = freshDb(ddl);

    load(
        source,
        target,
        AnonymisationPolicy.builder()
            .table(
                "event",
                t ->
                    t.column(id())
                        .column(
                            "within_month",
                            ColumnRole.QUASI_ID,
                            QuasiIdStrategy.JITTER_WITHIN_MONTH)
                        .column(
                            "within_year", ColumnRole.QUASI_ID, QuasiIdStrategy.JITTER_WITHIN_YEAR)
                        .column("by_days", ColumnRole.QUASI_ID, QuasiIdStrategy.JITTER_DAYS)
                        .column(linked("linked"))
                        .column("synthesised", ColumnRole.QUASI_ID, QuasiIdStrategy.SYNTHESISE))
            .build());

    for (String column : columns) {
      int moved = 0;
      for (int id = 1; id <= 20; id++) {
        OffsetDateTime before = (OffsetDateTime) row(source, "event", id).get(column);
        OffsetDateTime after = (OffsetDateTime) row(target, "event", id).get(column);
        assertEquals(before.toOffsetTime(), after.toOffsetTime(), column);
        if (!before.equals(after)) {
          moved++;
        }
      }
      assertTrue(moved > 10, column + " moved in only " + moved + " of 20 rows");
    }
    assertEquals(20, count(target, "\"event\" WHERE EXTRACT(MONTH FROM \"within_month\") = 6"));
  }

  @Test
  void nullsStayNullAndOtherValuesAreReplaced() throws SQLException {
    String ddl =
        """
        CREATE TABLE "person" (
            "id" BIGINT PRIMARY KEY,
            "within_month" DATE,
            "within_year" DATE,
            "by_days" DATE,
            "linked" DATE,
            "synthesised" DATE,
            "sensitive_date" DATE,
            "constant" VARCHAR(50),
            "masked" VARCHAR(50),
            "masked_number" INT,
            "name" VARCHAR(50));
        """;
    String date = "DATE '2024-06-15'";
    DataSource source =
        freshDb(
            ddl
                + "INSERT INTO \"person\" (\"id\") VALUES (1);"
                + "INSERT INTO \"person\" VALUES (2, "
                + String.join(", ", date, date, date, date, date, date)
                + ", 'Secret', 'Secret', 42, 'Original Name');");
    DataSource target = freshDb(ddl);

    load(
        source,
        target,
        AnonymisationPolicy.builder()
            .table(
                "person",
                t ->
                    t.column(id())
                        .column(
                            "within_month",
                            ColumnRole.QUASI_ID,
                            QuasiIdStrategy.JITTER_WITHIN_MONTH)
                        .column(
                            "within_year", ColumnRole.QUASI_ID, QuasiIdStrategy.JITTER_WITHIN_YEAR)
                        .column("by_days", ColumnRole.QUASI_ID, QuasiIdStrategy.JITTER_DAYS)
                        .column(linked("linked"))
                        .column("synthesised", ColumnRole.QUASI_ID, QuasiIdStrategy.SYNTHESISE)
                        .column(
                            ColumnPolicy.builder("sensitive_date")
                                .role(ColumnRole.SENSITIVE)
                                .distinguishing(true)
                                .quasiIdStrategy(QuasiIdStrategy.JITTER_WITHIN_YEAR)
                                .build())
                        .column("constant", ColumnRole.SENSITIVE, RedactionStrategy.CONSTANT)
                        .column("masked", ColumnRole.SENSITIVE, RedactionStrategy.MASK)
                        .column("masked_number", ColumnRole.SENSITIVE, RedactionStrategy.MASK)
                        .column("name", ColumnRole.DIRECT_ID, DirectIdStrategy.ALTEREGO_NAME))
            .build());

    Map<String, Object> empty = row(target, "person", 1);
    Map<String, Object> filled = row(target, "person", 2);
    assertEquals(11, empty.size());
    empty.remove("id");
    assertAll(empty.entrySet().stream().map(e -> () -> assertNull(e.getValue(), e.getKey())));
    assertAll(filled.entrySet().stream().map(e -> () -> assertNotNull(e.getValue(), e.getKey())));
    assertTrue(filled.get("within_month").toString().startsWith("2024-06-"));
    assertTrue(filled.get("within_year").toString().startsWith("2024-"));
    assertTrue(filled.get("sensitive_date").toString().startsWith("2024-"));
    assertEquals("REDACTED", filled.get("constant"));
    assertEquals("******", filled.get("masked"));
    assertEquals(0, filled.get("masked_number"));
    assertNotEquals("Original Name", filled.get("name"));
  }

  /** With no parent there is nothing to copy, and the real value must not be kept instead. */
  @Test
  void anInheritedValueWithoutAParentRowIsEmptied() throws SQLException {
    String ddl =
        """
        CREATE TABLE "firm" ("id" BIGINT PRIMARY KEY, "name" VARCHAR(50));
        CREATE TABLE "contract" (
            "id" BIGINT PRIMARY KEY,
            "firm_id" BIGINT REFERENCES "firm" ("id"),
            "firm_name" VARCHAR(50));
        """;
    DataSource source =
        freshDb(
            ddl
                + """
                INSERT INTO "firm" VALUES (1, 'Real Name');
                INSERT INTO "contract" VALUES (1, 1, 'Real Name'), (2, NULL, 'Real Name');
                """);
    DataSource target = freshDb(ddl);

    load(
        source,
        target,
        AnonymisationPolicy.builder()
            .table(
                "firm",
                t ->
                    t.column(id())
                        .column("name", ColumnRole.DIRECT_ID, DirectIdStrategy.ALTEREGO_GENERIC))
            .table(
                "contract",
                t ->
                    t.column(id())
                        .column(foreignKey("firm_id", "firm", "id"))
                        .column(
                            ColumnPolicy.builder("firm_name")
                                .role(ColumnRole.INHERITED_ATTRIBUTE)
                                .derivedFrom("firm", "name")
                                .build()))
            .build());

    Object name = row(target, "firm", 1).get("name");
    assertNotEquals("Real Name", name);
    assertEquals(name, row(target, "contract", 1).get("firm_name"));
    assertNull(row(target, "contract", 2).get("firm_name"));
  }

  /**
   * The place comes from the row's key, so rows that share a real postcode do not share a new one.
   */
  @Test
  void rowsWithTheSamePostcodeGetDifferentOnes() throws SQLException {
    String ddl =
        """
        CREATE TABLE "branch" ("id" BIGINT PRIMARY KEY, "postcode" VARCHAR(10));
        """;
    DataSource source =
        freshDb(ddl + "INSERT INTO \"branch\" SELECT X, 'AA1 1AA' FROM SYSTEM_RANGE(1, 20);");
    DataSource target = freshDb(ddl);

    load(
        source,
        target,
        AnonymisationPolicy.builder()
            .table(
                "branch",
                t ->
                    t.column(id())
                        .column(
                            "postcode", ColumnRole.DIRECT_ID, DirectIdStrategy.ALTEREGO_POSTCODE))
            .build());

    assertTrue(count(target, "(SELECT DISTINCT \"postcode\" FROM \"branch\")") > 1, "all the same");
  }

  // --- helpers ---

  private static AnonymisationPolicy linesAndParcels() {
    return AnonymisationPolicy.builder()
        .table(
            "line",
            t -> t.column("order_no", ColumnRole.PAYLOAD).column("line_no", ColumnRole.PAYLOAD))
        .table(
            "parcel",
            t ->
                t.column(id())
                    .column(foreignKey("order_no", "line", "order_no"))
                    .column(foreignKey("line_no", "line", "line_no")))
        .build();
  }

  private static ColumnPolicy id() {
    return ColumnPolicy.builder("id")
        .role(ColumnRole.PRIMARY_KEY)
        .surrogateStrategy(SurrogateStrategy.SEQUENTIAL_LONG)
        .build();
  }

  private static ColumnPolicy foreignKey(String column, String table, String parentColumn) {
    return ColumnPolicy.builder(column)
        .role(ColumnRole.FOREIGN_KEY)
        .references(table, parentColumn)
        .build();
  }

  private static ColumnPolicy linked(String column) {
    return ColumnPolicy.builder(column)
        .role(ColumnRole.QUASI_ID)
        .quasiIdStrategy(QuasiIdStrategy.JITTER_DAYS)
        .coherenceGroup("dates")
        .build();
  }

  private static void load(DataSource source, DataSource target, AnonymisationPolicy policy) {
    IncognitoPipeline.builder()
        .source(source)
        .target(target)
        .policy(policy)
        .stage(new SchemaDiscoveryStage())
        .stage(new TableTransformLoadStage())
        .build()
        .execute();
  }

  private static Map<String, Object> row(DataSource ds, String table, long id) throws SQLException {
    try (Connection conn = ds.getConnection();
        Statement stmt = conn.createStatement();
        ResultSet rs = stmt.executeQuery("SELECT * FROM \"" + table + "\" WHERE \"id\" = " + id)) {
      assertTrue(rs.next(), table + " has no row " + id);
      Map<String, Object> values = new LinkedHashMap<>();
      for (int i = 1; i <= rs.getMetaData().getColumnCount(); i++) {
        values.put(rs.getMetaData().getColumnName(i), rs.getObject(i));
      }
      return values;
    }
  }

  private static long count(DataSource ds, String fromWhere) throws SQLException {
    try (Connection conn = ds.getConnection();
        Statement stmt = conn.createStatement();
        ResultSet rs = stmt.executeQuery("SELECT COUNT(*) FROM " + fromWhere)) {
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
