package org.identigon.incognito;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.List;
import javax.sql.DataSource;
import org.identigon.incognito.api.AnonymisationReport;
import org.identigon.incognito.api.AnonymisationReport.SurvivalFinding;
import org.identigon.incognito.api.ColumnRole;
import org.identigon.incognito.api.DirectIdStrategy;
import org.identigon.incognito.api.IncognitoPipeline;
import org.identigon.incognito.api.PipelineResult;
import org.identigon.incognito.api.PipelineStage;
import org.identigon.incognito.api.QuasiIdStrategy;
import org.identigon.incognito.api.SurrogateStrategy;
import org.identigon.incognito.core.SchemaDiscoveryStage;
import org.identigon.incognito.core.TableTransformLoadStage;
import org.identigon.incognito.core.VerificationStage;
import org.identigon.incognito.policy.AnonymisationPolicy;
import org.identigon.incognito.policy.ColumnPolicy;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.MethodSource;
import org.testcontainers.postgresql.PostgreSQLContainer;

/**
 * What {@link VerificationStage} reports when the copy is wrong (SPEC §4.2, §4.3). Each test loads
 * a correct copy, changes some of its rows before verification, and expects the exact message.
 * Requires Docker; skips gracefully otherwise.
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class VerificationFailuresE2ETest {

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
    pg =
        new PostgreSQLContainer(TestPostgres.IMAGE)
            .withDatabaseName("verification")
            .withUsername("test")
            .withPassword("test");
    pg.start();
  }

  @AfterAll
  void tearDown() {
    if (pg != null) {
      pg.stop();
    }
  }

  static List<Object[]> aValueOutsideTheReservedSpaceFails() {
    String email = "a@corp.invalid-source";
    String notReservedEmail = "email(s) not using RFC 2606 reserved domains";
    return List.of(
        row(ColumnRole.DIRECT_ID, DirectIdStrategy.ALTEREGO_EMAIL, email, notReservedEmail),
        row(ColumnRole.QUASI_ID, DirectIdStrategy.ALTEREGO_EMAIL, email, notReservedEmail),
        row(
            ColumnRole.DIRECT_ID,
            DirectIdStrategy.ALTEREGO_POSTCODE,
            "ZZ1 1AA",
            "postcode(s) not using the guaranteed-fictional inward-code letter"),
        row(
            ColumnRole.DIRECT_ID,
            DirectIdStrategy.ALTEREGO_DOMAIN,
            "corp.invalid-source",
            "domain(s) not using RFC 2606 reserved domains/TLDs"),
        row(
            ColumnRole.DIRECT_ID,
            DirectIdStrategy.ALTEREGO_URL,
            "https://corp.invalid-source/a",
            "URL(s) not using a reserved scheme/domain"),
        row(
            ColumnRole.DIRECT_ID,
            DirectIdStrategy.ALTEREGO_PHONE,
            "00000 000000",
            "phone number(s) not using a reserved Ofcom drama-number range"),
        row(
            ColumnRole.DIRECT_ID,
            DirectIdStrategy.ALTEREGO_NINO,
            "DF 12 34 56 C",
            "NINO(s) not using the guaranteed-fictional QQ prefix"),
        row(
            ColumnRole.DIRECT_ID,
            DirectIdStrategy.ALTEREGO_NHS_NUMBER,
            "000 000 0000",
            "NHS number(s) not using the reserved 999 test-range prefix"),
        row(
            ColumnRole.DIRECT_ID,
            DirectIdStrategy.ALTEREGO_PASSPORT_NUMBER,
            "000000000",
            "passport number(s) not using the structurally-impossible ZZ prefix"),
        row(
            ColumnRole.DIRECT_ID,
            DirectIdStrategy.ALTEREGO_DRIVING_LICENCE_NUMBER,
            "00000000000AA0AA",
            "driving licence number(s) not using the zero-letter-surname 99999 block"));
  }

  /** In each table one value stays as it was generated and one is null; neither is counted. */
  @ParameterizedTest
  @MethodSource
  void aValueOutsideTheReservedSpaceFails(
      ColumnRole role, DirectIdStrategy strategy, String value, String problem)
      throws SQLException {
    ColumnPolicy column =
        ColumnPolicy.builder("value").role(role).directIdStrategy(strategy).build();
    AnonymisationPolicy policy =
        AnonymisationPolicy.builder()
            .table("changed", t -> t.column(id()).column(column))
            .table("intact", t -> t.column(id()).column(column))
            .build();
    String ddl =
        """
        CREATE TABLE changed (id BIGINT PRIMARY KEY, value VARCHAR(100));
        CREATE TABLE intact (id BIGINT PRIMARY KEY, value VARCHAR(100));
        """;
    String rows =
        """
        INSERT INTO changed VALUES (1, 'first'), (2, 'second'), (3, NULL);
        INSERT INTO intact VALUES (1, 'first'), (2, 'second'), (3, NULL);
        """;

    PipelineResult result =
        run(ddl, rows, policy, "UPDATE changed SET value = '" + value + "' WHERE id = 1");

    assertVerification(
        result,
        false,
        1,
        "Verification FAILED:\n  Fictionality violation: changed.value has 1 " + problem);
    assertVerified(result, "changed", false);
    assertVerified(result, "intact", true);
  }

  /** The boundary is a fifth of the sampled values, and never fewer than two. */
  @ParameterizedTest
  @CsvSource({"10, 2, true", "10, 1, false", "4, 1, false"})
  void sourceValuesThatSurviveFailOnlyWhenThereAreEnough(int rows, int survivors, boolean fails)
      throws SQLException {
    AnonymisationPolicy policy =
        AnonymisationPolicy.builder()
            .table(
                "person",
                t ->
                    t.column(id())
                        .column("name", ColumnRole.DIRECT_ID, DirectIdStrategy.ALTEREGO_GENERIC))
            .build();

    PipelineResult result =
        run(
            "CREATE TABLE person (id BIGINT PRIMARY KEY, name VARCHAR(100));",
            "INSERT INTO person SELECT i, md5(i::text) FROM generate_series(1, " + rows + ") AS i",
            policy,
            "UPDATE person SET name = md5(id::text) WHERE id <= " + survivors);

    String counts = "person.name has " + survivors + " of " + rows + " sampled distinct source";
    assertVerification(
        result,
        !fails,
        1,
        fails
            ? "Verification FAILED:\n  Source-value survival: "
                + counts
                + " values surviving in the target (20%) - fabrication may not have been applied"
            : "All verifications passed\nWarnings:\n"
                + "  Source-value survival (likely coincidental): "
                + counts
                + " values matching in the target - below the 20% failure threshold");
    assertEquals(
        List.of(new SurvivalFinding("person", "name", rows, survivors, fails)),
        result.report().survivalFindings());
    assertEquals(!fails, table(result, "person").fictionalityVerified());
  }

  @ParameterizedTest
  @CsvSource({
    "JITTER_WITHIN_MONTH, 2024-06-01, expected exact match for JITTER_WITHIN_MONTH",
    "JITTER_WITHIN_YEAR,  2024-01-01, expected exact match for JITTER_WITHIN_YEAR",
    "JITTER_DAYS,         2024-01-01, tolerance ±1"
  })
  void rowsThatLeaveTheirPeriodAreAWarning(QuasiIdStrategy strategy, String period, String limit)
      throws SQLException {
    AnonymisationPolicy policy =
        AnonymisationPolicy.builder()
            .table("event", t -> t.column(id()).column("happened", ColumnRole.QUASI_ID, strategy))
            .build();

    PipelineResult result =
        run(
            "CREATE TABLE event (id BIGINT PRIMARY KEY, happened TIMESTAMP);",
            "INSERT INTO event SELECT i, '2024-06-15 10:30' FROM generate_series(1, 3) AS i",
            policy,
            "UPDATE event SET happened = happened + INTERVAL '2 years' WHERE id <= 2");

    assertVerification(
        result,
        true,
        1,
        "All verifications passed\nWarnings:\n  Volume drift: event.happened period "
            + period
            + " 00:00:00: source=3 target=1 ("
            + limit
            + ")");
  }

  @Test
  void everyProblemIsReportedTogetherAndInOrder() throws SQLException {
    AnonymisationPolicy policy =
        AnonymisationPolicy.builder()
            .table(
                "parent",
                t ->
                    t.column(id())
                        .column("email", ColumnRole.DIRECT_ID, DirectIdStrategy.ALTEREGO_EMAIL)
                        .column("name", ColumnRole.DIRECT_ID, DirectIdStrategy.ALTEREGO_GENERIC)
                        .column("nickname", ColumnRole.DIRECT_ID, DirectIdStrategy.ALTEREGO_GENERIC)
                        .column(
                            "happened", ColumnRole.QUASI_ID, QuasiIdStrategy.JITTER_WITHIN_MONTH))
            .table(
                "child",
                t ->
                    t.column(id())
                        .column(
                            ColumnPolicy.builder("parent_id")
                                .role(ColumnRole.FOREIGN_KEY)
                                .references("parent", "id")
                                .build()))
            .build();
    String ddl =
        """
        CREATE TABLE parent (
            id       BIGINT PRIMARY KEY,
            email    VARCHAR(100),
            name     VARCHAR(100),
            nickname VARCHAR(100),
            happened TIMESTAMP);
        CREATE TABLE child (id BIGINT PRIMARY KEY, parent_id BIGINT REFERENCES parent(id));
        """;
    String rows =
        """
        INSERT INTO parent
            SELECT i, 'p' || i || '@corp.invalid-source', md5('name' || i), md5('nick' || i),
                '2024-06-15 10:30'
            FROM generate_series(1, 2) AS i;
        INSERT INTO child VALUES (1, 1), (2, 2), (3, NULL);
        """;
    String changes =
        """
        SET session_replication_role = 'replica';
        UPDATE child SET parent_id = 999 WHERE id = 1;
        UPDATE parent SET email = 'p1@corp.invalid-source' WHERE id = 1;
        UPDATE parent SET name = md5('name' || id);
        UPDATE parent SET nickname = md5('nick' || id) WHERE id = 1;
        UPDATE parent SET happened = happened + INTERVAL '2 years' WHERE id = 1;
        """;

    PipelineResult result = run(ddl, rows, policy, changes);

    assertVerification(
        result,
        false,
        3,
        """
        Verification FAILED:
          Dangling FK: child.[parent_id] has 1 orphaned references to parent
          Fictionality violation: parent.email has 1 email(s) not using RFC 2606 reserved domains
          Source-value survival: parent.name has 2 of 2 sampled distinct source values surviving \
        in the target (100%) - fabrication may not have been applied
        Warnings:
          Volume drift: parent.happened period 2024-06-01 00:00:00: source=2 target=1 \
        (expected exact match for JITTER_WITHIN_MONTH)
          Source-value survival (likely coincidental): parent.nickname has 1 of 2 sampled \
        distinct source values matching in the target - below the 20% failure threshold\
        """);
    assertEquals(
        List.of(
            new SurvivalFinding("parent", "name", 2, 2, true),
            new SurvivalFinding("parent", "nickname", 2, 1, false)),
        result.report().survivalFindings());
    assertEquals(false, table(result, "child").fictionalityVerified());
    assertEquals(false, table(result, "parent").fictionalityVerified());
  }

  // --- helpers ---

  private static Object[] row(
      ColumnRole role, DirectIdStrategy strategy, String value, String problem) {
    return new Object[] {role, strategy, value, problem};
  }

  private static ColumnPolicy id() {
    return ColumnPolicy.builder("id")
        .role(ColumnRole.PRIMARY_KEY)
        .surrogateStrategy(SurrogateStrategy.SEQUENTIAL_LONG)
        .build();
  }

  private static void assertVerification(
      PipelineResult result, boolean success, long count, String message) {
    assertEquals(success, result.success());
    assertEquals(
        new PipelineStage.StageResult("VerificationStage", success, count, message),
        result.report().stageResults().getLast());
  }

  private static void assertVerified(PipelineResult result, String table, boolean verified) {
    AnonymisationReport.TableReport report = table(result, table);
    assertEquals(verified, report.fictionalityVerified(), table);
    assertEquals(
        verified,
        report.columns().stream()
            .filter(column -> "value".equals(column.column()))
            .findFirst()
            .orElseThrow()
            .fictionalityVerified(),
        table + ".value");
  }

  private static AnonymisationReport.TableReport table(PipelineResult result, String name) {
    return result.report().tables().stream()
        .filter(table -> name.equals(table.table()))
        .findFirst()
        .orElseThrow();
  }

  /** Loads a copy, runs {@code changes} on it, then verifies it. */
  private PipelineResult run(String ddl, String rows, AnonymisationPolicy policy, String changes)
      throws SQLException {
    DataSource source = database(ddl + rows);
    DataSource target = database(ddl);
    PipelineStage change =
        context -> {
          try {
            execute(target, changes);
          } catch (SQLException e) {
            throw new IllegalStateException(e);
          }
          return new PipelineStage.StageResult("Change", true, 0, "changed");
        };
    return IncognitoPipeline.builder()
        .source(source)
        .target(target)
        .ephemeralSalt()
        .policy(policy)
        .stage(new SchemaDiscoveryStage())
        .stage(new TableTransformLoadStage())
        .stage(change)
        .stage(new VerificationStage())
        .build()
        .execute();
  }

  private DataSource database(String sql) throws SQLException {
    databases++;
    String name = "db" + databases;
    execute(dataSource("postgres"), "CREATE DATABASE " + name);
    DataSource dataSource = dataSource(name);
    execute(dataSource, sql);
    return dataSource;
  }

  private DataSource dataSource(String database) {
    return new TestDataSource(
        "jdbc:postgresql://" + pg.getHost() + ":" + pg.getFirstMappedPort() + "/" + database,
        pg.getUsername(),
        pg.getPassword());
  }

  private static void execute(DataSource dataSource, String sql) throws SQLException {
    try (Connection conn = dataSource.getConnection();
        Statement stmt = conn.createStatement()) {
      stmt.execute(sql);
    }
  }
}
