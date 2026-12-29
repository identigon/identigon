package org.identigon.incognito.core;

import java.time.Duration;
import java.util.Arrays;
import java.util.List;
import org.identigon.alterego.AlterEgo;
import org.identigon.incognito.api.IncognitoException;
import org.identigon.incognito.api.IncognitoPipeline;
import org.identigon.incognito.api.PipelineContext;
import org.identigon.incognito.api.PipelineResult;
import org.identigon.incognito.api.PipelineStage;

/**
 * The default {@link IncognitoPipeline}: runs the configured stages in order, then destroys the
 * salt - Incognito's own copy and the AlterEgo clone - on completion, on both success and failure.
 */
public final class DefaultIncognitoPipeline implements IncognitoPipeline {

  private final PipelineContext context;
  private final List<PipelineStage> stages;
  private final byte[] saltToClear;

  /**
   * Creates a pipeline over the given context and stages.
   *
   * @param context the shared pipeline context
   * @param stages the stages to run, in order
   * @param saltToClear Incognito's own salt copy to zero on completion (may be {@code null})
   */
  public DefaultIncognitoPipeline(
      PipelineContext context, List<PipelineStage> stages, byte[] saltToClear) {
    this.context = context;
    this.stages = List.copyOf(stages);
    this.saltToClear = saltToClear;
  }

  @Override
  // Not a try-with-resources candidate: the AlterEgo clone must be closed AFTER
  // IncognitoCleanUpHandler.compensate() runs in the catch below (compensation needs a still-live
  // pipeline), which try-with-resources cannot express -- it closes resources before the catch
  // clause runs, reordering the salt destruction ahead of compensation.
  @SuppressWarnings("PMD.UseTryWithResources")
  public PipelineResult execute() throws IncognitoException {
    long startNanos = System.nanoTime();
    try {
      java.util.List<PipelineStage.StageResult> stageResults = new java.util.ArrayList<>();
      for (PipelineStage stage : stages) {
        stageResults.add(stage.process(context));
      }

      long rowsLoaded =
          stageResults.stream()
              .filter(r -> "TableTransformLoadStage".equals(r.stageName()))
              .mapToLong(PipelineStage.StageResult::processedCount)
              .sum();
      int tablesProcessed =
          stageResults.stream()
              .filter(r -> "SchemaDiscoveryStage".equals(r.stageName()))
              .mapToInt(r -> (int) r.processedCount())
              .findFirst()
              .orElse(0);

      // Overall success reflects every stage: a VerificationStage that reports failures
      // (dangling FK, surviving source value, fictionality violation) must fail the run,
      // not be silently swallowed while the report still records the failed StageResult.
      boolean overallSuccess = stageResults.stream().allMatch(PipelineStage.StageResult::success);

      return new PipelineResult(
          overallSuccess,
          rowsLoaded,
          tablesProcessed,
          Duration.ofNanos(System.nanoTime() - startNanos),
          org.identigon.incognito.core.AnonymisationReportBuilder.build(context, stageResults));
    } catch (IncognitoException e) {
      throw IncognitoCleanUpHandler.compensate(context).map(note -> withNote(e, note)).orElse(e);
    } catch (Exception e) {
      String message = "Pipeline execution failed";
      throw new IncognitoException(
          IncognitoCleanUpHandler.compensate(context)
              .map(note -> message + "\n" + note)
              .orElse(message),
          e);
    } catch (Error e) {
      // Running out of memory, for example. Tables already committed must not outlive the run.
      IncognitoCleanUpHandler.compensate(context)
          .ifPresent(note -> e.addSuppressed(new IncognitoException(note)));
      throw e;
    } finally {
      SourceSnapshot.release(context);
      if (saltToClear != null) {
        Arrays.fill(saltToClear, (byte) 0);
      }
      // Destroy AlterEgo's own defensive salt clone too (SPEC §5.1/§8.1): clearing the raw
      // bytes above does not touch the copy AlterEgo holds internally, which would otherwise
      // outlive the run until GC. close() zeroes it and disables the instance.
      AlterEgo alterEgo = context.alterEgo();
      if (alterEgo != null) {
        alterEgo.close();
      }
    }
  }

  /** The same failure, of the same type, with a sentence added to its message. */
  private static IncognitoException withNote(IncognitoException e, String note) {
    String message = e.getMessage() + "\n" + note;
    Throwable cause = e.getCause();
    IncognitoException noted =
        switch (e) {
          case IncognitoException.ConfigException _ ->
              new IncognitoException.ConfigException(message, cause);
          case IncognitoException.SchemaException _ ->
              new IncognitoException.SchemaException(message, cause);
          case IncognitoException.ConstraintException _ ->
              new IncognitoException.ConstraintException(message, cause);
          case IncognitoException.StoreException _ ->
              new IncognitoException.StoreException(message, cause);
          default -> new IncognitoException(message, e);
        };
    noted.setStackTrace(e.getStackTrace());
    for (Throwable suppressed : e.getSuppressed()) {
      noted.addSuppressed(suppressed);
    }
    return noted;
  }
}
