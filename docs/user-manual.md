# ORBIT – User Manual

> **ORBIT** is an AI-powered observability platform by Innovaite. It monitors your infrastructure in real time and uses autonomous AI agents to detect anomalies in application logs — without requiring any manual queries.

---

## Table of Contents

1. [Getting Started](#1-getting-started)
2. [Navigation](#2-navigation)
3. [Home Page – System Status & LLM Models](#3-home-page--system-status--llm-models)
4. [Home Page – Active Exclusions Card](#4-home-page--active-exclusions-card)
5. [Home Page – Agent Flow Stats Pane](#5-home-page--agent-flow-stats-pane)
6. [Home Page – Environment Pulse (Service Health Grid)](#6-home-page--environment-pulse-service-health-grid)
7. [Home Page – Live Monitoring Panels](#7-home-page--live-monitoring-panels)
8. [Agent Flows – Execution Dashboard](#8-agent-flows--execution-dashboard)
9. [Agent Flows – LLM Execution Detail](#9-agent-flows--llm-execution-detail)
10. [Agent Flows – REGEX Execution Detail](#10-agent-flows--regex-execution-detail)
11. [Agent Flows – CONDITION Execution Detail](#11-agent-flows--condition-execution-detail)
12. [Agent Flows – JS Execution Detail](#12-agent-flows--js-execution-detail)
13. [Agent Flows – JUDGING Execution Detail](#13-agent-flows--judging-execution-detail)
14. [Agent Flows – Inline YAML Config Editor](#14-agent-flows--inline-yaml-config-editor)
15. [Manage Agent Flows – Flow List](#15-manage-agent-flows--flow-list)
16. [Manage Agent Flows – Edit an LLM Flow](#16-manage-agent-flows--edit-an-llm-flow)
17. [Manage Agent Flows – Edit a REGEX Flow](#17-manage-agent-flows--edit-a-regex-flow)
18. [Manage Agent Flows – Edit a CONDITION Flow](#18-manage-agent-flows--edit-a-condition-flow)
19. [Manage Agent Flows – Edit a JS Flow](#19-manage-agent-flows--edit-a-js-flow)
20. [Manage Agent Flows – Edit a JUDGING Flow](#20-manage-agent-flows--edit-a-judging-flow)
21. [Manage Agent Flows – Log Exclusions](#21-manage-agent-flows--log-exclusions)
22. [Manage Agent Flows – Flow Groups](#22-manage-agent-flows--flow-groups)
23. [Manage Agent Flows – Adaptive Window Sizing](#23-manage-agent-flows--adaptive-window-sizing)
24. [Manage Agent Flows – Import YAML](#24-manage-agent-flows--import-yaml)
25. [Chat Interface](#25-chat-interface)
26. [Hit Parade](#26-hit-parade)
27. [Incident Search](#27-incident-search)
28. [Orbit Output Search](#28-orbit-output-search)
29. [Live Logs Viewer](#29-live-logs-viewer)
30. [LLM Requests (AI Tasks)](#30-llm-requests-ai-tasks)
31. [Loki Query Builder](#31-loki-query-builder)
32. [Prometheus Query Builder](#32-prometheus-query-builder)
33. [Tempo Query Builder](#33-tempo-query-builder)
    - [OpenSearch Query Builder](#33a-opensearch-query-builder)
34. [Monitoring Settings](#34-monitoring-settings)
35. [Access Tokens](#35-access-tokens)
36. [Quick Reference: Status Badges](#36-quick-reference-status-badges)

---

## 1. Getting Started

Open ORBIT in your browser at the configured URL (default: `http://localhost:38081`).

You will land on the **Home** page. Deployments without login (Keycloak) are fully open and have no login button, except that **Manage Agents** and **Poll Intervals** are not reachable there.

When login is enabled, access depends on your role:

| What | Who can use it |
|---|---|
| Home, Agents (execution history), Hit Parade, Live Logs, and the Loki / Prometheus / Tempo / OpenSearch query builders | Everyone, no login needed |
| **Chat**, **Incident** and **Orbit Logs** searches, and the **LLM Analyze** buttons (anything that sends a prompt to the LLM) | Logged-in users with an ORBIT role: `orbitViewer`, `orbitEditor`, `orbitAdmin` or `orbitManagement` |
| **Manage Agents** and **Poll Intervals** | Logged-in users with the `orbitManagement` role |
| **Access tokens** | Any logged-in user |

The two management pages are protected as pages: opening one while logged out sends you to the login page, and a logged-in user without the role is returned to the Home page. The LLM-backed features open normally and ask you to log in the first time you use them (for example when you press **Send** in Chat).

**Prerequisites before using ORBIT:**
- The backend must be running and connected to at least one LLM model.
- Loki, Prometheus, and/or Tempo should be configured for monitoring data to appear.
- At least one agent flow must be enabled in `agents.yml` for AI analysis to run.

---

## 2. Navigation

The top navigation bar is always visible. Some entries are grouped into drop-down menus:

| Menu entry | Page | Description |
|---|---|---|
| **Home** | `/` | System status, environment health, live monitoring panels |
| **Hit Parade** | `/hitparade` | Animated real-time anomaly and error tracker with leaderboards |
| **Agents ▸ Agents** | `/agents` | Agent flow execution history and live results |
| **Agents ▸ Manage Agents** | `/agents/manage` | Create, edit, delete, and import/export agent flows (login + `orbitManagement` role) |
| **Queries ▸ Loki Queries** | `/loki-queries` | Interactive LogQL query builder and label browser |
| **Queries ▸ Prometheus Queries** | `/prometheus-queries` | Interactive PromQL query builder and metric browser |
| **Queries ▸ Tempo Queries** | `/tempo-queries` | Interactive TraceQL query builder and tag browser |
| **Queries ▸ OpenSearch Queries** | `/opensearch-queries` | Interactive OpenSearch Query DSL builder and field browser |
| **Incident** | `/incident-search` | AI-powered incident investigation using natural language |
| **Orbit Logs** | `/orbit-output-search` | Search and analyze ORBIT's own past agent findings (Orbit Output Search) |
| **AI Tasks** | `/llm-requests` | Background LLM analysis task queue and results |
| **Configuration ▸ Poll Intervals** | `/monitoring-settings` | Runtime poll interval configuration (login + `orbitManagement` role) |
| **User menu** (your name, or **Login**) | `/account/access-tokens` | Shown only when login is enabled. Contains **Access tokens** and **Logout** |

Two pages are not in the menu and are opened another way:

| Page | Route | How to open it |
|---|---|---|
| **Chat** | `/chat` | Enter the address directly in the browser |
| **Live Logs** | `/live-logs` | **Live Logs** button on an Environment Pulse card on the Home page |

Unknown addresses redirect to the Home page.

The application version is shown in the top-right corner (e.g., `v1.0.0`). An **unread badge** on the AI Tasks link shows the number of completed background tasks not yet viewed (a purple badge while tasks are still running).

---|---|---|
| **Home** | `/` | System status, environment health, live monitoring panels |
| **Agents** | `/agents` | Agent flow execution history and live results |
| **Manage** | `/agents/manage` | Create, edit, delete, and import/export agent flows |
| **Chat** | `/chat` | Direct LLM chat interface for ad-hoc analysis |
| **Hit Parade** | `/hitparade` | Animated real-time anomaly and error tracker with leaderboards |
| **Incident Search** | `/incident-search` | AI-powered incident investigation using natural language |
| **Orbit Output Search** | `/orbit-output-search` | Search and analyze ORBIT's own past agent findings |
| **Live Logs** | `/live-logs` | Per-service real-time log stream viewer |
| **AI Tasks** | `/llm-requests` | Background LLM analysis task queue and results |
| **Loki Queries** | `/loki-queries` | Interactive LogQL query builder and label browser |
| **Prometheus Queries** | `/prometheus-queries` | Interactive PromQL query builder and metric browser |
| **Tempo Queries** | `/tempo-queries` | Interactive TraceQL query builder and tag browser |
| **OpenSearch Queries** | `/opensearch-queries` | Interactive OpenSearch Query DSL builder and field browser |
| **Monitoring Settings** | `/monitoring-settings` | Runtime poll interval configuration |

The application version is shown in the top-right corner (e.g., `v1.0.0`). An **unread badge** on the AI Tasks link shows the number of completed background tasks not yet viewed.

---

## 3. Home Page – System Status & LLM Models

![Home page – System Status and LLM Models](screenshots/home.png)

When you first open ORBIT, the home page shows an animated **ORBIT logo** (Jupiter ring + logo) and a **System Status** panel.

### System Status Panel

| Field | Description |
|---|---|
| **Application** | Application name and version (e.g., `ORBIT v1.0.0`) |
| **Backend** | Green dot = backend is running and reachable |
| **Image Tags** | Backend and frontend Docker image tags (e.g., git hash) |

### LLM Models Section

This section lists all configured LLM models and their health status:

| Element | Description |
|---|---|
| **Status dot** | Green = UP, red = DOWN, grey = PENDING (health check in progress) |
| **ACTIVE** badge | This model is currently used by agent flows and the chat interface |
| **PRIMARY** badge | This model is the preferred model; ORBIT will auto-restore to it when it recovers |
| **FALLBACK** badge | This model was automatically selected because the primary is DOWN |
| **Set Active** button | Manually switch the active model immediately (no restart needed) |
| **Set Primary** button | Designate a model as the preferred primary for adaptive failover |
| **Per-model stats strip** | calls/min, success count, error count, average response time (ms) |
| **Aggregate stats row** | Totals across all models |
| **Real-time Request Rate Chart** | SVG line chart: one line per model + aggregate total, sampled every 10 seconds |
| **Refresh** button | Re-check all model statuses |

#### Auto-Switch Notification

When ORBIT automatically switches to a fallback model because the primary is DOWN, a **warning banner** appears in the LLM Models section. The banner clears once the primary recovers and ORBIT switches back.

> **Tip:** Use **Set Primary** to tell ORBIT which model to prefer. If that model goes down, ORBIT switches to another UP model and returns automatically when the primary recovers.

### Environment Pulse Bar

At the very bottom of the screen, a thin status bar shows the **Environment Pulse** summary:
- Total number of tracked services and their aggregate state (e.g., `37 SILENT`)
- Timestamp of the last update

---

## 4. Home Page – Active Exclusions Card

The **Active Exclusions** card (shown alongside the System Status card) provides a global view of all log-exclusion rules configured across all agent flows.

### What It Shows

| Column | Description |
|---|---|
| **Flow** | The agent flow where this exclusion rule is defined |
| **Match Type** | `contains` (substring match) or `equals` (exact match) |
| **Pattern** | The text pattern being excluded |
| **Reason** | Human-readable explanation (e.g., a Jira ticket reference) |

### Actions

- Click the **Edit** button on any row to navigate directly to that flow's configuration page, scrolled to the exclusions section.
- Click **Manage flows** to go to the Manage Agent Flows page.

> **Tip:** Use exclusions to suppress known-good or known-noisy log lines so ORBIT focuses on what matters. See [Manage Agent Flows – Log Exclusions](#21-manage-agent-flows--log-exclusions) for how to create rules.

---

## 5. Home Page – Agent Flow Stats Pane

The **Agent Flow Stats** pane (shown below the System Status and Active Exclusions cards) provides a at-a-glance operational summary for all configured flows.

### Flow Statistics Table

| Column | Description |
|---|---|
| **Flow** | Flow name with type badge (LLM/REGEX/JUDGING) and source badge (Loki/Prometheus/Tempo/OpenSearch) |
| **Runs** | Total number of executions |
| **OK** | Executions with no anomalies found |
| **Anomalies** | Executions where anomalies were detected |
| **Errors** | Failed executions |
| **Loki entries** | Total anomaly reports pushed to Loki |
| **Loki/min** | Rolling 60-second push rate |

An **aggregate footer row** at the bottom sums all flows.

### Loki Entries/min Chart

An SVG polyline chart shows the **Loki entries/min** rate over time, with one line per flow plus a dashed aggregate total line. This indicates how actively anomalies are being detected across your environment.

---

## 6. Home Page – Environment Pulse (Service Health Grid)

*Screenshot not included in the public release.*

The **Application Health** tab on the Home page shows the **Environment Pulse** grid — the central health dashboard for all services observed by ORBIT's agent flows.

### What Is the Environment Pulse?

ORBIT's agent flows continuously read logs from Loki. As they do, they automatically discover every distinct service/application that produces logs and track its health over time — **no manual configuration needed**.

### Service Health Cards

Each card represents one log-producing service. The card shows:

| Element | Description |
|---|---|
| **Service name** (top-left) | Derived from Loki stream labels (`service_name` → `service` → `job` → `app`) |
| **Context label** (below name) | Secondary label such as namespace, project, or environment |
| **Vitality score** (animated ring, left) | 0–100 score rendered as an animated ring: 100 = healthy, 0 = broken/silent |
| **State badge** (top-right) | `ALIVE` / `NOISY` / `TROUBLED` / `SILENT` / `UNKNOWN` |
| **Trend bar** | Coloured dots showing the last ≤10 analysis windows (green=clean, yellow=noisy, red=troubled, grey=silent) |
| **Log count** (e.g., `42L`) | Total log lines observed from this service |
| **Error count** (e.g., `27E`) | Log lines at ERROR/FATAL level (color-coded: none/low/medium/high/critical tier) |
| **Window ratio** (e.g., `10/10`) | Analysis windows that included this service / total windows |
| **Severity badge** | Highest severity seen recently (`CRITICAL` / `HIGH` / `MEDIUM` / `LOW`) |
| **Last finding** | Most recent anomaly description from an agent (truncated to 120 chars; hover for full text) |
| **Age** (bottom) | How long ago the last log line was seen (e.g., `2m ago`) |
| **LLM Analyze** button | Fetches recent Loki logs for this service and queues an LLM analysis task in **AI Tasks** |
| **Live Logs** button | Opens the Live Logs viewer pre-filtered to this service |

### State Meanings

| State | Meaning |
|---|---|
| `ALIVE` | Service is producing logs, low error rate, no anomalies |
| `NOISY` | Service is active but anomalies have been detected |
| `TROUBLED` | High error rate or critical anomalies found |
| `SILENT` | No recent logs — service may be down, idle, or not sending logs |
| `UNKNOWN` | Not enough data yet (new service or just started) |

### Filtering

- Use the **Filter by name…** search box to find a specific service by name.
- Use the **state filter chips** (ALIVE / NOISY / TROUBLED / SILENT) to show only services in a particular state. Multiple states can be selected simultaneously.

### Summary Counters

Above the grid, counter chips show the total number of services in each state.

---

## 7. Home Page – Live Monitoring Panels

*Screenshot not included in the public release.*

The **Online Logs / Metrics / Traces** tab on the Home page streams real-time data from your observability backends.

### Panel Overview

| Panel | Source | What It Shows |
|---|---|---|
| **LOKI** | Loki log aggregation | Live log lines from all OTel-instrumented services |
| **PROMETHEUS** | Prometheus metrics | Live metric values (e.g., `up 1`, request counts) — value highlighted red when 0 (DOWN) |
| **TEMPO** | Tempo distributed tracing | Recent traces (trace ID, root span name, duration) — duration highlighted when >1000 ms |
| **OpenSearch** | OpenSearch indices | Live document entries from configured OpenSearch indices |

### Panel Features

- **Live indicator** (green dot + "Live") – the SSE connection is active and data is flowing
- **Log level badges** (Loki panel) – colour-coded: `ERROR` (red), `WARNING` (orange), `INFO` (blue), `DEBUG` (grey)
- **Multi-select severity filter chips** (Loki panel) – filter by ERROR / WARNING / INFO / DEBUG / TRACE / UNKNOWN
- **Service label chips** – show which service produced each log line
- **Newest-first ordering** – most recent entries appear at the top
- **Ring-buffer** – each panel keeps the last 200 entries in memory; older entries are automatically removed

### Orbit Agent Loki Panel

The **Orbit Agent Loki** tab (third tab, smart_toy icon) is a dedicated full-width feed of everything ORBIT's own agent flows push to Loki. Each entry shows:
- Which flow produced the finding (`REGEX-ERROR-SCANNER`, `LOKI-APP-LOGS`, etc.)
- Status badge (`OK` / `ANOMALIES_FOUND` / `ERROR` / `NO_LOGS`)
- Log level badge, source/service badge, environment and project badges
- Version badge, log-lines-analyzed count badge, max-finding-severity badge
- Summary text extracted from the structured log context

---

## 8. Agent Flows – Execution Dashboard

![Agent Flows – Execution Dashboard](screenshots/agent-executions.png)

Navigate to **Agents** in the top menu to see the **Agent Flows** execution dashboard.

### Header Bar

| Element | Description |
|---|---|
| **Live** indicator | Green dot = SSE connection active, new results arrive in real time |
| **Manage** button | Navigate to the flow management page |
| **Config** button | Open the inline YAML editor |
| **Clear** button | Clear the execution list from the view |

### Summary Counters

Six counters at the top show the current state of all executions:

| Counter | Meaning |
|---|---|
| **Total Executions** | All executions in the in-memory buffer |
| **Anomalies Found** | Executions where the agent detected issues |
| **Errors** | Executions that failed (LLM error, network error, etc.) |
| **Pending** | Executions waiting for the LLM response |
| **No Logs** | Cycles where no log lines were found (skipped) |
| **Excluded** | Cycles where all log lines were suppressed by exclusion rules (shown only when >0) |

### Flow Filter

Use the **Filter by flow** dropdown to show executions from a specific flow only.

### Group Filter

Use the **group filter chips** (colored per group) to show flows belonging to one or more groups. The **No Group** chip filters ungrouped flows. Multiple chips can be active simultaneously.

### Execution List

Each row in the list represents one completed (or in-progress) analysis cycle:

| Element | Description |
|---|---|
| **Flow name** | Name of the agent flow that ran |
| **Group badge** | Color-coded group name (if flow belongs to a group) |
| **Type badge** | `LLM` (purple), `REGEX` (amber), `CONDITION` (teal), `JS` (green), `JUDGING` (indigo), `LLM_LOG_JS` (pink) |
| **Model badge** | Green monospace chip showing which LLM model was used (LLM flows) |
| **Next in Xs** | Countdown to the next scheduled run (shown on latest execution per flow) |
| **Execute Now** | Button to trigger an immediate out-of-schedule execution |
| **Settings** | Gear icon to navigate to the flow's configuration |
| **Status badge** | `ANOMALIES FOUND` (amber), `PENDING` (blue), `OK` (green), `ERROR` (red), `NO LOGS` (grey), `EXCLUDED` (purple) |
| **Exclusion badge** | "Exclusion!" shown when log lines were dropped by exclusion rules |
| **Log count** | Number of log lines analyzed (with `-N excl.` hint when lines were excluded) |
| **Finding count** | Number of findings (anomalies) detected |
| **Severity badge** | Highest severity: `CRITICAL` / `HIGH` / `MEDIUM` / `LOW` |
| **LLM duration** | How long the LLM call took (LLM flows only) |
| **Adaptive window badge** | Shown when the effective window was automatically shrunk (see [Adaptive Window Sizing](#23-manage-agent-flows--adaptive-window-sizing)) |
| **Time** | When this execution completed |
| **Window** | The time range of logs analyzed (e.g., `13:26:51 → 13:28:51`) |

Click the **▼ chevron** on the right to expand an execution and see full details.

Use **Expand All** / **Collapse All** buttons to toggle all rows at once.

---

## 9. Agent Flows – LLM Execution Detail

*Screenshot not included in the public release.*

Expand an **LLM** flow execution to see the full analysis result.

### Execution Header

Shows the flow name, type badge, model badge, next-run countdown, status, log count, finding count, severity, LLM duration, and execution time.

### Description & Window

- **Description**: what this flow is configured to do (e.g., "Analyze all application logs from Loki for anomalies and errors")
- **Window**: the exact time range of logs that were analyzed (ISO-8601 timestamps)
- **LLM model**: which model handled this execution
- **Summary**: one-line summary from the LLM (e.g., "Critical gitaly health check failures and LiteLLM decryption errors")

### Adaptive Window Info

If the effective window was smaller than configured (due to adaptive window sizing), an **amber info row** explains the effective vs configured window size and when the automatic recovery is expected.

### Exclusion Detail

If any log lines were excluded by exclusion rules, a **purple info row** shows how many lines were suppressed and which rules fired (with the rule pattern and reason).

### Findings

Each finding is displayed as a coloured card:

| Severity | Colour | Example |
|---|---|---|
| `CRITICAL` | Red | "Multiple gitaly health check failures with 'full method name not found' errors" |
| `HIGH` | Orange | "LiteLLM proxy decryption failures due to salt key issues" |
| `MEDIUM` | Yellow | "Kubernetes controller manager watchlist errors due to forbidden sendInitialEvents" |
| `LOW` | Blue | "GitLab shell SSH connection closures" |

Each finding card shows:
- **Severity badge**
- **Description** – what the LLM identified
- **Evidence** – the relevant log snippet (monospace, max 200 chars)
- **Exclude** button – creates an exclusion rule for this finding's pattern (navigates to the flow's config with exclusions pre-populated)

### LLM Prompt (expandable)

Click **Show LLM Prompt** to see the exact prompt that was sent to the LLM, including:
- The system instruction
- The time window (`from` / `to`)
- The full log content that was analyzed
- Character count of the prompt

### LLM Response (expandable)

Click **Show LLM Response** to see the raw JSON response from the LLM. This is the structured output that ORBIT parsed to extract the findings.

---

## 10. Agent Flows – REGEX Execution Detail

*Screenshot not included in the public release.*

Expand a **REGEX** flow execution to see the pattern-matching results.

### Key Differences from LLM Executions

- **No LLM call** – results are instant (no LLM duration shown)
- **Pattern-based findings** – each finding corresponds to a configured regex pattern
- **Match counts** – each finding shows how many log lines matched the pattern

### Findings

Each finding card shows:
- **Severity badge** (from the pattern configuration)
- **Description** – the pattern's human-readable label (e.g., "Log line contains ERROR keyword (121 match(es))")
- **Evidence** – sample matching log lines
- **Exclude** button – creates an exclusion rule for this pattern

### Loki Payload (expandable)

Click **Show Loki Payload** to see the exact JSON that was pushed to Loki when this finding was reported. This payload follows the three-tier Loki indexing model:
- **Stream labels**: `project`, `service`, `environment`, `flow`, `level`
- **Structured metadata**: `status`, `findings_count`, `max_finding_severity`, `window_from`, `window_to`, `log_lines_analyzed`
- **Log body**: full JSON with all finding details

> **Note:** ORBIT only pushes to Loki when anomalies are found. Clean (`OK`) results are not pushed to avoid noise.

---

## 11. Agent Flows – CONDITION Execution Detail

Expand a **CONDITION** flow execution to see metric threshold evaluation results.

### Key Characteristics

- **No LLM call** – evaluation is instant and deterministic
- **Prometheus-based** – fetches metric values via PromQL and evaluates configured thresholds
- **AND/OR logic** – multiple conditions can be combined using configurable `condition-logic`

### What It Shows

- Each configured condition (metric name, operator, threshold, label filters)
- Whether each condition **triggered** or not
- The actual metric value that was evaluated
- Severity assigned to the triggered condition

---

## 12. Agent Flows – JS Execution Detail

Expand a **JS** flow execution to see JavaScript script analysis results.

### Key Characteristics

- **No LLM call** – uses Mozilla Rhino JavaScript engine for deterministic custom logic
- **Flexible sources** – can analyze Loki logs, Prometheus metrics, Tempo traces, or OpenSearch documents
- **Fully scriptable** – user-defined analysis logic via JavaScript

### What It Shows

- The `status`, `summary`, and `findings[]` returned by the script
- Same finding cards as LLM flows (severity, description, evidence)

---

## 13. Agent Flows – JUDGING Execution Detail

Expand a **JUDGING** flow execution to see dual-model quality evaluation results.

### What JUDGING Flows Do

JUDGING flows evaluate the quality of past LLM responses stored in the `orbit_llm_logs` PostgreSQL database. They:
1. Fetch historical LLM call records matching a SQL WHERE clause
2. Send each record to a **judging model** with a judging prompt
3. Send the same record to a **comparison model** with a comparison prompt
4. Compare both responses and compute a similarity percentage

### Per-Row Judgment Results

The expanded detail shows a nested accordion with one entry per fetched LLM log row:
- **Judgment prompt** – what was sent to the judging model
- **Judgment response** – what the judging model returned
- **Comparison prompt** – what was sent to the comparison model
- **Comparison response** – what the comparison model returned
- **Similarity badge** – percentage match (`OK` when above threshold, `FAIL` otherwise)

---

## 14. Agent Flows – Inline YAML Config Editor

![Agent Flows – Inline YAML Config Editor](screenshots/img.png)

From the **Agents** page, click the **Config** button in the header to open the inline YAML editor.

### What It Does

The YAML editor lets you view and edit the `agents.yml` configuration directly in the browser — without leaving the Agents page and without restarting the application.

### Editor Features

| Button | Action |
|---|---|
| **Download** | Save the current YAML to your local disk (for git/backup) |
| **Cancel** | Close the editor without applying changes |
| **Apply** | Validate the YAML, save it to the server, and reload all flows immediately |

### File Path

The editor shows the path of the config file being edited (e.g., `/app/./config/agents.yml`). This is the file mounted into the Docker container.

### Editing Tips

- The YAML is syntax-highlighted for readability.
- After clicking **Apply**, all agent flows are reloaded within seconds — no restart needed.
- Click **Download** after editing to keep a copy for version control.
- If the YAML is invalid, an error message is shown and no changes are applied.

---

## 15. Manage Agent Flows – Flow List

![Manage Agent Flows – Flow List](screenshots/agent-management.png)

Open **Agents ▸ Manage Agents** in the top menu to see the **Manage Agent Flows** page (requires login with the `orbitManagement` role).

### Flow Cards

Each configured flow is shown as a card with:

| Element | Description |
|---|---|
| **Flow name** | Unique identifier (e.g., `loki-app-logs`) |
| **Group badge** | Color-coded group name (if assigned) |
| **Source badge** | `LOKI`, `PROMETHEUS`, or `TEMPO` |
| **Type badge** | `LLM` (purple), `REGEX` (amber), `CONDITION`, `JS`, `JUDGING`, or `LLM_LOG_JS` |
| **Status badge** | `ENABLED` (green) or `DISABLED` (grey) |
| **Description** | What this flow does |
| **Query** | The LogQL / PromQL / TraceQL query used to fetch data |
| **Window** | Analysis window size (e.g., `2m`) |
| **Interval** | How often the flow runs (e.g., `180s`) |
| **Max lines** | Maximum log lines per cycle |

### Actions per Flow

| Button | Action |
|---|---|
| **Enable/Disable toggle** | Turn this flow on or off without deleting it |
| **Copy** | Duplicate this flow (creates a new flow with "copy-of-" prefix) |
| **Edit** | Open the flow editor form |
| **Delete** | Delete this flow (with confirmation dialog) |

### Page-Level Actions

| Button | Action |
|---|---|
| **Export YAML** | Download the current `agents.yml` to your disk |
| **Import YAML** | Upload a new `agents.yml` file (shows preview before applying) |
| **+ New Flow** | Open the editor to create a brand-new flow |

### Flow Group Management

Groups can be created, edited, and deleted from the Manage page (see [Flow Groups](#22-manage-agent-flows--flow-groups)).

---

## 16. Manage Agent Flows – Edit an LLM Flow

![Edit Flow – LLM type](screenshots/agent-management-llm.png)

Click **Edit** on any LLM flow (or **+ New Flow**) to open the flow editor.

### Identity Section

| Field | Description |
|---|---|
| **Flow Name** | Unique identifier. Use lowercase letters, numbers, and hyphens only. |
| **Group** | Optional group assignment (select from existing groups). |
| **Enabled toggle** | Turn this flow on or off without deleting it. |
| **Description** | Human-readable description shown in the dashboard. |

### Flow Type Section

Choose between analysis modes:

| Type | Description |
|---|---|
| **LLM** | Sends data to the AI for intelligent analysis. Requires LLM configuration. |
| **REGEX** | Applies pre-configured regex patterns to log lines. Fast, no LLM call needed. |
| **CONDITION** | Evaluates Prometheus metric thresholds. Deterministic alerting. |
| **JS** | Runs user-defined JavaScript analysis logic. No LLM call needed. |
| **JUDGING** | Evaluates historical LLM call quality using a dual-model pipeline. |
| **LLM_LOG_JS** | Analyzes historical LLM call records using a JavaScript script. |

The selected type is highlighted with a checkmark. Switching type changes which sections appear below.

### Data Source Section

| Field | Description |
|---|---|
| **Source** | `Loki` (logs), `Prometheus` (metrics), `Tempo` (traces), `LLM_LOG` (historical LLM call records), or `OpenSearch` (documents) |
| **Log Query (LogQL)** | The LogQL query used to fetch logs (Loki source). Examples: `{service_name=~".+"}` (all services), `{service="my-app"}`, `{service_name=~".+"} \|~ "(?i)(error\|fatal)"` |
| **PromQL Query** | The PromQL query for Prometheus source |
| **Prometheus Target** | `app` or `infra` Prometheus instance (Prometheus source) |
| **TraceQL Query** | The TraceQL query for Tempo source |
| **OpenSearch Index** | Index pattern for the OpenSearch source (suggestions come from the discovered indices). Blank = the configured default index |
| **OpenSearch Query** | A single Query DSL clause as a JSON object, e.g. `{"match_all":{}}`. Blank = the configured default query. OpenSearch is available for LLM and JS flows only; `Max Lines` is the hit limit and the flow window is applied automatically as an `@timestamp` range |
| **Tempo JSON Filter** | Dot-path glob patterns to prune trace JSON before sending to LLM (reduces token usage). Wildcards: `*` (single segment), `**` (any depth), `?` (single char), `[field=glob]` (array element filter) |
| **Tempo Span Mode** | `ALL_SPANS` (analyze all spans) or `RANDOM_SPANS` (sample a random subset) |
| **Random Span Count** | Number of spans to sample when using `RANDOM_SPANS` mode |

### Schedule Section

| Field | Description |
|---|---|
| **Window (minutes)** | How many minutes of logs to analyze per cycle. |
| **Interval (seconds)** | How often to run the analysis. Should be ≥ window × 60 to avoid overlapping windows. |
| **Max Log Lines** | Maximum number of log lines to include per cycle. |

A summary line shows the effective schedule (e.g., "Analyzes **2 minutes** of logs every **180 seconds** (3 min)").

### LLM Prompt Section

The prompt template sent to the LLM. Use these placeholders:

| Placeholder | Replaced with |
|---|---|
| `{from}` | ISO-8601 start of the analysis window |
| `{to}` | ISO-8601 end of the analysis window |
| `{logs}` | The fetched log lines (one per line) |

The LLM **must** respond in JSON format:
```json
{
  "status": "ok" | "anomalies_found",
  "summary": "one-line summary",
  "findings": [
    {
      "severity": "critical|high|medium|low",
      "description": "what was found",
      "evidence": "relevant log snippet (max 200 chars)"
    }
  ]
}
```

Click the **↺ reset** icon to restore the default prompt template.

### Per-Flow LLM Model Override

Optionally specify a **model name** to use for this flow, overriding the globally active model. If that model is DOWN, ORBIT falls back to the global active model.

### Loki Reporting Overrides

| Field | Description |
|---|---|
| **Loki Severity** | Override the severity level used when pushing findings to Loki (`debug` / `info` / `warn` / `error` / `critical`) |
| **Loki Message** | Override the log body message text pushed to Loki |
| **Loki Entry Per Span** | (Tempo flows) Push one Loki entry per span instead of a single aggregated entry |

### Saving

Click **Save** to apply the changes. The flow is immediately reloaded — no restart needed. Click **Cancel** to discard changes.

---

## 17. Manage Agent Flows – Edit a REGEX Flow

![Edit Flow – REGEX type](screenshots/agent-management-regex.png)

When **REGEX** is selected as the flow type, the **LLM Prompt** section is replaced by a **Regex Patterns** section.

### Regex Patterns Section

Each pattern is applied to every log line fetched in the analysis window. Matching lines are reported as findings.

| Field | Description |
|---|---|
| **Pattern Name** | Short label shown in findings (e.g., `error-keyword`) |
| **Severity** | `Critical` / `High` / `Medium` / `Low` – assigned to all matches of this pattern |
| **Regex Pattern** | Java regex syntax. The case-insensitive flag (`(?i)`) is applied automatically. |
| **Description** | Human-readable description shown in the finding card |

### Managing Patterns

- Click the **+ (add)** button (top-right of the section) to add a new pattern.
- Click the **🗑 (delete)** icon on a pattern card to remove it.
- Patterns are numbered `#1`, `#2`, etc.

### Example Patterns

| Pattern Name | Regex | Severity | Description |
|---|---|---|---|
| `error-keyword` | `\b(ERROR\|error)\b` | High | Log line contains ERROR keyword |
| `exception-keyword` | `(?i)(exception\|stacktrace\|stack trace)` | High | Log line contains exception or stack trace |
| `fatal-keyword` | `(?i)\b(FATAL\|fatal\|PANIC\|panic)\b` | Critical | Log line contains FATAL or PANIC keyword |
| `out-of-memory` | `(?i)(out of memory\|outofmemory\|oom killer)` | Critical | Out-of-memory condition detected |
| `connection-refused` | `(?i)(connection refused\|connection reset\|connection timed out)` | High | Network connection failure detected |

> **Tip:** REGEX flows are faster than LLM flows (no AI call) and produce deterministic results. Use them for well-known error patterns. Use LLM flows for nuanced analysis that requires understanding context.

---

## 18. Manage Agent Flows – Edit a CONDITION Flow

When **CONDITION** is selected as the flow type, a **Metric Conditions** section appears.

### Metric Conditions Section

CONDITION flows evaluate Prometheus metrics against configured thresholds. No LLM call is made.

| Field | Description |
|---|---|
| **PromQL Query** | The PromQL query used to fetch metric values |
| **Prometheus Target** | `app` or `infra` Prometheus instance |
| **Condition Logic** | `AND` (all conditions must trigger) or `OR` (any condition triggers) |

### Per-Condition Fields

| Field | Description |
|---|---|
| **Metric Name** | The metric to evaluate |
| **Operator** | `>`, `<`, `>=`, `<=`, `==`, `!=` |
| **Threshold** | Numeric threshold value |
| **Label Filters** | Key=value label filters (AND logic within a single condition) |
| **Severity** | Severity assigned when this condition triggers |
| **Description** | Human-readable description shown in the finding |

---

## 19. Manage Agent Flows – Edit a JS Flow

When **JS** is selected as the flow type, a **JavaScript Script** section appears.

### JavaScript Script Section

JS flows use Mozilla Rhino to run user-defined JavaScript. The script receives data fetched from the configured source and must return a structured result.

| Field | Description |
|---|---|
| **Data Source** | `Loki`, `Prometheus`, `Tempo`, or `OpenSearch` |
| **Script** | JavaScript code. Receives a `context` variable with the fetched data. Must return `{status, summary, findings[]}` |

> **Sandbox:** scripts run in plain JavaScript only. The Java bridge (`Packages`, `java.*`, `JavaAdapter`) is not available, and a script that runs longer than the configured limit (`AGENTS_JS_TIMEOUT_MS`, default 5 s) is aborted with a timeout error. Available variables: `context`, `windowFrom`, `windowTo` (JS), `request`, `response`, `windowFrom`, `windowTo` (LLM_LOG_JS), `origModelOutput`, `verifierModelOutput` (JUDGING).

### Live Test Button

Click **Test Script** to run the script against user-supplied JSON input directly in the browser. The test result (or any JavaScript error) is shown immediately. This lets you validate your script logic before saving the flow.

### SQL WHERE Clause (LLM_LOG_JS)

For `LLM_LOG_JS` flows, instead of a data source, you configure a **SQL WHERE clause** to filter rows from the `orbit_llm_logs` PostgreSQL database. The script is executed once per matching row with `request` and `response` variables.

Click **Execute Query** to fetch a sample row from the database and auto-populate the test inputs.

---

## 20. Manage Agent Flows – Edit a JUDGING Flow

When **JUDGING** is selected as the flow type, a **Dual-Model Configuration** section appears.

### Judging Configuration

| Field | Description |
|---|---|
| **SQL WHERE Clause** | Filters rows from `orbit_llm_logs` to evaluate |
| **Judgment Limit** | Maximum number of rows to fetch and evaluate |
| **Judging Model** | The model used for the judging step |
| **Comparison Model** | The model used for the comparison step |
| **Judging Prompt** | Prompt template for the judging model |
| **Comparison Prompt** | Prompt template for the comparison model |

---

## 21. Manage Agent Flows – Log Exclusions

Any Loki-based flow (LLM, REGEX, JS) can define **log exclusion rules** that filter out known-good or known-noisy log lines before analysis.

### What Are Exclusions?

Exclusion rules tell ORBIT to silently drop specific log lines so agents don't waste analysis on them. Common use cases:
- Health check endpoints that produce constant OK logs
- Known infrastructure noise with a filed ticket for later resolution
- Third-party library messages that are expected and harmless

### Adding an Exclusion Rule

In the flow editor, scroll to the **Log Exclusions** section and click **+ Add Rule**:

| Field | Description |
|---|---|
| **Match Type** | `contains` (line contains the string anywhere) or `equals` (line exactly matches the string) |
| **Pattern** | The text to match against each log line |
| **Reason** | Human-readable explanation — e.g., `JIRA-1234: known health check noise` |

### Exclusion Behavior

- When **some** lines in a window are excluded, the excluded lines are dropped and analysis continues on the remaining lines. The execution shows a `-N excl.` hint on the log count.
- When **all** lines in a window are excluded, the execution is marked **`EXCLUDED`** — no LLM call is made and no Loki push occurs.
- The **Active Exclusions** card on the Home page shows all active rules across all flows.

> **Tip:** After an agent finds a known-good anomaly, click the **Exclude** button on the finding card to quickly create an exclusion rule for that pattern.

---

## 22. Manage Agent Flows – Flow Groups

Flows can be organized into **named groups** for visual organization and filtering.

### Creating a Group

On the Manage Agent Flows page, use the group management controls to create a group:

| Field | Description |
|---|---|
| **Name** | Unique group identifier (used in `agents.yml` and as the filter chip label) |
| **Description** | Optional human-readable description |
| **Color** | Hex color used for the group's badge and chip in the UI |

### Assigning Flows to Groups

In the flow editor, select a group from the **Group** dropdown. A flow belongs to at most one group.

### Group Behavior

- Renaming a group propagates the new name to all flows referencing it (atomic update).
- Deleting a group leaves affected flows ungrouped (not deleted).
- On the Agents page, use the **group filter chips** to show only flows belonging to selected groups.

---

## 23. Manage Agent Flows – Adaptive Window Sizing

ORBIT automatically handles LLM context window limits through **adaptive window sizing**.

### How It Works

When the LLM returns a context-window-exceeded error (HTTP 400 `ContextWindowExceededError`):
1. The effective analysis window is **halved** automatically.
2. The same time period is retried using two smaller sub-windows.
3. After **3 consecutive successes**, the window is gradually expanded (by 50%) back toward the configured maximum.
4. The minimum window is 30 seconds; the maximum is the configured `windowMinutes × 60`.

### What the UI Shows

When a flow is running in degraded mode, an **amber info row** in the execution detail shows:
- The current effective window (smaller than configured)
- The configured window (target to restore toward)
- Expected recovery timeline

The execution list also shows an **adaptive window badge** on affected executions.

> **Note:** This is fully automatic — no manual intervention is needed. ORBIT adapts to your LLM's context limits and gradually restores full coverage as it confirms stability.

---

## 24. Manage Agent Flows – Import YAML

![Import YAML Configuration dialog](screenshots/agent-management-yaml-import.png)

Click **Import YAML** on the Manage page to upload an `agents.yml` file from your local disk.

### Import Dialog

Before applying, ORBIT shows a **preview dialog** listing all flows that will be imported:

| Element | Description |
|---|---|
| **Warning banner** | Confirms that the import will **replace** the current configuration |
| **Flow count** | Number of flows in the imported file |
| **Flow list** | Each flow with its name, source, status, window, interval, and max lines |
| **Show raw YAML** | Expand to see the raw YAML content of the file |
| **Import Mode** | Select how to handle name conflicts: `REWRITE` (replace same-named flows), `DUPLICATE` (add suffix on conflict), or `CLEAR_FIRST` (delete all existing before importing) |

### Buttons

| Button | Action |
|---|---|
| **Cancel** | Close the dialog without importing |
| **Apply Import** | Replace the current configuration with the imported flows (takes effect immediately) |

### Export / Import Workflow

A typical workflow for managing configurations in version control:

1. **Export** the current config: click **Export YAML** → save as `agents.yml` in your git repo.
2. **Edit** the file in your editor or IDE.
3. **Import** the updated file: click **Import YAML** → select the file → review the preview → click **Apply Import**.

Alternatively, edit the `agents.yml` file directly on the server (or in the Docker volume) and use the **Config** button on the Agents page to apply it via the inline editor.

### Selective Export

To export only specific flows (e.g., for sharing), use the **Export YAML** button. The backend supports exporting a subset of flows by name via the `?names=flow1,flow2` query parameter (accessible via the API).

---

## 25. Chat Interface

**Route:** `/chat`

The Chat page provides a direct conversational interface to the configured LLM. Use it for ad-hoc log analysis, asking questions about the environment, or testing prompts.

### Connection Status

A status bar at the top shows:
- **Connected / Disconnected** state (wifi icon, colored badge)
- **Active model name** (shown when connected) — the model currently handling chat messages

### Sending Messages

- Type a message in the input field at the bottom.
- Press **Enter** to send, **Shift+Enter** for a new line within the message.
- The **Send** button is disabled while the LLM is processing or the connection is unavailable.

### Message Types

| Type | Display |
|---|---|
| **User** | Your typed message (right-aligned or distinguished visually) |
| **Status** | In-flight status updates from the backend while the LLM processes |
| **Assistant** | The LLM's streaming response |
| **Error** | Error messages if the request fails |

Each message shows a timestamp (HH:mm:ss).

### Processing Indicator

While waiting for a response, a **"Processing…" spinner bubble** appears in the conversation. The response streams in token-by-token once the LLM begins responding.

> **Tip:** The Chat interface always uses the **active model**. To use a different model for a specific question, switch the active model from the Home page first. For persistent background analyses, use the **LLM Analyze** buttons throughout the app instead (they queue tasks in [AI Tasks](#30-llm-requests-ai-tasks)).

---

## 26. Hit Parade

**Route:** `/hitparade`

The Hit Parade is an animated full-viewport tracker that visualizes real-time anomalies and errors as floating colored bubbles, with leaderboards ranking the most active error sources.

### Header

| Element | Description |
|---|---|
| **Live badge** | Blinking green dot confirming the SSE connection is active |
| **Total hits counter** | Total number of anomalous agent executions in the current session |
| **LLM Summarize** | Sends all current hits to the LLM for root-cause analysis; result appears in AI Tasks |
| **Clear All** | Removes all bubbles from the canvas |

### Animated Canvas (left two-thirds)

Floating colored bubbles drift across a **starfield background**:

| Bubble Color | Severity |
|---|---|
| Red | Critical |
| Orange | High |
| Yellow | Medium |
| Blue | Low |
| Teal | Info |

- **Solid border** = agent-sourced execution bubble
- **Dashed border** = service-sourced bubble (from Environment Health Summary)
- Bubbles show their label and truncated message
- Each bubble has a **pulsing ring animation**
- Bubbles drift with physics (velocity) and fade/shrink on expiry

Click any bubble to open a **detail popup** with full execution or service health data, including an **LLM Analyze** button.

### Right Panel – Leaderboards

#### Top Services Tab

Ranks services by error log line count:
- Gold / silver / bronze medals for top 3
- Per-service: name, namespace, error count, animated progress bar, severity badge, state badge, anomaly windows ratio, last finding

#### Top Agents Tab

Ranks agent flows by anomaly hit count:
- Per-flow: name, hit count, animated progress bar, severity badge, last-seen time-ago

### Bubble Visibility Controls

- **Toggle buttons** to globally show or hide all service or agent bubbles
- **Per-entry toggle** in each leaderboard row to hide/show that specific entry's bubbles
- **Filter input** in each leaderboard tab to search by name

### LLM Root-Cause Analysis Panel

After clicking **LLM Summarize**, a slide-up panel at the bottom shows:
- Loading animation while the LLM processes ("Analyzing N active hits across M services…")
- Streaming result rendered as Markdown
- Context summary showing what was sent to the LLM
- Error message if the LLM fails

---

## 27. Incident Search

**Route:** `/incident-search`

Incident Search is an AI-powered investigation pipeline. You describe an incident in natural language and ORBIT automatically generates LogQL queries, searches Loki, and presents an LLM analysis of the retrieved logs.

### Input Panel

| Control | Description |
|---|---|
| **Incident description** | Free-text description of the incident (e.g., "Users reporting 502 errors on checkout since 14:00") |
| **Time range shortcuts** | Last 1h / 3h / 6h / 12h / 24h / 48h / 7d / Custom. Default: last 48h |
| **Custom date picker** | From/To datetime inputs for precise time windows (To can be empty = now) |
| **Max log lines** | 100 / 250 / 500 / 1000 / 2000. Default: 500 |
| **Search & Analyse** | Runs the full 3-step pipeline |
| **Load example** | Pre-fills the form with a sample Prisma DB error scenario |

### How It Works (3-Step Pipeline)

1. **LLM generates LogQL queries** – the LLM receives your incident description and time window, and produces targeted LogQL queries.
2. **ORBIT executes queries against Loki** – each generated query is run and matching log lines are collected.
3. **LLM analyzes the logs** – the retrieved logs are sent to the LLM for root-cause analysis.

Progress is streamed live in the Activity Log panel.

### Results Layout

**Left column:**
| Panel | Description |
|---|---|
| **Activity Log** | Live terminal-style status messages showing pipeline progress |
| **Derived LogQL Queries** | The LogQL queries the LLM generated, each with a copy button |
| **Retrieved Log Lines** | Table of matching log lines (Timestamp / Level / Message), color-coded |

**Right column:**
| Panel | Description |
|---|---|
| **Incident Analysis Report** | LLM-generated root-cause analysis rendered as Markdown (headings, code blocks, lists) |
| **Copy report** | Copies the analysis text to clipboard |

### Cancellation

Click **Cancel** at any time to abort the in-flight pipeline. Click **New Search** to start over.

---

## 28. Orbit Output Search

**Route:** `/orbit-output-search`

Orbit Output Search lets you search and analyze everything ORBIT's own agent flows have previously reported to Loki. Use it to review past findings, investigate what agents observed in a specific time window, or ask follow-up questions about historical anomaly data.

### Input Panel

| Control | Description |
|---|---|
| **Context / question** | Optional question or context to guide the LLM analysis |
| **Flow name** | Filter by specific agent flow (dropdown shows all flows with enabled/disabled status) |
| **Level** | All / warn (anomalies) / error / info (OK results) |
| **Status** | All / anomalies_found / ok / error / no_logs |
| **Time range** | Shortcuts (1h to 7d) or Custom date picker. Default: last 6h |
| **Max log lines** | 100 / 250 / 500 / 1000 / 2000 |

### Two-Step Workflow

1. Click **Search** to retrieve Orbit agent log entries from Loki (fast). Inspect the raw results.
2. Click **LLM Analyze** (appears after search completes) to send the retrieved entries to the LLM for analysis (slower, optional).

This two-step approach lets you inspect raw agent outputs before incurring LLM cost.

### Results Layout

**Left column:**
| Panel | Description |
|---|---|
| **Activity Log** | Live status messages |
| **LogQL Query** | The exact query used to search Loki, with copy button |
| **Orbit Agent Log Entries** | Table of retrieved entries (Timestamp / Level / Message), color-coded levels |

**Right column:**
| Panel | Description |
|---|---|
| **LLM Analysis** | Rendered Markdown analysis from the LLM |
| **Copy report** | Copies the analysis to clipboard |

---

## 29. Live Logs Viewer

**Route:** `/live-logs`

The Live Logs Viewer provides a dedicated full-screen real-time log stream for a specific service. It is typically launched from the **Live Logs** button on an Environment Pulse card (which pre-fills the service filter).

### Header

| Element | Description |
|---|---|
| **Back button** | Returns to the Home page |
| **Active LogQL query** | Shows the current filter in a green monospace chip (e.g., `{service_name="myapp"}`) |
| **Live/Connecting status** | Blinking green dot when connected |
| **Line count badge** | Total number of displayed (filtered) lines |

### Controls Bar

| Control | Description |
|---|---|
| **Pause / Resume** | When paused, new entries are buffered but not rendered. A "PAUSED — N new lines buffered" badge appears. |
| **Auto-scroll toggle** | ON/OFF — scrolls to the newest entry when ON. Disengages automatically when you scroll up manually. |
| **Clear** | Clears all displayed entries and any selection. |
| **Level filter chips** | ERROR / WARNING / INFO / DEBUG / TRACE / UNKNOWN — individually togglable |
| **LLM Analyze Selected** | (Purple, appears when ≥1 entry is selected) Sends selected lines to the LLM via AI Tasks. Shows a snackbar with a "View" link to `/llm-requests`. |
| **Deselect (N)** | (Appears when entries are selected) Clears the selection. |

### Log Entries

Each log entry shows:
- **Selection indicator** (checkbox) – click to toggle selection for LLM analysis
- **Timestamp** (HH:mm:ss.SSS)
- **Level badge** (color-coded)
- **Message** (monospace, pre-wrap)
- **Left border color**: ERROR=red, WARNING=yellow, DEBUG=purple, TRACE=slate
- **Selected state**: purple highlight when selected

The viewer maintains a **ring buffer** of up to 500 entries. Oldest entries are dropped when the buffer fills.

> **Tip:** Select specific interesting log lines and click **LLM Analyze Selected** to get an AI interpretation of just those lines — without analyzing the full stream.

---

## 30. LLM Requests (AI Tasks)

**Route:** `/llm-requests`

AI Tasks is the inbox for all background LLM analysis requests submitted from anywhere in the application. When you click **LLM Analyze** or **LLM Summarize** buttons throughout ORBIT, the results appear here — you can navigate away freely while they process.

### Header

| Element | Description |
|---|---|
| **Running indicator** | Blinking purple dot + "N running" count when tasks are active |
| **All done indicator** | Green check when no tasks are pending or running |
| **Expand All / Collapse All** | Toggle all task cards at once |
| **Clear done** | Remove all completed or errored tasks |

### Unread Badge

A notification counter on the **AI Tasks** navigation link shows the number of completed tasks not yet viewed. Navigate to this page to clear it.

### Task Cards

Each task shows:

| Element | Description |
|---|---|
| **Status icon** | Hourglass (pending), spinning sync (running), check_circle (done), error (failed) |
| **Title** | What was analyzed (e.g., "Service: myapp — LLM Analysis") |
| **Context** | Source of the request (e.g., service name, flow name) |
| **Creation time** | When the task was submitted |
| **Dismiss** | Remove the card when done or errored |

**Running state**: animated three-dot bounce + live status message from the backend.

**Done state**: streaming Markdown result with support for inline code, tables, headers, and lists (rendered as sanitized HTML).

**Error state**: warning icon + error message.

**Footer** (when done): completion timestamp and duration (e.g., "Completed in 4.2s · 14:32:08").

### Task States

| State | Description |
|---|---|
| `pending` | Queued, not yet started |
| `running` | SSE stream active, receiving response |
| `done` | Response complete |
| `error` | Request failed |

---

## 31. Loki Query Builder

**Route:** `/loki-queries`

The Loki Query Builder is an interactive label browser and LogQL query library for exploring your Loki data directly from ORBIT.

### Global / Cross-Service Queries

A card provides 12+ curated LogQL queries covering common use cases (all OTel services, Orbit Agent output, specific environments, error-only streams). Each has a **copy-to-clipboard** button.

### Combined Query Banner

When you select label values, a **sticky banner** at the top shows the live-computed LogQL query combining all selected values (AND between labels, OR within each label using `=~`). It includes:
- **Copy** button
- **Build agent from query** button – navigates to the flow editor with the LogQL query pre-filled

### Label Values Section

An expandable accordion shows each discovered Loki label with its values:

| Element | Description |
|---|---|
| **Label key** | With category badge: `primary` (purple), `context` (cyan), `other` (grey) |
| **Value chips** | Click = single-select filter; Ctrl+click = add to multi-select OR filter |
| **Sample LogQL queries** | Reactively generated for the current selection (4 for single value, 6 for multi-select) |
| **Copy** button per query | |
| **Clear filter** | Resets the selection for this label |

### All Labels Table

A compact table listing all labels with their category, known values (first 6 as chips), and a quick-copy query button.

### Refresh

Click **Refresh** to re-fetch all labels and values from Loki.

---

## 32. Prometheus Query Builder

**Route:** `/prometheus-queries`

The Prometheus Query Builder is an interactive metric browser and PromQL query library.

### Global / Cross-Metric Queries

13+ curated PromQL queries covering: targets up/down, CPU/memory/disk, HTTP request rate, 5xx errors, JVM heap, network receive rate, LiteLLM metrics. Each has a copy button.

### Combined Query Banner

When a query is selected, a sticky banner shows it with:
- **Copy** button
- **Create new agent** button – navigates to the flow editor with the PromQL query and source pre-filled

### Metric Names Section

| Control | Description |
|---|---|
| **Type filter chips** | Filter by metric type: counter / gauge / histogram / unknown |
| **Search field** | Prefix search with live result count and clear button |
| **Per-page dropdown** | 10 / 25 / 50 / 100 metrics per page |

Each metric in the accordion generates **4–6 sample PromQL queries** based on its inferred type:
- **Counter**: instant value, rate(5m), rate(1m), increase(1h), sum by job, sum by instance
- **Gauge**: current, avg by job, max/min by instance, max_over_time, avg_over_time
- **Histogram**: p50/p90/p99 latency, avg (sum/count), request rate, p99 by job

Click a query to select it (highlighted); Ctrl+click for multi-select. Copy button per query.

---

## 33. Tempo Query Builder

**Route:** `/tempo-queries`

The Tempo Query Builder is an interactive trace tag browser and TraceQL query library for Tempo distributed tracing data.

### Global / Cross-Service TraceQL Queries

17+ curated TraceQL queries including: all traces, all errors, slow traces (>1s, >500ms), OTel service filtering, HTTP 5xx/4xx errors, database queries, slow DB queries, gRPC errors, Orbit Agent traces, LiteLLM traces, production environment filter, and `sort(duration desc) | limit(20)` for the slowest 20 traces.

### Combined Query Banner

When tag values are selected, a sticky banner shows the computed TraceQL query with:
- **Copy** button
- **Build agent from query** button – navigates to the flow editor with `source=TEMPO` and the TraceQL query pre-filled

### Tag Values Section

Same structure as the Loki Query Builder, but for Tempo trace tags:
- Handles dotted attribute names (e.g., `service.name` → `resource.service.name` in TraceQL)
- Generates TraceQL-specific queries: all traces, error traces, slow >1s, slow >500ms, count by tag

### Refresh

Click **Refresh** to re-fetch all tag names and values from Tempo.

---

## 33a. OpenSearch Query Builder

**Route:** `/opensearch-queries` (menu *Queries* → *OpenSearch Queries*, after Tempo)

The OpenSearch Query Builder is an interactive field browser and Query DSL helper for OpenSearch indices. Like the Loki, Prometheus and Tempo builders it only builds queries; it does not run them or show results.

### Index Selector

Choose the index pattern to explore: the default (`logs-*-infra`), one of the discovered indices, or a custom pattern.

### Fields and Values

- All fields of the selected index are listed.
- Values of a field are loaded only when its panel is opened.
- Click a value chip to select it; **Ctrl+click** selects several values.

### Query Fragments

Sample OpenSearch Query DSL fragments (`term`, `terms`, `bool.must`, `match`, `query_string`, `range`) are generated for the selected fields and values, each with a **Copy** button.

### Build Agent From Query

**Build agent from query** opens the flow editor with `source=OPENSEARCH`, the query and the index pre-filled.

---

## 34. Monitoring Settings

**Route:** `/monitoring-settings`  
**Open it:** **Configuration ▸ Poll Intervals** in the top bar (requires login with the `orbitManagement` role).

The Monitoring Settings page lets you tune how often ORBIT polls each observability backend — without restarting the application.

> **Important:** These settings are **in-memory only**. They reset to defaults when the backend restarts. They also only affect new SSE connections — reload the page for live stream panels to pick up changes.

### Configurable Poll Intervals

#### Prometheus

| Setting | Description | Range |
|---|---|---|
| **Poll Interval** | How often to query Prometheus for new metrics | 5–3600 seconds |

#### Loki

| Setting | Description | Range |
|---|---|---|
| **Default Stream interval** | How often to fetch all OTel-instrumented service logs | 5–3600 seconds |
| **Orbit Agent Stream interval** | How often to fetch ORBIT's own Loki output (initial lookback: 1h) | 5–3600 seconds |
| **Live-Stream interval** | How often to poll in the per-service Live Logs viewer | 5–3600 seconds |

#### Tempo

| Setting | Description | Range |
|---|---|---|
| **Poll Interval** | How often to query Tempo for new traces | 5–3600 seconds |

### Saving Changes

Click **Save Changes** to apply. Click **Reload** to refresh from the current backend state. All values display a human-readable label (e.g., "2 min", "1 h").

---

## 35. Access Tokens

Personal access tokens let scripts and CI jobs call the management APIs without logging in through the browser. The screen is available to every logged-in user and only appears when login is enabled.

**Open it:** click your user name in the top bar, then **Access tokens**.

### Create a token
1. Click **Generate new token**.
2. Enter a **name** (3 to 60 characters, for example `CI pipeline`). Names are unique among your tokens.
3. Choose an **expiration** (7 to 365 days, 30 by default). The exact expiry date is shown. There is no token without an expiry.
4. Choose the **permissions**:
   - **Read** (`manage:read`): read agents, configuration and monitoring settings (GET only).
   - **Read and write** (`manage:write`): also create, change and delete.
   - Without the management role no permission can be chosen; the token then only identifies you.
5. Click **Generate token**. The token is shown **once**. Copy it with the **Copy** button before you close the dialog; it cannot be shown again.

### Use a token
```bash
curl -H "Authorization: Bearer <token>" https://<host>/api/agents/manage/flows
```
A token can do at most what you can do, and only on the management endpoints. It cannot create, rotate or delete tokens.

### Rotate a token
Click **Rotate** on the row and confirm. A new secret is issued for the same token and shown once. **The old secret stops working immediately**, so update everything that uses it. The lifetime starts again (30 days).

### Delete a token
Click **Delete** and confirm. The token stops working immediately.

### Status
| Badge | Meaning |
|---|---|
| Active | Valid for more than 7 more days |
| Expires soon | Expires within 7 days: rotate it |
| Expired | No longer accepted; delete it or rotate it to get a new one |

Each user can hold up to 20 tokens. You only ever see and manage your own tokens. Treat tokens like passwords: never commit them or paste them into chats. If one leaks, delete it.

---

## 36. Quick Reference: Status Badges

### Execution Status

| Badge | Colour | Meaning |
|---|---|---|
| `ANOMALIES FOUND` | Amber/Orange | Agent detected issues in the logs |
| `OK` | Green | Analysis completed, no issues found |
| `PENDING` | Blue | Waiting for LLM response |
| `ERROR` | Red | Execution failed (LLM error, network error, etc.) |
| `NO LOGS` | Grey | No log lines found in the time window |
| `EXCLUDED` | Purple | All log lines suppressed by exclusion rules; no analysis performed |

### Finding Severity

| Badge | Colour | Meaning |
|---|---|---|
| `CRITICAL` | Red | Immediate attention required |
| `HIGH` | Orange | Significant issue, investigate soon |
| `MEDIUM` | Yellow | Notable issue, monitor closely |
| `LOW` | Blue | Minor issue or informational |

### Service Health State

| Badge | Meaning |
|---|---|
| `ALIVE` | Healthy, producing logs, no anomalies |
| `NOISY` | Active but anomalies detected |
| `TROUBLED` | High error rate or critical anomalies |
| `SILENT` | No recent logs |
| `UNKNOWN` | Insufficient data |

### LLM Model Status

| Badge | Meaning |
|---|---|
| `UP` | Model is reachable and responding |
| `DOWN` | Model is unreachable |
| `PENDING` | Health check not yet completed |
| `ACTIVE` | Currently selected model for agent flows and chat |
| `PRIMARY` | Designated preferred model; ORBIT will auto-restore to it when it recovers |
| `FALLBACK` | Auto-selected because the primary model is DOWN |

### Agent Flow Types

| Badge | Meaning |
|---|---|
| `LLM` | AI-powered analysis using a prompt template |
| `REGEX` | Deterministic pattern matching (no LLM cost) |
| `CONDITION` | Prometheus metric threshold evaluation |
| `JS` | User-defined JavaScript analysis script |
| `JUDGING` | Dual-model LLM quality evaluation pipeline |
| `LLM_LOG_JS` | JavaScript analysis of historical LLM call records |

### Data Sources

| Badge | Meaning |
|---|---|
| `LOKI` | Log data fetched via LogQL |
| `PROMETHEUS` | Metric data fetched via PromQL |
| `TEMPO` | Trace data fetched via TraceQL |
| `LLM_LOG` | Historical LLM call records from PostgreSQL |
| `OPENSEARCH` | Documents fetched via an OpenSearch Query DSL clause |
