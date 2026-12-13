package sk.innovaite.orbit.config;

import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.annotation.EnableAsync;
import org.springframework.scheduling.annotation.EnableScheduling;

/**
 * Configuration to enable asynchronous method execution and scheduling.
 * Used for non-blocking LLM calls via WebSocket and background health checks.
 */
@Configuration
@EnableAsync
@EnableScheduling
public class AsyncConfig {
}
