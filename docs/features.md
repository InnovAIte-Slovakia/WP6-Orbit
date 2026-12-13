# ORBIT – Feature Documentation

> **ORBIT** is an AI-powered observability platform that combines real-time monitoring of Prometheus metrics, Loki logs, Tempo traces, and OpenSearch with autonomous LLM-driven analysis agents. It provides a unified dashboard for SRE teams to detect anomalies, understand environment health, investigate incidents, and interact with an AI assistant.

---

## Table of Contents

1. [Dashboard / Home](#1-dashboard--home)
2. [Real-Time Monitoring](#2-real-time-monitoring)
3. [AI Agent Flows](#3-ai-agent-flows)
4. [Agent Flow Management](#4-agent-flow-management)
5. [LLM Chat Interface](#5-llm-chat-interface)
6. [Environment Health Summary](#6-environment-health-summary)
7. [LLM Model Management](#7-llm-model-management)
8. [Agent Loki Reporting](#8-agent-loki-reporting)
9. [Incident Search](#9-incident-search)
10. [Orbit Output Search](#10-orbit-output-search)
11. [Hitparade](#11-hitparade)
12. [LLM Requests (Background Task Queue)](#12-llm-requests-background-task-queue)
13. [Live Logs Viewer](#13-live-logs-viewer)
14. [Query Builders](#14-query-builders)
15. [Monitoring Settings](#15-monitoring-settings)
16. [Observability & Telemetry](#16-observability--telemetry)
17. [LLM Log Database](#17-llm-log-database)
18. [Kubernetes / Helm Deployment](#18-kubernetes--helm-deployment)
19. [Authentication, Roles & Access Tokens](#19-authentication-roles--access-tokens)
20. [API Reference Summary](#api-reference-summary)

---

## 1. Dashboard / Home

**Route:** `/`  
**Component:** [`HomeComponent`](../frontend/src/app/features/home/home.component.ts)

The home page is the central hub of ORBIT. It provides an at-a-glance view of the entire monitored environment.

### Sub-features

#### 1.1 System Status Card
- Shows application name and live backend connection state.
- Displays backend and frontend Docker image tags (pulled from `GET /api/status`).

#### 1.2 LLM Models Panel
- Per-model status dots and badges: `ACTIVE` | `PRIMARY` | `FALLBACK`.
- Auto-switch notification banner when ORBIT has automatically switched the active model due to a failure.
- **Set Active** and **Set Primary** buttons for manual control.
- Per-model statistics strip: calls/min, success count, error count, average duration (ms).
- **Real-time Request Rate Chart**: SVG line chart sampling every 10 seconds; one line per model plus an aggregate total line.

#### 1.3 Agent Flow Stats Pane
- Table of all configured flows with columns: Runs / OK / Anomalies / Errors / Loki entries / Loki-per-min.
- Aggregate footer row with totals across all flows.
- **Loki Entries/min Chart**: per-flow + total line chart (anomaly push rate over time).

#### 1.4 Active Exclusions Card
- Table of all log-exclusion rules configured across all flows.
- Columns: flow name, match type (`contains`/`equals`), pattern, reason.
- Edit button navigates directly to the flow's editor.

#### 1.5 Environment Health / Application Health Tab
- Fetches the [`EnvironmentHealthSummary`](../backend-java/src/main/java/sk/innovaite/orbit/agents/EnvironmentHealthSummary.java) from `GET /api/agents/environment-summary` every 30 seconds.
- Displays a grid of **Environment Pulse cards** – one card per distinct service/application observed by the agent flows.
- Each card shows:
  - **Source name** (derived from Loki stream labels: `service_name` → `service` → `job` → `app`)
  - **Vitality score** (0–100) rendered as an animated ring
  - **State badge**: `ALIVE` | `NOISY` | `TROUBLED` | `SILENT` | `UNKNOWN`
  - **Trend sparkline**: last ≤10 observation windows as `clean` / `noisy` / `troubled` / `silent`
  - **Last seen** timestamp and age
  - **Error log lines** count and **anomaly window** count
  - **Last finding** description and **max severity** badge
  - Loki stream labels (environment, project, etc.)
  - **LLM Analyze** button – sends logs for this service to the background LLM task queue
  - **Live Logs** button – navigates to the `/live-logs` viewer pre-filtered to this service
- Summary counters at the top: total sources, alive, noisy, troubled, silent.
- Filterable by name and state.

#### 1.6 Online Logs/Metrics/Traces Tab
Four real-time SSE-fed mini panels:
- **Loki Logs** – live log stream from all OTel-instrumented services
- **Prometheus Metrics** – live metric values
- **Tempo Traces** – recent distributed traces
- **Orbit Agent** – live feed of what ORBIT's own agent flows are reporting to Loki

Each panel:
- Connects to the corresponding SSE endpoint on load.
- Maintains a ring-buffer of up to 200 entries (newest first).
- Supports log-level filtering (ERROR, WARNING, INFO, DEBUG, TRACE, UNKNOWN).
- Shows a connection status indicator (Live / Connecting…).
- Entries fade in with CSS animation.

#### 1.7 Agent Flow Status Bar
- Shows the list of configured agent flows with their next scheduled execution time (countdown).
- Fetches `GET /api/agents/schedule` every 10 seconds.
- Clicking a flow name navigates to the Agents page filtered to that flow.

---

## 2. Real-Time Monitoring

**Route:** none. The streams are shown on the **Online Logs/Metrics/Traces** tab of the Home page (section 1.6). A standalone [`MonitoringComponent`](../frontend/src/app/features/monitoring/monitoring.component.ts) exists but is not registered in `app.routes.ts`.  
**Service:** [`MonitoringService`](../frontend/src/app/services/monitoring.service.ts)

### Overview
ORBIT polls four observability backends and streams their data to the frontend via **Server-Sent Events (SSE)**. The backend polls each source on a configurable interval and pushes new entries to all connected clients.

### Data Sources

#### 2.1 Prometheus
- **Backend service:** [`PrometheusService`](../backend-java/src/main/java/sk/innovaite/orbit/monitoring/PrometheusService.java)
- **SSE endpoint:** `GET /api/monitoring/prometheus/stream`
- Uses the Prometheus HTTP API v1 instant query (`/api/v1/query`).
- Default PromQL: `{__name__=~"up|litellm_proxy_total_requests_metric_total|litellm_proxy_failed_requests_metric_total"}`
- Supports two separate Prometheus instances: **`app`** (application metrics) and **`infra`** (infrastructure metrics), each with their own URL and credentials.
- Supports Basic Auth.
- Each entry shows: metric name, value, labels, timestamp.

#### 2.2 Loki
- **Backend service:** [`LokiService`](../backend-java/src/main/java/sk/innovaite/orbit/monitoring/LokiService.java)
- **SSE endpoint:** `GET /api/monitoring/loki/stream`
- Uses Loki HTTP API v1 (`/loki/api/v1/query_range`) with nanosecond timestamps.
- Default LogQL: `{service_name=~".+"}` (captures all OTel-instrumented apps).
- Supports Basic Auth.
- Parses log level from JSON log lines (`level` / `severity` fields) or keyword search.
- Each entry shows: timestamp, log level, message, stream labels, structured fields.
- **Live Stream:** `GET /api/monitoring/loki/live-stream` – per-service SSE endpoint accepting `?labelKey=&labelValue=&maxLines=` query params.
- **Label discovery:** `GET /api/monitoring/loki/labels` and `GET /api/monitoring/loki/labels/{labelName}/values`.
- **App-specific fetch:** `GET /api/monitoring/loki/logs-for-app?labelKey=&labelValue=&minutes=&maxLines=` – fetches logs for a specific service for use with LLM Analyze buttons.

#### 2.3 Tempo
- **Backend service:** [`TempoService`](../backend-java/src/main/java/sk/innovaite/orbit/monitoring/TempoService.java)
- **SSE endpoint:** `GET /api/monitoring/tempo/stream`
- Two connection modes:
  - **Direct Tempo HTTP API** (preferred when `TEMPO_URL` is set)
  - **Grafana datasource proxy** fallback (`/api/datasources/proxy/uid/{uid}/api/search`)
- Auth: Bearer token takes priority over username/password Basic Auth.
- Cursor-based polling: only fetches new spans since last poll; initial 4× lookback window.
- Each entry shows: trace ID, root span name, root service name, duration (ms), timestamp.
- **Tag discovery:** `GET /api/monitoring/tempo/tags` and `GET /api/monitoring/tempo/tags/{tagName}/values`.

#### 2.4 OpenSearch
- **Backend service:** [`OpenSearchService`](../backend-java/src/main/java/sk/innovaite/orbit/monitoring/OpenSearchService.java)
- **SSE endpoint:** `GET /api/monitoring/opensearch/stream`
- Queries OpenSearch via REST API with time-windowed search.
- Supports API key auth and username/password Basic Auth (API key takes precedence).
- Uses the shared JDK `HttpClient`; TLS verification uses the JVM trust store plus an optional extra CA (`ORBIT_TLS_CA_CERT_PATH`). Trust-all is only enabled by the explicit opt-in `-Dorbit.trustAllCerts=true`.
- **Index discovery:** `GET /api/monitoring/opensearch/indices`.
- **Field discovery:** `GET /api/monitoring/opensearch/fields?index=<pattern>` returns sorted flattened field names from the index `_mapping` (`.keyword` subfields skipped; blank `index` = `monitoring.opensearch.default-index`).
- **Value discovery:** `GET /api/monitoring/opensearch/fields/{fieldName}/values?index=<pattern>` returns the top 50 values (terms aggregation, falls back to `.keyword`).
- `fieldName` must match `^[A-Za-z0-9_@.\-]+$` and `index` must match `^[A-Za-z0-9_*,.\-]+$`, otherwise `400`.
- **Errors** are returned as JSON `{"error":"error","message":"..."}` without the OpenSearch URL or credentials: `400` invalid query/field, `404` index not found, `502` upstream failure / rejected credentials (HTTP 401/403) / TLS error / unreachable, `504` timeout, `503` OpenSearch disabled or not configured.
- The SSE stream stays lenient: a failed poll is logged and yields a heartbeat, the stream is not broken.
- The search body is built with Jackson; the query must be a JSON object, invalid or trailing JSON is rejected (`400`) instead of being spliced into the request.
- Each entry shows: index, document source fields, timestamp.

#### 2.5 Orbit Agent Feed
- **SSE endpoint:** `GET /api/monitoring/orbit-agent/stream`
- Streams Loki entries with label `service="orbit-agent"` – i.e., what ORBIT itself has pushed to Loki.
- On first connect, looks back 1 hour to populate immediately; subsequent polls look back 2× the poll interval.

### Frontend Behaviour
- [`MonitoringService`](../frontend/src/app/services/monitoring.service.ts) manages `EventSource` connections per source.
- Ring-buffer: max 200 entries per source in memory.
- Entries are sorted newest-first after each insert.
- Auto-reconnects after 5 seconds on SSE error.
- Heartbeat events keep the connection alive when no new data arrives.

### Configuration
| Property | Default | Description |
|---|---|---|
| `monitoring.poll-interval-seconds` | `15` | Legacy fallback poll interval |
| `monitoring.max-entries-per-source` | `200` | Max entries kept per source |
| `monitoring.prometheus.enabled` | `true` | Enable/disable app Prometheus polling |
| `monitoring.prometheus-infra.enabled` | `false` | Enable/disable infra Prometheus instance |
| `monitoring.loki.enabled` | `true` | Enable/disable Loki polling |
| `monitoring.tempo.enabled` | `true` | Enable/disable Tempo polling |
| `monitoring.opensearch.enabled` | `true` | Enable/disable OpenSearch polling (it stays inactive until `OPENSEARCH_URL` is set) |

Poll intervals are tunable at runtime via `PUT /api/monitoring/config` without restart (see [Monitoring Settings](#15-monitoring-settings)).

---

## 3. AI Agent Flows

**Route:** `/agents`  
**Component:** [`AgentsComponent`](../frontend/src/app/features/agents/agents.component.ts)  
**Backend service:** [`AgentFlowService`](../backend-java/src/main/java/sk/innovaite/orbit/agents/AgentFlowService.java)  
**Controller:** [`AgentFlowController`](../backend-java/src/main/java/sk/innovaite/orbit/controller/AgentFlowController.java)

### Overview
Agent flows are autonomous, scheduled tasks that periodically fetch data from a configured source and analyze it using an LLM, regex patterns, metric thresholds, or custom JavaScript scripts. Results are stored in an in-memory ring-buffer and streamed to the frontend via SSE.

### Flow Types

#### 3.1 LLM Flows (`flowType: LLM`)
1. Fetch logs from Loki for the configured time window.
2. Build a prompt from the template (substituting `{from}`, `{to}`, `{logs}`).
3. Send the prompt to the LLM (OpenAI-compatible API).
4. Parse the JSON response: `{ status, summary, findings[] }`.
5. Store the [`FlowExecution`](../backend-java/src/main/java/sk/innovaite/orbit/agents/FlowExecution.java) result.
6. Push findings to Loki via [`AgentFlowLokiReporter`](../backend-java/src/main/java/sk/innovaite/orbit/agents/AgentFlowLokiReporter.java) (only when anomalies found).
7. Notify SSE listeners.

#### 3.2 REGEX Flows (`flowType: REGEX`)
1. Fetch logs from Loki for the configured time window.
2. Apply each configured regex pattern to every log line.
3. Matching lines become findings with the pattern's severity and description.
4. No LLM call is made – faster and deterministic.
5. Store and stream results same as LLM flows.

#### 3.3 CONDITION Flows (`flowType: CONDITION`)
1. Fetch Prometheus metrics using the configured PromQL query (from the `app` or `infra` Prometheus instance).
2. Evaluate each configured threshold condition against the fetched metric values.
3. Label filter matching uses AND logic within a single condition.
4. Multiple conditions are combined using configurable AND/OR logic (`condition-logic`).
5. If any condition triggers, an anomaly is reported with severity and description.
6. No LLM call is made – deterministic threshold alerting.

Supported operators: `>`, `<`, `>=`, `<=`, `==`, `!=`

#### 3.4 JS Flows (`flowType: JS`)
1. Fetch data from the configured source (Loki, Prometheus, Tempo, OpenSearch).
2. Execute a [Rhino](https://github.com/mozilla/rhino) JavaScript script.
3. The script receives a `context` variable containing the fetched data.
4. The script returns a `{ status, summary, findings[] }` object.
5. No LLM call is made – full scriptable custom analysis logic.
6. Scripts can be tested live in the flow editor via `POST /api/agents/manage/js/test`.

#### 3.5 JUDGING Flows (`flowType: JUDGING`)
A dual-model quality-evaluation pipeline using historical LLM call data stored in PostgreSQL:
1. Fetch LLM log rows from the `orbit_llm_logs` database using the configured SQL WHERE clause (`sql-query`).
2. Send each row to the **judging model** (`judging-model`) using the judging prompt template.
3. Send the same row to the **comparison model** (`comparison-model`) using the comparison prompt template.
4. Compare both responses to evaluate LLM quality.
5. Store and stream results.

#### 3.6 LLM_LOG_JS Flows (`flowType: LLM_LOG_JS`)
Combines PostgreSQL LLM log data with JavaScript scripting:
1. Fetch LLM log rows from `orbit_llm_logs` using the configured SQL WHERE clause.
2. Execute the configured JavaScript script **once per row**.
3. The script receives `request` and `response` variables (from the JSONB columns of the log row).
4. The script returns analysis results.
5. Scripts can be tested live in the flow editor via `POST /api/agents/manage/js/test-llm-log`.

### Data Sources
| Source | Description |
|---|---|
| `LOKI` | Loki logs fetched via LogQL query |
| `PROMETHEUS` | Prometheus metrics fetched via PromQL query |
| `TEMPO` | Tempo traces fetched via TraceQL query |
| `LLM_LOG` | LLM call records from the `orbit_llm_logs` PostgreSQL database |
| `OPENSEARCH` | OpenSearch documents fetched via a Query DSL clause (`LLM` and `JS` flow types only) |

### OpenSearch-Specific Options
For `source: OPENSEARCH` flows:
- **`opensearch-query`**: a single Query DSL clause as a JSON object string, e.g. `{"match_all":{}}`. Blank = `monitoring.opensearch.default-query`. Must be a JSON object, otherwise the flow logs a warning/error and gets no data.
- **`opensearch-index`**: index pattern; blank = `monitoring.opensearch.default-index`.
- `max-lines` is the hit limit, the `{logs}` prompt placeholder works (entries are formatted like log lines) and an `@timestamp` range for the flow window is applied automatically.
- A failed OpenSearch fetch logs the reason (HTTP status / OpenSearch reason) at WARN.

### Tempo-Specific Options
For `source: TEMPO` flows:
- **`tempo-json-filter`**: Dot-path glob patterns applied to raw Tempo trace JSON to extract only relevant attributes before sending to LLM, reducing token usage. Wildcards: `*` (single segment), `**` (any depth), `?` (single char), `[field=glob]` (array element filter).
- **`tempo-span-mode`**: `ALL_SPANS` (analyze all spans) or `RANDOM_SPANS` (sample a random subset).
- **`tempo-random-span-count`**: Number of spans to sample when using `RANDOM_SPANS` mode (default: 10).

### Log Exclusions
Each flow can define `log-exclusions` – rules that filter out known-good or noise log lines before analysis:
- **`contains`**: exclude any line containing the specified string.
- **`equals`**: exclude lines that exactly match the string.
- **`reason`**: human-readable explanation (e.g., a Jira ticket reference).

When all log lines in a window are excluded, the execution is marked **`EXCLUDED`** and no Loki push occurs. The exclusion badge in the UI shows which rules fired. All active exclusion rules across all flows are summarized in the **Active Exclusions card** on the home page.

### Flow Groups
Flows can be organized into named groups (`group` field). Groups are managed via the flow management UI or directly in `agents.yml` under `flow-groups`:
```yaml
flow-groups:
  - name: "my-group"
    description: "..."
    color: "#6366f1"
```
- Groups support a **color** for visual identification in the UI.
- Renaming a group propagates the new name to all flows referencing it.
- Deleting a group leaves affected flows ungrouped.

### Adaptive Window Sizing
When the LLM returns a context-window-exceeded error (HTTP 400 `ContextWindowExceededError`):
- The effective window is **halved** and the same time period is retried with smaller sub-windows.
- After `SUCCESSES_BEFORE_EXPAND` (3) consecutive successes, the window is gradually restored.
- Minimum window: 30 seconds. Maximum: configured `windowMinutes × 60`.
- The UI shows whether a flow is running in degraded (shrunk) mode.

### Execution Lifecycle
Each [`FlowExecution`](../backend-java/src/main/java/sk/innovaite/orbit/agents/FlowExecution.java) has a status:
- `PENDING` – logs fetched, waiting for LLM response
- `OK` – analysis complete, no anomalies found
- `ANOMALIES_FOUND` – analysis complete, anomalies detected
- `ERROR` – network error, LLM error, etc.
- `NO_LOGS` – no log entries found in the time window (cycle skipped)
- `EXCLUDED` – all log lines suppressed by exclusion rules; no Loki push

### Findings Structure
Each finding has:
- `severity`: `critical` | `high` | `medium` | `low`
- `description`: human-readable description
- `evidence`: relevant log snippet (max 200 chars)

### Frontend Display
- **SSE stream** (`GET /api/agents/executions/stream`): new executions pushed in real-time.
- On connect, the last 20 executions are sent immediately.
- Executions grouped by flow name in expandable panels.
- Each execution shows: status badge, time window, log line count, LLM duration, summary, findings.
- Expandable detail: full prompt, raw LLM response, Loki payload.
- Flow selector and group filter to narrow view.
- Next-run countdown per flow.
- Flow type badges: LLM / REGEX / CONDITION / JS / JUDGING / LLM_LOG_JS.
- Source badges: LOKI / PROMETHEUS / TEMPO / LLM_LOG / OPENSEARCH.
- **Manual trigger**: "Run Now" button fires an immediate out-of-schedule execution (`POST /api/agents/execute/{flowName}`).

### Configuration (per flow in `agents.yml`)
| Field | Type | Description |
|---|---|---|
| `name` | String | Unique flow identifier |
| `description` | String | Human-readable description |
| `group` | String | Optional group name |
| `enabled` | boolean | Whether this flow is active |
| `flow-type` | Enum | `LLM`, `REGEX`, `CONDITION`, `JS`, `JUDGING`, `LLM_LOG_JS` |
| `source` | Enum | `LOKI`, `PROMETHEUS`, `TEMPO`, `LLM_LOG`, `OPENSEARCH` |
| `log-query` | String | LogQL query (LOKI source) |
| `promql-query` | String | PromQL query (PROMETHEUS source) |
| `prometheus-target` | String | `app` or `infra` Prometheus instance |
| `tempo-query` | String | TraceQL query (TEMPO source) |
| `opensearch-query` | String | Query DSL clause as JSON object string (OPENSEARCH source) |
| `opensearch-index` | String | Index pattern (OPENSEARCH source) |
| `tempo-json-filter` | String | Dot-path glob patterns to filter trace JSON |
| `tempo-span-mode` | Enum | `ALL_SPANS` or `RANDOM_SPANS` |
| `tempo-random-span-count` | int | Number of random spans to sample |
| `window-minutes` | int | Size of each analysis window |
| `interval-seconds` | int | How often to run (should be ≥ window-minutes × 60) |
| `max-lines` | int | Max log/metric lines per cycle |
| `llm-model` | String | Per-flow model override |
| `loki-severity` | String | Severity for Loki push (debug/info/warn/error/critical) |
| `loki-message` | String | Custom Loki log body message |
| `loki-entry-per-span` | boolean | One Loki entry per span vs. aggregated (TEMPO flows) |
| `prompt` | String | LLM prompt template (LLM flows) |
| `js-script` | String | JavaScript script body (JS / LLM_LOG_JS flows) |
| `sql-query` | String | SQL WHERE clause fragment (JUDGING / LLM_LOG_JS flows) |
| `judgment-limit` | int | How many LLM log rows to fetch |
| `judging-model` | String | Model for the judging step (JUDGING flow) |
| `comparison-model` | String | Model for response comparison (JUDGING flow) |
| `judging-prompt` | String | Prompt template for judging model |
| `comparison-prompt` | String | Prompt template for comparison model |
| `condition-logic` | Enum | `AND` or `OR` (CONDITION flows) |
| `conditions` | List | Metric threshold conditions |
| `regex-patterns` | List | Regex patterns with severity and description |
| `log-exclusions` | List | Log-line exclusion rules (match type, pattern, reason) |

---

## 4. Agent Flow Management

**Routes:** `/agents/manage`, `/agents/manage/:name` (menu: **Agents ▸ Manage Agents**)  
**Access:** Keycloak login with the `orbitManagement` role (route guard and `ManagementAccess` on the API). Without Keycloak configured the route redirects to `/`.  
**Components:** [`AgentListComponent`](../frontend/src/app/features/agent-management/agent-list.component.ts), [`AgentEditComponent`](../frontend/src/app/features/agent-management/agent-edit.component.ts)  
**Service:** [`AgentManagementService`](../frontend/src/app/services/agent-management.service.ts)  
**Backend service:** [`AgentConfigService`](../backend-java/src/main/java/sk/innovaite/orbit/agents/AgentConfigService.java)

### Overview
A full CRUD interface for managing agent flow configurations and groups without restarting the application.

### Features

#### 4.1 Flow List (`/agents/manage`)
- Lists all configured flows with their type (LLM/REGEX/CONDITION/JS/JUDGING/LLM_LOG_JS), source, status (enabled/disabled), group, window, and interval.
- **Enable/disable** toggle per flow (updates config and reloads flows).
- **Delete** flow with confirmation dialog.
- **Export YAML** – downloads the current `agents.yml` configuration (full or selective by name via `?names=` parameter).
- **Import YAML** – uploads a new `agents.yml` file with preview dialog showing flows to be loaded and a mode selector.
- **New Flow** button – navigates to the edit form.
- **Flow Group management**: create/edit/delete groups with name, description, and color picker.

#### 4.2 Flow Editor (`/agents/manage/:name`)
- Full form-based editor for all flow fields across all flow types.
- Form adapts dynamically based on the selected flow type and source.
- For OPENSEARCH source: source card, index input with suggestions from `/api/monitoring/opensearch/indices`, and a query textarea.
- For LLM flows: prompt template editor.
- For REGEX flows: add/remove/edit regex patterns inline.
- For CONDITION flows: metric conditions builder with operator selection.
- For JS / LLM_LOG_JS flows: JavaScript script editor with live test button.
- For JUDGING flows: dual-model configuration with separate prompt templates.
- **Log exclusion rules** editor: add/remove rules with match type, pattern, and reason.
- **Tempo JSON filter tester**: test dot-path glob patterns against a real span.
  - Provide traceId + spanId manually, or click **Find First Span** to auto-discover via a live TraceQL query.
  - Returns the filtered JSON and the token reduction percentage.
- Validates the configuration before saving.
- On save: persists to `agents.yml` and reloads all flows without restart.

#### 4.3 YAML Import/Export
- **Export**: `GET /api/agents/config` returns the current `agents.yml` as plain text.
- **Export (selective)**: `GET /api/agents/config/export?names=flow1,flow2` – exports only the named flows.
- **Import**: `POST /api/agents/config/import` (multipart) – validates, persists, reloads.
- **Preview**: `POST /api/agents/config/preview` – validates and returns flow list without applying.
- **Direct edit**: `PUT /api/agents/config` (plain text body) – applies YAML directly with optional `?mode=` parameter.

Import modes (`?mode=`):
| Mode | Behaviour |
|---|---|
| `REWRITE` | Replaces existing flows with the same name |
| `DUPLICATE` | Adds suffix (-1, -2, …) when name conflicts exist |
| `CLEAR_FIRST` | Deletes all existing flows before importing |

#### 4.4 Runtime Reload
When configuration changes:
1. [`AgentConfigService.applyYaml()`](../backend-java/src/main/java/sk/innovaite/orbit/agents/AgentConfigService.java) parses and validates the YAML.
2. Persists to the external file (`/config/agents.yml` or `./config/agents.yml`).
3. Calls [`AgentFlowService.reload()`](../backend-java/src/main/java/sk/innovaite/orbit/agents/AgentFlowService.java) which cancels all running tasks and restarts with the new config.
4. Execution history is preserved across reloads.

---

## 5. LLM Chat Interface

**Route:** `/chat` (no menu entry; open it by address)  
**Access:** the page is public, but sending a prompt calls `POST /api/llm/prompt`, which needs an ORBIT role when Keycloak is enabled ([section 19](#19-authentication-roles--access-tokens)).  
**Component:** [`ChatComponent`](../frontend/src/app/features/chat/chat.component.ts)  
**Service:** [`LlmWebSocketService`](../frontend/src/app/services/llm-websocket.service.ts)  
**Backend controller:** [`LlmController`](../backend-java/src/main/java/sk/innovaite/orbit/controller/LlmController.java)

### Overview
A conversational interface for interacting directly with the configured LLM. Useful for ad-hoc log analysis, asking questions about the environment, or testing prompts.

### Features
- **Streaming responses** via SSE (`POST /api/llm/prompt` with `Accept: text/event-stream`).
- **Model selection** – choose which model to use for each message (overrides the active model for that request only).
- **Status updates** – the backend sends intermediate status events while the LLM is processing.
- **Synchronous mode** – `POST /api/llm/prompt/sync` for non-streaming use cases.

### SSE Event Types
| Event | Description |
|---|---|
| `status` | Processing status update (e.g., "Processing with model X…") |
| `response` | Final LLM response text |
| `error` | Error message |

---

## 6. Environment Health Summary

**Backend component:** [`LogSourceRegistry`](../backend-java/src/main/java/sk/innovaite/orbit/agents/LogSourceRegistry.java)  
**Data model:** [`EnvironmentHealthSummary`](../backend-java/src/main/java/sk/innovaite/orbit/agents/EnvironmentHealthSummary.java)  
**Endpoint:** `GET /api/agents/environment-summary`

### Overview
An in-memory, database-free health tracking system that aggregates what the agent flows have observed about each distinct log-producing service.

### How It Works
1. As agent flows fetch logs from Loki, they call [`LogSourceRegistry.observeLogs()`](../backend-java/src/main/java/sk/innovaite/orbit/agents/LogSourceRegistry.java) with the fetched entries.
2. The registry groups entries by source (derived from Loki stream labels).
3. When an agent completes an analysis window, it calls `recordWindowResult()` with the outcome.
4. On demand, `buildSummary()` computes the health summary from the in-memory state.
5. The sliding window of the last 20 analysis windows is maintained per source.

### Source Identification
The primary source name is derived from Loki stream labels in priority order:
`service_name` → `service` → `job` → `app` → `container` → `namespace` → `pod`

Environment/project context is derived from:
`environment` → `env` → `project` → `namespace` → `cluster` → `instance`

### Vitality Score (0–100)
- **100**: alive and clean (recent logs, no anomalies)
- Drops with: error log lines, anomaly windows, silence (no recent logs)
- **0**: completely broken or silent

### States
| State | Meaning |
|---|---|
| `ALIVE` | Recent logs, low error rate, no anomalies |
| `NOISY` | Recent logs, anomalies detected but not critical |
| `TROUBLED` | High error rate or critical anomalies |
| `SILENT` | No recent logs (service may be down or idle) |
| `UNKNOWN` | Not enough data yet |

### Trend Sparkline
Last ≤10 observation windows as an array: `["clean", "noisy", "troubled", "silent"]`

---

## 7. LLM Model Management

**Backend service:** [`LlmService`](../backend-java/src/main/java/sk/innovaite/orbit/service/LlmService.java)  
**Controller:** [`LlmController`](../backend-java/src/main/java/sk/innovaite/orbit/controller/LlmController.java)

### Overview
ORBIT supports multiple LLM models with per-model health tracking, adaptive failover, and a switchable active model.

### Features
- **Multiple models**: configured via `LLM_API_MODELS` (comma-separated list).
- **Active model**: the model used for agent flow analysis and chat. Switchable at runtime.
- **Primary model**: the designated preferred model (`POST /api/llm/primary-model`). ORBIT will automatically restore the primary model when it comes back UP after auto-switching to a fallback.
- **Adaptive failover**: when the active model goes DOWN, ORBIT automatically switches to the next UP model. When the primary model recovers, it auto-switches back. The `autoSwitched` flag tracks whether the current active model was selected automatically or manually.
- **Health tracking**: each model is periodically health-checked every 30 seconds (configurable via `llm.health.check-interval-ms`); status is `PENDING` | `UP` | `DOWN`.
- **Per-request model override**: the chat interface and individual agent flows can specify a different model per request.
- **Rolling statistics**: per-model calls/min (60-second window), avgDurationMs, success/error counts; aggregate stats across all models.
- **Retry logic**: up to 3 retries with 2-second delay on transient errors.
- **Timeout**: configurable (default 300 seconds for long LLM calls).
- **Private CA support**: extra CA certificates configured with `ORBIT_TLS_CA_CERT_PATH` are added to the JVM trust store for TLS connections to the LLM endpoint (see Architecture, section 8.3).

### Endpoints
| Method | Path | Description |
|---|---|---|
| `GET` | `/api/llm/models` | List all models and the active one |
| `POST` | `/api/llm/active-model` | Switch the active model |
| `POST` | `/api/llm/primary-model` | Set the primary (preferred) model for auto-restore |
| `POST` | `/api/llm/prompt` | Send prompt (SSE streaming); needs an ORBIT role in Keycloak mode |
| `POST` | `/api/llm/prompt/sync` | Send prompt (synchronous); needs an ORBIT role in Keycloak mode |

### Home Page Integration
The home page shows the LLM status panel with:
- Active model name and primary model designation
- Per-model status badges (UP/DOWN/PENDING) with ACTIVE / PRIMARY / FALLBACK roles
- Model switcher (Set Active / Set Primary)
- Auto-switch banner notification
- Real-time request rate chart

---

## 8. Agent Loki Reporting

**Backend service:** [`AgentFlowLokiReporter`](../backend-java/src/main/java/sk/innovaite/orbit/agents/AgentFlowLokiReporter.java)

### Overview
When an agent flow finds anomalies, it pushes structured log entries back to Loki. This allows findings to be queried in Grafana alongside regular application logs and to feed into the Orbit Agent monitoring panel.

### Three-Tier Loki Indexing Model
Following Grafana's recommended model for Loki ≥ 3.0:

**Tier 1 – Stream labels** (low cardinality, identifies the stream):
- `project`, `service` (`orbit-agent`), `environment`, `flow`, `level`

**Tier 2 – Structured metadata** (variable values, cheap to filter):
- `traceId`, `spanId`, `status`, `findings_count`, `max_finding_severity`
- `window_from`, `window_to`, `log_lines_analyzed`, `version`, `source`

**Tier 3 – Log line body** (full JSON, parsed on query):
- `timestamp`, `level`, `logger`, `message`, `traceId`, `spanId`
- `service`, `project`, `environment`, `version`, `context{}`

### Per-Flow Overrides
- **`loki-severity`**: override the log severity level for pushed entries (debug/info/warn/error/critical).
- **`loki-message`**: override the log body message text.
- **`loki-entry-per-span`** (TEMPO flows): push one Loki entry per span instead of a single aggregated entry.

### Behaviour
- Only pushes when `status == ANOMALIES_FOUND` (OK and EXCLUDED results are intentionally skipped to avoid noise).
- The pushed payload is stored in [`FlowExecution.lokiPayload`](../backend-java/src/main/java/sk/innovaite/orbit/agents/FlowExecution.java) for inspection in the UI.
- Uses the same HTTP client factory as [`LokiService`](../backend-java/src/main/java/sk/innovaite/orbit/monitoring/LokiService.java) (optional extra CA certificates via `ORBIT_TLS_CA_CERT_PATH`).

### Telemetry Labels
Configured via environment variables:
| Variable | Default | Loki label |
|---|---|---|
| `ORBIT_PROJECT` | `orbit` | `project` |
| `ORBIT_ENVIRONMENT` | `dev` | `environment` |
| `ORBIT_VERSION` | `unknown` | structured metadata `version` |

---

## 9. Incident Search

**Route:** `/incident-search` (menu: **Incident**)  
**Access:** the page is not route-guarded; `POST /api/incident-search` needs an ORBIT role (`ViewAccess`) when Keycloak is enabled.  
**Component:** [`IncidentSearchComponent`](../frontend/src/app/features/incident-search/incident-search.component.ts)  
**Backend controller:** [`IncidentSearchController`](../backend-java/src/main/java/sk/innovaite/orbit/incident/IncidentSearchController.java)  
**Backend service:** [`IncidentSearchService`](../backend-java/src/main/java/sk/innovaite/orbit/incident/IncidentSearchService.java)  
**Endpoint:** `POST /api/incident-search`

### Overview
An AI-powered incident investigation pipeline. The user describes an incident in natural language; ORBIT automatically generates LogQL queries, executes them against Loki, and presents an LLM analysis of the retrieved logs.

### Pipeline Steps
The pipeline runs as an SSE stream (10-minute timeout) with intermediate progress events:

1. **User input**: incident description (free text) and optional time window (`fromTime` / `toTime` as ISO-8601 strings).
2. **LLM generates LogQL queries**: the LLM receives the incident description and produces one or more targeted LogQL queries.
3. **Execute queries**: ORBIT runs each query against Loki and collects matching log lines.
4. **LLM analyses logs**: the collected logs are sent to the LLM for root-cause analysis.

### SSE Event Types
| Event | Description |
|---|---|
| `STATUS` | Processing stage update |
| `QUERIES` | Generated LogQL queries |
| `LOGS` | Retrieved log lines |
| `ANALYSIS` | Final LLM analysis |
| `ERROR` | Error message |

### Request Format
```json
{
  "description": "Users are reporting 502 errors on the checkout page since 14:00",
  "fromTime": "2026-08-28T14:00:00Z",
  "toTime": "2026-08-28T15:00:00Z"
}
```
Both `fromTime` and `toTime` are optional.

---

## 10. Orbit Output Search

**Route:** `/orbit-output-search` (menu: **Orbit Logs**)  
**Access:** the page is not route-guarded; the search endpoints need an ORBIT role (`ViewAccess`) when Keycloak is enabled.  
**Component:** [`OrbitOutputSearchComponent`](../frontend/src/app/features/orbit-output-search/orbit-output-search.component.ts)  
**Backend controller:** [`OrbitOutputSearchController`](../backend-java/src/main/java/sk/innovaite/orbit/orbitoutput/OrbitOutputSearchController.java)  
**Backend service:** [`OrbitOutputSearchService`](../backend-java/src/main/java/sk/innovaite/orbit/orbitoutput/OrbitOutputSearchService.java)

### Overview
Search and LLM-analyze the agent execution outputs that ORBIT has previously pushed to Loki. Useful for reviewing past findings and asking follow-up questions about what agents have observed.

### Endpoints
| Method | Path | Description |
|---|---|---|
| `POST` | `/api/orbit-output-search` | **SSE** — search Loki for agent outputs + optional LLM analysis |
| `POST` | `/api/orbit-output-search/analyze` | **SSE** — run LLM analysis on pre-fetched log lines (skips Loki search) |

### Request Filters
| Field | Description |
|---|---|
| `flowName` | Filter by specific agent flow name |
| `level` | Filter by log severity level |
| `status` | Filter by execution status (OK, ANOMALIES_FOUND, etc.) |
| `maxLines` | Maximum number of log lines to retrieve |
| `fromIso` | Start of time window (ISO-8601) |
| `toIso` | End of time window (ISO-8601) |
| `searchOnly` | If `true`, skip LLM analysis and return raw log lines only |

---

## 11. Hitparade

**Route:** `/hitparade`  
**Component:** [`HitparadeComponent`](../frontend/src/app/features/hitparade/hitparade.component.ts)

### Overview
A live, visually engaging error and anomaly tracker that provides both an overview of what agents are detecting and a leaderboard of the most active error sources.

### Features

#### 11.1 Animated Bubble Canvas
- **Agent bubbles**: one floating bubble per recent anomalous agent flow execution.
- **Service bubbles**: one floating bubble per service from the Environment Health Summary.
- Both bubble types can be toggled on/off independently.
- **Starfield background** for visual atmosphere.
- Clicking a bubble opens a **detail popup** with the full execution or service health data.

#### 11.2 Leaderboards
- **Agent Leaderboard**: ranks agent flows by anomaly count; medal ranks for top 3.
- **Service Leaderboard**: ranks services by anomaly windows or error count (data from `GET /api/agents/environment-summary`).
- Separate tabs for each leaderboard.

#### 11.3 Visibility Controls
- Per-entry bubble visibility toggles.
- **Hide all** toggle to clear the canvas.

#### 11.4 LLM Root-Cause Analysis Panel
- Slide-up panel at the bottom of the screen.
- **LLM Summarize** button sends all current anomaly hits to the LLM for root-cause analysis.
- Streaming result rendered as Markdown.
- Uses the global background `LlmTaskService`.

---

## 12. LLM Requests (Background Task Queue)

**Route:** `/llm-requests` (menu: **AI Tasks**)  
**Access:** the page is public; tasks are sent via `POST /api/llm/prompt`, which needs an ORBIT role when Keycloak is enabled.  
**Component:** [`LlmRequestsComponent`](../frontend/src/app/features/llm-requests/llm-requests.component.ts)  
**Service:** [`LlmTaskService`](../frontend/src/app/services/llm-task.service.ts)

### Overview
A global singleton service manages a background queue of LLM analysis tasks. Any screen in ORBIT can fire a "fire and forget" LLM analysis request (e.g., the **LLM Analyze** buttons on Environment Pulse cards and Live Logs) and navigate away. The `/llm-requests` page shows all pending, running, and completed tasks.

### Features
- **Task submission**: any component calls `LlmTaskService.submit(prompt, title, context)` to enqueue a request.
- **Background execution**: tasks run via SSE stream to `POST /api/llm/prompt`; the user can navigate freely.
- **Unread badge**: a notification counter on the navigation shows the number of completed unread tasks.
- **Task list**: shows all tasks with status (pending / running / done / error), status message, title, context, and timestamps.
- **Streaming result**: task result rendered as sanitized Markdown (DOMPurify) as it arrives.
- **Expand/collapse** all cards.
- **Clear completed** tasks.

### Task States
| State | Description |
|---|---|
| `pending` | Queued, not yet started |
| `running` | SSE stream active, receiving response |
| `done` | Response complete |
| `error` | Request failed |

---

## 13. Live Logs Viewer

**Route:** `/live-logs` (no menu entry; opened from an Environment Pulse card)  
**Access:** the page and `GET /api/monitoring/loki/live-stream` are public; the **LLM Analyze** button needs an ORBIT role.  
**Component:** [`LiveLogsComponent`](../frontend/src/app/features/live-logs/live-logs.component.ts)  
**Backend SSE endpoint:** `GET /api/monitoring/loki/live-stream`

### Overview
A dedicated, per-service live log stream viewer. Navigated to from the **Environment Pulse cards** on the home page, with the service label pre-populated.

### Features
- **SSE connection** to `/api/monitoring/loki/live-stream?labelKey=&labelValue=&maxLines=`.
- **Label filter**: pre-populated from navigation query params (`labelKey`, `labelValue`).
- **Max lines slider**: configurable from 1 to 500.
- **Severity filter**: filter by ERROR / WARNING / INFO / DEBUG / TRACE / UNKNOWN.
- **Auto-scroll**: newest logs scroll into view; scroll lock engages when user scrolls up manually.
- **Copy to clipboard**: copy individual log entries.
- **LLM Analyze button**: sends the current log batch to the background `LlmTaskService`.
- In-memory buffer: max 500 entries.
- 5-minute initial lookback on first connect.

---

## 14. Query Builders

Four interactive query helpers under the **Queries** menu. They discover labels, tags, metric names or fields from the backing system and compose a ready-to-copy query. None of them executes the query or shows results; instead each offers **Build agent from query**, which opens `/agents/manage/new` pre-filled (this step needs the `orbitManagement` role). The pages themselves and their discovery endpoints are public.

### 14.1 Loki Query Builder

**Route:** `/loki-queries`  
**Component:** [`LokiQueriesComponent`](../frontend/src/app/features/loki-queries/loki-queries.component.ts)

- Label name and value discovery via `GET /api/monitoring/loki/labels` and `GET /api/monitoring/loki/labels/{labelName}/values`.
- Value chips: click for single select, Ctrl+click for multi-select; the combined LogQL query is computed live (AND between labels, `=~` alternation within a label).
- Curated global LogQL queries and generated sample queries, each with a copy button.
- **Build agent from query** opens `/agents/manage/new?logQuery=...`.

### 14.2 Prometheus Query Builder

**Route:** `/prometheus-queries`  
**Component:** [`PrometheusQueriesComponent`](../frontend/src/app/features/prometheus-queries/prometheus-queries.component.ts)

- Metric names are loaded from `GET /api/monitoring/prometheus/labels/__name__/values`.
- Generated sample PromQL per selected metric (rate, sum by, max/min by, and so on), each with a copy button.
- **Build agent from query** opens `/agents/manage/new` with `promqlQuery`, `source=PROMETHEUS` and, when it can be derived, `metricName`.

### 14.3 Tempo Query Builder

**Route:** `/tempo-queries`  
**Component:** [`TempoQueriesComponent`](../frontend/src/app/features/tempo-queries/tempo-queries.component.ts)

- Tag name and value discovery via `GET /api/monitoring/tempo/tags` and `GET /api/monitoring/tempo/tags/{tagName}/values`, with a tag search box.
- Combined TraceQL query with copy buttons.
- **Build agent from query** opens `/agents/manage/new` with `traceqlQuery` and `source=TEMPO`.

### 14.4 OpenSearch Query Builder

**Route:** `/opensearch-queries` ("OpenSearch Queries", in the Queries menu after Tempo)  
**Component:** [`OpenSearchQueriesComponent`](../frontend/src/app/features/opensearch-queries/opensearch-queries.component.ts)

- Index selector: default `logs-*-infra`, discovered indices, or a custom pattern.
- Fields listed per index via `GET /api/monitoring/opensearch/fields`; values are loaded lazily when a field panel is opened via `GET /api/monitoring/opensearch/fields/{fieldName}/values`.
- Value chips: click or Ctrl+click for multi-select.
- Sample OpenSearch Query DSL fragments (`term`, `terms`, `bool.must`, `match`, `query_string`, `range`) with copy to clipboard.
- **Build agent from query** opens `/agents/manage/new` pre-filled with `opensearchQuery`, `opensearchIndex` and `source=OPENSEARCH`.
- Like the other builders it only builds queries; it does not execute them or show results.

---

## 15. Monitoring Settings

**Route:** `/monitoring-settings` (menu: **Configuration ▸ Poll Intervals**)  
**Access:** Keycloak login with the `orbitManagement` role (route guard and `ManagementAccess` on `/api/monitoring/config/**`).  
**Component:** [`MonitoringSettingsComponent`](../frontend/src/app/features/monitoring-settings/monitoring-settings.component.ts)  
**Backend controller:** [`MonitoringConfigController`](../backend-java/src/main/java/sk/innovaite/orbit/controller/MonitoringConfigController.java)  
**Endpoints:** `GET /api/monitoring/config`, `PUT /api/monitoring/config`

### Overview
Runtime-tunable poll interval configuration for all monitoring sources. Changes take effect immediately without restart; they are **in-memory only** (not persisted to YAML).

### Configurable Intervals
| Slider | Description | Clamp Range |
|---|---|---|
| Prometheus poll interval | How often to query Prometheus | 5–3600 s |
| Loki poll interval (main) | How often to stream Loki logs | 5–3600 s |
| Loki poll interval (orbit-agent) | Orbit agent Loki stream | 5–3600 s |
| Loki poll interval (live-stream) | Per-service live stream | 5–3600 s |
| Tempo poll interval | How often to query Tempo | 5–3600 s |

---

## 16. Observability & Telemetry

### 16.1 Micrometer Metrics (Golden Signals)
ORBIT emits Prometheus-scrapeable metrics via `/orbit/actuator/prometheus`. Scraped via pod annotations (`prometheus.io/scrape: true`).

| Metric | Type | Labels | Description |
|---|---|---|---|
| `http_server_requests_seconds_count` | Counter | `method`, `status`, `uri`, `outcome` | HTTP traffic from Spring Boot Actuator (Traffic) |
| `sse_polls_total` | Counter | `source` | SSE poll cycles per monitoring source (Traffic) |
| `sse_poll_duration_seconds` | Timer | `source` | SSE poll cycle duration (Latency) |
| `requests_failed_total` | Counter | `error_type` | Failed HTTP requests (Errors) |
| `errors_total` | Counter | `type` | General errors by type (Errors) |
| `memory_used_bytes` | Gauge | `area` (`heap`/`non_heap`) | JVM memory (Saturation) |
| `thread_pool_utilization` | Gauge | — | Active/peak thread ratio (Saturation) |
| `llm_calls_total` | Counter | `model`, `status` | LLM API calls (AI) |
| `llm_call_duration_seconds` | Timer | `model` | LLM response time (AI) |
| `llm_tokens_input_total` | Counter | `model` | Estimated input tokens (chars/4) (AI) |
| `llm_tokens_generated_total` | Counter | `model` | Estimated output tokens (chars/4) (AI) |
| `anomalies_detected_total` | Counter | `type` | Anomalies by type (Analysis) |
| `analysis_duration_seconds` | Timer | — | Flow execution duration (Analysis) |
| `flow_executions_total` | Counter | `status` | Executions by status (Agent) |

**Note:** The historical custom metrics `requests_total` and `request_duration_seconds` were removed because they only counted SSE poll cycles, not actual HTTP traffic. Use `http_server_requests_seconds_count` from Spring Boot Actuator instead.

Common Micrometer tags on all metrics: `service`, `environment`, `project` (configured via `management.metrics.tags`).

### 16.2 Distributed Tracing (OpenTelemetry)
- ORBIT exports traces to Tempo via the **OTLP HTTP/protobuf** exporter.
- Micrometer tracing bridge injects `traceId` and `spanId` into SLF4J MDC, so all log lines carry trace context.
- Sampling ratio configurable via `OTEL_TRACES_SAMPLER_ARG` (default: 1.0).
- OTel service name, environment, and other resource attributes are configurable via `application.yml`.
- Only traces are exported (metrics and logs exporters are set to `none`).

### 16.3 Structured Logging
- Logback configured to emit **structured JSON** log lines in Kubernetes, suitable for Fluentd/Promtail collection.
- All log lines include `traceId` and `spanId` from the MDC.

### 16.4 Spring Boot Actuator
| Endpoint | Description |
|---|---|
| `/orbit/actuator/health` | Health check with full details |
| `/orbit/actuator/info` | Application build info |
| `/orbit/actuator/metrics` | Micrometer metrics browser |
| `/orbit/actuator/prometheus` | Prometheus scrape target |

Used as Kubernetes liveness, readiness, and startup probe paths (via `/orbit/api/status`).

---

## 17. LLM Log Database

**Repository:** [`LlmLogRepository`](../backend-java/src/main/java/sk/innovaite/orbit/repository/db/LlmLogRepository.java)  
**Entity:** [`LlmLogEntity`](../backend-java/src/main/java/sk/innovaite/orbit/entity/LlmLogEntity.java)

### Overview
ORBIT connects to a read-only secondary PostgreSQL database (`orbit_logs`) that stores LLM call records. This enables the `JUDGING` and `LLM_LOG_JS` flow types to analyze historical LLM interactions.

### `orbit_llm_logs` Table
The table has 42 columns, including:
- `request_payload` (JSONB) – full LLM request
- `response_payload` (JSONB) – full LLM response
- Token counts (`input_tokens`, `output_tokens`)
- Model info (`model`, `provider`)
- Agent context (`agent_id`, `session_id`, `organization_id`)
- MCP tooling columns (`mcp_namespaced_tool_name`)
- ETL metadata (`etl_at`, `etl_source`)
- `request_duration_ms` – LLM call latency

### Query API
| Method | Description |
|---|---|
| `findRandom(count)` | Random sample from the last 7 days |
| `findByQuery(count, sqlWhereClause)` | Filtered random sample with SQL WHERE clause |
| `findFirstByQuery(sqlWhereClause)` | Single row for UI sample preview |

SQL injection prevention: the repository blocks `;`, `--`, `DROP`, `DELETE`, `INSERT`, `UPDATE`, `TRUNCATE` keywords in WHERE clauses.

### Database Configuration
| Property | Env Variable | Description |
|---|---|---|
| `db-orbit-logs.host` | `DB_ORBIT_LOGS_HOST` | Database host |
| `db-orbit-logs.port` | `DB_ORBIT_LOGS_PORT` | Database port |
| `db-orbit-logs.name` | `DB_ORBIT_LOGS_NAME` | Database name |
| `db-orbit-logs.username` | `DB_ORBIT_LOGS_USERNAME` | Username |
| `db-orbit-logs.password` | `DB_ORBIT_LOGS_PASSWORD` | Password |
| `db-orbit-logs.ssl-mode` | `DB_ORBIT_LOGS_SSL_MODE` | SSL mode |

---

## 18. Kubernetes / Helm Deployment

**Chart:** [`helm/orbit/`](../helm/orbit/)

> For a complete step-by-step guide including build/push, `helm upgrade` commands, values reference, secrets management, and a post-deploy checklist, see **[Deployment Documentation – Kubernetes Deployment (Helm)](deployment.md#3-kubernetes-deployment-helm)**.

### Architecture
- **Backend**: Spring Boot application in a single-replica Deployment (1 replica required for RWO PVC).
- **Frontend**: Nginx serving the Angular SPA; reverse-proxies `/api/*` and SSE paths to the backend.
- **Ingress**: Istio VirtualService routing traffic to the frontend.
- **Config persistence**: 1 Gi ReadWriteOnce PVC mounted at `/config` for runtime `agents.yml`.
- **agents.yml seeding**: an init container overwrites the PVC on every pod start from the chart-bundled `helm/orbit/config/agents.yml`, ensuring git is authoritative after each deployment.

### Key Helm Templates
| Template | Description |
|---|---|
| `backend.yaml` | Deployment, Service, ConfigMap (env vars), PVC |
| `frontend.yaml` | Deployment, Service |
| `ingress.yaml` | Istio VirtualService |
| `sealedsecret.yaml` | Sealed secret for LLM API key and DB credentials |
| `serviceaccount.yaml` | Dedicated ServiceAccount |
| `agents-seed.yaml` | ConfigMap seeding the initial `agents.yml` (separate from PVC-mounted runtime config) |

### Notable `values.yaml` Options
| Key | Default | Description |
|---|---|---|
| `backend.replicaCount` | `1` | Single replica (RWO PVC constraint) |
| `backend.service.port` | `38080` | Backend service port |
| `backend.resources.requests` | `1 CPU / 1 Gi` | Resource requests |
| `backend.resources.limits` | `2 CPU / 2 Gi` | Resource limits |
| `backend.persistence` | `1 Gi RWO` | PVC for `/config` |
| `backend.containerSecurityContext` | `runAsUser: 1000, runAsNonRoot: true` | Non-root execution |
| `backend.startupProbe` | `/orbit/api/status`, 30s initial, 9 failures | Up to 120s startup grace |
| `backend.livenessProbe` | `/orbit/api/status`, 30s period | Liveness check |
| `backend.readinessProbe` | `/orbit/api/status`, 15s period | Readiness check |
| `backend.podAnnotations` | `prometheus.io/scrape: true` | Enable Prometheus scraping |
| `frontend.resources.requests` | `100m CPU / 128 Mi` | Frontend resource requests |
| `frontend.containerSecurityContext` | `runAsUser: 100 (nginx-app), runAsNonRoot: true` | Non-root nginx |
| `ingress.gateway` | `istio-system/istio-gw` | Istio gateway reference |
| `secrets.create` | `false` | SealedSecret used instead |

### Probes
All three Kubernetes probes point to `GET /orbit/api/status`:
- **Startup probe**: 30s initial delay, 9 failures max (≈ 120s total startup window).
- **Liveness probe**: every 30s.
- **Readiness probe**: every 15s.

### OpenAPI / Swagger
- **OpenAPI JSON spec**: `GET /orbit/v3/api-docs`
- **Swagger UI**: `GET /orbit/swagger-ui/index.html`

---

## 19. Authentication, Roles & Access Tokens

**Frontend:** [`AuthGuard`](../frontend/src/app/core/guards/auth.guard.ts), [`AccessTokensComponent`](../frontend/src/app/features/access-tokens/access-tokens.component.ts)  
**Backend:** [`SecurityConfig`](../backend-java/src/main/java/sk/innovaite/orbit/config/SecurityConfig.java), [`AccessTokenController`](../backend-java/src/main/java/sk/innovaite/orbit/accesstoken/AccessTokenController.java)  

### 19.1 Modes
- **Keycloak not configured** (local dev, `KEYCLOAK_JWK_SET_URI` empty): the backend is fully open and no login button is shown. The management pages redirect to `/`, so they are unreachable.
- **Keycloak configured**: the rules in 19.2 apply.

### 19.2 Access tiers (Keycloak mode)
| Tier | Applies to | Accepted |
|---|---|---|
| Public | Home data, agent read views, monitoring streams and label/tag/index discovery, `GET /api/llm/models`, `/api/status`, Swagger | anyone |
| `ViewAccess` | `POST /api/llm/prompt` and `/prompt/sync`, `/api/incident-search/**`, `/api/orbit-output-search/**`, `GET /api/monitoring/loki/logs-for-app`, `/api/query/**` | JWT with `orbitViewer`, `orbitEditor`, `orbitAdmin` or `orbitManagement`; PAT with `view:read`, `manage:read` or `manage:write` |
| `ManagementAccess` | `/api/agents/manage/**`, `/api/agents/config/**`, `/api/monitoring/config/**` | JWT with `orbitManagement`; PAT with `manage:write`, or `manage:read` for GET/HEAD/OPTIONS |
| Login only | `/api/access-tokens/**` | any Keycloak JWT; never a PAT |

Frontend route guards (`AuthGuard`) cover `/agents/manage`, `/agents/manage/:name` and `/monitoring-settings` (role `orbitManagement`) and `/account/access-tokens` (login only). An unauthenticated user is sent to Keycloak; a user without the role is sent to `/`. Pages that call a `ViewAccess` endpoint (Chat, Incident, Orbit Logs, LLM Analyze) are not guarded; they ask for login on first use.

### 19.3 Access Tokens screen
**Route:** `/account/access-tokens` (user menu ▸ **Access tokens**; shown only when login is enabled)

Personal access tokens (`orbpat_...`) let scripts and CI call the API without a browser login. Only a SHA-256 hash is stored.

- **Create**: name (3 to 60 characters, unique per user), expiration (7, 30, 60, 90, 180 or 365 days; 30 by default) or **Never until revoked**, and permissions.
  - **Never until revoked** is available while `ACCESS_TOKENS_UNLIMITED_LIFETIME_ALLOWED` is `true` (the default).
  - **Read** (`manage:read`) and **Read and write** (`manage:write`) can only be chosen by users with `orbitManagement`; other users get a token with no scopes. The API also knows `view:read`, which the dialog does not offer.
- The secret is shown **once** after creation or rotation.
- **Rotate**: new secret for the same token, old secret stops immediately. Keep the current lifetime, set a new one, or choose never-expires.
- **Delete**: stops working immediately.
- **Status**: `Active`, `Expires soon` (within 7 days), `Expired`. A token without expiry is `Active`.
- Limits (defaults): 365 days maximum lifetime, 30 days default, 20 tokens per user. Settings: `ACCESS_TOKENS_ENABLED`, `ACCESS_TOKENS_MAX_LIFETIME_DAYS`, `ACCESS_TOKENS_DEFAULT_LIFETIME_DAYS`, `ACCESS_TOKENS_MAX_PER_USER`, `ACCESS_TOKENS_UNLIMITED_LIFETIME_ALLOWED`.
- Token requests are recorded in a usage journal (`ACCESS_TOKENS_USAGE_AUDIT_*`, 90 days retention by default; needs the Orbit database).

---

## API Reference Summary

> All paths are relative to the context path `/orbit`. Full URLs: `https://<host>/orbit/api/...`

### Status
| Method | Path | Description |
|---|---|---|
| `GET` | `/api/status` | Application status, version, image tags, all LLM model statuses, per-model and aggregate stats, primary model, autoSwitched flag |

### Monitoring
| Method | Path | Description |
|---|---|---|
| `GET` | `/api/monitoring/status` | Enabled state + configured URL for each source |
| `GET` | `/api/monitoring/prometheus/stream` | SSE: Prometheus metrics |
| `GET` | `/api/monitoring/loki/stream` | SSE: Loki logs |
| `GET` | `/api/monitoring/loki/live-stream` | SSE: per-service Loki stream (`?labelKey=&labelValue=&maxLines=`) |
| `GET` | `/api/monitoring/loki/labels` | Discover all Loki label names |
| `GET` | `/api/monitoring/loki/labels/{labelName}/values` | Discover values for a Loki label |
| `GET` | `/api/monitoring/loki/logs-for-app` | Fetch Loki logs for a service for LLM analysis (ORBIT role) |
| `GET` | `/api/monitoring/tempo/stream` | SSE: Tempo traces |
| `GET` | `/api/monitoring/tempo/tags` | Discover all Tempo tag names |
| `GET` | `/api/monitoring/tempo/tags/{tagName}/values` | Discover values for a Tempo tag |
| `GET` | `/api/monitoring/opensearch/stream` | SSE: OpenSearch entries |
| `GET` | `/api/monitoring/opensearch/indices` | List all OpenSearch index names |
| `GET` | `/api/monitoring/opensearch/fields` | Field names of an index (`?index=`) |
| `GET` | `/api/monitoring/opensearch/fields/{fieldName}/values` | Top 50 values of a field (`?index=`) |
| `GET` | `/api/monitoring/orbit-agent/stream` | SSE: Orbit agent Loki feed (1-hour initial lookback) |
| `GET` | `/api/monitoring/prometheus/labels` | Discover all Prometheus label names |
| `GET` | `/api/monitoring/prometheus/labels/{labelName}/values` | Discover values for a Prometheus label |
| `GET` | `/api/monitoring/config` | Current poll-interval configuration |
| `PUT` | `/api/monitoring/config` | Update poll intervals (in-memory, not persisted) |

> **Access control** (Keycloak mode only; see [section 19](#19-authentication-roles--access-tokens)). Unless noted, endpoints are public. `/api/agents/manage/**`, `/api/agents/config/**` and `/api/monitoring/config/**` need `orbitManagement` (or a PAT with `manage:read`/`manage:write`). The LLM prompt, incident search, orbit output search, `logs-for-app` and `/api/query/**` endpoints need any ORBIT role (or a PAT with `view:read` or a manage scope).

### Access Tokens
Keycloak login only; a personal access token cannot manage tokens. A PAT is sent as `Authorization: Bearer orbpat_...`. Create takes `name`, `scopes`, and either `expiresInDays` or `unlimited: true`; rotate takes an optional `expiresInDays` or `unlimited`.

| Method | Path | Description |
|---|---|---|
| `GET` | `/api/access-tokens` | List my tokens (metadata only) |
| `GET` | `/api/access-tokens/options` | Limits and the scopes I may grant |
| `POST` | `/api/access-tokens` | Create a token (`name`, `scopes`, `expiresInDays` or `unlimited`); the value is returned once |
| `POST` | `/api/access-tokens/{id}/rotate` | New secret for the same token, optional new lifetime; the old secret stops working immediately |
| `DELETE` | `/api/access-tokens/{id}` | Delete a token |

### Agent Flows
| Method | Path | Description |
|---|---|---|
| `GET` | `/api/agents/executions` | All recent executions |
| `GET` | `/api/agents/executions/{flowName}` | Executions for a specific flow |
| `GET` | `/api/agents/executions/stream` | SSE: live execution stream (seeds last 20 on connect) |
| `GET` | `/api/agents/flows` | List of enabled flow names |
| `GET` | `/api/agents/status` | Agent system status (enabled, flow count, total executions, config path) |
| `GET` | `/api/agents/schedule` | Next execution time (epoch ms) per flow |
| `GET` | `/api/agents/flow-stats` | Per-flow execution statistics with rolling Loki push rate |
| `GET` | `/api/agents/environment-summary` | Environment health summary |
| `POST` | `/api/agents/execute/{flowName}` | Trigger immediate execution (async) |
| `GET` | `/api/agents/config` | Current `agents.yml` content |
| `GET` | `/api/agents/config/export` | Export flows as YAML (`?names=` for subset) |
| `PUT` | `/api/agents/config` | Apply new `agents.yml` (`?mode=REWRITE\|DUPLICATE\|CLEAR_FIRST`) |
| `POST` | `/api/agents/config/import` | Import `agents.yml` file (multipart) |
| `POST` | `/api/agents/config/preview` | Preview `agents.yml` without applying |
| `GET` | `/api/agents/manage/flows` | List all flows (structured JSON) |
| `GET` | `/api/agents/manage/flows/{name}` | Get a single flow |
| `POST` | `/api/agents/manage/flows` | Create a new flow |
| `PUT` | `/api/agents/manage/flows/{name}` | Update a flow |
| `DELETE` | `/api/agents/manage/flows/{name}` | Delete a flow |
| `GET` | `/api/agents/manage/groups` | List all flow groups |
| `POST` | `/api/agents/manage/groups` | Create a new group |
| `PUT` | `/api/agents/manage/groups/{name}` | Update a group (renames references in all affected flows) |
| `DELETE` | `/api/agents/manage/groups/{name}` | Delete a group (affected flows become ungrouped) |
| `POST` | `/api/agents/manage/tempo/test-json-filter` | Test Tempo dot-path JSON filter against a real span |
| `POST` | `/api/agents/manage/tempo/find-first-span` | Auto-find first matching traceId + spanId via TraceQL |
| `POST` | `/api/agents/manage/llm-log/fetch-sample` | Fetch one sample `orbit_llm_logs` row (optional SQL WHERE clause) |
| `POST` | `/api/agents/manage/js/test` | Test a JavaScript analysis script with JSON input |
| `POST` | `/api/agents/manage/js/test-llm-log` | Test a LLM_LOG_JS script against request + response JSON |
| `POST` | `/api/agents/manage/js/test-judgment` | Test a JUDGING judgment JS script |
| `GET` | `/api/agents/manage/flows/{name}/yaml` | Get a single flow as scoped YAML |
| `PUT` | `/api/agents/manage/flows/{name}/yaml` | Save a single flow from scoped YAML |
| `POST` | `/api/agents/manage/verifier/run-single` | Run a single verifier LLM call (synchronous) |
| `POST` | `/api/agents/manage/judgment/run-single` | Run a single LLM judgment call (synchronous) |
| `POST` | `/api/agents/manage/verifier/run-single/async` | Start a verifier call in the background |
| `POST` | `/api/agents/manage/judgment/run-single/async` | Start a judgment call in the background |
| `GET` | `/api/agents/manage/llm-test-jobs/{jobId}` | Poll a background verifier/judgment job |
| `DELETE` | `/api/agents/manage/llm-test-jobs/{jobId}` | Remove a background job |

### LLM
| Method | Path | Description |
|---|---|---|
| `GET` | `/api/llm/models` | List models and active model |
| `POST` | `/api/llm/active-model` | Switch active model |
| `POST` | `/api/llm/primary-model` | Set primary model for auto-restore |
| `POST` | `/api/llm/prompt` | Send prompt (SSE streaming); needs an ORBIT role in Keycloak mode |
| `POST` | `/api/llm/prompt/sync` | Send prompt (synchronous); needs an ORBIT role in Keycloak mode |

### Incident Search
| Method | Path | Description |
|---|---|---|
| `POST` | `/api/incident-search` | SSE: LLM-powered incident investigation pipeline (ORBIT role) |

### Orbit Output Search
| Method | Path | Description |
|---|---|---|
| `POST` | `/api/orbit-output-search` | SSE: search and optionally analyse agent outputs in Loki |
| `POST` | `/api/orbit-output-search/analyze` | SSE: analyse pre-fetched agent output log lines |

### Query API
Finite, read-scoped JSON API for agents and scripts (ORBIT role or PAT with `view:read`). The UI does not use it.

| Method | Path | Description |
|---|---|---|
| `POST` | `/api/query/orbit-logs` | List `orbit_llm_logs` metadata for a window `[from, to)` (max 31 days), newest first. Exact-match filters `agentId`, `model`, `status`, `keyAlias`; `limit` 1..1000 (default 100); `includeContent` adds the content preview. Returns `503` when the orbit_logs database is unreachable |
