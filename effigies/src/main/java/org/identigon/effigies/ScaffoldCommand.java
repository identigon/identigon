package org.identigon.effigies;

import java.io.BufferedWriter;
import java.io.File;
import java.io.IOException;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.sql.Types;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;
import javax.sql.DataSource;
import org.identigon.incognito.api.ColumnRole;
import org.identigon.incognito.api.DirectIdStrategy;
import org.identigon.incognito.api.QuasiIdStrategy;
import org.identigon.incognito.api.RedactionStrategy;
import org.identigon.incognito.api.SurrogateStrategy;
import org.identigon.incognito.engine.SchemaInspector;

class ScaffoldCommand {
  private static final String USAGE =
      "Usage: scaffold --source-url <url> --source-user <user> [--schema <name>] [--out <file>]"
          + " [--force]";

  static int execute(String[] args, PrintStream out, PrintStream err) {
    if (CliArgs.hasHelpFlag(args)) {
      out.println(USAGE);
      return 0;
    }

    CliArgs.Parsed parsed;
    try {
      parsed =
          CliArgs.parse(
              args,
              Set.of("--source-url", "--source-user", "--schema", "--out"),
              Set.of("--force"));
    } catch (CliArgs.UsageException e) {
      err.println("Error: " + e.getMessage());
      err.println(USAGE);
      return EffigiesCli.EXIT_USAGE;
    }
    String url = parsed.value("--source-url").orElse(null);
    String user = parsed.value("--source-user").orElse(null);
    String outFile = parsed.value("--out").orElse("./policy.scaffold.yaml");
    boolean force = parsed.has("--force");
    if (url == null || user == null) {
      err.println(USAGE);
      return EffigiesCli.EXIT_USAGE;
    }

    String password = System.getenv("IDENTIGON_SOURCE_PASSWORD");
    if (password == null) {
      err.println("Error: IDENTIGON_SOURCE_PASSWORD environment variable is not set.");
      return EffigiesCli.EXIT_USAGE;
    }

    return run(
        new SimpleDataSource(url, user, password),
        parsed.value("--schema").orElse(null),
        new File(outFile),
        force,
        out,
        err);
  }

  /**
   * The testable core: given an already-resolved {@link DataSource} and output file, inspects the
   * schema and writes the scaffold. Split out from {@link #execute} so tests can exercise it
   * directly against a real database without needing to fake environment variables. {@code schema}
   * is {@code null} for the connection's current schema.
   */
  static int run(
      DataSource dataSource,
      String schema,
      File file,
      boolean force,
      PrintStream out,
      PrintStream err) {
    if (file.exists() && !force) {
      err.println("Error: output file already exists: " + file + " (use --force to overwrite)");
      return 1;
    }

    SchemaInspector inspector = new SchemaInspector();
    try {
      SchemaInspector.Discovery discovery = inspector.discover(dataSource, schema);
      List<SchemaInspector.TableMetadata> tables = discovery.tables();
      Summary summary = writeScaffold(file, discovery.schema(), tables);
      out.println("Draft policy written to " + file);
      out.println(
          "  "
              + tables.size()
              + " table(s), "
              + summary.columns()
              + " column(s): "
              + summary.suggested()
              + " with a suggested role to check, "
              + (summary.columns() - summary.suggested())
              + " with no suggestion.");
      discovery
          .otherTables()
          .ifPresent(others ->
              out.println(
                  "Warning: not included, because they are in other schemas: "
                      + others
                      + ". Use --schema <name> to choose a schema."));
      out.println();
      out.println(
          "Next: open the file and give every column a role. The notes at its top explain them.");
      out.println("Then check it, repeating until it passes:");
      out.println(
          "  java -jar identigon.jar validate --policy \""
              + file
              + "\" --source-url <url> --source-user <user>");
      return 0;
    } catch (Exception e) {
      err.println("Error: " + CliErrors.causeChain(e));
      return 1;
    }
  }

  /** How many columns a draft lists, and how many of those carry a suggested role. */
  record Summary(int columns, int suggested) {}

  static Summary writeScaffold(File file, String schema, List<SchemaInspector.TableMetadata> tables)
      throws IOException {
    // Explicit UTF-8, not the platform-default charset a bare FileWriter would use -- a schema
    // with non-ASCII table/column names must round-trip correctly regardless of the OS this
    // runs on (the platform default is not UTF-8 on Windows).
    try (BufferedWriter writer = Files.newBufferedWriter(file.toPath(), StandardCharsets.UTF_8)) {
      Map<String, SchemaInspector.TableMetadata> tablesByName = new HashMap<>();
      for (SchemaInspector.TableMetadata t : tables) {
        tablesByName.put(t.tableName(), t);
      }

      int columns = 0;
      int suggested = 0;
      writer.write(PolicyGuide.header());
      if (schema != null) {
        writer.write(
            "\n# The one schema to copy. The target database needs a schema of the same name.\n");
        writer.write("schema: " + yamlName(schema) + "\n");
      }
      writer.write("\ntables:\n");
      for (SchemaInspector.TableMetadata table : tables) {
        writer.write("  " + yamlName(table.tableName()) + ":\n");
        writer.write("    columns:\n");
        for (String col : table.columns()) {
          if (table.generatedColumns().contains(col)) {
            continue;
          }
          writer.write(
              "      "
                  + yamlName(col)
                  + ":            # "
                  + ColumnMetadataFormatter.format(table, col)
                  + "\n");
          columns++;
          var external = table.foreignKeyToOtherSchema(col);
          if (external.isPresent()) {
            writer.write(
                "        role: # needs your decision: a foreign key into schema "
                    + yamlName(external.get().parentSchema())
                    + ", which is not copied. PAYLOAD keeps the real key, SENSITIVE can"
                    + " empty it\n");
            continue;
          }
          List<Setting> settings = suggest(table, col, tablesByName);
          if (settings.isEmpty()) {
            writer.write(
                "        role: # needs your decision: DIRECT_ID | QUASI_ID | SENSITIVE | PAYLOAD"
                    + " (see Roles above)\n");
          } else {
            suggested++;
            for (Setting setting : settings) {
              writer.write("        " + setting.key() + ": # " + setting.note() + "\n");
            }
          }
        }
      }
      return new Summary(columns, suggested);
    }
  }

  /** Names YAML can take as written: an identifier-like word that is not a YAML 1.1 keyword. */
  private static final Pattern PLAIN_NAME = Pattern.compile("[A-Za-z_][A-Za-z0-9_]*");

  /** Words YAML 1.1 (SnakeYAML's dialect) reads as a boolean or null, whatever their case. */
  private static final Set<String> YAML_KEYWORDS =
      Set.of("true", "false", "yes", "no", "on", "off", "y", "n", "null");

  /**
   * {@code name} as a YAML scalar that loads back as exactly that string: as written when that is
   * safe, otherwise double-quoted. Unquoted, a column named {@code on} would load as the boolean
   * {@code true}, {@code 2024} as a number, and a name containing {@code :} or {@code #} would not
   * parse at all.
   */
  static String yamlName(String name) {
    if (PLAIN_NAME.matcher(name).matches()
        && !YAML_KEYWORDS.contains(name.toLowerCase(Locale.ROOT))) {
      return name;
    }
    StringBuilder sb = new StringBuilder("\"");
    for (char c : name.toCharArray()) {
      if (c == '"' || c == '\\') {
        sb.append('\\').append(c);
      } else if (c < 0x20) {
        sb.append(String.format(Locale.ROOT, "\\u%04x", (int) c));
      } else {
        sb.append(c);
      }
    }
    return sb.append('"').toString();
  }

  /**
   * One blank setting in the draft and the comment beside it. Never a value: a suggestion is for
   * the author to accept, so the setting itself stays blank and the policy keeps failing closed.
   */
  private record Setting(String key, String note) {
    static Setting suggested(String key, Object value, String reason) {
      return new Setting(key, "suggested: " + value + " - " + reason);
    }
  }

  /**
   * The settings to show for a column, {@code role} first; empty if nothing suggests a role. A key
   * constraint is a fact about the schema, so it takes priority over a guess from the name.
   */
  private static List<Setting> suggest(
      SchemaInspector.TableMetadata table,
      String col,
      Map<String, SchemaInspector.TableMetadata> tablesByName) {
    if (table.foreignKeys().containsKey(col)) {
      return suggestForeignKey(table, col, tablesByName);
    }
    if (table.primaryKeyColumns().contains(col)) {
      return List.of(
          Setting.suggested("role", ColumnRole.PRIMARY_KEY, "this is the table's primary key"),
          Setting.suggested(
              "surrogateStrategy",
              SurrogateStrategy.SEQUENTIAL_LONG,
              "choices: " + PolicyGuide.choices(SurrogateStrategy.values())));
    }
    return new PolicyInferrer()
        .infer(col)
        .map(heuristic -> suggestFromName(table, col, heuristic))
        .orElse(List.of());
  }

  private static List<Setting> suggestForeignKey(
      SchemaInspector.TableMetadata table,
      String col,
      Map<String, SchemaInspector.TableMetadata> tablesByName) {
    String parentTable = table.foreignKeys().get(col);
    Setting role =
        Setting.suggested(
            "role", ColumnRole.FOREIGN_KEY, "a foreign key to table " + yamlName(parentTable));
    boolean composite =
        table.foreignKeyConstraints().stream()
            .anyMatch(fk -> fk.isComposite() && fk.childColumns().contains(col));
    if (composite) {
      return List.of(role); // resolved from the constraint itself, so needs no references
    }
    SchemaInspector.TableMetadata parent = tablesByName.get(parentTable);
    if (parent != null && parent.primaryKeyColumns().size() == 1) {
      return List.of(
          role,
          Setting.suggested(
              "references",
              "{ table: "
                  + yamlName(parentTable)
                  + ", column: "
                  + yamlName(parent.primaryKeyColumns().getFirst())
                  + " }",
              "the row it points to"));
    }
    return List.of(
        role,
        new Setting(
            "references",
            "needs your decision: { table: " + yamlName(parentTable) + ", column: <its column> }"));
  }

  private static List<Setting> suggestFromName(
      SchemaInspector.TableMetadata table, String col, PolicyInferrer.Heuristic heuristic) {
    List<Setting> settings = new ArrayList<>();
    settings.add(
        Setting.suggested(
            "role", heuristic.role(), "the name looks like " + heuristic.looksLike()));

    if (heuristic.role() == ColumnRole.SENSITIVE) {
      settings.add(
          Setting.suggested("distinguishing", true, "the value alone could point to one person"));
      settings.add(
          Setting.suggested(
              "redactionStrategy",
              RedactionStrategy.CONSTANT,
              "choices: " + PolicyGuide.choices(RedactionStrategy.values())));
      return settings;
    }

    boolean isDate = isDate(table, col);
    if (heuristic.role() == ColumnRole.QUASI_ID) {
      settings.add(
          Setting.suggested(
              "quasiIdStrategy",
              QuasiIdStrategy.SYNTHESISE,
              isDate
                  ? "the other choices keep the date too close to the real one"
                  : "the only choice for a column that is not a date"));
      if (isDate) {
        return settings; // a date needs no generator
      }
    }
    settings.add(
        heuristic
            .strategy()
            .map(s ->
                Setting.suggested(
                    "directIdStrategy", s.policyName(), "other kinds are listed under DIRECT_ID"))
            .orElseGet(() ->
                Setting.suggested(
                    "directIdStrategy",
                    DirectIdStrategy.ALTEREGO_GENERIC.policyName(),
                    "no generator fits exactly; this one MAY LOOK REAL")));
    return settings;
  }

  private static boolean isDate(SchemaInspector.TableMetadata table, String col) {
    Integer type = table.columnTypes() == null ? null : table.columnTypes().get(col);
    return type != null
        && (type == Types.DATE || type == Types.TIMESTAMP || type == Types.TIMESTAMP_WITH_TIMEZONE);
  }
}
