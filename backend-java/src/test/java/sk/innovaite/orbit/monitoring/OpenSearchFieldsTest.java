package sk.innovaite.orbit.monitoring;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

class OpenSearchFieldsTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    private static final String MAPPING = """
            {
              "logs-a-infra": {"mappings": {"properties": {
                "@timestamp": {"type": "date"},
                "message": {"type": "text", "fields": {"keyword": {"type": "keyword"}}},
                "pan": {"properties": {
                  "pan_severity": {"type": "keyword"},
                  "inner": {"properties": {"deep": {"type": "long"}}}
                }},
                "data_stream": {"type": "object", "properties": {"dataset": {"type": "keyword"}}}
              }}},
              "logs-b-infra": {"mappings": {"properties": {
                "message": {"type": "text"},
                "host": {"type": "keyword"}
              }}}
            }
            """;

    @Test
    void flattensNestedPropertiesSortedMergedAndSkipsKeywordSubfields() throws Exception {
        List<String> names = OpenSearchService.extractFieldNames(MAPPER.readTree(MAPPING));
        assertThat(names).containsExactly(
                "@timestamp", "data_stream.dataset", "host", "message",
                "pan.inner.deep", "pan.pan_severity");
    }

    @Test
    void emptyOrMissingMappingsYieldEmptyList() throws Exception {
        assertThat(OpenSearchService.extractFieldNames(MAPPER.readTree("{}"))).isEmpty();
        assertThat(OpenSearchService.extractFieldNames(
                MAPPER.readTree("{\"idx\":{\"mappings\":{}}}"))).isEmpty();
    }
}
