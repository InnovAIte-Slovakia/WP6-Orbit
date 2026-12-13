package sk.innovaite.orbit.controller;

import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.media.Content;
import io.swagger.v3.oas.annotations.media.ExampleObject;
import io.swagger.v3.oas.annotations.responses.ApiResponse;
import io.swagger.v3.oas.annotations.tags.Tag;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import sk.innovaite.orbit.config.MonitoringProperties;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * REST controller for reading and updating monitoring poll-interval settings at runtime.
 *
 * <p>Endpoints:
 * <ul>
 *   <li>{@code GET  /api/monitoring/config} – return current per-source poll intervals</li>
 *   <li>{@code PUT  /api/monitoring/config} – update one or more intervals in-memory</li>
 * </ul>
 *
 * <p>Changes are in-memory only – they survive until the next application restart.
 */
@Slf4j
@RestController
@RequestMapping("/api/monitoring/config")
@RequiredArgsConstructor
@Tag(name = "Monitoring Config", description = "Read and update monitoring poll-interval settings at runtime (in-memory only)")
public class MonitoringConfigController {

    private static final String KEY_PROMETHEUS = "prometheus";
    private static final String KEY_LOKI = "loki";
    private static final String KEY_TEMPO = "tempo";
    private static final String KEY_POLL_INTERVAL_SECONDS = "pollIntervalSeconds";

    private final MonitoringProperties props;

    // ── GET ───────────────────────────────────────────────────────────────────

    @GetMapping
    @Operation(
        summary = "Get current poll-interval configuration",
        description = "Returns the current poll-interval configuration for all monitoring sources (Prometheus, Loki, Tempo).",
        responses = @ApiResponse(
            responseCode = "200",
            description = "Current poll intervals",
            content = @Content(mediaType = "application/json", examples = @ExampleObject(value = """
                {
                  "prometheus": { "pollIntervalSeconds": 120 },
                  "loki": {
                    "pollIntervalSeconds": 15,
                    "orbitAgentPollIntervalSeconds": 15,
                    "liveStreamPollIntervalSeconds": 15
                  },
                  "tempo": { "pollIntervalSeconds": 120 }
                }
                """))
        )
    )
    public ResponseEntity<Map<String, Object>> getConfig() {
        return ResponseEntity.ok(buildResponse());
    }

    // ── PUT ───────────────────────────────────────────────────────────────────

    @PutMapping
    @Operation(
        summary = "Update poll-interval settings at runtime",
        description = """
            Updates one or more poll-interval settings in-memory. All fields are optional –
            only provided fields are updated. Values are clamped to **[5, 3600]** seconds.

            Changes take effect for the **next** SSE connection; existing connections keep their interval.
            To make changes permanent, update `application.yml` or the corresponding environment variables.

            **Example request body:**
            ```json
            {
              "prometheus": { "pollIntervalSeconds": 60 },
              "loki": {
                "pollIntervalSeconds": 10,
                "orbitAgentPollIntervalSeconds": 30,
                "liveStreamPollIntervalSeconds": 5
              },
              "tempo": { "pollIntervalSeconds": 20 }
            }
            ```
            """,
        responses = @ApiResponse(
            responseCode = "200",
            description = "Updated poll intervals (same shape as GET response)"
        )
    )
    public ResponseEntity<Map<String, Object>> updateConfig(@RequestBody Map<String, Object> body) {
        applyPrometheus(body);
        applyLoki(body);
        applyTempo(body);
        log.info("Monitoring poll intervals updated: prometheus={}s, loki={}s, orbitAgent={}s, liveStream={}s, tempo={}s",
                props.getPrometheus().getPollIntervalSeconds(),
                props.getLoki().getPollIntervalSeconds(),
                props.getLoki().getOrbitAgentPollIntervalSeconds(),
                props.getLoki().getLiveStreamPollIntervalSeconds(),
                props.getTempo().getPollIntervalSeconds());
        return ResponseEntity.ok(buildResponse());
    }

    // ── Helpers ───────────────────────────────────────────────────────────────

    @SuppressWarnings("unchecked")
    private void applyPrometheus(Map<String, Object> body) {
        Object raw = body.get(KEY_PROMETHEUS);
        if (!(raw instanceof Map)) return;
        Map<String, Object> m = (Map<String, Object>) raw;
        Integer v = parseInt(m.get(KEY_POLL_INTERVAL_SECONDS));
        if (v != null) props.getPrometheus().setPollIntervalSeconds(clamp(v));
    }

    @SuppressWarnings("unchecked")
    private void applyLoki(Map<String, Object> body) {
        Object raw = body.get(KEY_LOKI);
        if (!(raw instanceof Map)) return;
        Map<String, Object> m = (Map<String, Object>) raw;
        Integer v;
        if ((v = parseInt(m.get(KEY_POLL_INTERVAL_SECONDS))) != null)
            props.getLoki().setPollIntervalSeconds(clamp(v));
        if ((v = parseInt(m.get("orbitAgentPollIntervalSeconds"))) != null)
            props.getLoki().setOrbitAgentPollIntervalSeconds(clamp(v));
        if ((v = parseInt(m.get("liveStreamPollIntervalSeconds"))) != null)
            props.getLoki().setLiveStreamPollIntervalSeconds(clamp(v));
    }

    @SuppressWarnings("unchecked")
    private void applyTempo(Map<String, Object> body) {
        Object raw = body.get(KEY_TEMPO);
        if (!(raw instanceof Map)) return;
        Map<String, Object> m = (Map<String, Object>) raw;
        Integer v = parseInt(m.get(KEY_POLL_INTERVAL_SECONDS));
        if (v != null) props.getTempo().setPollIntervalSeconds(clamp(v));
    }

    private Map<String, Object> buildResponse() {
        Map<String, Object> prometheus = new LinkedHashMap<>();
        prometheus.put(KEY_POLL_INTERVAL_SECONDS, props.getPrometheus().getPollIntervalSeconds());

        Map<String, Object> loki = new LinkedHashMap<>();
        loki.put(KEY_POLL_INTERVAL_SECONDS, props.getLoki().getPollIntervalSeconds());
        loki.put("orbitAgentPollIntervalSeconds", props.getLoki().getOrbitAgentPollIntervalSeconds());
        loki.put("liveStreamPollIntervalSeconds", props.getLoki().getLiveStreamPollIntervalSeconds());

        Map<String, Object> tempo = new LinkedHashMap<>();
        tempo.put(KEY_POLL_INTERVAL_SECONDS, props.getTempo().getPollIntervalSeconds());

        Map<String, Object> result = new LinkedHashMap<>();
        result.put(KEY_PROMETHEUS, prometheus);
        result.put(KEY_LOKI, loki);
        result.put(KEY_TEMPO, tempo);
        return result;
    }

    /** Parse an Object (Number or String) to Integer, returning null on failure. */
    private static Integer parseInt(Object val) {
        if (val == null) return null;
        if (val instanceof Number) return ((Number) val).intValue();
        try { return Integer.parseInt(val.toString()); } catch (NumberFormatException e) { return null; }
    }

    /** Clamp a poll interval to [5, 3600] seconds. */
    private static int clamp(int v) {
        return Math.min(Math.max(v, 5), 3600);
    }
}
