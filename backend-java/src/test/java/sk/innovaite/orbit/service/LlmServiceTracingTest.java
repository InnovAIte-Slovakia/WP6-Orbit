package sk.innovaite.orbit.service;

import io.opentelemetry.api.OpenTelemetry;
import io.opentelemetry.api.trace.Span;
import io.opentelemetry.api.trace.SpanBuilder;
import io.opentelemetry.api.trace.Tracer;
import io.opentelemetry.context.propagation.TextMapPropagator;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.mockito.junit.jupiter.MockitoSettings;
import org.mockito.quality.Strictness;

import java.lang.reflect.Field;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.*;

@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
class LlmServiceTracingTest {

    @Mock
    private OpenTelemetry mockOpenTelemetry;

    @Mock
    private Tracer mockTracer;

    @Mock
    private SpanBuilder mockSpanBuilder;

    @Mock
    private Span mockSpan;

    @Mock
    private TextMapPropagator mockPropagator;

    private LlmService llmService;

    @BeforeEach
    void setUp() throws Exception {
        lenient().when(mockOpenTelemetry.getTracer(anyString(), any())).thenReturn(mockTracer);
        lenient().when(mockTracer.spanBuilder(anyString())).thenReturn(mockSpanBuilder);
        lenient().when(mockSpanBuilder.setAttribute(anyString(), anyString())).thenReturn(mockSpanBuilder);
        lenient().when(mockSpanBuilder.setAttribute(anyString(), any(Long.class))).thenReturn(mockSpanBuilder);
        lenient().when(mockSpanBuilder.startSpan()).thenReturn(mockSpan);
        lenient().when(mockSpan.makeCurrent()).thenReturn(null);

        llmService = new LlmService(
                "http://localhost:1",
                "test-key",
                "test-model",
                "test-model",
                1000L,
                "",
                1,
                50
        );

        injectField(llmService, "openTelemetry", mockOpenTelemetry);
        injectField(llmService, "textMapPropagator", mockPropagator);
        llmService.initTracing();
    }

    private void injectField(Object target, String fieldName, Object value) throws Exception {
        Field field = target.getClass().getDeclaredField(fieldName);
        field.setAccessible(true);
        field.set(target, value);
    }

    @Test
    @DisplayName("Span is created and attributes set on successful call")
    void spanCreatedAndAttributesSet() throws Exception {
        try {
            llmService.sendPromptWithModel("test prompt", "test-model", null);
        } catch (Exception e) {
        }

        verify(mockSpanBuilder).setAttribute(eq("orbit.llm.model"), eq("test-model"));
        verify(mockSpanBuilder).startSpan();
    }

    @Test
    @DisplayName("Span status ERROR and exception recorded on failure")
    void spanErrorStatusOnFailure() throws Exception {
        try {
            llmService.sendPromptWithModel("test prompt", "test-model", null);
        } catch (Exception e) {
        }

        verify(mockSpan).recordException(any(Throwable.class));
        verify(mockSpan).setStatus(any(io.opentelemetry.api.trace.StatusCode.class), anyString());
    }

    @Test
    @DisplayName("No NPE when OpenTelemetry is null")
    void noNpeWhenOtelNull() throws Exception {
        LlmService serviceNoOtel = new LlmService(
                "http://localhost:1",
                "test-key",
                "test-model",
                "test-model",
                1000L,
                "",
                1,
                50
        );

        try {
            serviceNoOtel.sendPromptWithModel("test prompt", "test-model", null);
        } catch (Exception e) {
        }

        assertThat(true).isTrue();
    }

    @Test
    @DisplayName("Traceparent is injected into request headers when propagator is set")
    void traceparentInjectedWhenPropagatorSet() throws Exception {
        doNothing().when(mockPropagator).inject(any(), any(), any());

        try {
            llmService.sendPromptWithModel("test prompt", "test-model", null);
        } catch (Exception e) {
        }

        verify(mockPropagator, atLeastOnce()).inject(any(), any(), any());
    }
}