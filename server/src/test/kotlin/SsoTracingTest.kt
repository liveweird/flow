package ch.nokillswit

import ch.nokillswit.auth.sso.SSO_CALLBACK_PATH
import ch.nokillswit.plugins.installServerTelemetry
import io.ktor.client.request.get
import io.ktor.server.config.MapApplicationConfig
import io.ktor.server.response.respondText
import io.ktor.server.routing.get
import io.ktor.server.routing.routing
import io.ktor.server.testing.testApplication
import io.opentelemetry.api.common.AttributeKey
import io.opentelemetry.sdk.OpenTelemetrySdk
import io.opentelemetry.sdk.common.CompletableResultCode
import io.opentelemetry.sdk.trace.SdkTracerProvider
import io.opentelemetry.sdk.trace.data.SpanData
import io.opentelemetry.sdk.trace.export.SimpleSpanProcessor
import io.opentelemetry.sdk.trace.export.SpanExporter
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse

class SsoTracingTest {
    @Test
    fun `Okta callback query is redacted in exported server spans`() {
        val spans = CopyOnWriteArrayList<SpanData>()
        val exporter = object : SpanExporter {
            override fun export(items: Collection<SpanData>): CompletableResultCode {
                spans.addAll(items)
                return CompletableResultCode.ofSuccess()
            }

            override fun flush(): CompletableResultCode = CompletableResultCode.ofSuccess()
            override fun shutdown(): CompletableResultCode = CompletableResultCode.ofSuccess()
        }
        val tracerProvider = SdkTracerProvider.builder().addSpanProcessor(SimpleSpanProcessor.create(exporter)).build()
        OpenTelemetrySdk.builder().setTracerProvider(tracerProvider).build().use { telemetry ->
            testApplication {
                environment { config = MapApplicationConfig() }
                application {
                    installServerTelemetry(telemetry)
                    routing { get(SSO_CALLBACK_PATH) { call.respondText("ok") } }
                }
                client.get("$SSO_CALLBACK_PATH?code=test-authorization-code&state=test-login-state")
                client.get("$SSO_CALLBACK_PATH/?code=test-authorization-code&state=test-login-state")
            }
        }
        assertEquals(2, spans.size)
        for (span in spans) {
            assertEquals("[redacted]", span.attributes.get(AttributeKey.stringKey("url.query")))
            assertFalse(span.attributes.toString().contains("test-authorization-code"))
            assertFalse(span.attributes.toString().contains("test-login-state"))
        }
    }
}
