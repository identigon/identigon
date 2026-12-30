package org.identigon.incognito.core;

import java.util.UUID;
import org.identigon.incognito.api.SurrogateStrategy;
import org.identigon.incognito.policy.ColumnPolicy;

/** Makes the transformers for {@code PRIMARY_KEY} columns. */
final class PrimaryKeyTransformers {

  private PrimaryKeyTransformers() {}

  static ColumnTransformer buildPkTransformer(ColumnPolicy colPolicy) {
    SurrogateStrategy strategy = colPolicy.surrogateStrategy();
    if (strategy == null) {
      strategy = SurrogateStrategy.SEQUENTIAL_LONG;
    }

    return switch (strategy) {
      case SEQUENTIAL_LONG -> (value, sqlType, row) -> row.counter().getAndIncrement();
      case UUID_V4 -> (value, sqlType, row) -> UUID.randomUUID();
      case PASSTHROUGH_SURROGATE -> ColumnTransformer.PASSTHROUGH;
    };
  }
}
