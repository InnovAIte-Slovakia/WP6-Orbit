# ORBIT

**Observability & Response Bot for Infrastructure Telemetry**

ORBIT is an AI-powered observability and anomaly-detection platform for SRE teams. It integrates with standard observability backends (Prometheus, Loki, Tempo, OpenSearch) and runs configurable agent flows that analyze logs, metrics, and traces using LLMs, regex, JavaScript, or metric threshold evaluation — surfacing anomalies in a real-time dashboard.

---

## Description

ORBIT provides a unified interface for monitoring infrastructure health by connecting to your existing observability stack and continuously running analysis pipelines called **agent flows**. Results are streamed live to a dashboard via Server-Sent Events, allowing teams to detect and investigate incidents faster.

**Key capabilities:**

- **6 agent flow types:** LLM (Loki/Tempo/OpenSearch), REGEX (Loki), CONDITION (Prometheus metric thresholds), JS (JavaScript via Rhino; Loki/Tempo/OpenSearch), JUDGING (dual-model LLM quality evaluation), LLM_LOG_JS (JavaScript on LLM request/response logs)
- **Real-time SSE streams** for agent executions, monitoring data, and LLM chat
- **Agentic incident search:** 3-step LLM→Loki→LLM investigation pipeline
- **AI chat interface** with streaming LLM responses
- **Query builders** for LogQL, PromQL, TraceQL, and OpenSearch Query DSL
- **Animated anomaly visualization** (Hitparade bubble canvas)
- **Hot-reload agent configuration** — no restart required
- **Multi-model LLM support** with adaptive failover and health checks

---

## Tech Stack

| Layer | Technology |
|---|---|
| Backend | Java 17, Spring Boot 3.2.0 |
| Frontend | Angular 17, Angular Material |
| Observability sources | Prometheus, Loki, Tempo, OpenSearch |
| LLM integration | OpenAI-compatible API (configurable) |
| Database | PostgreSQL (two datasources) |
| Metrics | Micrometer + Prometheus scraping |
| Tracing | OpenTelemetry / OTLP |
| Deployment | Docker Compose, Kubernetes + Helm, Istio |
| CI/CD | GitLab CI + ArgoCD GitOps |
| Code quality | Checkstyle, SpotBugs, SonarQube, Trivy |

---

## Installation

### Prerequisites

- Java 17+
- Node.js 18+ / npm
- Docker & Docker Compose (for containerized setup)
- Access to Prometheus, Loki, Tempo (and/or OpenSearch) endpoints
- An OpenAI-compatible LLM API endpoint

### Local Development (without Docker)

```bash
# Backend
cd backend-java
./gradlew bootRun
# Available at http://localhost:38080/orbit
# Swagger UI: http://localhost:38080/orbit/swagger-ui/index.html

# Frontend (separate terminal)
cd frontend
npm install --legacy-peer-deps
npm start
# Dev server at http://localhost:4200 (proxies /api → backend)
```

### Docker Compose (recommended for full-stack local)

```bash
# 1. Configure environment
cp docker/.env.example docker/.env
# Edit docker/.env — set LLM API URL/key, monitoring source URLs, DB credentials

# 2. Build and run
chmod +x docker/build-and-run.sh
./docker/build-and-run.sh
```

Access:
- Frontend: http://localhost:38081
- Backend API: http://localhost:38080/orbit

### Kubernetes (Helm)

```bash
# Build and push images to your registry, then deploy
helm upgrade --install orbit ./helm/orbit \
  --namespace orbit \
  --create-namespace \
  -f my-values.yaml
```

See [`docs/deployment.md`](docs/deployment.md) for full Kubernetes, secrets management, and ArgoCD setup.

---

## Configuration

All runtime configuration is driven by environment variables. Copy the template and fill in your values:

```bash
cp docker/.env.example docker/.env
```

Key environment variable groups:

| Group | Variables |
|---|---|
| LLM API | `LLM_API_URL`, `LLM_API_KEY`, `LLM_MODEL`, `LLM_TIMEOUT` |
| Prometheus | `PROMETHEUS_APP_URL`, `PROMETHEUS_INFRA_URL` |
| Loki | `LOKI_URL`, `LOKI_USERNAME`, `LOKI_PASSWORD` |
| Tempo | `TEMPO_URL` |
| OpenSearch | `OPENSEARCH_URL`, `OPENSEARCH_USERNAME`, `OPENSEARCH_PASSWORD`, `OPENSEARCH_API_KEY`, `OPENSEARCH_DEFAULT_INDEX` |
| Extra TLS CA (internal endpoints, incl. OpenSearch) | `ORBIT_TLS_CA_CERT_PATH` |
| PostgreSQL (Orbit DB, Flyway) | `DB_ENABLED`, `DB_HOST`, `DB_PORT`, `DB_NAME`, `DB_SCHEMA`, `DB_USERNAME`, `DB_PASSWORD` |
| PostgreSQL (LLM logs, read-only) | `DB_ORBIT_LOGS_HOST`, `DB_ORBIT_LOGS_USERNAME`, `DB_ORBIT_LOGS_PASSWORD`, ... |
| Ports | `BACKEND_PORT` (default: 38080), `FRONTEND_PORT` (default: 38081) |

Agent flows are defined in `backend-java/config/agents.yml` (mounted at runtime; hot-reloadable without restart via the UI).

---

## Usage

1. Configure your monitoring sources and LLM API in `docker/.env`
2. Define agent flows in `agents.yml` (or via the Agent Management UI)
3. Start the stack — agent flows run on their configured cron schedules
4. Monitor the **Home** dashboard for environment health and live anomaly counts
5. Use **Incident Search** for AI-assisted investigation of specific events
6. Use **Chat** for direct interaction with the LLM about your infrastructure

For a complete feature walkthrough, see [`docs/user-manual.md`](docs/user-manual.md) and [`docs/features.md`](docs/features.md).

---

## Documentation

| Document | Description |
|---|---|
| [`docs/architecture.md`](docs/architecture.md) | System architecture, component overview, REST API reference |
| [`docs/features.md`](docs/features.md) | All features described with configuration and API details |
| [`docs/deployment.md`](docs/deployment.md) | Docker, Kubernetes, Helm, secrets, troubleshooting runbook |
| [`docs/user-manual.md`](docs/user-manual.md) | End-user manual |

---

## Testing

```bash
# Backend unit tests
cd backend-java
./gradlew test

# Backend test + coverage report
./gradlew test jacocoTestReport

# Frontend tests
cd frontend
npm test

# Static analysis
cd backend-java
./gradlew checkstyleMain checkstyleTest
```

Test reports are generated in `backend-java/build/reports/`.
JaCoCo HTML coverage is available at `backend-java/build/reports/jacoco/test/html/index.html`.

---

## Project Status

Active development. Maintained by [InnovAIte / Gratex](https://www.gratex.com).

---

## License

Unless otherwise indicated, the original project materials in this package are licensed under the Apache License, Version 2.0. See [LICENSE](LICENSE).

Third-party materials and externally linked datasets, models and dependencies remain subject to their respective licences and notices.

## Use and responsibility

The materials are provided "AS IS", without warranties or conditions of any kind, to the extent permitted by applicable law. They do not constitute legal advice, certification or assurance of compliance.

Users are responsible for their own due diligence, assessing suitability, validating any adaptations and ensuring that their use complies with applicable laws and third-party rights.

The warranty disclaimer and limitation of liability in Sections 7 and 8 of the Apache License 2.0 apply. This guidance does not modify the licence or impose additional restrictions.

## Funding

Funded by the EU NextGenerationEU through the Recovery and Resilience Plan for Slovakia under the project No. 09I02-03-V01-00029.
