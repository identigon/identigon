package org.identigon.incognito.core;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.JDBCType;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.List;
import java.util.UUID;
import org.identigon.alterego.AlterEgo;
import org.identigon.incognito.api.ColumnRole;
import org.identigon.incognito.api.DirectIdStrategy;
import org.identigon.incognito.api.IncognitoException;
import org.identigon.incognito.api.QuasiIdStrategy;
import org.identigon.incognito.api.RedactionStrategy;
import org.identigon.incognito.engine.SchemaInspector;
import org.identigon.incognito.policy.AnonymisationPolicy;
import org.identigon.incognito.policy.ColumnPolicy;
import org.junit.jupiter.api.Test;

/**
 * Settings that would be ignored, or would fail part-way through a load, are refused by validation.
 * Runs against real H2 metadata, so it also covers how the inspector reads nullability.
 */
class PolicySettingsThatCannotWorkTest {

  private static final String DDL =
      """
      CREATE TABLE "parent" ("id" INT PRIMARY KEY);
      CREATE TABLE "t" (
          "id" INT PRIMARY KEY,
          "parent_id" INT NOT NULL REFERENCES "parent"("id"),
          "code" VARCHAR(20) NOT NULL UNIQUE,
          "starts" DATE NOT NULL,
          "ends" DATE,
          "note" VARCHAR(20) NOT NULL,
          "optional_note" VARCHAR(20),
          "amount" INT NOT NULL,
          "photo" VARBINARY(20) NOT NULL,
          "optional_photo" VARBINARY(20));
      """;

  @Test
  void aCoherenceGroupIsRefusedUnlessTheColumnMovesByJitterDays() throws SQLException {
    for (QuasiIdStrategy strategy : QuasiIdStrategy.values()) {
      ColumnPolicy.Builder starts =
          ColumnPolicy.builder("starts")
              .role(ColumnRole.QUASI_ID)
              .quasiIdStrategy(strategy)
              .coherenceGroup("g");
      if (strategy == QuasiIdStrategy.JITTER_DAYS) {
        assertAccepted(starts);
      } else {
        assertRefused(starts, "'starts'", "coherenceGroup", "JITTER_DAYS");
      }
    }
    assertRefused(
        ColumnPolicy.builder("starts").role(ColumnRole.QUASI_ID).coherenceGroup("g"),
        "coherenceGroup");
    assertRefused(
        ColumnPolicy.builder("starts").role(ColumnRole.PAYLOAD).coherenceGroup("g"),
        "coherenceGroup");
    assertAccepted(
        sensitive("starts").quasiIdStrategy(QuasiIdStrategy.JITTER_DAYS).coherenceGroup("g"));
    // A redaction takes precedence over the jitter, so the date would not move with its group.
    assertRefused(
        sensitive("starts")
            .redactionStrategy(RedactionStrategy.CONSTANT)
            .quasiIdStrategy(QuasiIdStrategy.JITTER_DAYS)
            .coherenceGroup("g"),
        "coherenceGroup");
  }

  @Test
  void oneCoherenceGroupInATableNeedsOneWindow() throws SQLException {
    assertRefused(
        List.of(jitter("starts", 10, "g"), jitter("ends", 5, "g")),
        "coherenceGroup 'g'",
        "starts: 10, ends: 5");
    assertAccepted(List.of(jitter("starts", 10, "g"), jitter("ends", 10, "g")));
    assertAccepted(List.of(jitter("starts", 10, "g"), jitter("ends", 5, "other")));
    // Leaving jitterDays out means 14.
    assertAccepted(List.of(jitter("starts", 0, "g"), jitter("ends", 14, "g")));
  }

  @Test
  void synthesisedSensitiveTextOrNumberNeedsAKindOfValue() throws SQLException {
    for (String column : List.of("note", "amount")) {
      assertRefused(
          sensitive(column).quasiIdStrategy(QuasiIdStrategy.SYNTHESISE),
          "SENSITIVE column '" + column + "'",
          "directIdStrategy",
          "SHAPE_PRESERVING");
    }
    assertAccepted(
        sensitive("note")
            .quasiIdStrategy(QuasiIdStrategy.SYNTHESISE)
            .directIdStrategy(DirectIdStrategy.ALTEREGO_GENERIC));
    assertAccepted(sensitive("starts").quasiIdStrategy(QuasiIdStrategy.SYNTHESISE));
  }

  @Test
  void aNotNullColumnCannotBeEmptied() throws SQLException {
    assertRefused(
        sensitive("note").redactionStrategy(RedactionStrategy.CLEAR),
        "'note'",
        "does not allow nulls",
        "redactionStrategy: CONSTANT");
    assertRefused(sensitive("code").redactionStrategy(RedactionStrategy.CLEAR), "UNIQUE_CANDIDATE");
    assertRefused(sensitive("id").redactionStrategy(RedactionStrategy.CLEAR), "PRIMARY_KEY");
    assertRefused(sensitive("parent_id").redactionStrategy(RedactionStrategy.CLEAR), "FOREIGN_KEY");
    assertAccepted(sensitive("optional_note").redactionStrategy(RedactionStrategy.CLEAR));
    assertAccepted(sensitive("note").redactionStrategy(RedactionStrategy.CONSTANT));
    assertAccepted(sensitive("amount").redactionStrategy(RedactionStrategy.MASK));
  }

  /** A type with no placeholder is emptied by every redaction, so CONSTANT is no way out. */
  @Test
  void aNotNullColumnWithNoPlaceholderCannotBeRedactedAtAll() throws SQLException {
    for (RedactionStrategy strategy : RedactionStrategy.values()) {
      String message = assertRefused(sensitive("photo").redactionStrategy(strategy), "'photo'");
      assertFalse(message.contains("Use redactionStrategy"), message);
      assertAccepted(sensitive("optional_photo").redactionStrategy(strategy));
    }
  }

  /** Validation asks which types have a placeholder; the load writes it. The two must agree. */
  @Test
  void validationAndLoadAgreeOnWhichTypesHaveAPlaceholder() {
    AlterEgo alterEgo = AlterEgo.builder().salt(new byte[32]).build();
    for (JDBCType type : JDBCType.values()) {
      int code = type.getVendorTypeNumber();
      assertEquals(
          TableTransformLoadStage.redactedConstant(alterEgo, code) != null,
          TableTransformLoadStage.hasRedactedConstant(code),
          type.getName());
    }
  }

  private static ColumnPolicy.Builder sensitive(String column) {
    return ColumnPolicy.builder(column).role(ColumnRole.SENSITIVE).distinguishing(true);
  }

  private static ColumnPolicy.Builder jitter(String column, int days, String group) {
    return ColumnPolicy.builder(column)
        .role(ColumnRole.QUASI_ID)
        .quasiIdStrategy(QuasiIdStrategy.JITTER_DAYS)
        .jitterDays(days)
        .coherenceGroup(group);
  }

  private static void assertAccepted(ColumnPolicy.Builder column) throws SQLException {
    assertAccepted(List.of(column));
  }

  private static void assertAccepted(List<ColumnPolicy.Builder> columns) throws SQLException {
    List<SchemaInspector.TableMetadata> schema = schema();
    AnonymisationPolicy policy = policy(schema, columns);
    assertDoesNotThrow(() -> new SchemaDiscoveryStage().validate(schema, policy));
  }

  private static String assertRefused(ColumnPolicy.Builder column, String... expected)
      throws SQLException {
    return assertRefused(List.of(column), expected);
  }

  private static String assertRefused(List<ColumnPolicy.Builder> columns, String... expected)
      throws SQLException {
    List<SchemaInspector.TableMetadata> schema = schema();
    AnonymisationPolicy policy = policy(schema, columns);
    String message =
        assertThrows(
                IncognitoException.ConfigException.class,
                () -> new SchemaDiscoveryStage().validate(schema, policy))
            .getMessage();
    assertTrue(message.contains("1 issue(s)"), message);
    for (String part : expected) {
      assertTrue(message.contains(part), message);
    }
    return message;
  }

  /** A policy for "t" that keeps every column real except the ones given. */
  private static AnonymisationPolicy policy(
      List<SchemaInspector.TableMetadata> schema, List<ColumnPolicy.Builder> columns) {
    List<String> names =
        schema.stream().filter(t -> "t".equals(t.tableName())).findFirst().orElseThrow().columns();
    return AnonymisationPolicy.builder()
        .table(
            "t",
            t -> {
              names.forEach(name -> t.column(name, ColumnRole.PAYLOAD));
              columns.forEach(column -> t.column(column.build()));
            })
        .build();
  }

  private static List<SchemaInspector.TableMetadata> schema() throws SQLException {
    String url = "jdbc:h2:mem:" + UUID.randomUUID() + ";DB_CLOSE_DELAY=-1";
    try (Connection conn = DriverManager.getConnection(url, "sa", "");
        Statement stmt = conn.createStatement()) {
      stmt.execute(DDL);
    }
    org.h2.jdbcx.JdbcDataSource ds = new org.h2.jdbcx.JdbcDataSource();
    ds.setURL(url);
    ds.setUser("sa");
    ds.setPassword("");
    return new SchemaInspector().inspect(ds);
  }
}
