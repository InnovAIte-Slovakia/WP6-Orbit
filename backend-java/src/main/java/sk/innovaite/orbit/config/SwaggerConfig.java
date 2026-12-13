package sk.innovaite.orbit.config;

import io.swagger.v3.oas.models.OpenAPI;
import io.swagger.v3.oas.models.info.Contact;
import io.swagger.v3.oas.models.info.Info;
import io.swagger.v3.oas.models.info.License;
import io.swagger.v3.oas.models.Components;
import io.swagger.v3.oas.models.security.SecurityScheme;
import io.swagger.v3.oas.models.servers.Server;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import java.util.List;

/**
 * OpenAPI / Swagger configuration for the ORBIT backend REST API.
 *
 * <p>Swagger UI is available at:
 * <ul>
 *   <li>Direct: {@code http://localhost:38080/orbit/swagger-ui/index.html}</li>
 *   <li>Via nginx: {@code http://localhost:38081/swagger-ui/index.html}</li>
 * </ul>
 *
 * <p>OpenAPI JSON spec: {@code /orbit/v3/api-docs}
 */
@Configuration
public class SwaggerConfig {

    @Bean
    public OpenAPI orbitOpenAPI() {
        return new OpenAPI()
                .components(new Components().addSecuritySchemes("bearerAuth", new SecurityScheme()
                        .type(SecurityScheme.Type.HTTP)
                        .scheme("bearer")
                        .description("Keycloak JWT or a personal access token (orbpat_...)")))
                .info(new Info()
                        .title("ORBIT Backend API")
                        .description("""
                                **ORBIT** (Observability & Real-time Business Intelligence Tool) REST API.

                                Provides endpoints for:
                                - **Agent Flows** – manage and monitor AI agent executions
                                - **Monitoring** – real-time SSE streams from Prometheus, Loki, and Tempo
                                - **LLM** – interact with and manage Large Language Models
                                - **Incident Search** – AI-powered incident investigation via Loki logs
                                - **Orbit Output Search** – search and analyse agent execution outputs
                                - **Status** – application health and LLM model availability
                                """)
                        .version("1.0.0")
                        .contact(new Contact()
                                .name("InnovAIte")
                                .url("https://innovaite.sk"))
                        .license(new License()
                                .name("Apache-2.0")
                                .url("https://www.apache.org/licenses/LICENSE-2.0")))
                .servers(List.of(
                        new Server()
                                .url("/orbit")
                                .description("Via nginx reverse-proxy (Docker)"),
                        new Server()
                                .url("http://localhost:38080/orbit")
                                .description("Direct backend access (local dev)")
                ));
    }
}
