import { Injectable } from '@angular/core';
import { HttpClient } from '@angular/common/http';
import { Observable, BehaviorSubject, EMPTY, of, throwError, timer } from 'rxjs';
import { exhaustMap, finalize, map, retry, switchMap, takeWhile, tap } from 'rxjs/operators';

/** State of a background LLM test job returned by GET /manage/llm-test-jobs/{jobId}. */
interface LlmTestJobStatus<T> {
  jobId: string;
  status: 'RUNNING' | 'DONE' | 'FAILED' | 'CANCELLED';
  result?: T;
  error?: string;
}

export interface LogExclusionDto {
  /** Matching mode: 'equals' (exact) or 'contains' (substring). */
  match: 'equals' | 'contains';
  /** The literal string to test against the log line message. */
  pattern: string;
  /** Optional human-readable reason / ticket reference. Shown in UI tooltip. */
  reason?: string;
}

export interface RegexPatternDto {
  name: string;
  pattern: string;
  severity: string;
  description: string;
}

export interface MetricConditionDto {
  name: string;
  /** Prometheus metric name, e.g. litellm_proxy_failed_requests_metric_total */
  metric: string;
  /** Comparison operator: >, >=, <, <=, ==, != */
  operator: string;
  threshold: number;
  /** Optional label filters – all must match (AND within a single condition) */
  labelFilter?: Record<string, string>;
  severity: string;
  description: string;
}

export interface FlowGroupDto {
  name: string;
  description?: string;
  /** Optional hex color for the group badge, e.g. "#a78bfa" */
  color?: string;
}

export interface AgentFlowDto {
  name: string;
  description: string;
  /**
   * Optional hex color for this flow (from the shared agent palette).
   * Null means the backend will auto-assign a free color on the next save.
   */
  color?: string | null;
  enabled: boolean;
  /** Flow type: 'LLM', 'REGEX', or 'CONDITION' */
  flowType: string;
  /** Data source: 'LOKI', 'PROMETHEUS', 'TEMPO', 'OPENSEARCH' or 'LLM_LOG' */
  source: string;
  /**
   * Optional group name this flow belongs to.
   * Must match the name of a group defined in agents.flow-groups.
   * Null or blank means the flow is ungrouped.
   */
  group?: string | null;
  /** LogQL query (used when source == 'LOKI') */
  logQuery: string;
  /** PromQL query (used when source == 'PROMETHEUS') */
  promqlQuery?: string;
  /**
   * Which Prometheus instance to query when source == 'PROMETHEUS'.
   * 'app'   – application Prometheus (prometheus-app).
   * 'infra' – infrastructure Prometheus (prometheus-infra).
   * Defaults to 'app'.
   */
  prometheusTarget?: 'app' | 'infra';
  /**
   * TraceQL query for Tempo trace search (used when source == 'TEMPO').
   * Passed as the {@code q=} parameter to the Tempo search API.
   * Leave blank to fetch all traces within the time window.
   * Example: {@code {resource.service.name="sydafa-generator"}}
   */
  tempoQuery?: string;
  /**
   * OpenSearch Query DSL fragment as a JSON object string (used when source == 'OPENSEARCH').
   * Example: {@code {"match_all":{}}}
   */
  opensearchQuery?: string;
  /** OpenSearch index pattern (used when source == 'OPENSEARCH'). Blank = backend default index. */
  opensearchIndex?: string;
  /**
   * Optional comma-separated list of dot-path glob patterns to filter the raw Tempo trace JSON
   * before sending to the LLM (used when source == 'TEMPO').
   * Leave blank to send the full trace JSON.
   * Example: 'batches.**.name, batches.**.attributes'
   */
  tempoJsonFilter?: string;
  /**
   * Controls which spans are sent to the LLM for TEMPO-sourced flows.
   * 'ALL_SPANS' (default) – every span fetched in the window is sent.
   * 'RANDOM_SPANS' – a random sample of tempoRandomSpanCount spans is sent.
   */
  tempoSpanMode?: string;
  /**
   * Number of spans to randomly sample when tempoSpanMode == 'RANDOM_SPANS'.
   * Ignored when tempoSpanMode is 'ALL_SPANS'. Defaults to 10.
   */
  tempoRandomSpanCount?: number;
  windowMinutes: number;
  intervalSeconds: number;
  maxLines: number;
  judgmentLimit?: number;
  /** LLM prompt template (used only when flowType == 'LLM') */
  prompt: string;
  /**
   * Optional LLM model override for this flow (used only when flowType == 'LLM').
   * When set, this model is used instead of the global active/primary model.
   * Null or blank means "use global active model".
   */
  llmModel?: string | null;
  /**
   * Optional verifier model for JUDGING flow type.
   * Primary model used to produce a reference response for verification.
   */
  verifierModel?: string | null;
  /**
   * Optional judgment model for JUDGING flow type.
   * Secondary model used to judge/compare the verifier response against the original.
   */
  judgmentModel?: string | null;
  /**
   * Prompt template sent to the verifier model (JUDGING flow type).
   * Placeholder: {request} – original messages JSON.
   */
  verifierPrompt?: string | null;
  /**
   * Prompt template sent during the judgment step (JUDGING flow type).
   * Placeholders: {request}, {originalResponse}, {verifierResponse}, {caseIndex}.
   */
  judgmentPrompt?: string | null;
  /**
   * Judgment mode for JUDGING flows: 'LLM' (default) or 'JS'.
   * 'LLM' uses the judgment model + prompt; 'JS' uses a deterministic JS script.
   */
  judgmentMode?: string | null;
  /**
   * JavaScript script used when judgmentMode == 'JS' (JUDGING flow type).
   * Injected variables: origModelOutput (string), verifierModelOutput (string).
   * Must return { similarity_percentage, judgment, summary, findings }.
   */
  judgmentScript?: string | null;
  /**
   * JavaScript script for deterministic analysis (used only when flowType == 'JS' or 'LLM_LOG_JS').
   * For JS: receives `context` variable with filtered Tempo/Loki/Prometheus JSON.
   * For LLM_LOG_JS: receives `request` and `response` variables (parsed JSON payloads).
   * Must return an object with status, summary, and findings fields.
   */
  jsScript?: string;
  /**
   * SQL WHERE clause fragment for LLM_LOG_JS flows (used only when flowType == 'LLM_LOG_JS').
   * Appended with AND to the base query against orbit_llm_logs.
   * Example: "model = 'gemma'" or "model LIKE 'gemma%'"
   * Leave blank to fetch all recent records.
   */
  sqlQuery?: string;
  /** How many days back to search orbit_llm_logs. Defaults to 7. */
  sqlLookbackDays?: number;
  /**
   * Log-line exclusion rules for LOKI-sourced flows.
   * Lines matching any rule are silently dropped before analysis.
   * Only applies when source == 'LOKI'.
   */
  logExclusions?: LogExclusionDto[];
  /** Regex patterns (used only when flowType == 'REGEX') */
  regexPatterns: RegexPatternDto[];
  /** Metric threshold conditions (used only when flowType == 'CONDITION') */
  conditions?: MetricConditionDto[];
  /** Logic to combine conditions: 'AND' or 'OR' (used only when flowType == 'CONDITION') */
  conditionLogic?: string;
  /**
   * Minimum minutes between consecutive Loki pushes for CONDITION flows when the
   * alert fingerprint has not changed (same fault still active).
   * 0 = suppression disabled. Default: 15.
   */
  conditionAlertCooldownMinutes?: number;
  /**
   * Loki log level written when ANOMALIES_FOUND: 'debug', 'info', 'warn', 'error', 'critical'.
   * Defaults to 'warn' when not set.
   */
  lokiSeverity?: string;
  /**
   * Custom message written to the Loki log body when ANOMALIES_FOUND.
   * When null or blank the default auto-generated message is used:
   * "Anomalies found in {SOURCE} analysis for flow '{name}'".
   */
  lokiMessage?: string | null;
  /**
   * When true and the LLM returns a JSON array (per-span evaluation from TEMPO flows),
   * one separate Loki log entry is pushed per span result instead of a single aggregated entry.
   * Only effective for TEMPO-sourced LLM flows. Defaults to false.
   */
  lokiEntryPerSpan?: boolean;
}

export interface JsonFilterTestResult {
  /** Span ID used for the test (preferred, span-level). */
  spanId?: string;
  /** Trace ID used for the test (legacy, full OTel trace). */
  traceId?: string;
  jsonFilter: string;
  filteredJson: string;
  originalSizeBytes: number;
  filteredSizeBytes: number;
  filterActive: boolean;
  reductionPercent: number;
}

export interface ImportPreviewResult {
  success: boolean;
  yaml: string;
  flowCount: number;
  flows: AgentFlowDto[];
  filename: string;
  message?: string;
}

export interface ImportApplyResult {
  success: boolean;
  message: string;
  flowCount?: number;
  configFile?: string;
  importedFrom?: string;
}

@Injectable({ providedIn: 'root' })
export class AgentManagementService {
  private readonly base = '/api/agents/manage/flows';
  private readonly groupsBase = '/api/agents/manage/groups';
  private readonly configBase = '/api/agents/config';

  /**
   * Emits (increments) whenever any flow configuration change occurs:
   * create, update, delete, or YAML import/apply.
   * Other components (e.g. HomeComponent) subscribe to this to refresh
   * the exclusions panel without polling.
   */
  private readonly _configChanged$ = new BehaviorSubject<number>(0);
  readonly configChanged$ = this._configChanged$.asObservable();

  /** Signal that a configuration change has occurred. */
  notifyConfigChanged(): void {
    this._configChanged$.next(this._configChanged$.value + 1);
  }

  constructor(private readonly http: HttpClient) {}

  // ── Group CRUD ──────────────────────────────────────────────────────────────

  listGroups(): Observable<FlowGroupDto[]> {
    return this.http.get<FlowGroupDto[]>(this.groupsBase);
  }

  createGroup(dto: FlowGroupDto): Observable<FlowGroupDto> {
    return this.http.post<FlowGroupDto>(this.groupsBase, dto);
  }

  updateGroup(name: string, dto: FlowGroupDto): Observable<FlowGroupDto> {
    return this.http.put<FlowGroupDto>(`${this.groupsBase}/${encodeURIComponent(name)}`, dto);
  }

  deleteGroup(name: string): Observable<{ deleted: string }> {
    return this.http.delete<{ deleted: string }>(`${this.groupsBase}/${encodeURIComponent(name)}`);
  }

  // ── Flow CRUD ───────────────────────────────────────────────────────────────

  listFlows(): Observable<AgentFlowDto[]> {
    return this.http.get<AgentFlowDto[]>(this.base);
  }

  getFlow(name: string): Observable<AgentFlowDto> {
    return this.http.get<AgentFlowDto>(`${this.base}/${encodeURIComponent(name)}`);
  }

  createFlow(dto: AgentFlowDto): Observable<AgentFlowDto> {
    return this.http.post<AgentFlowDto>(this.base, dto).pipe(
      tap(() => this.notifyConfigChanged())
    );
  }

  updateFlow(name: string, dto: AgentFlowDto): Observable<AgentFlowDto> {
    return this.http.put<AgentFlowDto>(`${this.base}/${encodeURIComponent(name)}`, dto).pipe(
      tap(() => this.notifyConfigChanged())
    );
  }

  deleteFlow(name: string): Observable<{ deleted: string }> {
    return this.http.delete<{ deleted: string }>(`${this.base}/${encodeURIComponent(name)}`).pipe(
      tap(() => this.notifyConfigChanged())
    );
  }

  // ── Single-flow YAML editor ─────────────────────────────────────────────────

  /**
   * Fetch the scoped YAML for a single flow.
   * Returns a minimal agents.yml-shaped document that contains only the one flow,
   * ready to display in the per-flow YAML editor.
   */
  getFlowYaml(name: string): Observable<string> {
    return this.http.get(`${this.base}/${encodeURIComponent(name)}/yaml`, {
      responseType: 'text',
    });
  }

  /**
   * Save an edited scoped YAML back for a single flow.
   * The flow name inside the YAML must match `name` (renames are rejected by the backend).
   */
  saveFlowYaml(name: string, yaml: string): Observable<ImportApplyResult> {
    return this.http.put<ImportApplyResult>(
      `${this.base}/${encodeURIComponent(name)}/yaml`,
      yaml,
      { headers: { 'Content-Type': 'text/plain' } },
    ).pipe(
      tap(() => this.notifyConfigChanged())
    );
  }

  /**
   * Preview a YAML file without applying it.
   * Returns the list of flows that would be loaded.
   */
  previewYamlFile(file: File): Observable<ImportPreviewResult> {
    const formData = new FormData();
    formData.append('file', file);
    return this.http.post<{ success: boolean; message: string; data: ImportPreviewResult }>(
      `${this.configBase}/preview`,
      formData,
    ).pipe(map((res) => res.data));
  }

  /**
   * Import and apply a YAML configuration file from disk.
   * Replaces the current configuration and reloads all flows.
   */
  importYamlFile(file: File): Observable<ImportApplyResult> {
    const formData = new FormData();
    formData.append('file', file);
    return this.http.post<ImportApplyResult>(`${this.configBase}/import`, formData).pipe(
      tap(() => this.notifyConfigChanged())
    );
  }

  /**
   * Apply a raw YAML string (used after preview confirmation).
   */
  applyYamlString(yaml: string): Observable<ImportApplyResult> {
    return this.http.put<ImportApplyResult>(`${this.configBase}`, yaml, {
      headers: { 'Content-Type': 'text/plain' },
    }).pipe(
      tap(() => this.notifyConfigChanged())
    );
  }

  /**
   * Export the current agents.yml configuration as a plain-text string.
   */
  exportYaml(): Observable<string> {
    return this.http.get(`${this.configBase}`, {
      responseType: 'text',
    });
  }

  /**
   * Export a subset of flows (by name) as a YAML string.
   * Pass an empty array to export all flows.
   */
  exportSelectedFlows(names: string[]): Observable<string> {
    if (names.length > 0) {
      return this.http.get(`${this.configBase}/export`, {
        responseType: 'text',
        params: { names },
      });
    }
    return this.http.get(`${this.configBase}/export`, {
      responseType: 'text',
    });
  }

  /**
   * Apply a raw YAML string with a specific import mode.
   * mode: 'REWRITE' | 'DUPLICATE' | 'CLEAR_FIRST'
   */
  applyYamlStringWithMode(yaml: string, mode: 'REWRITE' | 'DUPLICATE' | 'CLEAR_FIRST'): Observable<ImportApplyResult> {
    return this.http.put<ImportApplyResult>(`${this.configBase}`, yaml, {
      headers: { 'Content-Type': 'text/plain' },
      params: { mode },
    });
  }

  /**
   * Test a JSON path filter against a real Tempo span.
   * Fetches the trace by traceId, extracts the specific span by spanId (hex),
   * applies the filter, and returns the filtered JSON and size reduction stats.
   * Both traceId and spanId are visible in Grafana Explore → Tempo → Table Format = Spans.
   */
  testJsonFilter(traceId: string, spanId: string, jsonFilter: string): Observable<JsonFilterTestResult> {
    return this.http.post<JsonFilterTestResult>('/api/agents/manage/tempo/test-json-filter', {
      traceId,
      spanId,
      jsonFilter,
    });
  }

  /**
   * Test a JavaScript analysis script against a user-provided JSON input.
   * The script receives a `context` variable with the parsed JSON and must return
   * an object with status, summary, and findings fields.
   */
  testJsScript(script: string, inputJson: string): Observable<JsTestResult> {
    return this.http.post<JsTestResult>('/api/agents/manage/js/test', {
      script,
      inputJson,
    });
  }

  /**
   * Fetch a single sample row from orbit_llm_logs matching a SQL WHERE clause.
   * Returns requestJson, responseJson (pretty-printed), model and requestId.
   */
  fetchLlmLogSample(sqlWhereClause: string, lookbackDays: number): Observable<LlmLogSampleResult> {
    return this.http.post<LlmLogSampleResult>('/api/agents/manage/llm-log/fetch-sample', {
      sqlWhereClause,
      lookbackDays: String(lookbackDays),
    });
  }

  /**
   * Test a LLM_LOG_JS script against provided request and response JSON payloads.
   * The script receives `request` and `response` variables (parsed JSON payloads).
   */
  testLlmLogJsScript(script: string, requestJson: string, responseJson: string): Observable<JsTestResult> {
    return this.http.post<JsTestResult>('/api/agents/manage/js/test-llm-log', {
      script,
      requestJson,
      responseJson,
    });
  }

  /**
   * Test a JUDGING judgment JS script against plain-string model outputs.
   * The script receives `origModelOutput` and `verifierModelOutput` string variables.
   * Returns similarity_percentage, judgment, summary, findings.
   */
  testJudgmentJsScript(script: string, origModelOutput: string, verifierModelOutput: string): Observable<ComparisonJsTestResult> {
    return this.http.post<ComparisonJsTestResult>('/api/agents/manage/js/test-judgment', {
      script,
      origModelOutput,
      verifierModelOutput,
    });
  }

  /**
   * Run a single LLM judgment call with a prompt template and two plain-string responses.
   * Used by the "LLM Judgement Test" button in the LLM Judgment test panel.
   * The backend resolves placeholders {request}, {originalResponse}, {verifierResponse}, {caseIndex}
   * and calls the judgment model (falling back to verifierModel → global active model).
   *
   * @param judgmentPrompt    raw judgment prompt template (placeholders not yet substituted)
   * @param judgmentModel     model for the judgment step; null = use verifier model
   * @param verifierModel     fallback model when judgmentModel is blank/null
   * @param originalResponse  original model response text
   * @param verifierResponse  verifier model response text
   * @param rawRequest        raw request_payload JSON string; messages[] will be extracted
   */
  runLlmJudgementTest(
    judgmentPrompt: string,
    judgmentModel: string | null,
    verifierModel: string | null,
    originalResponse: string,
    verifierResponse: string,
    rawRequest: string,
  ): Observable<LlmJudgementTestResult> {
    return this.runAsyncLlmTest<LlmJudgementTestResult>(
      '/api/agents/manage/judgment/run-single/async',
      { judgmentPrompt, judgmentModel, verifierModel, originalResponse, verifierResponse, rawRequest },
    );
  }

  /**
   * Run a single verifier LLM call with a fully-resolved prompt and optional model override.
   * Used by the "Verifier Test" button in the JS Judgment test panel to auto-fill
   * the verifierModelOutput textarea without running a full agent flow execution.
   *
   * @param verifierPrompt fully-resolved prompt string (placeholders already substituted)
   * @param verifierModel  model name to use; null = global active model
   */
  runSingleVerifier(
    verifierPrompt: string,
    verifierModel: string | null,
  ): Observable<{ verifierModelOutput: string; modelUsed: string }> {
    return this.runAsyncLlmTest<{ verifierModelOutput: string; modelUsed: string }>(
      '/api/agents/manage/verifier/run-single/async',
      { verifierPrompt, verifierModel },
    );
  }

  /**
   * Runs a long LLM call as a background job: POST starts it and returns a job id at once,
   * then the job is polled until it finishes. No HTTP request stays open for long, so proxy
   * idle timeouts (504 after ~60 s) do not apply. Emits the result once and completes.
   * Unsubscribing before the job finished cancels it on the server.
   */
  private runAsyncLlmTest<T>(startUrl: string, body: object): Observable<T> {
    const jobsUrl = '/api/agents/manage/llm-test-jobs';
    return this.http.post<{ jobId: string }>(startUrl, body).pipe(
      switchMap(({ jobId }) => {
        let settled = false;
        return timer(1000, 2000).pipe(
          exhaustMap(() => this.http.get<LlmTestJobStatus<T>>(`${jobsUrl}/${encodeURIComponent(jobId)}`).pipe(
            // tolerate brief network / gateway blips while polling (not an unknown job: 404)
            retry({
              count: 3,
              delay: (err) => err?.status === 404 ? throwError(() => err) : timer(2000),
            }),
          )),
          takeWhile((job) => job.status === 'RUNNING', true),
          tap((job) => { if (job.status !== 'RUNNING') settled = true; }),
          switchMap((job): Observable<T> => {
            if (job.status === 'RUNNING') return EMPTY;
            if (job.status === 'DONE') return of(job.result as T);
            return throwError(() => new Error(
              job.status === 'CANCELLED' ? 'Cancelled' : (job.error ?? 'LLM call failed')));
          }),
          finalize(() => {
            if (!settled) {
              // cancelled / timed out in the UI: stop the server-side call as well
              this.http.delete(`${jobsUrl}/${encodeURIComponent(jobId)}`).subscribe({ error: () => {} });
            }
          }),
        );
      }),
    );
  }

  /**
   * Trigger an immediate (out-of-schedule) execution of the named flow.
   * Returns immediately; the execution runs asynchronously and results appear via SSE.
   */
  executeNow(flowName: string): Observable<{ triggered: boolean; flowName: string; message: string }> {
    return this.http.post<{ triggered: boolean; flowName: string; message: string }>(
      `/api/agents/execute/${encodeURIComponent(flowName)}`,
      null
    );
  }

  /**
   * Run a live Tempo query and return the first matching traceId + spanId.
   * Used by the "Find first span" helper in the JSON filter tester.
   *
   * @param traceqlQuery optional TraceQL filter; null/blank = all traces
   * @param fromIso      optional ISO-8601 start time; null = 1 hour ago
   * @param toIso        optional ISO-8601 end time; null = now
   */
  findFirstTempoSpan(
    traceqlQuery: string | null,
    fromIso: string | null,
    toIso: string | null,
  ): Observable<{ traceId: string; spanId: string }> {
    return this.http.post<{ traceId: string; spanId: string }>(
      '/api/agents/manage/tempo/find-first-span',
      { traceqlQuery, fromIso, toIso },
    );
  }
}

export interface JsTestResult {
  status?: string;
  summary?: string;
  findings?: Array<{ severity: string; description: string; evidence: string }>;
  rawOutput?: string;
  error?: string;
}

export interface LlmLogSampleResult {
  requestId?: string;
  model?: string;
  requestJson: string;
  responseJson: string;
  executedSql?: string;
  error?: string;
  message?: string;
}

export interface ComparisonJsTestResult {
  similarity_percentage?: number;
  judgment?: string;
  summary?: string;
  findings?: Array<{ severity: string; description: string; evidence: string }>;
  rawOutput?: string;
  error?: string;
}

export interface LlmJudgementTestResult {
  similarity_percentage?: number;
  judgment?: string;
  reason?: string;
  rawOutput?: string;
  modelUsed?: string;
  error?: string;
}
