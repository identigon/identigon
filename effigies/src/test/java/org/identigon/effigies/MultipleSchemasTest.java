package org.identigon.effigies;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.UUID;
import org.identigon.incognito.api.IncognitoException;
import org.identigon.incognito.policy.YamlPolicyParser;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** Every command against a database with more than one schema. */
class MultipleSchemasTest {

  /** YAML reads "on" as a boolean, SQL reads "order" as a keyword, and "Country Id" has a space. */
  private static final String DDL =
      """
      CREATE SCHEMA "on";
      CREATE SCHEMA "ref";
      CREATE TABLE "ref"."country" ("id" INT PRIMARY KEY);
      INSERT INTO "ref"."country" VALUES (44);
      CREATE TABLE "on"."order" ("Country Id" INT REFERENCES "ref"."country"("id"));
      """;

  private final ByteArrayOutputStream outBytes = new ByteArrayOutputStream();
  private final ByteArrayOutputStream errBytes = new ByteArrayOutputStream();
  private final PrintStream out = new PrintStream(outBytes, true, StandardCharsets.UTF_8);
  private final PrintStream err = new PrintStream(errBytes, true, StandardCharsets.UTF_8);

  @Test
  void theSchemaChosenForScaffoldIsTheOneTheOtherCommandsUse(@TempDir Path dir) throws Exception {
    SimpleDataSource source = database(DDL + "INSERT INTO \"on\".\"order\" VALUES (44);");
    Path policy = dir.resolve("policy.yaml");

    assertEquals(
        0, ScaffoldCommand.run(source, "on", policy.toFile(), false, out, err), this::errors);
    assertTrue(output().contains("in other schemas: ref (country)"), output());
    String draft = Files.readString(policy);
    assertTrue(draft.contains("\nschema: \"on\"\n"), draft);
    assertTrue(draft.contains("fk -> ref.country"), draft);
    assertTrue(output().contains("1 column(s): 0 with a suggested role"), output());

    String undecided = "role: # needs your decision: a foreign key into schema ref";
    assertTrue(draft.contains(undecided), draft);
    Files.writeString(policy, draft.replace(undecided, "role: PAYLOAD # into schema ref"));

    outBytes.reset();
    assertEquals(0, ValidateCommand.run(source, policy, out, err), this::errors);
    assertTrue(output().contains("covers 1 of 1 discovered table(s)"), output());
    assertTrue(output().contains("which are not copied: ref (country)"), output());

    outBytes.reset();
    int code =
        RunCommand.run(
            source, database(DDL), policy, "ephemeral", null, null, false, dir, out, err);
    assertEquals(0, code, this::errors);
    assertTrue(output().contains("Rows processed: 1"), output());
    assertTrue(output().contains("which are not copied: ref (country)"), output());
    assertTrue(
        Files.readString(dir.resolve("dpia-report.md")).contains("ref (country)"),
        "the report must say what was left out");
  }

  @Test
  void discoverShowsTheChosenSchemaAndNamesTheOthers() throws SQLException {
    SimpleDataSource source = database(DDL);

    assertEquals(0, DiscoverCommand.run(source, "ref", out, err), this::errors);

    assertTrue(output().contains("Schema: ref"), output());
    assertTrue(output().contains("Table: country"), output());
    assertTrue(output().contains("in other schemas: on (order)"), output());
  }

  @Test
  void discoverReportsASchemaThatDoesNotExist() throws SQLException {
    assertEquals(1, DiscoverCommand.run(database(DDL), "nope", out, err));

    assertTrue(errors().contains("There is no schema 'nope' in the source database"), errors());
  }

  @Test
  void aSchemaNameYamlReadsAsABooleanIsRefused() {
    var yaml = new ByteArrayInputStream("schema: on\n".getBytes(StandardCharsets.UTF_8));

    IncognitoException ex =
        assertThrows(IncognitoException.class, () -> new YamlPolicyParser().parse(yaml));

    assertTrue(ex.getMessage().contains("a name, in quotes"), ex.getMessage());
  }

  private String output() {
    return outBytes.toString(StandardCharsets.UTF_8);
  }

  private String errors() {
    return errBytes.toString(StandardCharsets.UTF_8);
  }

  private static SimpleDataSource database(String sql) throws SQLException {
    String url = "jdbc:h2:mem:" + UUID.randomUUID() + ";DB_CLOSE_DELAY=-1";
    try (Connection conn = DriverManager.getConnection(url, "sa", "");
        Statement stmt = conn.createStatement()) {
      stmt.execute(sql);
    }
    return new SimpleDataSource(url, "sa", "");
  }
}
