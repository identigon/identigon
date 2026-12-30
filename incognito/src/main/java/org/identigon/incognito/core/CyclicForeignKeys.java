package org.identigon.incognito.core;

import java.sql.Connection;
import java.sql.SQLException;
import java.util.HashSet;
import java.util.List;
import org.identigon.incognito.api.IncognitoException;
import org.identigon.incognito.api.PipelineContext;
import org.identigon.incognito.engine.DialectHandler;
import org.identigon.incognito.engine.DialectHandler.DroppedForeignKey;

/**
 * Drops and recreates the target's foreign keys that form a loop. The first pass writes
 * placeholders that break them until the second pass, so they must not be enforced during the load.
 * A SUPERUSER target does this with {@code session_replication_role='replica'}; a non-superuser
 * table OWNER cannot, so instead the constraints are dropped for the load (owner-mode degraded
 * path, SPEC §9). A role that can do neither fails fast with a clear message.
 */
final class CyclicForeignKeys {

  /** Context attribute: the dropped foreign keys, until they are recreated. */
  static final String ATTR_DROPPED = "incognito.droppedForeignKeys";

  private CyclicForeignKeys() {}

  /**
   * Drops the foreign keys that refer to {@code cyclicTables}, if the target user cannot switch off
   * their enforcement.
   *
   * @return the dropped foreign keys, for {@link #recreate}; empty if none had to be dropped
   */
  static List<DroppedForeignKey> dropIfNeeded(PipelineContext context, List<String> cyclicTables) {
    if (cyclicTables.isEmpty()) {
      return List.of();
    }
    try (SchemaConnection target = SchemaConnection.target(context)) {
      if (target.dialect().canDeferCyclicForeignKeys(target.connection())) {
        return List.of();
      }
      List<DroppedForeignKey> dropped = drop(target.dialect(), target.connection(), cyclicTables);
      // Persist for compensation: a failed load must recreate the dropped constraints.
      context.attributes().put(ATTR_DROPPED, dropped);
      return dropped;
    } catch (SQLException e) {
      throw new IncognitoException.SchemaException(
          "Failed to probe target FK-suppression capability", e);
    }
  }

  private static List<DroppedForeignKey> drop(
      DialectHandler dialect, Connection target, List<String> cyclicTables) {
    List<DroppedForeignKey> dropped;
    try {
      dropped = dialect.dropForeignKeysReferencing(target, new HashSet<>(cyclicTables));
    } catch (SQLException e) {
      throw new IncognitoException.ConfigException(
          "These target tables have cyclic foreign keys (they form a loop): "
              + cyclicTables
              + ". Loading them means switching off foreign key checks, which the target user"
              + " is not allowed to do. Connect to the target as a superuser, or as the owner"
              + " of these tables.",
          e);
    }
    if (dropped.isEmpty()) {
      throw new IncognitoException.ConfigException(
          "These target tables have cyclic foreign keys (they form a loop): "
              + cyclicTables
              + ". Loading them means switching off foreign key checks, which needs a"
              + " superuser on this database. Connect to the target as a superuser.");
    }
    return dropped;
  }

  /** Recreates what {@link #dropIfNeeded} dropped, once the second pass has set every key. */
  static void recreate(PipelineContext context, List<DroppedForeignKey> dropped) {
    if (dropped.isEmpty()) {
      return;
    }
    try (SchemaConnection target = SchemaConnection.target(context)) {
      target.dialect().recreateForeignKeys(target.connection(), dropped);
      context.attributes().remove(ATTR_DROPPED);
    } catch (SQLException e) {
      throw new IncognitoException.ConstraintException(
          "Failed to recreate the foreign keys that were dropped from the target for the load", e);
    }
  }
}
