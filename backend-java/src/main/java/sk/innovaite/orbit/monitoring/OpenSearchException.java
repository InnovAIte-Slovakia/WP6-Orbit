package sk.innovaite.orbit.monitoring;

import org.springframework.http.HttpStatus;

/**
 * Failure of an OpenSearch call that should be visible to the caller (UI / agent flow log)
 * instead of being silently turned into an empty result.
 *
 * <p>The message is safe to show to users: it never contains the base URL, credentials or
 * request bodies; only a short reason (HTTP status, OpenSearch {@code error.reason}, or a
 * connection / TLS hint).
 */
public class OpenSearchException extends RuntimeException {

    private final HttpStatus status;
    private final int upstreamStatus;

    public OpenSearchException(HttpStatus status, String message) {
        this(status, 0, message, null);
    }

    public OpenSearchException(HttpStatus status, int upstreamStatus, String message, Throwable cause) {
        super(message, cause);
        this.status = status;
        this.upstreamStatus = upstreamStatus;
    }

    /** HTTP status Orbit should answer with (400 invalid query, 502/504 upstream failure, 503 disabled). */
    public HttpStatus getStatus() {
        return status;
    }

    /** HTTP status returned by OpenSearch itself, or 0 when there was no HTTP response. */
    public int getUpstreamStatus() {
        return upstreamStatus;
    }

    /** True when OpenSearch rejected the request with a 4xx (e.g. aggregation on a text field). */
    public boolean isUpstreamClientError() {
        return upstreamStatus >= 400 && upstreamStatus < 500;
    }
}
