package sk.innovaite.orbit.controller;

import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.NullAndEmptySource;
import org.junit.jupiter.params.provider.ValueSource;

import static org.assertj.core.api.Assertions.assertThat;

class MonitoringControllerOpenSearchValidationTest {

    @ParameterizedTest
    @ValueSource(strings = {"pan.pan_severity", "data_stream.dataset", "@timestamp", "a-b_c.1"})
    void validFieldNamesAccepted(String field) {
        assertThat(MonitoringController.isValidOpenSearchField(field)).isTrue();
    }

    @ParameterizedTest
    @NullAndEmptySource
    @ValueSource(strings = {"a b", "a\"b", "a/b", "a{b}", "a*b", "a\nb", "a,b"})
    void invalidFieldNamesRejected(String field) {
        assertThat(MonitoringController.isValidOpenSearchField(field)).isFalse();
    }

    @ParameterizedTest
    @ValueSource(strings = {"logs-*-infra", "a,b", "logs.2024-01", "_x*"})
    void validIndexPatternsAccepted(String index) {
        assertThat(MonitoringController.isValidOpenSearchIndex(index)).isTrue();
    }

    @ParameterizedTest
    @NullAndEmptySource
    @ValueSource(strings = {"a b", "a/b", "a?b", "a\"b", "../x", "a@b", "a\nb"})
    void invalidIndexPatternsRejected(String index) {
        // "../x" contains '/', rejected; ".." alone is a known OpenSearch-illegal name but regex-valid
        assertThat(MonitoringController.isValidOpenSearchIndex(index)).isFalse();
    }
}
