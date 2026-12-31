package com.taskScheduller.actions;

import io.micrometer.tracing.Span;
import io.micrometer.tracing.Tracer;
import io.micrometer.tracing.propagation.Propagator;

import java.util.function.BiConsumer;

/**
 * Writes the headers that carry the current trace (W3C {@code traceparent}, and {@code tracestate}
 * when set) into an outgoing request, so the receiver of an HTTP action can join the same trace.
 *
 * <p>A small interface instead of using {@link Tracer} and {@link Propagator} directly: the HTTP
 * executor stays testable without a tracing setup, and works unchanged when tracing is off.
 */
@FunctionalInterface
public interface TraceHeaders {

    /** Adds nothing: tracing is not configured. */
    TraceHeaders NONE = setter -> {
    };

    /** Calls {@code setter} once per trace header of the current span; does nothing without a span. */
    void inject(BiConsumer<String, String> setter);

    /** Headers of the tracer's current span; {@link #NONE} when either bean is missing. */
    static TraceHeaders of(Tracer tracer, Propagator propagator) {
        if (tracer == null || propagator == null) {
            return NONE;
        }

        return setter -> {
            Span span = tracer.currentSpan();

            if (span != null) {
                propagator.inject(span.context(), setter, (carrier, key, value) -> carrier.accept(key, value));
            }
        };
    }
}
