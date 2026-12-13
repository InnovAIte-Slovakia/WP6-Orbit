# ORBIT – Architecture Documentation

---

## Table of Contents

1. [System Overview](#1-system-overview)
2. [High-Level Architecture](#2-high-level-architecture)
3. [Backend Architecture](#3-backend-architecture)
4. [Frontend Architecture](#4-frontend-architecture)
5. [Data Flow Diagrams](#5-data-flow-diagrams)
6. [Key Design Patterns](#6-key-design-patterns)
7. [Configuration Architecture](#7-configuration-architecture)
8. [Security Architecture](#8-security-architecture)
9. [Technology Stack](#9-technology-stack)

---

## 1. System Overview

ORBIT is a two-tier web application:

- **Backend**: Spring Boot 3.2 (Java 17) REST API with scheduled agent flows
- **Frontend**: Angular 21 SPA served by Nginx

The backend integrates with four external observability backends (Prometheus, Loki, Tempo, OpenSearch) and one or more LLM endpoints (OpenAI-compatible API). Two optional PostgreSQL databases are supported: the read-only `orbit_logs` database with LLM request/response logs (`orbit_llm_logs`), and Orbit's own database (`db.enabled`, off by default) that stores personal access tokens and their usage journal. Optional Keycloak login protects the management and LLM-backed features (see section 8). All real-time communication between the frontend and backend uses HTTP/SSE (Server-Sent Events); `WebSocketConfig` is an empty placeholder. Agent flow state is held in memory, so the application runs without any database.

```
┌─────────────────────────────────────────────────────────────────────────┐
│                           Browser (Angular SPA)                          │
│  Home │ Agents │ Agent Mgmt │ Chat │ Incident │ Orbit Logs │ Queries │ ... │
└───────────────────────────┬─────────────────────────────────────────────┘
                            │ HTTP / SSE
                            ▼
┌─────────────────────────────────────────────────────────────────────────┐
│                        Nginx (port 38081)                                │
│  Static files + Reverse proxy to backend                                 │
└───────────────────────────┬─────────────────────────────────────────────┘
                            │ HTTP (proxy_pass)
                            ▼
┌─────────────────────────────────────────────────────────────────────────┐
│                 Spring Boot Backend (port 38080, /orbit)                 │
│                                                                          │
│  Controllers: Monitoring │ AgentFlow │ Llm │ Status │ AccessToken       │
│               IncidentSearch │ OrbitOutputSearch │ MonitoringConfig      │
│               OrbitLogQuery                                              │
│  Security:   SecurityConfig │ PatAuthenticationFilter │ ManagementAccess │
│              ViewAccess (Keycloak JWT or personal access token)          │
│  Services:   AgentFlowService │ LlmService │ AgentConfigService          │
│              LokiService │ PrometheusService │ TempoService              │
│              OpenSearchService │ IncidentSearchService                   │
│              OrbitOutputSearchService │ OrbitLogQueryService             │
│              AccessTokenService │ LlmLogRepository                       │
│              AgentFlowLokiReporter │ LogSourceRegistry                   │
└──┬───────┬───────┬───────┬───────┬───────┬───────┬────────────────────────┘
   │       │       │       │       │       │       │
   ▼       ▼       ▼       ▼       ▼       ▼       ▼
Prometheus Loki  Tempo/  LLM API OpenSearch PostgreSQL  PostgreSQL
(metrics) (logs) Grafana (OpenAI- (logs)   orbit_logs  Orbit DB
                 (traces) compat)          (r/o)       (tokens)

Browser and backend also talk to Keycloak (optional): the browser for login (PKCE),
the backend to fetch the JWK set that validates JWTs.
```

---

## 2. High-Level Architecture

### 2.1 Component Responsibilities

| Component | Responsibility |
|---|---|
| **Angular SPA** | UI rendering, SSE client management, user interactions |
| **Nginx** | Static file serving, reverse proxy, SSE buffering disabled |
| **Spring Boot Backend** | REST API, scheduled agent flows, SSE push, LLM integration |
| **AgentFlowService** | Scheduled log analysis, adaptive window sizing, SSE notifications |
| **AgentConfigService** | YAML config management, runtime reload, mode-aware persistence (git / runtime file / Kubernetes ConfigMap) |
| **AgentConfigMapStore** | Reads and writes the runtime ConfigMap through the in-cluster Kubernetes API (`configmap` persistence mode) |
| **JsScriptSandbox** | Locked-down, time-limited Rhino execution of user JavaScript in a dedicated pool |
| **LlmTestJobService** | Background jobs for the editor's verifier / judgment tests (in memory, polled by the UI) |
| **LokiService** | Loki HTTP API client (read) |
| **AgentFlowLokiReporter** | Loki HTTP API client (write – agent findings, per-span entries) |
| **PrometheusService** | Prometheus HTTP API client (two instances: app + infra) |
| **TempoService** | Tempo HTTP client: direct Tempo (`TEMPO_URL`) or Grafana datasource proxy as fallback |
| **OpenSearchService** | OpenSearch/Elasticsearch HTTP client (read: stream, index/field/value discovery, flow queries) |
| **LlmService** | OpenAI-compatible LLM HTTP client, multi-model management, adaptive failover |
| **LogSourceRegistry** | In-memory per-service health tracking with vitality scoring |
| **LogQlSelector** | Builds a safe single-matcher LogQL selector from caller-supplied label key/value |
| **IncidentSearchService** | 3-step agentic incident investigation pipeline |
| **OrbitOutputSearchService** | Orbit-agent log search + LLM analysis pipeline |
| **LlmLogRepository** | JDBC access to `orbit_llm_logs` PostgreSQL table |
| **OrbitLogQueryService** | Finite, read-scoped JSON query over `orbit_llm_logs` (`POST /api/query/orbit-logs`) |
| **LlmLogDbHealthService** | Periodic `SELECT 1` health check of the `orbit_logs` database for `/api/status` |
| **SecurityConfig** | Filter chain: Keycloak JWT validation, access tiers, CORS (see section 8) |
| **PatAuthenticationFilter / ManagementAccess / ViewAccess** | Personal access token authentication and the two authorization managers |
| **AccessTokenService** | Create, rotate, delete and validate personal access tokens (JDBC or in-memory store) |
| **OrbitDatabaseMigrator** | Flyway migration of Orbit's own database, retried until it succeeds |
| **MetricConditionEvaluator** | AND/OR Prometheus metric threshold evaluation |
| **TempoJsonFilter** | Dot-path glob filter to reduce Tempo JSON before LLM |

### 2.2 Communication Protocols

| Direction | Protocol | Notes |
|---|---|---|
| Browser → Nginx | HTTP/1.1 | Standard REST + SSE |
| Nginx → Backend | HTTP/1.1 | Reverse proxy, `proxy_buffering off` for SSE |
| Backend → Prometheus | HTTPS | Basic Auth, instant query (two instances) |
| Backend → Loki | HTTPS | Basic Auth, query_range + push |
| Backend → Tempo | HTTPS | Bearer/Basic Auth, via Grafana proxy |
| Backend → LLM | HTTP/HTTPS | OpenAI-compatible, OkHttp client |
| Backend → OpenSearch | HTTPS | API key or Basic Auth (API key wins), JDK `HttpClient`, JVM trust store + optional extra CA |
| Backend → PostgreSQL | TCP | JDBC, two separate datasources: `orbit_logs` (read-only) and Orbit's own database (only when `db.enabled=true`) |
| Browser → Keycloak | HTTPS | Login redirect with PKCE (only when Keycloak is configured) |
| Backend → Keycloak | HTTPS | Fetch of the JWK set to validate JWT signatures |
| Backend → Kubernetes API | HTTPS | In-cluster, ServiceAccount token; only in `configmap` persistence mode |

---

## 3. Backend Architecture

### 3.1 Package Structure

```
sk.innovaite.orbit/
├── OrbitApplication.java              # Spring Boot entry point
├── accesstoken/                       # Personal access tokens (see section 8.6)
│   ├── AccessTokenController.java     # /api/access-tokens/** (Keycloak login only)
│   ├── AccessTokenService.java        # Create / rotate / delete / validate, scope rules
│   ├── AccessTokenScope.java          # view:read, manage:read, manage:write
│   ├── AccessTokenStore.java          # Store interface
│   ├── JdbcAccessTokenStore.java      # PostgreSQL store (Orbit database)
│   ├── InMemoryAccessTokenStore.java  # Used when db.enabled=false
│   ├── AccessTokenUsageService.java   # Usage journal (access_token_usage)
│   ├── AccessTokenUsageStore.java     # + JdbcAccessTokenUsageStore / NoopAccessTokenUsageStore
│   ├── PatAuthenticationFilter.java   # Authenticates orbpat_ bearers, writes the journal
│   ├── PatAuthenticationToken.java    # Authentication carrying the token scopes
│   ├── ManagementAccess.java          # AuthorizationManager: orbitManagement or manage:* scope
│   ├── ViewAccess.java                # AuthorizationManager: any ORBIT role or view/manage scope
│   ├── CurrentUser.java               # sub / username / roles from the JWT
│   └── AccessTokenConfig.java, AccessTokenProperties.java, AccessTokenRecord.java,
│       AccessTokenException.java, dto/
├── agents/
│   ├── AgentFlowService.java          # Core scheduler + execution engine
│   ├── AgentConfigService.java        # YAML config management + reload + persistence modes
│   ├── AgentConfigMapStore.java       # Runtime ConfigMap via Kubernetes API (configmap mode)
│   ├── AgentFlowLokiReporter.java     # Push findings to Loki (incl. per-span)
│   ├── LogSourceRegistry.java         # In-memory per-service health + vitality
│   ├── MetricConditionEvaluator.java  # Prometheus threshold condition evaluator
│   ├── JsScriptSandbox.java           # Rhino sandbox: class shutter, time limit, bounded pool
│   ├── LlmTestJobService.java         # Background verifier / judgment test jobs
│   ├── ObservabilityClients.java      # Bundles Loki/Prometheus/Tempo/OpenSearch clients
│   ├── AgentFlowDto.java              # REST DTOs for flow config (CRUD)
│   ├── FlowExecution.java             # Execution result model (incl. SpanResult, JudgmentLogResult)
│   └── EnvironmentHealthSummary.java  # Health summary model
├── config/
│   ├── AgentFlowProperties.java       # @ConfigurationProperties for agents.* (incl. PersistenceMode)
│   ├── MonitoringProperties.java      # @ConfigurationProperties for monitoring.* (incl. OpenSearch)
│   ├── OrbitDbProperties.java         # @ConfigurationProperties for db.* (Orbit database)
│   ├── OrbitDatabaseMigrator.java     # Flyway runner (never throws, retries)
│   ├── AsyncConfig.java               # @EnableAsync
│   ├── DatabaseConfig.java            # Two JDBC datasources (orbit + orbit_logs)
│   ├── MetricsConfig.java             # Micrometer Four Golden Signals + LLM metrics
│   ├── SecurityConfig.java            # Keycloak JWT, PAT filter, access tiers, CORS
│   ├── TlsSupport.java                # JVM trust store + optional extra CA certificates
│   ├── SwaggerConfig.java             # OpenAPI 3 / Swagger UI configuration
│   └── WebSocketConfig.java           # Empty placeholder (SSE is used instead)
├── controller/
│   ├── AgentFlowController.java       # /api/agents/** REST + SSE (full CRUD + management)
│   ├── MonitoringController.java      # /api/monitoring/** SSE (incl. OpenSearch, live-stream)
│   ├── MonitoringConfigController.java# /api/monitoring/config GET/PUT
│   ├── LlmController.java             # /api/llm/** REST + SSE
│   ├── StatusController.java          # /api/status
│   ├── MessageConstants.java          # API string constants (eliminates magic strings)
│   └── dto/                           # Request/response records (ErrorResponse, ExecutionResponse, ...)
├── entity/
│   └── LlmLogEntity.java              # POJO mapping orbit_llm_logs table (42+ fields, JSONB)
├── incident/
│   ├── IncidentSearchController.java  # POST /api/incident-search (SSE, 3-step pipeline)
│   ├── IncidentSearchService.java     # Agentic pipeline: LLM → Loki → LLM
│   ├── IncidentSearchRequest.java     # DTO: description, fromIso, toIso, maxLines
│   └── IncidentEvent.java             # SSE event record (STATUS/QUERIES/LOG_LINES/ANALYSIS/ERROR)
├── monitoring/
│   ├── LokiService.java               # Loki HTTP client (read)
│   ├── PrometheusService.java         # Prometheus HTTP client
│   ├── TempoService.java              # Tempo / Grafana-proxy HTTP client
│   ├── OpenSearchService.java         # OpenSearch/Elasticsearch HTTP client (read)
│   ├── OpenSearchException.java       # Maps upstream failures to HTTP statuses
│   ├── LogQlSelector.java             # Safe single-matcher LogQL selector builder
│   ├── TempoJsonFilter.java           # Dot-path glob filter for Tempo JSON
│   ├── MonitoringEntry.java           # Unified monitoring data model (4 sources)
│   └── MonitoringHttpClientFactory.java # Shared HttpClient (default + optional extra CA trust)
├── orbitoutput/
│   ├── OrbitOutputSearchController.java # POST /api/orbit-output-search (SSE)
│   ├── OrbitOutputSearchService.java    # Loki query + optional LLM analysis
│   ├── OrbitOutputSearchRequest.java    # DTO: description, flowName, level, status, ...
│   └── OrbitOutputAnalyzeRequest.java   # DTO for analyze-only step (pre-fetched lines)
├── query/
│   ├── OrbitLogQueryController.java   # POST /api/query/orbit-logs (finite JSON, ViewAccess)
│   ├── OrbitLogQueryService.java      # Parameterised read of orbit_llm_logs metadata
│   ├── OrbitLogQueryRequest.java, OrbitLogFilter.java, OrbitLogEntryView.java
│   └── OrbitLogQueryException.java, DbFailureClassifier.java
├── repository/db/
│   └── LlmLogRepository.java          # JDBC queries on orbit_llm_logs (SQL injection protection)
└── service/
    ├── LlmService.java                # LLM client, multi-model failover, metrics
    ├── LlmLogDbHealthService.java     # Background SELECT 1 check of the orbit_logs database
    └── LlmConstants.java              # LLM API field name constants
```

### 3.2 AgentFlowService – Core Engine

[`AgentFlowService`](../backend-java/src/main/java/sk/innovaite/orbit/agents/AgentFlowService.java) is the heart of ORBIT. It manages the lifecycle of all agent flows.

#### Startup Sequence
```
@PostConstruct startFlows()
  └── startFlowsInternal(props, Instant.now())
        ├── For each enabled flow:
        │   ├── Initialize executionHistory ring-buffer (ArrayDeque, max 50)
        │   ├── Initialize effectiveWindowSeconds (adaptive)
        │   ├── Initialize consecutiveSuccesses counter
        │   ├── Set lastExecuted = now - windowMinutes (so first run fires immediately)
        │   └── Schedule runFlow() at fixed rate with staggered initial delay
        └── Stagger: 3s, 5s, 7s, ... (2s apart) to avoid thundering herd
```

#### Flow Types

| Flow Type | Data Source | Description |
|---|---|---|
| `LLM` | LOKI / TEMPO / OPENSEARCH | Sends logs/traces/documents to LLM for natural language analysis |
| `REGEX` | LOKI | Applies regex patterns to each log line deterministically |
| `CONDITION` | PROMETHEUS | Evaluates AND/OR metric threshold conditions |
| `JS` | LOKI / TEMPO / OPENSEARCH | Runs an embedded Rhino JavaScript script for deterministic analysis |
| `JUDGING` | LOKI | LLM analyzes per-source log windows; emits one judgment per source |
| `LLM_LOG_JS` | LLM_LOG (PostgreSQL) | JavaScript analysis of LLM request/response rows from orbit_llm_logs |

#### Data Sources

| Data Source | Description |
|---|---|
| `LOKI` | Log lines via Loki HTTP API |
| `PROMETHEUS` | Metric snapshot via Prometheus instant query |
| `TEMPO` | Distributed traces via Grafana proxy |
| `LLM_LOG` | LLM request/response rows from orbit_llm_logs PostgreSQL table |
| `OPENSEARCH` | Documents via OpenSearch Query DSL (`_search`); only `LLM` and `JS` flow types |

#### Flow Execution Cycle (`runFlow()`)
```
runFlow(flow)
  ├── Compute window: [lastExecuted, now]
  ├── Apply log exclusion rules (LogExclusion list) → drop matching lines
  ├── If all logs excluded: status = EXCLUDED, skip LLM/analysis
  ├── Fetch data from configured source (LOKI / PROMETHEUS / TEMPO / LLM_LOG / OPENSEARCH)
  ├── If no data: skip (lastExecuted NOT advanced) → wider window next cycle
  ├── observeLogs() → LogSourceRegistry
  ├── If flowType == REGEX:
  │   └── applyRegexPatterns() → FlowExecution
  ├── If flowType == CONDITION:
  │   └── MetricConditionEvaluator.evaluate() → FlowExecution
  ├── If flowType == JS or LLM_LOG_JS:
  │   └── Rhino JS engine executes script → FlowExecution
  ├── If flowType == JUDGING:
  │   ├── Group logs by source
  │   ├── Submit each source window to LLM
  │   └── Emit JudgmentLogResult per source
  └── If flowType == LLM:
      ├── Apply TempoJsonFilter (if TEMPO source) → reduce JSON tokens
      ├── Build prompt (substitute {from}, {to}, {logs})
      ├── Truncate: max 500 chars/line, max 200,000 total chars
      ├── Submit to llmExecutor (async)
      ├── Call LlmService.sendPrompt() with per-flow model override
      ├── Parse JSON response → FlowExecution
      ├── On ContextWindowExceededError: halve window, retry
      └── On success: expand window toward configured max (after 3 successes)
  ├── Store in executionHistory ring-buffer
  ├── Notify SSE listeners
  ├── recordWindowResult() → LogSourceRegistry
  ├── If ANOMALIES_FOUND: AgentFlowLokiReporter.reportFindings()
  └── If lokiEntryPerSpan=true: AgentFlowLokiReporter.reportExecutionPerSpan()
```

#### Adaptive Window Sizing
```
effectiveWindowSeconds starts at: windowMinutes * 60
On ContextWindowExceededError:
  effectiveWindowSeconds = max(MIN_WINDOW_SECONDS=30, effectiveWindowSeconds / 2)
  consecutiveSuccesses = 0
On success:
  consecutiveSuccesses++
  If consecutiveSuccesses >= SUCCESSES_BEFORE_EXPAND=3:
    effectiveWindowSeconds = min(configuredWindowSeconds, effectiveWindowSeconds * 2)
    consecutiveSuccesses = 0
```

#### In-Memory State (no primary database)
| State | Type | Description |
|---|---|---|
| `executionHistory` | `Map<String, Deque<FlowExecution>>` | Ring-buffer per flow (max 50) |
| `lastExecuted` | `Map<String, AtomicReference<Instant>>` | Last window end per flow |
| `effectiveWindowSeconds` | `Map<String, AtomicLong>` | Adaptive window size per flow |
| `consecutiveSuccesses` | `Map<String, AtomicLong>` | Success counter for window expansion |
| `flowFutures` | `Map<String, ScheduledFuture<?>>` | For schedule/next-run queries |
| `listeners` | `CopyOnWriteArrayList<FlowExecutionListener>` | SSE emitter callbacks |

#### Thread Model
```
agent-flow-scheduler (8 threads, ScheduledThreadPoolExecutor)
  └── Triggers runFlow() at fixed rate per flow

agent-flow-llm (ThreadPoolExecutor: core 4, max 16, queue 256, CallerRunsPolicy)
  └── Executes LLM calls asynchronously (non-blocking scheduler)

JS sandbox pool (JsScriptSandbox; agents.js-sandbox.pool-size=4, queue-size=8)
  └── Runs user JavaScript with a hard time limit (default 5 s), separate from the LLM pool
```

#### Additional AgentFlowService Operations
- **`executeNow(flowName)`** – manually triggers an immediate out-of-schedule execution.
- **`getFlowSchedule()`** – returns next-run epoch millis per flow.
- **`getEnvironmentSummary()`** – delegates to `LogSourceRegistry.buildSummary()`.
- **`getFlowStats()`** – returns rolling `FlowStats` record (ok/anomaly/error/no-logs counts, entries per minute).
- **`reload(newProps)`** – cancels all futures, clears state, restarts all flows with new config.

### 3.3 MonitoringController – SSE Streaming

[`MonitoringController`](../backend-java/src/main/java/sk/innovaite/orbit/controller/MonitoringController.java) manages real-time data streaming to the frontend.

```
Per SSE connection:
  ├── ScheduledExecutorService (3 threads) – one per source type
  │   └── scheduleAtFixedRate(pollIntervalSeconds)
  │       └── emitterExecutor.execute(() -> pushEntries(emitter, service.fetchLatest(), source))
  └── On completion/timeout/error: cancel scheduled future
```

Each SSE stream:
- Sends a `heartbeat` event when no new data (keeps connection alive).
- Sends `entry` events for each monitoring entry (JSON serialized).
- Entries sorted newest-first before sending.

**Additional endpoints beyond the four base streams:**

| Endpoint | Description |
|---|---|
| `GET /api/monitoring/opensearch/stream` | SSE stream from OpenSearch |
| `GET /api/monitoring/opensearch/indices` | List OpenSearch index names |
| `GET /api/monitoring/opensearch/fields?index=` | Sorted flattened field names of the index mapping |
| `GET /api/monitoring/opensearch/fields/{fieldName}/values?index=` | Top 50 values of a field |
| `GET /api/monitoring/loki/live-stream` | Per-service live log stream (`?labelKey=&labelValue=`) |
| `GET /api/monitoring/loki/logs-for-app` | Recent Loki logs for on-demand LLM analysis |
| `GET /api/monitoring/tempo/tags` | List all Tempo tag names |
| `GET /api/monitoring/tempo/tags/{tagName}/values` | Tempo tag values |

### 3.4 MonitoringConfigController – Runtime Poll Interval Management

[`MonitoringConfigController`](../backend-java/src/main/java/sk/innovaite/orbit/controller/MonitoringConfigController.java) exposes runtime adjustment of SSE polling intervals.

```
GET  /api/monitoring/config  → returns current poll-interval config for all sources
PUT  /api/monitoring/config  → updates poll intervals in-memory
                               (clamped to [5, 3600] seconds)
                               affects Prometheus, Loki (3 separate intervals), and Tempo
```

Changes are in-memory only; they reset on restart.

### 3.5 LlmService – Multi-Model Management

[`LlmService`](../backend-java/src/main/java/sk/innovaite/orbit/service/LlmService.java) manages the LLM integration with adaptive failover.

```
Initialization:
  ├── Parse LLM_API_MODELS → allModels list
  ├── Initialize modelStatuses map (all PENDING)
  └── Set primaryModel + activeModel (from LLM_API_MODEL or first in list)

@Scheduled health check (every 30s, parallel threads):
  └── For each model: POST /v1/chat/completions with minimal prompt
      ├── Success → status = UP, ModelStats updated
      └── Failure → status = DOWN, errorMessage recorded
          └── If activeModel went DOWN: auto-switch to first UP model
              └── When primaryModel recovers: restore activeModel

resolveModelForFlow(flow):
  └── Use flow.llmModel override if set, else use activeModel

sendPromptWithModel(prompt, model, callback):
  ├── Build OpenAI-compatible request body
  ├── POST to LLM_API_URL with OkHttp (JVM truststore + optional extra CAs)
  ├── Retry up to maxRetries=3 times on failure
  ├── Record Micrometer metrics (calls_total, duration, tokens)
  └── Return response text
```

**Model Status Tracking:**

| Record | Fields | Description |
|---|---|---|
| `ModelStatus` | status, errorMessage | UP/DOWN/PENDING + last error reason |
| `ModelStats` | callsPerMinute (60s rolling), successCount, errorCount, avgDurationMs | Per-model rolling statistics |

**Key distinction:** `primaryModel` = user's preferred model; `activeModel` = current model in use (may differ during failover).

### 3.6 LogSourceRegistry – Health Tracking

[`LogSourceRegistry`](../backend-java/src/main/java/sk/innovaite/orbit/agents/LogSourceRegistry.java) tracks per-service health without a database.

```
observeLogs(logs):
  ├── Group entries by source key (derived from Loki stream labels)
  └── For each source:
      ├── Update lastSeenAt, lastSeenAtMillis
      ├── Increment totalLogLines
      └── Increment errorLogLines (if level == error/fatal)

recordWindowResult(sourceKey, outcome, finding):
  ├── Append to windowHistory (max 20 windows)
  └── Update lastFinding, lastAnomalyAt, maxSeverityRecent

buildSummary():
  └── For each source:
      ├── Compute vitality score (0-100)
      ├── Determine state (ALIVE/NOISY/TROUBLED/SILENT/UNKNOWN)
      ├── Build trend sparkline (last ≤10 windows)
      └── Aggregate counts
```

### 3.7 AgentConfigService – Runtime Config Management

[`AgentConfigService`](../backend-java/src/main/java/sk/innovaite/orbit/agents/AgentConfigService.java) handles YAML configuration lifecycle.

```
Git source search order (priority):
  1. /config/agents.yml  (Docker mount / Kubernetes ConfigMap seed, read-only in Helm)
  2. ./config/agents.yml (local dev, relative to working directory)

Persistence mode (agents.persistence-mode / AGENTS_PERSISTENCE_MODE):
  git                  load and save the Git source file (default; edits are lost if it is read-only)
  runtime-persistence  save UI edits to agents.runtime-persistence-path (writable volume / PVC);
                       on startup that file wins over the Git source
  configmap            save UI edits to the ConfigMap agents.runtime-configmap-name through the
                       Kubernetes API (AgentConfigMapStore, pod ServiceAccount, optimistic
                       concurrency); on startup the ConfigMap wins, Git source is the first-boot
                       fallback. No volume needed, the pod is stateless.

applyYaml(yaml):
  ├── parseYaml(yaml) → AgentFlowProperties (validates structure)
  ├── persist(yaml) → file or ConfigMap, depending on the mode
  ├── currentYaml.set(yaml) (in-memory copy)
  └── agentFlowService.reload(parsed) → cancels + restarts all flows
```

### 3.8 MetricConditionEvaluator – Prometheus Threshold Conditions

[`MetricConditionEvaluator`](../backend-java/src/main/java/sk/innovaite/orbit/agents/MetricConditionEvaluator.java) evaluates conditions for `CONDITION`-type flows.

```
evaluate(flow, prometheusData):
  ├── For each MetricCondition in flow:
  │   ├── Parse operator: >, >=, <, <=, ==, !=
  │   ├── Apply labelFilter to narrow series
  │   └── Compare metric value against threshold
  ├── Combine results with conditionLogic (AND / OR)
  └── Return EvaluationResult:
      ├── hit (boolean)
      ├── summary text
      ├── findings list
      └── formatted metric snapshot text (for Loki reporting)
```

### 3.9 Incident Search – Agentic Pipeline

[`IncidentSearchController`](../backend-java/src/main/java/sk/innovaite/orbit/incident/IncidentSearchController.java) and [`IncidentSearchService`](../backend-java/src/main/java/sk/innovaite/orbit/incident/IncidentSearchService.java) implement a 3-step agentic incident investigation (POST, SSE response, timeout: 10 minutes).

```
POST /api/incident-search
  Request: { description, fromIso, toIso, maxLines=500 }

Step 1 – Query Extraction (SSE: STATUS → QUERIES):
  └── LLM: "Given this incident description, generate LogQL queries"
      → List of targeted LogQL query strings

Step 2 – Log Retrieval (SSE: LOG_LINES):
  └── For each query: LokiService.fetchRange()
      → Deduplicated log lines (across queries)

Step 3 – Analysis (SSE: ANALYSIS):
  └── LLM: "Analyze these log lines, produce incident report"
      → Final markdown report

SSE event types: STATUS | QUERIES | LOG_LINES | ANALYSIS | ERROR
```

Default window: last 48 hours if fromIso/toIso omitted.

### 3.10 Orbit Output Search – Agent Log Analysis

[`OrbitOutputSearchController`](../backend-java/src/main/java/sk/innovaite/orbit/orbitoutput/OrbitOutputSearchController.java) and [`OrbitOutputSearchService`](../backend-java/src/main/java/sk/innovaite/orbit/orbitoutput/OrbitOutputSearchService.java) search ORBIT's own agent output logs in Loki.

```
POST /api/orbit-output-search
  Request: { description, flowName?, level?, status?, fromIso?, toIso?, maxLines?, searchOnly? }
  ├── Build LogQL query scoped to service_name="orbit-agent"
  ├── Apply filters: flowName, level, status labels
  ├── LokiService.fetchRange() → log lines
  └── If !searchOnly: LLM analysis step (SSE)

POST /api/orbit-output-search/analyze
  Request: { description, logLines, filterSummary, fromIso, toIso }
  └── LLM analysis on pre-fetched log lines (decoupled analyze step)
```

### 3.11 LlmLogRepository – PostgreSQL LLM Log Access

[`LlmLogRepository`](../backend-java/src/main/java/sk/innovaite/orbit/repository/db/LlmLogRepository.java) provides JDBC access to the `orbit_llm_logs` table (populated by LiteLLM proxy ETL).

```
Methods:
  findByQuery(count, sqlWhereClause):
    ├── Fetches up to N random rows from last 7 days
    ├── Optional user-supplied SQL WHERE clause
    └── SQL injection protection: blocked keyword list

  findRandom(count):
    └── N random rows without filter

  findFirstByQuery(sqlWhereClause):
    └── One sample row with pretty-printed requestJson/responseJson
```

`LlmLogEntity` maps 42+ fields including `requestPayload`/`responsePayload` (JSONB as `Map<String,Object>`), LLM metadata (model, tokens, spend, cache_hit, has_tool_calls, etc.), and ETL fields.

### 3.12 OpenSearchService – Fourth Monitoring Source

[`OpenSearchService`](../backend-java/src/main/java/sk/innovaite/orbit/monitoring/OpenSearchService.java) queries OpenSearch/Elasticsearch for firewall and security logs.

```
Methods:
  fetchLatest()  → recent hits as List<MonitoringEntry>
  fetchRange()   → time-bounded query
  fetchIndexNames() → list of index patterns
  fetchFieldNames() → sorted flattened field names from _mapping ('.keyword' subfields skipped)
  fetchFieldValues() → top 50 values (terms aggregation, falls back to '.keyword')

Auth: API key or Basic Auth (configurable; API key takes precedence)
HTTP: shared JDK HttpClient from MonitoringHttpClientFactory
TLS: JVM trust store + optional extra CA (ORBIT_TLS_CA_CERT_PATH); trust-all only via -Dorbit.trustAllCerts=true
Body: built with Jackson; the query must be a single JSON object – invalid/trailing JSON is rejected (400), never spliced into the request
Parses: hits._source → MonitoringEntry objects
```

The discovery endpoints (`/indices`, `/fields`, `/fields/{fieldName}/values`) are public like the other monitoring endpoints. `fieldName` must match `^[A-Za-z0-9_@.\-]+$` and `index` must match `^[A-Za-z0-9_*,.\-]+$`, otherwise the response is `400`. A blank `index` means `monitoring.opensearch.default-index`.

Errors of the discovery endpoints are returned as JSON `{"error":"error","message":"..."}`; the message never contains the OpenSearch URL or credentials:

| Status | Cause |
|---|---|
| 400 | Invalid query or field/index name |
| 404 | Index not found |
| 502 | Upstream failure, rejected credentials (HTTP 401/403), TLS error, or OpenSearch unreachable |
| 504 | Timeout |
| 503 | OpenSearch disabled or not configured |

The SSE stream `/opensearch/stream` stays lenient: a failed poll is logged and yields a heartbeat, the stream is not broken.

**Agent flows:** with `source: OPENSEARCH` the flow uses `opensearch-query` (a single Query DSL clause as a JSON object string; blank = `monitoring.opensearch.default-query`) and `opensearch-index` (blank = `monitoring.opensearch.default-index`). `max-lines` is the hit limit and an `@timestamp` range for the flow window is applied automatically. Entries are formatted like log lines, so the `{logs}` placeholder works. A failed fetch logs the reason (HTTP status / OpenSearch reason) at WARN.

### 3.13 TempoJsonFilter – Token Reduction for LLM

[`TempoJsonFilter`](../backend-java/src/main/java/sk/innovaite/orbit/monitoring/TempoJsonFilter.java) filters Tempo trace JSON using dot-path glob patterns before sending to LLM.

Supported pattern syntax:
- `*` – single path segment wildcard
- `**` – recursive multi-segment wildcard
- `?` – single character wildcard
- `[key=value]` – bracket key=value filter (e.g., `attributes[key=sydafa.rules.*]`)

### 3.14 Micrometer Metrics (Self-Instrumentation)

[`MetricsConfig`](../backend-java/src/main/java/sk/innovaite/orbit/config/MetricsConfig.java) registers ORBIT's own observability metrics (Four Golden Signals + LLM-specific):

| Metric | Labels | Description |
|---|---|---|
| `http_server_requests_seconds_count` | method, status, uri, outcome | HTTP traffic (auto from Spring Boot Actuator) |
| `sse_polls_total` | source | SSE poll cycles per monitoring source |
| `sse_poll_duration_seconds` | source | SSE poll cycle duration |
| `requests_failed_total` | error_type | Failed request counter |
| `errors_total` | type | Error counter |
| `memory_used_bytes` | type (heap/non-heap) | JVM memory gauge |
| `thread_pool_utilization` | pool | Thread pool gauge |
| `llm_calls_total` | model, status | LLM API call counter |
| `llm_call_duration_seconds` | model | LLM call latency histogram |
| `llm_tokens_input_total` | model | Input tokens counter |
| `llm_tokens_generated_total` | model | Output tokens counter |
| `anomalies_detected_total` | type | Anomaly detection counter |
| `analysis_duration_seconds` | analysis_type | Flow analysis duration |
| `flow_executions_total` | status | Flow execution counter |

**Note:** Historical custom metrics `requests_total` and `request_duration_seconds` were removed — they only counted SSE poll cycles, not real HTTP traffic. Use `http_server_requests_seconds_count` from Spring Boot Actuator instead.

These metrics are scraped by Prometheus and visible in ORBIT's own monitoring dashboards.

### 3.15 OpenTelemetry Tracing

ORBIT instruments itself with OpenTelemetry and pushes traces to Tempo via OTLP HTTP. Configuration via environment variables (see Section 7.3). This means ORBIT's own execution traces appear in Tempo alongside the application traces it monitors.

### 3.16 REST API Reference

> **Access (Keycloak mode).** `/api/agents/manage/**`, `/api/agents/config/**` and `/api/monitoring/config/**` need `orbitManagement` (or a PAT with a `manage:*` scope). `/api/llm/prompt*`, `/api/incident-search/**`, `/api/orbit-output-search/**`, `GET /api/monitoring/loki/logs-for-app` and `/api/query/**` need any ORBIT role (or a PAT with `view:read` or a `manage:*` scope). `/api/access-tokens/**` needs a Keycloak login. Everything else, including `POST /api/agents/execute/{flowName}`, is public. Without Keycloak configured everything is open. Details in section 8.1.

#### Agent Flow Endpoints (`/api/agents/**`)

| Method | Path | Description |
|---|---|---|
| GET | `/api/agents/status` | Agent system status (enabled, flow count, total executions, config path) |
| GET | `/api/agents/flows` | Names of enabled flows |
| GET | `/api/agents/executions` | All recent executions, newest first |
| GET | `/api/agents/executions/stream` | SSE: live execution stream |
| GET | `/api/agents/executions/{flowName}` | Executions for a specific flow |
| GET | `/api/agents/flow-stats` | Per-flow rolling statistics |
| GET | `/api/agents/environment-summary` | Environment health summary |
| GET | `/api/agents/schedule` | Next scheduled execution times per flow |
| POST | `/api/agents/execute/{flowName}` | Trigger immediate execution |
| GET | `/api/agents/config` | Get current agents.yml as plain text |
| GET | `/api/agents/config/export` | Export selected flows as YAML download |
| PUT | `/api/agents/config` | Apply new agents.yml (with import mode) |
| POST | `/api/agents/config/import` | Upload agents.yml file |
| POST | `/api/agents/config/preview` | Preview YAML parse result without applying |
| GET | `/api/agents/manage/flows` | List all flows as structured JSON |
| GET | `/api/agents/manage/flows/{name}` | Get single flow by name |
| POST | `/api/agents/manage/flows` | Create new flow |
| PUT | `/api/agents/manage/flows/{name}` | Update flow |
| DELETE | `/api/agents/manage/flows/{name}` | Delete flow |
| GET | `/api/agents/manage/groups` | List all flow groups |
| POST | `/api/agents/manage/groups` | Create flow group |
| PUT | `/api/agents/manage/groups/{name}` | Update flow group |
| DELETE | `/api/agents/manage/groups/{name}` | Delete flow group |
| POST | `/api/agents/manage/tempo/test-json-filter` | Test Tempo JSON path filter against live span |
| POST | `/api/agents/manage/tempo/find-first-span` | Find first Tempo span matching a live query |
| POST | `/api/agents/manage/llm-log/fetch-sample` | Fetch sample row from orbit_llm_logs |
| POST | `/api/agents/manage/js/test` | Test a JavaScript (JS/JUDGING) analysis script |
| POST | `/api/agents/manage/js/test-llm-log` | Test a LLM_LOG_JS JavaScript script |
| POST | `/api/agents/manage/js/test-judgment` | Test a JUDGING judgment JavaScript script |
| GET | `/api/agents/manage/flows/{name}/yaml` | Get one flow as scoped YAML |
| PUT | `/api/agents/manage/flows/{name}/yaml` | Save one flow from scoped YAML |
| POST | `/api/agents/manage/verifier/run-single` | Run one verifier LLM call (synchronous) |
| POST | `/api/agents/manage/judgment/run-single` | Run one judgment LLM call (synchronous) |
| POST | `/api/agents/manage/verifier/run-single/async` | Start a verifier call in the background (`LlmTestJobService`) |
| POST | `/api/agents/manage/judgment/run-single/async` | Start a judgment call in the background |
| GET | `/api/agents/manage/llm-test-jobs/{jobId}` | Poll a background job |
| DELETE | `/api/agents/manage/llm-test-jobs/{jobId}` | Remove a background job |

#### Monitoring Endpoints (`/api/monitoring/**`)

| Method | Path | Description |
|---|---|---|
| GET | `/api/monitoring/prometheus/stream` | SSE: Prometheus metrics stream |
| GET | `/api/monitoring/loki/stream` | SSE: Loki logs stream |
| GET | `/api/monitoring/loki/live-stream` | SSE: Per-service live log stream |
| GET | `/api/monitoring/loki/labels` | List Loki label names |
| GET | `/api/monitoring/loki/labels/{labelName}/values` | Loki label values |
| GET | `/api/monitoring/prometheus/labels` | List Prometheus label names (`__name__` = metric names) |
| GET | `/api/monitoring/prometheus/labels/{labelName}/values` | Prometheus label values |
| GET | `/api/monitoring/status` | Enabled state and URL of each monitoring source |
| GET | `/api/monitoring/loki/logs-for-app` | Recent Loki logs for on-demand LLM analysis |
| GET | `/api/monitoring/tempo/stream` | SSE: Tempo traces stream |
| GET | `/api/monitoring/tempo/tags` | List all Tempo tag names |
| GET | `/api/monitoring/tempo/tags/{tagName}/values` | Tempo tag values |
| GET | `/api/monitoring/orbit-agent/stream` | SSE: ORBIT's own agent Loki logs |
| GET | `/api/monitoring/opensearch/stream` | SSE: OpenSearch log stream |
| GET | `/api/monitoring/opensearch/indices` | List OpenSearch index names |
| GET | `/api/monitoring/opensearch/fields` | Field names of an index (`?index=`) |
| GET | `/api/monitoring/opensearch/fields/{fieldName}/values` | Top 50 values of a field (`?index=`) |
| GET | `/api/monitoring/config` | Get current poll-interval config |
| PUT | `/api/monitoring/config` | Update poll intervals in-memory |

#### LLM Endpoints (`/api/llm/**`)

| Method | Path | Description |
|---|---|---|
| GET | `/api/llm/models` | List all models with status |
| POST | `/api/llm/active-model` | Switch active model |
| POST | `/api/llm/primary-model` | Set primary (preferred) model |
| POST | `/api/llm/prompt` | Streaming LLM prompt (SSE) |
| POST | `/api/llm/prompt/sync` | Synchronous (non-streaming) LLM call |

#### Agentic Search Endpoints

| Method | Path | Description |
|---|---|---|
| POST | `/api/incident-search` | SSE: 3-step agentic incident investigation |
| POST | `/api/orbit-output-search` | SSE: Orbit-agent log search + optional LLM analysis |
| POST | `/api/orbit-output-search/analyze` | SSE: LLM analysis on pre-fetched log lines |
| POST | `/api/query/orbit-logs` | JSON (not SSE): finite list of `orbit_llm_logs` metadata for a window of at most 31 days; exact-match filters, `limit` 1..1000. Used by scripts and agents, not by the UI. `503` when the database is unreachable |

#### Access Token Endpoints (`/api/access-tokens/**`)

Keycloak login only (a token can never manage tokens). Only exists when Keycloak is configured; otherwise 404. A token id that belongs to another user answers 404.

| Method | Path | Description |
|---|---|---|
| GET | `/api/access-tokens` | List my tokens (metadata only, never the secret) |
| GET | `/api/access-tokens/options` | Limits (max lifetime, per-user cap) and the scopes I may grant |
| POST | `/api/access-tokens` | Create a token (`name`, `scopes`, `expiresInDays` or `unlimited`). The value is returned once, in this response only |
| POST | `/api/access-tokens/{id}/rotate` | New secret for the same token, optional new lifetime; the old one stops working immediately |
| DELETE | `/api/access-tokens/{id}` | Delete a token |

#### Other Endpoints

| Method | Path | Description |
|---|---|---|
| GET | `/api/status` | Application health status |
| GET | `/orbit/swagger-ui/index.html` | Interactive API documentation |

---

## 4. Frontend Architecture

### 4.1 Angular Application Structure

```
frontend/src/app/
├── app.component.ts              # Root component (nav shell)
├── app.config.ts                 # Angular providers (HttpClient, Router, Keycloak init + bearer interceptor)
├── app.routes.ts                 # Lazy-loaded route definitions
├── core/
│   └── guards/
│       └── auth.guard.ts                 # Keycloak login + role check for protected routes
├── shared/
│   └── confirm-clear-dialog.component.ts
├── features/
│   ├── home/
│   │   └── home.component.ts             # Dashboard (standalone, OnPush)
│   ├── monitoring/
│   │   └── monitoring.component.ts       # Monitoring tabs; not routed (no entry in app.routes.ts)
│   ├── access-tokens/
│   │   ├── access-tokens.component.ts    # Personal access tokens list (/account/access-tokens)
│   │   └── create-/rotate-/token-reveal-/token-confirm-dialog.component.ts
│   ├── agents/
│   │   └── agents.component.ts           # Agent flow executions (standalone, OnPush)
│   ├── agent-management/
│   │   ├── agent-list.component.ts       # Flow CRUD list with groups + YAML import/export
│   │   ├── agent-edit.component.ts       # Full flow editor (all types, Monaco, live testers)
│   │   ├── delete-confirm-dialog.component.ts
│   │   ├── import-yaml-dialog.component.ts  # 3-mode YAML import preview dialog
│   │   └── monaco-editor.component.ts    # Monaco Editor wrapper (YAML/JS/JSON)
│   ├── chat/
│   │   └── chat.component.ts             # LLM chat (standalone, OnPush)
│   ├── hitparade/
│   │   └── hitparade.component.ts        # Animated anomaly bubble visualisation
│   ├── incident-search/
│   │   └── incident-search.component.ts  # AI-powered incident investigation
│   ├── live-logs/
│   │   └── live-logs.component.ts        # Real-time per-service log viewer
│   ├── llm-requests/
│   │   └── llm-requests.component.ts     # Background AI task manager
│   ├── loki-queries/
│   │   └── loki-queries.component.ts     # Loki label discovery + LogQL builder
│   ├── monitoring-settings/
│   │   └── monitoring-settings.component.ts  # Runtime poll-interval config UI
│   ├── orbit-output-search/
│   │   └── orbit-output-search.component.ts  # Orbit-agent log search + LLM analysis
│   ├── opensearch-queries/
│   │   └── opensearch-queries.component.ts   # OpenSearch field discovery + Query DSL builder
│   ├── prometheus-queries/
│   │   └── prometheus-queries.component.ts   # Prometheus metric discovery + PromQL builder
│   └── tempo-queries/
│       └── tempo-queries.component.ts    # Tempo tag discovery + TraceQL builder
└── services/
    ├── monitoring.service.ts             # SSE client for monitoring sources (5 sources)
    ├── monitoring-config.service.ts      # HTTP client for poll-interval config
    ├── llm-websocket.service.ts          # LLM SSE client + multi-model management (name is historical; no WebSocket)
    ├── llm-task.service.ts               # Global background LLM task manager
    ├── auth-fetch.service.ts             # Bearer header + lazy login for raw fetch() SSE POSTs (401 -> login, 403 -> message)
    ├── access-token.service.ts           # HTTP client for /api/access-tokens
    ├── yaml-highlight.service.ts         # YAML syntax highlighting for the inline config editor
    └── agent-management.service.ts       # Agent CRUD + groups + tools HTTP service
```

### 4.2 Routing

All routes use **lazy loading** (dynamic `import()`):

| Path | Component | Guard | Description |
|---|---|---|---|
| `/` | `HomeComponent` | none | Dashboard |
| `/chat` | `ChatComponent` | none | LLM chat (no menu entry; prompts need an ORBIT role in Keycloak mode) |
| `/agents` | `AgentsComponent` | none | Agent flow executions |
| `/agents/manage` | `AgentListComponent` | `AuthGuard`, role `orbitManagement` | Flow management list |
| `/agents/manage/:name` | `AgentEditComponent` | `AuthGuard`, role `orbitManagement` | Flow editor (`new` for a new flow) |
| `/hitparade` | `HitparadeComponent` | none | Animated anomaly tracker |
| `/incident-search` | `IncidentSearchComponent` | none | AI-powered incident investigation |
| `/live-logs` | `LiveLogsComponent` | none | Real-time per-service log viewer (opened from Environment Pulse cards) |
| `/llm-requests` | `LlmRequestsComponent` | none | Background AI task manager |
| `/loki-queries` | `LokiQueriesComponent` | none | Loki label discovery + LogQL builder |
| `/prometheus-queries` | `PrometheusQueriesComponent` | none | Prometheus metric discovery + PromQL builder |
| `/tempo-queries` | `TempoQueriesComponent` | none | Tempo tag discovery + TraceQL builder |
| `/opensearch-queries` | `OpenSearchQueriesComponent` | none | OpenSearch field discovery + Query DSL builder |
| `/monitoring-settings` | `MonitoringSettingsComponent` | `AuthGuard`, role `orbitManagement` | Runtime poll-interval configuration |
| `/account/access-tokens` | `AccessTokensComponent` | `AuthGuard` (login only) | Personal access tokens |
| `/orbit-output-search` | `OrbitOutputSearchComponent` | none | Orbit-agent log search |
| `**` | redirect to `/` | none | Catch-all |

The toolbar groups the routes into menus: **Agents** (Agents, Manage Agents), **Queries** (Loki, Prometheus, Tempo, OpenSearch), **Configuration** (Poll Intervals) and, when Keycloak is configured, a user menu (Access tokens, Login/Logout).

#### Authentication on the client
- [`initKeycloak`](../frontend/src/app/app.config.ts) runs as an `APP_INITIALIZER`. With an empty `environment.keycloak.url` (local dev) it does nothing and the app runs without login. Otherwise it initialises `keycloak-js` with PKCE (`S256`) and `checkLoginIframe: false`, and does **not** force a login at startup.
- `keycloak-angular`'s bearer interceptor attaches the JWT to `HttpClient` calls, except for the public URLs listed in `bearerExcludedUrls` (status, monitoring streams, label/tag/index discovery).
- [`AuthGuard`](../frontend/src/app/core/guards/auth.guard.ts): an unauthenticated user is redirected to Keycloak and returned to the requested URL; an authenticated user without the route's `roles` is redirected to `/`. With Keycloak not configured the guard also ends at `/`, so guarded pages are unreachable in local dev.
- [`AuthFetchService`](../frontend/src/app/services/auth-fetch.service.ts) covers the `fetch()`-based SSE POSTs, which bypass the interceptor: it adds the Bearer header, starts a silent Keycloak login on 401 (lazy login) and returns a role-agnostic message on 403. Used by chat, `LlmTaskService`, incident search and orbit output search.

### 4.3 Change Detection Strategy

All components use `ChangeDetectionStrategy.OnPush` for performance. Manual `markForCheck()` is called after SSE events arrive (which run outside Angular's zone).

### 4.4 MonitoringService – SSE Client

[`MonitoringService`](../frontend/src/app/services/monitoring.service.ts) is a singleton (`providedIn: 'root'`) that manages `EventSource` connections.

```
State per source:
  ├── EventSource instance
  ├── BehaviorSubject<MonitoringEntry[]> (ring-buffer observable)
  ├── BehaviorSubject<boolean> (connected status)
  └── MonitoringEntry[] buffer (max 200 entries, newest-first)

connect(source):
  ├── Create EventSource(sseUrl(source))
  ├── addEventListener('entry') → pushEntry() → emit()
  ├── addEventListener('heartbeat') → mark connected
  └── onerror → close, mark disconnected, reconnect after 5s

pushEntry(source, entry):
  ├── buf.push(entry)
  ├── buf.sort((a,b) => b.epochMillis - a.epochMillis)
  ├── if buf.length > 200: buf.splice(200)
  └── emit() → subject.next([...buf])
```

### 4.5 SSE URL Mapping

| Source | SSE URL |
|---|---|
| `PROMETHEUS` | `/api/monitoring/prometheus/stream` |
| `LOKI` | `/api/monitoring/loki/stream` |
| `TEMPO` | `/api/monitoring/tempo/stream` |
| `ORBIT_AGENT` | `/api/monitoring/orbit-agent/stream` |
| `OPENSEARCH` | `/api/monitoring/opensearch/stream` |

### 4.6 LlmTaskService – Background AI Tasks

[`LlmTaskService`](../frontend/src/app/services/llm-task.service.ts) is a global singleton for "fire and forget" LLM analysis from any screen.

```
State:
  └── BehaviorSubject<LlmTask[]>  (all tasks)

submit(title, context, prompt):
  ├── Create task with PENDING status
  ├── Fire fetch()-based SSE request in background thread
  ├── Transition: PENDING → RUNNING → DONE / ERROR
  ├── Browser Notification API: notify on completion
  └── Accumulate streaming response text

Operations:
  ├── dismiss(taskId) → remove one task
  ├── dismissAll() → remove all completed tasks
  └── unreadCount$ observable

Used by: HitparadeComponent, LiveLogsComponent, HomeComponent
```

### 4.7 Feature Components

#### HitparadeComponent
Animated canvas visualization of live anomalies and errors. Floating severity-coloured bubbles (critical/high/medium/low) appear as anomalies arrive via SSE. Dual leaderboards: "Top Services" (from environment-summary API) and "Top Agents" (from SSE stream). Per-bubble and global "LLM Summarize" buttons dispatch tasks to `LlmTaskService`.

#### IncidentSearchComponent
AI-powered incident investigation UI. Free-text description input (error message, e-mail thread, stack trace). Time range shortcuts (1h to 7d) + custom datetime picker. Uses `fetch()` + `ReadableStream` (not `EventSource`) for POST-based SSE. Displays: activity log, derived LogQL queries, retrieved log lines table, and final markdown incident report.

#### LiveLogsComponent
Real-time log viewer for a specific service/label. Navigated to with `?labelKey=&labelValue=&sourceName=` query params from other screens. Ring-buffer of 500 entries. Pause/resume with buffer flush. Auto-scroll. Level filter chips (ERROR/WARNING/INFO/DEBUG/TRACE/UNKNOWN). Multi-select log lines → "LLM Analyze selected" dispatches to `LlmTaskService`. SSE via `/api/monitoring/loki/live-stream`.

#### LlmRequestsComponent
Global background LLM task manager panel. Shows pending/running/done/error tasks as collapsible cards. Expand/collapse all. Dismiss individual or all completed. Markdown renderer with table support. Shows task duration. Subscribes to `LlmTaskService`.

#### LokiQueriesComponent
Loki label/value discovery and LogQL query builder. Fetches all label names and values. Groups labels into primary/context/other categories. Click/Ctrl+Click chip multi-select builds combined LogQL query. "Build agent from query" navigates to the new-flow editor pre-filled with the query. Live-reload.

#### PrometheusQueriesComponent
Prometheus metric discovery and PromQL query builder. Infers metric type (counter/gauge/histogram/summary) from name suffix. Paginated accordion with search and type filter chips. Multi-select metrics. "Create new agent" navigates to the new-flow editor pre-filled. Paginated compact table.

#### TempoQueriesComponent
Tempo tag discovery and TraceQL query builder. Fetches tag names and values (per-request 10s timeout). Primary/context/other categorization. "Build agent from query" navigates to the new-flow editor pre-filled.

#### OpenSearchQueriesComponent
OpenSearch field discovery and Query DSL builder. Index selector (default `logs-*-infra`, discovered indices, or a custom pattern); fields are listed per index (`/opensearch/fields`) and values are loaded lazily when a field panel is opened (`/opensearch/fields/{fieldName}/values`). Value chips support click and Ctrl+click multi-select. Generates sample Query DSL fragments (`term`/`terms`/`bool.must`/`match`/`query_string`/`range`) with copy to clipboard. "Build agent from query" navigates to `/agents/manage/new` pre-filled with `opensearchQuery`, `opensearchIndex` and `source=OPENSEARCH`. Like the other builders it only builds queries; it does not execute them or show results.

#### AccessTokensComponent
Personal access token management under the user menu (`/account/access-tokens`). Lists the user's tokens (name, prefix, permissions, created, lifetime with Active / Expires soon / Expired badge, last used) and offers generate, rotate and delete through dialogs. Creation offers presets of 7, 30, 60, 90, 180 or 365 days or *Never until revoked* when the server allows it (`unlimitedLifetimeAllowed` from `GET /api/access-tokens/options`). Permission checkboxes (`manage:read`, `manage:write`) are only offered to users with `orbitManagement`. The secret is displayed once in a reveal dialog.

#### MonitoringSettingsComponent
Runtime poll-interval configuration UI. Three cards: Prometheus (1 interval), Loki (3 separate intervals), Tempo (1 interval). Reads from/writes to `/api/monitoring/config`. Human-readable labels ("2 min"). In-memory only — warns user on page.

#### OrbitOutputSearchComponent
Orbit-agent log search UI. Dropdown populated with actual flow names. Filters: flowName, level, status. Time range shortcuts + custom datetime. Two-step workflow: Search (Loki fetch only) → optional "LLM Analyze". Decoupled SSE calls for fetch and analyze phases.

#### AgentEditComponent
Full flow editor with reactive form (`FormGroup`/`FormArray`). Supports all 6 flow types with conditional sections. Tab layout: General, Source, Analysis, Options. Includes:
- Monaco Editor for YAML/JS scripts.
- JSON filter tester: fetch real Tempo span, apply TempoJsonFilter, view result.
- "Find first span" live Tempo query helper.
- JS script tester with sample data.
- LLM_LOG_JS tester with sample row fetch from PostgreSQL.
- OpenSearch source: index input with suggestions from `/opensearch/indices` and a query textarea.
- Pre-fillable from `?logQuery=`, `?promqlQuery=`, `?opensearchQuery=`, `?opensearchIndex=`, `?source=`, etc. query params (used by query-builder screens).

#### MonacoEditorComponent
Lightweight Angular wrapper for the Monaco Editor. AMD loader, `ResizeObserver` for layout. Supports `javascript`, `json`, and `text` language modes with dark theme. Used in `AgentEditComponent` and `AgentListComponent`.

---

## 5. Data Flow Diagrams

### 5.1 Agent Flow Execution

```
[Scheduler] ──trigger──► [AgentFlowService.runFlow()]
                                │
                    ┌───────────▼───────────┐
                    │  Apply Log Exclusions  │
                    │  (LogExclusion rules)  │
                    └───────────┬───────────┘
                                │
                    ┌───────────▼───────────┐
                    │  Fetch data by source: │
                    │  LOKI / PROMETHEUS /   │
                    │  TEMPO / LLM_LOG /     │
                    │  OPENSEARCH            │
                    └───────────┬───────────┘
                                │
                    ┌───────────▼───────────┐
                    │  LogSourceRegistry     │
                    │  .observeLogs()        │
                    └───────────┬───────────┘
                                │
    ┌──────────┬────────────────┼────────────────┬──────────┐
    │ REGEX    │ CONDITION      │ JS/LLM_LOG_JS  │ LLM/JUDGING
    ▼          ▼                ▼                ▼
 applyRegex  MetricCond-    Rhino JS         Build prompt
             Evaluator      Engine           TempoJsonFilter
                │               │            LlmService
                │               │            .sendPrompt()
                └───────────────┴─────────────────┘
                                │ FlowExecution
                    ┌───────────▼───────────┐
                    │  Store in ring-buffer  │
                    │  Notify SSE listeners  │
                    │  recordWindowResult()  │
                    └───────────┬───────────┘
                                │ if ANOMALIES_FOUND
                    ┌───────────▼───────────┐
                    │  AgentFlowLokiReporter │
                    │  .reportFindings()     │
                    │  .reportExecutionPerSpan() (if lokiEntryPerSpan)
                    └───────────────────────┘
```

### 5.2 Real-Time Monitoring SSE

```
[Browser] ──GET /api/monitoring/loki/stream──► [MonitoringController]
                                                        │
                                            ┌───────────▼───────────┐
                                            │  ScheduledExecutorService│
                                            │  every N seconds:      │
                                            │  LokiService.fetchLatest│
                                            └───────────┬───────────┘
                                                        │ List<MonitoringEntry>
                                            ┌───────────▼───────────┐
                                            │  pushEntries()         │
                                            │  sort newest-first     │
                                            │  emitter.send(entry)   │
                                            └───────────┬───────────┘
                                                        │ SSE events
                                            ◄───────────┘
[MonitoringService]
  ├── addEventListener('entry') → pushEntry()
  ├── sort + cap ring-buffer (max 200)
  └── BehaviorSubject.next([...buf])
          │
[Component] ← async pipe / subscribe
```

### 5.3 Agent Config Reload

```
[UI: AgentEditComponent]
  └── PUT /api/agents/config (YAML text)
          │
[AgentFlowController.applyConfig()]
  └── AgentConfigService.applyYaml(yaml)
          ├── parseYaml() → validate
          ├── persist() → file or ConfigMap (per persistence mode)
          ├── currentYaml.set(yaml)
          └── AgentFlowService.reload(newProps)
                  ├── cancelAllFutures() → stop all scheduled tasks
                  ├── props = newProps
                  ├── lastExecuted.clear()
                  ├── effectiveWindowSeconds.clear()
                  └── startFlowsInternal(newProps, Instant.now())
                          └── Schedule new tasks (staggered)
```

### 5.4 Incident Search Agentic Pipeline

```
[Browser: POST /api/incident-search]  (ReadableStream SSE)
          │
[IncidentSearchController]
  └── IncidentSearchService.search(request, emitter)
          │
   SSE: STATUS("Starting...")
          │
Step 1:  ┌───────────▼───────────┐
         │  LLM: Extract LogQL   │
         │  queries from         │
         │  incident description │
         └───────────┬───────────┘
   SSE: QUERIES([...])
          │
Step 2:  ┌───────────▼───────────┐
         │  For each query:       │
         │  LokiService.fetchRange│
         │  Deduplicate results   │
         └───────────┬───────────┘
   SSE: LOG_LINES([...])
          │
Step 3:  ┌───────────▼───────────┐
         │  LLM: Analyze logs,   │
         │  produce incident      │
         │  report (markdown)     │
         └───────────┬───────────┘
   SSE: ANALYSIS("# Incident Report...")
```

---

## 6. Key Design Patterns

### 6.1 Server-Sent Events (SSE) for Real-Time Push
ORBIT uses SSE (not WebSockets) for all real-time data:
- **Simpler**: unidirectional, HTTP/1.1 compatible, auto-reconnect built into browsers.
- **Nginx-friendly**: `proxy_buffering off` + `X-Accel-Buffering: no` headers.
- **No timeout**: `SseEmitter(0L)` – connections stay open indefinitely.
- **Heartbeat**: empty events keep connections alive through proxies.
- **POST-based SSE**: agentic pipelines (Incident Search, Orbit Output Search) use `fetch()` + `ReadableStream` to support POST bodies with SSE responses, since `EventSource` only supports GET.

### 6.2 In-Memory Ring-Buffer (No Primary Database)
All agent state is in-memory:
- **Execution history**: `Deque<FlowExecution>` per flow, max 50 entries.
- **Log source health**: `Map<String, SourceState>` in `LogSourceRegistry`.
- **Monitoring buffers**: `MonitoringEntry[]` per source in the frontend (max 200).
- **Trade-off**: state resets on restart; no persistence needed for the use case.

The optional `orbit_logs` PostgreSQL connection is read-only and used for `LLM_LOG`/`LLM_LOG_JS` flows, the flow editor's sample-row fetch and `POST /api/query/orbit-logs`. Orbit's own database (`db.enabled`) holds only access tokens and their usage journal; no agent state lives in it.

### 6.3 Adaptive Window Sizing
Handles LLM context window limits gracefully:
- Binary search-like halving on overflow.
- Gradual restoration after consecutive successes.
- Minimum floor (30s) prevents infinite shrinking.

### 6.4 Staggered Flow Startup
Flows start with 2-second stagger (3s, 5s, 7s, ...) to avoid:
- Thundering herd on Loki at startup.
- Simultaneous LLM calls overwhelming the API.

### 6.5 Log Content Truncation
Before sending to LLM:
- Per-line: max 500 characters (truncates long stack traces).
- Total: max 200,000 characters (~50,000 tokens at 4 chars/token).
- Prevents context window overflow for most cases before adaptive sizing kicks in.

### 6.6 Functional Interface for SSE Listeners
```java
@FunctionalInterface
public interface FlowExecutionListener {
    void onExecution(FlowExecution execution);
}
```
`CopyOnWriteArrayList` ensures thread-safe add/remove during iteration.

### 6.7 External Config File (Hot Reload)
The `agents.yml` file is external to the JAR:
- The Git-sourced file is read from `/config/agents.yml` (in Helm a read-only mount of the `agents-seed` ConfigMap) or `./config/agents.yml`.
- UI edits are persisted according to `agents.persistence-mode`: back to the Git file (`git`), to a writable runtime file on a volume (`runtime-persistence`) or to a runtime ConfigMap through the Kubernetes API (`configmap`). See section 3.7.
- Changes applied via REST API without container restart.
- Spring's `optional:file:` import means the app starts even without the file.

### 6.8 Three-Tier Loki Indexing
Agent findings pushed to Loki follow Grafana's recommended model:
- **Stream labels** (low cardinality): `project`, `service`, `environment`, `flow`, `level`
- **Structured metadata** (variable, cheap): `traceId`, `status`, `findings_count`, etc.
- **Log body** (full JSON): complete finding details

### 6.9 Multi-Model LLM with Adaptive Failover
ORBIT supports a pool of LLM models with automatic failover:
- Health checks run in parallel every 30 seconds.
- If the `activeModel` goes DOWN, ORBIT auto-switches to the first UP model.
- When the `primaryModel` recovers, ORBIT restores it as `activeModel`.
- Per-flow model override: individual flows can pin a specific model via `llmModel` config.

### 6.10 Log Exclusion Rules
Flows can define exclusion rules to drop unwanted log lines before analysis:
- `MatchType.EQUALS` or `MatchType.CONTAINS` matching.
- Pattern and optional reason fields.
- If all logs are excluded the execution status is `EXCLUDED` (tracked in history).

### 6.11 Flow Groups
Flows can be organized into named groups with a `name`, `description`, and `color`. Groups are managed via REST API and displayed in the Agent Management UI for visual organization.

### 6.12 JavaScript Execution Engine (Rhino)
`JS` and `LLM_LOG_JS` flow types use the embedded Mozilla Rhino JavaScript engine for deterministic (non-LLM) analysis:
- `JS`: script receives Loki/Tempo log context, returns findings.
- `LLM_LOG_JS`: script receives LLM request/response rows from PostgreSQL, returns findings.
- Scripts can be tested live in the Agent Edit UI via Monaco Editor.
- **Sandbox** (`JsScriptSandbox`): deny-by-default. The scope is created with `initSafeStandardObjects()` (no `Packages`, `java`, `JavaAdapter`), a `ClassShutter` rejects every Java class and a `WrapFactory` refuses to expose Java objects. Each script has a hard time limit (`agents.js-sandbox.timeout-ms`, default 5000 ms; enforced by a Rhino instruction observer plus `Future.get(timeout)`/`cancel`) and runs in its own bounded pool (`agents.js-sandbox.pool-size` / `queue-size`), separate from `llmExecutor`.
- Allowed script variables: `context` (JS flows), `request` / `response` (LLM_LOG_JS), `origModelOutput` / `verifierModelOutput` (JUDGING), plus `windowFrom` / `windowTo`. Scripts that used the Java bridge (`Packages.*`, `java.*`) must be rewritten in plain JavaScript.

### 6.13 Per-Span Loki Reporting
When `lokiEntryPerSpan=true` is configured on a TEMPO-sourced LLM flow:
- The LLM response is expected to return a JSON array of per-span results.
- `AgentFlowLokiReporter.reportExecutionPerSpan()` pushes one Loki entry per span.
- Each entry is a `SpanResult` with its own severity, summary, and span metadata.

### 6.14 Tempo JSON Filtering
Before sending Tempo trace JSON to the LLM, `TempoJsonFilter` applies a user-configured dot-path glob filter:
- Reduces token usage by keeping only relevant span attributes.
- Supports `*`, `**`, `?` wildcards and `[key=value]` attribute selectors.
- Testable in the Agent Edit UI (live Tempo span fetch + filter preview).

### 6.15 Self-Observability (Metrics + Traces)
ORBIT monitors itself using the same tools it monitors others with:
- **Metrics**: Micrometer registers Four Golden Signals + LLM-specific counters, scraped by Prometheus.
- **Traces**: OpenTelemetry pushes ORBIT's own execution traces to Tempo via OTLP HTTP.

---

## 7. Configuration Architecture

### 7.1 Configuration Sources (Spring Boot priority order)
1. Environment variables (highest priority)
2. `/config/agents.yml` (Kubernetes PVC mount)
3. `./config/agents.yml` (local dev, relative to working directory)
4. `application.yml` (bundled in JAR, lowest priority)

### 7.2 Configuration Properties Classes

| Class | Prefix | Description |
|---|---|---|
| [`AgentFlowProperties`](../backend-java/src/main/java/sk/innovaite/orbit/config/AgentFlowProperties.java) | `agents` | Flow definitions, groups, exclusions |
| [`MonitoringProperties`](../backend-java/src/main/java/sk/innovaite/orbit/config/MonitoringProperties.java) | `monitoring` | Data source config (incl. OpenSearch, dual Prometheus) |
| [`OrbitDbProperties`](../backend-java/src/main/java/sk/innovaite/orbit/config/OrbitDbProperties.java) | `db` | Orbit's own database (enable switch, schema, pool, Flyway retry) |
| [`AccessTokenProperties`](../backend-java/src/main/java/sk/innovaite/orbit/accesstoken/AccessTokenProperties.java) | `orbit.access-tokens` | Lifetimes, per-user cap, unlimited-lifetime switch, usage audit |

### 7.3 Environment Variables

| Variable | Default | Description |
|---|---|---|
| `LLM_API_URL` | _(empty)_ | LLM endpoint |
| `LLM_API_KEY` | _(required — no default)_ | LLM API key |
| `LLM_API_MODEL` | `agent_qwen3.6-27b` | Default/active model |
| `LLM_API_MODELS` | `Gemma4-31b,qwen3.6-35b-a3b,agent_qwen3.6-27b,Mistral-Small-3.2-24B-Instruct,agent_omnicoder-9b,glm-5.3-flash,qwen3.8-flash-next` | All available models (comma-separated) |
| `LLM_API_TIMEOUT` | `300000` | LLM timeout (ms) |
| `LLM_API_MODEL_TIMEOUTS` | `agent_omnicoder-9b=900000` | Per-model timeout overrides (ms) |
| `LLM_API_MAX_TIMEOUT_RETRIES` | `1` | Max retries after a read timeout |
| `PROMETHEUS_URL` | _(empty)_ | App Prometheus base URL |
| `PROMETHEUS_POLL_INTERVAL_SECONDS` | `120` | App Prometheus poll interval |
| `PROMETHEUS_INFRA_POLL_INTERVAL_SECONDS` | `120` | Infra Prometheus poll interval |
| `PROMETHEUS_USERNAME` | _(empty)_ | Prometheus Basic Auth user |
| `PROMETHEUS_PASSWORD` | _(empty)_ | Prometheus Basic Auth password |
| `PROMETHEUS_INFRA_URL` | _(empty)_ | Infrastructure Prometheus base URL |
| `PROMETHEUS_INFRA_USERNAME` | _(empty)_ | Infra Prometheus Basic Auth user |
| `PROMETHEUS_INFRA_PASSWORD` | _(empty)_ | Infra Prometheus Basic Auth password |
| `LOKI_URL` | _(empty)_ | Loki base URL |
| `LOKI_PUSH_PATH` | `/loki/api/v1/push` | Loki push path for agent findings |
| `LOKI_POLL_INTERVAL_SECONDS` | `15` | Default Loki stream poll interval |
| `LOKI_ORBIT_AGENT_POLL_INTERVAL_SECONDS` | `15` | Orbit-agent Loki stream poll interval |
| `LOKI_LIVE_STREAM_POLL_INTERVAL_SECONDS` | `15` | Per-service live-stream poll interval |
| `LOKI_USERNAME` | _(empty)_ | Loki Basic Auth user |
| `LOKI_PASSWORD` | _(empty)_ | Loki Basic Auth password |
| `TEMPO_URL` | _(empty)_ | Direct Tempo base URL (when blank, the Grafana proxy is used) |
| `TEMPO_TOKEN` / `TEMPO_USERNAME` / `TEMPO_PASSWORD` | _(fall back to the `GRAFANA_*` values)_ | Direct Tempo credentials (secrets) |
| `TEMPO_POLL_INTERVAL_SECONDS` | `30` | Tempo poll interval |
| `GRAFANA_URL` | _(empty)_ | Grafana base URL (Tempo proxy fallback) |
| `GRAFANA_TOKEN` | _(empty)_ | Grafana Bearer token |
| `GRAFANA_USERNAME` | _(empty)_ | Grafana Basic Auth user |
| `GRAFANA_PASSWORD` | _(empty)_ | Grafana Basic Auth password |
| `TEMPO_DATASOURCE_UID` | `Tempo` | Grafana Tempo datasource UID |
| `OPENSEARCH_URL` | _(empty)_ | OpenSearch base URL |
| `OPENSEARCH_USERNAME` | _(empty)_ | OpenSearch Basic Auth user |
| `OPENSEARCH_PASSWORD` | _(empty)_ | OpenSearch Basic Auth password |
| `OPENSEARCH_API_KEY` | _(empty)_ | OpenSearch API key (alternative to Basic Auth) |
| `OPENSEARCH_DEFAULT_INDEX` | `logs-*-infra` | Default OpenSearch index pattern |
| `OPENSEARCH_MAX_HITS` | `100` | Max hits per OpenSearch poll |
| `OPENSEARCH_POLL_INTERVAL_SECONDS` | `15` | OpenSearch poll interval |
| `ORBIT_PROJECT` | `orbit` | Loki label: project |
| `ORBIT_ENVIRONMENT` | `dev` | Loki label: environment |
| `ORBIT_VERSION` | `unknown` | Loki structured metadata: version |
| `DB_HOST` | _(empty)_ | Primary PostgreSQL host |
| `DB_PORT` | `5432` | Primary PostgreSQL port |
| `DB_NAME` | `orbit` | Primary PostgreSQL database name |
| `DB_ENABLED` | `false` | Use Orbit's own PostgreSQL database (access tokens, Flyway migrations) |
| `DB_CREATE_SCHEMA` | `true` | Let Flyway create `DB_SCHEMA` (set `false` with `DB_SCHEMA=public` when the role owns the database) |
| `DB_POOL_SIZE` | `10` | Orbit database connection pool size |
| `DB_SSL_MODE` | `disable` | Orbit database JDBC `sslmode` |
| `DB_MIGRATE_RETRY_MS` | `60000` | Retry interval of the Flyway migration while the database is unavailable |
| `DB_USERNAME` | _(empty)_ | Orbit database role (secret) |
| `DB_PASSWORD` | _(empty)_ | Orbit database password (secret) |
| `DB_SCHEMA` | `orbit` | Schema owned by Orbit; Flyway creates and migrates it |
| `DB_ORBIT_LOGS_HOST` | _(empty)_ | LLM logs PostgreSQL host |
| `DB_ORBIT_LOGS_PORT` | `5432` | LLM logs PostgreSQL port |
| `DB_ORBIT_LOGS_NAME` | `orbit_logs` | LLM logs PostgreSQL database name |
| `DB_ORBIT_LOGS_USERNAME` | `orbit_user` | LLM logs PostgreSQL user |
| `DB_ORBIT_LOGS_POOL_SIZE` | `5` | LLM logs connection pool size |
| `DB_ORBIT_LOGS_SSL_MODE` | `disable` | LLM logs JDBC `sslmode` |
| `DB_ORBIT_LOGS_PASSWORD` | _(empty)_ | LLM logs PostgreSQL password |
| `OTEL_SERVICE_NAME` | `orbit-backend` | OpenTelemetry service name |
| `OTEL_SERVICE_VERSION` | `bl-local_ui-local` | OpenTelemetry service version (Helm sets `bl-<backend-tag>_ui-<frontend-tag>`) |
| `OTEL_ENVIRONMENT` | `local-dev` | OpenTelemetry environment label |
| `OTEL_EXPORTER_OTLP_ENDPOINT` | in-cluster Tempo OTLP HTTP URL | OTLP HTTP endpoint for trace push |
| `OTEL_TRACES_SAMPLER_ARG` | `1.0` | OTel trace sampling ratio |
| `KEYCLOAK_JWK_SET_URI` | _(empty)_ | Keycloak JWK set URL. Non-empty switches Keycloak mode on (JWT validation, access tiers); empty = fully open |
| `KEYCLOAK_ISSUER_URI` | _(empty)_ | Keycloak issuer URI (set together with the JWK set URI by Helm) |
| `ORBIT_SECURITY_CORS_ALLOWED_ORIGINS` | _(empty)_ | Extra CORS origin patterns, comma-separated, added to the built-in localhost/private-range list |
| `ORBIT_TLS_CA_CERT_PATH` | _(empty)_ | Extra CA certificate files/directories added to the trust store (section 8.3) |
| `ACCESS_TOKENS_ENABLED` | `true` | Personal access token feature switch |
| `ACCESS_TOKENS_MAX_LIFETIME_DAYS` / `ACCESS_TOKENS_DEFAULT_LIFETIME_DAYS` | `365` / `30` | Maximum and default token lifetime |
| `ACCESS_TOKENS_MAX_PER_USER` | `20` | Tokens per user |
| `ACCESS_TOKENS_UNLIMITED_LIFETIME_ALLOWED` | `true` | Allow tokens without an expiry |
| `ACCESS_TOKENS_USAGE_AUDIT_ENABLED` / `ACCESS_TOKENS_USAGE_AUDIT_RETENTION_DAYS` | `true` / `90` | Usage journal switch and retention |
| `AGENTS_PERSISTENCE_MODE` | `git` | `git`, `runtime-persistence` or `configmap` (section 3.7) |
| `AGENTS_RUNTIME_PERSISTENCE_PATH` | `/data/orbit/runtime-agents.yml` | Runtime file in `runtime-persistence` mode |
| `AGENTS_RUNTIME_CONFIGMAP_NAME` | `orbit-agents-runtime` | Runtime ConfigMap in `configmap` mode |
| `AGENTS_JS_TIMEOUT_MS` / `AGENTS_JS_POOL_SIZE` / `AGENTS_JS_QUEUE_SIZE` | `5000` / `4` / `8` | JavaScript sandbox limits |
| `MANAGEMENT_SERVER_PORT` | `9090` | Internal actuator listener (health/prometheus), not routed by the Service or ingress |
| `MANAGEMENT_ENDPOINTS_WEB_BASE_PATH` | `/actuator` | Actuator base path |

### 7.4 Server Configuration
- **Port**: 38080 (backend), 38081 (frontend/Nginx), 9090 (actuator, internal only)
- **Context path**: `/orbit` (backend)
- **Compression**: enabled for JSON, XML, HTML, text
- **Swagger UI**: `/orbit/swagger-ui/index.html`
- **No ORM**: JPA and Hibernate are excluded; raw JDBC only. Orbit's own database schema is managed by **Flyway** (called directly on the Orbit DataSource; Spring Boot's `FlywayAutoConfiguration` stays excluded because the app has two DataSources). See section 8.7.

---

## 8. Security Architecture

### 8.1 Spring Security
[`SecurityConfig`](../backend-java/src/main/java/sk/innovaite/orbit/config/SecurityConfig.java) runs two modes, selected by `KEYCLOAK_JWK_SET_URI`:
- **Keycloak not configured (local dev):** every endpoint is open. There is no principal, so the access token feature is inactive and the guarded UI pages redirect to `/`.
- **Keycloak configured:** a Keycloak JWT is validated against the JWK set (signature and expiry). `keycloakJwtConverter` maps each entry of `realm_access.roles` to `ROLE_<role>`. Four access tiers apply:

| Tier | Endpoints | Accepted |
|---|---|---|
| Public | `/api/status`, Swagger, GET agent read views (`executions`, `flows`, `status`, `schedule`, `flow-stats`, `environment-summary`), monitoring streams and discovery GETs, `GET /api/llm/models`, `POST /api/agents/execute/{flowName}` | anyone |
| `ViewAccess` | `POST /api/llm/prompt`, `/api/llm/prompt/sync`, `/api/incident-search/**`, `/api/orbit-output-search/**`, `GET /api/monitoring/loki/logs-for-app`, `/api/query/**` | JWT with `orbitViewer`, `orbitEditor`, `orbitAdmin` or `orbitManagement`; PAT with `view:read`, `manage:read` or `manage:write` |
| `ManagementAccess` | `/api/agents/manage/**`, `/api/agents/config/**`, `/api/monitoring/config/**` | JWT with `orbitManagement`; PAT with `manage:write`, or `manage:read` for GET/HEAD/OPTIONS |
| Keycloak login only | `/api/access-tokens/**` | any `JwtAuthenticationToken`; never a PAT |

Rejection happens in the filter chain, before a controller or `SseEmitter` is reached: anonymous callers get 401, authenticated callers without the role or scope get 403.
- **CORS:** allowed origin patterns are localhost, 127.0.0.1 and the private IPv4 ranges, plus `ORBIT_SECURITY_CORS_ALLOWED_ORIGINS`. Methods are GET, POST, PUT, DELETE and OPTIONS; PATCH is not allowed, which is why token rotation is a `POST`.
- Sessions are stateless, CSRF is disabled (REST API, bearer tokens, no cookie sessions).
- The frontend side (route guards, lazy login on 401, bearer interceptor) is described in section 4.2.

### 8.2 Nginx Security Headers
```nginx
add_header X-Frame-Options "SAMEORIGIN" always;
add_header X-Content-Type-Options "nosniff" always;
add_header X-XSS-Protection "1; mode=block" always;
```

### 8.3 Private CA Certificates (Configurable Trust Store)
[`TlsSupport`](../backend-java/src/main/java/sk/innovaite/orbit/config/TlsSupport.java) extends the JVM default trust store with optional extra CA certificates. They are configured with the environment variable `ORBIT_TLS_CA_CERT_PATH` (or the system property `orbit.tls.ca-cert-path`): one or more files and/or directories, separated by `,` or `:`. Directories are scanned for `*.crt`, `*.pem` and `*.cer` files. The extra certificates are added to, never replace, the default CAs, so public endpoints keep working. No certificate is bundled in the application. The same trust manager is used by [`MonitoringHttpClientFactory`](../backend-java/src/main/java/sk/innovaite/orbit/monitoring/MonitoringHttpClientFactory.java) (Loki, Prometheus, Tempo, Grafana, OpenSearch) and by the OkHttp client in `LlmService`. OpenSearch no longer trusts all certificates: an OpenSearch with a self-signed or internal-CA certificate needs `ORBIT_TLS_CA_CERT_PATH` (preferred) or the explicit trust-all opt-in. Disabling verification (`-Dorbit.trustAllCerts=true`) is an explicit opt-in and is not recommended.

### 8.4 SQL Injection Protection
[`LlmLogRepository`](../backend-java/src/main/java/sk/innovaite/orbit/repository/db/LlmLogRepository.java) accepts user-supplied SQL WHERE clauses but enforces a blocked keyword list (e.g., `DROP`, `DELETE`, `INSERT`, `UPDATE`, `--`, `;`) to prevent injection before passing to JDBC.

### 8.5 Non-Root Container Users
- Backend: runs as `spring:spring` user (non-root).
- Frontend: runs as `nginx-app:nginx-app` user (non-root).

### 8.6 Personal Access Tokens
A logged-in user can create tokens (UI: user menu, *Access tokens*) and send them as `Authorization: Bearer orbpat_...` to the management and `ViewAccess` endpoints, as an alternative to a Keycloak JWT. Package: [`accesstoken`](../backend-java/src/main/java/sk/innovaite/orbit/accesstoken).

- **Token:** `orbpat_` plus 43 base64url characters (256 bits from `SecureRandom`). The fixed prefix lets the backend and secret scanners recognise a token. It is shown once, at creation or rotation, and never stored, logged or returned again.
- **Storage:** one row per token in the table `access_token` of the Orbit PostgreSQL database (Flyway migration `V1__create_access_token.sql`), holding the **SHA-256 hash**, display prefix, scopes, owner and dates, never the token. The database enforces the rules, so they hold across replicas: unique hash, one name per user (case-insensitive), at most 20 tokens per user (counted under a per-user advisory lock), and every change is filtered by owner. With `db.enabled=false` (local run without a database) an in-memory store is used and tokens are lost on restart; the UI warns about it. The store is the `AccessTokenStore` interface (`JdbcAccessTokenStore`, `InMemoryAccessTokenStore`).
- **Authentication:** `PatAuthenticationFilter` runs before the JWT filter and handles only `orbpat_` bearers. An unknown or expired token gets 401. Tokens are accepted from the `Authorization` header only, never from a query parameter. The JWT filter ignores `orbpat_` values (custom `BearerTokenResolver`).
- **Authorization:** `ManagementAccess` grants a request if the caller is a Keycloak user with `orbitManagement`, or a token whose scope covers the method: `manage:read` for GET/HEAD/OPTIONS, `manage:write` for everything else. `ViewAccess` (LLM prompt, searches, `logs-for-app`, `/api/query/**`) grants a Keycloak user with any ORBIT role, or a token with `view:read` (implied by both `manage:*` scopes). Scopes are capped by the creator's roles at creation (and again at rotation): only `orbitManagement` holders may hold any scope. A user without it can create a token, but with no scopes. The create dialog offers `manage:read` and `manage:write`; `view:read` can only be requested through the API.
- **A token can never manage tokens:** `/api/access-tokens/**` accepts only a Keycloak login.
- **Lifetime:** 1 to 365 days (server-enforced, `ACCESS_TOKENS_MAX_LIFETIME_DAYS`), 30 by default. The dialog offers presets of 7, 30, 60, 90, 180 and 365 days. A token **without expiry** (`unlimited: true`, stored with a NULL `expires_at`, Flyway V2) is allowed while `ACCESS_TOKENS_UNLIMITED_LIFETIME_ALLOWED` is `true` (the default); it cannot be combined with `expiresInDays`, and its status is always `Active`. Rotation keeps the current lifetime unless a new `expiresInDays` or `unlimited` is given. Tokens expired for more than 30 days are purged daily (03:17).
- **Revocation:** immediate on every replica, because each request looks the token up in the database (one indexed read; only requests that carry a token pay for it). A role removed in Keycloak is not noticed by existing tokens; they stay valid until expiry or until the owner deletes them.
- **Database down:** the application and monitoring keep running. Token management and a token used on a management endpoint answer **503** with `Retry-After` (not 401, so a client retries instead of discarding a good token). Keycloak logins are unaffected, and `/livez` and `/readyz` do not depend on the database.
- **Audit:** structured log events `access_token.created|rotated|deleted|purged|used_denied` with the user id, token id, scopes and expiry. The token value and its hash are never logged; failed attempts log the display prefix only.
- **Usage journal:** every request carrying a PAT is also written to the append-only table `access_token_usage` (Flyway V3): `token_id`, `owner_sub`, `method`, `path`, `http_status`, `ts`. It is written by `PatAuthenticationFilter` after the chain ran, so `http_status` is the final outcome (200, 403, ...; an exception escaping the chain counts as 500). A request with an unknown, rotated, expired or deleted token (401) is journaled with `token_id` and `owner_sub` NULL and the same display prefix as the `used_denied` log line. Metadata only: no bodies, no IP. `token_id` is a soft reference (no foreign key), so rotating or deleting a token keeps its rows. Writes are fail-open (a failure logs a WARN with the exception class and never changes the response). Without the PostgreSQL store (`db.enabled=false`) the journal is a no-op with one startup WARN. A daily purge (03:37) deletes rows older than `orbit.access-tokens.usage-audit.retention-days` (default 90); `usage-audit.enabled=false` switches writes and purge off. Not written when the store is unavailable (503).
- **Limits:** 20 tokens per user (the Secret is capped at 1 MiB). Every user manages only their own tokens; there is no admin view.

### 8.7 Orbit Database and Flyway
Orbit has its own PostgreSQL database, separate from the read-only `orbit_logs` LLM log database (`db-orbit-logs.*`, never touched by Flyway).

- **Switch:** `db.enabled` (`DB_ENABLED`, default `false`). Off: nothing connects. On: a pooled `HikariDataSource` (`orbitDataSource`, `connectionTimeout` 3 s, `initializationFailTimeout` -1), Flyway and the JDBC token store. `db.enabled=true` without `db.host` fails the startup with a clear message.
- **Schema:** `db.schema` (default `orbit`; use `public` with `db.create-schema=false` when the role owns the database). The JDBC URL carries `currentSchema`, and `flyway_schema_history` lives in the same schema.
- **Migrations:** `backend-java/src/main/resources/db/migration/V<n>__<name>.sql`, run by `OrbitDatabaseMigrator` at startup (`validateOnMigrate`, `cleanDisabled`, no baseline). Flyway takes a PostgreSQL advisory lock, so replicas starting together migrate once. **Never edit an applied migration; add a new version, and keep each migration compatible with the previous application version** (rolling updates: expand, then contract).
- **Resilience:** the migrator never throws. If the database is unreachable or the migration fails, the application starts anyway, and the migration is retried every 60 s (`db.migrate-retry-ms`) until it succeeds. Features that need the database report unavailable until then.
- **Flyway version:** 10.4.1, pinned in `build.gradle` (the Spring Boot 3.2.0 BOM manages 9.22.x, which has no separate PostgreSQL module).
- **Credentials:** `DB_USERNAME` / `DB_PASSWORD` only by environment (Kubernetes Secret keys `db-username` / `db-password`; `docker/.env` locally). They cannot live in the database itself, and neither can the other application secrets.
- **Tables:** `access_token` (V1, V2 nullable `expires_at`), `access_token_usage` (V3, PAT usage journal).

---

## 9. Technology Stack

### Backend
| Technology | Version | Purpose |
|---|---|---|
| Java | 17 | Runtime |
| Spring Boot | 3.2.0 | Application framework |
| Spring Web MVC | 3.x | REST API + SSE |
| Spring Scheduling | 3.x | Agent flow scheduling |
| Spring Security + OAuth2 Resource Server | 6.x | Keycloak JWT validation, personal access token filter, access tiers |
| Spring JDBC | 3.x | Raw JDBC access (two datasources) |
| Flyway (core + PostgreSQL) | 10.4.1 | Schema migrations of Orbit's own database |
| PostgreSQL JDBC driver | 42.6.x | Both PostgreSQL datasources |
| OkHttp | 4.12 | LLM HTTP client only |
| Java HttpClient | 11+ | Monitoring HTTP clients (Loki, Prometheus, Tempo, OpenSearch), Kubernetes API client for the runtime ConfigMap |
| Mozilla Rhino | 1.9.2 | Embedded JavaScript engine for JS/LLM_LOG_JS flows (sandboxed) |
| OpenTelemetry | 1.x | Self-instrumentation traces (OTLP push to Tempo) |
| Micrometer | 1.x | Self-instrumentation metrics (scraped by Prometheus) |
| Springdoc OpenAPI | 2.x | Swagger UI / OpenAPI 3 documentation |
| SnakeYAML | 2.x | YAML parsing for agent config |
| Jackson | 2.x | JSON serialization |
| Lombok | 1.18.x | Boilerplate reduction |
| Gradle | 8.5 | Build tool |

### Frontend
| Technology | Version | Purpose |
|---|---|---|
| Angular | 21 | SPA framework |
| Angular Material | 21 | UI component library |
| TypeScript | 5.9 | Language |
| RxJS | 7.8 | Reactive programming |
| keycloak-angular / keycloak-js | 21 / 24 | Login (PKCE), bearer interceptor, route guard |
| DOMPurify | 3.x | Sanitising rendered Markdown |
| Monaco Editor | 0.55 | Embedded code editor (YAML/JS/JSON) |
| EventSource API | Browser native | SSE client |
| Fetch + ReadableStream | Browser native | POST-based SSE (agentic pipelines) |
| Canvas API | Browser native | HitParade bubble visualization |
| Nginx | 1.25 | Static file server + reverse proxy |

### Infrastructure
| Technology | Purpose |
|---|---|
| Docker | Containerization |
| Docker Compose | Multi-container orchestration |
| Kubernetes / Helm | Production deployment (helm/orbit/) |
| Persistent Volume (PVC) | Optional runtime `agents.yml` storage (`runtime-persistence` mode) |
| Kubernetes ConfigMap + RBAC | Seed `agents.yml` (read-only) and, in `configmap` mode, the runtime-owned config written through the Kubernetes API |
| Keycloak | Optional identity provider (realm roles `orbitManagement`, `orbitViewer`, ...) |
| Loki | Log aggregation (read + write) |
| Prometheus | Metrics collection (app + infra instances) |
| Tempo (via Grafana) | Distributed tracing (also receives ORBIT's own traces) |
| OpenSearch | Log aggregation (optional 4th source; inactive until `OPENSEARCH_URL` is set) |
| OpenAI-compatible LLM | AI analysis (Gemma4, Qwen3, Mistral, GLM, etc.) — default pool of 7 models, configurable with `LLM_API_MODELS` |
| PostgreSQL (`orbit_logs`) | LLM request/response log archive (read-only, optional) |
| PostgreSQL (Orbit database) | Access tokens and usage journal, schema managed by Flyway (optional, `db.enabled`) |

### Build Artifacts
| Artifact | Description |
|---|---|
| `backend-java/build/libs/*.jar` | Spring Boot fat JAR |
| `frontend/dist/orbit-ui/browser/` | Angular production build |
| `docker/Dockerfile.backend` | Backend Docker image (eclipse-temurin:17-jre) |
| `docker/Dockerfile.frontend` | Frontend Docker image (nginx:1.25-alpine) |
| `helm/orbit/` | Helm chart for Kubernetes deployment |
