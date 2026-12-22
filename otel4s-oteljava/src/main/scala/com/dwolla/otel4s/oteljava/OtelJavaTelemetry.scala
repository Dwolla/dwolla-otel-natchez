package com.dwolla.otel4s.oteljava

import org.typelevel.otel4s.context.ContextManager

/**
 * What `buildWithContextManager` returns: the providers `build` would have returned, and otel4s's
 * `ContextManager[F]` for the same SDK. Only this library constructs one. It's a final class with a private
 * constructor, so later versions can add accessors without breaking binary compatibility.
 *
 * @tparam P exactly what `build` returns for the enabled signals: `TracerProvider[F]`, `MeterProvider[F]`, or
 *           `(TracerProvider[F], MeterProvider[F])`, tracer first
 *
 * @param providers exactly what `build` would have returned for the enabled signals
 * @param contextManager reads and restores the context the SDK's tracers and meters use, for libraries that need
 *                       otel4s's `ContextManager`
 */
final class OtelJavaTelemetry[F[_], P] private (val providers: P, val contextManager: ContextManager[F])

object OtelJavaTelemetry {
  private[oteljava] def apply[F[_], P](providers: P, contextManager: ContextManager[F]): OtelJavaTelemetry[F, P] =
    new OtelJavaTelemetry(providers, contextManager)
}
