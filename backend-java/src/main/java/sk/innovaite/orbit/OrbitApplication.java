package sk.innovaite.orbit;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import sk.innovaite.orbit.accesstoken.AccessTokenProperties;
import sk.innovaite.orbit.config.AgentFlowProperties;
import sk.innovaite.orbit.config.MonitoringProperties;
import sk.innovaite.orbit.config.OrbitDbProperties;

/**
 * Main Spring Boot application class for InnovAIte ORBIT Backend.
 */
@SpringBootApplication
@EnableConfigurationProperties({
    MonitoringProperties.class,
    AgentFlowProperties.class,
    AccessTokenProperties.class,
    OrbitDbProperties.class
})
public class OrbitApplication {

    public static void main(String[] args) {
        SpringApplication.run(OrbitApplication.class, args);
    }
}
