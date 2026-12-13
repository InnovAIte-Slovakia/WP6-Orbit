package sk.innovaite.orbit.monitoring;

import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;

import java.util.regex.Pattern;

/**
 * Builds a single-matcher LogQL stream selector ({@code {key="value"}}) from caller-supplied
 * strings without allowing the caller to alter the query structure.
 *
 * <p>Policy: the label key must match {@link #LABEL_KEY_REGEX}; the label value must not contain
 * C0 control characters (U+0000–U+001F) and has {@code \} and {@code "} escaped so it can only match
 * literally. No other characters are transformed. Violations are reported as HTTP 400.
 */
public final class LogQlSelector {

    /** Loki / Prometheus label identifier pattern. */
    public static final String LABEL_KEY_REGEX = "^[a-zA-Z_][a-zA-Z0-9_]*$";

    private static final Pattern LABEL_KEY = Pattern.compile(LABEL_KEY_REGEX);

    private LogQlSelector() {
    }

    /**
     * @return {@code {labelKey="escapedLabelValue"}}
     * @throws ResponseStatusException with status 400 if key or value is invalid
     */
    public static String build(String labelKey, String labelValue) {
        validateKey(labelKey);
        return "{" + labelKey + "=\"" + escapeValue(labelValue) + "\"}";
    }

    private static void validateKey(String labelKey) {
        if (labelKey == null || !LABEL_KEY.matcher(labelKey).matches()) {
            throw badRequest("labelKey must match " + LABEL_KEY_REGEX);
        }
    }

    private static String escapeValue(String labelValue) {
        if (labelValue == null) {
            throw badRequest("labelValue must not be null");
        }
        StringBuilder sb = new StringBuilder(labelValue.length() + 8);
        for (int i = 0; i < labelValue.length(); i++) {
            char c = labelValue.charAt(i);
            if (c < 0x20) {
                throw badRequest("labelValue must not contain control characters");
            }
            if (c == '\\' || c == '"') {
                sb.append('\\');
            }
            sb.append(c);
        }
        return sb.toString();
    }

    private static ResponseStatusException badRequest(String reason) {
        return new ResponseStatusException(HttpStatus.BAD_REQUEST, reason);
    }
}
