package sk.innovaite.orbit.monitoring;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.NullAndEmptySource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class LogQlSelectorTest {

    @ParameterizedTest
    @ValueSource(strings = {"service_name", "service", "app", "_x", "A1_b2"})
    void validKeysAccepted(String key) {
        assertThat(LogQlSelector.build(key, "v")).isEqualTo("{" + key + "=\"v\"}");
    }

    @Test
    void wellFormedInputsAreByteIdenticalToLegacyConcatenation() {
        assertThat(LogQlSelector.build("service_name", "nexus-repository"))
                .isEqualTo("{service_name=\"nexus-repository\"}");
        assertThat(LogQlSelector.build("app", "ünï cödé/ {}|= ~"))
                .isEqualTo("{app=\"ünï cödé/ {}|= ~\"}");
    }

    @ParameterizedTest
    @NullAndEmptySource
    @ValueSource(strings = {"a.b", "a-b", "a b", " a", "a ", "1abc", "á", "a\u00e9", "a\n", "a=\"b\"", "a}", "{a"})
    void invalidKeysRejected(String key) {
        assertBadRequest(key, "v");
    }

    @ParameterizedTest
    @ValueSource(strings = {"a\nb", "a\rb", "a\tb", "\u0000", "a\u001fb", "\u000b", "\u001b[0m"})
    void controlCharactersInValueRejected(String value) {
        assertBadRequest("app", value);
    }

    @Test
    void nullValueRejected() {
        assertBadRequest("app", null);
    }

    @Test
    void quoteAndBackslashEscaped() {
        assertThat(LogQlSelector.build("app", "a\"b")).isEqualTo("{app=\"a\\\"b\"}");
        assertThat(LogQlSelector.build("app", "a\\b")).isEqualTo("{app=\"a\\\\b\"}");
        assertThat(LogQlSelector.build("app", "\\\"")).isEqualTo("{app=\"\\\\\\\"\"}");
    }

    @Test
    void escapedValueRoundTripsLiterally() {
        String raw = "a\\\"b\\\\\"c";
        String selector = LogQlSelector.build("app", raw);
        String inner = selector.substring("{app=\"".length(), selector.length() - 2);
        assertThat(unescape(inner)).isEqualTo(raw);
    }

    @ParameterizedTest
    @ValueSource(strings = {"foo\"} |= \"secret", "x\" or 1=1{", "a\"} |> 1s", "a\\\"} |= \"x"})
    void injectionPayloadInValueStaysInsideSingleMatcher(String payload) {
        String selector = LogQlSelector.build("app", payload);
        String inner = selector.substring("{app=\"".length(), selector.length() - 2);
        assertThat(selector).startsWith("{app=\"").endsWith("\"}");
        // every quote inside the value is preceded by an escaping backslash (odd run of backslashes)
        assertThat(unescape(inner)).isEqualTo(payload);
        assertThat(hasUnescapedQuote(inner)).isFalse();
    }

    @ParameterizedTest
    @ValueSource(strings = {"foo\"} |= \"secret", "x\" or 1=1{", "a\"} |> 1s", "app=\"x\"} |= \"y\"", "a,b"})
    void injectionPayloadInKeyRejected(String payload) {
        assertBadRequest(payload, "v");
    }

    private static void assertBadRequest(String key, String value) {
        assertThatThrownBy(() -> LogQlSelector.build(key, value))
                .isInstanceOfSatisfying(ResponseStatusException.class,
                        e -> assertThat(e.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST));
    }

    private static String unescape(String s) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c == '\\' && i + 1 < s.length()) {
                c = s.charAt(++i);
            }
            sb.append(c);
        }
        return sb.toString();
    }

    private static boolean hasUnescapedQuote(String s) {
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c == '\\') {
                i++;
            } else if (c == '"') {
                return true;
            }
        }
        return false;
    }
}
