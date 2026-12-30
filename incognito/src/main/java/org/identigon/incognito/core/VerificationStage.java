package org.identigon.incognito.core;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;
import org.identigon.incognito.api.IncognitoException;
import org.identigon.incognito.api.PipelineContext;
import org.identigon.incognito.api.PipelineStage;
import org.identigon.incognito.engine.SchemaInspector;
import org.identigon.incognito.engine.TableDependencyGraph;

/**
 * Stage 4: Verifies the target database after loading.
 *
 * <ul>
 *   <li>Referential integrity: no dangling FK references.
 *   <li>Fictionality: a DIRECT_ID (or QUASI_ID SYNTHESISE carrying the same {@code
 *       directIdStrategy} hint, ADR-0031) column is checked per its typed strategy - email columns
 *       use RFC 2606 reserved domains; postcode columns use the guaranteed-fictional inward-code
 *       letter; domain/URL columns use RFC 2606 reserved domains/TLDs; National Insurance number
 *       (NINO) columns use the guaranteed-fictional QQ prefix; NHS number columns use the reserved
 *       999 test-range prefix; passport number columns use the structurally-impossible ZZ prefix;
 *       driving licence number columns use the zero-letter-surname 99999 block. A column with no
 *       typed check (e.g. {@code ALTEREGO_GENERIC}) is never marked fictionality-verified - see
 *       {@link
 *       org.identigon.incognito.api.AnonymisationReport.ColumnAction#fictionalityVerified()}.
 *   <li>Misdeclaration lint (SPEC §4.1): cross-checks every {@code SENSITIVE distinguishing: false}
 *       column's real {@code COUNT(DISTINCT)} against {@code maxCategoricalCardinality}.
 *   <li>Per-period volume tolerance (SPEC §4.2, Appendix D): for temporal QUASI_ID columns,
 *       verifies that monthly/yearly bucket counts in the target match the source within ±2% (min
 *       ±1 row).
 *   <li>Source-value survival: for DIRECT_ID columns, verifies that no real source value survived
 *       in the target (a sanity net beyond the email-domain check).
 *   <li>Structural-uniqueness findings (SPEC §2.4, opt-in via {@code structuralUniqueness}):
 *       per-FK-edge relational fingerprints - a parent row singled out by its count of referencing
 *       child rows.
 * </ul>
 */
public final class VerificationStage implements PipelineStage {

  /** Creates a verification stage. */
  public VerificationStage() {}

  /** In the order they run, which is the order their messages appear in. */
  private static final List<VerificationCheck> CHECKS =
      List.of(
          new ForeignKeyCheck(),
          new FictionalityCheck(),
          new DistinguishingLintCheck(),
          new PeriodVolumeCheck(),
          new SurvivalCheck(),
          new StructuralUniquenessCheck());

  @Override
  @SuppressWarnings("unchecked")
  public StageResult process(PipelineContext context) throws IncognitoException {
    List<SchemaInspector.TableMetadata> allMetadata =
        (List<SchemaInspector.TableMetadata>)
            context.attributes().get(SchemaDiscoveryStage.ATTR_TABLE_METADATA);
    TableDependencyGraph.TopologicalExecutionPlan plan =
        (TableDependencyGraph.TopologicalExecutionPlan)
            context.attributes().get(SchemaDiscoveryStage.ATTR_EXECUTION_PLAN);

    if (allMetadata == null || plan == null) {
      throw new IncognitoException.ConfigException(
          "SchemaDiscoveryStage must run before VerificationStage");
    }

    Map<String, SchemaInspector.TableMetadata> metadataByName =
        allMetadata.stream()
            .collect(Collectors.toMap(SchemaInspector.TableMetadata::tableName, m -> m));

    VerificationFindings findings = new VerificationFindings();
    for (VerificationCheck check : CHECKS) {
      check.check(context, plan.sequentialTableOrder(), metadataByName, findings);
    }

    // Record which in-policy tables hit no verification failure (dangling FK, a fictionality
    // check, or a hard survival failure) - the table-level "no problem found" signal the DPIA
    // report reads as TableReport.fictionalityVerified. It is coarser than the name suggests: a
    // table with every check passing still reports true even if it also has an ALTEREGO_GENERIC
    // column no check ever covers - fictionalityVerifiedColumns below is the precise, per-column
    // answer to "was THIS column's fictionality actually verified" (AnonymisationReportBuilder
    // reads both attributes).
    List<String> verifiedTables = new ArrayList<>();
    for (String tableName : plan.sequentialTableOrder()) {
      if (context.policy().table(tableName).isPresent()
          && !findings.failedTables().contains(tableName)) {
        verifiedTables.add(tableName);
      }
    }
    context.attributes().put("incognito.verification.verifiedTables", verifiedTables);
    context
        .attributes()
        .put(
            AnonymisationReportBuilder.ATTR_FICTIONALITY_VERIFIED_COLUMNS,
            findings.fictionalityVerifiedColumns());
    context
        .attributes()
        .put(AnonymisationReportBuilder.ATTR_SURVIVAL_FINDINGS, findings.survival());
    context.attributes().put(AnonymisationReportBuilder.ATTR_LINT_FINDINGS, findings.lint());
    context
        .attributes()
        .put(AnonymisationReportBuilder.ATTR_STRUCTURAL_FINDINGS, findings.structural());

    // Build the result message.
    if (!findings.failures().isEmpty()) {
      String msg = "Verification FAILED:\n  " + String.join("\n  ", findings.failures());
      if (!findings.warnings().isEmpty()) {
        msg += "\nWarnings:\n  " + String.join("\n  ", findings.warnings());
      }
      return new StageResult("VerificationStage", false, findings.failures().size(), msg);
    }

    String msg = "All verifications passed";
    if (!findings.warnings().isEmpty()) {
      msg += "\nWarnings:\n  " + String.join("\n  ", findings.warnings());
    }
    return new StageResult("VerificationStage", true, findings.warnings().size(), msg);
  }
}
