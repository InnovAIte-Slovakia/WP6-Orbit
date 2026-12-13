package sk.innovaite.orbit.agents;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.Mockito;
import sk.innovaite.orbit.config.AgentFlowProperties;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.assertj.core.api.Assertions.assertThat;

class AgentFlowOpenSearchTest {

    private static final String QUERY = "{\"term\":{\"pan.pan_severity\":\"high\"}}";

    @Test
    void dtoRoundTripsOpenSearchFields() {
        AgentFlowProperties.FlowConfig cfg = new AgentFlowProperties.FlowConfig();
        cfg.setName("os-flow");
        cfg.setSource(AgentFlowProperties.DataSource.OPENSEARCH);
        cfg.setOpensearchQuery(QUERY);
        cfg.setOpensearchIndex("logs-*-infra");

        AgentFlowDto dto = AgentFlowDto.from(cfg);
        assertThat(dto.getSource()).isEqualTo("OPENSEARCH");
        assertThat(dto.getOpensearchQuery()).isEqualTo(QUERY);
        assertThat(dto.getOpensearchIndex()).isEqualTo("logs-*-infra");

        AgentFlowProperties.FlowConfig back = dto.toFlowConfig();
        assertThat(back.getSource()).isEqualTo(AgentFlowProperties.DataSource.OPENSEARCH);
        assertThat(back.getOpensearchQuery()).isEqualTo(QUERY);
        assertThat(back.getOpensearchIndex()).isEqualTo("logs-*-infra");
    }

    @Test
    void nullOpenSearchFieldsBecomeEmptyStrings() {
        AgentFlowDto dto = AgentFlowDto.builder().name("x").source("opensearch").build();
        AgentFlowProperties.FlowConfig cfg = dto.toFlowConfig();
        assertThat(cfg.getSource()).isEqualTo(AgentFlowProperties.DataSource.OPENSEARCH);
        assertThat(cfg.getOpensearchQuery()).isEmpty();
        assertThat(cfg.getOpensearchIndex()).isEmpty();
    }

    @Test
    void yamlRoundTripPreservesOpenSearchFlow(@TempDir Path tmp) throws IOException {
        AgentFlowProperties props = new AgentFlowProperties();
        props.setPersistenceMode(AgentFlowProperties.PersistenceMode.RUNTIME_PERSISTENCE);
        props.setRuntimePersistencePath(tmp.resolve("runtime-agents.yml").toString());
        AgentConfigService service = new AgentConfigService(Mockito.mock(AgentFlowService.class), props);

        AgentFlowDto dto = AgentFlowDto.builder()
                .name("os-flow")
                .source("OPENSEARCH")
                .opensearchQuery(QUERY)
                .opensearchIndex("logs-*-infra")
                .build();
        service.createFlow(dto);

        String yaml = service.getCurrentYaml();
        String block = yaml.substring(yaml.indexOf("- name: \"os-flow\""));
        int next = block.indexOf("\n    - name:", 1);
        if (next > 0) {
            block = block.substring(0, next);
        }
        assertThat(block)
                .contains("source: OPENSEARCH")
                .contains("opensearch-query:")
                .contains("opensearch-index: \"logs-*-infra\"")
                .doesNotContain("log-query:");

        AgentFlowDto loaded = service.getFlow("os-flow").orElseThrow();
        assertThat(loaded.getSource()).isEqualTo("OPENSEARCH");
        assertThat(loaded.getOpensearchQuery()).isEqualTo(QUERY);
        assertThat(loaded.getOpensearchIndex()).isEqualTo("logs-*-infra");
    }

    @Test
    void seededExampleFlowParsesAsOpenSearchLlmFlow(@TempDir Path tmp) throws IOException {
        AgentFlowProperties props = new AgentFlowProperties();
        props.setPersistenceMode(AgentFlowProperties.PersistenceMode.RUNTIME_PERSISTENCE);
        props.setRuntimePersistencePath(tmp.resolve("runtime-agents.yml").toString());
        AgentConfigService service = new AgentConfigService(Mockito.mock(AgentFlowService.class), props);

        service.applyYaml(Files.readString(Path.of("config", "agents.yml"), StandardCharsets.UTF_8));

        AgentFlowDto flow = service.getFlow("opensearch-infra-errors").orElseThrow();
        assertThat(flow.getSource()).isEqualTo("OPENSEARCH");
        assertThat(flow.getFlowType()).isEqualTo("LLM");
        assertThat(flow.getOpensearchIndex()).isEqualTo("logs-*-infra");
        assertThat(new ObjectMapper().readTree(flow.getOpensearchQuery()).isObject()).isTrue();
        assertThat(flow.getPrompt()).contains("{logs}", "{from}", "{to}");
        assertThat(flow.isEnabled()).isFalse();
    }
}
