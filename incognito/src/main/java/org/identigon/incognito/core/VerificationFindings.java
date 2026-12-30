package org.identigon.incognito.core;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import org.identigon.incognito.api.AnonymisationReport.LintFinding;
import org.identigon.incognito.api.AnonymisationReport.StructuralUniquenessFinding;
import org.identigon.incognito.api.AnonymisationReport.SurvivalFinding;

/**
 * What the checks of {@link VerificationStage} have found so far.
 *
 * @param failures the messages that fail the run, in the order found
 * @param warnings the messages that do not
 * @param failedTables the tables with at least one failure
 * @param fictionalityVerifiedColumns {@code table.column} of each column whose typed fictionality
 *     check ran and passed (SPEC §4.3); a column with no such check is never in it
 * @param survival evidence of source values found in the target, for the DPIA report (SPEC §4.3)
 * @param lint evidence of misdeclared columns, for the DPIA report (SPEC §4.1)
 * @param structural evidence of rows singled out by structure, for the DPIA report (SPEC §2.4)
 */
record VerificationFindings(
    List<String> failures,
    List<String> warnings,
    Set<String> failedTables,
    Set<String> fictionalityVerifiedColumns,
    List<SurvivalFinding> survival,
    List<LintFinding> lint,
    List<StructuralUniquenessFinding> structural) {

  /** Starts with nothing found. */
  VerificationFindings() {
    this(
        new ArrayList<>(),
        new ArrayList<>(),
        new HashSet<>(),
        new HashSet<>(),
        new ArrayList<>(),
        new ArrayList<>(),
        new ArrayList<>());
  }

  /** Records a failure and the table it is in. */
  void fail(String table, String message) {
    failures.add(message);
    failedTables.add(table);
  }
}
