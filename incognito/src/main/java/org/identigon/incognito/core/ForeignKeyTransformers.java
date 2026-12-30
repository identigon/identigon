package org.identigon.incognito.core;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.identigon.incognito.api.CompositeKey;
import org.identigon.incognito.api.IncognitoException;
import org.identigon.incognito.engine.SchemaInspector;
import org.identigon.incognito.policy.ColumnPolicy;

/** Makes the transformers for {@code FOREIGN_KEY} columns. */
final class ForeignKeyTransformers {

  private ForeignKeyTransformers() {}

  static ColumnTransformer buildFkTransformer(
      String columnName,
      ColumnPolicy colPolicy,
      SchemaInspector.TableMetadata tableMeta,
      Map<String, SchemaInspector.TableMetadata> metadataByName,
      List<String> cyclicTables) {

    // Is this column part of a COMPOSITE foreign key?
    SchemaInspector.ForeignKeyConstraint composite = null;
    for (SchemaInspector.ForeignKeyConstraint fk : tableMeta.foreignKeyConstraints()) {
      if (fk.isComposite() && fk.childColumns().contains(columnName)) {
        composite = fk;
        break;
      }
    }

    return composite == null
        ? singleColumn(columnName, colPolicy, tableMeta, cyclicTables)
        : composite(columnName, composite, tableMeta, metadataByName, cyclicTables);
  }

  private static ColumnTransformer singleColumn(
      String columnName,
      ColumnPolicy colPolicy,
      SchemaInspector.TableMetadata tableMeta,
      List<String> cyclicTables) {
    // Single-column FK: look up the parent's surrogate directly. A null referencedTable is
    // normally already caught by SchemaDiscoveryStage.validateTablePolicy, fail-closed,
    // before any row is touched - this is a defence-in-depth guard for the rare caller that
    // builds an AnonymisationPolicy by hand and skips that stage, so a missing reference
    // still fails with a named diagnostic instead of an NPE inside the key-translation store
    // (ConcurrentHashMap.get(null) calling key.hashCode()).
    String referencedTable = colPolicy.referencedTable();
    if (referencedTable == null) {
      throw new IncognitoException.ConstraintException(
          "FOREIGN_KEY column '"
              + columnName
              + "' in table '"
              + tableMeta.tableName()
              + "' has no references declared. Add the table and column it points to.");
    }
    return (value, sqlType, row) -> {
      if (value == null) {
        return null;
      }
      Optional<Object> mapped = row.run().keyStore().get(referencedTable, value);
      if (mapped.isPresent()) {
        return mapped.get();
      }
      if (cyclicTables.contains(referencedTable)) {
        throw new CyclicFkException(referencedTable, value);
      }
      // Name the column, never the value: a key can be PII (SPEC §7.3).
      throw new IncognitoException.ConstraintException(
          "No key translation for a value of FOREIGN_KEY column '"
              + columnName
              + "' in table '"
              + tableMeta.tableName()
              + "': no row with that key was loaded into referenced table '"
              + referencedTable
              + "'");
    };
  }

  private static ColumnTransformer composite(
      String columnName,
      SchemaInspector.ForeignKeyConstraint composite,
      SchemaInspector.TableMetadata tableMeta,
      Map<String, SchemaInspector.TableMetadata> metadataByName,
      List<String> cyclicTables) {
    // Composite FK: order the child columns to match the parent's PK column order, so the lookup
    // CompositeKey aligns with how the parent recorded its CompositeKey -> CompositeKey mapping
    // (the key-translation store only ever records a PK -> surrogate-PK mapping, Appendix C).
    String parentTable = composite.parentTable();
    SchemaInspector.TableMetadata parentMeta = metadataByName.get(parentTable);
    if (parentMeta == null) {
      throw new IncognitoException.ConstraintException(
          "Composite FK on '"
              + tableMeta.tableName()
              + "' references table '"
              + parentTable
              + "', which was not found in the discovered schema.");
    }
    List<String> parentPk = parentMeta.primaryKeyColumns();

    // The composite FK is only resolvable via the key-translation store if it targets the
    // parent's PRIMARY KEY exactly - as a set; declaration ORDER may still differ, reconciled
    // below. A composite FK that instead references some other UNIQUE constraint (narrower than
    // the PK, wider than it, or simply a different column set) has no stored mapping to look up
    // at all: resolving only the columns that happen to overlap would silently drop or misindex
    // the rest, rather than the previous check's narrower "does it cover every PK column", which
    // missed exactly that wider-than-PK case. Fail loud here, once, rather than per row -
    // SPEC §7.2 fail-closed.
    if (!new HashSet<>(parentPk).equals(new HashSet<>(composite.parentColumns()))) {
      throw new IncognitoException.ConstraintException(
          "Composite FK on '"
              + tableMeta.tableName()
              + "' references "
              + composite.parentColumns()
              + " on table '"
              + parentTable
              + "', which is not exactly that table's primary key "
              + parentPk
              + ". A foreign key over several columns is only supported when it points to"
              + " the whole primary key.");
    }

    List<String> orderedChildCols = new ArrayList<>();
    for (String pcol : parentPk) {
      // Every pcol is guaranteed present in composite.parentColumns() by the set-equality check
      // above, so indexOf is always >= 0 here.
      int idx = composite.parentColumns().indexOf(pcol);
      orderedChildCols.add(composite.childColumns().get(idx));
    }
    int thisIdx = orderedChildCols.indexOf(columnName);

    return (value, sqlType, row) -> {
      if (value == null) {
        return null;
      }
      Object[] lookupVals = new Object[orderedChildCols.size()];
      for (int i = 0; i < orderedChildCols.size(); i++) {
        String c = orderedChildCols.get(i);
        lookupVals[i] = row.source().value(c);
        // A sibling FK column is null on THIS row even though the whole composite FK is
        // schema-complete (checked above) - a partial-null composite FK value (valid under
        // SQL's default MATCH SIMPLE semantics). Leave this column's own value as-is; it is
        // not a surrogate-translatable reference if its siblings aren't all present either.
        if (lookupVals[i] == null) {
          return value;
        }
      }
      CompositeKey lookup = new CompositeKey(lookupVals);
      Optional<Object> mapped = row.run().keyStore().get(parentTable, lookup);
      if (mapped.isPresent() && mapped.get() instanceof CompositeKey ck) {
        return ck.components()[thisIdx];
      }
      if (cyclicTables.contains(parentTable)) {
        throw new IncognitoException.ConstraintException(
            "Composite FK on '"
                + tableMeta.tableName()
                + "' references cyclic table '"
                + parentTable
                + "'. A composite foreign key to a table in a cyclic loop is not supported yet.");
      }
      throw new IncognitoException.ConstraintException(
          "No key translation for a value of composite FOREIGN_KEY "
              + orderedChildCols
              + " in table '"
              + tableMeta.tableName()
              + "': no row with that key was loaded into referenced table '"
              + parentTable
              + "'");
    };
  }

  /** The row that a value refers to is not loaded yet, so the second pass must set the key. */
  static final class CyclicFkException extends RuntimeException {
    final String referencedTable;
    final Object sourceFkValue;

    CyclicFkException(String referencedTable, Object sourceFkValue) {
      super(null, null, false, false); // Don't build stack trace for performance
      this.referencedTable = referencedTable;
      this.sourceFkValue = sourceFkValue;
    }
  }
}
