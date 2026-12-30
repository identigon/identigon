package org.identigon.incognito.policy;

import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.SortedMap;
import java.util.TreeMap;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.stream.Collectors;
import org.identigon.incognito.api.ColumnRole;
import org.identigon.incognito.api.DirectIdStrategy;
import org.identigon.incognito.api.DistinguishingLint;
import org.identigon.incognito.api.IncognitoException;
import org.identigon.incognito.api.QuasiIdStrategy;
import org.identigon.incognito.api.RedactionStrategy;
import org.identigon.incognito.api.SaltMode;
import org.identigon.incognito.api.StructuralUniquenessMode;
import org.identigon.incognito.api.SurrogateStrategy;
import org.yaml.snakeyaml.LoaderOptions;
import org.yaml.snakeyaml.Yaml;
import org.yaml.snakeyaml.constructor.SafeConstructor;

/** Parses declarative YAML configuration files into AnonymisationPolicy instances. */
public class YamlPolicyParser {

  // Every key this parser reads at each nesting level, plus RETIRED_ROOT_KEYS below - anything
  // else is a fail-closed error (SPEC §6), not a silent no-op: an unrecognised *required* key's
  // absence is already caught downstream (e.g. a column with no `role`), but an unrecognised
  // *optional* key (a typo like `jitterdays` for `jitterDays`) would otherwise vanish with no
  // signal, changing the run's behaviour without changing what the author wrote or was told.
  private static final Set<String> KNOWN_ROOT_KEYS =
      Set.of(
          "maxCategoricalCardinality",
          "distinguishingLint",
          "structuralUniqueness",
          "structuralRarenessK",
          "tables",
          "saltMode",
          "schema");

  // Keys tolerated for back-compat, meaningless today but never rejected - the deliberate
  // exception to the rule above. Extend this set when a key retires; never remove an entry once
  // added, or a policy file that was silently fine before starts failing.
  private static final Set<String> RETIRED_ROOT_KEYS = Set.of("autoInfer");

  private static final Set<String> KNOWN_TABLE_KEYS = Set.of("columns");

  private static final Set<String> KNOWN_COLUMN_KEYS =
      Set.of(
          "role",
          "surrogateStrategy",
          "directIdStrategy",
          "quasiIdStrategy",
          "redactionStrategy",
          "redactionConstant",
          "distinguishing",
          "jitterDays",
          "coherenceGroup",
          "references",
          "derivedFrom");

  private final Consumer<String> warnings;

  /** Creates a YAML policy parser that ignores warnings. */
  public YamlPolicyParser() {
    this(_ -> {
      // Callers of this constructor did not ask for warnings.
    });
  }

  /**
   * Creates a YAML policy parser that reports deprecated values.
   *
   * @param warnings receives a message, after a successful parse, if the policy uses any value that
   *     is still accepted but has been renamed
   */
  public YamlPolicyParser(Consumer<String> warnings) {
    this.warnings = warnings;
  }

  /**
   * Parses an anonymisation policy from a YAML file path.
   *
   * @param yamlPath Path to the incognito-policy.yaml file.
   * @return Parsed AnonymisationPolicy object.
   * @throws IncognitoException.ConfigException if parsing fails or YAML is invalid.
   */
  public AnonymisationPolicy parse(Path yamlPath) throws IncognitoException.ConfigException {
    try (InputStream is = Files.newInputStream(yamlPath)) {
      return parse(is);
    } catch (IncognitoException.ConfigException e) {
      // parse(InputStream) already reports a precise, actionable diagnostic (e.g. every
      // unrecognised key, in one pass) - rethrow it unchanged rather than burying it behind
      // a generic "Failed to read YAML" message the CLI would print instead of this one.
      throw e;
    } catch (Exception e) {
      throw new IncognitoException.ConfigException("Failed to read YAML from path: " + yamlPath, e);
    }
  }

  /**
   * Parses an anonymisation policy from an InputStream. Every unrecognised key and invalid value in
   * the file is reported in one exception, each naming where it is and, for a setting with a fixed
   * set of values, what is allowed.
   *
   * @param inputStream InputStream containing YAML content.
   * @return Parsed AnonymisationPolicy object.
   * @throws IncognitoException.ConfigException if parsing fails or YAML is invalid.
   */
  public AnonymisationPolicy parse(InputStream inputStream)
      throws IncognitoException.ConfigException {
    try {
      Yaml yaml = new Yaml(new SafeConstructor(new LoaderOptions()));
      // Collected across the whole file before anything is thrown, matching SchemaDiscoveryStage's
      // "report every issue in one run" fail-closed convention (SPEC §7.2).
      Findings findings = new Findings(new ArrayList<>(), new TreeMap<>());
      List<String> problems = findings.problems();
      AnonymisationPolicy.Builder builder = AnonymisationPolicy.builder();
      Object document = yaml.load(inputStream);
      parseRoot(new Node(document, "the policy root", findings), builder);

      if (!problems.isEmpty()) {
        throw new IncognitoException.ConfigException(
            problems.size()
                + " problem(s) in the policy - fix all at once, not one run at a time:\n  - "
                + String.join("\n  - ", problems));
      }
      AnonymisationPolicy policy = builder.build();
      if (!findings.renamed().isEmpty()) {
        warnings.accept(
            "the policy uses old names, which still work but are deprecated. Replace "
                + findings.renamed().entrySet().stream()
                    .map(name -> name.getKey() + " with " + name.getValue())
                    .collect(Collectors.joining(", ")));
      }
      return policy;
    } catch (IncognitoException.ConfigException e) {
      throw e; // already the right shape/message - don't re-wrap it below
    } catch (Exception e) {
      throw new IncognitoException.ConfigException("Failed to parse YAML policy", e);
    }
  }

  private static void parseRoot(Node root, AnonymisationPolicy.Builder builder) {
    root.rejectUnknownKeys(KNOWN_ROOT_KEYS, RETIRED_ROOT_KEYS);
    root.integer("maxCategoricalCardinality", builder::maxCategoricalCardinality);
    root.integer("structuralRarenessK", builder::structuralRarenessK);
    root.constant("distinguishingLint", DistinguishingLint.values(), builder::distinguishingLint);
    root.constant(
        "structuralUniqueness", StructuralUniquenessMode.values(), builder::structuralUniqueness);
    root.constant("saltMode", SaltMode.values(), builder::saltMode);
    root.name("schema", builder::schema);

    Node tables = root.child("tables", "'tables'");
    for (Map.Entry<?, ?> tableEntry : tables.entries()) {
      String tableName = requireStringName(tableEntry, "table");
      Node table = new Node(tableEntry.getValue(), "table '" + tableName + "'", root.findings);
      table.rejectUnknownKeys(KNOWN_TABLE_KEYS, Set.of());

      TablePolicy.Builder tableBuilder = TablePolicy.builder(tableName);
      for (Map.Entry<?, ?> colEntry :
          table.child("columns", "'columns' in table '" + tableName + "'").entries()) {
        String colName = requireStringName(colEntry, "column in table '" + tableName + "'");
        String where = "column '" + colName + "' in table '" + tableName + "'";
        tableBuilder.column(
            parseColumn(colName, new Node(colEntry.getValue(), where, root.findings)));
      }
      builder.table(tableBuilder.build());
    }
  }

  private static ColumnPolicy parseColumn(String colName, Node column) {
    column.rejectUnknownKeys(KNOWN_COLUMN_KEYS, Set.of());
    ColumnPolicy.Builder builder = ColumnPolicy.builder(colName);
    column.constant("role", usableRoles(), builder::role);
    column.constant("surrogateStrategy", SurrogateStrategy.values(), builder::surrogateStrategy);
    column.generator(builder::directIdStrategy);
    column.constant("quasiIdStrategy", QuasiIdStrategy.values(), builder::quasiIdStrategy);
    column.constant("redactionStrategy", RedactionStrategy.values(), builder::redactionStrategy);
    column.text("redactionConstant", builder::redactionConstant);
    column.bool("distinguishing", builder::distinguishing);
    column.integer("jitterDays", builder::jitterDays);
    column.text("coherenceGroup", builder::coherenceGroup);
    column.tableAndColumn("references", builder::references);
    column.tableAndColumn("derivedFrom", builder::derivedFrom);
    return builder.build();
  }

  /** The roles a policy may assign: all but the reserved ones (SPEC §4.1). */
  private static ColumnRole[] usableRoles() {
    return Arrays.stream(ColumnRole.values())
        .filter(role ->
            switch (role) {
              case BIOMETRIC_MEDIA, SPATIAL_GEOMETRY, ARRAY_ELEMENT, NETWORK_INET, JSON_DOCUMENT ->
                  false;
              default -> true;
            })
        .toArray(ColumnRole[]::new);
  }

  /**
   * The entry's key as a table or column name. YAML 1.1 reads an unquoted {@code on}, {@code yes}
   * or {@code 2024} as a boolean or number rather than text, so such a name must be quoted.
   */
  private static String requireStringName(Map.Entry<?, ?> entry, String what)
      throws IncognitoException.ConfigException {
    Object key = entry.getKey();
    if (key instanceof String name) {
      return name;
    }
    throw new IncognitoException.ConfigException(
        "A "
            + what
            + " name was read as "
            + (key == null ? "null" : "a " + key.getClass().getSimpleName() + " (" + key + ")")
            + ", not text - quote the name in the policy, e.g. \"on\": or \"2024\":");
  }

  /** Receives a {@code { table: ..., column: ... }} setting. */
  @FunctionalInterface
  private interface TableAndColumn {
    void accept(String table, String column);
  }

  /**
   * What reading the file turned up.
   *
   * @param problems every reason the policy is not valid
   * @param renamed each deprecated value used, mapped to its replacement
   */
  private record Findings(List<String> problems, SortedMap<String, String> renamed) {}

  /**
   * One block of settings in the file. Each reader passes on a value that is present and valid,
   * records a problem for one that is present and invalid, and does nothing for one that is absent
   * or blank: {@code scaffold} writes every setting blank ({@code role:} with nothing after it), so
   * blank means "not decided yet" and is left for the fail-closed validation (SPEC §7.2) to report.
   */
  private static final class Node {
    private final Map<?, ?> values;
    private final String where;
    private final Findings findings;

    Node(Object value, String where, Findings findings) {
      this.where = where;
      this.findings = findings;
      if (value instanceof Map<?, ?> map) {
        this.values = map;
      } else {
        this.values = Map.of();
        if (value != null) {
          findings
              .problems()
              .add(where + " must be a block of 'name: value' settings, not a single value");
        }
      }
    }

    Set<? extends Map.Entry<?, ?>> entries() {
      return values.entrySet();
    }

    Node child(String key, String childWhere) {
      return new Node(values.get(key), childWhere, findings);
    }

    void rejectUnknownKeys(Set<String> known, Set<String> retired) {
      for (Object key : values.keySet()) {
        String name = String.valueOf(key);
        if (!known.contains(name) && !retired.contains(name)) {
          findings
              .problems()
              .add(
                  "unrecognised setting '"
                      + name
                      + "' at "
                      + where
                      + " - allowed: "
                      + known.stream().sorted().collect(Collectors.joining(", ")));
        }
      }
    }

    <E extends Enum<E>> void constant(String key, E[] allowed, Consumer<E> setter) {
      constant(key, allowed, E::name, setter);
    }

    /** Reads {@code directIdStrategy}, also accepting the names it used to have (ADR-0039). */
    void generator(Consumer<DirectIdStrategy> setter) {
      String wanted = String.valueOf(values.get("directIdStrategy")).toUpperCase(Locale.ROOT);
      for (DirectIdStrategy candidate : DirectIdStrategy.values()) {
        if (candidate.name().equals(wanted)) {
          findings.renamed().put(candidate.name(), candidate.policyName());
          setter.accept(candidate);
          return;
        }
      }
      constant("directIdStrategy", DirectIdStrategy.values(), DirectIdStrategy::policyName, setter);
    }

    private <E> void constant(
        String key, E[] allowed, Function<E, String> nameOf, Consumer<E> setter) {
      Object raw = values.get(key);
      if (raw == null) {
        return;
      }
      // YAML reads an unquoted OFF as the boolean false.
      String wanted =
          Boolean.FALSE.equals(raw) ? "OFF" : String.valueOf(raw).toUpperCase(Locale.ROOT);
      for (E candidate : allowed) {
        if (nameOf.apply(candidate).equals(wanted)) {
          setter.accept(candidate);
          return;
        }
      }
      reject(
          key,
          raw,
          "one of " + Arrays.stream(allowed).map(nameOf).collect(Collectors.joining(", ")));
    }

    void integer(String key, Consumer<Integer> setter) {
      Object raw = values.get(key);
      if (raw instanceof Integer number) {
        setter.accept(number);
      } else if (raw != null) {
        reject(key, raw, "a whole number");
      }
    }

    void bool(String key, Consumer<Boolean> setter) {
      Object raw = values.get(key);
      if (raw instanceof Boolean flag) {
        setter.accept(flag);
      } else if (raw != null) {
        reject(key, raw, "true or false, without quotes");
      }
    }

    void text(String key, Consumer<String> setter) {
      Object raw = values.get(key);
      if (raw != null) {
        setter.accept(String.valueOf(raw));
      }
    }

    /** Reads a database name, which YAML must have read as text (see requireStringName). */
    void name(String key, Consumer<String> setter) {
      Object raw = values.get(key);
      if (raw instanceof String name) {
        setter.accept(name);
      } else if (raw != null) {
        reject(key, raw, "a name, in quotes if YAML would read it as something else");
      }
    }

    void tableAndColumn(String key, TableAndColumn setter) {
      Object raw = values.get(key);
      if (raw == null) {
        return;
      }
      if (raw instanceof Map<?, ?> map
          && map.keySet().equals(Set.of("table", "column"))
          && map.get("table") instanceof String table
          && map.get("column") instanceof String column) {
        setter.accept(table, column);
      } else {
        reject(key, raw, "{ table: <table name>, column: <column name> }");
      }
    }

    private void reject(String key, Object raw, String allowed) {
      findings
          .problems()
          .add("'" + key + ": " + raw + "' at " + where + " is not valid - use " + allowed);
    }
  }
}
