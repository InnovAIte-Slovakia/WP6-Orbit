import {
  Component,
  OnInit,
  OnDestroy,
  ChangeDetectionStrategy,
  ChangeDetectorRef,
  ViewEncapsulation,
} from '@angular/core';
import { CommonModule } from '@angular/common';
import { FormsModule } from '@angular/forms';
import { HttpClient } from '@angular/common/http';
import { ActivatedRoute, Router, RouterLink } from '@angular/router';
import { AgentManagementService, FlowGroupDto } from '../../services/agent-management.service';
import { MatIconModule } from '@angular/material/icon';
import { MatButtonModule } from '@angular/material/button';
import { MatChipsModule } from '@angular/material/chips';
import { MatTooltipModule } from '@angular/material/tooltip';
import { MatDialog, MatDialogModule } from '@angular/material/dialog';
import { ConfirmClearDialogComponent, ConfirmClearData } from '../../shared/confirm-clear-dialog.component';
import { MatExpansionModule } from '@angular/material/expansion';
import { MatBadgeModule } from '@angular/material/badge';
import { MatTabsModule } from '@angular/material/tabs';
import { MatProgressSpinnerModule } from '@angular/material/progress-spinner';

// ── Interfaces ────────────────────────────────────────────────────────────────

export interface FlowFinding {
  severity: 'critical' | 'high' | 'medium' | 'low';
  description: string;
  evidence?: string;
}

export interface FlowExecution {
  id: string;
  flowName: string;
  flowDescription: string;
  /** Flow type: 'LLM' or 'REGEX'. */
  flowType?: string;
  windowFrom: string;
  windowTo: string;
  executedAt: string;
  executedAtMillis: number;
  logLineCount: number;
  status: 'PENDING' | 'IN_PROGRESS' | 'OK' | 'ANOMALIES_FOUND' | 'ERROR' | 'NO_LOGS' | 'EXCLUDED';
  summary?: string;
  findings?: FlowFinding[];
  errorMessage?: string;
  /**
   * True when at least one log line in this window was dropped by a log-exclusion rule.
   * The UI shows an 'Exclusion!' badge in this case.
   */
  exclusionMatched?: boolean;
  /** Number of log lines removed by exclusion rules before analysis ran. */
  excludedLineCount?: number;
  /** Human-readable descriptions of the exclusion rules that fired (e.g. 'contains:"foo" (reason)'). */
  matchedExclusions?: string[];
  /**
   * The LLM model name that was used to process this execution.
   * Null/undefined for REGEX-type flows (no LLM call is made).
   */
  llmModel?: string;
  llmDurationMs?: number;
  /** Actual window size used (may be smaller than configured when adaptive shrinking is active). */
  effectiveWindowSeconds?: number;
  /** Configured window size from YAML (windowMinutes * 60). */
  configuredWindowSeconds?: number;
  /** The full prompt sent to the LLM (with log content and window timestamps substituted). */
  prompt?: string;
  /** The raw response received from the LLM (populated after LLM call completes). */
  llmResponse?: string;
  /** The JSON payload that was sent to Loki when reporting this execution. */
  lokiPayload?: string;
  /** Per-log-line judgment results (for JUDGING flows). */
  judgmentLogResults?: JudgmentLogResult[];
  /**
   * Current step index (1-based) while a JUDGING flow execution is IN_PROGRESS.
   * E.g. 2 means "processing entry 2 of totalSteps".
   */
  currentStep?: number;
  /** Total number of steps for the JUDGING flow execution. */
  totalSteps?: number;
  /**
   * Human-readable retry/status message from the LLM service.
   * E.g. "LLM timeout (attempt 1/3), retrying after 2000ms..."
   */
  retryInfo?: string;
}

interface JudgmentLogResult {
  label: string;
  originalModel?: string;
  verifierPrompt?: string;
  verifierResponse?: string;
  judgmentPrompt?: string;
  judgmentResponse?: string;
  similarityPercentage?: number;
  judgment?: string;
}

// ── Component ─────────────────────────────────────────────────────────────────

@Component({
  selector: 'app-agents',
  standalone: true,
  changeDetection: ChangeDetectionStrategy.OnPush,
  encapsulation: ViewEncapsulation.None,
  imports: [
    CommonModule,
    FormsModule,
    RouterLink,
    MatIconModule,
    MatButtonModule,
    MatChipsModule,
    MatTooltipModule,
    MatExpansionModule,
    MatBadgeModule,
    MatTabsModule,
    MatProgressSpinnerModule,
    MatDialogModule,
  ],
  template: `
    <div class="agents-container">
      <!-- ── Header ──────────────────────────────────────────────────────── -->
      <div class="agents-header">
        <div class="header-title">
          <mat-icon>smart_toy</mat-icon>
          <h1>Agent Flows</h1>
          <span class="subtitle">LLM &amp; REGEX log analysis</span>
        </div>
        <div class="header-actions">
          <span class="connection-status" [class.connected]="connected">
            <span class="status-dot"></span>
            {{ connected ? 'Live' : 'Connecting…' }}
          </span>
          <button mat-stroked-button routerLink="/agents/manage"
            matTooltip="Manage agent/flow configurations">
            <mat-icon>manage_accounts</mat-icon>
            Manage
          </button>
          <button mat-stroked-button (click)="confirmClearAll()" matTooltip="Clear displayed execution list">
            <mat-icon>clear_all</mat-icon>
            Clear
          </button>
        </div>
      </div>
    
      <!-- ── Stats Bar ───────────────────────────────────────────────────── -->
      <div class="stats-bar">
        <div class="stat-item">
          <span class="stat-value">{{ filteredExecutions.length }}</span>
          <span class="stat-label">{{ selectedFlow ? 'Filtered' : 'Total' }} Executions</span>
        </div>
        <div class="stat-item anomaly">
          <span class="stat-value">{{ anomalyCount }}</span>
          <span class="stat-label">Anomalies Found</span>
        </div>
        <div class="stat-item error">
          <span class="stat-value">{{ errorCount }}</span>
          <span class="stat-label">Errors</span>
        </div>
        <div class="stat-item pending">
          <span class="stat-value">{{ pendingCount }}</span>
          <span class="stat-label">Pending</span>
        </div>
        <div class="stat-item no-logs">
          <span class="stat-value">{{ noLogsCount }}</span>
          <span class="stat-label">No Logs</span>
        </div>
        @if (excludedCount > 0) {
          <div class="stat-item excluded">
            <span class="stat-value">{{ excludedCount }}</span>
            <span class="stat-label">Excluded</span>
          </div>
        }
      </div>
    
      <!-- ── Flow Filter ─────────────────────────────────────────────────── -->
      @if (flowNames.length > 1 || executions.length > 0) {
        <div class="filter-bar">
          @if (flowNames.length > 1) {
            <mat-icon class="filter-icon">filter_list</mat-icon>
            <div class="flow-filter-wrapper">
              <span class="filter-label">Filter by flow</span>
              <div class="flow-select-wrap" [class.has-value]="!!selectedFlow">
                <select class="flow-select" [(ngModel)]="selectedFlow" (ngModelChange)="onFlowFilterChange()">
                  <option value="">All flows ({{ executions.length }})</option>
                  @for (name of flowNames; track name) {
                    <option [value]="name">
                      {{ name }} ({{ executionCountForFlow(name) }})
                    </option>
                  }
                </select>
                <mat-icon class="select-chevron">expand_more</mat-icon>
              </div>
            </div>
            @if (selectedFlow) {
              <button mat-icon-button (click)="clearFilter()"
                matTooltip="Clear filter" class="clear-filter-btn">
                <mat-icon>close</mat-icon>
              </button>
            }
            @if (selectedFlow) {
              <span class="filter-result-count">
                Showing {{ filteredExecutions.length }} of {{ executions.length }} executions
              </span>
            }
          }
          <!-- Group filter chips -->
          @if (executionGroups.length > 0 || hasUngroupedExecutions()) {
            <div class="group-filter-divider"></div>
            <mat-icon class="filter-icon" style="color:#a78bfa;">workspaces</mat-icon>
            <div class="flow-filter-wrapper">
              <span class="filter-label">Filter by group</span>
              <div class="group-chip-row">
                @for (g of executionGroups; track g) {
                  <button class="exec-group-chip"
                    type="button"
                    [class.active]="isGroupFilterActive(g.name)"
                    [style.--chip-color]="g.color || '#6366f1'"
                    [title]="'Group: ' + g.name + ' (' + g.count + ')'"
                    (click)="toggleGroupFilter(g.name); $event.stopPropagation()">
                    <span class="exec-chip-dot" [style.background]="g.color || '#6366f1'"></span>
                    {{ g.name }}
                    <span class="exec-chip-count">({{ g.count }})</span>
                  </button>
                }
                @if (hasUngroupedExecutions()) {
                  <button class="exec-group-chip exec-chip-unassigned"
                    type="button"
                    [class.active]="isGroupFilterActive(null)"
                    title="Ungrouped flows"
                    (click)="toggleGroupFilter(null); $event.stopPropagation()">
                    No Group ({{ ungroupedExecutionCount() }})
                  </button>
                }
              </div>
            </div>
            @if (selectedGroupFilters.size > 0) {
              <button mat-icon-button
                (click)="clearGroupFilters()" matTooltip="Clear group filter" class="clear-filter-btn">
                <mat-icon>close</mat-icon>
              </button>
            }
          }
          <div class="expand-collapse-btns">
            <button mat-stroked-button class="expand-btn" (click)="expandAll()"
              matTooltip="Expand all panels">
              <mat-icon>unfold_more</mat-icon>
              Expand All
            </button>
            <button mat-stroked-button class="expand-btn" (click)="collapseAll()"
              matTooltip="Collapse all panels">
              <mat-icon>unfold_less</mat-icon>
              Collapse All
            </button>
          </div>
        </div>
      }
    
      <!-- ── Executions List ─────────────────────────────────────────────── -->
      @if (filteredExecutions.length > 0) {
        <div class="executions-list">
          <mat-accordion multi>
            @for (exec of filteredExecutions; track trackById($index, exec)) {
              <mat-expansion-panel
                [class.status-ok]="exec.status === 'OK'"
                [class.status-anomaly]="exec.status === 'ANOMALIES_FOUND'"
                [class.status-error]="exec.status === 'ERROR'"
                [class.status-pending]="exec.status === 'PENDING'"
                [class.status-no-logs]="exec.status === 'NO_LOGS'"
                [class.status-excluded]="exec.status === 'EXCLUDED'"
                [expanded]="isPanelExpanded(exec)"
                (opened)="onPanelOpened(exec.id)"
                (closed)="onPanelClosed(exec.id)"
                >
                <mat-expansion-panel-header>
                  <mat-panel-title>
                    <mat-icon class="status-icon" [class]="'icon-' + exec.status.toLowerCase()">
                      {{ statusIcon(exec.status) }}
                    </mat-icon>
                    <div class="exec-title">
                      <div class="exec-title-row1">
                        <span class="flow-name">{{ exec.flowName }}</span>
                        <!-- Group badge -->
                        @if (getFlowGroupName(exec.flowName); as grp) {
                          <span class="exec-group-badge"
                            [style.background]="getGroupColor(grp) + '22'"
                            [style.border-color]="getGroupColor(grp) + '66'"
                            [style.color]="getGroupColor(grp)"
                            [matTooltip]="'Group: ' + grp">
                            <span class="exec-group-dot" [style.background]="getGroupColor(grp)"></span>
                            {{ grp }}
                          </span>
                        }
                        <span class="flow-type-badge"
                          [class.flow-type-llm]="(exec.flowType ?? 'LLM') === 'LLM'"
                          [class.flow-type-regex]="exec.flowType === 'REGEX'"
                          [matTooltip]="exec.flowType === 'REGEX' ? 'REGEX: pattern matching, no LLM call' : 'LLM: AI-powered analysis'">
                          <mat-icon style="font-size:10px;height:10px;width:10px;">{{ exec.flowType === 'REGEX' ? 'manage_search' : 'psychology' }}</mat-icon>
                          {{ exec.flowType ?? 'LLM' }}
                        </span>
                        <!-- LLM model badge: shown for LLM-type flows when model info is available -->
                        @if (exec.llmModel && exec.flowType !== 'REGEX') {
                          <span class="llm-model-badge"
                            [matTooltip]="'LLM model used for this execution: ' + exec.llmModel">
                            <mat-icon style="font-size:10px;height:10px;width:10px;">smart_toy</mat-icon>
                            {{ exec.llmModel }}
                          </span>
                        }
                        @if (flowEnabled[exec.flowName] === false) {
                          <span class="flow-enabled-badge"
                            matTooltip="This flow is currently disabled">
                            <mat-icon style="font-size:11px;height:11px;width:11px;">pause_circle</mat-icon>
                            disabled
                          </span>
                        }
                        <!-- Exclusion badge – shown when log lines were suppressed by exclusion rules -->
                        @if (exec.exclusionMatched) {
                          <span class="exclusion-badge"
                            [matTooltip]="exclusionTooltip(exec)">
                            <mat-icon style="font-size:11px;height:11px;width:11px;">block</mat-icon>
                            Exclusion!
                          </span>
                        }
                        @if (isLatestForFlow(exec)) {
                          @if (nextRunLabel(exec.flowName); as label) {
                            <span class="next-run-badge"
                              matTooltip="Next scheduled execution">
                              <mat-icon style="font-size:11px;height:11px;width:11px;">schedule</mat-icon>
                              Next: {{ label }}
                            </span>
                          }
                          <button class="execute-now-btn"
                            [class.executing]="executingFlows[exec.flowName]"
                            [disabled]="executingFlows[exec.flowName]"
                            (click)="$event.stopPropagation(); executeNow(exec.flowName)"
                            matTooltip="Execute this flow immediately, without waiting for the next scheduled run">
                            <mat-icon style="font-size:11px;height:11px;width:11px;">
                              {{ executingFlows[exec.flowName] ? 'hourglass_empty' : 'play_arrow' }}
                            </mat-icon>
                            {{ executingFlows[exec.flowName] ? 'Running…' : 'Execute now' }}
                          </button>
                          <button class="config-btn"
                            (click)="$event.stopPropagation(); navigateToConfig(exec.flowName)"
                            [matTooltip]="'Open config for ' + exec.flowName">
                            <mat-icon style="font-size:13px;height:13px;width:13px;">settings</mat-icon>
                          </button>
                        }
                        @if (!isLatestForFlow(exec)) {
                          <button class="config-btn"
                            (click)="$event.stopPropagation(); navigateToConfig(exec.flowName)"
                            [matTooltip]="'Open config for ' + exec.flowName">
                            <mat-icon style="font-size:13px;height:13px;width:13px;">settings</mat-icon>
                          </button>
                        }
                      </div>
                      <div class="exec-title-row2">
                        <span class="window-range">
                          {{ exec.windowFrom | date:'HH:mm:ss' }} → {{ exec.windowTo | date:'HH:mm:ss' }}
                          <span class="window-date">({{ exec.windowFrom | date:'yyyy-MM-dd' }})</span>
                        </span>
                      </div>
                    </div>
                  </mat-panel-title>
                  <mat-panel-description>
                    <span class="status-chip" [class]="'chip-' + exec.status.toLowerCase()">
                      {{ statusLabel(exec.status) }}
                    </span>
                    <span class="log-count"
                      [matTooltip]="exec.excludedLineCount ? 'Log lines analyzed (after ' + exec.excludedLineCount + ' excluded)' : 'Log lines analyzed'">
                      <mat-icon style="font-size:14px;height:14px;width:14px;">article</mat-icon>
                      {{ exec.logLineCount }}
                      @if (exec.excludedLineCount) {
                        <span class="excluded-count-hint">(-{{ exec.excludedLineCount }} excl.)</span>
                      }
                    </span>
                    @if (exec.llmDurationMs) {
                      <span class="llm-duration" matTooltip="LLM response time">
                        <mat-icon style="font-size:14px;height:14px;width:14px;">timer</mat-icon>
                        {{ exec.llmDurationMs | number:'1.0-0' }}ms
                      </span>
                    }
                    @if (exec.effectiveWindowSeconds && exec.configuredWindowSeconds && exec.effectiveWindowSeconds < exec.configuredWindowSeconds) {
                      <span class="adaptive-window-badge"
                        [matTooltip]="'Adaptive window: ' + exec.effectiveWindowSeconds + 's (configured: ' + exec.configuredWindowSeconds + 's) – shrunk due to context window limit'">
                        <mat-icon style="font-size:14px;height:14px;width:14px;">compress</mat-icon>
                        {{ exec.effectiveWindowSeconds }}s
                      </span>
                    }
                    <!-- ── Loki structured-metadata badges ─────────────────────── -->
                    @if (lokiMeta(exec); as meta) {
                      @if (meta['findings_count'] && meta['findings_count'] !== '0') {
                        <span class="loki-meta-badge loki-meta-findings"
                          [matTooltip]="'Findings: ' + meta['findings_count']">
                          <mat-icon style="font-size:11px;height:11px;width:11px;">bug_report</mat-icon>
                          {{ meta['findings_count'] }}
                        </span>
                      }
                      @if (meta['max_finding_severity'] && meta['max_finding_severity'] !== 'none') {
                        <span class="loki-meta-badge"
                          [class]="'loki-meta-sev-' + (meta['max_finding_severity'] || 'none')"
                          [matTooltip]="'Max severity: ' + meta['max_finding_severity']">
                          {{ meta['max_finding_severity'] | uppercase }}
                        </span>
                      }
                      @if (meta['version'] && meta['version'] !== 'unknown') {
                        <span class="loki-meta-badge loki-meta-version"
                          [matTooltip]="'Version: ' + meta['version']">
                          <mat-icon style="font-size:11px;height:11px;width:11px;">tag</mat-icon>
                          {{ meta['version'] }}
                        </span>
                      }
                    }
                    <span class="exec-time" matTooltip="Executed at">
                      {{ exec.executedAt | date:'HH:mm:ss' }}
                    </span>
                  </mat-panel-description>
                </mat-expansion-panel-header>
                <div class="exec-detail">
                  @if (exec.flowDescription) {
                    <div class="detail-row">
                      <mat-icon class="detail-icon">info</mat-icon>
                      <span>{{ exec.flowDescription }}</span>
                    </div>
                  }
                  <div class="detail-row">
                    <mat-icon class="detail-icon">schedule</mat-icon>
                    <span>Window: <strong>{{ exec.windowFrom }}</strong> → <strong>{{ exec.windowTo }}</strong></span>
                  </div>
                  <!-- LLM model detail row: shown for LLM-type flows -->
                  @if (exec.llmModel && exec.flowType !== 'REGEX') {
                    <div class="detail-row">
                      <mat-icon class="detail-icon" style="color:#34d399;">smart_toy</mat-icon>
                      <span>LLM Model: <strong class="llm-model-detail">{{ exec.llmModel }}</strong></span>
                    </div>
                  }
                  @if (exec.effectiveWindowSeconds && exec.configuredWindowSeconds && exec.effectiveWindowSeconds < exec.configuredWindowSeconds) {
                    <div class="detail-row adaptive-row"
                      >
                      <mat-icon class="detail-icon" style="color:#fbbf24;">compress</mat-icon>
                      <span class="adaptive-info">
                        <strong>Adaptive window active:</strong>
                        using <strong>{{ exec.effectiveWindowSeconds }}s</strong> instead of configured
                        <strong>{{ exec.configuredWindowSeconds }}s</strong> – shrunk due to LLM context window limit.
                        Window will expand back automatically after consecutive successes.
                      </span>
                    </div>
                  }
                  <!-- Exclusion detail row: shown when any log lines were suppressed -->
                  @if (exec.exclusionMatched) {
                    <div class="detail-row exclusion-row">
                      <mat-icon class="detail-icon" style="color:#a78bfa;">block</mat-icon>
                      <span class="exclusion-info">
                        <strong>Exclusion rules active:</strong>
                        {{ exec.excludedLineCount }} log line(s) suppressed before analysis.
                        @if (exec.matchedExclusions && exec.matchedExclusions.length) {
                          <span>
                            Rules: <em>{{ exec.matchedExclusions.join(' | ') }}</em>
                          </span>
                        }
                        @if (exec.status === 'EXCLUDED') {
                          <span>
                            All lines were excluded – analysis and Loki push skipped.
                          </span>
                        }
                      </span>
                    </div>
                  }
                  @if (exec.summary) {
                    <div class="detail-row summary-row">
                      <mat-icon class="detail-icon">summarize</mat-icon>
                      <span class="summary-text">{{ exec.summary }}</span>
                    </div>
                  }
                  @if (exec.errorMessage) {
                    <div class="detail-row error-row">
                      <mat-icon class="detail-icon">error</mat-icon>
                      <span class="error-text">{{ exec.errorMessage }}</span>
                    </div>
                  }
                  @if (exec.findings && exec.findings.length > 0) {
                    <div class="findings-section">
                      <h4 class="findings-title">
                        <mat-icon>warning</mat-icon>
                        Findings ({{ exec.findings.length }})
                      </h4>
                      @for (finding of exec.findings; track finding) {
                        <div class="finding-card" [class]="'finding-' + finding.severity">
                          <div class="finding-header">
                            <span class="severity-badge" [class]="'badge-' + finding.severity">
                              {{ finding.severity.toUpperCase() }}
                            </span>
                            <span class="finding-description">{{ finding.description }}</span>
                            <button class="exclude-finding-btn"
                              (click)="$event.stopPropagation(); excludeFromFinding(exec, finding)"
                              matTooltip="Create an exclusion rule for this finding on the flow's config page">
                              <mat-icon style="font-size:12px;height:12px;width:12px;">block</mat-icon>
                              Exclude
                            </button>
                          </div>
                          @if (finding.evidence) {
                            <div class="finding-evidence">
                              <mat-icon style="font-size:12px;height:12px;width:12px;">code</mat-icon>
                              <code>{{ finding.evidence }}</code>
                            </div>
                          }
                        </div>
                      }
                    </div>
                  }
                  @if (exec.status === 'PENDING' || exec.status === 'IN_PROGRESS') {
                    <div class="pending-state">
                      <div class="pending-header">
                        <mat-icon class="spin">sync</mat-icon>
                        @if (exec.status === 'PENDING' && !exec.currentStep) {
                          <span>
                            {{ exec.flowType === 'REGEX' ? 'Applying regex patterns…' : 'Waiting for LLM response…' }}
                          </span>
                        }
                        @if (exec.status === 'IN_PROGRESS' || exec.currentStep) {
                          <span>
                            Processing entry {{ exec.currentStep }} of {{ exec.totalSteps }}…
                          </span>
                        }
                        @if (pendingElapsed.has(exec.id)) {
                          <span class="elapsed-badge">
                            {{ pendingElapsed.get(exec.id) }}s
                          </span>
                        }
                      </div>
                      <!-- Progress bar for JUDGING flow entries -->
                      @if (exec.currentStep && exec.totalSteps) {
                        <div class="judgment-progress-bar">
                          <div class="judgment-progress-fill"
                            [style.width.%]="((exec.currentStep - 1) / exec.totalSteps) * 100">
                          </div>
                        </div>
                      }
                      <!-- Retry info pushed from backend -->
                      @if (exec.retryInfo) {
                        <div class="retry-info">
                          <mat-icon style="font-size:13px;height:13px;width:13px;vertical-align:middle;">refresh</mat-icon>
                          {{ exec.retryInfo }}
                        </div>
                      }
                    </div>
                  }
                  <!-- Prompt section -->
                  @if (exec.prompt) {
                    <div class="prompt-section">
                      <button class="prompt-toggle" (click)="togglePrompt(exec.id)">
                        <mat-icon>{{ promptVisible[exec.id] ? 'expand_less' : 'expand_more' }}</mat-icon>
                        <span>{{ promptVisible[exec.id] ? 'Hide' : 'Show' }} LLM Prompt</span>
                        <span class="prompt-char-count">({{ exec.prompt.length | number }} chars)</span>
                      </button>
                      @if (promptVisible[exec.id]) {
                        <div class="prompt-content">
                          <pre class="prompt-text">{{ exec.prompt }}</pre>
                        </div>
                      }
                    </div>
                  }
                  <!-- LLM Response section -->
                  @if (exec.llmResponse) {
                    <div class="response-section">
                      <button class="response-toggle" (click)="toggleResponse(exec.id)">
                        <mat-icon>{{ responseVisible[exec.id] ? 'expand_less' : 'expand_more' }}</mat-icon>
                        <span>{{ responseVisible[exec.id] ? 'Hide' : 'Show' }} LLM Response</span>
                        <span class="prompt-char-count">({{ exec.llmResponse.length | number }} chars)</span>
                      </button>
                      @if (responseVisible[exec.id]) {
                        <div class="response-content">
                          <pre class="response-text">{{ exec.llmResponse }}</pre>
                        </div>
                      }
                    </div>
                  }
                  <!-- Loki Payload section -->
                  @if (exec.lokiPayload) {
                    <div class="loki-payload-section">
                      <button class="loki-payload-toggle" (click)="toggleLoki(exec.id)">
                        <mat-icon>{{ lokiVisible[exec.id] ? 'expand_less' : 'expand_more' }}</mat-icon>
                        <span>{{ lokiVisible[exec.id] ? 'Hide' : 'Show' }} Loki Payload</span>
                        <span class="prompt-char-count">({{ exec.lokiPayload.length | number }} chars)</span>
                      </button>
                      @if (lokiVisible[exec.id]) {
                        <div class="loki-payload-content">
                          <pre class="loki-payload-text">{{ exec.lokiPayload }}</pre>
                        </div>
                      }
                    </div>
                  }
                  <!-- Per-log-line judgment results -->
                  @if (exec.judgmentLogResults?.length) {
                    <div class="judgment-log-results">
                      <mat-accordion multi>
                        @for (logResult of exec.judgmentLogResults; track logResult; let li = $index) {
                          <mat-expansion-panel
                            class="log-line-panel"
                            [ngClass]="logResult.judgment === 'OK' ? 'log-ok' : 'log-failure'">
                            <mat-expansion-panel-header>
                              <mat-panel-title class="log-line-title">
                                <mat-icon class="log-status-icon">{{ logResult.judgment === 'OK' ? 'check_circle' : 'cancel' }}</mat-icon>
                                <span>{{ logResult.label }}</span>
                                @if (logResult.originalModel) {
                                  <span class="log-model-badge">{{ logResult.originalModel }}</span>
                                }
                              </mat-panel-title>
                              <mat-panel-description>
                                <span class="similarity-badge" [ngClass]="logResult.judgment === 'OK' ? 'sim-ok' : 'sim-fail'">
                                  {{ logResult.similarityPercentage | number:'1.0-0' }}% similarity &mdash; {{ logResult.judgment }}
                                </span>
                              </mat-panel-description>
                            </mat-expansion-panel-header>
                            <!-- Verifier Prompt -->
                            @if (logResult.verifierPrompt) {
                              <div class="prompt-section">
                                <button class="prompt-toggle" (click)="toggleLogSection(exec.id, li, 'vp')">
                                  <mat-icon>{{ logSectionVisible[exec.id + '-' + li + '-vp'] ? 'expand_less' : 'expand_more' }}</mat-icon>
                                  <span>{{ logSectionVisible[exec.id + '-' + li + '-vp'] ? 'Hide' : 'Show' }} Verifier Prompt</span>
                                  <span class="prompt-char-count">({{ logResult.verifierPrompt.length | number }} chars)</span>
                                </button>
                                @if (logSectionVisible[exec.id + '-' + li + '-vp']) {
                                  <div class="prompt-content">
                                    <pre class="prompt-text">{{ logResult.verifierPrompt }}</pre>
                                  </div>
                                }
                              </div>
                            }
                            <!-- Verifier Response -->
                            @if (logResult.verifierResponse) {
                              <div class="response-section">
                                <button class="response-toggle" (click)="toggleLogSection(exec.id, li, 'vr')">
                                  <mat-icon>{{ logSectionVisible[exec.id + '-' + li + '-vr'] ? 'expand_less' : 'expand_more' }}</mat-icon>
                                  <span>{{ logSectionVisible[exec.id + '-' + li + '-vr'] ? 'Hide' : 'Show' }} Verifier Response</span>
                                  <span class="prompt-char-count">({{ logResult.verifierResponse.length | number }} chars)</span>
                                </button>
                                @if (logSectionVisible[exec.id + '-' + li + '-vr']) {
                                  <div class="response-content">
                                    <pre class="response-text">{{ logResult.verifierResponse }}</pre>
                                  </div>
                                }
                              </div>
                            }
                            <!-- Judgment Prompt -->
                            @if (logResult.judgmentPrompt) {
                              <div class="prompt-section">
                                <button class="prompt-toggle" (click)="toggleLogSection(exec.id, li, 'jp')">
                                  <mat-icon>{{ logSectionVisible[exec.id + '-' + li + '-jp'] ? 'expand_less' : 'expand_more' }}</mat-icon>
                                  <span>{{ logSectionVisible[exec.id + '-' + li + '-jp'] ? 'Hide' : 'Show' }} Judgment Prompt</span>
                                  <span class="prompt-char-count">({{ logResult.judgmentPrompt.length | number }} chars)</span>
                                </button>
                                @if (logSectionVisible[exec.id + '-' + li + '-jp']) {
                                  <div class="prompt-content">
                                    <pre class="prompt-text">{{ logResult.judgmentPrompt }}</pre>
                                  </div>
                                }
                              </div>
                            }
                            <!-- Judgment Response (LLM mode) or Judgment Result (JS mode) -->
                            @if (logResult.judgmentResponse) {
                              <div class="response-section">
                                <button class="response-toggle" (click)="toggleLogSection(exec.id, li, 'jr')">
                                  <mat-icon>{{ logSectionVisible[exec.id + '-' + li + '-jr'] ? 'expand_less' : 'expand_more' }}</mat-icon>
                                  <span>{{ logSectionVisible[exec.id + '-' + li + '-jr'] ? 'Hide' : 'Show' }}
                                  {{ logResult.judgmentPrompt ? 'Judgment Response' : 'Judgment Result (JS)' }}</span>
                                  <span class="prompt-char-count">({{ logResult.judgmentResponse.length | number }} chars)</span>
                                </button>
                                @if (logSectionVisible[exec.id + '-' + li + '-jr']) {
                                  <div class="response-content">
                                    <pre class="response-text">{{ logResult.judgmentResponse }}</pre>
                                  </div>
                                }
                              </div>
                            }
                          </mat-expansion-panel>
                        }
                      </mat-accordion>
                    </div>
                  }
                </div>
              </mat-expansion-panel>
            }
          </mat-accordion>
        </div>
      } @else {
        <div class="empty-state">
          <mat-icon>smart_toy</mat-icon>
          <h3>No executions yet</h3>
          <p>Agent flows will start analyzing logs shortly after app startup.</p>
          <p class="hint">Each flow fetches logs for a configured time window and sends them to the LLM for anomaly detection.</p>
        </div>
      }
    
    </div>
    `,
  styles: [`
    /* ── Space-Dark theme – Agents ── */

    .agents-container {
      padding: 24px;
      max-width: 1200px;
      margin: 0 auto;
      min-height: calc(100vh - 64px);
      background: transparent;
      color: #e8eaf6;
    }

    .agents-header {
      display: flex;
      align-items: center;
      justify-content: space-between;
      margin-bottom: 20px;
      flex-wrap: wrap;
      gap: 12px;
    }

    .header-title {
      display: flex;
      align-items: center;
      gap: 12px;
    }

    .header-title mat-icon {
      font-size: 32px;
      height: 32px;
      width: 32px;
      color: #c084fc;
      filter: drop-shadow(0 0 6px rgba(192, 132, 252, 0.5));
    }

    .header-title h1 { margin: 0; font-size: 24px; font-weight: 700; color: #e8eaf6; letter-spacing: 0.5px; }
    .subtitle { font-size: 13px; color: #8892b0; margin-left: 4px; }

    .header-actions { display: flex; align-items: center; gap: 12px; }

    .connection-status {
      display: flex;
      align-items: center;
      gap: 6px;
      font-size: 13px;
      color: #8892b0;
    }

    .status-dot {
      width: 8px;
      height: 8px;
      border-radius: 50%;
      background: #ef4444;
      transition: background 0.3s, box-shadow 0.3s;
    }

    .connection-status.connected .status-dot {
      background: #22c55e;
      box-shadow: 0 0 8px rgba(34, 197, 94, 0.8);
    }

    /* ── Stats Bar ── */
    .stats-bar {
      display: flex;
      gap: 16px;
      margin-bottom: 24px;
      flex-wrap: wrap;
    }

    .stat-item {
      background: rgba(22, 30, 48, 0.8);
      backdrop-filter: blur(8px);
      border-radius: 10px;
      padding: 12px 20px;
      display: flex;
      flex-direction: column;
      align-items: center;
      min-width: 100px;
      border: 1px solid rgba(36, 48, 80, 0.6);
      transition: border-color 0.2s, box-shadow 0.2s;

      &:hover {
        border-color: rgba(58, 74, 112, 0.8);
        box-shadow: 0 0 16px rgba(124, 58, 237, 0.08);
      }
    }

    .stat-item.anomaly  { border-color: rgba(251, 146, 60, 0.4); box-shadow: 0 0 12px rgba(251, 146, 60, 0.08); }
    .stat-item.error    { border-color: rgba(248, 113, 113, 0.4); box-shadow: 0 0 12px rgba(248, 113, 113, 0.08); }
    .stat-item.pending  { border-color: rgba(96, 165, 250, 0.4); box-shadow: 0 0 12px rgba(96, 165, 250, 0.08); }
    .stat-item.no-logs  { border-color: rgba(136, 146, 176, 0.3); }

    .stat-value { font-size: 28px; font-weight: 700; line-height: 1; color: #e8eaf6; }
    .stat-label { font-size: 10px; color: #8892b0; margin-top: 4px; text-transform: uppercase; letter-spacing: 1px; }

    /* ── Flow Filter Bar ── */
    .filter-bar {
      display: flex;
      align-items: center;
      gap: 12px;
      margin-bottom: 16px;
      flex-wrap: wrap;
    }

    .filter-icon { color: #94a3b8; font-size: 20px; height: 20px; width: 20px; flex-shrink: 0; }

    /* ── Custom flow filter select ── */
    .flow-filter-wrapper {
      display: flex;
      flex-direction: column;
      gap: 3px;
    }

    .filter-label {
      font-size: 10px;
      font-weight: 600;
      text-transform: uppercase;
      letter-spacing: 1px;
      color: #64748b;
      padding-left: 2px;
    }

    .flow-select-wrap {
      position: relative;
      display: flex;
      align-items: center;
      min-width: 200px;
      max-width: 300px;
      background: rgba(15, 23, 42, 0.8);
      border: 1px solid rgba(61, 81, 102, 0.7);
      border-radius: 8px;
      transition: border-color 0.2s, box-shadow 0.2s;

      &:hover {
        border-color: rgba(100, 130, 160, 0.9);
        box-shadow: 0 0 0 1px rgba(100, 130, 160, 0.15);
      }

      &:focus-within {
        border-color: #a78bfa;
        box-shadow: 0 0 0 2px rgba(167, 139, 250, 0.15);
      }

      &.has-value {
        border-color: rgba(167, 139, 250, 0.5);
        background: rgba(167, 139, 250, 0.06);
      }
    }

    .flow-select {
      appearance: none;
      -webkit-appearance: none;
      width: 100%;
      background: transparent;
      border: none;
      outline: none;
      padding: 8px 36px 8px 12px;
      font-size: 13px;
      font-weight: 500;
      color: #cbd5e1;
      cursor: pointer;
      font-family: inherit;
      line-height: 1.4;

      option {
        background: #0f172a;
        color: #cbd5e1;
        padding: 6px 12px;
      }
    }

    .select-chevron {
      position: absolute;
      right: 8px;
      font-size: 18px;
      height: 18px;
      width: 18px;
      color: #64748b;
      pointer-events: none;
      transition: color 0.2s;
    }

    .flow-select-wrap:focus-within .select-chevron {
      color: #a78bfa;
    }

    .clear-filter-btn { color: #94a3b8; }
    .clear-filter-btn:hover { color: #f87171; }

    .filter-result-count {
      font-size: 12px;
      color: #94a3b8;
      font-style: italic;
    }

    /* ── Group filter ── */
    .group-filter-divider {
      width: 1px;
      height: 28px;
      background: rgba(58,74,112,0.5);
      flex-shrink: 0;
    }

    .group-chip-row {
      display: flex;
      gap: 6px;
      flex-wrap: wrap;
      margin-top: 2px;
    }

    .exec-group-chip {
      display: flex;
      align-items: center;
      gap: 4px;
      padding: 2px 9px 2px 7px;
      border-radius: 14px;
      border: 1px solid rgba(99,102,241,0.3);
      background: rgba(99,102,241,0.07);
      color: #8892b0;
      font-size: 11px;
      font-weight: 500;
      cursor: pointer;
      transition: background 0.15s, border-color 0.15s, color 0.15s;
      white-space: nowrap;
    }

    .exec-group-chip:hover {
      border-color: var(--chip-color, #6366f1);
      color: var(--chip-color, #a5b4fc);
      background: rgba(99,102,241,0.14);
    }

    .exec-group-chip.active {
      border-color: var(--chip-color, #6366f1);
      color: var(--chip-color, #a5b4fc);
      background: rgba(99,102,241,0.2);
      font-weight: 600;
    }

    .exec-chip-dot {
      width: 7px;
      height: 7px;
      border-radius: 50%;
      flex-shrink: 0;
    }

    .exec-chip-count {
      color: #4a5568;
      font-size: 10px;
    }

    .exec-chip-unassigned {
      border-style: dashed;
    }

    /* ── Exec panel group badge ── */
    .exec-group-badge {
      display: inline-flex;
      align-items: center;
      gap: 4px;
      padding: 1px 6px;
      border-radius: 10px;
      border: 1px solid;
      font-size: 10px;
      font-weight: 600;
      text-transform: uppercase;
      letter-spacing: 0.3px;
      flex-shrink: 0;
    }

    .exec-group-dot {
      width: 6px;
      height: 6px;
      border-radius: 50%;
      flex-shrink: 0;
    }

    .expand-collapse-btns {
      display: flex;
      gap: 8px;
      margin-left: auto;
    }

    .expand-btn {
      font-size: 12px;
      height: 36px;
      line-height: 36px;
      padding: 0 12px;
      color: #94a3b8;
      border-color: rgba(58, 74, 112, 0.6) !important;

      mat-icon {
        font-size: 16px;
        height: 16px;
        width: 16px;
        margin-right: 4px;
      }

      &:hover {
        color: #c084fc;
        border-color: rgba(192, 132, 252, 0.5) !important;
        background: rgba(192, 132, 252, 0.08);
      }
    }

    /* ── Expansion Panels ── */
    .executions-list { display: flex; flex-direction: column; gap: 4px; }

    mat-expansion-panel {
      background: rgba(22, 30, 48, 0.85) !important;
      backdrop-filter: blur(8px);
      border: 1px solid rgba(36, 48, 80, 0.6) !important;
      border-radius: 10px !important;
      margin-bottom: 6px;
      color: #e8eaf6 !important;
      transition: border-color 0.2s, box-shadow 0.2s;

      &:hover {
        border-color: rgba(58, 74, 112, 0.8) !important;
      }
    }

    mat-expansion-panel .mat-expansion-panel-header,
    mat-expansion-panel .mat-expansion-panel-header-title,
    mat-expansion-panel .mat-expansion-panel-header-description,
    mat-expansion-panel .mat-expansion-indicator::after {
      color: #e8eaf6 !important;
    }

    mat-expansion-panel .mat-expansion-panel-body {
      color: #e8eaf6;
    }

    mat-expansion-panel.status-anomaly  { border-left: 4px solid #fb923c; }
    mat-expansion-panel.status-error    { border-left: 4px solid #f87171; }
    mat-expansion-panel.status-ok       { border-left: 4px solid #4ade80; }
    mat-expansion-panel.status-pending  { border-left: 4px solid #60a5fa; }
    mat-expansion-panel.status-no-logs  { border-left: 4px solid #94a3b8; }
    mat-expansion-panel.status-excluded { border-left: 4px solid #a78bfa; }

    .status-icon { margin-right: 12px; font-size: 20px; height: 20px; width: 20px; }
    .icon-ok             { color: #4ade80; }
    .icon-anomalies_found { color: #fb923c; }
    .icon-error          { color: #f87171; }
    .icon-pending        { color: #60a5fa; }
    .icon-no_logs        { color: #94a3b8; }
    .icon-excluded       { color: #a78bfa; }

    .exec-title { display: flex; flex-direction: column; gap: 2px; }

    /* Row 1: flow name + badges inline */
    .exec-title-row1 {
      display: flex;
      align-items: center;
      gap: 6px;
      flex-wrap: wrap;
    }

    /* Row 2: window range + next-run badge */
    .exec-title-row2 {
      display: flex;
      align-items: center;
      gap: 8px;
      flex-wrap: wrap;
    }

    .flow-name { font-weight: 600; font-size: 14px; color: #e8eaf6; }

    .flow-type-badge {
      display: inline-flex;
      align-items: center;
      gap: 3px;
      font-size: 10px;
      font-weight: 700;
      text-transform: uppercase;
      letter-spacing: 0.5px;
      border-radius: 10px;
      padding: 1px 7px;
      width: fit-content;
      cursor: default;
    }

    .flow-type-llm {
      color: #c084fc;
      background: rgba(192,132,252,0.12);
      border: 1px solid rgba(192,132,252,0.3);
    }

    .flow-type-regex {
      color: #fbbf24;
      background: rgba(251,191,36,0.10);
      border: 1px solid rgba(251,191,36,0.3);
    }

    /* LLM model badge — shown in execution header for LLM-type flows */
    .llm-model-badge {
      display: inline-flex;
      align-items: center;
      gap: 3px;
      font-size: 10px;
      font-weight: 600;
      text-transform: none;
      letter-spacing: 0.2px;
      border-radius: 10px;
      padding: 1px 7px;
      width: fit-content;
      cursor: help;
      color: #34d399;
      background: rgba(52, 211, 153, 0.10);
      border: 1px solid rgba(52, 211, 153, 0.28);
      font-family: 'JetBrains Mono', 'Fira Code', monospace;
      max-width: 200px;
      overflow: hidden;
      text-overflow: ellipsis;
      white-space: nowrap;
    }

    .flow-enabled-badge {
      display: inline-flex;
      align-items: center;
      gap: 3px;
      font-size: 10px;
      font-weight: 600;
      text-transform: uppercase;
      letter-spacing: 0.5px;
      color: #f87171;
      background: rgba(239,68,68,0.12);
      border: 1px solid rgba(239,68,68,0.3);
      border-radius: 10px;
      padding: 1px 7px;
      width: fit-content;
      cursor: default;
    }

    .exclusion-badge {
      display: inline-flex;
      align-items: center;
      gap: 3px;
      font-size: 10px;
      font-weight: 700;
      text-transform: uppercase;
      letter-spacing: 0.5px;
      color: #a78bfa;
      background: rgba(167,139,250,0.14);
      border: 1px solid rgba(167,139,250,0.4);
      border-radius: 10px;
      padding: 1px 7px;
      width: fit-content;
      cursor: default;
    }

    .exclusion-row {
      background: rgba(167,139,250,0.07);
      border-left: 3px solid rgba(167,139,250,0.5);
      border-radius: 4px;
      padding: 6px 10px !important;
      margin-top: 4px;
    }

    .exclusion-info {
      color: #c4b5fd;
      font-size: 13px;
      line-height: 1.5;
    }

    .excluded-count-hint {
      font-size: 10px;
      color: #a78bfa;
      margin-left: 2px;
    }

    .stat-item.excluded .stat-value { color: #a78bfa; }
    .stat-item.excluded .stat-label { color: #7c6fcd; }

    .window-range { font-size: 12px; color: #8892b0; font-family: 'JetBrains Mono', monospace; }
    .window-date { margin-left: 4px; opacity: 0.8; }

    .next-run-badge {
      display: inline-flex;
      align-items: center;
      gap: 3px;
      font-size: 11px;
      font-weight: 500;
      color: #67e8f9;
      background: rgba(103,232,249,0.10);
      border: 1px solid rgba(103,232,249,0.25);
      border-radius: 10px;
      padding: 1px 7px;
      margin-top: 1px;
      width: fit-content;
      cursor: default;
    }

    .execute-now-btn {
      display: inline-flex;
      align-items: center;
      gap: 3px;
      font-size: 11px;
      font-weight: 600;
      color: #4ade80;
      background: rgba(74,222,128,0.10);
      border: 1px solid rgba(74,222,128,0.30);
      border-radius: 10px;
      padding: 1px 8px;
      margin-top: 1px;
      width: fit-content;
      cursor: pointer;
      font-family: inherit;
      transition: background 0.15s, border-color 0.15s, color 0.15s, opacity 0.15s;

      &:hover:not(:disabled) {
        background: rgba(74,222,128,0.20);
        border-color: rgba(74,222,128,0.60);
        color: #86efac;
      }

      &:disabled, &.executing {
        opacity: 0.6;
        cursor: not-allowed;
        color: #60a5fa;
        background: rgba(96,165,250,0.10);
        border-color: rgba(96,165,250,0.30);
      }
    }

    .config-btn {
      display: inline-flex;
      align-items: center;
      justify-content: center;
      background: none;
      border: 1px solid rgba(148,163,184,0.25);
      border-radius: 6px;
      color: #64748b;
      padding: 2px 5px;
      margin-top: 1px;
      cursor: pointer;
      font-family: inherit;
      transition: background 0.15s, border-color 0.15s, color 0.15s;

      &:hover {
        background: rgba(167,139,250,0.12);
        border-color: rgba(167,139,250,0.50);
        color: #a78bfa;
      }
    }

    mat-panel-description { display: flex; align-items: center; gap: 12px; flex-wrap: wrap; flex: 0 0 auto; }

    /* Give the title column more room so badges don't wrap to a second line */
    .mat-expansion-panel-header .mat-content {
      overflow: visible;
    }
    .mat-expansion-panel-header mat-panel-title {
      flex: 1 1 60% !important;
      min-width: 0;
    }
    .mat-expansion-panel-header mat-panel-description {
      flex: 0 0 auto !important;
      min-width: 0;
    }

    .status-chip {
      padding: 2px 8px;
      border-radius: 12px;
      font-size: 11px;
      font-weight: 600;
      text-transform: uppercase;
      letter-spacing: 0.5px;
    }

    .chip-ok             { background: rgba(74,222,128,0.18); color: #4ade80; }
    .chip-anomalies_found { background: rgba(251,146,60,0.18);  color: #fb923c; }
    .chip-error          { background: rgba(248,113,113,0.18);   color: #f87171; }
    .chip-pending        { background: rgba(96,165,250,0.18);  color: #60a5fa; }
    .chip-excluded       { background: rgba(167,139,250,0.18); color: #a78bfa; }

    .log-count, .llm-duration, .exec-time {
      display: flex;
      align-items: center;
      gap: 3px;
      font-size: 12px;
      color: #94a3b8;
    }

    .adaptive-window-badge {
      display: flex;
      align-items: center;
      gap: 3px;
      font-size: 11px;
      font-weight: 600;
      color: #fbbf24;
      background: rgba(251,191,36,0.15);
      border: 1px solid rgba(251,191,36,0.35);
      border-radius: 10px;
      padding: 1px 7px;
      cursor: default;
    }

    /* ── Loki structured-metadata badges ── */
    .loki-meta-badge {
      display: inline-flex;
      align-items: center;
      gap: 3px;
      font-size: 10px;
      font-weight: 700;
      text-transform: uppercase;
      letter-spacing: 0.4px;
      border-radius: 10px;
      padding: 1px 7px;
      cursor: default;
    }

    /* findings count – neutral teal */
    .loki-meta-findings {
      color: #67e8f9;
      background: rgba(103,232,249,0.10);
      border: 1px solid rgba(103,232,249,0.25);
    }

    /* max_finding_severity colours */
    .loki-meta-sev-critical { color: #f87171; background: rgba(248,113,113,0.15); border: 1px solid rgba(248,113,113,0.35); }
    .loki-meta-sev-high     { color: #fb923c; background: rgba(251,146,60,0.15);  border: 1px solid rgba(251,146,60,0.35); }
    .loki-meta-sev-medium   { color: #fcd34d; background: rgba(252,211,77,0.15);  border: 1px solid rgba(252,211,77,0.35); }
    .loki-meta-sev-low      { color: #60a5fa; background: rgba(96,165,250,0.15);  border: 1px solid rgba(96,165,250,0.35); }

    /* version – muted purple */
    .loki-meta-version {
      color: #a78bfa;
      background: rgba(167,139,250,0.10);
      border: 1px solid rgba(167,139,250,0.25);
      text-transform: none;
      font-weight: 500;
    }

    .adaptive-row { background: rgba(251,191,36,0.08); border-radius: 6px; padding: 6px 10px; }
    .adaptive-info { font-size: 12px; color: #fcd34d; line-height: 1.5; }

    .exec-detail { padding: 8px 0; display: flex; flex-direction: column; gap: 10px; }

    .detail-row { display: flex; align-items: flex-start; gap: 8px; font-size: 13px; }
    .detail-icon { font-size: 16px; height: 16px; width: 16px; color: #94a3b8; margin-top: 2px; flex-shrink: 0; }

    .llm-model-detail {
      color: #34d399;
      font-family: 'JetBrains Mono', 'Fira Code', monospace;
      font-size: 12px;
    }
    .summary-row { color: #cbd5e1; }
    .summary-text { line-height: 1.5; }
    .error-row { color: #fca5a5; }
    .error-text { font-family: monospace; font-size: 12px; }

    .findings-section { margin-top: 8px; }
    .findings-title {
      display: flex;
      align-items: center;
      gap: 6px;
      margin: 0 0 10px 0;
      font-size: 13px;
      font-weight: 600;
      color: #fb923c;
    }
    .findings-title mat-icon { font-size: 16px; height: 16px; width: 16px; }

    .finding-card {
      background: rgba(255,255,255,0.05);
      border-radius: 6px;
      padding: 10px 12px;
      margin-bottom: 8px;
      border-left: 3px solid #64748b;
    }
    .finding-critical { border-left-color: #f87171; }
    .finding-high     { border-left-color: #fb923c; }
    .finding-medium   { border-left-color: #fcd34d; }
    .finding-low      { border-left-color: #60a5fa; }

    .finding-header { display: flex; align-items: flex-start; gap: 8px; flex-wrap: wrap; }

    .exclude-finding-btn {
      display: inline-flex;
      align-items: center;
      gap: 3px;
      margin-left: auto;
      flex-shrink: 0;
      background: none;
      border: 1px solid rgba(167,139,250,0.35);
      border-radius: 8px;
      padding: 1px 8px;
      font-size: 10px;
      font-weight: 600;
      color: #a78bfa;
      cursor: pointer;
      letter-spacing: 0.3px;
      text-transform: uppercase;
      transition: background 0.15s, border-color 0.15s;
      &:hover { background: rgba(167,139,250,0.15); border-color: rgba(167,139,250,0.6); }
    }

    .severity-badge {
      padding: 1px 6px;
      border-radius: 4px;
      font-size: 10px;
      font-weight: 700;
      flex-shrink: 0;
    }
    .badge-critical { background: rgba(248,113,113,0.25);  color: #f87171; }
    .badge-high     { background: rgba(251,146,60,0.25);   color: #fb923c; }
    .badge-medium   { background: rgba(252,211,77,0.25);   color: #fcd34d; }
    .badge-low      { background: rgba(96,165,250,0.25);   color: #60a5fa; }

    .finding-description { font-size: 13px; line-height: 1.4; color: #cbd5e1; }

    .finding-evidence {
      display: flex;
      align-items: flex-start;
      gap: 4px;
      margin-top: 6px;
      padding: 6px 8px;
      background: rgba(0,0,0,0.25);
      border-radius: 4px;
    }
    .finding-evidence code { font-size: 11px; color: #67e8f9; word-break: break-all; white-space: pre-wrap; }

    .pending-state {
      display: flex;
      flex-direction: column;
      gap: 6px;
      color: #60a5fa;
      font-size: 13px;
    }
    .pending-header {
      display: flex;
      align-items: center;
      gap: 8px;
    }
    .elapsed-badge {
      margin-left: auto;
      font-size: 11px;
      color: #94a3b8;
      font-variant-numeric: tabular-nums;
    }
    .judgment-progress-bar {
      height: 4px;
      background: rgba(96, 165, 250, 0.2);
      border-radius: 2px;
      overflow: hidden;
    }
    .judgment-progress-fill {
      height: 100%;
      background: #60a5fa;
      border-radius: 2px;
      transition: width 0.4s ease;
    }
    .retry-info {
      font-size: 11px;
      color: #f59e0b;
      display: flex;
      align-items: center;
      gap: 4px;
    }

    /* ── Prompt section ── */
    .prompt-section {
      margin-top: 4px;
      border-top: 1px solid rgba(255,255,255,0.08);
      padding-top: 8px;
    }

    .prompt-toggle {
      display: flex;
      align-items: center;
      gap: 6px;
      background: none;
      border: 1px solid rgba(167,139,250,0.35);
      border-radius: 6px;
      color: #a78bfa;
      font-size: 12px;
      font-weight: 500;
      padding: 4px 10px;
      cursor: pointer;
      transition: background 0.15s, border-color 0.15s;
    }

    .prompt-toggle:hover {
      background: rgba(167,139,250,0.12);
      border-color: rgba(167,139,250,0.65);
      color: #c4b5fd;
    }

    .prompt-toggle mat-icon {
      font-size: 16px;
      height: 16px;
      width: 16px;
    }

    .prompt-char-count {
      font-size: 11px;
      color: #64748b;
      margin-left: 2px;
    }

    .prompt-content {
      margin-top: 8px;
      background: #0d1117;
      border: 1px solid #30363d;
      border-radius: 6px;
      overflow: auto;
      max-height: 400px;
    }

    .prompt-text {
      margin: 0;
      padding: 12px;
      font-family: 'JetBrains Mono', 'Fira Code', 'Cascadia Code', 'Consolas', monospace;
      font-size: 12px;
      line-height: 1.6;
      color: #e2e8f0;
      white-space: pre-wrap;
      word-break: break-word;
    }

    /* ── LLM Response section ── */
     .response-section {
      margin-top: 4px;
      border-top: 1px solid rgba(255,255,255,0.08);
      padding-top: 8px;
    }

    .judgment-log-results {
      margin-top: 12px;
    }

    .log-line-panel {
      margin-bottom: 6px;
      background: rgba(255,255,255,0.04) !important;
      border: 1px solid rgba(255,255,255,0.1) !important;
      border-radius: 8px !important;
    }

    .log-line-panel.log-ok {
      border-color: rgba(52,211,153,0.3) !important;
    }

    .log-line-panel.log-failure {
      border-color: rgba(239,68,68,0.3) !important;
    }

    .log-line-title {
      display: flex;
      align-items: center;
      gap: 8px;
      font-weight: 600;
      color: #e2e8f0;
    }

    .log-status-icon {
      font-size: 18px;
      width: 18px;
      height: 18px;
    }

    .log-line-panel.log-ok .log-status-icon { color: #34d399; }
    .log-line-panel.log-failure .log-status-icon { color: #ef4444; }

    .log-model-badge {
      font-size: 11px;
      font-weight: 400;
      color: #94a3b8;
      background: rgba(255,255,255,0.07);
      padding: 2px 6px;
      border-radius: 4px;
    }

    .similarity-badge {
      font-size: 12px;
      font-weight: 600;
      padding: 2px 8px;
      border-radius: 4px;
    }

    .similarity-badge.sim-ok {
      color: #34d399;
      background: rgba(52,211,153,0.1);
    }

    .similarity-badge.sim-fail {
      color: #ef4444;
      background: rgba(239,68,68,0.1);
    }

    .response-toggle {
      display: flex;
      align-items: center;
      gap: 6px;
      background: none;
      border: 1px solid rgba(52,211,153,0.35);
      border-radius: 6px;
      color: #34d399;
      font-size: 12px;
      font-weight: 500;
      padding: 4px 10px;
      cursor: pointer;
      transition: background 0.15s, border-color 0.15s;
    }

    .response-toggle:hover {
      background: rgba(52,211,153,0.12);
      border-color: rgba(52,211,153,0.65);
      color: #6ee7b7;
    }

    .response-toggle mat-icon {
      font-size: 16px;
      height: 16px;
      width: 16px;
    }

    .response-content {
      margin-top: 8px;
      background: #0d1117;
      border: 1px solid #1a3a2a;
      border-radius: 6px;
      overflow: auto;
      max-height: 400px;
    }

    .response-text {
      margin: 0;
      padding: 12px;
      font-family: 'JetBrains Mono', 'Fira Code', 'Cascadia Code', 'Consolas', monospace;
      font-size: 12px;
      line-height: 1.6;
      color: #a7f3d0;
      white-space: pre-wrap;
      word-break: break-word;
    }

    /* ── Loki Payload section ── */
    .loki-payload-section {
      margin-top: 4px;
      border-top: 1px solid rgba(255,255,255,0.08);
      padding-top: 8px;
    }

    .loki-payload-toggle {
      display: flex;
      align-items: center;
      gap: 6px;
      background: none;
      border: 1px solid rgba(245,166,35,0.35);
      border-radius: 6px;
      color: #f5a623;
      font-size: 12px;
      font-weight: 500;
      padding: 4px 10px;
      cursor: pointer;
      transition: background 0.15s, border-color 0.15s;
    }

    .loki-payload-toggle:hover {
      background: rgba(245,166,35,0.12);
      border-color: rgba(245,166,35,0.65);
      color: #fbbf24;
    }

    .loki-payload-toggle mat-icon {
      font-size: 16px;
      height: 16px;
      width: 16px;
    }

    .loki-payload-content {
      margin-top: 8px;
      background: #0d1117;
      border: 1px solid #2a2010;
      border-radius: 6px;
      overflow: auto;
      max-height: 400px;
    }

    .loki-payload-text {
      margin: 0;
      padding: 12px;
      font-family: 'JetBrains Mono', 'Fira Code', 'Cascadia Code', 'Consolas', monospace;
      font-size: 12px;
      line-height: 1.6;
      color: #fde68a;
      white-space: pre-wrap;
      word-break: break-word;
    }

    .spin { animation: spin 1.5s linear infinite; }
    @keyframes spin { from { transform: rotate(0deg); } to { transform: rotate(360deg); } }

    .empty-state {
      text-align: center;
      padding: 60px 24px;
      color: #4a5568;
      background: rgba(22, 30, 48, 0.5);
      border-radius: 16px;
      border: 1px solid rgba(36, 48, 80, 0.4);
      margin-top: 24px;
    }
    .empty-state mat-icon {
      font-size: 64px;
      height: 64px;
      width: 64px;
      opacity: 0.25;
      margin-bottom: 16px;
      color: #c084fc;
      filter: drop-shadow(0 0 12px rgba(192, 132, 252, 0.3));
    }
    .empty-state h3 { margin: 0 0 8px 0; font-size: 18px; color: #8892b0; font-weight: 600; }
    .empty-state p { margin: 4px 0; font-size: 14px; color: #8892b0; }
    .empty-state .hint { font-size: 12px; opacity: 0.7; max-width: 400px; margin: 8px auto 0; }
  `]
})
export class AgentsComponent implements OnInit, OnDestroy {

  executions: FlowExecution[] = [];
  connected = false;

  /** Map of flow name → enabled flag (from management API). */
  flowEnabled: Record<string, boolean> = {};

  /** Map of flow name → group name (from management API). */
  flowGroup: Record<string, string | null> = {};

  /** All defined groups. */
  groups: FlowGroupDto[] = [];

  /** Currently selected flow name for filtering; empty string = show all. */
  selectedFlow = '';

  /** Group names currently selected for filtering. Empty = show all. */
  selectedGroupFilters: Set<string | null> = new Set();

  /** Tracks which execution IDs have their prompt section expanded. */
  promptVisible: Record<string, boolean> = {};

  /** Tracks which execution IDs have their LLM response section expanded. */
  responseVisible: Record<string, boolean> = {};
  logSectionVisible: Record<string, boolean> = {};
  comparisonResponseVisible: Record<string, boolean> = {};

  /** Tracks which execution IDs have their Loki payload section expanded. */
  lokiVisible: Record<string, boolean> = {};

  /** Tracks which flows are currently being manually executed (to disable the button). */
  executingFlows: Record<string, boolean> = {};

  /**
   * Tracks the expanded/collapsed state of each execution panel.
   * If an ID is absent, the default (expand anomalies/errors) applies.
   */
  panelExpandedState: Record<string, boolean> = {};

  /** Map of flow name → next execution epoch millis (from backend schedule endpoint). */
  flowSchedule: Record<string, number> = {};

  private eventSource: EventSource | null = null;
  private scheduleInterval: ReturnType<typeof setInterval> | null = null;

  /** Elapsed-seconds counter per execution ID (for PENDING/IN_PROGRESS executions). */
  pendingElapsed: Map<string, number> = new Map();
  /** setInterval handles for elapsed-time timers keyed by execution ID. */
  private pendingIntervals: Map<string, ReturnType<typeof setInterval>> = new Map();

  constructor(
    private readonly cdr: ChangeDetectorRef,
    private readonly http: HttpClient,
    private readonly agentManagementService: AgentManagementService,
    private readonly router: Router,
    private readonly route: ActivatedRoute,
    private readonly dialog: MatDialog,
  ) {}

  /** Unique sorted list of flow names seen in the execution history. */
  get flowNames(): string[] {
    const names = new Set(this.executions.map(e => e.flowName));
    return Array.from(names).sort((a, b) => a.localeCompare(b));
  }

  /** Executions filtered by the selected flow and/or group (or all if none selected). */
  get filteredExecutions(): FlowExecution[] {
    let result = this.executions;
    if (this.selectedFlow) {
      result = result.filter(e => e.flowName === this.selectedFlow);
    }
    if (this.selectedGroupFilters.size > 0) {
      result = result.filter(e => {
        const g = this.flowGroup[e.flowName] ?? null;
        return this.selectedGroupFilters.has(g);
      });
    }
    return result;
  }

  /** Unique flow groups present in current executions. */
  get executionGroups(): Array<FlowGroupDto & { count: number }> {
    const groupCounts = new Map<string | null, number>();
    for (const exec of this.executions) {
      const g = this.flowGroup[exec.flowName] ?? null;
      groupCounts.set(g, (groupCounts.get(g) ?? 0) + 1);
    }
    const result: Array<FlowGroupDto & { count: number }> = [];
    for (const g of this.groups) {
      const count = groupCounts.get(g.name) ?? 0;
      if (count > 0) result.push({ ...g, count });
    }
    return result;
  }

  hasUngroupedExecutions(): boolean {
    return this.executions.some(e => !this.flowGroup[e.flowName]);
  }

  ungroupedExecutionCount(): number {
    return this.executions.filter(e => !this.flowGroup[e.flowName]).length;
  }

  toggleGroupFilter(groupName: string | null): void {
    console.log('toggleGroupFilter called:', groupName, 'current filters:', Array.from(this.selectedGroupFilters));
    const next = new Set(this.selectedGroupFilters);
    if (next.has(groupName)) {
      next.delete(groupName);
    } else {
      next.add(groupName);
    }
    this.selectedGroupFilters = next;
    this.cdr.markForCheck();
  }

  clearGroupFilters(): void {
    this.selectedGroupFilters = new Set();
    this.cdr.markForCheck();
  }

  isGroupFilterActive(groupName: string | null): boolean {
    return this.selectedGroupFilters.has(groupName);
  }

  getGroupColor(groupName: string | null | undefined): string {
    if (!groupName) return '#64748b';
    const g = this.groups.find(x => x.name === groupName);
    return g?.color || '#6366f1';
  }

  getFlowGroupName(flowName: string): string | null {
    return this.flowGroup[flowName] ?? null;
  }

  /** Count of executions for a specific flow name. */
  executionCountForFlow(name: string): number {
    return this.executions.filter(e => e.flowName === name).length;
  }

  get anomalyCount(): number  { return this.filteredExecutions.filter(e => e.status === 'ANOMALIES_FOUND').length; }
  get errorCount(): number    { return this.filteredExecutions.filter(e => e.status === 'ERROR').length; }
  get pendingCount(): number  { return this.filteredExecutions.filter(e => e.status === 'PENDING' || e.status === 'IN_PROGRESS').length; }
  get noLogsCount(): number   { return this.filteredExecutions.filter(e => e.status === 'NO_LOGS').length; }
  get excludedCount(): number { return this.filteredExecutions.filter(e => e.status === 'EXCLUDED').length; }

  ngOnInit(): void {
    this.connectSse();
    this.loadSchedule();
    this.loadFlowConfigs();
    this.loadGroups();
    this.route.queryParamMap.subscribe(params => {
      const flow = params.get('flow');
      if (flow) {
        this.selectedFlow = flow;
        this.cdr.markForCheck();
      }
    });
    // Refresh schedule every 10 seconds so the "Next run" time stays current
    this.scheduleInterval = setInterval(() => {
      this.loadSchedule();
      this.cdr.markForCheck();
    }, 10_000);
  }

  ngOnDestroy(): void {
    this.disconnectSse();
    if (this.scheduleInterval !== null) {
      clearInterval(this.scheduleInterval);
      this.scheduleInterval = null;
    }
    this.pendingIntervals.forEach(h => clearInterval(h));
    this.pendingIntervals.clear();
    this.pendingElapsed.clear();
  }

  trackById(_: number, exec: FlowExecution): string { return exec.id; }

  /** Returns true if this execution is the most recent one for its flow in the filtered list. */
  isLatestForFlow(exec: FlowExecution): boolean {
    const first = this.filteredExecutions.find(e => e.flowName === exec.flowName);
    return first?.id === exec.id;
  }

  statusIcon(status: string): string {
    switch (status) {
      case 'OK':              return 'check_circle';
      case 'ANOMALIES_FOUND': return 'warning';
      case 'ERROR':           return 'error';
      case 'PENDING':         return 'sync';
      case 'NO_LOGS':         return 'inbox';
      case 'EXCLUDED':        return 'block';
      default:                return 'help';
    }
  }

  statusLabel(status: string): string {
    switch (status) {
      case 'OK':              return 'OK';
      case 'ANOMALIES_FOUND': return 'Anomalies Found';
      case 'ERROR':           return 'Error';
      case 'PENDING':         return 'Pending';
      case 'NO_LOGS':         return 'No Logs';
      case 'EXCLUDED':        return 'Excluded';
      default:                return status;
    }
  }

  /** Build the tooltip text for the Exclusion! badge. */
  exclusionTooltip(exec: FlowExecution): string {
    const count = exec.excludedLineCount ?? 0;
    const rules = exec.matchedExclusions?.length
        ? exec.matchedExclusions.join(' | ')
        : 'unknown rule';
    const suffix = exec.status === 'EXCLUDED'
        ? ' – all lines excluded, analysis and Loki push skipped.'
        : ' – remaining lines were analysed normally.';
    return `${count} log line(s) suppressed by exclusion rule(s): ${rules}${suffix}`;
  }

  navigateToConfig(flowName: string): void {
    this.router.navigate(['/agents/manage', flowName], {
      queryParams: { from: '/agents' },
    });
  }

  /**
   * Navigate to the flow's config page with the exclusions section pre-filled
   * from a finding's evidence.
   *
   * Pattern strategy:
   *   - Take the first line of the evidence block (everything before the second '\n').
   *   - Strip the leading timestamp bracket "[2026-…Z] " so the pattern matches the
   *     actual log message content, not the timestamp wrapper added by Orbit.
   *   - Truncate to 120 chars so the URL stays reasonable.
   *   - Always default to "contains" — evidence lines are never exact full messages.
   */
  excludeFromFinding(exec: FlowExecution, finding: FlowFinding): void {
    const evidence = (finding.evidence ?? '').trim();
    // Take only the first evidence line (findings can have 2-3 sample lines)
    const firstLine = evidence.split('\n')[0].trim();

    // Strip the Orbit-added "[timestamp] " prefix so the pattern targets the raw message
    // Format is: [2026-08-26T13:24:29.411Z] <actual message>
    const stripped = firstLine.replace(/^\[\d{4}-\d{2}-\d{2}T[\d:.]+Z\]\s*/, '').trim();

    // Truncate to keep URLs short; user will refine in the form
    const pattern = (stripped || firstLine).substring(0, 120);

    this.router.navigate(
      ['/agents/manage', exec.flowName],
      { queryParams: { exclusionPattern: pattern, exclusionMatch: 'contains', scrollTo: 'exclusions', from: '/agents' } }
    );
  }

  confirmClearAll(): void {
    const ref = this.dialog.open(ConfirmClearDialogComponent, {
      data: { title: 'Clear execution list?', body: 'The displayed execution history will be cleared (local view only — backend data is not affected).' } satisfies ConfirmClearData,
      width: '420px',
    });
    ref.afterClosed().subscribe((confirmed: boolean) => {
      if (confirmed) this.clearAll();
    });
  }

  clearAll(): void {
    this.executions = [];
    this.selectedFlow = '';
    this.promptVisible = {};
    this.responseVisible = {};
    this.lokiVisible = {};
    this.panelExpandedState = {};
    this.cdr.markForCheck();
    this.logSectionVisible = {};
  }

  /**
   * Trigger an immediate execution of the given flow.
   * Disables the button while the request is in-flight (the actual execution
   * is async on the backend, so we re-enable after 3 s to avoid a stuck button).
   */
  executeNow(flowName: string): void {
    if (this.executingFlows[flowName]) return;
    this.executingFlows = { ...this.executingFlows, [flowName]: true };
    this.cdr.markForCheck();

    this.agentManagementService.executeNow(flowName).subscribe({
      next: () => {
        // Re-enable after a short delay so the user sees the "Running…" state
        setTimeout(() => {
          this.executingFlows = { ...this.executingFlows, [flowName]: false };
          this.cdr.markForCheck();
        }, 3000);
      },
      error: () => {
        this.executingFlows = { ...this.executingFlows, [flowName]: false };
        this.cdr.markForCheck();
      },
    });
  }

  togglePrompt(execId: string): void {
    this.promptVisible = { ...this.promptVisible, [execId]: !this.promptVisible[execId] };
    this.cdr.markForCheck();
  }

  toggleResponse(execId: string): void {
    this.responseVisible = { ...this.responseVisible, [execId]: !this.responseVisible[execId] };
    this.cdr.markForCheck();
  }

  toggleLoki(execId: string): void {
    this.lokiVisible = { ...this.lokiVisible, [execId]: !this.lokiVisible[execId] };
    this.cdr.markForCheck();
  }


  toggleLogSection(execId: string, logIndex: number, section: string): void {
    const key = `${execId}-${logIndex}-${section}`;
    this.logSectionVisible = { ...this.logSectionVisible, [key]: !this.logSectionVisible[key] };
    this.cdr.markForCheck();
  }
  /**
   * Extract the Loki structured-metadata map from the stored lokiPayload JSON.
   *
   * The payload shape is:
   * {"streams":[{"stream":{...labels},"values":[["<ns>","<body>",{...metadata}]]}]}
   *
   * Returns the metadata object (Record<string,string>) or null if unavailable.
   * Result is memoised per execution ID to avoid repeated JSON.parse on every CD cycle.
   */
  private readonly _lokiMetaCache = new Map<string, Record<string, string> | null>();

  lokiMeta(exec: FlowExecution): Record<string, string> | null {
    if (!exec.lokiPayload) return null;
    if (this._lokiMetaCache.has(exec.id)) return this._lokiMetaCache.get(exec.id)!;
    try {
      const parsed = JSON.parse(exec.lokiPayload);
      const values: unknown[] = parsed?.streams?.[0]?.values?.[0];
      // values[2] is the structured-metadata map (Loki 3.x three-element tuple)
      const meta = (Array.isArray(values) && values.length >= 3 && typeof values[2] === 'object')
        ? values[2] as Record<string, string>
        : null;
      this._lokiMetaCache.set(exec.id, meta);
      return meta;
    } catch {
      this._lokiMetaCache.set(exec.id, null);
      return null;
    }
  }

  onFlowFilterChange(): void {
    this.cdr.markForCheck();
  }

  clearFilter(): void {
    this.selectedFlow = '';
    this.cdr.markForCheck();
  }

  /** Returns whether a given panel should be expanded. */
  isPanelExpanded(exec: FlowExecution): boolean {
    if (exec.id in this.panelExpandedState) {
      return this.panelExpandedState[exec.id] as boolean;
    }
    // Default: always collapsed – user expands manually
    return false;
  }

  onPanelOpened(execId: string): void {
    this.panelExpandedState = { ...this.panelExpandedState, [execId]: true };
  }

  onPanelClosed(execId: string): void {
    this.panelExpandedState = { ...this.panelExpandedState, [execId]: false };
  }

  expandAll(): void {
    const next: Record<string, boolean> = {};
    for (const exec of this.filteredExecutions) {
      next[exec.id] = true;
    }
    this.panelExpandedState = next;
    this.cdr.markForCheck();
  }

  collapseAll(): void {
    const next: Record<string, boolean> = {};
    for (const exec of this.filteredExecutions) {
      next[exec.id] = false;
    }
    this.panelExpandedState = next;
    this.cdr.markForCheck();
  }

  /** Load flow configs to get enabled/disabled state and group per flow. */
  loadFlowConfigs(): void {
    this.http.get<Array<{ name: string; enabled: boolean; group?: string | null }>>('/api/agents/manage/flows').subscribe({
      next: (flows) => {
        const enabledMap: Record<string, boolean> = {};
        const groupMap: Record<string, string | null> = {};
        for (const f of flows) {
          enabledMap[f.name] = f.enabled;
          groupMap[f.name] = f.group ?? null;
        }
        this.flowEnabled = enabledMap;
        this.flowGroup = groupMap;
        this.cdr.markForCheck();
      },
      error: () => {} // non-critical – badge just won't show
    });
  }

  loadGroups(): void {
    this.agentManagementService.listGroups().subscribe({
      next: (groups) => {
        this.groups = groups ?? [];
        this.cdr.markForCheck();
      },
      error: () => { this.groups = []; },
    });
  }

  loadSchedule(): void {
    this.http.get<Record<string, number>>('/api/agents/schedule').subscribe({
      next: (schedule) => {
        this.flowSchedule = schedule;
        this.cdr.markForCheck();
      },
      error: () => {}
    });
  }

  /**
   * Returns a human-readable label for the next scheduled run of a flow.
   * Shows "HH:mm:ss" if the next run is today, or "in Xs" for very short intervals.
   * Returns null if no schedule data is available for the flow.
   */
  nextRunLabel(flowName: string): string | null {
    const nextMs = this.flowSchedule[flowName];
    if (!nextMs) return null;
    const now = Date.now();
    const diffMs = nextMs - now;
    if (diffMs <= 0) return 'now';
    const diffSec = Math.round(diffMs / 1000);
    if (diffSec < 60) return `in ${diffSec}s`;
    const date = new Date(nextMs);
    const hh = date.getHours().toString().padStart(2, '0');
    const mm = date.getMinutes().toString().padStart(2, '0');
    const ss = date.getSeconds().toString().padStart(2, '0');
    return `${hh}:${mm}:${ss}`;
  }

  // ── SSE ───────────────────────────────────────────────────────────────────

  private connectSse(): void {
    this.disconnectSse();

    const url = '/api/agents/executions/stream';
    this.eventSource = new EventSource(url);

    this.eventSource.addEventListener('execution', (event: MessageEvent) => {
      try {
        const exec: FlowExecution = JSON.parse(event.data);
        this.upsertExecution(exec);
        this.cdr.markForCheck();
      } catch (e) {
        console.warn('Failed to parse execution event:', e);
      }
    });

    this.eventSource.onopen = () => {
      this.connected = true;
      this.cdr.markForCheck();
    };

    this.eventSource.onerror = () => {
      this.connected = false;
      this.cdr.markForCheck();
      setTimeout(() => this.connectSse(), 5000);
    };
  }

  private disconnectSse(): void {
    if (this.eventSource) {
      this.eventSource.close();
      this.eventSource = null;
    }
  }

  private upsertExecution(exec: FlowExecution): void {
    const isActive = exec.status === 'PENDING' || exec.status === 'IN_PROGRESS';

    // Start an elapsed-time ticker when an execution first becomes PENDING/IN_PROGRESS.
    if (isActive && !this.pendingIntervals.has(exec.id)) {
      this.pendingElapsed.set(exec.id, 0);
      const handle = setInterval(() => {
        this.pendingElapsed.set(exec.id, (this.pendingElapsed.get(exec.id) ?? 0) + 1);
        this.cdr.markForCheck();
      }, 1000);
      this.pendingIntervals.set(exec.id, handle);
    }

    // Stop the timer when the execution reaches a terminal state.
    if (!isActive && this.pendingIntervals.has(exec.id)) {
      clearInterval(this.pendingIntervals.get(exec.id)!);
      this.pendingIntervals.delete(exec.id);
      this.pendingElapsed.delete(exec.id);
    }

    const idx = this.executions.findIndex(e => e.id === exec.id);
    if (idx >= 0) {
      this.executions = [
        ...this.executions.slice(0, idx),
        exec,
        ...this.executions.slice(idx + 1),
      ];
    } else {
      this.executions = [exec, ...this.executions];
      if (this.executions.length > 100) {
        this.executions = this.executions.slice(0, 100);
      }
    }
  }
}
