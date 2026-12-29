package org.identigon.incognito.benchmark;

import static org.junit.jupiter.api.Assertions.assertEquals;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.TestInstance;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.testcontainers.postgresql.PostgreSQLContainer;

/**
 * Runs {@link LargeVolumeBenchmark} at a small size, so that it still works when it is needed. It
 * asserts nothing about memory or speed. Requires Docker; skips gracefully otherwise.
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class LargeVolumeBenchmarkE2ETest {

  private static final long ROWS = 2500;

  private PostgreSQLContainer pg;

  @BeforeAll
  void setUp() {
    BenchmarkSupport.assumeDockerAvailable("large-volume");
    pg = LargeVolumeBenchmark.startPostgres();
  }

  @AfterAll
  void tearDown() {
    if (pg != null) {
      pg.stop();
    }
  }

  @ParameterizedTest
  @EnumSource
  void everyShapeClonesAndPassesVerification(LargeVolumeBenchmark.Shape shape) throws Exception {
    assertEquals(ROWS, LargeVolumeBenchmark.measure(pg, shape, ROWS, false).rows());
  }
}
