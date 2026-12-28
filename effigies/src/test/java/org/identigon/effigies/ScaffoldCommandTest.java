package org.identigon.effigies;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.sql.Types;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;
import org.identigon.incognito.api.ColumnRole;
import org.identigon.incognito.api.DirectIdStrategy;
import org.identigon.incognito.api.QuasiIdStrategy;
import org.identigon.incognito.api.RedactionStrategy;
import org.identigon.incognito.api.SurrogateStrategy;
import org.identigon.incognito.core.SchemaDiscoveryStage;
import org.identigon.incognito.engine.SchemaInspector;
import org.identigon.incognito.policy.AnonymisationPolicy;
import org.identigon.incognito.policy.YamlPolicyParser;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class ScaffoldCommandTest {

  private record Result(int code, String out, String err) {}

  private static Result invoke(String... args) {
    ByteArrayOutputStream out = new ByteArrayOutputStream();
    ByteArrayOutputStream err = new ByteArrayOutputStream();
    int code =
        ScaffoldCommand.execute(
            args,
            new PrintStream(out, true, StandardCharsets.UTF_8),
            new PrintStream(err, true, StandardCharsets.UTF_8));
    return new Result(
        code, out.toString(StandardCharsets.UTF_8), err.toString(StandardCharsets.UTF_8));
  }

  @Test
  void helpFlagPrintsUsageAndSucceedsWithoutAnyOtherArgRequired() {
    Result r = invoke("--help");
    assertEquals(0, r.code());
    assertTrue(r.out().contains("Usage: scaffold"));
  }

  @Test
  void helpFlagIsRecognisedAnywhereInArgsNotJustFirst() {
    Result r = invoke("--source-url", "jdbc:h2:mem:unused", "-h");
    assertEquals(0, r.code());
    assertTrue(r.out().contains("Usage: scaffold"));
  }

  @Test
  void refusesToOverwriteAnExistingFileWithoutForce(@TempDir File tempDir) throws Exception {
    File file = new File(tempDir, "policy.scaffold.yaml");
    Files.writeString(file.toPath(), "pre-existing content");

    ByteArrayOutputStream out = new ByteArrayOutputStream();
    ByteArrayOutputStream err = new ByteArrayOutputStream();
    int code =
        ScaffoldCommand.run(
            new SimpleDataSource("jdbc:no-such-dialect://nowhere", "u", "p"),
            null,
            file,
            false,
            new PrintStream(out, true, StandardCharsets.UTF_8),
            new PrintStream(err, true, StandardCharsets.UTF_8));

    assertEquals(1, code);
    String errStr = err.toString(StandardCharsets.UTF_8);
    assertTrue(errStr.contains("already exists"), errStr);
    assertTrue(errStr.contains("--force"), errStr);
    assertEquals(
        "pre-existing content",
        Files.readString(file.toPath()),
        "must not touch the file - or even connect to the database - when refusing to overwrite");
  }

  @Test
  void forceOverwritesAnExistingFile(@TempDir File tempDir) throws Exception {
    File file = new File(tempDir, "policy.scaffold.yaml");
    Files.writeString(file.toPath(), "pre-existing content");
    String url = "jdbc:h2:mem:" + java.util.UUID.randomUUID() + ";DB_CLOSE_DELAY=-1";
    try (java.sql.Connection conn = java.sql.DriverManager.getConnection(url, "sa", "");
        java.sql.Statement stmt = conn.createStatement()) {
      stmt.execute("CREATE TABLE t (id BIGINT PRIMARY KEY)");
    }

    ByteArrayOutputStream out = new ByteArrayOutputStream();
    ByteArrayOutputStream err = new ByteArrayOutputStream();
    int code =
        ScaffoldCommand.run(
            new SimpleDataSource(url, "sa", ""),
            null,
            file,
            true,
            new PrintStream(out, true, StandardCharsets.UTF_8),
            new PrintStream(err, true, StandardCharsets.UTF_8));

    assertEquals(0, code, "err: " + err.toString(StandardCharsets.UTF_8));
    assertTrue(
        Files.readString(file.toPath()).contains("tables:"),
        "the file must actually have been rewritten with a scaffold");
    String outStr = out.toString(StandardCharsets.UTF_8);
    assertTrue(outStr.contains("1 table(s), 1 column(s): 1 with a suggested role"), outStr);
    assertTrue(outStr.contains("identigon.jar validate --policy"), outStr);
  }

  @Test
  void testWriteScaffold(@TempDir File tempDir) throws Exception {
    File file = new File(tempDir, "policy.scaffold.yaml");

    SchemaInspector.TableMetadata t1 =
        new SchemaInspector.TableMetadata(
            "users",
            List.of("id"),
            Map.of(),
            List.of(),
            List.of("id", "name", "gen_col"),
            List.of("gen_col"),
            List.of(),
            Map.of("id", Types.INTEGER, "name", Types.VARCHAR, "gen_col", Types.VARCHAR),
            List.of());

    SchemaInspector.TableMetadata t2 =
        new SchemaInspector.TableMetadata(
            "orders",
            List.of("id"),
            Map.of("user_id", "users"),
            List.of(),
            List.of("id", "user_id"),
            List.of(),
            List.of(),
            Map.of("id", Types.INTEGER, "user_id", Types.INTEGER),
            List.of());

    ScaffoldCommand.writeScaffold(file, null, List.of(t1, t2));

    String content = Files.readString(file.toPath());

    assertTrue(content.contains("tables:"));
    assertTrue(
        content.contains("JDBC's own names"),
        "must disclose that reported types are JDBC's, not the database's own: " + content);
    assertTrue(content.contains("  users:"));
    assertTrue(content.contains("      id:            # type: INTEGER, pk"));
    assertTrue(content.contains("        role: #"));
    assertTrue(content.contains("      name:            # type: VARCHAR"));
    assertFalse(content.contains("gen_col"));

    assertTrue(content.contains("  orders:"));
    assertTrue(content.contains("      user_id:            # type: INTEGER, fk -> users"));
  }

  @Test
  void awkwardNamesRoundTripThroughThePolicyParser(@TempDir File tempDir) throws Exception {
    // Each of these loads as something other than its own text if written unquoted: a boolean,
    // a number, null, or a parse error.
    List<String> columns =
        List.of("id", "on", "Yes", "null", "2024", "a:b", "x # y", "say \"hi\"", "back\\slash");
    Map<String, Integer> types = new java.util.LinkedHashMap<>();
    columns.forEach(c -> types.put(c, Types.VARCHAR));
    SchemaInspector.TableMetadata table =
        new SchemaInspector.TableMetadata(
            "order line",
            List.of("id"),
            Map.of(),
            List.of(),
            columns,
            List.of(),
            List.of(),
            types,
            List.of());
    File file = new File(tempDir, "policy.scaffold.yaml");

    ScaffoldCommand.writeScaffold(file, null, List.of(table));
    AnonymisationPolicy policy = new YamlPolicyParser().parse(file.toPath());

    assertEquals(
        java.util.Set.copyOf(columns),
        policy.tables().get("order line").columns().keySet(),
        Files.readString(file.toPath()));
  }

  @Test
  void plainNamesAreWrittenAsIsAndOthersQuoted() {
    assertEquals("user_id", ScaffoldCommand.yamlName("user_id"));
    assertEquals("\"on\"", ScaffoldCommand.yamlName("on"));
    assertEquals("\"NO\"", ScaffoldCommand.yamlName("NO"));
    assertEquals("\"2024\"", ScaffoldCommand.yamlName("2024"));
    assertEquals("\"say \\\"hi\\\"\"", ScaffoldCommand.yamlName("say \"hi\""));
  }

  /** A one-table schema, with no keys unless a column is named {@code id}. */
  private static SchemaInspector.TableMetadata table(String name, Map<String, Integer> types) {
    return new SchemaInspector.TableMetadata(
        name,
        types.containsKey("id") ? List.of("id") : List.of(),
        Map.of(),
        List.of(),
        List.copyOf(types.keySet()),
        List.of(),
        List.of(),
        types,
        List.of());
  }

  private static SchemaInspector.TableMetadata ordersReferencingCustomers() {
    return new SchemaInspector.TableMetadata(
        "orders",
        List.of("id"),
        Map.of("customer_id", "customers"),
        List.of(),
        List.of("id", "customer_id"),
        List.of(),
        List.of(),
        Map.of("id", Types.BIGINT, "customer_id", Types.BIGINT),
        List.of(
            new SchemaInspector.ForeignKeyConstraint(
                "customers", List.of("customer_id"), List.of("id"))));
  }

  private static String scaffold(File dir, SchemaInspector.TableMetadata... tables)
      throws Exception {
    File file = new File(dir, "policy.scaffold.yaml");
    ScaffoldCommand.writeScaffold(file, null, List.of(tables));
    return Files.readString(file.toPath());
  }

  @Test
  void suggestionsGiveAReasonAndLeaveEverySettingBlank(@TempDir File tempDir) throws Exception {
    String content =
        scaffold(
            tempDir,
            table("customers", Map.of("id", Types.BIGINT, "email", Types.VARCHAR)),
            ordersReferencingCustomers());

    assertTrue(
        content.contains("role: # suggested: PRIMARY_KEY - this is the table's primary key"),
        content);
    assertTrue(
        content.contains("role: # suggested: FOREIGN_KEY - a foreign key to table customers"),
        content);
    assertTrue(
        content.contains("references: # suggested: { table: customers, column: id }"), content);
    assertTrue(
        content.contains("role: # suggested: DIRECT_ID - the name looks like an email address"),
        content);
    assertTrue(content.contains("directIdStrategy: # suggested: EMAIL"), content);
    new YamlPolicyParser()
        .parse(tempDir.toPath().resolve("policy.scaffold.yaml"))
        .tables()
        .values()
        .forEach(t -> t.columns().values().forEach(c -> assertNull(c.role(), c.columnName())));
  }

  @Test
  void aColumnWithNoSuggestionSaysItNeedsADecision(@TempDir File tempDir) throws Exception {
    String content = scaffold(tempDir, table("t", Map.of("notes", Types.VARCHAR)));
    assertTrue(content.contains("role: # needs your decision: DIRECT_ID | QUASI_ID"), content);
  }

  /** Every usable role and strategy is explained, and nothing sends the reader to other files. */
  @Test
  void theHeaderExplainsEveryRoleAndValueWithoutPointingElsewhere() {
    String header = PolicyGuide.header();
    for (ColumnRole role : PolicyGuide.USABLE_ROLES) {
      assertTrue(header.contains("#   " + role + " - "), role + " in:\n" + header);
    }
    for (DirectIdStrategy generator : DirectIdStrategy.values()) {
      assertTrue(header.contains("      " + generator.policyName() + " "), generator.name());
    }
    assertFalse(header.contains("ALTEREGO"), header);
    assertTrue(header.contains("https://identigon.org/classify-columns"), header);
    Stream.of(QuasiIdStrategy.values(), RedactionStrategy.values(), SurrogateStrategy.values())
        .flatMap(Arrays::stream)
        .forEach(value -> assertTrue(header.contains(value + " "), value + " in:\n" + header));
    for (String elsewhere : List.of("docs/", "Javadoc", "\u00a7", "SPEC", "JSON_DOCUMENT")) {
      assertFalse(header.contains(elsewhere), elsewhere);
    }
    header.lines().forEach(line -> assertTrue(line.length() <= 100, line));
  }

  /**
   * Taking every suggestion must give a policy that validates, so the draft can never recommend a
   * value or a combination that the engine rejects.
   */
  @Test
  void acceptingEverySuggestionGivesAValidPolicy(@TempDir File tempDir) throws Exception {
    Map<String, Integer> types =
        Map.ofEntries(
            Map.entry("id", Types.BIGINT),
            Map.entry("email", Types.VARCHAR),
            Map.entry("phone", Types.VARCHAR),
            Map.entry("first_name", Types.VARCHAR),
            Map.entry("last_name", Types.VARCHAR),
            Map.entry("full_name", Types.VARCHAR),
            Map.entry("nhs_number", Types.VARCHAR),
            Map.entry("nino", Types.VARCHAR),
            Map.entry("ssn", Types.VARCHAR),
            Map.entry("passport", Types.VARCHAR),
            Map.entry("driving_licence", Types.VARCHAR),
            Map.entry("card_number", Types.VARCHAR),
            Map.entry("postcode", Types.VARCHAR),
            Map.entry("dob", Types.DATE),
            Map.entry("dob_as_text", Types.VARCHAR));
    SchemaInspector.TableMetadata customers = table("customers", types);
    SchemaInspector.TableMetadata orders = ordersReferencingCustomers();

    String accepted =
        scaffold(tempDir, customers, orders)
            .replaceAll("(?m)^( +\\w+:) # suggested: (.+?) - .*$", "$1 $2");
    AnonymisationPolicy policy =
        new YamlPolicyParser()
            .parse(new ByteArrayInputStream(accepted.getBytes(StandardCharsets.UTF_8)));

    assertDoesNotThrow(
        () -> new SchemaDiscoveryStage().validate(List.of(customers, orders), policy), accepted);
  }

  @Test
  void aCompositeForeignKeyIsNotAskedForReferences(@TempDir File tempDir) throws Exception {
    SchemaInspector.TableMetadata chapter =
        new SchemaInspector.TableMetadata(
            "chapter",
            List.of(),
            Map.of("author_id", "authorship", "book_id", "authorship"),
            List.of(),
            List.of("author_id", "book_id"),
            List.of(),
            List.of(),
            Map.of("author_id", Types.BIGINT, "book_id", Types.BIGINT),
            List.of(
                new SchemaInspector.ForeignKeyConstraint(
                    "authorship",
                    List.of("author_id", "book_id"),
                    List.of("author_id", "book_id"))));

    String content = scaffold(tempDir, chapter);
    assertTrue(content.contains("suggested: FOREIGN_KEY"), content);
    assertFalse(content.contains("        references:"), content);
  }
}
