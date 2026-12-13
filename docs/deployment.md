# ORBIT – Deployment Documentation

---

## Table of Contents

1. [Prerequisites](#1-prerequisites)
2. [Local Deployment (Docker)](#2-local-deployment-docker)
3. [Kubernetes Deployment (Helm)](#3-kubernetes-deployment-helm)
4. [Configuration Reference](#4-configuration-reference)
5. [Agent Flow Configuration](#5-agent-flow-configuration)
6. [Local Development](#6-local-development)
7. [Nginx Configuration](#7-nginx-configuration)
8. [Health Checks](#8-health-checks)
9. [Operational Runbook](#9-operational-runbook)
10. [Troubleshooting](#10-troubleshooting)

---

## 1. Prerequisites

### Required (all deployment modes)
| Tool | Minimum Version | Notes |
|---|---|---|
| Java JDK | 17 | For building the backend JAR |
| Node.js | 18+ | For building the frontend |
| npm | 9+ | Frontend package manager |

### Required for Docker deployment
| Tool | Minimum Version | Notes |
|---|---|---|
| Docker | 20.10+ | For containerized deployment |
| Docker Compose | V2 (plugin) or V1 | `docker compose` or `docker-compose` |

### Required for Kubernetes deployment
| Tool | Minimum Version | Notes |
|---|---|---|
| kubectl | 1.25+ | Kubernetes CLI |
| Helm | 3.10+ | Kubernetes package manager |
| Access to a container registry | — | Harbor or other OCI-compatible registry |
| kubeseal | any | Only for sealing new secrets (bitnami/sealed-secrets) |

### External Services Required
| Service | Purpose | Protocol |
|---|---|---|
| LLM API | AI log analysis | HTTP/HTTPS (OpenAI-compatible) |
| Loki | Log aggregation | HTTPS |
| Prometheus | Metrics | HTTPS |
| Grafana + Tempo | Distributed traces | HTTPS |
| OpenSearch | Infrastructure log search | HTTPS |
| PostgreSQL | Primary orbit DB + orbit_logs DB | TCP 5432 |

> **Note**: Prometheus, Loki, Tempo, OpenSearch, and the databases are optional – ORBIT starts and runs without them. Only agent flows and monitoring panels will show empty data.

> **OpenSearch TLS (breaking change)**: OpenSearch uses the same shared JDK `HttpClient` as Loki, Prometheus and Tempo, so its certificate is now verified against the JVM trust store plus the optional extra CA from `ORBIT_TLS_CA_CERT_PATH`. Previously OpenSearch always trusted all certificates. If your OpenSearch uses a self-signed or internal-CA certificate, set `ORBIT_TLS_CA_CERT_PATH` (preferred) or explicitly opt in to trust-all with `-Dorbit.trustAllCerts=true` (not recommended). A TLS failure is reported by the OpenSearch discovery endpoints as `502`.

---

## 2. Local Deployment (Docker)

The Docker deployment builds ORBIT locally (JAR + Angular bundle), packages both artifacts into Docker images, and runs them side-by-side via Docker Compose.

### 2.1 Architecture Overview

```
Host machine
├── docker/.env                  ← environment variables (secrets, URLs)
├── backend-java/config/agents.yml  ← agent flow definitions (mounted into container)
│
└── Docker Compose (orbit-network bridge)
    ├── orbit-backend   (Spring Boot, port 38080)
    └── orbit-frontend  (Nginx + Angular SPA, port 38081)
                            │
                            └── reverse-proxies /api/, SSE, /ws/ → orbit-backend:38080
```

### 2.2 Quick Start

#### Step 1: Clone and configure

```bash
# Navigate to the project root
cd /path/to/orbit

# Copy the environment template
cp docker/.env.example docker/.env

# Edit the environment file with your settings
nano docker/.env
```

#### Step 2: Build and start (recommended – automated script)

```bash
chmod +x docker/build-and-run.sh
./docker/build-and-run.sh
```

The script performs these steps automatically:
1. Builds the backend Spring Boot fat JAR (`./gradlew clean bootJar`)
2. Installs frontend dependencies and builds the Angular bundle (`npm run build`)
3. Creates `docker/.env` from the template if it does not exist
4. Builds Docker images and starts containers with Docker Compose

#### Step 3: Build manually (alternative)

```bash
# 1. Build backend JAR
cd backend-java
./gradlew clean bootJar
cd ..

# 2. Build frontend
cd frontend
npm install --legacy-peer-deps
npm run build
cd ..

# 3. Start containers
cd docker
docker compose up -d --build
```

#### Step 4: Verify

```bash
# Check container status
docker compose -f docker/docker-compose.yml ps

# View logs
docker compose -f docker/docker-compose.yml logs -f

# Test backend health
curl http://localhost:38080/orbit/api/status

# Open frontend
open http://localhost:38081
```

### 2.3 Service URLs

| Service | URL |
|---|---|
| Frontend (Angular) | http://localhost:38081 |
| Backend API | http://localhost:38080/orbit |
| Backend health | http://localhost:38080/orbit/api/status |

Ports are configurable via `BACKEND_PORT` and `FRONTEND_PORT` in `docker/.env`.

### 2.4 Build Process

#### Backend Build

```bash
cd backend-java

# Build the Spring Boot fat JAR
./gradlew clean bootJar

# Output: backend-java/build/libs/orbit-backend-*.jar
```

The JAR includes all Spring Boot dependencies and the default `application.yml`. Private CA certificates are not bundled: to trust an internal CA, either place `*.crt` files into `docker/certs/` before building the image (imported into the JVM truststore by `Dockerfile.backend`), or set `ORBIT_TLS_CA_CERT_PATH` at runtime to a certificate file or directory (for example a mounted Secret or ConfigMap). Both can be combined. With Helm, create a Secret with the PEM file(s) and set `backend.tls.caCertSecret` (it is mounted at `/etc/orbit/tls` and `ORBIT_TLS_CA_CERT_PATH` is set automatically):

```bash
kubectl -n orbit create secret generic orbit-ca-certs --from-file=ca.crt=./my-ca.crt
helm upgrade --install orbit ./helm/orbit -n orbit --set backend.tls.caCertSecret=orbit-ca-certs
```

#### Frontend Build

```bash
cd frontend

# Install dependencies (use --legacy-peer-deps for Angular Material compatibility)
npm install --legacy-peer-deps

# Production build
npm run build

# Output: frontend/dist/orbit-ui/browser/
```

#### Docker Image Build

Images must be built from the project root (not the `docker/` directory):

```bash
# Backend image
docker build -f docker/Dockerfile.backend -t orbit-backend .

# Frontend image
docker build -f docker/Dockerfile.frontend -t orbit-frontend .
```

**Important**: The Dockerfiles copy pre-built artifacts from the host:
- Backend: `backend-java/build/libs/*.jar` → `/app/app.jar`
- Frontend: `frontend/dist/orbit-ui/browser/` → `/usr/share/nginx/html`

You **must** build the JAR and the frontend before building Docker images.

### 2.5 Docker Compose Services

[`docker/docker-compose.yml`](../docker/docker-compose.yml) defines two services on the `orbit-network` bridge network.

#### `backend` (orbit-backend)

- Port: `${BACKEND_PORT:-38080}:38080`
- Mounts `backend-java/config/agents.yml` as read-only at `/config/agents.yml`
- `extra_hosts`: `host.docker.internal:host-gateway` for reaching services on the host
- Health check: `curl -f http://localhost:38080/orbit/api/status` (every 30 s, 3 retries, 40 s start period)
- Restart policy: `unless-stopped`

#### `frontend` (orbit-frontend)

- Port: `${FRONTEND_PORT:-38081}:38081`
- Depends on `backend`
- Health check: `wget --spider http://localhost:38081/health` (every 30 s, 3 retries, 10 s start period)
- Restart policy: `unless-stopped`
- Nginx reverse-proxies all `/api/`, SSE streams, and `/ws/` traffic to `http://backend:38080`

### 2.6 Docker Image Details

#### Backend Dockerfile (`docker/Dockerfile.backend`)
- Base: `eclipse-temurin:17-jre` (Debian-based)
- Runs as non-root user `spring:spring`
- Exposes port 38080

#### Frontend Dockerfile (`docker/Dockerfile.frontend`)
- Base: `nginx:1.25-alpine`
- Runs as non-root user `nginx-app:nginx-app`
- Exposes port 38081
- Nginx config served from `docker/nginx.conf`

### 2.7 Useful Docker Commands

```bash
# Start services
docker compose -f docker/docker-compose.yml up -d

# Stop services
docker compose -f docker/docker-compose.yml down

# Restart a single service
docker compose -f docker/docker-compose.yml restart backend

# View logs (follow)
docker compose -f docker/docker-compose.yml logs -f

# View backend logs only
docker compose -f docker/docker-compose.yml logs -f backend

# Execute command in container
docker exec -it orbit-backend bash

# Check container resource usage
docker stats orbit-backend orbit-frontend

# Full rebuild and restart (after code changes)
./docker/build-and-run.sh

# Clean up (removes containers, networks, images)
docker compose -f docker/docker-compose.yml down --rmi all
docker system prune -a
```

### 2.8 Environment Variables Reference (Docker)

Copy [`docker/.env.example`](../docker/.env.example) to `docker/.env` and fill in your values:

```bash
# ── LLM API ───────────────────────────────────────────────────────────────────
LLM_API_URL=https://llm.example.com/v1/chat/completions
LLM_API_KEY=
LLM_API_MODEL=Gemma4-31b
LLM_API_MODELS=Gemma4-31b,qwen3.6-35b-a3b,agent_qwen3.6-27b,Mistral-Small-3.2-24B-Instruct,agent_omnicoder-9b
LLM_API_TIMEOUT=300000

# ── Port Configuration ────────────────────────────────────────────────────────
BACKEND_PORT=38080
FRONTEND_PORT=38081

# ── Prometheus ────────────────────────────────────────────────────────────────
PROMETHEUS_URL=https://prometheus.example.com
PROMETHEUS_USERNAME=
PROMETHEUS_PASSWORD=

# ── Loki ─────────────────────────────────────────────────────────────────────
LOKI_URL=https://loki.example.com
LOKI_USERNAME=
LOKI_PASSWORD=

# ── Tempo (direct, preferred) ─────────────────────────────────────────────────
TEMPO_URL=https://tempo.example.com
TEMPO_TOKEN=
TEMPO_USERNAME=
TEMPO_PASSWORD=

# ── Tempo (Grafana proxy fallback) ────────────────────────────────────────────
GRAFANA_URL=https://grafana.example.com
GRAFANA_TOKEN=
GRAFANA_USERNAME=
GRAFANA_PASSWORD=
TEMPO_DATASOURCE_UID=Tempo

# ── OpenSearch ────────────────────────────────────────────────────────────────
OPENSEARCH_URL=https://opensearch.example.com:9200
OPENSEARCH_USERNAME=
OPENSEARCH_PASSWORD=
OPENSEARCH_API_KEY=            # alternative to username/password; wins if both are set
OPENSEARCH_DEFAULT_INDEX=logs-*-infra
OPENSEARCH_MAX_HITS=100
OPENSEARCH_POLL_INTERVAL_SECONDS=15

# ── TLS: extra CA for internal endpoints (Loki, Tempo, OpenSearch, ...) ───────
# Certificate file(s) and/or directories, separated by ',' or ':'
ORBIT_TLS_CA_CERT_PATH=

# ── PostgreSQL (primary orbit DB) ─────────────────────────────────────────────
DB_HOST=localhost
DB_PORT=5432
DB_NAME=orbit
DB_USERNAME=orbit
DB_PASSWORD=
DB_POOL_SIZE=10
DB_SSL_MODE=disable

# ── PostgreSQL (orbit_logs DB, read-only) ─────────────────────────────────────
DB_ORBIT_LOGS_HOST=orbit-logs-db.example.com
DB_ORBIT_LOGS_PORT=5432
DB_ORBIT_LOGS_NAME=orbit_logs
DB_ORBIT_LOGS_USERNAME=orbit_user
DB_ORBIT_LOGS_PASSWORD=
DB_ORBIT_LOGS_POOL_SIZE=5
DB_ORBIT_LOGS_SSL_MODE=disable

# ── Orbit Agent Loki Labels ───────────────────────────────────────────────────
ORBIT_PROJECT=orbit
ORBIT_ENVIRONMENT=local-dev
ORBIT_VERSION=unknown
ORBIT_TELEMETRY_ENVIRONMENT=local-dev
```

---

## 3. Kubernetes Deployment (Helm)

ORBIT ships a production-ready Helm chart at `helm/orbit/`. The chart deploys the backend and frontend as separate Kubernetes Deployments, wires them together via ClusterIP Services, and exposes the application through an Istio VirtualService.

### 3.1 Chart Overview

```
helm/orbit/
├── Chart.yaml              ← chart metadata (name: orbit, version: 1, appVersion: 0.1.0)
├── values.yaml             ← default values for all environments
├── config/
│   └── agents.yml          ← seed agent flow configuration (bundled with the chart)
└── templates/
    ├── _helpers.tpl         ← template helper functions
    ├── backend.yaml         ← ConfigMap + Service + PVC + Deployment (backend)
    ├── frontend.yaml        ← ConfigMap (nginx.conf) + Service + Deployment (frontend)
    ├── ingress.yaml         ← Istio VirtualService
    ├── agents-seed.yaml     ← ConfigMap with agents.yml content (used by init container)
    ├── sealedsecret.yaml    ← SealedSecret for LLM API key + DB credentials
    ├── serviceaccount.yaml  ← ServiceAccount
    └── NOTES.txt            ← post-install instructions
```

### 3.2 Architecture Overview

```
External traffic
        │
        ▼
Istio VirtualService (host: orbit.example.com, timeout: 900s)
        │
        ▼
frontend Service (ClusterIP, port 38081)
        │
        ▼
frontend Pod (Nginx + Angular SPA)
   Nginx reverse-proxies:
   ├── /api/(monitoring|agents|incident-search)/* → backend:38080  (SSE, no buffer, 600s timeout)
   ├── /api/*                                      → backend:38080  (REST, 300s timeout)
   ├── /ws/*                                       → backend:38080  (WebSocket, 3600s timeout)
   └── /(swagger-ui|v3/api-docs)                   → backend:38080  (Swagger UI)
        │
        ▼
backend Service (ClusterIP, port 38080)
        │
        ▼
backend Pod (Spring Boot Java 17)
   ├── ConfigMap (env vars: URLs, intervals, OTel config)
   ├── SealedSecret (LLM API key, DB credentials)
   ├── PVC /config (agents.yml — read/write, edited via the UI)
   └── Init container: seeds /config/agents.yml from helm/orbit/config/agents.yml
```

### 3.3 Kubernetes Resources Created

| Resource | Name pattern | Purpose |
|---|---|---|
| ConfigMap | `<release>-backend-config` | All non-secret backend env vars |
| ConfigMap | `<release>-nginx-config` | Nginx configuration for the frontend |
| ConfigMap | `<release>-agents-seed` | Bundled `agents.yml` (seed only) |
| Service | `<release>-backend` | ClusterIP for backend (port 38080) |
| Service | `<release>-frontend` | ClusterIP for frontend (port 38081) |
| PersistentVolumeClaim | `<release>-config` | 1 Gi RWO for `/config/agents.yml` |
| Deployment | `<release>-backend` | Spring Boot backend (1 replica) |
| Deployment | `<release>-frontend` | Nginx + Angular frontend (1 replica) |
| VirtualService | `<release>` | Istio ingress routing |
| SealedSecret | `<release>-secrets` | Encrypted credentials |
| ServiceAccount | `<release>` | Pod service account |

### 3.4 Prerequisites for Kubernetes Deployment

Before deploying, ensure the following are present in the cluster:

- **Istio** installed with a Gateway named `istio-system/istio-gw`
- **Sealed Secrets controller** (bitnami/sealed-secrets) running in the cluster
- **Container images** pushed to the registry (`registry.example.com/orbit/backend:<tag>` and `.../frontend:<tag>`)
- A **StorageClass** available for the backend PVC (e.g. `local-path` for a single-node test cluster)

### 3.5 Build and Push Docker Images

Before deploying to Kubernetes, build the artifacts and push images to the registry:

```bash
# 1. Build backend JAR
cd backend-java && ./gradlew clean bootJar && cd ..

# 2. Build frontend
cd frontend && npm install --legacy-peer-deps && npm run build && cd ..

# 3. Build and push backend image
docker build -f docker/Dockerfile.backend \
  -t registry.example.com/orbit/backend:<tag> .
docker push registry.example.com/orbit/backend:<tag>

# 4. Build and push frontend image
docker build -f docker/Dockerfile.frontend \
  -t registry.example.com/orbit/frontend:<tag> .
docker push registry.example.com/orbit/frontend:<tag>
```

### 3.6 Deploy with Helm

#### Install with your values file

```bash
helm upgrade --install orbit ./helm/orbit \
  --namespace orbit \
  --create-namespace \
  -f my-values.yaml
```

#### Verify the deployment

```bash
# Watch pods come up
kubectl -n orbit get pods -w

# Check deployment status
kubectl -n orbit get deployments

# View backend startup logs
kubectl -n orbit logs -f deploy/orbit-backend

# Verify /config/agents.yml was seeded
kubectl -n orbit exec deploy/orbit-backend -- cat /config/agents.yml | head -20

# Test backend health
kubectl -n orbit port-forward svc/orbit-backend 38080:38080
curl http://localhost:38080/orbit/api/status
```

#### Access the frontend (when no ingress/Istio)

```bash
kubectl -n orbit port-forward svc/orbit-frontend 38081:38081
# Open http://localhost:38081
```

### 3.7 Values Reference

#### `values.yaml` – Default Values

```yaml
global:
  imagePullSecrets: []
  imageRegistry: ""        # Set to registry prefix, e.g. registry.example.com/orbit

backend:
  image:
    repository: backend
    tag: "0.1"
    pullPolicy: IfNotPresent
  replicaCount: 1
  service:
    type: ClusterIP
    port: 38080
  resources:
    requests:
      cpu: "1000m"
      memory: "1Gi"
    limits:
      cpu: "2000m"
      memory: "2Gi"
  persistence:
    enabled: true
    size: 1Gi
    accessMode: ReadWriteOnce
    existingClaim: ""      # Set to reuse an existing PVC
  podAnnotations:
    prometheus.io/scrape: "true"
    prometheus.io/port: "38080"
    prometheus.io/path: "/orbit/actuator/prometheus"

frontend:
  image:
    repository: frontend
    tag: "0.1"
    pullPolicy: IfNotPresent
  replicaCount: 1
  service:
    type: ClusterIP
    port: 38081
  resources:
    requests:
      cpu: "100m"
      memory: "128Mi"
    limits:
      cpu: "500m"
      memory: "256Mi"

ingress:
  enabled: true
  gateway: istio-system/istio-gw
  host: orbit.example.com   # Override per environment

secrets:
  create: false             # Keep false when using SealedSecret
  llmApiKey: ""
  dbOrbitLogsUsername: ""
  dbOrbitLogsPassword: ""

serviceAccount:
  create: true
  annotations: {}
  name: ""
```

#### Example environment values file (`my-values.yaml`)

```yaml
global:
  imageRegistry: registry.example.com/orbit

ingress:
  enabled: true
  host: orbit.example.com

backend:
  replicaCount: 1
  image:
    repository: backend
    tag: "15"              # Image tag in your registry
  config:
    otelTelemetryEnvironment: "dev"
    otelTelemetrySampleRatio: "1.0"   # 100% sampling
    frontendImageTag: "9"
    orbitVersion: "15"
  persistence:
    storageClass: local-path          # a StorageClass available in your cluster

frontend:
  replicaCount: 1
  image:
    repository: frontend
    tag: "9"

secrets:
  create: false             # Real values injected via SealedSecret or a kubectl-managed Secret
```

Pin pods to specific nodes only if your storage requires it (`nodeSelector` / `nodeName` values).

#### Backend Config Keys (`backend.config.*`)

| Key | Default | Environment Variable | Description |
|---|---|---|---|
| `serverPort` | `38080` | `SERVER_PORT` | Spring Boot server port |
| `serverContextPath` | `/orbit` | `SERVER_SERVLET_CONTEXT_PATH` | Context path |
| `llmApiUrl` | `""` | `LLM_API_URL` | OpenAI-compatible LLM endpoint |
| `llmApiModel` | `Gemma4-31b` | `LLM_API_MODEL` | Default active model |
| `llmApiModels` | (comma-separated list) | `LLM_API_MODELS` | All available models |
| `llmApiTimeout` | `300000` | `LLM_API_TIMEOUT` | LLM request timeout (ms) |
| `llmApiModelTimeouts` | `agent_omnicoder-9b=900000` | `LLM_API_MODEL_TIMEOUTS` | Per-model timeout overrides (ms), `model=ms,model2=ms` |
| `llmApiMaxTimeoutRetries` | `1` | `LLM_API_MAX_TIMEOUT_RETRIES` | Max retries after a read timeout |
| `prometheusUrl` | `""` | `PROMETHEUS_URL` | App Prometheus endpoint |
| `prometheusInfraUrl` | `""` | `PROMETHEUS_INFRA_URL` | Infra Prometheus endpoint |
| `lokiUrl` | `""` | `LOKI_URL` | Loki endpoint |
| `tempoUrl` | `""` | `TEMPO_URL` | Tempo direct endpoint |
| `grafanaUrl` | `""` | `GRAFANA_URL` | Grafana proxy for Tempo |
| `opensearchUrl` | `""` | `OPENSEARCH_URL` | OpenSearch endpoint |
| `dbHost` | `""` | `DB_HOST` | Primary orbit DB host |
| `dbOrbitLogsHost` | `""` | `DB_ORBIT_LOGS_HOST` | Orbit logs DB host |
| `otelTelemetryTempoEndpoint` | `http://tempo.observability.svc.cluster.local:4318` | `OTEL_EXPORTER_OTLP_ENDPOINT` | In-cluster OTel collector |
| `otelTelemetrySampleRatio` | `1.0` | `OTEL_TRACES_SAMPLER_ARG` | Trace sample ratio (1.0 = 100%) |
| `orbitProject` | `orbit` | `ORBIT_PROJECT` | Loki stream label |
| `orbitEnvironment` | `dev` | `ORBIT_ENVIRONMENT` | Loki stream label |

### 3.8 Secrets Management

Secrets are managed via [bitnami/sealed-secrets](https://github.com/bitnami-labs/sealed-secrets). The chart template [`helm/orbit/templates/sealedsecret.yaml`](../helm/orbit/templates/sealedsecret.yaml) renders the encrypted values you supply under `sealedSecret.encryptedData` (disabled by default: `sealedSecret.enabled: false`). They are decrypted at runtime by the controller in the cluster. Keep the sealed values in your environment's deployment configuration, not in the chart.

**Never put plaintext credentials in `values.yaml` or your environment values file.**

Secret keys:
| Secret Key | Purpose |
|---|---|
| `llm-api-key` | LLM API authentication key |
| `db-orbit-logs-username` | Read-only orbit_logs DB username |
| `db-orbit-logs-password` | Read-only orbit_logs DB password |
| `keycloak-admin-client-secret` | Keycloak service-account client secret (when `keycloak.enabled`) |

To add or rotate a secret:

```bash
# Seal a new value (offline – requires the cluster's sealed-secrets cert)
printf '%s' '<plaintext-value>' \
  | kubeseal --cert sealed-secrets-cert.pem \
             --raw --from-file=/dev/stdin \
             --namespace orbit --name orbit-secrets

# Put the resulting base64 blob under sealedSecret.encryptedData in your deployment values:
```

Keep `secrets.create: false` in `values.yaml` so ArgoCD and the sealed-secrets controller do not fight over ownership.

### 3.9 Agent Configuration in Kubernetes

The agent flow configuration (`agents.yml`) is bundled with the Helm chart at `helm/orbit/config/agents.yml`. On every Helm deployment an init container overwrites `/config/agents.yml` on the PVC with the latest version from the chart, ensuring git is the single source of truth.

After the initial deploy, operators can edit flows at runtime via the UI (`/agents/manage`) or REST API — changes are persisted to the PVC. However, the next `helm upgrade` will overwrite the PVC content again from the chart's `config/agents.yml`.

**Workflow for updating agent flows in Kubernetes:**
1. Edit `helm/orbit/config/agents.yml` in git
2. Commit and push
3. Run `helm upgrade` (or let ArgoCD sync) — the init container seeds the new config on pod restart

### 3.9a Orbit Database and Personal Access Tokens

Orbit has its own PostgreSQL database. Personal access tokens (UI: user menu, *Access tokens*) are stored in it as SHA-256 hashes, and **Flyway creates and migrates the schema when the backend starts**. The chart ships no database: it connects to an existing PostgreSQL server.

Values (`backend.config.*`, validated by `values.schema.json`):

| Value | Default | Description |
|---|---|---|
| `dbEnabled` | `false` | Master switch. Off: nothing connects, tokens are kept in memory only (lost on restart) |
| `dbHost` | `""` | PostgreSQL host. **The render fails if `dbEnabled` is true and this is empty** |
| `dbPort` / `dbName` | `5432` / `orbit` | |
| `dbSchema` | `orbit` | Schema owned by Orbit; use `public` when the role owns the database |
| `dbCreateSchema` | `true` | Let Flyway `CREATE SCHEMA`; set `false` for `public` or an operator-created schema |
| `dbPoolSize` / `dbSslMode` | `10` / `disable` | `dbSslMode`: `disable`, `allow`, `prefer`, `require`, `verify-ca`, `verify-full` |

`accessTokens.*`: `enabled`, `maxLifetimeDays` (365), `defaultLifetimeDays` (30), `maxPerUser` (20), `unlimitedLifetimeAllowed` (true), `usageAudit.enabled` (true) and `usageAudit.retentionDays` (90). Tokens also need `keycloak.enabled`. The usage journal (table `access_token_usage`, migration V3) records every PAT request (token id, owner, method, path, status; no IP) for `retentionDays` and needs `dbEnabled: true`; it is a no-op otherwise.

**Credentials** are never in values. The backend reads `DB_USERNAME` / `DB_PASSWORD` from the keys `db-username` / `db-password` of `orbit-secrets` (not optional: when `dbEnabled` is true and a key is missing the pod fails to start, on purpose). Provide them with one of:
- SealedSecret: see the `kubeseal` commands in `templates/sealedsecret.yaml`.
- `secrets.create=true` and `--set secrets.dbUsername=... --set secrets.dbPassword=...` at deploy time.
- Kubectl-managed Secret: `kubectl -n <ns> patch secret orbit-secrets --type merge -p '{"stringData":{"db-username":"<role>","db-password":"<password>"}}'`.

**Enabling on a cluster**
1. The database and role exist. The role needs DDL rights in `dbSchema` (database owner for `public`; `CREATE` on the database for a new schema).
2. Add the two Secret keys.
3. Set `dbEnabled: true` (and `dbHost` if not yet set), then deploy.
4. Check the backend log for `Orbit database ready: schema=... version=3`.
5. Delete the obsolete token Secret if an earlier release created it: `kubectl -n <ns> delete secret orbit-access-tokens --ignore-not-found`. Tokens issued with that release are not migrated; users create new ones.

**Behaviour when the database is not available**
- The application starts and monitoring and agents keep working. Liveness and readiness do not depend on the database.
- Token management answers `503`, and a token used on a management endpoint answers `503` with `Retry-After` (a Keycloak login is unaffected). The UI shows a banner.
- The migration is retried every 60 s until it succeeds, so a database that comes up later is picked up without a restart.

**Operational notes**
- **Network:** the backend needs egress to the PostgreSQL host and port. On Cilium default-deny clusters that policy is owned outside the chart (`ciliumNetworkPolicy.enabled: false`); open it before enabling.
- **Migrations:** run by the backend, serialised by a PostgreSQL advisory lock, so replicas starting together migrate once. Never edit an applied migration; each new one must work with the previous application version (rolling updates).
- **Revoke every token:** `TRUNCATE orbit.access_token;` (use your `dbSchema`). A single token: `DELETE FROM access_token WHERE id = '<uuid>'`.
- **Usage journal:** `SELECT * FROM access_token_usage WHERE token_id = '<uuid>' ORDER BY ts DESC` shows what a token touched; tokens idle for a long time have no recent rows. Repeated `token_id IS NULL` rows with the same `display_prefix` indicate use of a dead token. Rows are kept after a token is rotated or deleted and purged only by age.
- **Backup:** tokens and the usage journal live only in this database. Back it up with the rest of the server, or accept that users create new tokens after a loss.
- **No new secret kinds:** only the database role and password, which `values.yaml` already anticipated.

#### Local Docker

`docker compose` starts an `orbit-db` container (`postgres:16-alpine`, pulled, not built) and the backend connects to it (`DB_HOST` is fixed to `orbit-db`; a `DB_HOST=localhost` left in `docker/.env` is ignored).
- **Password:** required and never committed. `docker/build-and-run.sh` generates a random `DB_PASSWORD` into the gitignored `docker/.env` on first run and never changes an existing one (the volume was initialised with it). Compose refuses to start without it.
- **Data:** named volume `orbit_db_data`. It survives restarts and rebuilds; `docker compose down -v` deletes it and **all tokens**.
- **Access:** the port is not published. Use `docker exec -it orbit-db psql -U orbit orbit`, or add a `docker/docker-compose.override.yml` (gitignored) publishing `127.0.0.1:55432:5432`.
- **Tests:** the PostgreSQL-backed backend tests read `ORBIT_TEST_DB_URL`, `ORBIT_TEST_DB_USER`, `ORBIT_TEST_DB_PASSWORD` and skip when unset: `docker run -d --rm --name orbit-it-pg -e POSTGRES_PASSWORD=<pw> -e POSTGRES_USER=orbit -e POSTGRES_DB=orbit -p 127.0.0.1:55439:5432 postgres:16`. Set `ORBIT_TEST_DB_REQUIRED=true` to fail instead of skip.

### 3.10 Probes and Resource Limits

#### Backend Probes

| Probe | Path | Initial Delay | Period | Failure Threshold |
|---|---|---|---|---|
| Startup | `/orbit/api/status` | 30 s | 10 s | 9 (max 120 s) |
| Liveness | `/orbit/api/status` | 90 s | 30 s | 3 |
| Readiness | `/orbit/api/status` | 60 s | 15 s | 3 |

#### Frontend Probes

| Probe | Path | Initial Delay | Period | Failure Threshold |
|---|---|---|---|---|
| Liveness | `/health` | 15 s | 30 s | 3 |
| Readiness | `/health` | 5 s | 10 s | 3 |

#### Resource Requests / Limits (defaults)

| Component | CPU Request | CPU Limit | Memory Request | Memory Limit |
|---|---|---|---|---|
| Backend | 1000m | 2000m | 1 Gi | 2 Gi |
| Frontend | 100m | 500m | 128 Mi | 256 Mi |

### 3.11 Ingress (Istio VirtualService)

The chart uses an Istio VirtualService instead of a standard Kubernetes Ingress. All external traffic enters through the `istio-system/istio-gw` gateway and is routed to the frontend Service. Nginx inside the frontend pod handles API/SSE/WebSocket proxying to the backend.

The VirtualService sets a 900-second global timeout to accommodate long-running LLM calls and SSE streams.

```yaml
ingress:
  enabled: true
  gateway: istio-system/istio-gw
  host: orbit.example.com   # Set per environment in your values file
```

### 3.12 Post-Deploy Checklist

After `helm upgrade --install`, verify the following:

```bash
# 1. All pods are Running and Ready
kubectl -n orbit get pods

# 2. Backend seeded agents.yml correctly
kubectl -n orbit exec deploy/orbit-backend -- cat /config/agents.yml | head -10

# 3. Backend health
kubectl -n orbit port-forward svc/orbit-backend 38080:38080 &
curl http://localhost:38080/orbit/api/status

# 4. Telemetry (Prometheus scrape)
# Grafana → Explore → Prometheus → http_server_requests_seconds_count{service="orbit-agent"}

# 5. Telemetry (Tempo traces)
# Grafana → Explore → Tempo → {resource.service.name="orbit-agent"}

# 6. Frontend accessible at the configured host
open http://orbit.example.com
```

### 3.13 Updating the Application (Kubernetes)

```bash
# 1. Build and push new images (see section 3.5)
# 2. Update image tags in your values file (backend.image.tag and frontend.image.tag)
# 3. Deploy
helm upgrade orbit ./helm/orbit \
  --namespace orbit \
  -f my-values.yaml

# 4. Watch rollout
kubectl -n orbit rollout status deployment/orbit-backend
kubectl -n orbit rollout status deployment/orbit-frontend
```

---

## 4. Configuration Reference

### 4.1 Application Properties (`application.yml`)

The bundled [`application.yml`](../backend-java/src/main/resources/application.yml) provides defaults. All values can be overridden via environment variables.

Key settings:

```yaml
server:
  port: 38080
  servlet:
    context-path: /orbit

monitoring:
  poll-interval-seconds: 15      # How often to poll Prometheus/Loki/Tempo
  max-entries-per-source: 200    # Max entries kept per monitoring source

  prometheus:
    enabled: true
    timeout-seconds: 10
    default-query: '{__name__=~"up|litellm_proxy_total_requests_metric_total|..."}'

  loki:
    enabled: true
    timeout-seconds: 10
    default-query: '{service_name=~".+"}'
    max-lines: 100

  tempo:
    enabled: true
    timeout-seconds: 10
    max-traces: 50

llm:
  api:
    timeout: 300000              # 5 minutes
    max-retries: 3
    retry-delay-ms: 2000
```

---

## 5. Agent Flow Configuration

### 5.1 Configuration File Location

The agent flow configuration is in `agents.yml`. ORBIT searches for it in this order:

| Priority | Path | Use Case |
|---|---|---|
| 1 (highest) | `/config/agents.yml` | Docker volume mount / Kubernetes PVC |
| 2 | `./config/agents.yml` | Local development |
| 3 | Built-in defaults | No file found |

### 5.2 Docker Volume Mount

The [`docker/docker-compose.yml`](../docker/docker-compose.yml) mounts the config file:

```yaml
volumes:
  - ../backend-java/config/agents.yml:/config/agents.yml:ro
```

Edit `backend-java/config/agents.yml` to modify agent flows without rebuilding.

### 5.3 Kubernetes Seed (Helm)

In Kubernetes the chart bundles `helm/orbit/config/agents.yml` into a ConfigMap (`agents-seed`). An init container copies this file to the PVC at `/config/agents.yml` on every pod start, so the git version is always authoritative after a deployment.

### 5.4 Flow Configuration Structure

```yaml
agents:
  enabled: true   # Master switch

  flow-groups:
    - name: "MY-GROUP"
      description: "Human-readable description"
      color: "#22d3ee"

  flows:
    - name: "my-flow"                    # Unique identifier
      description: "Human-readable desc"
      enabled: true
      group: "MY-GROUP"
      flow-type: LLM                     # LLM | REGEX | CONDITION | JS | LLM_LOG_JS | JUDGING
      source: LOKI                       # LOKI | PROMETHEUS | TEMPO | LLM_LOG

      # LogQL query to fetch logs (LOKI source)
      log-query: '{service_name=~".+"}'

      # Analysis window size (minutes)
      window-minutes: 2

      # How often to run (seconds). Should be >= window-minutes * 60
      interval-seconds: 180

      # Max log lines per cycle
      max-lines: 200

      # LLM prompt template (LLM flows only)
      # Placeholders: {from}, {to}, {logs}, {metrics}, {traces}
      prompt: |
        You are an expert SRE analyzing logs from {from} to {to}.
        ...
        LOG ENTRIES:
        {logs}

    - name: "my-regex-flow"
      flow-type: REGEX
      source: LOKI
      log-query: '{service_name=~".+"}'
      window-minutes: 2
      interval-seconds: 180
      max-lines: 500

      regex-patterns:
        - name: "error-keyword"
          pattern: "\\b(ERROR|error)\\b"
          severity: high
          description: "Log line contains ERROR keyword"

    - name: "my-condition-flow"
      flow-type: CONDITION
      source: PROMETHEUS
      prometheus-target: app   # "app" or "infra"
      promql-query: '{__name__=~"metric_name"}'
      interval-seconds: 60
      window-minutes: 1
      conditions:
        - name: "threshold-check"
          metric: "metric_name"
          operator: ">"          # >, >=, <, <=, ==, !=
          threshold: 100.0
          severity: high
          description: "Metric exceeds threshold"
      condition-logic: AND       # AND | OR
```

### 5.5 Flow Types Reference

| Flow Type | Source | Description |
|---|---|---|
| `LLM` | LOKI / PROMETHEUS / TEMPO | Sends fetched data to LLM for AI analysis |
| `REGEX` | LOKI | Applies regex patterns to log lines without LLM |
| `CONDITION` | PROMETHEUS | Evaluates metric thresholds with AND/OR logic |
| `JS` | TEMPO | Runs a JavaScript script against each span |
| `LLM_LOG_JS` | LLM_LOG | Runs a JavaScript script against LLM log DB rows |
| `JUDGING` | LLM_LOG | Re-sends original requests to a judging model for comparison |

### 5.6 Runtime Configuration Changes

You can modify agent flows **without restarting** the application:

**Via the UI** (recommended):
1. Navigate to `/agents/manage`
2. Edit, create, or delete flows
3. Click Save – flows reload automatically

**Via REST API**:
```bash
# Get current config
curl http://localhost:38080/orbit/api/agents/config

# Apply new config
curl -X PUT http://localhost:38080/orbit/api/agents/config \
  -H "Content-Type: text/plain" \
  --data-binary @config/agents.yml

# Import a file
curl -X POST http://localhost:38080/orbit/api/agents/config/import \
  -F "file=@config/agents.yml"
```

---

## 6. Local Development

### 6.1 Backend (Spring Boot)

```bash
cd backend-java

# Run with Gradle (uses application.yml defaults)
./gradlew bootRun

# Backend available at: http://localhost:38080/orbit
```

**Local config file**: place `agents.yml` at `backend-java/config/agents.yml`.

### 6.2 Frontend (Angular Dev Server)

```bash
cd frontend

# Install dependencies
npm install --legacy-peer-deps

# Start dev server with proxy to backend
npm start

# Frontend available at: http://localhost:4200
```

The dev server uses [`proxy.conf.json`](../frontend/proxy.conf.json) to proxy `/api/` requests to `http://localhost:38080/orbit/api/`.

### 6.3 Development Workflow

1. Start the backend: `cd backend-java && ./gradlew bootRun`
2. Start the frontend: `cd frontend && npm start`
3. Open http://localhost:4200
4. Edit `backend-java/config/agents.yml` and reload via the UI or API
5. Backend changes require restart; frontend changes hot-reload automatically

---

## 7. Nginx Configuration

In Docker the Nginx config is provided by [`docker/nginx.conf`](../docker/nginx.conf). In Kubernetes it is rendered as a ConfigMap from the `orbit.nginxConfig` template in [`helm/orbit/templates/frontend.yaml`](../helm/orbit/templates/frontend.yaml) — the backend service name is templated to match the in-cluster Service name.

### Key Settings

| Setting | Value | Purpose |
|---|---|---|
| `listen` | `38081` | Frontend port |
| `client_max_body_size` | `50M` | Allows large YAML file uploads |
| `keepalive_timeout` | `65` | Connection keep-alive |
| `gzip` | enabled | Compress JSON, JS, CSS |
| Security headers | `X-Frame-Options`, `X-Content-Type-Options`, `X-XSS-Protection` | Browser security |

### Location Blocks

#### SSE Streams (monitoring, agents, incident-search)
```nginx
location ~ ^/api/(monitoring|agents|incident-search) {
    proxy_pass http://backend:38080/orbit$request_uri;
    proxy_buffering off;       # Critical for SSE
    proxy_cache off;
    proxy_read_timeout 600s;   # 10 min – LLM/incident-search can be slow
    add_header X-Accel-Buffering "no";
}
```

#### REST API
```nginx
location /api/ {
    proxy_pass http://backend:38080/orbit/api/;
    proxy_connect_timeout 300s;  # 5 minutes for LLM calls
    proxy_read_timeout 300s;
}
```

#### WebSocket
```nginx
location /ws/ {
    proxy_pass http://backend:38080/orbit/ws/;
    proxy_set_header Upgrade $http_upgrade;
    proxy_set_header Connection "upgrade";
    proxy_read_timeout 3600s;
}
```

#### Swagger UI
```nginx
location ~ ^/(swagger-ui|v3/api-docs) {
    proxy_pass http://backend:38080/orbit$request_uri;
}
```

#### Angular SPA Routing
```nginx
location / {
    try_files $uri $uri/ /index.html;
}
```

#### Static Asset Caching
```nginx
location ~* \.(js|css|png|jpg|jpeg|gif|ico|svg|woff|woff2|ttf|eot)$ {
    expires 1y;
    add_header Cache-Control "public, immutable";
}
```

#### Health Check
```nginx
location /health {
    return 200 "healthy\n";
}
```

---

## 8. Health Checks

### 8.1 Backend Health Check

**Endpoint**: `GET /orbit/api/status`

**Response**:
```json
{
  "application": "orbit-backend",
  "version": "1.0.0",
  "status": "UP",
  "timestamp": "2026-05-14T11:00:00Z",
  "llm": {
    "activeModel": "Gemma4-31b",
    "models": [
      { "name": "Gemma4-31b", "status": "UP" },
      { "name": "qwen3.6-35b-a3b", "status": "PENDING" }
    ]
  }
}
```

### 8.2 Frontend Health Check

**Endpoint**: `GET /health`

**Response**: `200 OK` with body `healthy`

### 8.3 Monitoring Source Status

**Endpoint**: `GET /api/monitoring/status`

**Response**:
```json
{
  "prometheus": { "enabled": true, "url": "https://prometheus.example.com" },
  "loki": { "enabled": true, "url": "https://loki.example.com" },
  "tempo": { "enabled": true, "grafanaUrl": "https://grafana.example.com" },
  "pollIntervalSeconds": 15
}
```

### 8.4 Agent Status

**Endpoint**: `GET /api/agents/status`

**Response**:
```json
{
  "enabled": true,
  "flowCount": 3,
  "flows": ["loki-app-logs", "loki-error-focus", "regex-error-scanner"],
  "totalExecutions": 42,
  "configFile": "/config/agents.yml"
}
```

---

## 9. Operational Runbook

### 9.1 Updating Agent Flows (No Restart Required)

```bash
# 1. Edit the config file
nano backend-java/config/agents.yml   # Docker
# or: nano helm/orbit/config/agents.yml  # Kubernetes (then helm upgrade)

# 2. Apply via API (Docker/local – no restart needed)
curl -X PUT http://localhost:38080/orbit/api/agents/config \
  -H "Content-Type: text/plain" \
  --data-binary @backend-java/config/agents.yml

# 3. Verify
curl http://localhost:38080/orbit/api/agents/status
```

Or use the UI at `/agents/manage`.

### 9.2 Switching the Active LLM Model

```bash
# List available models
curl http://localhost:38080/orbit/api/llm/models

# Switch active model
curl -X POST http://localhost:38080/orbit/api/llm/active-model \
  -H "Content-Type: application/json" \
  -d '{"model": "qwen3.6-35b-a3b"}'
```

Or use the model switcher on the home page.

### 9.3 Restarting Services

**Docker:**
```bash
# Restart backend only
docker compose -f docker/docker-compose.yml restart backend

# Full rebuild and restart
./docker/build-and-run.sh
```

**Kubernetes:**
```bash
# Restart backend pod (triggers init container to re-seed agents.yml)
kubectl -n orbit rollout restart deployment/orbit-backend

# Restart frontend pod
kubectl -n orbit rollout restart deployment/orbit-frontend
```

### 9.4 Updating the Application

**Docker:**
```bash
git pull
./docker/build-and-run.sh
```

**Kubernetes:**
```bash
# Build and push new images (update tags in your values file)
helm upgrade orbit ./helm/orbit --namespace orbit -f my-values.yaml
kubectl -n orbit rollout status deployment/orbit-backend
kubectl -n orbit rollout status deployment/orbit-frontend
```

### 9.5 Viewing Agent Execution History

```bash
# All recent executions
curl http://localhost:38080/orbit/api/agents/executions | jq .

# Executions for a specific flow
curl http://localhost:38080/orbit/api/agents/executions/loki-app-logs | jq .

# Environment health summary
curl http://localhost:38080/orbit/api/agents/environment-summary | jq .
```

### 9.6 Exporting Agent Configuration

```bash
# Download current agents.yml
curl http://localhost:38080/orbit/api/agents/config > agents-backup.yml
```

---

## 10. Troubleshooting

### 10.1 Backend Won't Start

**Symptom**: Container exits immediately or health check fails.

**Docker:**
```bash
docker compose -f docker/docker-compose.yml logs backend
```

**Kubernetes:**
```bash
kubectl -n orbit describe pod -l app.kubernetes.io/component=backend
kubectl -n orbit logs -l app.kubernetes.io/component=backend --previous
```

**Common causes**:
- JAR not built: run `cd backend-java && ./gradlew bootJar`
- Port 38080 already in use (Docker): change `BACKEND_PORT` in `.env`
- Invalid `agents.yml`: check YAML syntax
- PVC not bound (Kubernetes): check `kubectl -n orbit get pvc`
- SealedSecret not decrypted: check the sealed-secrets controller logs

### 10.2 Frontend Shows "Connecting…" for All Sources

**Symptom**: All monitoring panels show "Connecting…" indefinitely.

**Check**:
1. Backend is running: `curl http://localhost:38080/orbit/api/status`
2. Nginx proxy config: `docker exec orbit-frontend nginx -t` (Docker) or `kubectl -n orbit exec deploy/orbit-frontend -- nginx -t` (Kubernetes)
3. Network connectivity: `docker exec orbit-frontend curl http://backend:38080/orbit/api/status`

### 10.3 Agent Flows Not Running

**Symptom**: No executions appear in the Agents page.

```bash
# Check agent status
curl http://localhost:38080/orbit/api/agents/status

# Check if agents.yml is loaded
curl http://localhost:38080/orbit/api/agents/config

# Docker: check backend logs for flow errors
docker compose -f docker/docker-compose.yml logs backend | grep -i "agent\|flow"

# Kubernetes: check backend logs
kubectl -n orbit logs deploy/orbit-backend | grep -i "agent\|flow"
```

**Common causes**:
- `agents.enabled: false` in `agents.yml`
- All flows have `enabled: false`
- Loki URL not configured or unreachable
- LLM API not reachable
- Kubernetes: init container failed to seed `agents.yml` (check init container logs)

### 10.4 LLM Calls Failing

**Symptom**: Agent executions show `ERROR` status with LLM error messages.

```bash
# Check LLM model status
curl http://localhost:38080/orbit/api/llm/models

# Test LLM directly
curl -X POST http://localhost:38080/orbit/api/llm/prompt/sync \
  -H "Content-Type: application/json" \
  -d '{"prompt": "Say hello"}'
```

**Common causes**:
- `LLM_API_URL` not set or wrong
- `LLM_API_KEY` invalid (check SealedSecret in Kubernetes)
- LLM service unreachable (Docker: check `extra_hosts`; Kubernetes: check network policies)
- Timeout too short (increase `LLM_API_TIMEOUT` / `llmApiTimeout`)

### 10.5 Loki Connection Errors

**Symptom**: Monitoring panels show no Loki data; agent flows show `NO_LOGS`.

```bash
# Check monitoring status
curl http://localhost:38080/orbit/api/monitoring/status

# Test Loki from container (Docker)
docker exec orbit-backend curl -v \
  -u "$LOKI_USERNAME:$LOKI_PASSWORD" \
  "$LOKI_URL/loki/api/v1/labels"

# Test Loki from pod (Kubernetes)
kubectl -n orbit exec deploy/orbit-backend -- \
  curl -v https://loki.example.com/loki/api/v1/labels
```

**Common causes**:
- `LOKI_URL` not set or wrong
- Missing credentials (`LOKI_USERNAME`, `LOKI_PASSWORD`)
- Private CA certificate not trusted (set `ORBIT_TLS_CA_CERT_PATH`, or put the `*.crt` into `docker/certs/` and rebuild the image). The same applies to OpenSearch
- Loki unreachable from container/pod network

### 10.6 SSE Connections Dropping

**Symptom**: Monitoring panels disconnect and reconnect frequently.

**Fix**: Ensure the SSE location block in Nginx has:
```nginx
proxy_buffering off;
proxy_read_timeout 600s;
add_header X-Accel-Buffering "no";
```

In Kubernetes, also verify the Istio VirtualService timeout is set to ≥ 900s.

### 10.7 Context Window Exceeded Errors

**Symptom**: Agent executions show `ERROR` with "ContextWindowExceededError".

This is expected behavior – the adaptive window sizing reduces automatically. To prevent it:
- Reduce `max-lines` in the flow config (e.g., from 200 to 50)
- Reduce `window-minutes`
- Use a more specific `log-query`
- Switch to a model with a larger context window

### 10.8 Kubernetes: PVC Not Bound

**Symptom**: Backend pod stays in `Pending` state; `kubectl describe pod` shows a PVC binding issue.

```bash
kubectl -n orbit get pvc
kubectl -n orbit describe pvc orbit-config
```

**Fix**: Ensure the StorageClass specified in `persistence.storageClass` exists:
```bash
kubectl get storageclass
```

For a single-node test cluster, set `storageClass: local-path` in your values file.

### 10.9 Kubernetes: Init Container Fails

**Symptom**: Backend pod never reaches `Running`; init container `seed-agents-config` fails.

```bash
kubectl -n orbit logs <pod-name> -c seed-agents-config
```

**Common causes**:
- `agents-seed` ConfigMap is empty (agents.yml not included in the Helm chart)
- PVC not mounted correctly

### 10.10 Disk Space Issues (Docker)

```bash
# Check Docker disk usage
docker system df

# Clean up unused images and containers
docker system prune -a

# Remove only stopped containers
docker container prune
```

### 10.11 Checking Logs

**Docker:**
```bash
# All services
docker compose -f docker/docker-compose.yml logs -f

# Backend only (last 100 lines)
docker compose -f docker/docker-compose.yml logs --tail=100 backend

# Frontend/Nginx only
docker compose -f docker/docker-compose.yml logs --tail=100 frontend
```

**Kubernetes:**
```bash
# Backend
kubectl -n orbit logs -f deploy/orbit-backend

# Frontend (Nginx)
kubectl -n orbit logs -f deploy/orbit-frontend

# Previous container (after crash)
kubectl -n orbit logs deploy/orbit-backend --previous
```

---

## Appendix: Default Ports

| Service | Port | Protocol |
|---|---|---|
| Frontend (Nginx) | 38081 | HTTP |
| Backend (Spring Boot) | 38080 | HTTP |

In Docker, both ports are configurable via `FRONTEND_PORT` and `BACKEND_PORT` in `docker/.env`.
In Kubernetes, ports are fixed at the ClusterIP Service level; external access is through the Istio VirtualService on standard HTTP/HTTPS.
