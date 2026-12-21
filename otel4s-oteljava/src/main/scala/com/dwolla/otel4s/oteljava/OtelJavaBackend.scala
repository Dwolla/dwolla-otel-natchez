package com.dwolla.otel4s.oteljava

import cats.effect.*
import cats.effect.std.{Dispatcher, Random}
import cats.effect.syntax.all.*
import cats.syntax.all.*
import com.dwolla.otel4s.*
import com.dwolla.tracing.{AwsXrayIdGenerator, LoggingSpanExporter, ResourceAttributeNames}
import io.opentelemetry.api.OpenTelemetry
import io.opentelemetry.api.common.AttributeKey.stringKey
import io.opentelemetry.api.common.Attributes
import io.opentelemetry.sdk.autoconfigure.AutoConfiguredOpenTelemetrySdkBuilder
import io.opentelemetry.sdk.autoconfigure.spi.ConfigProperties
import io.opentelemetry.sdk.metrics.{InstrumentSelector, SdkMeterProviderBuilder, View}
import io.opentelemetry.sdk.resources.Resource as OTResource
import io.opentelemetry.sdk.trace.SdkTracerProviderBuilder
import io.opentelemetry.sdk.trace.`export`.SimpleSpanProcessor
import org.typelevel.log4cats.Logger
import org.typelevel.otel4s.context.ContextManager
import org.typelevel.otel4s.metrics.MeterProvider
import org.typelevel.otel4s.oteljava.OtelJava
import org.typelevel.otel4s.oteljava.context.LocalContextProvider
import org.typelevel.otel4s.trace.TracerProvider

import scala.annotation.unused
import scala.jdk.CollectionConverters.*

/** Starts an OpenTelemetry Java SDK through `OtelJava.autoConfigured`. */
final class OtelJavaBackend[F[_] : Async : LocalContextProvider : Random] private (
  private[oteljava] val globalRegistration: Boolean,
  private[oteljava] val startupHooks: List[OpenTelemetry => Resource[F, Unit]],
  private[oteljava] val autoConfigureCustomizers: List[AutoConfiguredOpenTelemetrySdkBuilder => AutoConfiguredOpenTelemetrySdkBuilder],
  private[oteljava] val signalResources: List[SignalResource[F]],
) extends Backend[F] {

  override def start(settings: OtelAtDwollaSettings[F]): Resource[F, (TracerProvider[F], MeterProvider[F])] =
    startWithContextManager(settings).map { case (tracerProvider, meterProvider, _) => (tracerProvider, meterProvider) }

  private[oteljava] def startWithContextManager(settings: OtelAtDwollaSettings[F]): Resource[F, (TracerProvider[F], MeterProvider[F], ContextManager[F])] =
    for {
      dispatcher <- Dispatcher.parallel[F](await = true)
      spanLogger <- settings.spanLogging.traverse(_.fromName("com.dwolla.otel4s.oteljava.LoggedSpans").toResource)
      detected <- signalResources.traverse(r => r.detect.map(r -> _)).toResource
      otelJava <- OtelJava.autoConfigured[F](configure(settings, detected, dispatcher, spanLogger))
      // acquired after the SDK, so released before it shuts down
      _ <- startupHooks.traverse_(_(otelJava.underlying))
    } yield (otelJava.tracerProvider, otelJava.meterProvider, otelJava.contextManager)

  private def configure(settings: OtelAtDwollaSettings[F], detected: List[(SignalResource[F], OTResource)], dispatcher: Dispatcher[F], spanLogger: Option[Logger[F]])
                       (builder: AutoConfiguredOpenTelemetrySdkBuilder): AutoConfiguredOpenTelemetrySdkBuilder = {
    val withDefaults =
      builder
        .addPropertiesSupplier(() => DwollaDefaults.properties(settings).asJava)
        .addPropertiesCustomizer { (config: ConfigProperties) =>
          DwollaDefaults.serviceName(
            settings,
            Option(config.getString("otel.service.name")),
            config.getMap("otel.resource.attributes").asScala.toMap,
          ).asJava
        }
        .addResourceCustomizer { (configured: OTResource, config: ConfigProperties) =>
          // configured attributes win: Dwolla's only fill in keys that are missing. Autoconfigure removes
          // otel.resource.disabled.keys before customizers run, so Dwolla's must drop them too, or the merge restores them.
          val disabledKeys = config.getList("otel.resource.disabled.keys").asScala.toSet
          dwollaResource(settings)
            .toBuilder
            .removeIf(key => disabledKeys.contains(key.getKey))
            .build()
            .merge(configured)
        }
        .addTracerProviderCustomizer { (tracerProvider: SdkTracerProviderBuilder, config: ConfigProperties) =>
          detected.collect { case (r, resource) if r.onTraces => resource }
            .foldLeft(tracerProvider)((b, resource) => b.addResource(withoutConfiguredKeys(resource, config)))
        }
        .addMeterProviderCustomizer { (meterProvider: SdkMeterProviderBuilder, config: ConfigProperties) =>
          detected.collect { case (r, resource) if r.onMetrics => resource }
            .foldLeft(meterProvider)((b, resource) => b.addResource(withoutConfiguredKeys(resource, config)))
        }
    val withTracing =
      if (settings.tracingEnabled)
        withDefaults.addTracerProviderCustomizer { (tracerProvider: SdkTracerProviderBuilder, _: ConfigProperties) =>
          spanLogger.foldLeft(tracerProvider.setIdGenerator(AwsXrayIdGenerator(dispatcher))) { (b, logger) =>
            implicit val l: Logger[F] = logger
            b.addSpanProcessor(SimpleSpanProcessor.create(new LoggingSpanExporter[F](dispatcher)))
          }
        }
      else withDefaults
    val withRegistration = if (globalRegistration) withTracing.setResultAsGlobal() else withTracing
    autoConfigureCustomizers.foldLeft(withRegistration)((b, customize) => customize(b))
  }

  private def dwollaResource(settings: OtelAtDwollaSettings[F]): OTResource =
    OTResource.create(
      Attributes.builder()
        .put(stringKey(ResourceAttributeNames.serviceVersion), settings.serviceVersion)
        .put(stringKey(ResourceAttributeNames.deploymentEnvironmentName), settings.environment.deploymentEnvironmentName)
        .build()
    )

  // detected attributes override Dwolla's and other detected ones, except keys the application configured or
  // disabled, and never service.name: those keep their configured meaning
  private def withoutConfiguredKeys(detected: OTResource, config: ConfigProperties): OTResource = {
    val configuredServiceName = Option(config.getString("otel.service.name")).filter(_.nonEmpty).as("service.name")
    val configuredKeys =
      config.getMap("otel.resource.attributes").asScala.keySet ++
        config.getList("otel.resource.disabled.keys").asScala ++
        configuredServiceName
    detected.toBuilder.removeIf(key => configuredKeys.contains(key.getKey)).build()
  }

  private[oteljava] def copy(globalRegistration: Boolean = globalRegistration,
                             startupHooks: List[OpenTelemetry => Resource[F, Unit]] = startupHooks,
                             autoConfigureCustomizers: List[AutoConfiguredOpenTelemetrySdkBuilder => AutoConfiguredOpenTelemetrySdkBuilder] = autoConfigureCustomizers,
                             signalResources: List[SignalResource[F]] = signalResources,
                            ): OtelJavaBackend[F] =
    new OtelJavaBackend[F](globalRegistration, startupHooks, autoConfigureCustomizers, signalResources)
}

object OtelJavaBackend {
  private[oteljava] def apply[F[_] : Async : LocalContextProvider : Random]: OtelJavaBackend[F] =
    new OtelJavaBackend[F](globalRegistration = false, startupHooks = Nil, autoConfigureCustomizers = Nil, signalResources = Nil)

  /** OpenTelemetry-Java-only builder options. In implicit scope through the builder's backend type: no import needed. */
  implicit class OtelJavaBuilderOps[F[_], E](private val builder: OtelAtDwollaBuilder[F, OtelJavaBackend[F], E]) extends AnyVal {
    /**
     * Also register the SDK as `GlobalOpenTelemetry`. Acquisition fails if anything already registered one, or
     * if anything already called `GlobalOpenTelemetry.get()` (which installs a no-op on its first call).
     */
    def registerGlobally: OtelAtDwollaBuilder[F, OtelJavaBackend[F], E] =
      builder.mapBackend(_.copy(globalRegistration = true))

    /**
     * As `build`, and also returns otel4s's `ContextManager[F]` for the SDK's context, for libraries that need one
     * (e.g. an HTTP client metrics middleware). Its `providers` are exactly what `build` would have returned. It
     * replaces `build` rather than accompanying it: each call starts its own SDK, so call it once per application.
     */
    def buildWithContextManager(implicit providers: ProvidersFor[F, E]): Resource[F, OtelJavaTelemetry[F, providers.Out]] =
      builder.startWith { (backend, settings) =>
        backend.startWithContextManager(settings).map { case (tracerProvider, meterProvider, contextManager) =>
          OtelJavaTelemetry(providers(tracerProvider, meterProvider), contextManager)
        }
      }

    /** Acquire `hook` once the SDK has started; it is released before the SDK shuts down. */
    def withStartupHook(hook: OpenTelemetry => Resource[F, Unit]): OtelAtDwollaBuilder[F, OtelJavaBackend[F], E] =
      builder.mapBackend(b => b.copy(startupHooks = b.startupHooks :+ hook))

    private[otel4s] def withAutoConfigureCustomizer(customize: AutoConfiguredOpenTelemetrySdkBuilder => AutoConfiguredOpenTelemetrySdkBuilder): OtelAtDwollaBuilder[F, OtelJavaBackend[F], E] =
      builder.mapBackend(b => b.copy(autoConfigureCustomizers = b.autoConfigureCustomizers :+ customize))

    /**
     * Add `detect`'s resource to spans. It runs once, before the SDK starts. Detected attributes never replace the
     * service name (from `OTEL_SERVICE_NAME`, `OTEL_RESOURCE_ATTRIBUTES`, or the builder). Otherwise they override
     * Dwolla's and other detected resource attributes, except keys in `otel.resource.attributes` or removed by
     * `otel.resource.disabled.keys`. Each call's `detect`
     * runs separately, even when given the same effect. `detect` yields an OpenTelemetry resource
     * (`io.opentelemetry.sdk.resources.Resource`), not a cats-effect `Resource`. If `detect` fails, `build` fails;
     * handle errors in `detect` to make detection optional.
     */
    def withTelemetryResourceOnTraces(detect: F[OTResource])(implicit @unused ev: E <:< Signal.Tracing): OtelAtDwollaBuilder[F, OtelJavaBackend[F], E] =
      builder.mapBackend(b => b.copy(signalResources = b.signalResources :+ new SignalResource[F](detect, onTraces = true, onMetrics = false)))

    /**
     * As [[withTelemetryResourceOnTraces]], for metrics. Every resource attribute is sent with every metric data
     * point. `detect` yields an OpenTelemetry resource (`io.opentelemetry.sdk.resources.Resource`), not a cats-effect
     * `Resource`.
     */
    def withTelemetryResourceOnMetrics(detect: F[OTResource])(implicit @unused ev: E <:< Signal.Metrics): OtelAtDwollaBuilder[F, OtelJavaBackend[F], E] =
      builder.mapBackend(b => b.copy(signalResources = b.signalResources :+ new SignalResource[F](detect, onTraces = false, onMetrics = true)))

    /**
     * Register an OpenTelemetry SDK `View`: it changes how the instruments matched by `selector` are aggregated and
     * exported (their bucket boundaries, name, or attributes). A View's explicit aggregation overrides the bucket
     * boundaries an instrument's creator advised. A View that selects an instrument also replaces its advised attribute
     * keys: all recorded attributes are kept unless the View sets `setAttributeFilter`. Requires `withMetrics`. Each
     * matching View produces its own metric stream, so two Views that select the same instrument without renaming it
     * conflict.
     *
     * {{{
     * builder.withView(
     *   InstrumentSelector.builder().setName("rpc.server.call.duration").build(),
     *   View.builder()
     *     .setAggregation(Aggregation.explicitBucketHistogram(
     *       ExplicitBucketHistogramOptions.builder().setBucketBoundaries(List(0.005, 0.0075, 0.01).map(Double.box).asJava).build()
     *     ))
     *     .build(),
     * )
     * }}}
     */
    def withView(selector: InstrumentSelector, view: View)(implicit @unused ev: E <:< Signal.Metrics): OtelAtDwollaBuilder[F, OtelJavaBackend[F], E] =
      withAutoConfigureCustomizer {
        _.addMeterProviderCustomizer((meterProvider: SdkMeterProviderBuilder, _: ConfigProperties) => meterProvider.registerView(selector, view))
      }
  }
}
