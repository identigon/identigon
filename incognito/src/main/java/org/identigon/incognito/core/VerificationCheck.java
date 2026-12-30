package org.identigon.incognito.core;

import java.util.List;
import java.util.Map;
import org.identigon.incognito.api.IncognitoException;
import org.identigon.incognito.api.PipelineContext;
import org.identigon.incognito.engine.SchemaInspector;

/** One of the checks that {@link VerificationStage} runs, in its order. */
@FunctionalInterface
interface VerificationCheck {

  /**
   * Runs the check and records what it finds.
   *
   * @param context the run's context
   * @param tables every table in the schema, parents first, whether or not the policy has it
   * @param metadataByName what discovery found in the source, by table name
   * @param findings where to record the findings; earlier checks may have added to it
   * @throws IncognitoException if the database cannot be queried, or the policy asks for the run to
   *     end at once on a finding
   */
  void check(
      PipelineContext context,
      List<String> tables,
      Map<String, SchemaInspector.TableMetadata> metadataByName,
      VerificationFindings findings)
      throws IncognitoException;
}
