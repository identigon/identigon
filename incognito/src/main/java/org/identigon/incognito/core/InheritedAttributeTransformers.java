package org.identigon.incognito.core;

import java.util.ArrayDeque;
import java.util.Deque;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import org.identigon.incognito.api.ColumnRole;
import org.identigon.incognito.api.IncognitoException;
import org.identigon.incognito.api.PipelineContext;
import org.identigon.incognito.engine.SchemaInspector;
import org.identigon.incognito.policy.AnonymisationPolicy;
import org.identigon.incognito.policy.ColumnPolicy;
import org.identigon.incognito.policy.TablePolicy;

/** Makes the transformers for {@code INHERITED_ATTRIBUTE} columns. */
final class InheritedAttributeTransformers {

  private InheritedAttributeTransformers() {}

  /**
   * Cascade-store attribute-name prefix under which a row's source FK ids are published for
   * ancestor walking.
   */
  static final String LINK_PREFIX = "@fk:";

  /** A source row, by its table and primary key. */
  private record SourceRowId(String table, Object id) {}

  static ColumnTransformer buildInheritedTransformer(
      String columnName,
      ColumnPolicy colPolicy,
      SchemaInspector.TableMetadata tableMeta,
      Map<String, SchemaInspector.TableMetadata> metadataByName) {
    String derivedTable = colPolicy.derivedFromTable();
    String derivedColumn = colPolicy.derivedFromColumn();
    if (derivedTable == null || derivedColumn == null) {
      throw new IncognitoException.ConfigException(
          "INHERITED_ATTRIBUTE column '"
              + columnName
              + "' in table '"
              + tableMeta.tableName()
              + "' needs derivedFrom, the table and column it is a copy of.");
    }
    return (value, sqlType, row) ->
        resolveInheritedValue(
            row.run(),
            metadataByName,
            tableMeta.tableName(),
            row.key(),
            derivedTable,
            derivedColumn,
            columnName);
  }

  /**
   * The set of {@code "table column"} keys naming every column that is the SOURCE of some {@code
   * INHERITED_ATTRIBUTE} elsewhere in the policy - the columns whose fabricated value a descendant
   * will inherit, so a parent must publish them (SPEC §6.1).
   */
  static Set<String> computePublishTargets(AnonymisationPolicy policy) {
    Set<String> targets = new HashSet<>();
    for (TablePolicy table : policy.tables().values()) {
      for (ColumnPolicy col : table.columns().values()) {
        if (col.role() == ColumnRole.INHERITED_ATTRIBUTE
            && col.derivedFromTable() != null
            && col.derivedFromColumn() != null) {
          targets.add(col.derivedFromTable() + ' ' + col.derivedFromColumn());
        }
      }
    }
    return targets;
  }

  /**
   * Resolves an {@code INHERITED_ATTRIBUTE} by walking the child's FK chain (via published source
   * linkage) up to the declared root-ancestor table, then reading the ancestor's already-fabricated
   * value from the cascade store (SPEC §6.1). Fail-closed:
   *
   * <ul>
   *   <li>no reachable ancestor row (e.g. a nullable FK is null) -> {@code null} - nothing to leak;
   *   <li>two <em>distinct</em> ancestor rows reached (a genuine fork) -> {@link
   *       IncognitoException.ConstraintException};
   *   <li>ancestor reached but its value was never published (ordering/config error) -> {@code
   *       ConstraintException}.
   * </ul>
   *
   * It never silently passes the child's own real value through.
   */
  private static Object resolveInheritedValue(
      PipelineContext ctx,
      Map<String, SchemaInspector.TableMetadata> metadataByName,
      String startTable,
      Object startId,
      String targetTable,
      String targetColumn,
      String columnName)
      throws IncognitoException {

    if (startId == null) {
      return null;
    } // no PK to anchor the walk -> no ancestor

    Deque<SourceRowId> frontier = new ArrayDeque<>();
    frontier.add(new SourceRowId(startTable, startId));
    Set<SourceRowId> visited = new HashSet<>();
    Set<Object> ancestorIds = new LinkedHashSet<>();

    while (!frontier.isEmpty()) {
      SourceRowId current = frontier.poll();
      if (!visited.add(current)) {
        continue;
      } // cycle / diamond convergence guard
      String table = current.table();
      Object id = current.id();

      if (table.equals(targetTable)) {
        ancestorIds.add(id); // reached the declared ancestor - do not climb higher
        continue;
      }
      SchemaInspector.TableMetadata m = metadataByName.get(table);
      if (m == null) {
        continue;
      }
      for (Map.Entry<String, String> fk : m.foreignKeys().entrySet()) {
        Optional<Object> parentId = ctx.cascadeStore().get(table, id, LINK_PREFIX + fk.getKey());
        if (parentId.isPresent()) {
          frontier.add(new SourceRowId(fk.getValue(), parentId.get()));
        }
      }
    }

    if (ancestorIds.isEmpty()) {
      return null;
    }
    if (ancestorIds.size() > 1) {
      throw new IncognitoException.ConstraintException(
          "INHERITED_ATTRIBUTE '"
              + columnName
              + "' resolves to "
              + ancestorIds.size()
              + " distinct '"
              + targetTable
              + "' rows, so there is no single value to copy. Give the column its own role"
              + " instead, such as DIRECT_ID.");
    }
    Object ancestorId = ancestorIds.iterator().next();
    return ctx.cascadeStore()
        .get(targetTable, ancestorId, targetColumn)
        .orElseThrow(() ->
            new IncognitoException.ConstraintException(
                "INHERITED_ATTRIBUTE '"
                    + columnName
                    + "': ancestor value '"
                    + targetTable
                    + '.'
                    + targetColumn
                    + "' is missing for the row it is copied from. Check that the policy"
                    + " gives '"
                    + targetTable
                    + '.'
                    + targetColumn
                    + "' a role, and that the source value is not null."));
  }
}
