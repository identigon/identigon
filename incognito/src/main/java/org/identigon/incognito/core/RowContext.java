package org.identigon.incognito.core;

import java.util.concurrent.atomic.AtomicLong;
import org.identigon.alterego.RecordScope;
import org.identigon.incognito.api.PipelineContext;

/**
 * What a transformer can use besides the value itself. One is made for each row.
 *
 * @param source the source row
 * @param key the row's own source primary key, a {@code CompositeKey} if it has several columns, or
 *     {@code null}
 * @param scope the alterego scope in which the row's values agree with each other
 * @param counter the table's counter for new sequential keys
 * @param run the run's context
 */
record RowContext(
    SourceRow source, Object key, RecordScope scope, AtomicLong counter, PipelineContext run) {}
