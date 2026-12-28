package org.identigon.incognito.core;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.sql.Connection;
import java.sql.Date;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.LocalDate;
import java.time.temporal.ChronoUnit;
import java.util.HashSet;
import java.util.Set;
import java.util.UUID;
import javax.sql.DataSource;
import org.identigon.incognito.api.ColumnRole;
import org.identigon.incognito.api.IncognitoPipeline;
import org.identigon.incognito.api.QuasiIdStrategy;
import org.identigon.incognito.policy.AnonymisationPolicy;
import org.identigon.incognito.policy.ColumnPolicy;
import org.junit.jupiter.api.Test;

/**
 * Dates that share a {@code coherenceGroup} move together in a table with no primary key. H2
 * in-memory, no Docker needed.
 */
class LinkedDatesWithoutPrimaryKeyTest {

  private static final int ROWS = 40;
  private static final LocalDate FIRST = LocalDate.of(2020, 1, 1);
  private static final String DDL =
      """
      CREATE TABLE "stay" (
          "row_no" INT NOT NULL,
          "arrives" DATE NOT NULL,
          "leaves" DATE,
          "reviewed" DATE NOT NULL);
      """;

  @Test
  void everyDateInARowMovesByTheSameAmount() throws Exception {
    DataSource source = freshDb();
    DataSource target = freshDb();
    fill(source);
    AnonymisationPolicy policy =
        AnonymisationPolicy.builder()
            .table(
                "stay",
                t ->
                    t.column("row_no", ColumnRole.PAYLOAD)
                        .column(jitter("arrives", "stay"))
                        .column(jitter("leaves", "stay"))
                        .column(jitter("reviewed", "review")))
            .build();

    IncognitoPipeline.builder().source(source).target(target).policy(policy).build().execute();

    Set<Long> shifts = new HashSet<>();
    int movedApartFromOtherGroup = 0;
    int rows = 0;
    try (Connection conn = target.getConnection();
        Statement stmt = conn.createStatement();
        ResultSet rs = stmt.executeQuery("SELECT * FROM \"stay\" ORDER BY \"row_no\"")) {
      while (rs.next()) {
        int row = rs.getInt("row_no");
        LocalDate arrives = rs.getDate("arrives").toLocalDate();
        long shift = ChronoUnit.DAYS.between(arrival(row), arrives);
        shifts.add(shift);
        if (hasLeft(row)) {
          assertEquals(arrives.plusDays(2), rs.getDate("leaves").toLocalDate(), "row " + row);
        } else {
          assertNull(rs.getDate("leaves"), "row " + row);
        }
        if (ChronoUnit.DAYS.between(arrival(row), rs.getDate("reviewed").toLocalDate()) != shift) {
          movedApartFromOtherGroup++;
        }
        rows++;
      }
    }
    assertEquals(ROWS, rows);
    assertTrue(shifts.size() > 1, "each row draws its own shift: " + shifts);
    assertTrue(movedApartFromOtherGroup > 0, "another group has its own shift");
  }

  private static ColumnPolicy jitter(String column, String group) {
    return ColumnPolicy.builder(column)
        .role(ColumnRole.QUASI_ID)
        .quasiIdStrategy(QuasiIdStrategy.JITTER_DAYS)
        .jitterDays(14)
        .coherenceGroup(group)
        .build();
  }

  private static LocalDate arrival(int row) {
    return FIRST.plusDays(row * 3L);
  }

  private static boolean hasLeft(int row) {
    return row % 5 != 0;
  }

  private static void fill(DataSource source) throws SQLException {
    try (Connection conn = source.getConnection();
        PreparedStatement insert =
            conn.prepareStatement("INSERT INTO \"stay\" VALUES (?, ?, ?, ?)")) {
      for (int row = 0; row < ROWS; row++) {
        insert.setInt(1, row);
        insert.setDate(2, Date.valueOf(arrival(row)));
        insert.setDate(3, hasLeft(row) ? Date.valueOf(arrival(row).plusDays(2)) : null);
        insert.setDate(4, Date.valueOf(arrival(row)));
        insert.executeUpdate();
      }
    }
  }

  private static DataSource freshDb() throws SQLException {
    String url = "jdbc:h2:mem:" + UUID.randomUUID() + ";DB_CLOSE_DELAY=-1";
    try (Connection conn = DriverManager.getConnection(url, "sa", "");
        Statement stmt = conn.createStatement()) {
      stmt.execute(DDL);
    }
    org.h2.jdbcx.JdbcDataSource ds = new org.h2.jdbcx.JdbcDataSource();
    ds.setURL(url);
    ds.setUser("sa");
    ds.setPassword("");
    return ds;
  }
}
