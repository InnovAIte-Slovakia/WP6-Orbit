package sk.innovaite.orbit.query;

import org.springframework.dao.DataAccessException;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.jdbc.CannotGetJdbcConnectionException;

import java.net.ConnectException;
import java.net.SocketTimeoutException;
import java.net.UnknownHostException;

/**
 * Decides whether a {@link DataAccessException} is a connectivity failure (HTTP 503) or an
 * unexpected database failure (HTTP 500). Same rules as the fetch-sample endpoint
 * (timeout, connection refused, unknown host, "connect" in the cause), extended with the Spring
 * connectivity exception types. Never exposes the underlying message.
 */
final class DbFailureClassifier {

    private DbFailureClassifier() {
    }

    static boolean isConnectivityFailure(DataAccessException e) {
        if (e instanceof DataAccessResourceFailureException || e instanceof CannotGetJdbcConnectionException) {
            return true;
        }
        for (Throwable t = e; t != null; t = t.getCause() == t ? null : t.getCause()) {
            if (t instanceof SocketTimeoutException || t instanceof ConnectException || t instanceof UnknownHostException) {
                return true;
            }
        }
        String raw = e.getMostSpecificCause().getMessage();
        return raw != null && raw.toLowerCase().contains("connect");
    }
}
