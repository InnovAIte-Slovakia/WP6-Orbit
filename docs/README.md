# ORBIT Documentation

**ORBIT** is an AI-powered observability platform that combines real-time monitoring of Prometheus metrics, Loki logs, Tempo traces, and OpenSearch with autonomous LLM-driven analysis agents (LLM, REGEX, CONDITION, JavaScript, and JUDGING flow types). It also integrates with a PostgreSQL LLM log database for historical LLM call analysis.

## Documentation Index

| Document | Audience | Description |
|---|---|---|
| [User Manual](user-manual.md) | End users | Step-by-step guide with screenshots for every UI screen |
| [Feature Documentation](features.md) | Developers / Power users | Comprehensive guide to all features, UI pages, and API endpoints |
| [Architecture Documentation](architecture.md) | Developers | System design, component responsibilities, data flows, and technology stack |
| [Deployment Documentation](deployment.md) | DevOps / Operators | Build process, local Docker deployment, Kubernetes/Helm deployment, configuration reference, and operational runbook |
| Agent Flows Configuration (published with the GNOTHEIA configuration repository) | Product / QA / SRE / Developers | Business purpose and technical reference for every flow in `backend-java/config/agents.yml` |

## Quick Links

### For Users
- [Getting Started](user-manual.md#1-getting-started)
- [Home Page – System Status & LLM Models](user-manual.md#3-home-page--system-status--llm-models)
- [Environment Pulse (Service Health Grid)](user-manual.md#6-home-page--environment-pulse-service-health-grid)
- [Agent Flows – Execution Dashboard](user-manual.md#8-agent-flows--execution-dashboard)
- [Manage Agent Flows](user-manual.md#15-manage-agent-flows--flow-list)
- [Import/Export YAML](user-manual.md#24-manage-agent-flows--import-yaml)
- [Query Builders (Loki, Prometheus, Tempo, OpenSearch)](user-manual.md#31-loki-query-builder)
- [Monitoring Settings (Poll Intervals)](user-manual.md#34-monitoring-settings)
- [Access Tokens](user-manual.md#35-access-tokens)
- [Status Badge Reference](user-manual.md#36-quick-reference-status-badges)

### For Operators
- [Local Deployment (Docker)](deployment.md#2-local-deployment-docker)
- [Kubernetes Deployment (Helm)](deployment.md#3-kubernetes-deployment-helm)
- [Configuration Reference](deployment.md#4-configuration-reference)
- [Agent Flow Configuration](deployment.md#5-agent-flow-configuration)
- [Local Development](deployment.md#6-local-development)
- [Health Checks](deployment.md#8-health-checks)
- [Operational Runbook](deployment.md#9-operational-runbook)
- [Troubleshooting](deployment.md#10-troubleshooting)

### For Developers
- [System Overview](architecture.md#1-system-overview)
- [Backend Architecture](architecture.md#3-backend-architecture)
- [Agent Flow Engine & Flow Types](architecture.md#32-agentflowservice--core-engine)
- [Frontend Architecture](architecture.md#4-frontend-architecture)
- [Data Flow Diagrams](architecture.md#5-data-flow-diagrams)
- [Key Design Patterns](architecture.md#6-key-design-patterns)
- [Environment Variables Reference](architecture.md#73-environment-variables)
- [Technology Stack](architecture.md#9-technology-stack)
- [API Reference](features.md#api-reference-summary)
