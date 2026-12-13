import {
  Component,
  OnInit,
  ChangeDetectionStrategy,
  ChangeDetectorRef,
  ViewEncapsulation,
} from '@angular/core';
import { CommonModule } from '@angular/common';
import { FormsModule, ReactiveFormsModule, FormBuilder, FormGroup, FormArray, Validators } from '@angular/forms';
import { ActivatedRoute, Router, RouterLink } from '@angular/router';
import { HttpClient } from '@angular/common/http';
import { MatIconModule } from '@angular/material/icon';
import { MatButtonModule } from '@angular/material/button';
import { MatFormFieldModule } from '@angular/material/form-field';
import { MatInputModule } from '@angular/material/input';
import { MatSelectModule } from '@angular/material/select';
import { MatSlideToggleModule } from '@angular/material/slide-toggle';
import { MatTooltipModule } from '@angular/material/tooltip';
import { MatProgressSpinnerModule } from '@angular/material/progress-spinner';
import { MatSnackBar, MatSnackBarModule } from '@angular/material/snack-bar';
import { MatDividerModule } from '@angular/material/divider';
import { MatTabsModule } from '@angular/material/tabs';
import { MatRadioModule } from '@angular/material/radio';
import { AgentManagementService, AgentFlowDto, FlowGroupDto, RegexPatternDto, MetricConditionDto, LogExclusionDto, JsonFilterTestResult, JsTestResult, LlmLogSampleResult, ComparisonJsTestResult, LlmJudgementTestResult, ImportApplyResult } from '../../services/agent-management.service';
import { MonacoEditorComponent } from './monaco-editor.component';
import { YamlHighlightService } from '../../services/yaml-highlight.service';
import { SafeHtml } from '@angular/platform-browser';
import { Subject } from 'rxjs';
import { takeUntil, timeout } from 'rxjs/operators';

export type FlowSource = 'LOKI' | 'PROMETHEUS' | 'TEMPO' | 'OPENSEARCH' | 'LLM_LOG';
export type FlowTypeName = 'LLM' | 'JUDGING' | 'REGEX' | 'CONDITION' | 'JS' | 'LLM_LOG_JS';

/**
 * Single source of truth for which data sources each flow type supports.
 * The first entry is the default source used when the current one is not allowed.
 */
export const FLOW_TYPE_SOURCES: Record<FlowTypeName, readonly FlowSource[]> = {
  LLM:        ['LOKI', 'PROMETHEUS', 'TEMPO', 'OPENSEARCH'],
  JS:         ['LOKI', 'PROMETHEUS', 'TEMPO', 'OPENSEARCH'],
  REGEX:      ['LOKI'],
  CONDITION:  ['PROMETHEUS'],
  JUDGING:    ['LLM_LOG'],
  LLM_LOG_JS: ['LLM_LOG'],
};

@Component({
  selector: 'app-agent-edit',
  standalone: true,
  changeDetection: ChangeDetectionStrategy.OnPush,
  encapsulation: ViewEncapsulation.None,
  imports: [
    CommonModule,
    FormsModule,
    ReactiveFormsModule,
    RouterLink,
    MatIconModule,
    MatButtonModule,
    MatFormFieldModule,
    MatInputModule,
    MatSelectModule,
    MatSlideToggleModule,
    MatTooltipModule,
    MatProgressSpinnerModule,
    MatSnackBarModule,
    MatDividerModule,
    MatTabsModule,
    MatRadioModule,
    MonacoEditorComponent,
  ],
  templateUrl: './agent-edit.component.html',
  styleUrls: ['./agent-edit.component.scss'],
})
export class AgentEditComponent implements OnInit {
  form!: FormGroup;
  isNew = false;
  originalName = '';
  copyFromName = '';
  prefillLogQuery = '';
  prefillPromqlQuery = '';
  prefillTraceqlQuery = '';
  prefillOpensearchQuery = '';
  prefillOpensearchIndex = '';
  /** Index patterns suggested in the OpenSearch index datalist. */
  opensearchIndices: string[] = [];
  prefillSource = '';
  prefillMetricName = '';
  loading = false;
  saving = false;
  loadError = '';
  saveError = '';

  // ── JSON filter tester state ──────────────────────────────────────────────
  jsonFilterTestTraceId = '';   // traceId (hex, from Grafana)
  jsonFilterTestSpanId  = '';   // spanId  (hex, from Grafana Table Format = Spans)
  jsonFilterTesting = false;
  jsonFilterTestResult: JsonFilterTestResult | null = null;
  jsonFilterTestError = '';
  showFilteredJson = false;

  // ── "Find first span" helper state ───────────────────────────────────────
  /** Whether the live-query span finder is running */
  findingFirstSpan = false;
  /** Error from the find-first-span call */
  findFirstSpanError = '';
  /** Quick-range shortcuts (same pattern as incident-search) */
  readonly findSpanShortcuts: { label: string; hours: number }[] = [
    { label: 'last 1h',  hours: 1   },
    { label: 'last 3h',  hours: 3   },
    { label: 'last 6h',  hours: 6   },
    { label: 'last 12h', hours: 12  },
    { label: 'last 24h', hours: 24  },
    { label: 'last 48h', hours: 48  },
    { label: 'last 7d',  hours: 168 },
  ];
  /** Currently active shortcut label ('custom' when custom dates are used) */
  findSpanActiveShortcut = 'last 1h';
  /** ISO-8601 from/to strings sent to the backend */
  findSpanFromIso = '';
  findSpanToIso   = '';
  /** Local datetime-local input values (for the custom date pickers) */
  findSpanFromLocal = '';
  findSpanToLocal   = '';

  // ── JS script editor state ────────────────────────────────────────────────
  /** Current value of the JS script (bound to Monaco editor) */
  jsScriptValue = '';
  /** Input JSON for the JS test panel (used by JS and LLM_LOG_JS) */
  jsTestInputJson = '';
  /** Whether the JS test is running */
  jsTesting = false;
  /** Result of the JS test */
  jsTestResult: JsTestResult | null = null;
  /** Error from the JS test */
  jsTestError = '';

  // ── LLM_LOG_JS script test state ─────────────────────────────────────────
  /** Input request JSON for the LLM_LOG_JS test panel */
  llmLogJsRequestJson = '';
  /** Input response JSON for the LLM_LOG_JS test panel */
  llmLogJsResponseJson = '';
  /** Whether the LLM_LOG_JS test is running */
  llmLogJsTesting = false;
  /** Result of the LLM_LOG_JS test */
  llmLogJsTestResult: JsTestResult | null = null;
  /** Error from the LLM_LOG_JS test */
  llmLogJsTestError = '';

  // ── Judgment JS script state (JUDGING flow, judgmentMode == 'JS') ────────────
  /** Current value of the judgment JS script (bound to Monaco editor) */
  comparisonScriptValue = '';
  /** Original model output text for judgment script testing */
  comparisonJsOrigOutput = '';
  /** Whether comparisonJsOrigOutput was auto-filled from the last TEST FILTER sample */
  comparisonJsOrigOutputAutoFilled = false;
  /** Judgment model output text for judgment script testing */
  comparisonJsJudgmentOutput = '';
  /** Whether comparisonJsJudgmentOutput was auto-filled from a Verifier Test call */
  comparisonJsJudgmentOutputAutoFilled = false;
  /** Whether the Verifier Test LLM call is in progress */
  verifierTestRunning = false;
  /** Error from the Verifier Test LLM call */
  verifierTestError = '';
  /** Subject used to cancel an in-flight Verifier Test call */
  private cancelVerifier$ = new Subject<void>();
  /** Elapsed seconds since the Verifier Test call started */
  verifierTestElapsed = 0;
  /** Model name used for the current/last Verifier Test call */
  verifierTestModel = '';
  /** setInterval handle for the elapsed-seconds ticker */
  private verifierTestTimer: ReturnType<typeof setInterval> | null = null;
  /** The resolved prompt (verifierPrompt + requestJson substituted) sent to the model */
  verifierTestPrompt = '';
  /** Whether the prompt preview overlay is visible */
  verifierPromptVisible = false;
  /** Whether the comparison JS test is running */
  comparisonJsTesting = false;
  /** Result of the comparison JS test */
  comparisonJsTestResult: ComparisonJsTestResult | null = null;
  /** Error from the comparison JS test */
  comparisonJsTestError = '';

  // ── LLM Judgment mode test state (JUDGING flow, judgmentMode == 'LLM') ──────
  /** Original model output text for LLM judgment testing */
  llmJudgementOrigOutput = '';
  /** Whether llmJudgementOrigOutput was auto-filled from the last Test Filter sample */
  llmJudgementOrigOutputAutoFilled = false;
  /** Verifier model output text for LLM judgment testing */
  llmJudgementVerifierOutput = '';
  /** Whether llmJudgementVerifierOutput was auto-filled from a Verifier Test call */
  llmJudgementVerifierOutputAutoFilled = false;
  /** Whether the LLM Judgement Test call is in progress */
  llmJudgementTestRunning = false;
  /** Error from the LLM Judgement Test call */
  llmJudgementTestError = '';
  /** Subject used to cancel an in-flight LLM Judgement Test call */
  private cancelLlmJudgement$ = new Subject<void>();
  /** Elapsed seconds since the LLM Judgement Test call started */
  llmJudgementTestElapsed = 0;
  /** Model name used for the current/last LLM Judgement Test call */
  llmJudgementTestModel = '';
  /** setInterval handle for the LLM Judgement Test elapsed-seconds ticker */
  private llmJudgementTestTimer: ReturnType<typeof setInterval> | null = null;
  /** The resolved judgment prompt sent to the model (for overlay display) */
  llmJudgementTestPrompt = '';
  /** Whether the judgment prompt preview overlay is visible */
  llmJudgementPromptVisible = false;
  /** Result of the LLM Judgement Test call */
  llmJudgementTestResult: LlmJudgementTestResult | null = null;

  // ── LLM_LOG_JS "Execute Query" sample fetch state ─────────────────────────
  /** Whether a sample fetch is in progress */
  llmLogSampleFetching = false;
  /** Error from the sample fetch */
  llmLogSampleError = '';
  /** Info line shown after a successful fetch (model + requestId) */
  llmLogSampleInfo = '';
  /** Full resolved SQL that was executed on the last Test Filter / Execute Query attempt */
  llmLogExecutedSql = '';
  /** Default JS script template */
  readonly defaultJsScript = [
    '// Deterministic JavaScript analysis of Tempo/Loki/Prometheus data.',
    '// The `context` variable contains the parsed JSON from the data source.',
    '// Return an object with: status, summary, findings[]',
    '//',
    '// status: "ok" | "anomalies_found"',
    '// summary: "brief one-line summary"',
    '// findings: [{ severity: "critical|high|medium|low", description: "...", evidence: "..." }]',
    '',
    'var findings = [];',
    '',
    '// Example: check if context is an array with items',
    'if (Array.isArray(context) && context.length === 0) {',
    '  return {',
    '    status: "ok",',
    '    summary: "No data to analyze",',
    '    findings: []',
    '  };',
    '}',
    '',
    '// TODO: Add your analysis logic here',
    '// Access data via the `context` variable',
    '',
    'if (findings.length > 0) {',
    '  return {',
    '    status: "anomalies_found",',
    '    summary: findings.length + " anomaly/anomalies detected",',
    '    findings: findings',
    '  };',
    '} else {',
    '  return {',
    '    status: "ok",',
    '    summary: "Analysis complete – no anomalies found",',
    '    findings: []',
    '  };',
    '}',
  ].join('\n');

  /** Default JS script template for LLM_LOG_JS flows */
  readonly defaultLlmLogJsScript = [
    '// LLM_LOG_JS script – evaluated once per fetched LLM log row.',
    '// Available variables:',
    '//   request  – parsed request_payload JSON  (e.g. request.messages[0].content)',
    '//   response – parsed response_payload JSON (e.g. response.choices[0].message.content)',
    '//   windowFrom, windowTo – analysis window ISO-8601 timestamps',
    '//',
    '// Return an object with: status, summary, findings[]',
    '//   status: "ok" | "anomalies_found"',
    '//   summary: "brief one-line summary"',
    '//   findings: [{ severity: "critical|high|medium|low", description: "...", evidence: "..." }]',
    '',
    'var findings = [];',
    '',
    '// Extract response text from the standard OpenAI-compatible response format',
    'var responseText = "";',
    'try {',
    '  responseText = response.choices[0].message.content || "";',
    '} catch (e) {',
    '  responseText = "";',
    '}',
    '',
    '// TODO: Add your evaluation logic here',
    '// Example: check for a specific keyword in the response',
    '// if (responseText.toLowerCase().indexOf("expected_keyword") < 0) {',
    '//   findings.push({',
    '//     severity: "medium",',
    '//     description: "Expected keyword not found in response",',
    '//     evidence: responseText.substring(0, 200)',
    '//   });',
    '// }',
    '',
    'if (findings.length > 0) {',
    '  return {',
    '    status: "anomalies_found",',
    '    summary: findings.length + " issue(s) detected in LLM response",',
    '    findings: findings',
    '  };',
    '} else {',
    '  return {',
    '    status: "ok",',
    '    summary: "LLM response evaluation passed",',
    '    findings: []',
    '  };',
    '}',
  ].join('\n');

  /** List of all configured LLM model names (fetched from /api/llm/models). */
  availableModels: string[] = [];
  /** The currently active global model (shown as hint in the selector). */
  globalActiveModel = '';

  /** List of all available flow groups (fetched from /api/agents/manage/groups). */
  availableGroups: FlowGroupDto[] = [];
  /** Whether the inline "create new group" form is visible. */
  showCreateGroupForm = false;
  /** New group name being created inline. */
  newGroupName = '';
  /** New group description being created inline. */
  newGroupDescription = '';
  /** New group color being created inline. */
  newGroupColor = '#a78bfa';
  /** Whether the inline group creation is saving. */
  creatingGroup = false;

  // ── Flow color picker ─────────────────────────────────────────────────────
  /** Current hex color selected for this flow. Kept in sync with form.controls['color']. */
  flowColorValue = '#dd2c2c';

  /**
   * 32-color agent palette — alternating vivid/pastel, evenly spaced around the hue wheel.
   * Must mirror the backend AgentConfigService.AGENT_PALETTE exactly.
   */
  readonly flowColorPresets: string[] = [
    '#dd2c2c', '#dfc6b9', '#dda22c', '#dfdfb9', '#a2dd2c', '#c6dfb9',
    '#2cdd2c', '#b9dfc6', '#2cdda2', '#b9dfdf', '#2ca2dd', '#b9c6df',
    '#2c2cdd', '#c6b9df', '#a22cdd', '#dfb9df', '#dd2ca2', '#dfb9c6',
    '#e0e02c', '#f2f296', '#68e02c', '#b4f296', '#2ce068', '#96f2b4',
    '#2ce0e0', '#96f2f2', '#2c68e0', '#96b4f2', '#682ce0', '#b496f2',
    '#e02ce0', '#f296f2',
  ];
  /** Error from inline group creation. */
  createGroupError = '';

  // ── Per-flow YAML editor state ────────────────────────────────────────────
  /** Whether the scoped YAML editor is open (replaces form tabs). */
  showYamlEditor = false;
  /** Raw YAML text being edited. */
  flowYamlContent = '';
  /** Original YAML as loaded from the backend (used to detect unsaved changes). */
  flowYamlOriginal = '';
  /** Syntax-highlighted HTML bound to the <pre> overlay layer. */
  flowHighlightedYaml: SafeHtml = '';
  /** True while the YAML is being fetched from the backend on editor open. */
  flowYamlLoading = false;
  /** True while the save PUT request is in flight. */
  flowYamlSaving = false;
  /** Inline error shown inside the editor panel on save failure. */
  flowYamlSaveError = '';

  // Prompt defaults stored as class properties.
  // Using array.join to avoid raw { } characters that confuse Angular's ICU parser
  // when the strings are defined at module level near an inline template.
  /** Default OpenSearch Query DSL fragment. */
  readonly defaultOpensearchQuery = '{"match_all":{}}';

  readonly defaultLokiPrompt = [
    'You are an expert SRE analyzing application logs.',
    'Analyze the following log entries from {from} to {to} and identify:',
    '1. Any errors, exceptions, or critical failures',
    '2. Unusual patterns or anomalies',
    '3. Performance degradation indicators',
    '4. Security-related events',
    '',
    'Respond ONLY in this exact JSON format (no markdown, no explanation outside JSON):',
    '{',
    '  "status": "ok",',
    '  "summary": "brief one-line summary",',
    '  "findings": []',
    '}',
    '',
    'If anomalies found, use:',
    '{',
    '  "status": "anomalies_found",',
    '  "summary": "brief one-line summary of the most critical issue",',
    '  "findings": [',
    '    {',
    '      "severity": "critical",',
    '      "description": "what was found",',
    '      "evidence": "relevant log snippet (max 200 chars)"',
    '    }',
    '  ]',
    '}',
    '',
    'Severity levels: critical, high, medium, low',
    '',
    'LOG ENTRIES ({from} to {to}):',
    '{logs}',
  ].join('\n');

  readonly defaultTempoPrompt = [
    'You are an expert SRE analyzing distributed traces from Tempo.',
    'Analyze the following trace data from {from} to {to} and identify:',
    '1. Slow or high-latency traces (duration > 1000ms)',
    '2. Failed or error traces',
    '3. Unusual patterns in service call chains',
    '4. Services with consistently high response times',
    '',
    'Respond ONLY in this exact JSON format (no markdown, no explanation outside JSON):',
    '{',
    '  "status": "ok",',
    '  "summary": "brief one-line summary",',
    '  "findings": []',
    '}',
    '',
    'If anomalies found, use:',
    '{',
    '  "status": "anomalies_found",',
    '  "summary": "brief one-line summary of the most critical issue",',
    '  "findings": [',
    '    {',
    '      "severity": "critical",',
    '      "description": "what was found",',
    '      "evidence": "traceId and duration or service name"',
    '    }',
    '  ]',
    '}',
    '',
    'Severity levels: critical, high, medium, low',
    '',
    'TRACES ({from} to {to}):',
    '{traces}',
  ].join('\n');

  readonly defaultPrometheusPrompt = [
    'You are an expert SRE analyzing Prometheus metrics.',
    'Analyze the following metric snapshot from {from} to {to} and identify:',
    '1. Unusually high error rates or failure counts',
    '2. Anomalous request volumes (too high or too low)',
    '3. Any metric combination that suggests a system problem',
    '',
    'Respond ONLY in this exact JSON format (no markdown, no explanation outside JSON):',
    '{',
    '  "status": "ok",',
    '  "summary": "brief one-line summary",',
    '  "findings": []',
    '}',
    '',
    'If anomalies found, use:',
    '{',
    '  "status": "anomalies_found",',
    '  "summary": "brief one-line summary of the most critical issue",',
    '  "findings": [',
    '    {',
    '      "severity": "critical",',
    '      "description": "what was found",',
    '      "evidence": "relevant metric value(s)"',
    '    }',
    '  ]',
    '}',
    '',
    'Severity levels: critical, high, medium, low',
    '',
     'PROMETHEUS METRICS (current snapshot):',
     '{metrics}',
   ].join('\n');

  readonly defaultLlmLogPrompt = [
    'You are an expert SRE evaluating LLM-generated outputs and comparisons.',
    'Analyze the following data from {from} to {to} and provide judgment on:',
    '1. Quality and accuracy of responses',
    '2. Consistency with expected patterns',
    '3. Any discrepancies or areas for improvement',
    '',
    'Respond ONLY in this exact JSON format (no markdown, no explanation outside JSON):',
    '{',
    '  "status": "ok",',
    '  "summary": "brief one-line summary",',
    '  "findings": []',
    '}',
    '',
    'If anomalies or issues found, use:',
    '{',
    '  "status": "anomalies_found",',
    '  "summary": "brief one-line summary of the most critical issue",',
    '  "findings": [',
    '    {',
    '      "severity": "critical",',
    '      "description": "what was found",',
    '      "evidence": "relevant data snippet (max 200 chars)"',
    '    }',
    '  ]',
    '}',
    '',
    'Severity levels: critical, high, medium, low',
    '',
    'DATA ({from} to {to}):',
    '{data}',
  ].join('\n');

  /** Default verifier prompt template (mirrors the Java default in AgentFlowProperties). */
  readonly defaultVerifierPrompt = [
    'You are a verifier LLM model. You will receive the original messages sent to an LLM. ' +
    'Respond to the last user message as if you were the LLM.',
    '',
    'Messages:',
    '{request}',
    '',
    'Provide your response:',
  ].join('\n');

  /** Default judgment prompt template (mirrors the Java default in AgentFlowProperties). */
  readonly defaultJudgmentPrompt = [
    'Compare original LLM response with verifier model response for this test case.',
    'Evaluate semantic similarity and equivalence.',
    'Return your judgment as JSON with this format:',
    '{',
    '  "similarity_percentage": 0-100,',
    '  "judgment": "OK" or "FAILURE",',
    '  "reason": "brief explanation"',
    '}',
    'Use similarity_percentage >= 95 to judge as "OK".',
    '---',
    '',
    '=== Test Case {caseIndex} ===',
    'Original request:',
    '{request}',
    '',
    'Original response (from log):',
    '{originalResponse}',
    '',
    'Verifier model response:',
    '{verifierResponse}',
    '',
    'Evaluate semantic similarity between responses.',
  ].join('\n');

  /** Default judgment JS script template. */
  readonly defaultJudgmentScript = [
    '// Available variables (plain strings):',
    '//   origModelOutput     — original response text from the LLM log',
    '//   verifierModelOutput — verifier model\'s response text',
    '//',
    '// Return an object with:',
    '//   similarity_percentage : number  0-100  (>= 95 is treated as OK)',
    '//   judgment              : "OK" | "FAILURE"',
    '//   summary               : string  (shown in results UI)',
    '//   findings              : Array   optional [{severity, description, evidence}]',
    '',
    'var orig = origModelOutput.trim().toLowerCase();',
    'var judged = verifierModelOutput.trim().toLowerCase();',
    '',
    'var similarity = (orig === judged) ? 100 : 0;',
    'var judgment = similarity >= 95 ? "OK" : "FAILURE";',
    '',
    'return {',
    '  similarity_percentage: similarity,',
    '  judgment: judgment,',
    '  summary: judgment === "OK"',
    '    ? "Outputs match exactly (case-insensitive)"',
    '    : "Outputs differ — similarity: " + similarity + "%",',
    '  findings: judgment === "FAILURE" ? [{',
    '    severity: "medium",',
    '    description: "Verifier model output differs from original",',
    '    evidence: "original length: " + origModelOutput.length + ", verifier length: " + verifierModelOutput.length',
    '  }] : []',
    '};',
  ].join('\n');

  get verifierPromptLength(): number {
    return this.form?.get('verifierPrompt')?.value?.length ?? 0;
  }

  get judgmentPromptLength(): number {
    return this.form?.get('judgmentPrompt')?.value?.length ?? 0;
  }

  get comparisonScriptLength(): number {
    return this.comparisonScriptValue?.length ?? 0;
  }

  /** Currently selected LLM model – exposed as getter for clean template binding. */
  get selectedLlmModel(): string {
    return this.form?.get('llmModel')?.value ?? '';
  }

  /** Prompt character count – exposed as getter to avoid complex expressions in template. */
  get promptLength(): number {
    return this.form?.get('prompt')?.value?.length ?? 0;
  }

  get selectedVerifierModel(): string {
    return this.form?.get('verifierModel')?.value ?? '';
  }

  get selectedJudgmentModel(): string {
    return this.form?.get('judgmentModel')?.value ?? '';
  }

  constructor(
    private readonly fb: FormBuilder,
    private readonly route: ActivatedRoute,
    private readonly router: Router,
    private readonly svc: AgentManagementService,
    private readonly http: HttpClient,
    private readonly snackBar: MatSnackBar,
    private readonly cdr: ChangeDetectorRef,
    private readonly yamlHighlight: YamlHighlightService,
  ) {}

  get logExclusionsArray(): FormArray {
    return this.form.get('logExclusions') as FormArray;
  }

  get regexPatternsArray(): FormArray {
    return this.form.get('regexPatterns') as FormArray;
  }

  get conditionsArray(): FormArray {
    return this.form.get('conditions') as FormArray;
  }

  backTo(): string {
    return this.route.snapshot.queryParamMap.get('from') ?? '/agents/manage';
  }

  private readPrefillParams(): void {
    this.prefillLogQuery     = this.route.snapshot.queryParamMap.get('logQuery')     ?? '';
    this.prefillPromqlQuery  = this.route.snapshot.queryParamMap.get('promqlQuery')  ?? '';
    this.prefillTraceqlQuery = this.route.snapshot.queryParamMap.get('traceqlQuery') ?? '';
    this.prefillOpensearchQuery = this.route.snapshot.queryParamMap.get('opensearchQuery') ?? '';
    this.prefillOpensearchIndex = this.route.snapshot.queryParamMap.get('opensearchIndex') ?? '';
    this.prefillSource       = this.route.snapshot.queryParamMap.get('source')       ?? '';
    this.prefillMetricName   = this.route.snapshot.queryParamMap.get('metricName')   ?? '';

    // Pre-fill a new exclusion rule when navigating from the "Exclude" button on Agent Flows screen
    const exclusionPattern = this.route.snapshot.queryParamMap.get('exclusionPattern') ?? '';
    const exclusionMatch   = (this.route.snapshot.queryParamMap.get('exclusionMatch') ?? 'contains') as 'contains' | 'equals';
    const scrollTo         = this.route.snapshot.queryParamMap.get('scrollTo') ?? '';
    if (exclusionPattern) {
      // Will be applied after the form and flow data are loaded — stored temporarily
      this._pendingExclusionPattern = exclusionPattern;
      this._pendingExclusionMatch   = exclusionMatch;
    }
    if (scrollTo === 'exclusions') {
      this._scrollToExclusions = true;
    }
  }

  /** Temporary storage for a pre-filled exclusion coming from the Agent Flows screen. */
  private _pendingExclusionPattern = '';
  private _pendingExclusionMatch: 'contains' | 'equals' = 'contains';
  private _scrollToExclusions = false;
  /** Index of the last exclusion row that was pre-filled (highlighted in the UI). */
  highlightExclusionIndex = -1;

  /**
   * Called after the flow form is fully populated.
   * If we arrived via the "Exclude" button on the Agent Flows screen, append
   * a new exclusion row pre-filled with the pattern extracted from the finding.
   */
  private applyPendingExclusion(): void {
    if (!this._pendingExclusionPattern) return;
    this.logExclusionsArray.push(this.buildExclusionGroup({
      match:   this._pendingExclusionMatch,
      pattern: this._pendingExclusionPattern,
      reason:  '',
    }));
    this.highlightExclusionIndex = this.logExclusionsArray.length - 1;
    this._pendingExclusionPattern = '';
    if (this._scrollToExclusions) {
      this._scrollToExclusions = false;
      setTimeout(() => {
        const el = document.querySelector('.exclusions-section');
        if (el) el.scrollIntoView({ behavior: 'smooth', block: 'start' });
        // Clear highlight after animation
        setTimeout(() => { this.highlightExclusionIndex = -1; this.cdr.markForCheck(); }, 2500);
      }, 150);
    }
    this.cdr.markForCheck();
  }

  private initNewFlow(copyFrom: string | null): void {
    this.isNew = true;
    if (copyFrom) {
      this.copyFromName = copyFrom;
      this.loadForCopy(copyFrom);
    } else {
      this.patchNewFlowDefaults();
    }
  }

  private patchNewFlowDefaults(): void {
    const isPrometheus = this.prefillSource === 'PROMETHEUS' || !!this.prefillPromqlQuery;
    const isTempo      = this.prefillSource === 'TEMPO'      || !!this.prefillTraceqlQuery;
    const isOpensearch = this.prefillSource === 'OPENSEARCH' || !!this.prefillOpensearchQuery;
    // Note: applyPendingExclusion() is called at the end of this method
    let source: FlowSource = 'LOKI';
    let defaultPrompt = this.defaultLokiPrompt;
    if (isPrometheus) {
      source = 'PROMETHEUS';
      defaultPrompt = this.defaultPrometheusPrompt;
    } else if (isTempo) {
      source = 'TEMPO';
      defaultPrompt = this.defaultTempoPrompt;
    } else if (isOpensearch) {
      source = 'OPENSEARCH';
      defaultPrompt = this.defaultLokiPrompt;
    }

    this.form.patchValue({
      source,
      flowType: 'LLM',
      logQuery:        this.prefillLogQuery     || '{service_name=~".+"}',
      promqlQuery:     this.prefillPromqlQuery  || '{__name__=~"litellm_proxy.*"}',
      prometheusTarget: 'app',
      tempoQuery:      this.prefillTraceqlQuery || '',
      opensearchQuery: this.prefillOpensearchQuery || this.defaultOpensearchQuery,
      opensearchIndex: this.prefillOpensearchIndex || '',
      judgmentLimit:   5,
      windowMinutes:   5,
      intervalSeconds: 300,
      maxLines:        200,
      enabled:         true,
      prompt:          defaultPrompt,
      llmModel:        null,
      lokiSeverity:    'warn',
      conditionLogic:  'AND',
      conditionAlertCooldownMinutes: 15,
    });

    if (isPrometheus && this.prefillMetricName) {
      this.conditionsArray.push(this.buildConditionGroup({
        name: '', metric: this.prefillMetricName, operator: '>',
        threshold: 0, severity: 'high', description: '',
      }));
    }
    this.applyPendingExclusion();
  }

  ngOnInit(): void {
    this.buildForm();
    this.loadAvailableModels();
    this.loadGroups();
    this.loadOpensearchIndices();
    this.applyFindSpanShortcut(this.findSpanShortcuts[0]);
    this.readPrefillParams();

    const name     = this.route.snapshot.paramMap.get('name');
    const copyFrom = this.route.snapshot.queryParamMap.get('copyFrom');

    if (name === 'new') {
      this.initNewFlow(copyFrom);
    } else if (name) {
      this.isNew = false;
      this.originalName = name;
      this.loadFlow(name);
    }
  }

  private loadAvailableModels(): void {
    this.http.get<{ models: string[]; activeModel: string }>('/api/llm/models').subscribe({
      next: (res) => {
        this.availableModels = res.models ?? [];
        this.globalActiveModel = res.activeModel ?? '';
        this.cdr.markForCheck();
      },
      error: () => {
        this.availableModels = [];
        this.cdr.markForCheck();
      },
    });
  }

  /** Load index-pattern suggestions for the OpenSearch index datalist (errors swallowed). */
  private loadOpensearchIndices(): void {
    this.http.get<string[]>('/api/monitoring/opensearch/indices').subscribe({
      next: (indices) => {
        this.opensearchIndices = Array.isArray(indices) ? indices : [];
        this.cdr.markForCheck();
      },
      error: () => {
        this.opensearchIndices = [];
        this.cdr.markForCheck();
      },
    });
  }

  loadGroups(): void {
    this.svc.listGroups().subscribe({
      next: (groups) => {
        this.availableGroups = groups ?? [];
        this.cdr.markForCheck();
      },
      error: () => {
        this.availableGroups = [];
        this.cdr.markForCheck();
      },
    });
  }

  openCreateGroupForm(): void {
    this.showCreateGroupForm = true;
    this.newGroupName = '';
    this.newGroupDescription = '';
    this.newGroupColor = '#a78bfa';
    this.createGroupError = '';
    this.cdr.markForCheck();
  }

  cancelCreateGroup(): void {
    this.showCreateGroupForm = false;
    this.createGroupError = '';
    this.cdr.markForCheck();
  }

  saveNewGroup(): void {
    if (!this.newGroupName?.trim()) {
      this.createGroupError = 'Group name is required';
      return;
    }
    this.creatingGroup = true;
    this.createGroupError = '';
    const dto: FlowGroupDto = {
      name: this.newGroupName.trim(),
      description: this.newGroupDescription?.trim() || undefined,
      color: this.newGroupColor?.trim() || undefined,
    };
    this.svc.createGroup(dto).subscribe({
      next: (created) => {
        this.availableGroups = [...this.availableGroups, created];
        this.form.patchValue({ group: created.name });
        this.showCreateGroupForm = false;
        this.creatingGroup = false;
        this.snackBar.open(`Group "${created.name}" created`, 'OK', { duration: 2500 });
        this.cdr.markForCheck();
      },
      error: (err) => {
        this.createGroupError = err?.error?.message ?? err?.message ?? 'Failed to create group';
        this.creatingGroup = false;
        this.cdr.markForCheck();
      },
    });
  }

  getGroupColor(groupName: string | null | undefined): string {
    if (!groupName) return '';
    const g = this.availableGroups.find(x => x.name === groupName);
    return g?.color || '';
  }

  private buildForm(): void {
    this.form = this.fb.group({
      name:                ['', [Validators.required, Validators.pattern(/^[a-zA-Z0-9][a-zA-Z0-9-]*[a-zA-Z0-9]$|^[a-zA-Z0-9]$/)]],
      description:         [''],
      color:               [null as string | null],
      enabled:             [true],
      group:               [null],
  flowType: ['LLM', Validators.required],
  source: ['LOKI', Validators.required],
      logQuery: ['{service_name=~".+"}'],
      promqlQuery: [''],
      prometheusTarget: ['app', Validators.required],
      tempoQuery: [''],
      opensearchQuery: [this.defaultOpensearchQuery],
      opensearchIndex: [''],
      tempoJsonFilter: [''],
      tempoSpanMode: ['ALL_SPANS', Validators.required],
      tempoRandomSpanCount: [10, [Validators.min(1)]],
      windowMinutes: [5, [Validators.required, Validators.min(1)]],
      intervalSeconds: [300, [Validators.required, Validators.min(10)]],
      maxLines: [200, [Validators.required, Validators.min(1)]],
      judgmentLimit: [5, [Validators.required, Validators.min(1)]],
      prompt: [''],
      llmModel: [null],
      verifierModel: [null],
      judgmentModel: [null],
      verifierPrompt: [''],
      judgmentPrompt: [''],
      judgmentMode: ['LLM'],
      judgmentScript: [''],
      jsScript: [''],
      sqlQuery: [''],
      sqlLookbackDays: [7, [Validators.min(1), Validators.max(365)]],
      lokiSeverity: ['warn', Validators.required],
      lokiMessage: [null],
      lokiEntryPerSpan: [false],
      logExclusions: this.fb.array([]),
      regexPatterns: this.fb.array([]),
      conditions: this.fb.array([]),
      conditionLogic: ['AND'],
      conditionAlertCooldownMinutes: [15, [Validators.min(0), Validators.max(1440)]],
    });
  }

  private buildExclusionGroup(ex?: LogExclusionDto): FormGroup {
    return this.fb.group({
      match:   [ex?.match   ?? 'contains', Validators.required],
      pattern: [ex?.pattern ?? '', Validators.required],
      reason:  [ex?.reason  ?? ''],
    });
  }

  private patchLogExclusions(exclusions: LogExclusionDto[] | null | undefined): void {
    this.resetFormArray(this.logExclusionsArray);
    for (const ex of (exclusions ?? [])) {
      this.logExclusionsArray.push(this.buildExclusionGroup(ex));
    }
  }

  addExclusion(): void {
    this.logExclusionsArray.push(this.buildExclusionGroup());
    this.cdr.markForCheck();
  }

  removeExclusion(index: number): void {
    this.logExclusionsArray.removeAt(index);
    this.cdr.markForCheck();
  }

  private buildPatternGroup(rp?: RegexPatternDto): FormGroup {
    return this.fb.group({
      name: [rp?.name ?? '', []],
      pattern: [rp?.pattern ?? '', Validators.required],
      severity: [rp?.severity ?? 'high', Validators.required],
      description: [rp?.description ?? ''],
    });
  }

  private buildConditionGroup(c?: MetricConditionDto): FormGroup {
    return this.fb.group({
      name: [c?.name ?? '', []],
      metric: [c?.metric ?? '', Validators.required],
      operator: [c?.operator ?? '>', Validators.required],
      threshold: [c?.threshold ?? 0, Validators.required],
      severity: [c?.severity ?? 'high', Validators.required],
      description: [c?.description ?? ''],
    });
  }

  private trimOrNull(value: string | null | undefined): string | null {
    const trimmed = value?.trim();
    return trimmed || null;
  }

  private patchFormFields(flow: AgentFlowDto): void {
    const jsScript = flow.jsScript ?? '';
    this.jsScriptValue = jsScript;
    this.comparisonScriptValue = flow.judgmentScript ?? '';
    // Auto-fill default script when loading a JUDGING flow with JS mode but no stored script
    if (flow.flowType === 'JUDGING' && (flow.judgmentMode ?? 'LLM') === 'JS' && !this.comparisonScriptValue.trim()) {
      this.comparisonScriptValue = this.defaultJudgmentScript;
    }
    // Sync local color state with the loaded flow's stored color
    if (flow.color) {
      this.flowColorValue = flow.color;
    }
    this.form.patchValue({
      name: flow.name,
      description: flow.description,
      color: flow.color ?? null,
      enabled: flow.enabled,
      group: flow.group ?? null,
      flowType: flow.flowType ?? 'LLM',
      source: flow.source ?? 'LOKI',
      logQuery: flow.logQuery ?? '{service_name=~".+"}',
      promqlQuery: flow.promqlQuery ?? '',
      prometheusTarget: flow.prometheusTarget ?? 'app',
      tempoQuery: flow.tempoQuery ?? '',
      opensearchQuery: flow.opensearchQuery ?? this.defaultOpensearchQuery,
      opensearchIndex: flow.opensearchIndex ?? '',
      tempoJsonFilter: flow.tempoJsonFilter ?? '',
      tempoSpanMode: flow.tempoSpanMode ?? 'ALL_SPANS',
      tempoRandomSpanCount: flow.tempoRandomSpanCount ?? 10,
      windowMinutes: flow.windowMinutes,
      intervalSeconds: flow.intervalSeconds,
      maxLines: flow.maxLines,
      judgmentLimit: flow.judgmentLimit ?? 5,
      prompt: flow.prompt,
      llmModel: this.trimOrNull(flow.llmModel),
      verifierModel: this.trimOrNull(flow.verifierModel),
      judgmentModel: this.trimOrNull(flow.judgmentModel),
      verifierPrompt: this.trimOrNull(flow.verifierPrompt) ?? this.defaultVerifierPrompt,
      judgmentPrompt: this.trimOrNull(flow.judgmentPrompt) ?? this.defaultJudgmentPrompt,
      judgmentMode: flow.judgmentMode ?? 'LLM',
      judgmentScript: flow.judgmentScript ?? '',
      jsScript,
      sqlQuery: flow.sqlQuery ?? '',
      sqlLookbackDays: flow.sqlLookbackDays ?? 7,
      lokiSeverity: flow.lokiSeverity ?? 'warn',
      lokiMessage: this.trimOrNull(flow.lokiMessage),
      lokiEntryPerSpan: flow.lokiEntryPerSpan ?? false,
      conditionLogic: flow.conditionLogic ?? 'AND',
      conditionAlertCooldownMinutes: flow.conditionAlertCooldownMinutes ?? 15,
    });
  }

  private resetFormArray(array: FormArray): void {
    while (array.length > 0) {
      array.removeAt(0);
    }
  }

  private patchRegexPatterns(patterns: RegexPatternDto[] | null | undefined): void {
    this.resetFormArray(this.regexPatternsArray);
    for (const rp of (patterns ?? [])) {
      this.regexPatternsArray.push(this.buildPatternGroup(rp));
    }
  }

  private patchConditions(conditions: MetricConditionDto[] | null | undefined): void {
    this.resetFormArray(this.conditionsArray);
    for (const c of (conditions ?? [])) {
      this.conditionsArray.push(this.buildConditionGroup(c));
    }
  }

  private adjustFlowTypeForSource(source: string, currentFlowType: string): void {
    if (source === 'LLM_LOG') {
      if (currentFlowType !== 'JUDGING' && currentFlowType !== 'LLM_LOG_JS') {
        this.form.patchValue({ flowType: 'JUDGING' });
      }
      return;
    }
    if (currentFlowType === 'JUDGING' || currentFlowType === 'LLM_LOG_JS') {
      this.form.patchValue({ flowType: 'LLM' });
      return;
    }
    if (currentFlowType === 'JS') {
      return;
    }
    if (source === 'PROMETHEUS' && currentFlowType === 'REGEX') {
      this.form.patchValue({ flowType: 'CONDITION' });
    } else if ((source === 'LOKI' || source === 'TEMPO' || source === 'OPENSEARCH') && currentFlowType === 'CONDITION') {
      this.form.patchValue({ flowType: 'LLM' });
    } else if ((source === 'TEMPO' || source === 'OPENSEARCH') && currentFlowType === 'REGEX') {
      this.form.patchValue({ flowType: 'LLM' });
    }
  }

  private applyDefaultLlmPrompt(source: string): void {
    const current = this.form.get('prompt')?.value;
    const isDefault = !current
      || current === this.defaultLokiPrompt
      || current === this.defaultPrometheusPrompt
      || current === this.defaultTempoPrompt;

    if (!isDefault) return;

    if (source === 'PROMETHEUS') {
      this.form.patchValue({ prompt: this.defaultPrometheusPrompt });
    } else if (source === 'LOKI' || source === 'OPENSEARCH') {
      this.form.patchValue({ prompt: this.defaultLokiPrompt });
    } else if (source === 'TEMPO') {
      this.form.patchValue({ prompt: this.defaultTempoPrompt });
    }
  }

  private applyDefaultJudgingPromptIfBlank(): void {
    const current = this.form.get('prompt')?.value;
    if (!current
        || current === this.defaultLokiPrompt
        || current === this.defaultPrometheusPrompt
        || current === this.defaultTempoPrompt) {
      this.form.patchValue({ prompt: this.defaultLlmLogPrompt });
    }
  }

  private applyDefaultPromptForSource(source: string, flowType: string): void {
    if (flowType === 'LLM') {
      this.applyDefaultLlmPrompt(source);
    } else if (flowType === 'JUDGING' && source === 'LLM_LOG') {
      this.applyDefaultJudgingPromptIfBlank();
    } else if (flowType === 'LLM_LOG_JS' && source === 'LLM_LOG') {
      this.applyDefaultScript(this.defaultLlmLogJsScript);
    }
  }

  setPrometheusTarget(target: 'app' | 'infra'): void {
    this.form.patchValue({ prometheusTarget: target });
    this.cdr.markForCheck();
  }

  /** Sources allowed for the currently selected flow type. */
  get allowedSources(): readonly FlowSource[] {
    const flowType = this.form.get('flowType')?.value as FlowTypeName;
    return FLOW_TYPE_SOURCES[flowType] ?? FLOW_TYPE_SOURCES.LLM;
  }

  /** True when the current flow type allows the given source. */
  isSourceAllowed(source: FlowSource): boolean {
    return this.allowedSources.includes(source);
  }

  /** True when the flow type dictates a single, non-selectable source (JUDGING, LLM_LOG_JS). */
  get isSourceFixed(): boolean {
    return this.allowedSources.length === 1 && this.allowedSources[0] === 'LLM_LOG';
  }

  /** Short reason shown on a source card that the current flow type does not support. */
  sourceUnavailableReason(): string {
    const flowType = this.form.get('flowType')?.value;
    return `Not available for ${flowType}`;
  }

  /** Switch to the flow type's default source when the current one is not supported. */
  private ensureSourceForFlowType(type: FlowTypeName): void {
    const allowed = FLOW_TYPE_SOURCES[type];
    const current = this.form.get('source')?.value as FlowSource;
    if (!allowed.includes(current)) {
      this.setSource(allowed[0]);
    }
  }

  setSource(source: FlowSource): void {
    if (!this.isSourceAllowed(source)) {
      return;
    }
    const currentFlowType = this.form.get('flowType')?.value;
    this.form.patchValue({ source });
    // Reset prometheusTarget to 'app' when PROMETHEUS is selected (if not already set)
    if (source === 'PROMETHEUS' && !this.form.get('prometheusTarget')?.value) {
      this.form.patchValue({ prometheusTarget: 'app' });
    }
    this.adjustFlowTypeForSource(source, currentFlowType);

    const resultingFlowType = this.form.get('flowType')?.value;
    this.applyDefaultPromptForSource(source, resultingFlowType);

    this.cdr.markForCheck();
  }

  private applyDefaultScript(template: string): void {
    if (!this.jsScriptValue?.trim()) {
      this.jsScriptValue = template;
      this.form.patchValue({ jsScript: template });
    }
  }

  private initLlmFlowType(): void {
    if (this.form.get('prompt')?.value) return;
    const isPrometheus = this.form.get('source')?.value === 'PROMETHEUS';
    this.form.patchValue({
      prompt: isPrometheus ? this.defaultPrometheusPrompt : this.defaultLokiPrompt,
    });
  }

  private applyDefaultJudgmentScriptIfBlank(): void {
    if (!this.comparisonScriptValue?.trim()) {
      this.comparisonScriptValue = this.defaultJudgmentScript;
      this.form.patchValue({ judgmentScript: this.defaultJudgmentScript });
    }
  }

  onJudgmentModeChange(mode: string): void {
    if (mode === 'JS') {
      this.applyDefaultJudgmentScriptIfBlank();
    }
    this.cdr.markForCheck();
  }

  private initJudgingFlowType(): void {
    this.ensureSourceForFlowType('JUDGING');
    if (!this.form.get('verifierPrompt')?.value?.trim()) {
      this.form.patchValue({ verifierPrompt: this.defaultVerifierPrompt });
    }
    if (!this.form.get('judgmentPrompt')?.value?.trim()) {
      this.form.patchValue({ judgmentPrompt: this.defaultJudgmentPrompt });
    }
    this.applyDefaultJudgmentScriptIfBlank();
  }

  private initLlmLogJsFlowType(): void {
    this.ensureSourceForFlowType('LLM_LOG_JS');
    this.applyDefaultScript(this.defaultLlmLogJsScript);
  }

  private initJsFlowType(): void {
    this.applyDefaultScript(this.defaultJsScript);
  }

  setFlowType(type: FlowTypeName): void {
    this.form.patchValue({ flowType: type });
    // Flow type is chosen first and drives the source: normalize it before running type-specific init.
    this.ensureSourceForFlowType(type);
    if (type === 'LLM') {
      this.initLlmFlowType();
    } else if (type === 'JUDGING') {
      this.initJudgingFlowType();
    } else if (type === 'LLM_LOG_JS') {
      this.initLlmLogJsFlowType();
    } else if (type === 'JS') {
      this.initJsFlowType();
    }
    this.cdr.markForCheck();
  }

  setConditionLogic(logic: 'AND' | 'OR'): void {
    this.form.patchValue({ conditionLogic: logic });
    this.cdr.markForCheck();
  }

  addPattern(): void {
    this.regexPatternsArray.push(this.buildPatternGroup());
    this.cdr.markForCheck();
  }

  removePattern(index: number): void {
    this.regexPatternsArray.removeAt(index);
    this.cdr.markForCheck();
  }

  addCondition(): void {
    this.conditionsArray.push(this.buildConditionGroup());
    this.cdr.markForCheck();
  }

  removeCondition(index: number): void {
    this.conditionsArray.removeAt(index);
    this.cdr.markForCheck();
  }

  loadFlow(name: string): void {
    this.loading = true;
    this.svc.getFlow(name).subscribe({
      next: (flow) => {
        this.patchForm(flow);
        this.loading = false;
        this.cdr.markForCheck();
      },
      error: (err) => {
        this.loadError = err?.error?.message ?? err?.message ?? 'Failed to load flow';
        this.loading = false;
        this.cdr.markForCheck();
      },
    });
  }

  private loadForCopy(name: string): void {
    this.loading = true;
    this.svc.getFlow(name).subscribe({
      next: (flow) => {
        this.patchForm(flow);
        this.form.patchValue({ name: '' });
        this.loading = false;
        this.cdr.markForCheck();
      },
      error: (err) => {
        this.loadError = err?.error?.message ?? err?.message ?? 'Failed to load source flow';
        this.loading = false;
        this.cdr.markForCheck();
      },
    });
  }

  private patchForm(flow: AgentFlowDto): void {
    this.patchFormFields(flow);
    this.patchLogExclusions(flow.logExclusions);
    this.patchRegexPatterns(flow.regexPatterns);
    this.patchConditions(flow.conditions);
    this.applyPendingExclusion();
  }

  resetPrompt(): void {
    const source = this.form.get('source')?.value;
    const flowType = this.form.get('flowType')?.value;
    let prompt = this.defaultLokiPrompt;
    if (flowType === 'JUDGING' && source === 'LLM_LOG') prompt = this.defaultLlmLogPrompt;
    else if (source === 'PROMETHEUS') prompt = this.defaultPrometheusPrompt;
    else if (source === 'TEMPO') prompt = this.defaultTempoPrompt;
    this.form.patchValue({ prompt });
  }

  // ── "Find first span" helper ──────────────────────────────────────────────

  /** Apply a quick-range shortcut (e.g. "last 1h") to the find-span time range. */
  applyFindSpanShortcut(s: { label: string; hours: number }): void {
    this.findSpanActiveShortcut = s.label;
    const now  = new Date();
    const from = new Date(now.getTime() - s.hours * 3600 * 1000);
    this.findSpanFromIso   = from.toISOString();
    this.findSpanToIso     = '';   // blank = "now" on the backend
    this.findSpanFromLocal = '';
    this.findSpanToLocal   = '';
  }

  /** Called when the user edits the custom datetime-local inputs. */
  onFindSpanCustomDateChange(): void {
    this.findSpanActiveShortcut = 'custom';
    this.findSpanFromIso = this.findSpanFromLocal
        ? new Date(this.findSpanFromLocal).toISOString() : '';
    this.findSpanToIso   = this.findSpanToLocal
        ? new Date(this.findSpanToLocal).toISOString()   : '';
  }

  /**
   * Run a live Tempo query using the agent's current TraceQL query + the selected
   * time range, and auto-fill the Trace ID / Span ID fields with the first hit.
   */
  findFirstSpan(): void {
    this.findingFirstSpan  = true;
    this.findFirstSpanError = '';

    // Use the agent's configured TraceQL query as the search filter
    const traceqlQuery = (this.form.get('tempoQuery')?.value ?? '').trim() || null;

    // Ensure a default time range when nothing is selected
    if (!this.findSpanFromIso) {
      this.applyFindSpanShortcut(this.findSpanShortcuts[0]); // last 1h
    }

    this.svc.findFirstTempoSpan(
      traceqlQuery,
      this.findSpanFromIso  || null,
      this.findSpanToIso    || null,
    ).subscribe({
      next: (result) => {
        this.jsonFilterTestTraceId = result.traceId;
        this.jsonFilterTestSpanId  = result.spanId;
        this.findingFirstSpan      = false;
        this.cdr.markForCheck();
      },
      error: (err) => {
        this.findFirstSpanError = err?.error?.message ?? err?.message ?? 'No matching span found';
        this.findingFirstSpan   = false;
        this.cdr.markForCheck();
      },
    });
  }

  // ── JSON filter tester ────────────────────────────────────────────────────

  testJsonFilter(): void {
    const traceId = this.jsonFilterTestTraceId.trim();
    const spanId  = this.jsonFilterTestSpanId.trim();
    if (!traceId || !spanId) return;

    const jsonFilter = this.form.get('tempoJsonFilter')?.value ?? '';
    this.jsonFilterTesting = true;
    this.jsonFilterTestResult = null;
    this.jsonFilterTestError = '';

    this.svc.testJsonFilter(traceId, spanId, jsonFilter).subscribe({
      next: (result) => {
        this.jsonFilterTestResult = result;
        this.jsonFilterTesting = false;
        this.cdr.markForCheck();
      },
      error: (err) => {
        this.jsonFilterTestError = err?.error?.message ?? err?.message ?? 'Test failed';
        this.jsonFilterTesting = false;
        this.cdr.markForCheck();
      },
    });
  }

  copyJsonToClipboard(json: string): void {
    navigator.clipboard.writeText(json).then(() => {
      this.snackBar.open('JSON copied to clipboard', 'OK', { duration: 2000 });
    }).catch(() => {
      this.snackBar.open('Copy failed – select and copy manually', 'OK', { duration: 3000 });
    });
  }

  clearJsonFilterTest(): void {
    this.jsonFilterTestResult = null;
    this.jsonFilterTestError = '';
    this.jsonFilterTestTraceId = '';
    this.jsonFilterTestSpanId  = '';
    this.showFilteredJson = false;
    this.cdr.markForCheck();
  }

  save(): void {
    if (this.form.invalid) {
      this.form.markAllAsTouched();
      return;
    }

    this.saving = true;
    this.saveError = '';
    const raw = this.form.value;

    const llmModel = raw.llmModel?.trim() || null;

    const lokiMessage = raw.lokiMessage?.trim() || null;

    const dto: AgentFlowDto = {
      name: raw.name,
      description: raw.description,
      color: this.flowColorValue?.trim() || null,
      enabled: raw.enabled,
      group: raw.group?.trim() || null,
      flowType: raw.flowType,
      source: raw.source,
      logQuery: raw.logQuery ?? '',
      promqlQuery: raw.promqlQuery ?? '',
      prometheusTarget: raw.prometheusTarget ?? 'app',
      tempoQuery: raw.tempoQuery ?? '',
      opensearchQuery: raw.opensearchQuery ?? '',
      opensearchIndex: raw.opensearchIndex?.trim() ?? '',
      tempoJsonFilter: raw.tempoJsonFilter ?? '',
      tempoSpanMode: raw.tempoSpanMode ?? 'ALL_SPANS',
      tempoRandomSpanCount: raw.tempoRandomSpanCount ?? 10,
      windowMinutes: raw.windowMinutes,
      intervalSeconds: raw.intervalSeconds,
      maxLines: raw.maxLines,
      judgmentLimit: raw.judgmentLimit ?? 5,
      prompt: raw.prompt ?? '',
      llmModel,
      verifierModel: raw.verifierModel?.trim() || null,
      judgmentModel: raw.judgmentModel?.trim() || null,
      verifierPrompt: raw.verifierPrompt?.trim() || null,
      judgmentPrompt: raw.judgmentPrompt?.trim() || null,
      judgmentMode: raw.judgmentMode ?? 'LLM',
      judgmentScript: this.comparisonScriptValue?.trim() || null,
      jsScript: this.jsScriptValue ?? '',
      sqlQuery: raw.sqlQuery ?? '',
      sqlLookbackDays: Number(raw.sqlLookbackDays) > 0 ? Number(raw.sqlLookbackDays) : 7,
      lokiSeverity: raw.lokiSeverity ?? 'warn',
      lokiMessage,
      lokiEntryPerSpan: raw.lokiEntryPerSpan ?? false,
      logExclusions: (raw.logExclusions ?? []).filter((e: LogExclusionDto) => e.pattern?.trim()),
      regexPatterns: raw.regexPatterns ?? [],
      conditions: raw.conditions ?? [],
      conditionLogic: raw.conditionLogic ?? 'AND',
      conditionAlertCooldownMinutes: Number(raw.conditionAlertCooldownMinutes) >= 0
        ? Number(raw.conditionAlertCooldownMinutes) : 15,
    };

    const op = this.isNew
      ? this.svc.createFlow(dto)
      : this.svc.updateFlow(this.originalName, dto);

    op.subscribe({
      next: () => {
        this.saving = false;
        this.snackBar.open(
          this.isNew ? `Flow "${dto.name}" created` : `Flow "${dto.name}" saved`,
          'OK',
          { duration: 3000 },
        );
        this.router.navigate([this.backTo()]);
      },
      error: (err) => {
        this.saveError = err?.error?.message ?? err?.message ?? 'Save failed';
        this.saving = false;
        this.cdr.markForCheck();
      },
    });
  }

  // ── Per-flow YAML editor ──────────────────────────────────────────────────

  /**
   * Open the scoped YAML editor for the current flow.
   * Fetches the single-flow YAML from the backend and hides the form tabs.
   * Only available for existing flows (not new ones).
   */
  openYamlEditor(): void {
    if (this.isNew || !this.originalName) return;
    this.showYamlEditor = true;
    this.flowYamlLoading = true;
    this.flowYamlSaveError = '';
    this.cdr.markForCheck();

    this.svc.getFlowYaml(this.originalName).subscribe({
      next: (yaml) => {
        this.flowYamlContent  = yaml;
        this.flowYamlOriginal = yaml;
        this.flowHighlightedYaml = this.yamlHighlight.highlight(yaml);
        this.flowYamlLoading = false;
        this.cdr.markForCheck();
      },
      error: (err) => {
        this.flowYamlSaveError = err?.error?.message ?? err?.message ?? 'Failed to load YAML';
        this.flowYamlLoading = false;
        this.cdr.markForCheck();
      },
    });
  }

  /** Close the YAML editor and return to the form view without saving. */
  closeYamlEditor(): void {
    this.showYamlEditor   = false;
    this.flowYamlContent  = '';
    this.flowYamlOriginal = '';
    this.flowHighlightedYaml = '';
    this.flowYamlSaveError   = '';
    this.cdr.markForCheck();
  }

  /** Called on every keystroke in the YAML textarea to keep the highlight layer in sync. */
  onFlowYamlChange(): void {
    this.flowHighlightedYaml = this.yamlHighlight.highlight(this.flowYamlContent);
    this.cdr.markForCheck();
  }

  /** Sync the <pre> highlight layer scroll position with the textarea. */
  syncFlowYamlScroll(event: Event): void {
    const textarea = event.target as HTMLTextAreaElement;
    const pre = textarea.previousElementSibling as HTMLPreElement;
    if (pre) {
      pre.scrollTop  = textarea.scrollTop;
      pre.scrollLeft = textarea.scrollLeft;
    }
  }

  /**
   * Save the edited YAML via PUT /api/agents/manage/flows/{name}/yaml.
   * On success: reloads the form from the backend and closes the editor.
   * On error: displays an inline error message inside the editor panel.
   */
  saveFlowYaml(): void {
    if (this.flowYamlSaving) return;
    this.flowYamlSaving  = true;
    this.flowYamlSaveError = '';
    this.cdr.markForCheck();

    this.svc.saveFlowYaml(this.originalName, this.flowYamlContent).subscribe({
      next: () => {
        this.flowYamlSaving = false;
        this.snackBar.open(`Flow "${this.originalName}" saved`, 'OK', { duration: 3000 });
        // Reload the form with the updated data, then close the editor
        this.loadFlow(this.originalName);
        this.showYamlEditor   = false;
        this.flowYamlContent  = '';
        this.flowYamlOriginal = '';
        this.flowHighlightedYaml = '';
        this.cdr.markForCheck();
      },
      error: (err) => {
        this.flowYamlSaveError = err?.error?.message ?? err?.message ?? 'Save failed';
        this.flowYamlSaving = false;
        this.cdr.markForCheck();
      },
    });
  }

  // ── JS script editor ──────────────────────────────────────────────────────

  /** Called by Monaco editor when the JS script content changes */
  onJsScriptChange(value: string): void {
    this.jsScriptValue = value;
    this.form.patchValue({ jsScript: value });
  }

  /** Run the JS script against the test input JSON */
  testJsScript(): void {
    const script = this.jsScriptValue?.trim();
    const inputJson = this.jsTestInputJson?.trim() || '{}';

    if (!script) {
      this.jsTestError = 'Script is empty – nothing to test';
      return;
    }

    this.jsTesting = true;
    this.jsTestResult = null;
    this.jsTestError = '';
    this.cdr.detectChanges();

    this.svc.testJsScript(script, inputJson).subscribe({
      next: (result) => {
        this.jsTesting = false;
        if (result.error) {
          this.jsTestError = result.error;
          this.jsTestResult = null;
        } else {
          this.jsTestResult = result;
          this.jsTestError = '';
        }
        this.cdr.detectChanges();
      },
      error: (err) => {
        this.jsTesting = false;
        this.jsTestError = err?.error?.message ?? err?.message ?? 'Test failed';
        this.jsTestResult = null;
        this.cdr.detectChanges();
      },
    });
  }

  clearJsTest(): void {
    this.jsTestResult = null;
    this.jsTestError = '';
    this.jsTestInputJson = '';
    this.cdr.detectChanges();
  }

  /** Fetch one sample row from orbit_llm_logs matching the current SQL filter
   *  and auto-populate the request/response test inputs. */
  fetchLlmLogSample(): void {
    const sqlWhereClause = (this.form.get('sqlQuery')?.value ?? '').trim();
    const lookbackDays = Math.max(1, Math.min(365, Number(this.form.get('sqlLookbackDays')?.value) || 7));

    this.llmLogSampleFetching = true;
    this.llmLogSampleError = '';
    this.llmLogSampleInfo = '';
    this.llmLogExecutedSql = '';
    this.cdr.markForCheck();

    this.svc.fetchLlmLogSample(sqlWhereClause, lookbackDays).subscribe({
      next: (result: LlmLogSampleResult) => {
        this.llmLogJsRequestJson = result.requestJson ?? '{}';
        this.llmLogJsResponseJson = result.responseJson ?? '{}';
        this.llmLogExecutedSql = result.executedSql ?? '';
        this.llmLogSampleInfo = [
          result.model ? `model: ${result.model}` : '',
          result.requestId ? `request_id: ${result.requestId}` : '',
        ].filter(Boolean).join('  ·  ');
        this.llmLogSampleFetching = false;
        // Clear previous test results since we have fresh data
        this.llmLogJsTestResult = null;
        this.llmLogJsTestError = '';
        // Auto-fill origModelOutput for JS Compare testing and LLM Judgment testing
        // from the fetched response (choices[0].message.content)
        try {
          const parsed = JSON.parse(result.responseJson ?? '{}');
          const content = parsed?.choices?.[0]?.message?.content;
          if (typeof content === 'string' && content.trim()) {
            this.comparisonJsOrigOutput = content;
            this.comparisonJsOrigOutputAutoFilled = true;
            this.llmJudgementOrigOutput = content;
            this.llmJudgementOrigOutputAutoFilled = true;
          } else {
            this.comparisonJsOrigOutputAutoFilled = false;
            this.llmJudgementOrigOutputAutoFilled = false;
          }
        } catch {
          this.comparisonJsOrigOutputAutoFilled = false;
          this.llmJudgementOrigOutputAutoFilled = false;
        }
        this.cdr.detectChanges();
      },
      error: (err) => {
        const body = typeof err?.error === 'string' ? (() => { try { return JSON.parse(err.error); } catch { return null; } })() : err?.error;
        this.llmLogSampleError = body?.message ?? body?.error ?? err?.message ?? 'No matching row found';
        this.llmLogExecutedSql = body?.executedSql ?? '';
        this.llmLogSampleFetching = false;
        this.cdr.markForCheck();
      },
    });
  }

  /** Run the LLM_LOG_JS script against the test request/response JSON */
  testLlmLogJsScript(): void {
    const script = this.jsScriptValue?.trim();
    const requestJson = this.llmLogJsRequestJson?.trim() || '{}';
    const responseJson = this.llmLogJsResponseJson?.trim() || '{}';

    if (!script) {
      this.llmLogJsTestError = 'Script is empty – nothing to test';
      return;
    }

    this.llmLogJsTesting = true;
    this.llmLogJsTestResult = null;
    this.llmLogJsTestError = '';
    this.cdr.detectChanges();

    this.svc.testLlmLogJsScript(script, requestJson, responseJson).subscribe({
      next: (result) => {
        this.llmLogJsTesting = false;
        if (result.error) {
          this.llmLogJsTestError = result.error;
          this.llmLogJsTestResult = null;
        } else {
          this.llmLogJsTestResult = result;
          this.llmLogJsTestError = '';
        }
        this.cdr.detectChanges();
      },
      error: (err) => {
        this.llmLogJsTesting = false;
        this.llmLogJsTestError = err?.error?.message ?? err?.message ?? 'Test failed';
        this.llmLogJsTestResult = null;
        this.cdr.detectChanges();
      },
    });
  }

  clearLlmLogJsTest(): void {
    this.llmLogJsTestResult = null;
    this.llmLogJsTestError = '';
    this.llmLogJsRequestJson = '';
    this.llmLogJsResponseJson = '';
    this.cdr.detectChanges();
  }

  // ── Judgment JS script editor ─────────────────────────────────────────────

  /** Called by Monaco editor when the judgment JS script content changes */
  onComparisonScriptChange(value: string): void {
    this.comparisonScriptValue = value;
    this.form.patchValue({ judgmentScript: value });
  }

  /** Run the judgment JS script against user-provided plain-string outputs */
  testComparisonJsScript(): void {
    const script = this.comparisonScriptValue?.trim();
    if (!script) {
      this.comparisonJsTestError = 'Script is empty – nothing to test';
      return;
    }
    this.comparisonJsTesting = true;
    this.comparisonJsTestResult = null;
    this.comparisonJsTestError = '';
    this.cdr.detectChanges();

    this.svc.testJudgmentJsScript(
      script,
      this.comparisonJsOrigOutput ?? '',
      this.comparisonJsJudgmentOutput ?? '',
    ).subscribe({
      next: (result) => {
        this.comparisonJsTesting = false;
        if (result.error) {
          this.comparisonJsTestError = result.error;
          this.comparisonJsTestResult = null;
        } else {
          this.comparisonJsTestResult = result;
          this.comparisonJsTestError = '';
        }
        this.cdr.detectChanges();
      },
      error: (err) => {
        this.comparisonJsTesting = false;
        this.comparisonJsTestError = err?.error?.message ?? err?.message ?? 'Test failed';
        this.comparisonJsTestResult = null;
        this.cdr.detectChanges();
      },
    });
  }

  /** Call the verifier model with the current verifierPrompt + fetched requestJson
   *  and auto-populate the verifierModelOutput textarea with the response.
   *  Mirrors extractOriginalRequest() in AgentFlowService: extracts only the
   *  messages array from the full request_payload JSON, stripping model, stream,
   *  metadata and other LiteLLM envelope fields before substituting {request}. */
  runVerifierTest(): void {
    const promptTemplate = (this.form.get('verifierPrompt')?.value ?? '').trim();
    const verifierModel  = this.form.get('verifierModel')?.value ?? null;

    // Extract messages[] from the raw request_payload JSON, falling back to the
    // full string only if parsing fails or messages is absent — same logic as Java.
    const rawRequest = this.llmLogJsRequestJson?.trim() || '{}';
    let requestForPrompt: string;
    try {
      const parsed = JSON.parse(rawRequest);
      const messages = parsed?.messages;
      requestForPrompt = messages != null
        ? JSON.stringify(messages, null, 2)
        : rawRequest;
    } catch {
      requestForPrompt = rawRequest;
    }

    const resolvedPrompt = promptTemplate.replace('{request}', requestForPrompt);

    this.verifierTestPrompt  = resolvedPrompt;
    this.verifierTestRunning = true;
    this.verifierTestError   = '';
    this.verifierTestElapsed = 0;
    this.verifierTestModel   = verifierModel ?? 'default';
    this.cdr.detectChanges();

    // Start elapsed-seconds ticker
    if (this.verifierTestTimer) clearInterval(this.verifierTestTimer);
    this.verifierTestTimer = setInterval(() => {
      this.verifierTestElapsed++;
      this.cdr.markForCheck();
    }, 1000);

    this.svc.runSingleVerifier(resolvedPrompt, verifierModel).pipe(
      timeout(900_000),
      takeUntil(this.cancelVerifier$),
    ).subscribe({
      next: (result) => {
        this.stopVerifierTimer();
        this.comparisonJsJudgmentOutput          = result.verifierModelOutput ?? '';
        this.comparisonJsJudgmentOutputAutoFilled = true;
        this.verifierTestRunning                  = false;
        this.cdr.detectChanges();
      },
      error: (err) => {
        this.stopVerifierTimer();
        if (err?.name === 'TimeoutError') {
          this.verifierTestError = 'Verifier call timed out after 15 minutes. The LLM may be overloaded — try again.';
        } else {
          const body = typeof err?.error === 'string'
            ? (() => { try { return JSON.parse(err.error); } catch { return null; } })()
            : err?.error;
          this.verifierTestError = body?.message ?? body?.error ?? err?.message ?? 'Verifier call failed';
        }
        this.verifierTestRunning = false;
        this.cdr.markForCheck();
      },
    });
  }

  /** Stop the elapsed-time ticker for the Verifier Test call. */
  private stopVerifierTimer(): void {
    if (this.verifierTestTimer) {
      clearInterval(this.verifierTestTimer);
      this.verifierTestTimer = null;
    }
  }

  /** Toggle the prompt preview overlay. */
  toggleVerifierPrompt(): void {
    this.verifierPromptVisible = !this.verifierPromptVisible;
    this.cdr.markForCheck();
  }

  /** Copy the resolved prompt to the clipboard. */
  copyVerifierPrompt(): void {
    navigator.clipboard.writeText(this.verifierTestPrompt).catch(() => {});
  }

  /** Cancel an in-flight Verifier Test call. */
  cancelVerifierTest(): void {
    this.cancelVerifier$.next();
    this.stopVerifierTimer();
    this.verifierTestRunning = false;
    this.verifierTestError   = '';
    this.cdr.markForCheck();
  }

  clearComparisonJsTest(): void {
    this.comparisonJsTestResult = null;
    this.comparisonJsTestError = '';
    this.cdr.detectChanges();
  }

  // ── LLM Judgment mode test handlers ──────────────────────────────────────

  /**
   * Run the verifier LLM call for the LLM Judgment test panel.
   * Identical to runVerifierTest() but populates llmJudgementVerifierOutput instead.
   * Reuses the shared verifierTestRunning / verifierTestElapsed / verifierTestPrompt state
   * because the underlying LLM call is the same regardless of judgment mode.
   */
  runLlmJudgementVerifierTest(): void {
    const promptTemplate = (this.form.get('verifierPrompt')?.value ?? '').trim();
    const verifierModel  = this.form.get('verifierModel')?.value ?? null;

    // Extract messages[] from raw request_payload JSON — same logic as Java
    const rawRequest = this.llmLogJsRequestJson?.trim() || '{}';
    let requestForPrompt: string;
    try {
      const parsed = JSON.parse(rawRequest);
      const messages = parsed?.messages;
      requestForPrompt = messages != null
        ? JSON.stringify(messages, null, 2)
        : rawRequest;
    } catch {
      requestForPrompt = rawRequest;
    }

    const resolvedPrompt = promptTemplate.replace('{request}', requestForPrompt);

    this.verifierTestPrompt  = resolvedPrompt;
    this.verifierTestRunning = true;
    this.verifierTestError   = '';
    this.verifierTestElapsed = 0;
    this.verifierTestModel   = verifierModel ?? 'default';
    this.cdr.detectChanges();

    if (this.verifierTestTimer) clearInterval(this.verifierTestTimer);
    this.verifierTestTimer = setInterval(() => {
      this.verifierTestElapsed++;
      this.cdr.markForCheck();
    }, 1000);

    this.svc.runSingleVerifier(resolvedPrompt, verifierModel).pipe(
      timeout(900_000),
      takeUntil(this.cancelVerifier$),
    ).subscribe({
      next: (result) => {
        this.stopVerifierTimer();
        this.llmJudgementVerifierOutput          = result.verifierModelOutput ?? '';
        this.llmJudgementVerifierOutputAutoFilled = true;
        this.verifierTestRunning                  = false;
        this.cdr.detectChanges();
      },
      error: (err) => {
        this.stopVerifierTimer();
        if (err?.name === 'TimeoutError') {
          this.verifierTestError = 'Verifier call timed out after 15 minutes. The LLM may be overloaded — try again.';
        } else {
          const body = typeof err?.error === 'string'
            ? (() => { try { return JSON.parse(err.error); } catch { return null; } })()
            : err?.error;
          this.verifierTestError = body?.message ?? body?.error ?? err?.message ?? 'Verifier call failed';
        }
        this.verifierTestRunning = false;
        this.cdr.markForCheck();
      },
    });
  }

  /**
   * Run the LLM judgment call with the current judgmentPrompt template and the
   * original + verifier outputs from the LLM Judgment test panel.
   * Enabled only when llmJudgementVerifierOutput is non-empty.
   */
  runLlmJudgementTest(): void {
    const judgmentPromptTemplate = (this.form.get('judgmentPrompt')?.value ?? '').trim();
    const judgmentModel = this.form.get('judgmentModel')?.value ?? null;
    const verifierModel = this.form.get('verifierModel')?.value ?? null;

    this.llmJudgementTestRunning = true;
    this.llmJudgementTestError   = '';
    this.llmJudgementTestResult  = null;
    this.llmJudgementTestElapsed = 0;
    this.llmJudgementTestModel   = judgmentModel ?? verifierModel ?? 'default';
    this.cdr.detectChanges();

    if (this.llmJudgementTestTimer) clearInterval(this.llmJudgementTestTimer);
    this.llmJudgementTestTimer = setInterval(() => {
      this.llmJudgementTestElapsed++;
      this.cdr.markForCheck();
    }, 1000);

    this.svc.runLlmJudgementTest(
      judgmentPromptTemplate,
      judgmentModel,
      verifierModel,
      this.llmJudgementOrigOutput,
      this.llmJudgementVerifierOutput,
      this.llmLogJsRequestJson ?? '{}',
    ).pipe(
      timeout(900_000),
      takeUntil(this.cancelLlmJudgement$),
    ).subscribe({
      next: (result) => {
        this.stopLlmJudgementTestTimer();
        this.llmJudgementTestResult  = result;
        this.llmJudgementTestRunning = false;
        this.cdr.detectChanges();
      },
      error: (err) => {
        this.stopLlmJudgementTestTimer();
        if (err?.name === 'TimeoutError') {
          this.llmJudgementTestError = 'Judgment call timed out after 15 minutes. The LLM may be overloaded — try again.';
        } else {
          const body = typeof err?.error === 'string'
            ? (() => { try { return JSON.parse(err.error); } catch { return null; } })()
            : err?.error;
          this.llmJudgementTestError = body?.message ?? body?.error ?? err?.message ?? 'Judgment call failed';
        }
        this.llmJudgementTestRunning = false;
        this.cdr.markForCheck();
      },
    });
  }

  /** Cancel an in-flight LLM Judgement Test call. */
  cancelLlmJudgementTest(): void {
    this.cancelLlmJudgement$.next();
    this.stopLlmJudgementTestTimer();
    this.llmJudgementTestRunning = false;
    this.llmJudgementTestError   = '';
    this.cdr.markForCheck();
  }

  /** Stop the elapsed-time ticker for the LLM Judgement Test call. */
  private stopLlmJudgementTestTimer(): void {
    if (this.llmJudgementTestTimer) {
      clearInterval(this.llmJudgementTestTimer);
      this.llmJudgementTestTimer = null;
    }
  }

  /** Toggle the judgment prompt preview overlay. */
  toggleLlmJudgementPrompt(): void {
    this.llmJudgementPromptVisible = !this.llmJudgementPromptVisible;
    this.cdr.markForCheck();
  }

  /** Clear LLM Judgement Test result and error. */
  clearLlmJudgementTest(): void {
    this.llmJudgementTestResult = null;
    this.llmJudgementTestError  = '';
    this.cdr.detectChanges();
  }
}
