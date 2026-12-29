package org.identigon.incognito.core;

import java.util.List;
import java.util.Optional;
import org.identigon.incognito.api.ColumnRole;
import org.identigon.incognito.api.DirectIdStrategy;
import org.identigon.incognito.api.IncognitoException;
import org.identigon.incognito.api.PipelineContext;
import org.identigon.incognito.api.PipelineStage;
import org.identigon.incognito.api.QuasiIdStrategy;
import org.identigon.incognito.api.RedactionStrategy;
import org.identigon.incognito.api.SurrogateStrategy;
import org.identigon.incognito.engine.SchemaInspector;
import org.identigon.incognito.engine.TableDependencyGraph;
import org.identigon.incognito.policy.AnonymisationPolicy;
import org.identigon.incognito.policy.ColumnPolicy;
import org.identigon.incognito.policy.TablePolicy;

/**
 * Stage 1: Inspects the source database schema via JDBC metadata, validates the {@link
 * AnonymisationPolicy} against discovered columns (fail-closed), and builds a topological execution
 * plan for table processing. Results are stored in the pipeline context's {@code attributes()} map
 * for downstream stages.
 */
public final class SchemaDiscoveryStage implements PipelineStage {

  /** Key used to store the discovered schema metadata in the pipeline context attributes. */
  public static final String ATTR_TABLE_METADATA = "incognito.schema.tableMetadata";

  /** Key used to store the topological execution plan in the pipeline context attributes. */
  public static final String ATTR_EXECUTION_PLAN = "incognito.schema.executionPlan";

  /**
   * Key used to store the auto-inference role suggestions in the pipeline context attributes.
   * <b>Always empty.</b> Role inference lives in {@code effigies}' {@code PolicyInferrer}
   * (ADR-0023), which incognito cannot reach without inverting the dependency direction. Kept so
   * {@link org.identigon.incognito.api.AnonymisationReport.TableReport#inferSuggestions()} has
   * something to read; nothing populates it.
   */
  public static final String ATTR_INFER_SUGGESTIONS = "incognito.schema.inferSuggestions";

  /** Starts the line of this stage's result that names the tables in other schemas. */
  public static final String OTHER_SCHEMAS_WARNING =
      "Warning: tables in other schemas, which are not copied: ";

  private final SchemaInspector schemaInspector;
  private final TableDependencyGraph dependencyGraph;

  /** Creates a schema-discovery stage with the default inspector and dependency graph. */
  public SchemaDiscoveryStage() {
    this(new SchemaInspector(), new TableDependencyGraph());
  }

  /**
   * Creates a schema-discovery stage with explicit collaborators (for testing).
   *
   * @param inspector the JDBC schema inspector
   * @param graph the table dependency graph
   */
  public SchemaDiscoveryStage(SchemaInspector inspector, TableDependencyGraph graph) {
    this.schemaInspector = inspector;
    this.dependencyGraph = graph;
  }

  @Override
  public StageResult process(PipelineContext context) throws IncognitoException {
    // 1. Fix the moment the run reads the source at, and inspect the source database schema.
    SchemaInspector.Discovery discovery = SourceSnapshot.begin(context, schemaInspector);
    List<SchemaInspector.TableMetadata> metadata = discovery.tables();

    // 2. Validate policy against the discovered schema (fail-closed; SPEC §7.2).
    java.util.Map<
            String, java.util.List<org.identigon.incognito.api.AnonymisationReport.InferSuggestion>>
        suggestions = validate(metadata, context.policy());

    // 3. Build the topological execution plan.
    TableDependencyGraph.TopologicalExecutionPlan plan =
        dependencyGraph.computeTopologicalOrder(withDeclaredReferences(metadata, context.policy()));

    // 4. Store results in context for downstream stages.
    context.attributes().put(ATTR_TABLE_METADATA, metadata);
    context.attributes().put(ATTR_EXECUTION_PLAN, plan);
    context.attributes().put(ATTR_INFER_SUGGESTIONS, suggestions);

    return new StageResult(
        "SchemaDiscoveryStage",
        true,
        metadata.size(),
        "Discovered "
            + metadata.size()
            + " tables"
            + (discovery.schema() == null ? "" : " in schema '" + discovery.schema() + "'")
            + ", processing order: "
            + plan.sequentialTableOrder()
            + coverageWarnings(metadata, context.policy()).stream()
                .map(warning -> "\n" + warning)
                .collect(java.util.stream.Collectors.joining())
            + discovery
                .otherTables()
                .map(tables -> "\n" + OTHER_SCHEMAS_WARNING + tables)
                .orElse(""));
  }

  /**
   * Describes where the policy and the source schema list different tables. Neither case is an
   * error: no row of such a table is copied (SPEC §7.2).
   *
   * @param metadata the discovered source schema
   * @param policy the policy to compare with it
   * @return one line per kind of difference, each starting {@code Warning: }, or an empty list
   */
  public static List<String> coverageWarnings(
      List<SchemaInspector.TableMetadata> metadata, AnonymisationPolicy policy) {
    java.util.Set<String> discovered = new java.util.LinkedHashSet<>();
    metadata.forEach(table -> discovered.add(table.tableName()));
    java.util.Set<String> declared = policy.tables().keySet();
    List<String> notCloned = discovered.stream().filter(t -> !declared.contains(t)).toList();
    List<String> notFound = declared.stream().filter(t -> !discovered.contains(t)).toList();
    List<String> warnings = new java.util.ArrayList<>();
    if (!notCloned.isEmpty()) {
      warnings.add(
          "Warning: not in the policy, so their rows will not be copied: "
              + String.join(", ", notCloned));
    }
    if (!notFound.isEmpty()) {
      warnings.add(
          "Warning: in the policy but not in the source schema: " + String.join(", ", notFound));
    }
    return warnings;
  }

  /**
   * Adds the policy's {@code references} to the foreign keys used to order the tables. A {@code
   * FOREIGN_KEY} column is translated through {@code references} whether or not the source has the
   * constraint, so its parent must be loaded first either way.
   */
  private static List<SchemaInspector.TableMetadata> withDeclaredReferences(
      List<SchemaInspector.TableMetadata> metadata, AnonymisationPolicy policy) {
    return metadata.stream()
        .map(table -> {
          java.util.Map<String, String> parents =
              new java.util.LinkedHashMap<>(table.foreignKeys());
          policy
              .table(table.tableName())
              .ifPresent(tablePolicy ->
                  tablePolicy.columns().values().stream()
                      .filter(col -> col.role() == ColumnRole.FOREIGN_KEY)
                      .filter(col -> col.referencedTable() != null)
                      .filter(col -> table.columns().contains(col.columnName()))
                      .forEach(
                          col -> parents.putIfAbsent(col.columnName(), col.referencedTable())));
          return new SchemaInspector.TableMetadata(
              table.tableName(),
              table.primaryKeyColumns(),
              parents,
              table.uniqueCandidateKeys(),
              table.columns(),
              table.generatedColumns(),
              table.identityColumns(),
              table.columnTypes(),
              table.foreignKeyConstraints(),
              table.foreignKeysToOtherSchemas(),
              table.notNullColumns());
        })
        .toList();
  }

  /**
   * Validates {@code policy} against already-discovered {@code metadata} - the same fail-closed
   * check {@link #process} runs (SPEC §7.2), callable directly against just a schema inspection,
   * with no target connection, no dependency-graph computation, and no {@link PipelineContext}
   * needed. This is what makes {@code effigies}' {@code validate} command possible: the engine's
   * best diagnostics, reachable without committing to a full {@code run}.
   *
   * @param metadata the discovered source schema (e.g. from {@link SchemaInspector#inspect})
   * @param policy the policy to validate against it
   * @return per-table auto-infer suggestions - always empty (see {@link #ATTR_INFER_SUGGESTIONS})
   * @throws IncognitoException.ConfigException if any table fails the check
   */
  public java.util.Map<
          String, java.util.List<org.identigon.incognito.api.AnonymisationReport.InferSuggestion>>
      validate(List<SchemaInspector.TableMetadata> metadata, AnonymisationPolicy policy) {
    java.util.Map<
            String, java.util.List<org.identigon.incognito.api.AnonymisationReport.InferSuggestion>>
        suggestions = new java.util.HashMap<>();

    // Accumulated across every table and every check, not thrown on the first hit, so one run
    // reports everything wrong at once instead of the author fixing issues one table (or one
    // column) at a time across repeated runs.
    List<String> failures = new java.util.ArrayList<>();
    java.util.Map<String, SchemaInspector.TableMetadata> metadataByName = new java.util.HashMap<>();
    for (SchemaInspector.TableMetadata table : metadata) {
      metadataByName.put(table.tableName(), table);
    }
    for (SchemaInspector.TableMetadata table : metadata) {
      policy
          .table(table.tableName())
          .ifPresent(tablePolicy ->
              validateTablePolicy(
                  table, tablePolicy, policy, metadataByName, suggestions, failures));
    }
    if (!failures.isEmpty()) {
      throw new IncognitoException.ConfigException(
          "Fail-closed: "
              + failures.size()
              + " issue(s) found - fix all at once, not one run"
              + " at a time:\n  - "
              + String.join("\n  - ", failures));
    }
    return suggestions;
  }

  /**
   * Validates that every column in the discovered table has a declared role in the policy, and that
   * role-specific requirements are met. Fail-closed: every issue found is appended to {@code
   * failures} rather than thrown immediately (SPEC §7.2) - the caller throws once, after every
   * table has been checked.
   */
  private void validateTablePolicy(
      SchemaInspector.TableMetadata table,
      TablePolicy tablePolicy,
      AnonymisationPolicy policy,
      java.util.Map<String, SchemaInspector.TableMetadata> metadataByName,
      java.util.Map<
              String,
              java.util.List<org.identigon.incognito.api.AnonymisationReport.InferSuggestion>>
          allSuggestions,
      List<String> failures) {

    // Always empty - see ATTR_INFER_SUGGESTIONS's Javadoc. Kept only because the map this feeds
    // still needs an (empty) entry per table.
    java.util.List<org.identigon.incognito.api.AnonymisationReport.InferSuggestion>
        tableSuggestions = java.util.List.of();
    // Collected across the WHOLE table rather than thrown on the first hit, so one run reports
    // every unclassified column at once instead of the user fixing them one at a time across
    // repeated runs.
    java.util.List<String> unclassifiedMessages = new java.util.ArrayList<>();

    for (String column : table.columns()) {
      // Skip generated columns - they are excluded from INSERT and need no classification.
      if (table.generatedColumns().contains(column)) {
        continue;
      }

      Optional<ColumnPolicy> declared = tablePolicy.column(column);
      // A column entirely absent from the policy, AND a column present but with no `role`
      // key (ColumnPolicy.role() == null - never defaulted, see ColumnPolicy.Builder) are
      // both "unclassified": both must fail closed identically. Checking Optional.isEmpty()
      // alone would silently miss the latter, since a ColumnPolicy still exists for it.
      if (declared.isEmpty() || declared.get().role() == null) {
        // An unclassified column ALWAYS fails closed (SPEC §7.2) - it must never pass
        // through as real data. incognito itself makes no guess at what it might be;
        // effigies' scaffold/validate commands are where a suggestion comes from (ADR-0023).
        unclassifiedMessages.add("'" + column + "'");
      } else {
        ColumnPolicy colPol = declared.get();
        validateCoherenceGroup(table, column, colPol, failures);
        validateKeptForeignKey(table, column, colPol, policy, failures);
        Optional<SchemaInspector.ForeignKeyToOtherSchema> external =
            table.foreignKeyToOtherSchema(column);
        if (external.isPresent() && replacesValue(colPol)) {
          failures.add(foreignKeyToOtherSchemaMessage(table, column, external.get()));
          continue;
        }
        if (isReserved(colPol.role())) {
          failures.add(
              "column '"
                  + column
                  + "' in table '"
                  + table.tableName()
                  + "' uses role "
                  + colPol.role()
                  + ", which is reserved for a future version and does nothing yet. Use"
                  + " SENSITIVE with distinguishing: true and redactionStrategy: CLEAR to empty"
                  + " the column, or PAYLOAD to keep its real values.");
        } else if (colPol.role() == ColumnRole.SENSITIVE) {
          if (colPol.distinguishing() == null) {
            failures.add(
                "SENSITIVE column '"
                    + column
                    + "' in table '"
                    + table.tableName()
                    + "' needs 'distinguishing'. Write distinguishing: true if the value alone"
                    + " could point to one person, or distinguishing: false to keep the real"
                    + " value.");
          } else if (colPol.distinguishing()
              && colPol.quasiIdStrategy() == null
              && colPol.redactionStrategy() == null) {
            failures.add(
                "SENSITIVE column '"
                    + column
                    + "' in table '"
                    + table.tableName()
                    + "' has distinguishing: true, so it also needs a redactionStrategy ("
                    + choices(RedactionStrategy.values())
                    + ") or a quasiIdStrategy ("
                    + choices(QuasiIdStrategy.values())
                    + ").");
          } else if (colPol.distinguishing() && colPol.redactionStrategy() == null) {
            validateSynthesiseType(table, column, colPol, failures);
            validateJitterType(table, column, colPol, failures);
          } else if (colPol.distinguishing()) {
            validateRedactionFits(table, column, colPol, failures);
          }
        } else if (colPol.role() == ColumnRole.DIRECT_ID) {
          // No implicit ALTEREGO_GENERIC default (ADR-0029): a DIRECT_ID with no declared
          // strategy is an unmade decision, not a default, the same principle already
          // applied to SENSITIVE/distinguishing above. UNIQUE_CANDIDATE_KEY shares
          // buildDirectIdTransformer but is deliberately not covered here - it was never
          // claimed to carry a fictionality guarantee, so its silent ALTEREGO_GENERIC
          // default is unaffected.
          if (colPol.directIdStrategy() == null) {
            failures.add(
                "DIRECT_ID column '"
                    + column
                    + "' in table '"
                    + table.tableName()
                    + "' needs a directIdStrategy, the kind of value to replace it with: "
                    + generatorChoices()
                    + ".");
          }
        } else if (colPol.role() == ColumnRole.QUASI_ID) {
          validateSynthesiseType(table, column, colPol, failures);
          validateJitterType(table, column, colPol, failures);
        } else if (colPol.role() == ColumnRole.FOREIGN_KEY) {
          validateForeignKeyReferences(table, column, colPol, metadataByName, failures);
        } else if (colPol.role() == ColumnRole.INHERITED_ATTRIBUTE
            && (colPol.derivedFromTable() == null || colPol.derivedFromColumn() == null)) {
          failures.add(
              "INHERITED_ATTRIBUTE column '"
                  + column
                  + "' in table '"
                  + table.tableName()
                  + "' needs derivedFrom, the column it is a copy of, e.g."
                  + " derivedFrom: { table: ..., column: ... }.");
        }
      }
    }
    validateCoherenceWindows(table, tablePolicy, failures);
    allSuggestions.put(table.tableName(), tableSuggestions);

    if (!unclassifiedMessages.isEmpty()) {
      failures.add(
          "table '"
              + table.tableName()
              + "' has "
              + unclassifiedMessages.size()
              + " column(s) with no role: "
              + String.join(", ", unclassifiedMessages)
              + ". Give each one a role: DIRECT_ID, QUASI_ID or SENSITIVE for personal data,"
              + " PAYLOAD to keep the real values, or a key role.");
    }
  }

  /**
   * Whether a role writes a value that is neither the real one nor null. In a foreign key to a
   * table that is not cloned, such a value would point at nothing.
   */
  private static boolean replacesValue(ColumnPolicy colPol) {
    return switch (colPol.role()) {
      case PAYLOAD -> false;
      case SENSITIVE ->
          Boolean.TRUE.equals(colPol.distinguishing())
              && colPol.redactionStrategy() != RedactionStrategy.CLEAR;
      case PRIMARY_KEY -> colPol.surrogateStrategy() != SurrogateStrategy.PASSTHROUGH_SURROGATE;
      default -> !isReserved(colPol.role());
    };
  }

  private static String foreignKeyToOtherSchemaMessage(
      SchemaInspector.TableMetadata table,
      String column,
      SchemaInspector.ForeignKeyToOtherSchema fk) {
    return "column '"
        + column
        + "' in table '"
        + table.tableName()
        + "' is a foreign key to table '"
        + fk.constraint().parentTable()
        + "' in another schema, '"
        + fk.parentSchema()
        + "'. Only one schema is copied, so there is no new key to point it at. Use role PAYLOAD to"
        + " keep the real key, if the target's copy of that table has the same keys, or SENSITIVE"
        + " with distinguishing: true and redactionStrategy: CLEAR to empty the column.";
  }

  /**
   * Fail-closed guard for a foreign key column that keeps its real value although the parent column
   * it points to is replaced. The parent's real key would be copied, and would point to the wrong
   * row or to none (SPEC §7.2).
   */
  private static void validateKeptForeignKey(
      SchemaInspector.TableMetadata table,
      String column,
      ColumnPolicy colPol,
      AnonymisationPolicy policy,
      List<String> failures) {
    if (!keepsRealValue(colPol)) {
      return;
    }
    for (SchemaInspector.ForeignKeyConstraint fk : table.foreignKeyConstraints()) {
      int position = fk.childColumns().indexOf(column);
      if (position < 0) {
        continue;
      }
      String parentColumn = fk.parentColumns().get(position);
      if (isReplaced(policy, fk.parentTable(), parentColumn, new java.util.HashSet<>())) {
        failures.add(
            "column '"
                + column
                + "' in table '"
                + table.tableName()
                + "' keeps its real value, but it is a foreign key to column '"
                + parentColumn
                + "' of table '"
                + fk.parentTable()
                + "', whose values are replaced. Use role FOREIGN_KEY with references: { table: "
                + fk.parentTable()
                + ", column: "
                + parentColumn
                + " }.");
        return;
      }
    }
  }

  private static boolean keepsRealValue(ColumnPolicy colPol) {
    return colPol.role() == ColumnRole.PAYLOAD
        || (colPol.role() == ColumnRole.SENSITIVE && Boolean.FALSE.equals(colPol.distinguishing()));
  }

  /**
   * Whether the policy replaces a parent column's values. A {@code FOREIGN_KEY} column takes the
   * values of the column it references, so that one decides.
   */
  private static boolean isReplaced(
      AnonymisationPolicy policy, String table, String column, java.util.Set<String> visited) {
    ColumnPolicy colPol = policy.table(table).flatMap(t -> t.column(column)).orElse(null);
    if (colPol == null || colPol.role() == null || !visited.add(table + '\0' + column)) {
      return false;
    }
    if (colPol.role() == ColumnRole.FOREIGN_KEY
        && colPol.referencedTable() != null
        && colPol.referencedColumn() != null) {
      return isReplaced(policy, colPol.referencedTable(), colPol.referencedColumn(), visited);
    }
    return replacesValue(colPol);
  }

  /**
   * Fail-closed guard for a {@code FOREIGN_KEY} with no declared {@code references} (SPEC §7.2,
   * §4.1). A <em>single-column</em> FK is resolved at load time via the policy-declared {@code
   * referencedTable}/{@code referencedColumn} ({@code TableTransformLoadStage.buildFkTransformer}),
   * not structurally, so without this check a missing block surfaces only as a {@code
   * NullPointerException} from the key-translation store mid-load. A composite FK is resolved
   * purely structurally from the discovered constraint and consults no policy field, so it is
   * exempt - checking {@link SchemaInspector.ForeignKeyConstraint#isComposite} the same way {@code
   * buildFkTransformer} does keeps this check and that resolution logic in lock-step.
   */
  private void validateForeignKeyReferences(
      SchemaInspector.TableMetadata table,
      String column,
      ColumnPolicy colPol,
      java.util.Map<String, SchemaInspector.TableMetadata> metadataByName,
      List<String> failures) {

    boolean composite =
        table.foreignKeyConstraints().stream()
            .anyMatch(fk -> fk.isComposite() && fk.childColumns().contains(column));
    if (composite) {
      return;
    }
    if (colPol.referencedTable() != null && colPol.referencedColumn() != null) {
      return;
    }

    // Best-effort suggestion, exactly as ScaffoldCommand.writeRoleStub already offers: the
    // parent table is structurally known either way; the parent column is only offered when
    // the parent has a single-column PK to point at unambiguously.
    String suggestion = "";
    String parentTable = table.foreignKeys().get(column);
    if (parentTable != null) {
      SchemaInspector.TableMetadata parent = metadataByName.get(parentTable);
      if (parent != null && parent.primaryKeyColumns().size() == 1) {
        suggestion =
            " (Suggestion: references: { table: "
                + parentTable
                + ", column: "
                + parent.primaryKeyColumns().get(0)
                + " })";
      } else {
        suggestion =
            " (Suggestion: the table is "
                + parentTable
                + "; check which of its columns this one points to)";
      }
    }
    failures.add(
        "FOREIGN_KEY column '"
            + column
            + "' in table '"
            + table.tableName()
            + "' does not declare a references block, the table and column it points to, e.g."
            + " references: { table: ..., column: ... }"
            + suggestion
            + ".");
  }

  /**
   * Fail-closed guard for {@code SYNTHESISE}-by-type (SPEC Appendix B, ADR-0031): a {@code
   * QUASI_ID} or distinguishing {@code SENSITIVE} column that is synthesised (its strategy is
   * {@code SYNTHESISE}, or absent - the default) from a source type with no built-in
   * <em>fictional</em> generator, and with no typed {@code directIdStrategy} hint, would silently
   * fall back to shape-preserving fabrication with no fictionality guarantee - the same
   * unmade-decision problem ADR-0029 already closed for {@code DIRECT_ID}. That is forbidden; the
   * issue is appended to {@code failures} rather than thrown immediately - see {@link
   * #validateTablePolicy}. A temporal type ({@link #isTemporalType}) has a type-matched shift
   * primitive and needs no hint; a character type ({@link #isCharacterType}) shape-preserves only,
   * so it always needs one; anything else has no mapping at all and always needs one.
   */
  private void validateSynthesiseType(
      SchemaInspector.TableMetadata table,
      String column,
      ColumnPolicy colPol,
      List<String> failures) {
    QuasiIdStrategy strategy = colPol.quasiIdStrategy();
    boolean synthesise = strategy == null || strategy == QuasiIdStrategy.SYNTHESISE;
    if (!synthesise || colPol.directIdStrategy() != null) {
      return; // jitter modes, or an explicit typed hint, are always fine
    }
    Integer sqlType = table.columnTypes() == null ? null : table.columnTypes().get(column);
    if (sqlType == null || isTemporalType(sqlType)) {
      return;
    }
    if (isCharacterType(sqlType)) {
      failures.add(
          colPol.role()
              + " column '"
              + column
              + "' in table '"
              + table.tableName()
              + "' uses SYNTHESISE on text, so it also needs a directIdStrategy, the kind of"
              + " value to replace it with: "
              + generatorChoices()
              + ". SHAPE_PRESERVING keeps the shape of the original, so its values may look real.");
    } else {
      failures.add(
          colPol.role()
              + " column '"
              + column
              + "' in table '"
              + table.tableName()
              + "' uses SYNTHESISE but its type ("
              + jdbcTypeName(sqlType)
              + ") is neither text nor a date, so it also needs a directIdStrategy, the kind of"
              + " value to replace it with: "
              + generatorChoices()
              + ". To empty the column instead, use role SENSITIVE with distinguishing: true and"
              + " redactionStrategy: CLEAR.");
    }
  }

  /**
   * Fail-closed guard for a jitter strategy on a column that holds no date: the load stage can only
   * shift a temporal value, so any other value would reach the target unchanged - a real
   * quasi-identifier surviving (SPEC §2.1, §7.2).
   */
  private void validateJitterType(
      SchemaInspector.TableMetadata table,
      String column,
      ColumnPolicy colPol,
      List<String> failures) {
    QuasiIdStrategy strategy = colPol.quasiIdStrategy();
    if (strategy == null || strategy == QuasiIdStrategy.SYNTHESISE) {
      return;
    }
    Integer sqlType = table.columnTypes() == null ? null : table.columnTypes().get(column);
    if (sqlType == null || isTemporalType(sqlType)) {
      return;
    }
    failures.add(
        "column '"
            + column
            + "' in table '"
            + table.tableName()
            + "' uses quasiIdStrategy: "
            + strategy
            + ", which only works on a date or timestamp, but its type is "
            + jdbcTypeName(sqlType)
            + ". Use quasiIdStrategy: SYNTHESISE instead.");
  }

  /**
   * Fail-closed guard for a {@code coherenceGroup} on a column that is not moved by {@code
   * JITTER_DAYS}. Only that strategy uses a shared delta, so with any other the dates the author
   * linked would move separately and could end up in the wrong order (SPEC §4.2).
   */
  private static void validateCoherenceGroup(
      SchemaInspector.TableMetadata table,
      String column,
      ColumnPolicy colPol,
      List<String> failures) {
    if (colPol.coherenceGroup() == null || usesCoherenceGroup(colPol)) {
      return;
    }
    failures.add(
        "column '"
            + column
            + "' in table '"
            + table.tableName()
            + "' has a coherenceGroup, which only works with quasiIdStrategy: JITTER_DAYS on a"
            + " column that is replaced. Dates in the group would not move together. Use"
            + " quasiIdStrategy: JITTER_DAYS, or remove coherenceGroup if the dates need not stay"
            + " in order.");
  }

  /** Whether the load stage moves this column by its group's shared delta. */
  static boolean usesCoherenceGroup(ColumnPolicy colPol) {
    return colPol.coherenceGroup() != null
        && colPol.quasiIdStrategy() == QuasiIdStrategy.JITTER_DAYS
        && (colPol.role() == ColumnRole.QUASI_ID
            || (colPol.role() == ColumnRole.SENSITIVE
                && Boolean.TRUE.equals(colPol.distinguishing())
                && colPol.redactionStrategy() == null));
  }

  /**
   * Fail-closed guard for columns of one table that share a {@code coherenceGroup} but not a {@code
   * jitterDays}. The delta is drawn from the column's own window, so different windows give
   * different deltas for the same row (SPEC §4.2).
   */
  private static void validateCoherenceWindows(
      SchemaInspector.TableMetadata table, TablePolicy tablePolicy, List<String> failures) {
    java.util.Map<String, java.util.Map<String, Integer>> windows = new java.util.TreeMap<>();
    for (String column : table.columns()) {
      tablePolicy
          .column(column)
          .filter(SchemaDiscoveryStage::usesCoherenceGroup)
          .ifPresent(colPol ->
              windows
                  .computeIfAbsent(
                      colPol.coherenceGroup(), group -> new java.util.LinkedHashMap<>())
                  .put(column, TableTransformLoadStage.jitterWindow(colPol)));
    }
    windows.forEach((group, days) -> {
      if (new java.util.HashSet<>(days.values()).size() > 1) {
        failures.add(
            "table '"
                + table.tableName()
                + "' has different jitterDays within coherenceGroup '"
                + group
                + "' ("
                + days.entrySet().stream()
                    .map(e -> e.getKey() + ": " + e.getValue())
                    .collect(java.util.stream.Collectors.joining(", "))
                + "), so the dates would not move together. Give every column in the group the same"
                + " jitterDays.");
      }
    });
  }

  /**
   * Fail-closed guard for a redaction that would write null to a column that does not accept it,
   * which would otherwise end the run part-way through the load.
   */
  private static void validateRedactionFits(
      SchemaInspector.TableMetadata table,
      String column,
      ColumnPolicy colPol,
      List<String> failures) {
    Integer sqlType = table.columnTypes() == null ? null : table.columnTypes().get(column);
    if (!table.notNullColumns().contains(column)
        || !TableTransformLoadStage.redactsToNull(colPol.redactionStrategy(), sqlType)) {
      return;
    }
    String remedy;
    if (table.foreignKeyToOtherSchema(column).isPresent()) {
      remedy =
          "Use role PAYLOAD to keep the real key, if the target's copy of the table it points to"
              + " has the same keys.";
    } else if (table.foreignKeys().containsKey(column)) {
      remedy = "It is a foreign key, so use role FOREIGN_KEY.";
    } else if (table.primaryKeyColumns().contains(column)) {
      remedy = "It is part of the primary key, so use role PRIMARY_KEY.";
    } else if (table.uniqueCandidateKeys().contains(column)) {
      remedy = "Its values must be unique, so use role UNIQUE_CANDIDATE_KEY.";
    } else if (sqlType == null || TableTransformLoadStage.hasRedactedConstant(sqlType)) {
      remedy = "Use redactionStrategy: CONSTANT, which writes the same placeholder in every row.";
    } else {
      remedy =
          "There is no placeholder for its type ("
              + jdbcTypeName(sqlType)
              + "), so either allow nulls in it in both databases, or leave the table out of the"
              + " policy.";
    }
    failures.add(
        "column '"
            + column
            + "' in table '"
            + table.tableName()
            + "' would be emptied by redactionStrategy: "
            + colPol.redactionStrategy()
            + ", but it does not allow nulls. "
            + remedy);
  }

  /** Whether a role is reserved: it has no transformation yet (SPEC §4.1). */
  private static boolean isReserved(ColumnRole role) {
    return switch (role) {
      case BIOMETRIC_MEDIA, SPATIAL_GEOMETRY, ARRAY_ELEMENT, NETWORK_INET, JSON_DOCUMENT -> true;
      default -> false;
    };
  }

  /**
   * Whether a source SQL type has a type-matched {@code SYNTHESISE} shift primitive (SPEC Appendix
   * B) that needs no {@code directIdStrategy} hint.
   */
  private static boolean isTemporalType(int sqlType) {
    return switch (sqlType) {
      case java.sql.Types.DATE, java.sql.Types.TIMESTAMP, java.sql.Types.TIMESTAMP_WITH_TIMEZONE ->
          true;
      default -> false;
    };
  }

  /**
   * Whether a source SQL type only has shape-preserving (format-preserving, not fictional) {@code
   * SYNTHESISE} fabrication (SPEC Appendix B) absent a {@code directIdStrategy} hint - so a hint is
   * always required (ADR-0031).
   */
  private static boolean isCharacterType(int sqlType) {
    return switch (sqlType) {
      case java.sql.Types.VARCHAR,
          java.sql.Types.CHAR,
          java.sql.Types.LONGVARCHAR,
          java.sql.Types.NVARCHAR,
          java.sql.Types.NCHAR,
          java.sql.Types.LONGNVARCHAR ->
          true;
      default -> false;
    };
  }

  /** The values a setting accepts, for a message that says what to write. */
  private static <E extends Enum<E>> String choices(E[] values) {
    return java.util.Arrays.stream(values)
        .map(E::name)
        .collect(java.util.stream.Collectors.joining(", "));
  }

  private static String generatorChoices() {
    return java.util.Arrays.stream(DirectIdStrategy.values())
        .map(DirectIdStrategy::policyName)
        .collect(java.util.stream.Collectors.joining(", "));
  }

  /** The JDBC type name for a {@link java.sql.Types} code, for a readable fail-closed message. */
  private static String jdbcTypeName(int sqlType) {
    try {
      return java.sql.JDBCType.valueOf(sqlType).getName();
    } catch (IllegalArgumentException e) {
      return "type " + sqlType;
    }
  }
}
