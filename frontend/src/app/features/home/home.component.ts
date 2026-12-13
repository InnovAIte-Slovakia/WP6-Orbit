import { Component, OnInit, OnDestroy, ChangeDetectionStrategy, ChangeDetectorRef } from '@angular/core';
import { CommonModule } from '@angular/common';
import { FormsModule } from '@angular/forms';
import { HttpClient } from '@angular/common/http';
import { Router, RouterLink } from '@angular/router';
import { MatButtonModule } from '@angular/material/button';
import { MatIconModule } from '@angular/material/icon';
import { MatMenuModule } from '@angular/material/menu';
import { MatProgressSpinnerModule } from '@angular/material/progress-spinner';
import { MatTooltipModule } from '@angular/material/tooltip';
import { MatTabsModule } from '@angular/material/tabs';
import { interval, Subscription, merge } from 'rxjs';
import { switchMap, startWith } from 'rxjs/operators';
import { AgentManagementService, AgentFlowDto } from '../../services/agent-management.service';
import {
  MonitoringService,
  MonitoringEntry,
  MonitoringLevel,
  MonitoringSource,
} from '../../services/monitoring.service';
import { LlmTaskService } from '../../services/llm-task.service';
import { AuthFetchService, LLM_PERMISSION_MESSAGE } from '../../services/auth-fetch.service';

const LOKI_ALL_LEVELS: MonitoringLevel[] = ['ERROR', 'WARNING', 'INFO', 'DEBUG', 'TRACE', 'UNKNOWN'];
import { LlmWebSocketService } from '../../services/llm-websocket.service';

// ── Interfaces ────────────────────────────────────────────────────────────────

interface LlmModelStats {
  totalCalls: number;
  successCalls: number;
  errorCalls: number;
  callsPerMinute: number;
  avgDurationMs: number;
}

interface LlmModelInfo {
  name: string;
  status: 'PENDING' | 'UP' | 'DOWN';
  errorMessage?: string;
  stats?: LlmModelStats;
}

interface ImageTags {
  backend: string;
  frontend: string;
}

interface DbDataSourceHealth {
  status: 'PENDING' | 'UP' | 'DOWN';
  checkedAt?: string;
  errorMessage?: string;
}

interface AppStatus {
  application: string;
  version: string;
  status: string;
  timestamp: string;
  imageTags?: ImageTags;
  llm: {
    activeModel: string;
    /** The user-configured primary model. May differ from activeModel when auto-switched. */
    primaryModel?: string;
    /** True when the system auto-switched away from the primary model because it was DOWN. */
    autoSwitched?: boolean;
    models: LlmModelInfo[];
    /** Aggregate stats across all models. */
    aggregateStats?: LlmModelStats;
  };
  dataSources?: {
    litellmPostgres?: DbDataSourceHealth;
  };
  agentConfig?: {
    /** Active persistence mode: 'git' or 'runtime-persistence'. */
    persistenceMode: 'git' | 'runtime-persistence';
  };
}

interface GenericApiResponse {
  success: boolean;
  message?: string;
  data?: AppStatus;
}

// ── Environment Health Summary interfaces ─────────────────────────────────────

interface LogSourceCard {
  sourceName: string;
  sourceContext: string | null;
  vitality: number;
  state: 'ALIVE' | 'NOISY' | 'TROUBLED' | 'SILENT' | 'UNKNOWN';
  trend: string[];
  trendDirection: 'improving' | 'worsening' | 'stable' | null;
  lastSeenAt: string | null;
  lastSeenAtMillis: number;
  lastAnomalyAt: string | null;
  totalLogLines: number;
  errorLogLines: number;
  anomalyWindowCount: number;
  totalWindowCount: number;
  lastFinding: string | null;
  lastFindingFlow: string | null;
  maxSeverityRecent: string | null;
  topPattern: string | null;
  topPatternCount: number;
  topPatternBenign: boolean;
  labels: Record<string, string> | null;
  errorRate: number | null;
  anomalyRate: number | null;
  stateReason: string | null;
  contributingFlows: string[] | null;
}

interface EnvironmentSummary {
  sources: LogSourceCard[];
  computedAt: string;
  totalSources: number;
  aliveCount: number;
  noisyCount: number;
  troubledCount: number;
  silentCount: number;
}

// ── Agent Flow Stats ──────────────────────────────────────────────────────────

/** Per-flow stat snapshot returned by GET /api/agents/flow-stats */
interface FlowStat {
  flowName: string;
  flowType: string;
  source: string;
  totalExecutions: number;
  okCount: number;
  anomaliesFoundCount: number;
  errorCount: number;
  noLogsCount: number;
  lokiEntriesTotal: number;
  lokiEntriesPerMinute: number;
  /** Epoch-ms of the most recent execution (0 = none yet). */
  lastExecutedAtMillis: number;
  /** Epoch-ms of the most recent ANOMALIES_FOUND execution (0 = none). */
  lastAnomalyAtMillis: number;
  /** Hex color stored in agents.yml for this flow. Null when not configured. */
  color?: string | null;
}

interface FlowFinding {
  severity: 'critical' | 'high' | 'medium' | 'low';
  description: string;
  evidence?: string;
}

interface HomeFlowExecution {
  id: string;
  flowName: string;
  windowFrom: string;
  windowTo: string;
  executedAt: string;
  executedAtMillis: number;
  logLineCount: number;
  status: 'PENDING' | 'IN_PROGRESS' | 'OK' | 'ANOMALIES_FOUND' | 'ERROR' | 'NO_LOGS' | 'EXCLUDED';
  summary?: string;
  findings?: FlowFinding[];
  errorMessage?: string;
  llmModel?: string;
  llmDurationMs?: number;
}

/** One sample point for the flow chart (one poll snapshot). */
interface FlowChartPoint {
  ts: number;
  /** lokiEntriesPerMinute keyed by flowName */
  byFlow: Record<string, number>;
  /** sum across all flows */
  total: number;
}

// ── LLM Chart ─────────────────────────────────────────────────────────────────

/** One data point recorded from a single status poll. */
interface LlmChartPoint {
  /** Wall-clock epoch ms when this sample was taken. */
  ts: number;
  /** calls/min for each model, keyed by model name. */
  byModel: Record<string, number>;
  /** Aggregate calls/min across all models. */
  total: number;
}

// ── Exclusions ────────────────────────────────────────────────────────────────

/** A single exclusion rule extracted from a flow config, enriched with its flow name. */
interface ExclusionRow {
  flowName: string;
  flowEnabled: boolean;
  match: string;    // 'contains' | 'equals'
  pattern: string;
  reason: string;
}

// ── Component ─────────────────────────────────────────────────────────────────

@Component({
  selector: 'app-home',
  standalone: true,
  changeDetection: ChangeDetectionStrategy.OnPush,
  imports: [
    CommonModule,
    FormsModule,
    MatButtonModule,
    MatIconModule,
    MatProgressSpinnerModule,
    MatTooltipModule,
    MatTabsModule,
    MatMenuModule,
    RouterLink,
  ],
  template: `
    <div class="home-container">
    
      <!-- ── Hero: Jupiter Ring + ORBIT Logo ──────────────────────────────── -->
      <div class="hero-section">
        <!-- Jupiter ring SVG (perspective ellipse rings) -->
        <div class="jupiter-ring-wrap">
          <svg class="jupiter-ring-svg" viewBox="0 0 320 160" xmlns="http://www.w3.org/2000/svg">
            <defs>
              <linearGradient id="ringGradient" x1="0%" y1="0%" x2="100%" y2="0%">
                <stop offset="0%"   stop-color="#8b6020" stop-opacity="0.2"/>
                <stop offset="20%"  stop-color="#c8922a" stop-opacity="0.8"/>
                <stop offset="45%"  stop-color="#f0c060" stop-opacity="1"/>
                <stop offset="55%"  stop-color="#e8a83a" stop-opacity="0.9"/>
                <stop offset="80%"  stop-color="#c8922a" stop-opacity="0.6"/>
                <stop offset="100%" stop-color="#8b6020" stop-opacity="0.1"/>
              </linearGradient>
              <linearGradient id="ringGradientInner" x1="0%" y1="0%" x2="100%" y2="0%">
                <stop offset="0%"   stop-color="#7c3aed" stop-opacity="0.1"/>
                <stop offset="30%"  stop-color="#9d5cf0" stop-opacity="0.6"/>
                <stop offset="50%"  stop-color="#c084fc" stop-opacity="0.8"/>
                <stop offset="70%"  stop-color="#9d5cf0" stop-opacity="0.5"/>
                <stop offset="100%" stop-color="#7c3aed" stop-opacity="0.05"/>
              </linearGradient>
            </defs>
            <!-- Dust ring (outermost, faint) -->
            <ellipse class="ring-dust" cx="160" cy="80" rx="148" ry="38"/>
            <!-- Outer main ring band -->
            <ellipse class="ring-outer" cx="160" cy="80" rx="130" ry="32"/>
            <!-- Cassini division gap -->
            <ellipse class="ring-gap" cx="160" cy="80" rx="112" ry="27"/>
            <!-- Inner ring band (violet) -->
            <ellipse class="ring-inner" cx="160" cy="80" rx="100" ry="24"/>
          </svg>
        </div>
    
        <div class="orbit-logo">ORBIT</div>
        <div class="orbit-subtitle">InnovAIte Platform</div>
      </div>
    
      <!-- ── Top cards row: System Status + Exclusions ─────────────────── -->
      <div class="top-cards-row">
    
        <!-- ── System Status Card ──────────────────────────────────────────── -->
        <div class="status-card">
          <h2>
            <mat-icon style="vertical-align: middle; margin-right: 8px;">info</mat-icon>
            System Status
          </h2>
    
          @if (loading) {
            <div style="text-align: center; padding: 24px;">
              <mat-spinner diameter="40" style="margin: 0 auto;"></mat-spinner>
              <p style="color: #546e7a; margin-top: 12px;">Checking status...</p>
            </div>
          } @else if (status) {
            <div style="display: flex; flex-direction: column; gap: 12px;">
              <div class="status-row">
                <span class="status-label">Application</span>
                <span class="status-value">{{ status.application }}</span>
              </div>
              <div class="status-row">
                <span class="status-label">Backend</span>
                <span class="status-indicator">
                  <span class="status-dot status-up"></span>
                  <span>Running</span>
                </span>
              </div>
              @if (status.imageTags) {
                <div class="status-row">
                  <span class="status-label">Backend tag</span>
                  <span class="status-value tag-value">
                    <span class="tag-hash">#</span>{{ status.imageTags.backend }}
                  </span>
                </div>
                <div class="status-row">
                  <span class="status-label">Frontend tag</span>
                  <span class="status-value tag-value">
                    <span class="tag-hash">#</span>{{ status.imageTags.frontend }}
                  </span>
                </div>
              }
              @if (status.agentConfig) {
                <div class="status-row">
                  <span class="status-label">Config persistence</span>
                  <span class="status-value">
                    @if (status.agentConfig.persistenceMode === 'runtime-persistence') {
                      <span style="display:inline-flex;align-items:center;gap:4px;">
                        <mat-icon style="font-size:14px;height:14px;width:14px;color:#34d399;">save</mat-icon>
                        <span style="color:#34d399;font-weight:600;">runtime-persistence</span>
                      </span>
                    } @else {
                      <span style="display:inline-flex;align-items:center;gap:4px;">
                        <mat-icon style="font-size:14px;height:14px;width:14px;color:#94a3b8;">source</mat-icon>
                        <span style="color:#94a3b8;">git</span>
                      </span>
                    }
                  </span>
                </div>
              }
            </div>
    
            <!-- ── Data Sources ───────────────────────────────────────────── -->
            @if (status.dataSources) {
              <div class="models-section">
                <div class="models-header">
                  <mat-icon style="font-size:16px;height:16px;width:16px;vertical-align:middle;margin-right:6px;">storage</mat-icon>
                  Data Sources
                </div>
                <div class="models-list">
                  @if (status.dataSources.litellmPostgres) {
                    <div class="model-row">
                      <span class="model-dot"
                        [class.dot-up]="status.dataSources.litellmPostgres.status === 'UP'"
                        [class.dot-down]="status.dataSources.litellmPostgres.status === 'DOWN'"
                        [class.dot-pending]="status.dataSources.litellmPostgres.status === 'PENDING'"
                          [matTooltip]="status.dataSources.litellmPostgres.status === 'DOWN' && status.dataSources.litellmPostgres.errorMessage
                            ? status.dataSources.litellmPostgres.errorMessage
                            : status.dataSources.litellmPostgres.status">
                      </span>
                      <span class="model-name">LiteLLM PostgreSQL</span>
                      <span class="model-status-label"
                        [class.label-up]="status.dataSources.litellmPostgres.status === 'UP'"
                        [class.label-down]="status.dataSources.litellmPostgres.status === 'DOWN'"
                        [class.label-pending]="status.dataSources.litellmPostgres.status === 'PENDING'"
                          [matTooltip]="status.dataSources.litellmPostgres.status === 'DOWN' && status.dataSources.litellmPostgres.errorMessage
                            ? status.dataSources.litellmPostgres.errorMessage : ''"
                        matTooltipClass="error-tooltip"
                        matTooltipPosition="left">
                        {{ status.dataSources.litellmPostgres.status }}
                        @if (status.dataSources.litellmPostgres.status === 'DOWN' && status.dataSources.litellmPostgres.errorMessage) {
                          <mat-icon class="down-info-icon" style="font-size:13px;height:13px;width:13px;vertical-align:middle;margin-left:3px;">info</mat-icon>
                        }
                      </span>
                      @if (status.dataSources.litellmPostgres.checkedAt) {
                        <span class="model-stat-chip stat-avg"
                          style="margin-left:auto;"
                          [matTooltip]="'Last checked: ' + status.dataSources.litellmPostgres.checkedAt">
                          checked {{ formatCheckedAt(status.dataSources.litellmPostgres.checkedAt) }}
                        </span>
                      }
                    </div>
                  }
                </div>
              </div>
            }
    
            <!-- ── LLM Models Table ──────────────────────────────────────── -->
            <div class="models-section">
              <div class="models-header">
                <mat-icon style="font-size:16px;height:16px;width:16px;vertical-align:middle;margin-right:6px;">smart_toy</mat-icon>
                LLM Models
              </div>
    
              <!-- Auto-switch notification banner -->
              @if (status.llm.autoSwitched) {
                <div class="auto-switch-banner">
                  <mat-icon style="font-size:14px;height:14px;width:14px;vertical-align:middle;flex-shrink:0;color:#f59e0b;">swap_horiz</mat-icon>
                  <span>
                    Auto-switched to <strong style="color:#fde68a;font-weight:700;">{{ status.llm.activeModel }}</strong> — primary model
                    <strong style="color:#fde68a;font-weight:700;">{{ status.llm.primaryModel }}</strong> is currently DOWN.
                    Will restore automatically when it comes back UP.
                  </span>
                </div>
              }
    
              <div class="models-list">
                @for (model of status.llm.models; track model.name) {
                  <div class="model-row"
                    [class.model-active]="model.name === status.llm.activeModel"
                    [class.model-primary-down]="status.llm.autoSwitched && model.name === status.llm.primaryModel && model.name !== status.llm.activeModel"
                    [class.model-fallback]="status.llm.autoSwitched && model.name === status.llm.activeModel"
                    [class.model-switching]="switchingTo === model.name">
    
                    <!-- Status dot -->
                    <span class="model-dot"
                      [class.dot-up]="model.status === 'UP'"
                      [class.dot-down]="model.status === 'DOWN'"
                      [class.dot-pending]="model.status === 'PENDING'"
                      [matTooltip]="model.status === 'DOWN' && model.errorMessage ? model.errorMessage : model.status">
                    </span>
    
                    <!-- Model name -->
                    <span class="model-name">{{ model.name }}</span>
    
                    <!-- Primary badge (shown when this is the primary model and we're auto-switched away from it) -->
                    @if (status.llm.autoSwitched && model.name === status.llm.primaryModel && model.name !== status.llm.activeModel) {
                      <span class="primary-badge"
                        [matTooltip]="'This is your primary model. It is currently DOWN. The system will automatically restore it when it comes back UP.'">
                        PRIMARY
                      </span>
                    }
    
                    <!-- Active badge -->
                    @if (model.name === status.llm.activeModel) {
                      <span class="active-badge"
                        [matTooltip]="activeModelTooltip(status)">
                        ACTIVE
                      </span>
                      <!-- Fallback indicator shown next to ACTIVE badge when auto-switched -->
                      @if (status.llm.autoSwitched) {
                        <span class="fallback-badge"
                          [matTooltip]="fallbackModelTooltip(status)">
                          FALLBACK
                        </span>
                      }
                    }
    
                    <!-- Status label (with error tooltip for DOWN models) -->
                    <span class="model-status-label"
                      [class.label-up]="model.status === 'UP'"
                      [class.label-down]="model.status === 'DOWN'"
                      [class.label-pending]="model.status === 'PENDING'"
                      [matTooltip]="model.status === 'DOWN' && model.errorMessage ? model.errorMessage : ''"
                      matTooltipClass="error-tooltip"
                      matTooltipPosition="left">
                      {{ model.status }}
                      @if (model.status === 'DOWN' && model.errorMessage) {
                        <mat-icon class="down-info-icon" style="font-size:13px;height:13px;width:13px;vertical-align:middle;margin-left:3px;">info</mat-icon>
                      }
                    </span>
    
                    <!-- Set Active button -->
                    @if (model.name !== status.llm.activeModel) {
                      <button mat-stroked-button
                        class="set-active-btn"
                        [disabled]="switchingTo !== null || settingPrimaryTo !== null"
                        (click)="setActiveModel(model.name)">
                        @if (switchingTo === model.name) {
                          <mat-spinner diameter="14" style="display:inline-block;"></mat-spinner>
                        } @else {
                          Set Active
                        }
                      </button>
                    }
    
                    <!-- Set Primary button (shown when this model is not already the primary) -->
                    @if (model.name !== status.llm.primaryModel) {
                      <button mat-stroked-button
                        class="set-primary-btn"
                        [disabled]="switchingTo !== null || settingPrimaryTo !== null"
                        [matTooltip]="setPrimaryTooltip(model.name)"
                        (click)="setPrimaryModel(model.name)">
                        @if (settingPrimaryTo === model.name) {
                          <mat-spinner diameter="14" style="display:inline-block;"></mat-spinner>
                        } @else {
                          Set Primary
                        }
                      </button>
                    }
    
                    <!-- Per-model stats strip -->
                    @if (model.stats) {
                      <div class="model-stats-strip">
                        <span class="model-stat-chip stat-cpm"
                          [matTooltip]="'Calls in the last 60 seconds'">
                          {{ model.stats.callsPerMinute | number:'1.1-1' }}/min
                        </span>
                        <span class="model-stat-chip stat-ok"
                          [matTooltip]="model.stats.successCalls + ' successful calls since startup'">
                          ✓&nbsp;{{ model.stats.successCalls }}
                        </span>
                        @if (model.stats.errorCalls > 0) {
                          <span class="model-stat-chip stat-err"
                            [matTooltip]="model.stats.errorCalls + ' failed calls since startup'">
                            ✕&nbsp;{{ model.stats.errorCalls }}
                          </span>
                        }
                        @if (model.stats.totalCalls > 0) {
                          <span class="model-stat-chip stat-avg"
                            [matTooltip]="'Average response time since startup'">
                            {{ model.stats.avgDurationMs | number:'1.0-0' }}ms
                          </span>
                        }
                      </div>
                    }
                  </div>
                }
              </div>
    
              <!-- Aggregate stats row -->
              @if (status.llm.aggregateStats) {
                <div class="aggregate-stats-row">
                  <span class="agg-label">All models</span>
                  <span class="model-stat-chip stat-cpm"
                    [matTooltip]="'Total calls across all models in the last 60 seconds'">
                    {{ status.llm.aggregateStats.callsPerMinute | number:'1.1-1' }}/min
                  </span>
                  <span class="model-stat-chip stat-ok"
                    [matTooltip]="status.llm.aggregateStats.successCalls + ' total successful calls since startup'">
                    ✓&nbsp;{{ status.llm.aggregateStats.successCalls }}
                  </span>
                  @if (status.llm.aggregateStats.errorCalls > 0) {
                    <span class="model-stat-chip stat-err"
                      [matTooltip]="status.llm.aggregateStats.errorCalls + ' total failed calls since startup'">
                      ✕&nbsp;{{ status.llm.aggregateStats.errorCalls }}
                    </span>
                  }
                  @if (status.llm.aggregateStats.totalCalls > 0) {
                    <span class="model-stat-chip stat-avg"
                      [matTooltip]="'Overall average response time since startup'">
                      {{ status.llm.aggregateStats.avgDurationMs | number:'1.0-0' }}ms avg
                    </span>
                  }
                </div>
              }
    
              <!-- ── Real-time Request Rate Chart ─────────────────────────────── -->
              @if (chartHistory.length > 1) {
                <div class="chart-section">
                  <div class="chart-header">
                    <span class="chart-title">
                      <mat-icon style="font-size:13px;height:13px;width:13px;vertical-align:middle;margin-right:4px;">show_chart</mat-icon>
                      Requests / min
                    </span>
                    <div class="chart-legend">
                      @for (model of (status?.llm?.models ?? []); track model.name; let i = $index) {
                        <span class="legend-item">
                          <span class="legend-dot" [style.background]="modelColor(model.name)"></span>
                          {{ model.name }}
                        </span>
                      }
                      <span class="legend-item">
                        <span class="legend-dot legend-dot-total"></span>
                        Total
                      </span>
                    </div>
                  </div>
    
                  <svg class="chart-svg"
                    [attr.viewBox]="'0 0 ' + CHART_W + ' ' + CHART_H"
                    preserveAspectRatio="xMidYMid meet">
    
                    <!-- Y-axis grid lines and labels -->
                    @for (grid of chartYGridLines(chartMaxY()); track grid.y) {
                      <line class="chart-grid"
                        [attr.x1]="CHART_PAD_LEFT" [attr.y1]="grid.y"
                        [attr.x2]="CHART_W - CHART_PAD_RIGHT" [attr.y2]="grid.y" />
                      <text class="chart-axis-label chart-y-label"
                      [attr.x]="CHART_PAD_LEFT - 4" [attr.y]="grid.y + 3">{{ grid.label }}</text>
                    }
    
                    <!-- X-axis labels -->
                    @for (xl of chartXLabels(); track xl.x) {
                      <text class="chart-axis-label chart-x-label"
                      [attr.x]="xl.x" [attr.y]="CHART_H - 4">{{ xl.label }}</text>
                    }
    
                    <!-- Per-model lines -->
                    @for (model of (status?.llm?.models ?? []); track model.name) {
                      @if (chartPolylineForModel(model.name)) {
                        <polyline class="chart-line"
                          [attr.points]="chartPolylineForModel(model.name)"
                          [attr.stroke]="modelColor(model.name)"
                          fill="none"
                          stroke-width="1.5"
                          stroke-linejoin="round"
                          stroke-linecap="round" />
                      }
                    }
    
                    <!-- Total / aggregate line (thicker, dashed, highlighted) -->
                    @if (chartPolylineForTotal()) {
                      <polyline class="chart-line chart-line-total"
                        [attr.points]="chartPolylineForTotal()"
                        [attr.stroke]="TOTAL_COLOR"
                        fill="none"
                        stroke-width="2"
                        stroke-linejoin="round"
                        stroke-linecap="round"
                        stroke-dasharray="4 2" />
                    }
    
                    <!-- Latest value dots at the right edge for each model -->
                    @for (model of (status?.llm?.models ?? []); track model.name) {
                      <circle [attr.cx]="chartDotX()" [attr.cy]="chartDotY(model.name)"
                        r="3"
                        [attr.fill]="modelColor(model.name)"
                        class="chart-dot" />
                    }
                  </svg>
    
                  <div class="chart-footer">
                    <span class="chart-note">Samples every 10 s · last {{ chartHistory.length * 10 }}s of data · live</span>
                    <span class="chart-live-dot"></span>
                  </div>
                </div>
              } @else {
                <div class="chart-waiting">
                  <mat-icon style="font-size:14px;height:14px;width:14px;vertical-align:middle;opacity:0.4;">show_chart</mat-icon>
                  <span>Chart will appear after 2 polls (~10 s)…</span>
                </div>
              }
    
              @if (switchError) {
                <div class="switch-error">
                  <mat-icon style="font-size:14px;height:14px;width:14px;vertical-align:middle;">error</mat-icon>
                  {{ switchError }}
                </div>
              }
            </div>
          } @else if (error) {
            <div style="color: #c62828; padding: 16px; background: #ffebee; border-radius: 4px;">
              <mat-icon style="vertical-align: middle; margin-right: 8px;">error</mat-icon>
              {{ error }}
            </div>
          }
    
          <div style="margin-top: 24px; display: flex; gap: 12px; justify-content: center;">
            <button mat-stroked-button (click)="loadStatus()">
              <mat-icon>refresh</mat-icon>
              Refresh
            </button>
          </div>
        </div>
    
        <!-- ── Exclusions Card ─────────────────────────────────────────────── -->
        <div class="exclusions-card">
          <h2>
            <mat-icon style="vertical-align:middle;margin-right:8px;font-size:18px;height:18px;width:18px;">block</mat-icon>
            Active Exclusions
            @if (exclusionRows.length > 0) {
              <span class="excl-count-badge">{{ exclusionRows.length }}</span>
            }
          </h2>
    
          @if (exclusionRows.length === 0) {
            <div class="excl-empty">
              <mat-icon>filter_alt_off</mat-icon>
              No exclusion rules configured across any flow.
            </div>
          } @else {
            <div class="excl-table-wrap">
              <table class="excl-table">
                <thead>
                  <tr>
                    <th>Flow</th>
                    <th>Match</th>
                    <th>Pattern</th>
                    <th>Reason</th>
                    <th></th>
                  </tr>
                </thead>
                <tbody>
                  @for (row of exclusionRows; track row.flowName + row.pattern) {
                    <tr [class.excl-row-disabled]="!row.flowEnabled">
                      <td class="excl-flow">
                        <span class="excl-flow-name">{{ row.flowName }}</span>
                        @if (!row.flowEnabled) {
                          <span class="excl-disabled-hint">disabled</span>
                        }
                      </td>
                      <td class="excl-match">
                        <span class="excl-match-chip" [class.excl-match-equals]="row.match === 'equals'">
                          {{ row.match }}
                        </span>
                      </td>
                      <td class="excl-pattern">
                        <code>{{ row.pattern }}</code>
                      </td>
                      <td class="excl-reason">
                        <span [title]="row.reason">{{ row.reason || '—' }}</span>
                      </td>
                      <td class="excl-action">
                        <button class="excl-edit-btn"
                          (click)="router.navigate(['/agents/manage', row.flowName], { queryParams: { scrollTo: 'exclusions' } })"
                          [title]="'Edit exclusions for ' + row.flowName">
                          <mat-icon style="font-size:14px;height:14px;width:14px;">edit</mat-icon>
                        </button>
                      </td>
                    </tr>
                  }
                </tbody>
              </table>
            </div>
          }
    
          <div class="excl-footer">
            <span class="excl-updated">live — refreshes on config change</span>
            <button class="excl-manage-btn" (click)="router.navigate(['/agents/manage'])">
              <mat-icon style="font-size:13px;height:13px;width:13px;">manage_accounts</mat-icon>
              Manage flows
            </button>
          </div>
        </div>
    
      </div><!-- /top-cards-row -->
    
      <!-- ── Agent Flow Stats Pane ─────────────────────────────────────────── -->
      @if (flowStats.length > 0) {
        <div class="flow-stats-pane">
          <div class="flow-stats-header">
            <mat-icon style="font-size:16px;height:16px;width:16px;vertical-align:middle;margin-right:6px;">hub</mat-icon>
            Agent Flow Stats
            <span class="flow-stats-count">{{ flowStats.length }} flow{{ flowStats.length !== 1 ? 's' : '' }}</span>
          </div>
    
          <!-- Per-flow rows -->
          <div class="flow-stats-table-wrap">
            <table class="flow-stats-table">
              <thead>
                <tr>
                  <th>
                    <button class="sort-btn" (click)="toggleFlowSort('flowName')"
                      matTooltip="Sort by flow name">
                      Flow
                      @if (flowSortKey === 'flowName') {
                        <span class="sort-arrow">{{ flowSortDir === -1 ? '▼' : '▲' }}</span>
                      }
                    </button>
                  </th>
                  <th>Type</th>
                  <th>Source</th>
                  <th class="num-col">
                    <button class="sort-btn" (click)="toggleFlowSort('totalExecutions')"
                      matTooltip="Total executions since startup">
                      Runs
                      @if (flowSortKey === 'totalExecutions') {
                        <span class="sort-arrow">{{ flowSortDir === -1 ? '▼' : '▲' }}</span>
                      }
                    </button>
                  </th>
                  <th class="num-col">
                    <button class="sort-btn" (click)="toggleFlowSort('okCount')"
                      matTooltip="Executions that found no issues">
                      OK
                      @if (flowSortKey === 'okCount') {
                        <span class="sort-arrow">{{ flowSortDir === -1 ? '▼' : '▲' }}</span>
                      }
                    </button>
                  </th>
                  <th class="num-col">
                    <button class="sort-btn" (click)="toggleFlowSort('anomaliesFoundCount')"
                      matTooltip="Executions where anomalies were found and pushed to Loki">
                      Anomalies
                      @if (flowSortKey === 'anomaliesFoundCount') {
                        <span class="sort-arrow">{{ flowSortDir === -1 ? '▼' : '▲' }}</span>
                      }
                    </button>
                  </th>
                  <th class="num-col">
                    <button class="sort-btn" (click)="toggleFlowSort('errorCount')"
                      matTooltip="Failed executions">
                      Errors
                      @if (flowSortKey === 'errorCount') {
                        <span class="sort-arrow">{{ flowSortDir === -1 ? '▼' : '▲' }}</span>
                      }
                    </button>
                  </th>
                  <th class="num-col">
                    <button class="sort-btn" (click)="toggleFlowSort('lokiEntriesTotal')"
                      matTooltip="Loki entries pushed (anomalies) since startup">
                      Loki entries
                      @if (flowSortKey === 'lokiEntriesTotal') {
                        <span class="sort-arrow">{{ flowSortDir === -1 ? '▼' : '▲' }}</span>
                      }
                    </button>
                  </th>
                  <th class="num-col">
                    <button class="sort-btn" (click)="toggleFlowSort('lokiEntriesPerMinute')"
                      matTooltip="Loki entries pushed in the last 60 seconds">
                      /min
                      @if (flowSortKey === 'lokiEntriesPerMinute') {
                        <span class="sort-arrow">{{ flowSortDir === -1 ? '▼' : '▲' }}</span>
                      }
                    </button>
                  </th>
                </tr>
              </thead>
              <tbody>
                @for (flow of sortedFlowStats; track flow.flowName; let i = $index) {
                  <tr class="flow-stat-row"
                    [class.flow-row-expanded]="expandedFlow === flow.flowName"
                    (click)="toggleFlowDetail(flow.flowName)">
                    <td class="flow-name-cell">
                      <span class="flow-color-dot" [style.background]="flowColor(flow.flowName)"></span>
                      <div class="flow-name-col">
                        <button class="flow-name-link" [matMenuTriggerFor]="flowMenu"
                          (click)="$event.stopPropagation()">
                          {{ flow.flowName }}
                          <mat-icon class="flow-name-arrow">arrow_drop_down</mat-icon>
                        </button>
                        <mat-menu #flowMenu="matMenu">
                          <a mat-menu-item [routerLink]="['/agents']" [queryParams]="{ flow: flow.flowName }">
                            <mat-icon>history</mat-icon>
                            <span>History in Agents</span>
                          </a>
                          <a mat-menu-item [routerLink]="['/hitparade']" [queryParams]="{ flow: flow.flowName }">
                            <mat-icon>whatshot</mat-icon>
                            <span>View in Hit Parade</span>
                          </a>
                        </mat-menu>
                        @if (flow.lastAnomalyAtMillis > 0) {
                          <span class="flow-last-activity flow-last-anomaly"
                            [matTooltip]="'Last anomaly: ' + (flow.lastAnomalyAtMillis | date:'yyyy-MM-dd HH:mm:ss')">
                            anomaly {{ timeAgo(flow.lastAnomalyAtMillis) }} ago
                          </span>
                        } @else if (flow.lastExecutedAtMillis > 0) {
                          <span class="flow-last-activity"
                            [matTooltip]="'Last run: ' + (flow.lastExecutedAtMillis | date:'yyyy-MM-dd HH:mm:ss')">
                            run {{ timeAgo(flow.lastExecutedAtMillis) }} ago
                          </span>
                        }
                      </div>
                      <mat-icon class="flow-expand-icon">
                        {{ expandedFlow === flow.flowName ? 'expand_less' : 'expand_more' }}
                      </mat-icon>
                    </td>
                    <td>
                      <span class="flow-type-badge" [class]="'ftype-' + flow.flowType.toLowerCase()">
                        {{ flowTypeLabel(flow.flowType) }}
                      </span>
                    </td>
                    <td>
                      <span class="flow-source-badge" [class]="'fsrc-' + flow.source.toLowerCase()">
                        {{ flow.source }}
                      </span>
                    </td>
                    <td class="num-col">{{ flow.totalExecutions }}</td>
                    <td class="num-col stat-ok">{{ flow.okCount }}</td>
                    <td class="num-col stat-anomaly">
                      @if (flow.anomaliesFoundCount > 0) {
                        <span class="anomaly-badge">{{ flow.anomaliesFoundCount }}</span>
                      } @else {
                        0
                      }
                    </td>
                    <td class="num-col stat-error">
                      @if (flow.errorCount > 0) {
                        <span class="error-badge">{{ flow.errorCount }}</span>
                      } @else {
                        0
                      }
                    </td>
                    <td class="num-col stat-loki">{{ flow.lokiEntriesTotal }}</td>
                    <td class="num-col stat-cpm">{{ flow.lokiEntriesPerMinute | number:'1.1-1' }}</td>
                  </tr>
                  @if (expandedFlow === flow.flowName) {
                    <tr class="flow-detail-row">
                      <td colspan="9">
                        <div class="flow-detail-panel">
                          <!-- Header -->
                          <div class="flow-detail-header">
                            <span class="flow-color-dot" [style.background]="flowColor(flow.flowName)"></span>
                            <span class="flow-detail-title">{{ flow.flowName }}</span>
                            @if (flow.lastAnomalyAtMillis > 0) {
                              <span class="flow-detail-recency flow-detail-recency-anomaly">
                                last anomaly {{ timeAgo(flow.lastAnomalyAtMillis) }} ago
                              </span>
                            } @else if (flow.lastExecutedAtMillis > 0) {
                              <span class="flow-detail-recency">
                                run {{ timeAgo(flow.lastExecutedAtMillis) }} ago
                              </span>
                            }
                            <span class="flow-detail-subtitle">last 5 runs</span>
                            <button class="flow-detail-analyze-btn"
                              [disabled]="flowDetailLoading"
                              (click)="$event.stopPropagation(); analyzeFlow(flow)">
                              <mat-icon>psychology</mat-icon>
                              LLM Analyze
                            </button>
                          </div>
                          <!-- Loading spinner -->
                          @if (flowDetailLoading) {
                            <div class="flow-detail-loading">
                              <mat-spinner diameter="20"></mat-spinner>
                              <span>Loading runs…</span>
                            </div>
                          }
                          <!-- Executions -->
                          @if (!flowDetailLoading && flowDetailExecutions.length === 0) {
                            <div class="flow-detail-empty">No runs in history.</div>
                          }
                          @for (exec of flowDetailExecutions; track exec.id) {
                            <div class="flow-detail-exec" [class]="'exec-status-' + exec.status.toLowerCase()">
                              <div class="exec-meta-row">
                                <span class="exec-status-badge exec-s-{{ exec.status.toLowerCase() }}">
                                  {{ flowExecStatusLabel(exec.status) }}
                                </span>
                                <span class="exec-window">
                                  {{ exec.windowFrom | date:'HH:mm:ss' }} → {{ exec.windowTo | date:'HH:mm:ss' }}
                                </span>
                                <span class="exec-time-ago">{{ timeAgo(exec.executedAtMillis) }}</span>
                                @if (exec.llmModel) {
                                  <span class="exec-llm-tag">{{ exec.llmModel }}</span>
                                }
                                @if (exec.llmDurationMs) {
                                  <span class="exec-llm-dur">{{ exec.llmDurationMs }}ms</span>
                                }
                              </div>
                              @if (exec.summary) {
                                <div class="exec-summary">{{ exec.summary }}</div>
                              }
                              @if (exec.errorMessage) {
                                <div class="exec-error-msg">{{ exec.errorMessage }}</div>
                              }
                              @if (exec.findings && exec.findings.length > 0) {
                                <div class="exec-findings">
                                  @for (f of exec.findings; track $index) {
                                    <div class="exec-finding">
                                      <span class="finding-sev finding-sev-{{ f.severity }}">{{ f.severity }}</span>
                                      <span class="finding-desc">{{ f.description }}</span>
                                      @if (f.evidence) {
                                        <code class="finding-evidence">{{ f.evidence }}</code>
                                      }
                                    </div>
                                  }
                                </div>
                              }
                            </div>
                          }
                        </div>
                      </td>
                    </tr>
                  }
                }
              </tbody>
              <!-- Aggregate row -->
              <tfoot>
                <tr class="flow-stat-aggregate">
                  <td colspan="3" class="agg-label-cell">All flows</td>
                  <td class="num-col">{{ flowAggregates.totalExecutions }}</td>
                  <td class="num-col stat-ok">{{ flowAggregates.okCount }}</td>
                  <td class="num-col stat-anomaly">{{ flowAggregates.anomaliesFoundCount }}</td>
                  <td class="num-col stat-error">{{ flowAggregates.errorCount }}</td>
                  <td class="num-col stat-loki">{{ flowAggregates.lokiTotal }}</td>
                  <td class="num-col stat-cpm">{{ flowAggregates.lokiPerMin | number:'1.1-1' }}</td>
                </tr>
              </tfoot>
            </table>
          </div>
    
          <!-- Anomalies pushed/min chart -->
          <div class="flow-chart-section">
            <div class="chart-header">
              <span class="chart-title">
                <mat-icon style="font-size:13px;height:13px;width:13px;vertical-align:middle;margin-right:4px;">show_chart</mat-icon>
                Anomalies pushed / min
              </span>
              <div class="chart-mode-toggle">
                <button [class.active]="flowChartMode === 'lines'" (click)="flowChartMode = 'lines'">Lines</button>
                <button [class.active]="flowChartMode === 'bars'"  (click)="flowChartMode = 'bars'">Bars</button>
              </div>
              <div class="chart-legend">
                @for (flow of flowStats; track flow.flowName) {
                  <span class="legend-item"
                    [class.legend-item-hidden]="hiddenFlows.has(flow.flowName)"
                    (click)="toggleFlow(flow.flowName)"
                    style="cursor:pointer"
                    [title]="hiddenFlows.has(flow.flowName) ? 'Kliknite pre zobrazenie' : 'Kliknite pre skrytie'">
                    <span class="legend-dot" [style.background]="flowColor(flow.flowName)"></span>
                    {{ flow.flowName }}
                  </span>
                }
                <span class="legend-item">
                  <span class="legend-dot legend-dot-total"></span>
                  Total
                </span>
              </div>
            </div>
    
            @if (flowChartHistory.length > 1) {
              <div class="chart-svg-wrapper" style="position:relative">
    
                @if (flowChartMode === 'lines') {
                  <!-- ── Line chart mode ── -->
                  <svg class="chart-svg"
                    [attr.viewBox]="'0 0 ' + CHART_W + ' ' + CHART_H"
                    preserveAspectRatio="xMidYMid meet"
                    (mousemove)="onChartMouseMove($event)"
                    (mouseleave)="hoverFlow = null">
    
                    <!-- Y-axis grid + labels -->
                    @for (grid of chartYGridLines(flowChartMaxY()); track grid.y) {
                      <line class="chart-grid"
                        [attr.x1]="CHART_PAD_LEFT" [attr.y1]="grid.y"
                        [attr.x2]="CHART_W - CHART_PAD_RIGHT" [attr.y2]="grid.y" />
                      <text class="chart-axis-label chart-y-label"
                      [attr.x]="CHART_PAD_LEFT - 4" [attr.y]="grid.y + 3">{{ grid.label }}</text>
                    }
    
                    <!-- X-axis labels (real HH:mm wall-clock time) -->
                    @for (xl of flowChartXLabels(); track xl.x) {
                      <text class="chart-axis-label chart-x-label"
                      [attr.x]="xl.x" [attr.y]="CHART_H - 4">{{ xl.label }}</text>
                    }
    
                    <!-- Per-flow lines + transparent hit areas for hover -->
                    @for (flow of flowStats; track flow.flowName) {
                      @if (!hiddenFlows.has(flow.flowName) && flowChartPolylineForFlow(flow.flowName)) {
                        <!-- Visible line -->
                        <polyline class="chart-line"
                          [attr.points]="flowChartPolylineForFlow(flow.flowName)"
                          [attr.stroke]="flowColor(flow.flowName)"
                          fill="none"
                          stroke-width="1.5"
                          stroke-linejoin="round"
                          stroke-linecap="round"
                          [style.opacity]="hoverFlow && hoverFlow !== flow.flowName ? '0.2' : '1'" />
                        <!-- Transparent wide hit area (easier hover target) -->
                        <polyline [attr.points]="flowChartPolylineForFlow(flow.flowName)"
                          fill="none"
                          stroke="transparent"
                          stroke-width="12"
                          stroke-linejoin="round"
                          stroke-linecap="round"
                          style="cursor:pointer"
                          (mouseenter)="hoverFlow = flow.flowName"
                          (mouseleave)="hoverFlow = null" />
                      }
                    }
    
                    <!-- Total / aggregate line -->
                    @if (flowChartPolylineForTotal()) {
                      <polyline class="chart-line chart-line-total"
                        [attr.points]="flowChartPolylineForTotal()"
                        [attr.stroke]="TOTAL_COLOR"
                        fill="none"
                        stroke-width="2"
                        stroke-linejoin="round"
                        stroke-linecap="round"
                        stroke-dasharray="4 2"
                        [style.opacity]="hoverFlow ? '0.2' : '1'" />
                    }
    
                    <!-- Latest value dots + value labels -->
                    @for (flow of flowStats; track flow.flowName) {
                      @if (!hiddenFlows.has(flow.flowName)) {
                        <circle [attr.cx]="chartDotX()" [attr.cy]="flowChartDotY(flow.flowName)"
                          r="3" [attr.fill]="flowColor(flow.flowName)" class="chart-dot"
                          [style.opacity]="hoverFlow && hoverFlow !== flow.flowName ? '0.2' : '1'" />
                        @if (flowStats.length - hiddenFlows.size <= 5) {
                          <text class="chart-value-label"
                            [attr.x]="chartDotX() + 5"
                            [attr.y]="flowChartDotY(flow.flowName) + 3"
                          [attr.fill]="flowColor(flow.flowName)">{{ flowChartLatestValue(flow.flowName) }}</text>
                        }
                      }
                    }
                    <circle [attr.cx]="chartDotX()" [attr.cy]="flowChartTotalDotY()"
                      r="3" [attr.fill]="TOTAL_COLOR" class="chart-dot"
                      [style.opacity]="hoverFlow ? '0.2' : '1'" />
                  </svg>
    
                  <!-- HTML tooltip overlay — positioned over the SVG -->
                  @if (hoverFlow) {
                    <div class="chart-tooltip"
                      [style.left.px]="tooltipX"
                      [style.top.px]="tooltipY">
                      <strong [style.color]="flowColor(hoverFlow)">{{ hoverFlow }}</strong>
                      <div>{{ flowChartLatestValue(hoverFlow) | number:'1.1-1' }} / min</div>
                      <div class="chart-tooltip-time">{{ flowChartLatestTime() }}</div>
                    </div>
                  }
                }
    
                @if (flowChartMode === 'bars') {
                  <!-- ── Bar chart mode: anomalies found per agent ── -->
                  <svg class="chart-svg"
                    [attr.viewBox]="'0 0 ' + CHART_W + ' ' + CHART_H"
                    preserveAspectRatio="xMidYMid meet">
    
                    <!-- Y-axis grid -->
                    @for (grid of chartYGridLines(flowChartMaxY()); track grid.y) {
                      <line class="chart-grid"
                        [attr.x1]="CHART_PAD_LEFT" [attr.y1]="grid.y"
                        [attr.x2]="CHART_W - CHART_PAD_RIGHT" [attr.y2]="grid.y" />
                      <text class="chart-axis-label chart-y-label"
                      [attr.x]="CHART_PAD_LEFT - 4" [attr.y]="grid.y + 3">{{ grid.label }}</text>
                    }
    
                    <!-- Bars sorted descending by anomaliesFoundCount -->
                    @for (bar of flowChartBars(); track bar.flowName) {
                      <rect [attr.x]="bar.barX" [attr.y]="bar.barY"
                        [attr.width]="bar.barW" [attr.height]="bar.barH"
                        [attr.fill]="bar.color" rx="2" class="chart-bar" />
                      <text class="chart-axis-label chart-x-label"
                        [attr.x]="bar.barX + bar.barW / 2"
                        [attr.y]="CHART_H - 4"
                      text-anchor="middle">{{ bar.value }}</text>
                    }
                  </svg>
                }
    
              </div>
    
              <div class="chart-footer">
                <span class="chart-note">Samples every 10 s · last {{ flowChartHistory.length * 10 }}s · Loki pushes only (anomalies)</span>
                <span class="chart-live-dot"></span>
              </div>
            } @else {
              <div class="chart-waiting">
                <mat-icon style="font-size:14px;height:14px;width:14px;vertical-align:middle;opacity:0.4;">show_chart</mat-icon>
                <span>Chart will appear after 2 polls (~10 s)…</span>
              </div>
            }
          </div>
    
        </div>
      }
    
      <!-- ── Tab Container ─────────────────────────────────────────────────── -->
      <div class="tab-container">
        <mat-tab-group class="home-tab-group" animationDuration="200ms">
    
          <!-- Tab 1: Application Health -->
          <mat-tab>
            <ng-template mat-tab-label>
              <mat-icon class="tab-icon">radar</mat-icon>
              Application Health
            </ng-template>
    
            <div class="tab-content">
              @if (envSummary && envSummary.totalSources > 0) {
                <div class="env-pulse-section">
                  <div class="env-pulse-header">
                    <mat-icon class="env-pulse-icon">radar</mat-icon>
                    <span class="env-pulse-title">Environment Pulse</span>
                    <div class="env-pulse-counters">
                      @if (envSummary.aliveCount > 0) {
                        <span class="counter-chip chip-healthy">
                          <span class="chip-dot dot-healthy"></span>{{ envSummary.aliveCount }} alive
                        </span>
                      }
                      @if (envSummary.noisyCount > 0) {
                        <span class="counter-chip chip-noisy">
                          <span class="chip-dot dot-noisy"></span>{{ envSummary.noisyCount }} noisy
                        </span>
                      }
                      @if (envSummary.troubledCount > 0) {
                        <span class="counter-chip chip-degraded">
                          <span class="chip-dot dot-degraded"></span>{{ envSummary.troubledCount }} troubled
                        </span>
                      }
                      @if (envSummary.silentCount > 0) {
                        <span class="counter-chip chip-silent">
                          <span class="chip-dot dot-silent"></span>{{ envSummary.silentCount }} silent
                        </span>
                      }
                    </div>
                    <span class="env-pulse-updated">updated {{ envSummary.computedAt | date:'HH:mm:ss' }}</span>
                    <button class="legend-toggle"
                      type="button"
                      (click)="legendOpen = !legendOpen"
                      [attr.aria-expanded]="legendOpen"
                      title="Card symbols legend">
                      <mat-icon>help_outline</mat-icon>
                      <span>Legend</span>
                    </button>
                  </div>
    
                  @if (legendOpen) {
                    <div class="legend-panel" role="region" aria-label="Card symbols legend">
                      <div class="legend-panel-grid">
                        <div class="legend-entry">
                          <span class="legend-swatch swatch-vitality">
                            <svg class="swatch-ring" viewBox="0 0 28 28">
                              <circle cx="14" cy="14" r="11" class="swatch-ring-bg"/>
                              <circle cx="14" cy="14" r="11" class="swatch-ring-fill" style="stroke-dasharray:52 17"/>
                            </svg>
                            <span class="swatch-ring-score">87</span>
                          </span>
                          <span class="legend-text"><strong>Vitality (0–100)</strong> — health score of the service. 100 = alive and clean; drops with errors, anomalies, or silence.</span>
                        </div>
                        <div class="legend-entry">
                          <span class="legend-swatch" style="display:flex;align-items:center;gap:4px;">
                            <span class="trend-arrow trend-improving" style="font-size:13px;font-weight:700;">↑</span>
                            <span class="trend-arrow trend-stable"    style="font-size:13px;font-weight:700;">→</span>
                            <span class="trend-arrow trend-worsening" style="font-size:13px;font-weight:700;">↓</span>
                          </span>
                          <span class="legend-text"><strong>Trend</strong> — direction from recent analyses (↑ improving, → stable, ↓ worsening) + clean window count.</span>
                        </div>
                        <div class="legend-entry">
                          <span class="legend-swatch swatch-mono"><span class="stat-icon">≡</span> 6L</span>
                          <span class="legend-text"><strong>L</strong> — total log lines observed in the last analysis period.</span>
                        </div>
                        <div class="legend-entry">
                          <span class="legend-swatch"><span class="err-badge err-high"><span class="err-icon">✕</span>6E</span></span>
                          <span class="legend-text"><strong>E</strong> — ERROR/FATAL-level log lines. Colour shifts green → yellow → red as count rises.</span>
                        </div>
                        <div class="legend-entry">
                          <span class="legend-swatch swatch-mono"><span class="stat-icon">⚠</span> 4/5</span>
                          <span class="legend-text"><strong>X/Y</strong> — anomalous windows out of total analysis windows (e.g. 4 of 5 windows had anomalies).</span>
                        </div>
                        <div class="legend-entry">
                          <span class="legend-swatch"><span class="stat-item sev-badge sev-high">▲ HIGH</span></span>
                          <span class="legend-text"><strong>▲ Severity</strong> — maximum finding severity seen recently: LOW / MEDIUM / HIGH / CRITICAL.</span>
                        </div>
                        <div class="legend-entry">
                          <span class="legend-swatch">
                            <span class="state-badge state-alive">● ALIVE</span>
                          </span>
                          <span class="legend-text"><strong>ALIVE</strong> — clean, errorRate ≤ 0.30, anomalyRate ≤ 0.20, vitality ≥ 70.</span>
                        </div>
                        <div class="legend-entry">
                          <span class="legend-swatch">
                            <span class="state-badge state-noisy">⚡ NOISY</span>
                          </span>
                          <span class="legend-text"><strong>NOISY</strong> — elevated anomalies; anomalyRate > 0.20 or vitality &lt; 70.</span>
                        </div>
                        <div class="legend-entry">
                          <span class="legend-swatch">
                            <span class="state-badge state-troubled">✕ TROUBLED</span>
                          </span>
                          <span class="legend-text"><strong>TROUBLED</strong> — serious problems; errorRate > 0.30 or vitality &lt; 40.</span>
                        </div>
                        <div class="legend-entry">
                          <span class="legend-swatch">
                            <span class="state-badge state-silent">○ SILENT</span>
                          </span>
                          <span class="legend-text"><strong>SILENT</strong> — not sending logs; last log &gt; 10 minutes ago (or never).</span>
                        </div>
                      </div>
                    </div>
                  }
    
                  <div class="pulse-filter-bar">
                    <span class="pulse-filter-icon">⌕</span>
                    <input
                      class="pulse-filter-input"
                      type="text"
                      placeholder="Filter by name…"
                      [(ngModel)]="nameFilter"
                      autocomplete="off"
                      spellcheck="false"
                      />
                    @if (nameFilter) {
                      <button class="pulse-filter-clear" (click)="nameFilter = ''" title="Clear filter">✕</button>
                    }
                    <div class="pulse-state-filter" role="group" aria-label="Filter by state">
                      @for (st of allStates; track st) {
                        <button
                          class="pulse-state-chip"
                          [class]="'psc-' + st.toLowerCase()"
                          [class.psc-active]="stateFilter.has(st)"
                          (click)="toggleStateFilter(st)"
                          [title]="stateFilter.has(st) ? 'Hide ' + st : 'Show ' + st"
                          type="button"
                        >{{ st }}</button>
                      }
                    </div>
                    <div class="view-toggle" role="group" aria-label="View mode">
                      <button
                        class="view-toggle-btn"
                        [class.vtb-active]="viewMode === 'cards'"
                        (click)="viewMode = 'cards'"
                        title="Card view"
                        type="button"
                        ><mat-icon>grid_view</mat-icon></button>
                        <button
                          class="view-toggle-btn"
                          [class.vtb-active]="viewMode === 'table'"
                          (click)="viewMode = 'table'"
                          title="Table view"
                          type="button"
                          ><mat-icon>table_rows</mat-icon></button>
                        </div>
                      </div>
    
                      <!-- State dictionary / legend -->
                      <details class="state-dict-panel">
                        <summary class="state-dict-toggle">State legend</summary>
                        <div class="state-dictionary">
                          <div class="state-dict-row">
                            <span class="state-badge state-alive">● ALIVE</span>
                            <span>Running cleanly — errorRate ≤ 0.30, anomalyRate ≤ 0.20, vitality ≥ 70.</span>
                          </div>
                          <div class="state-dict-row">
                            <span class="state-badge state-noisy">⚡ NOISY</span>
                            <span>Running but elevated anomalies — anomalyRate &gt; 0.20 or vitality &lt; 70.</span>
                          </div>
                          <div class="state-dict-row">
                            <span class="state-badge state-troubled">✕ TROUBLED</span>
                            <span>Serious problems — errorRate &gt; 0.30 or vitality &lt; 40.</span>
                          </div>
                          <div class="state-dict-row">
                            <span class="state-badge state-silent">○ SILENT</span>
                            <span>Not sending logs — last log received more than 10 minutes ago (or never).</span>
                          </div>
                        </div>
                      </details>
    
                      @if (viewMode === 'cards') {
                        @for (group of groupedSources; track group.key) {
                          <div class="card-group">
                            <div class="card-group-header" (click)="toggleGroup(group.key)">
                              <mat-icon>{{ collapsedGroups.has(group.key) ? 'expand_more' : 'expand_less' }}</mat-icon>
                              <span class="group-name">{{ group.key }}</span>
                              <span class="group-count">{{ group.cards.length }}</span>
                            </div>
                            @if (!collapsedGroups.has(group.key)) {
                              <div class="flow-cards-grid">
                                @for (card of group.cards; track card.sourceName) {
                                  <div class="flow-card" [class]="'card-' + card.state.toLowerCase()"
                                    [class.card-expanded]="expandedCards.has(card.sourceName)"
                                    (click)="toggleCard(card.sourceName)"
                                    role="button"
                                    [attr.aria-expanded]="expandedCards.has(card.sourceName)">
    
                                    <!-- Vitality ring -->
                                    <div class="card-vitality-wrap">
                                      <svg class="vitality-ring" viewBox="0 0 44 44">
                                        <circle class="ring-bg" cx="22" cy="22" r="18" />
                                        <circle class="ring-fill"
                                          cx="22" cy="22" r="18"
                                          [style.stroke-dasharray]="vitalityDash(card.vitality)"
                                          [class]="'ring-' + card.state.toLowerCase()" />
                                      </svg>
                                      <span class="vitality-score"
                                        [matTooltip]="'Vitality ' + card.vitality + '/100 — health score: 100 = alive and clean, drops with errors, anomalies or silence'">
                                        {{ card.vitality }}
                                      </span>
                                    </div>
    
                                    <!-- Card body -->
                                    <div class="card-body">
                                      <div class="card-top">
                                        <span class="card-name" [matTooltip]="card.sourceName" matTooltipPosition="above">{{ card.sourceName }}</span>
                                        <span class="state-badge" [class]="'state-' + card.state.toLowerCase()">
                                          {{ stateIcon(card.state) }} {{ card.state }}
                                        </span>
                                        <mat-icon class="card-chevron">
                                          {{ expandedCards.has(card.sourceName) ? 'expand_less' : 'expand_more' }}
                                        </mat-icon>
                                      </div>
    
                                      <!-- State reason hint -->
                                      @if (card.stateReason && card.state !== 'ALIVE') {
                                        <div class="card-state-reason" [matTooltip]="card.stateReason">
                                          {{ card.stateReason }}
                                        </div>
                                      }
    
                                      <!-- Context label (environment / project) -->
                                      @if (card.sourceContext) {
                                        <div class="card-context">{{ card.sourceContext }}</div>
                                      }
    
                                      <!-- Trend: direction word + arrow + clean window count — hidden when SILENT -->
                                      @if (card.state !== 'SILENT') {
                                        <div class="trend-info"
                                          [matTooltip]="'Last ' + card.trend.length + ' analysis windows — direction from comparing older vs newer half'">
                                          <span class="trend-arrow" [class]="'trend-' + (card.trendDirection ?? 'stable')">{{ trendArrow(card.trendDirection) }}</span>
                                          <span class="trend-word"  [class]="'trend-' + (card.trendDirection ?? 'stable')">{{ trendWord(card.trendDirection) }}</span>
                                          <span class="trend-count">{{ cleanWindowCount(card.trend) }}/{{ card.trend.length }} recent windows clean</span>
                                        </div>
                                      }
    
                                      <!-- SILENT: stale data indicator -->
                                      @if (card.state === 'SILENT') {
                                        <div class="card-stale">
                                          <span class="stale-icon">⏸</span>
                                          no recent data · last log {{ ageLabel(card.lastSeenAtMillis) }} ago
                                        </div>
                                      }
    
                                      <!-- Stats row -->
                                      <div class="card-stats">
                                        <span class="stat-item"
                                          [matTooltip]="card.totalLogLines + ' total log lines observed'">
                                          <span class="stat-icon">≡</span>{{ card.totalLogLines | number }}L
                                        </span>
    
                                        <!-- Error-line badge: colour-coded by count -->
                                        <span class="err-badge"
                                          [class.err-none]="errorTier(card.errorLogLines) === 'none'"
                                          [class.err-low]="errorTier(card.errorLogLines) === 'low'"
                                          [class.err-medium]="errorTier(card.errorLogLines) === 'medium'"
                                          [class.err-high]="errorTier(card.errorLogLines) === 'high'"
                                          [class.err-critical]="errorTier(card.errorLogLines) === 'critical'"
                                   [matTooltip]="card.errorLogLines === 0
                                      ? 'No ERROR/FATAL-level log lines (based on structured log level field — does not reflect anomalies found in message text)'
                                     : card.errorLogLines + ' error-level log lines'">
                                          @if (card.errorLogLines === 0) {
                                            <span class="err-icon">✓</span> no errors
                                          } @else {
                                            <span class="err-icon">✕</span>{{ card.errorLogLines | number }}E
                                          }
                                        </span>
    
                                        @if (card.totalWindowCount > 0) {
                                          <span class="stat-item"
                                            [matTooltip]="card.anomalyWindowCount + ' of ' + card.totalWindowCount + ' analysis windows had anomalies'">
                                            <span class="stat-icon">⚠</span>{{ card.anomalyWindowCount }}/{{ card.totalWindowCount }}
                                          </span>
                                        }
                                        @if (card.maxSeverityRecent) {
                                          <span class="stat-item sev-badge" [class]="'sev-' + card.maxSeverityRecent"
                                            [matTooltip]="'Max severity seen: ' + card.maxSeverityRecent">
                                            ▲ {{ card.maxSeverityRecent }}
                                          </span>
                                        }
                                      </div>
    
                                      <!-- Last finding -->
                                      @if (card.lastFinding) {
                                        <div class="card-summary">
                                          {{ card.lastFinding | slice:0:120 }}{{ card.lastFinding.length > 120 ? '…' : '' }}
                                          @if (card.lastFindingFlow) {
                                            <span class="found-by-badge"
                                              [matTooltip]="'Found by flow: ' + card.lastFindingFlow"
                                              (click)="$event.stopPropagation(); navigateToFlow(card.lastFindingFlow)">
                                              {{ card.lastFindingFlow }}
                                            </span>
                                          }
                                        </div>
                                      }
    
                                      <!-- Pattern classification: known-benign / novel -->
                                      @if (card.topPattern) {
                                        <div class="classify-box"
                                          [class.classify-known]="card.topPatternBenign"
                                          [class.classify-novel]="!card.topPatternBenign"
                                          [matTooltip]="(card.topPatternBenign ? 'Known-benign pattern — no action needed' : 'New / unrecognised pattern — review recommended') + ' · ' + card.topPatternCount + ' occurrences'">
                                          @if (card.topPatternBenign) {
                                            <span class="classify-k">✓ known benign:</span>
                                          } @else {
                                            <span class="classify-k">✕ new pattern — review:</span>
                                          }
                                          <span class="classify-pattern">{{ card.topPattern }}</span>
                                          <span class="classify-n">· {{ card.topPatternCount }}×</span>
                                        </div>
                                      }
    
                                      <!-- Footer: last seen + labels -->
                                      <div class="card-footer">
                                        <span class="card-age" [matTooltip]="'Last log: ' + (card.lastSeenAt ?? 'never')">
                                          {{ ageLabel(card.lastSeenAtMillis) }}
                                        </span>
                                        @if (card.labels && card.labels['environment']) {
                                          <span class="card-type-badge">{{ card.labels['environment'] }}</span>
                                        }
                                      </div>
    
                                      <!-- LLM Analyze button -->
                                      <button class="card-llm-btn"
                                        [class.card-llm-loading]="analyzingCards.has(card.sourceName)"
                                        [disabled]="analyzingCards.has(card.sourceName)"
                                        (click)="$event.stopPropagation(); analyzeCard(card)"
                                        matTooltip="Fetch recent Loki logs for this service and ask LLM to analyze problems. Result appears in AI Tasks screen.">
                                        <mat-icon>{{ analyzingCards.has(card.sourceName) ? 'hourglass_top' : 'psychology' }}</mat-icon>
                                        <span>{{ analyzingCards.has(card.sourceName) ? 'Fetching logs…' : 'LLM Analyze' }}</span>
                                        @if (!analyzingCards.has(card.sourceName)) {
                                          <mat-icon class="card-llm-btn-ext">open_in_new</mat-icon>
                                        }
                                      </button>
                                      @if (analyzeErrors.get(card.sourceName); as analyzeError) {
                                        <div class="card-llm-error" role="alert" (click)="$event.stopPropagation()">{{ analyzeError }}</div>
                                      }
    
                                      <!-- Live Logs button -->
                                      <button class="card-live-logs-btn"
                                        (click)="$event.stopPropagation(); openLiveLogs(card)"
                                        matTooltip="Open live Loki log stream for this service in a dedicated viewer.">
                                        <mat-icon>terminal</mat-icon>
                                        <span>Live Logs</span>
                                        <mat-icon class="card-llm-btn-ext">open_in_new</mat-icon>
                                      </button>
    
                                      @if (expandedCards.has(card.sourceName)) {
                                        <div class="card-detail" (click)="$event.stopPropagation()">
    
                                          <div class="detail-row">
                                            <span class="detail-label">Vitality</span>
                                            <span class="detail-value">{{ card.vitality }}/100</span>
                                            <span class="detail-hint">
                                              Health score (0–100). 100 = alive and clean service; drops with error logs,
                                              anomalies or silence (no logs).
                                            </span>
                                          </div>
    
                                          <div class="detail-row">
                                            <span class="detail-label">Status</span>
                                            <span class="state-badge" [class]="'state-' + card.state.toLowerCase()">
                                              {{ stateIcon(card.state) }} {{ card.state }}
                                            </span>
                                            @if (card.stateReason) {
                                              <span class="detail-hint">{{ card.stateReason }}</span>
                                            }
                                          </div>
    
                                          <div class="detail-row">
                                            <span class="detail-label">Window Trend</span>
                                            <div class="trend-info">
                                              <span class="trend-arrow" [class]="'trend-' + (card.trendDirection ?? 'stable')">{{ trendArrow(card.trendDirection) }}</span>
                                              <span class="trend-word"  [class]="'trend-' + (card.trendDirection ?? 'stable')">{{ trendWord(card.trendDirection) }}</span>
                                              <span class="trend-count">{{ cleanWindowCount(card.trend) }}/{{ card.trend.length }} recent windows clean</span>
                                            </div>
                                            <span class="detail-hint">
                                              Trend direction from comparing the older vs newer half of the last {{ card.trend.length }} analysis windows.
                                            </span>
                                          </div>
    
                                          <div class="detail-row">
                                            <span class="detail-label">Log lines (L)</span>
                                            <span class="detail-value">{{ card.totalLogLines | number }}</span>
                                            <span class="detail-hint">Total number of log lines recorded by the agent.</span>
                                          </div>
    
                                          <div class="detail-row">
                                            <span class="detail-label">Error lines (E)</span>
                                            <span class="detail-value">{{ card.errorLogLines | number }}</span>
                                            <span class="detail-hint">
                                              Lines at ERROR or FATAL level (structured log level field).
                                              @if (card.errorRate !== null) { Rate: {{ (card.errorRate! * 100) | number:'1.1-1' }}%. }
                                              </span>
                                            </div>
    
                                            @if (card.totalWindowCount > 0) {
                                              <div class="detail-row">
                                                <span class="detail-label">Anomalous windows (X/Y)</span>
                                                <span class="detail-value">{{ card.anomalyWindowCount }}/{{ card.totalWindowCount }}</span>
                                                <span class="detail-hint">
                                                  Number of analysis windows with a found anomaly / total window count.
                                                  @if (card.anomalyRate !== null) { Rate: {{ (card.anomalyRate! * 100) | number:'1.1-1' }}%. }
                                                  </span>
                                                </div>
                                              }
    
                                              @if (card.maxSeverityRecent) {
                                                <div class="detail-row">
                                                  <span class="detail-label">Max. severity</span>
                                                  <span class="sev-badge" [class]="'sev-' + card.maxSeverityRecent">
                                                    ▲ {{ card.maxSeverityRecent }}
                                                  </span>
                                                  <span class="detail-hint">Highest severity found in the last analysed window.</span>
                                                </div>
                                              }
    
                                              @if (card.lastFinding) {
                                                <div class="detail-row detail-row--finding">
                                                  <span class="detail-label">Last finding</span>
                                                  <span class="detail-value detail-value--wrap">{{ card.lastFinding }}</span>
                                                  @if (card.lastFindingFlow) {
                                                    <span class="found-by-badge"
                                                      [matTooltip]="'Found by flow: ' + card.lastFindingFlow"
                                                      (click)="$event.stopPropagation(); navigateToFlow(card.lastFindingFlow)">
                                                      {{ card.lastFindingFlow }}
                                                    </span>
                                                  }
                                                </div>
                                              }
    
                                              @if (card.sourceContext) {
                                                <div class="detail-row">
                                                  <span class="detail-label">Context</span>
                                                  <span class="detail-value">{{ card.sourceContext }}</span>
                                                  @if (card.labels?.['environment']) {
                                                    <span class="card-type-badge">{{ card.labels!['environment'] }}</span>
                                                  }
                                                </div>
                                              }
    
                                              @if (card.contributingFlows && card.contributingFlows.length > 0) {
                                                <div class="detail-row">
                                                  <span class="detail-label">Flows</span>
                                                  <span class="detail-value">{{ card.contributingFlows.join(', ') }}</span>
                                                  <span class="detail-hint">Agent flows that analysed this service.</span>
                                                </div>
                                              }
    
                                              <div class="detail-row">
                                                <span class="detail-label">Last log</span>
                                                <span class="detail-value">{{ card.lastSeenAt ?? 'never' }}</span>
                                              </div>
    
                                            </div>
                                          }
                                        </div>
                                      </div>
                                    }
                                  </div>
                                }
                              </div>
                            }
                          } @else {
                            <div class="cards-table-wrap">
                              <table class="cards-table">
                                <thead>
                                  <tr>
                                    <th>Service</th>
                                    <th>Status</th>
                                    <th>Vitality</th>
                                    <th>L</th>
                                    <th>E</th>
                                    <th>X/Y</th>
                                    <th>Max sev.</th>
                                    <th>Agent</th>
                                    <th>Last finding</th>
                                    <th>Last occurrence</th>
                                  </tr>
                                </thead>
                                <tbody>
                                  @for (card of filteredSources; track card.sourceName) {
                                    <tr [class]="'row-' + card.state.toLowerCase()">
                                      <td class="col-name">{{ card.sourceName }}</td>
                                      <td>
                                        <span class="state-badge" [class]="'state-' + card.state.toLowerCase()">
                                          {{ stateIcon(card.state) }} {{ card.state }}
                                        </span>
                                      </td>
                                      <td class="col-num">{{ card.vitality }}</td>
                                      <td class="col-num">{{ card.totalLogLines | number }}</td>
                                      <td class="col-num">{{ card.errorLogLines | number }}</td>
                                      <td class="col-num">
                                        @if (card.totalWindowCount > 0) {
                                          {{ card.anomalyWindowCount }}/{{ card.totalWindowCount }}
                                        } @else { — }
                                        </td>
                                        <td>
                                          @if (card.maxSeverityRecent) {
                                            <span class="sev-badge" [class]="'sev-' + card.maxSeverityRecent.toLowerCase()">
                                              {{ card.maxSeverityRecent }}
                                            </span>
                                          } @else { — }
                                          </td>
                                          <td class="col-flow">
                                            @if (card.lastFindingFlow) {
                                              <span class="found-by-badge" (click)="navigateToFlow(card.lastFindingFlow)">
                                                {{ card.lastFindingFlow }}
                                              </span>
                                            } @else { — }
                                            </td>
                                            <td class="col-finding">
                                              {{ card.lastFinding ? (card.lastFinding | slice:0:80) + (card.lastFinding.length > 80 ? '…' : '') : '—' }}
                                            </td>
                                            <td class="col-age">{{ ageLabel(card.lastSeenAtMillis) }}</td>
                                          </tr>
                                        }
                                      </tbody>
                                    </table>
                                  </div>
                                }
                              </div>
                            } @else {
                              <div class="tab-empty-state">
                                <mat-icon>radar</mat-icon>
                                <p>No environment health data available yet.</p>
                                <span>Agent monitoring will appear here once agents start reporting.</span>
                              </div>
                            }
                          </div>
                        </mat-tab>
    
                        <!-- Tab 2: Online Logs / Metrics / Traces -->
                        <mat-tab>
                          <ng-template mat-tab-label>
                            <mat-icon class="tab-icon">monitor_heart</mat-icon>
                            Online Logs / Metrics / Traces
                          </ng-template>
    
                          <div class="tab-content">
                            <div class="monitoring-panels">
    
                              <!-- Loki Panel -->
                              <div class="monitor-panel loki-panel">
                                <div class="panel-header">
                                  <mat-icon class="panel-icon loki-icon">article</mat-icon>
                                  <span class="panel-title">Loki</span>
                                  <span class="live-dot" [class.connected]="lokiConnected"></span>
                                  <span class="live-label">{{ lokiConnected ? 'Live' : 'Connecting…' }}</span>
                                  <!-- Severity multi-select filter -->
                                  <div class="loki-sev-filter" role="group" aria-label="Filter by log severity">
                                    @for (lvl of lokiAllLevels; track lvl) {
                                      <button
                                        class="loki-sev-chip"
                                        [class]="'lsev-' + lvl.toLowerCase()"
                                        [class.active]="lokiSelectedLevels.has(lvl)"
                                        (click)="toggleLokiLevel(lvl)"
                                        [title]="lokiSelectedLevels.has(lvl) ? 'Hide ' + lvl : 'Show ' + lvl"
                                        type="button"
                                      >{{ lvl }}</button>
                                    }
                                  </div>
                                </div>
                                <div class="panel-body">
                                  @if (lokiEntries.length === 0) {
                                    <div class="empty-state">
                                      <mat-icon>article</mat-icon>
                                      <p>Waiting for log entries…</p>
                                    </div>
                                  } @else if (filteredLokiEntries.length === 0) {
                                    <div class="empty-state">
                                      <mat-icon>filter_list_off</mat-icon>
                                      <p>No entries match the selected severity filters.</p>
                                    </div>
                                  } @else {
                                    @for (entry of filteredLokiEntries; track entry.epochMillis) {
                                      <div class="entry-row loki-entry"
                                        [class.level-error]="entry.level === 'ERROR'"
                                        [class.level-warning]="entry.level === 'WARNING'"
                                        [class.level-debug]="entry.level === 'DEBUG'">
                                        <span class="entry-time">{{ entry.timestamp | date:'HH:mm:ss.SSS' }}</span>
                                        <span class="level-badge" [class]="'badge-' + (entry.level | lowercase)">{{ entry.level }}</span>
                                        @if (lokiApp(entry)) {
                                          <span class="agent-badge loki-badge-app"
                                            [title]="'Producer: ' + lokiApp(entry)">
                                            <span class="badge-icon">▣</span>{{ lokiApp(entry) }}
                                          </span>
                                        }
                                        <span class="entry-message">{{ entry.message | slice:0:200 }}</span>
                                      </div>
                                    }
                                  }
                                </div>
                              </div>
    
                              <!-- Prometheus Panel -->
                              <div class="monitor-panel prometheus-panel">
                                <div class="panel-header">
                                  <mat-icon class="panel-icon prometheus-icon">show_chart</mat-icon>
                                  <span class="panel-title">Prometheus</span>
                                  <span class="live-dot" [class.connected]="prometheusConnected"></span>
                                  <span class="live-label">{{ prometheusConnected ? 'Live' : 'Connecting…' }}</span>
                                </div>
                                <div class="panel-body">
                                  @if (prometheusEntries.length === 0) {
                                    <div class="empty-state">
                                      <mat-icon>show_chart</mat-icon>
                                      <p>Waiting for metrics…</p>
                                    </div>
                                  } @else {
                                    @for (entry of prometheusEntries; track entry.epochMillis) {
                                      <div class="entry-row prometheus-entry"
                                        [class.level-error]="entry.level === 'ERROR'"
                                        [class.level-warning]="entry.level === 'WARNING'">
                                        <span class="entry-time">{{ entry.timestamp | date:'HH:mm:ss' }}</span>
                                        <span class="entry-metric">{{ entry.metricName }}</span>
                                        @if (entry.labels?.['job']) {
                                          <span class="entry-job" [title]="entry.labels?.['instance'] ?? ''">{{ entry.labels!['job'] }}</span>
                                        }
                                        <span class="entry-value" [class.value-down]="entry.value === 0">{{ entry.value | number:'1.0-4' }}</span>
                                      </div>
                                    }
                                  }
                                </div>
                              </div>
    
                              <!-- Tempo Panel -->
                              <div class="monitor-panel tempo-panel">
                                <div class="panel-header">
                                  <mat-icon class="panel-icon tempo-icon">timeline</mat-icon>
                                  <span class="panel-title">Tempo</span>
                                  <span class="live-dot" [class.connected]="tempoConnected"></span>
                                  <span class="live-label">{{ tempoConnected ? 'Live' : 'Connecting…' }}</span>
                                </div>
                                <div class="panel-body">
                                  @if (tempoEntries.length === 0) {
                                    <div class="empty-state">
                                      <mat-icon>timeline</mat-icon>
                                      <p>Waiting for traces…</p>
                                    </div>
                                  } @else {
                                    @for (entry of tempoEntries; track entry.epochMillis) {
                                      <div class="entry-row tempo-entry">
                                        <span class="entry-time">{{ entry.timestamp | date:'HH:mm:ss' }}</span>
                                        <span class="trace-id" [matTooltip]="entry.traceId ?? ''">
                                          {{ (entry.traceId ?? '') | slice:0:8 }}…
                                        </span>
                                        <span class="entry-span">{{ entry.rootSpanName }}</span>
                                        <span class="entry-duration" [class.slow]="(entry.durationMs ?? 0) > 1000">
                                          {{ entry.durationMs }}ms
                                        </span>
                                      </div>
                                    }
                                  }
                                </div>
                              </div>
    
                              <!-- OpenSearch Panel -->
                              <div class="monitor-panel opensearch-panel">
                                <div class="panel-header">
                                  <mat-icon class="panel-icon opensearch-icon">storage</mat-icon>
                                  <span class="panel-title">OpenSearch</span>
                                  <span class="live-dot" [class.connected]="opensearchConnected"></span>
                                  <span class="live-label">{{ opensearchConnected ? 'Live' : 'Connecting…' }}</span>
                                </div>
                                <div class="panel-body">
                                  @if (opensearchEntries.length === 0) {
                                    <div class="empty-state">
                                      <mat-icon>storage</mat-icon>
                                      <p>Waiting for OpenSearch entries…</p>
                                    </div>
                                  } @else {
                                    @for (entry of opensearchEntries; track entry.epochMillis) {
                                      <div class="entry-row opensearch-entry"
                                        [class.level-error]="entry.level === 'ERROR'"
                                        [class.level-warning]="entry.level === 'WARNING'"
                                        [class.level-debug]="entry.level === 'DEBUG'">
                                        <span class="entry-time">{{ entry.timestamp | date:'HH:mm:ss.SSS' }}</span>
                                        <span class="level-badge" [class]="'badge-' + (entry.level | lowercase)">{{ entry.level }}</span>
                                        @if (entry.labels?.['hostname']) {
                                          <span class="agent-badge opensearch-badge-host"
                                            [title]="'Host: ' + entry.labels!['hostname']">
                                            <span class="badge-icon">▣</span>{{ entry.labels!['hostname'] }}
                                          </span>
                                        }
                                        <span class="entry-message">{{ entry.message | slice:0:200 }}</span>
                                      </div>
                                    }
                                  }
                                </div>
                              </div>
    
                            </div>
                          </div>
                        </mat-tab>
    
                        <!-- Tab 3: Orbit Agent Loki -->
                        <mat-tab>
                          <ng-template mat-tab-label>
                            <mat-icon class="tab-icon">smart_toy</mat-icon>
                            Orbit Agent Loki
                          </ng-template>
    
                          <div class="tab-content">
                            <div class="monitor-panel orbit-agent-panel orbit-agent-panel-full">
                              <div class="panel-header">
                                <mat-icon class="panel-icon orbit-agent-icon">smart_toy</mat-icon>
                                <span class="panel-title">Orbit Agent → Loki</span>
                                <span class="live-dot" [class.connected]="orbitAgentConnected"></span>
                                <span class="live-label">{{ orbitAgentConnected ? 'Live' : 'Connecting…' }}</span>
                              </div>
                              <div class="panel-body">
                                @if (orbitAgentEntries.length === 0) {
                                  <div class="empty-state">
                                    <mat-icon>smart_toy</mat-icon>
                                    <p>Waiting for agent reports…</p>
                                  </div>
                                } @else {
                                  @for (entry of orbitAgentEntries; track entry.epochMillis) {
                                    <div class="entry-row orbit-agent-entry"
                                      [class.level-error]="entry.level === 'ERROR'"
                                      [class.level-warning]="entry.level === 'WARNING'">
                                      <!-- Timestamp -->
                                      <span class="entry-time">{{ entry.timestamp | date:'HH:mm:ss' }}</span>
    
                                      <!-- Flow badge (stream label 'flow') -->
                                      @if (agentField(entry, 'flow')) {
                                        <span class="agent-badge agent-badge-flow"
                                          [title]="'Flow: ' + agentField(entry, 'flow')">
                                          <span class="badge-icon">⚡</span>{{ agentField(entry, 'flow') }}
                                        </span>
                                      }
    
                                      <!-- Status badge (context.status → structured.status → labels.status) -->
                                      @if (agentStatus(entry)) {
                                        <span class="agent-badge agent-badge-status"
                                          [class.status-ok]="agentStatus(entry) === 'ok'"
                                          [class.status-anomaly]="agentStatus(entry) === 'anomalies_found'"
                                          [class.status-error]="agentStatus(entry) === 'error'"
                                          [class.status-no-logs]="agentStatus(entry) === 'no_logs'"
                                          [title]="'Status: ' + agentStatus(entry)">
                                          {{ agentStatus(entry) | uppercase }}
                                        </span>
                                      }
    
                                      <!-- Level badge (always available from entry.level) -->
                                      <span class="level-badge" [class]="'badge-' + (entry.level | lowercase)"
                                        [title]="'Level: ' + entry.level">
                                        {{ entry.level }}
                                      </span>
    
                                      <!-- Source / service badge (labels.service → labels.service_name → structured.service) -->
                                      @if (agentField(entry, 'service') || agentField(entry, 'service_name')) {
                                        <span class="agent-badge agent-badge-source"
                                          [title]="'Source: ' + (agentField(entry, 'service') || agentField(entry, 'service_name'))">
                                          <span class="badge-icon">◎</span>{{ agentField(entry, 'service') || agentField(entry, 'service_name') }}
                                        </span>
                                      }
    
                                      <!-- Environment badge (labels.environment → structured.environment) -->
                                      @if (agentField(entry, 'environment')) {
                                        <span class="agent-badge agent-badge-env"
                                          [title]="'Env: ' + agentField(entry, 'environment')">
                                          <span class="badge-icon">🌐</span>{{ agentField(entry, 'environment') }}
                                        </span>
                                      }
    
                                      <!-- Project badge (labels.project → structured.project) -->
                                      @if (agentField(entry, 'project')) {
                                        <span class="agent-badge agent-badge-project"
                                          [title]="'Project: ' + agentField(entry, 'project')">
                                          <span class="badge-icon">◈</span>{{ agentField(entry, 'project') }}
                                        </span>
                                      }
    
                                      <!-- Version badge (structured.version → labels.version) -->
                                      @if (agentVersion(entry)) {
                                        <span class="agent-badge agent-badge-version"
                                          [title]="'Version: ' + agentVersion(entry)">
                                          <span class="badge-icon">#</span>{{ agentVersion(entry) }}
                                        </span>
                                      }
    
                                      <!-- Log lines analyzed badge (context.log_lines_analyzed) -->
                                      @if (agentLogLines(entry)) {
                                        <span class="agent-badge agent-badge-loglines"
                                          [title]="agentLogLines(entry) + ' log lines analyzed'">
                                          <span class="badge-icon">≡</span>{{ agentLogLines(entry) }}L
                                        </span>
                                      }
    
                                      <!-- Max finding severity badge (context.max_finding_severity) -->
                                      @if (agentMaxSeverity(entry)) {
                                        <span class="agent-badge agent-badge-severity"
                                          [class.sev-critical]="agentMaxSeverity(entry) === 'critical'"
                                          [class.sev-high]="agentMaxSeverity(entry) === 'high'"
                                          [class.sev-medium]="agentMaxSeverity(entry) === 'medium'"
                                          [class.sev-low]="agentMaxSeverity(entry) === 'low'"
                                          [title]="'Max severity: ' + agentMaxSeverity(entry)">
                                          ▲ {{ agentMaxSeverity(entry) | uppercase }}
                                        </span>
                                      }
    
                                      <!-- Summary (context.summary) or truncated message -->
                                      <span class="entry-message">{{ agentSummary(entry) || (entry.message | slice:0:200) }}</span>
                                    </div>
                                  }
                                }
                              </div>
                            </div>
                          </div>
                        </mat-tab>
    
                      </mat-tab-group>
                    </div>
                  </div>
    `,
  styles: [`
    /* ── Host element ───────────────────────────────────────────────────────── */
    :host {
      display: block;
      width: 100%;
    }

    /* ── Home Container ─────────────────────────────────────────────────────── */
    .home-container {
      min-height: 100vh;
      width: 100%;
      background: transparent;
      padding: 40px 24px 60px;
      display: flex;
      flex-direction: column;
      align-items: center;
      box-sizing: border-box;
    }

    /* ── Hero: Jupiter Ring + ORBIT Logo ────────────────────────────────────── */
    .hero-section {
      position: relative;
      display: flex;
      flex-direction: column;
      align-items: center;
      margin-bottom: 48px;
    }

    /* Jupiter ring SVG background */
    .jupiter-ring-wrap {
      position: relative;
      width: 320px;
      height: 160px;
      margin-bottom: -60px;
      display: flex;
      align-items: center;
      justify-content: center;
    }

    .jupiter-ring-svg {
      position: absolute;
      top: 0;
      left: 0;
      width: 100%;
      height: 100%;
      overflow: visible;
    }

    /* Outer ring band */
    .ring-outer {
      fill: none;
      stroke: url(#ringGradient);
      stroke-width: 18;
      opacity: 0.55;
      animation: ring-shimmer 4s ease-in-out infinite;
    }

    /* Inner ring band */
    .ring-inner {
      fill: none;
      stroke: url(#ringGradientInner);
      stroke-width: 8;
      opacity: 0.35;
      animation: ring-shimmer 4s ease-in-out infinite 1s;
    }

    /* Cassini division (dark gap) */
    .ring-gap {
      fill: none;
      stroke: rgba(4, 6, 13, 0.8);
      stroke-width: 4;
      opacity: 0.7;
    }

    /* Dust ring (outermost faint) */
    .ring-dust {
      fill: none;
      stroke: rgba(200, 146, 42, 0.15);
      stroke-width: 28;
      opacity: 0.4;
    }

    @keyframes ring-shimmer {
      0%, 100% { opacity: 0.45; }
      50%       { opacity: 0.75; }
    }

    .orbit-logo {
      font-size: 72px;
      font-weight: 900;
      letter-spacing: 16px;
      text-transform: uppercase;
      background: linear-gradient(
        135deg,
        #f0c060 0%,
        #e8a83a 30%,
        #c8922a 55%,
        #9d5cf0 80%,
        #7c3aed 100%
      );
      -webkit-background-clip: text;
      -webkit-text-fill-color: transparent;
      background-clip: text;
      filter: drop-shadow(0 0 20px rgba(232, 168, 58, 0.4));
      position: relative;
      z-index: 2;
      animation: float-up 0.8s ease-out both;
    }

    .orbit-subtitle {
      font-size: 11px;
      letter-spacing: 6px;
      color: #8892b0;
      text-transform: uppercase;
      margin-top: 8px;
      animation: float-up 0.8s ease-out 0.2s both;
    }

    @keyframes float-up {
      from { opacity: 0; transform: translateY(16px); }
      to   { opacity: 1; transform: translateY(0); }
    }

    /* ── Top Cards Row (System Status + Exclusions side by side) ────────────── */
    .top-cards-row {
      display: flex;
      gap: 24px;
      align-items: flex-start;
      width: 100%;
      max-width: 1280px;
      margin-bottom: 32px;
      flex-wrap: wrap;
    }

    /* ── Status Card ────────────────────────────────────────────────────────── */
    .status-card {
      background: rgba(22, 30, 48, 0.85);
      backdrop-filter: blur(12px);
      border-radius: 16px;
      padding: 28px 32px;
      flex: 1 1 380px;
      min-width: 320px;
      max-width: 720px;
      box-shadow:
        0 4px 32px rgba(0, 0, 0, 0.5),
        0 0 0 1px rgba(58, 74, 112, 0.6),
        inset 0 1px 0 rgba(255, 255, 255, 0.04);
      border: 1px solid rgba(58, 74, 112, 0.5);
      animation: float-up 0.8s ease-out 0.4s both;

      h2 {
        margin: 0 0 20px;
        font-size: 16px;
        font-weight: 600;
        color: #e8a83a;
        display: flex;
        align-items: center;
        letter-spacing: 0.5px;
        text-transform: uppercase;

        mat-icon {
          color: #e8a83a !important;
          margin-right: 8px;
          font-size: 18px;
          height: 18px;
          width: 18px;
        }
      }
    }

    /* ── Exclusions Card ─────────────────────────────────────────────────────── */
    .exclusions-card {
      background: rgba(22, 30, 48, 0.85);
      backdrop-filter: blur(12px);
      border-radius: 16px;
      padding: 24px 28px;
      flex: 1 1 380px;
      min-width: 300px;
      box-shadow:
        0 4px 32px rgba(0, 0, 0, 0.5),
        0 0 0 1px rgba(167, 139, 250, 0.2),
        inset 0 1px 0 rgba(255, 255, 255, 0.03);
      border: 1px solid rgba(167, 139, 250, 0.25);
      animation: float-up 0.8s ease-out 0.6s both;
      display: flex;
      flex-direction: column;
      gap: 12px;

      h2 {
        margin: 0;
        font-size: 15px;
        font-weight: 600;
        color: #c4b5fd;
        display: flex;
        align-items: center;
        letter-spacing: 0.4px;
        text-transform: uppercase;
        gap: 6px;

        mat-icon { color: #a78bfa !important; }
      }
    }

    .excl-count-badge {
      display: inline-flex;
      align-items: center;
      justify-content: center;
      min-width: 20px;
      height: 20px;
      border-radius: 10px;
      background: rgba(167, 139, 250, 0.25);
      color: #e9d5ff;
      font-size: 11px;
      font-weight: 700;
      padding: 0 6px;
      margin-left: 2px;
    }

    .excl-empty {
      display: flex;
      align-items: center;
      gap: 8px;
      font-size: 0.82rem;
      color: #475569;
      padding: 8px 0;
      mat-icon { font-size: 16px; height: 16px; width: 16px; opacity: 0.5; }
    }

    .excl-table-wrap {
      overflow-x: auto;
    }

    .excl-table {
      width: 100%;
      border-collapse: collapse;
      font-size: 12px;

      thead tr {
        border-bottom: 1px solid rgba(167, 139, 250, 0.2);
      }

      th {
        text-align: left;
        padding: 4px 8px;
        font-size: 10px;
        font-weight: 600;
        text-transform: uppercase;
        letter-spacing: 0.6px;
        color: #64748b;
        white-space: nowrap;
      }

      td {
        padding: 6px 8px;
        border-bottom: 1px solid rgba(255,255,255,0.04);
        vertical-align: middle;
      }

      tr:last-child td { border-bottom: none; }

      tr.excl-row-disabled { opacity: 0.45; }
    }

    .excl-flow { white-space: nowrap; }
    .excl-flow-name {
      font-size: 12px;
      color: #94a3b8;
      font-family: 'JetBrains Mono', monospace;
    }
    .excl-disabled-hint {
      display: inline-block;
      margin-left: 5px;
      font-size: 9px;
      color: #64748b;
      background: rgba(100,116,139,0.15);
      border-radius: 4px;
      padding: 0 4px;
      vertical-align: middle;
    }

    .excl-match-chip {
      display: inline-block;
      padding: 1px 7px;
      border-radius: 8px;
      font-size: 10px;
      font-weight: 600;
      background: rgba(167,139,250,0.15);
      color: #a78bfa;
      border: 1px solid rgba(167,139,250,0.3);
      white-space: nowrap;
    }
    .excl-match-equals {
      background: rgba(96,165,250,0.15);
      color: #60a5fa;
      border-color: rgba(96,165,250,0.3);
    }

    .excl-pattern code {
      font-size: 11px;
      color: #67e8f9;
      font-family: 'JetBrains Mono', monospace;
      word-break: break-all;
    }

    .excl-reason {
      font-size: 11px;
      color: #64748b;
      max-width: 200px;

      span {
        display: block;
        overflow: hidden;
        text-overflow: ellipsis;
        white-space: nowrap;
      }
    }

    .excl-action { text-align: center; }
    .excl-edit-btn {
      background: none;
      border: none;
      cursor: pointer;
      color: #475569;
      padding: 2px;
      border-radius: 4px;
      display: inline-flex;
      align-items: center;
      transition: color 0.15s;
      &:hover { color: #a78bfa; }
    }

    .excl-footer {
      display: flex;
      align-items: center;
      justify-content: space-between;
      margin-top: auto;
      padding-top: 8px;
      border-top: 1px solid rgba(167,139,250,0.1);
    }
    .excl-updated {
      font-size: 10px;
      color: #334155;
    }
    .excl-manage-btn {
      display: inline-flex;
      align-items: center;
      gap: 4px;
      background: none;
      border: 1px solid rgba(167,139,250,0.25);
      border-radius: 8px;
      padding: 3px 10px;
      font-size: 11px;
      color: #7c6fcd;
      cursor: pointer;
      transition: color 0.15s, border-color 0.15s;
      &:hover { color: #a78bfa; border-color: rgba(167,139,250,0.5); }
    }

    .status-row {
      display: flex;
      justify-content: space-between;
      align-items: center;
      padding: 10px 0;
      border-bottom: 1px solid rgba(36, 48, 80, 0.6);

      &:last-child {
        border-bottom: none;
      }
    }

    .status-label {
      font-size: 11px;
      font-weight: 600;
      color: #4a5568;
      text-transform: uppercase;
      letter-spacing: 1px;
    }

    .status-value {
      font-size: 13px;
      color: #e8eaf6;
      font-weight: 500;
      font-family: 'JetBrains Mono', 'Fira Code', monospace;
    }

    .tag-value {
      color: #67e8f9;
    }

    .tag-hash {
      color: #4a5568;
      margin-right: 1px;
    }

    .status-indicator {
      display: flex;
      align-items: center;
      gap: 8px;
      font-size: 13px;
      font-weight: 500;
      color: #e8eaf6;
    }

    .status-dot {
      width: 9px;
      height: 9px;
      border-radius: 50%;
      background: #4a5568;

      &.status-up   {
        background: #22c55e;
        box-shadow: 0 0 8px rgba(34, 197, 94, 0.7);
        animation: pulse-green 2s ease-in-out infinite;
      }
      &.status-down { background: #ef4444; box-shadow: 0 0 6px rgba(239, 68, 68, 0.6); }
    }

    @keyframes pulse-green {
      0%, 100% { box-shadow: 0 0 4px rgba(34, 197, 94, 0.5); }
      50%       { box-shadow: 0 0 12px rgba(34, 197, 94, 0.9); }
    }

    /* ── LLM Models section ─────────────────────────────────────────────────── */

    .models-section {
      margin-top: 20px;
      border-top: 1px solid rgba(36, 48, 80, 0.6);
      padding-top: 16px;
    }

    .models-header {
      font-size: 11px;
      font-weight: 700;
      color: #e8a83a;
      text-transform: uppercase;
      letter-spacing: 1px;
      margin-bottom: 12px;
      display: flex;
      align-items: center;

      mat-icon {
        color: #e8a83a !important;
      }
    }

    .models-list {
      display: flex;
      flex-direction: column;
      gap: 6px;
    }

    .model-row {
      display: flex;
      align-items: center;
      flex-wrap: wrap;
      gap: 8px 10px;
      padding: 9px 14px;
      border-radius: 10px;
      background: rgba(13, 18, 32, 0.6);
      border: 1px solid rgba(36, 48, 80, 0.5);
      transition: background 0.2s, border-color 0.2s, box-shadow 0.2s;

      &:hover {
        background: rgba(22, 30, 48, 0.8);
        border-color: rgba(58, 74, 112, 0.7);
      }

      &.model-active {
        background: rgba(200, 146, 42, 0.08);
        border-color: rgba(200, 146, 42, 0.35);
        box-shadow: 0 0 16px rgba(200, 146, 42, 0.1);
      }

      &.model-switching {
        opacity: 0.6;
      }
    }

    .model-dot {
      width: 9px;
      height: 9px;
      border-radius: 50%;
      flex-shrink: 0;
      background: #4a5568;

      &.dot-up      { background: #22c55e; box-shadow: 0 0 6px rgba(34, 197, 94, 0.7); }
      &.dot-down    { background: #ef4444; box-shadow: 0 0 4px rgba(239, 68, 68, 0.5); }
      &.dot-pending { background: #f59e0b; animation: pulse-amber 1.4s ease-in-out infinite; }
    }

    @keyframes pulse-amber {
      0%, 100% { opacity: 1; box-shadow: 0 0 4px rgba(245, 158, 11, 0.5); }
      50%       { opacity: 0.5; box-shadow: 0 0 2px rgba(245, 158, 11, 0.2); }
    }

    @keyframes pulse {
      0%, 100% { opacity: 1; }
      50%       { opacity: 0.4; }
    }

    .model-name {
      font-size: 12px;
      font-weight: 500;
      color: #c9d1d9;
      font-family: 'JetBrains Mono', 'Fira Code', monospace;
      flex: 1;
      min-width: 0;
      overflow: hidden;
      text-overflow: ellipsis;
      white-space: nowrap;
    }

    .active-badge {
      font-size: 9px;
      font-weight: 700;
      letter-spacing: 0.8px;
      background: linear-gradient(135deg, rgba(200, 146, 42, 0.25), rgba(232, 168, 58, 0.15));
      color: #e8a83a;
      border: 1px solid rgba(200, 146, 42, 0.4);
      border-radius: 4px;
      padding: 2px 7px;
      flex-shrink: 0;
      text-transform: uppercase;
    }

    .model-status-label {
      font-size: 10px;
      font-weight: 700;
      flex-shrink: 0;
      text-transform: uppercase;
      letter-spacing: 0.5px;
      display: inline-flex;
      align-items: center;
      cursor: default;

      &.label-up      { color: #22c55e; }
      &.label-down    { color: #ef4444; cursor: help; }
      &.label-pending { color: #f59e0b; }

      .down-info-icon {
        color: #ef4444;
        opacity: 0.8;
      }
    }

    .set-active-btn {
      font-size: 11px;
      height: 26px;
      line-height: 26px;
      padding: 0 10px;
      flex-shrink: 0;
    }

    .set-primary-btn {
      font-size: 11px;
      height: 26px;
      line-height: 26px;
      padding: 0 10px;
      flex-shrink: 0;
      color: #a78bfa !important;
      border-color: rgba(167, 139, 250, 0.4) !important;

      &:hover:not([disabled]) {
        background: rgba(167, 139, 250, 0.08) !important;
        border-color: rgba(167, 139, 250, 0.7) !important;
      }
    }

    /* ── Per-model stats strip ──────────────────────────────────────────────── */

    .model-stats-strip {
      display: flex;
      align-items: center;
      gap: 4px;
      flex-wrap: wrap;
      margin-left: auto;
      flex-shrink: 0;
    }

    .model-stat-chip {
      display: inline-flex;
      align-items: center;
      padding: 1px 7px;
      border-radius: 10px;
      font-size: 10px;
      font-weight: 600;
      white-space: nowrap;
      cursor: default;
      letter-spacing: 0.2px;

      &.stat-cpm {
        background: rgba(99, 179, 237, 0.12);
        color: #63b3ed;
        border: 1px solid rgba(99, 179, 237, 0.25);
      }

      &.stat-ok {
        background: rgba(52, 211, 153, 0.12);
        color: #34d399;
        border: 1px solid rgba(52, 211, 153, 0.25);
      }

      &.stat-err {
        background: rgba(239, 68, 68, 0.12);
        color: #f87171;
        border: 1px solid rgba(239, 68, 68, 0.25);
      }

      &.stat-avg {
        background: rgba(167, 139, 250, 0.10);
        color: #a78bfa;
        border: 1px solid rgba(167, 139, 250, 0.22);
      }
    }

    /* ── Aggregate stats row ────────────────────────────────────────────────── */

    .aggregate-stats-row {
      display: flex;
      align-items: center;
      gap: 6px;
      flex-wrap: wrap;
      margin-top: 10px;
      padding: 8px 12px;
      background: rgba(255, 255, 255, 0.03);
      border: 1px solid rgba(255, 255, 255, 0.07);
      border-radius: 8px;

      .agg-label {
        font-size: 10px;
        font-weight: 700;
        text-transform: uppercase;
        letter-spacing: 0.8px;
        color: #64748b;
        margin-right: 4px;
        white-space: nowrap;
      }
    }

    /* ── Real-time Request Rate Chart ───────────────────────────────────────── */

    .chart-section {
      margin-top: 14px;
      background: rgba(8, 12, 24, 0.6);
      border: 1px solid rgba(58, 74, 112, 0.4);
      border-radius: 10px;
      padding: 10px 14px 8px;
    }

    .chart-header {
      display: flex;
      align-items: center;
      justify-content: space-between;
      flex-wrap: wrap;
      gap: 6px;
      margin-bottom: 6px;
    }

    .chart-title {
      font-size: 10px;
      font-weight: 700;
      text-transform: uppercase;
      letter-spacing: 0.8px;
      color: #64748b;
      display: flex;
      align-items: center;

      mat-icon { color: #64748b !important; }
    }

    .chart-legend {
      display: flex;
      align-items: center;
      gap: 10px;
      flex-wrap: wrap;
    }

    .legend-item {
      display: flex;
      align-items: center;
      gap: 4px;
      font-size: 9px;
      color: #94a3b8;
      white-space: nowrap;
      transition: opacity 0.2s;

      &.legend-item-hidden {
        opacity: 0.35;
        text-decoration: line-through;
      }

      &:hover { opacity: 0.8; }
    }

    .legend-dot {
      width: 8px;
      height: 8px;
      border-radius: 50%;
      flex-shrink: 0;
    }

    .legend-dot-total {
      background: #e8a83a;
      border-radius: 2px; /* square for dashed line */
    }

    .chart-svg {
      display: block;
      width: 100%;
      height: auto;
      overflow: visible;
    }

    .chart-grid {
      stroke: rgba(58, 74, 112, 0.35);
      stroke-width: 1;
      stroke-dasharray: 3 4;
    }

    .chart-axis-label {
      font-size: 8px;
      fill: #475569;
      font-family: 'JetBrains Mono', monospace;
    }

    .chart-y-label {
      text-anchor: end;
    }

    .chart-x-label {
      text-anchor: middle;
    }

    .chart-line {
      opacity: 0.85;
      transition: opacity 0.3s;

      &:hover { opacity: 1; }
    }

    .chart-line-total {
      opacity: 0.7;
    }

    .chart-dot {
      opacity: 0.9;
    }

    .chart-footer {
      display: flex;
      align-items: center;
      justify-content: flex-end;
      gap: 6px;
      margin-top: 4px;
    }

    .chart-note {
      font-size: 9px;
      color: #334155;
      letter-spacing: 0.2px;
    }

    .chart-live-dot {
      width: 5px;
      height: 5px;
      border-radius: 50%;
      background: #22c55e;
      box-shadow: 0 0 6px rgba(34, 197, 94, 0.8);
      animation: pulse 1.4s ease-in-out infinite;
      flex-shrink: 0;
    }

    .chart-waiting {
      display: flex;
      align-items: center;
      gap: 6px;
      margin-top: 12px;
      font-size: 10px;
      color: #334155;
      padding: 6px 0;

      mat-icon { color: #334155 !important; }
    }

    /* Chart mode toggle (Lines / Bars) */
    .chart-mode-toggle {
      display: flex;
      gap: 2px;

      button {
        background: transparent;
        border: 1px solid rgba(71, 85, 105, 0.4);
        border-radius: 4px;
        color: #475569;
        font-size: 9px;
        padding: 2px 7px;
        cursor: pointer;
        transition: background 0.15s, color 0.15s, border-color 0.15s;
        line-height: 1.5;

        &.active {
          background: rgba(99, 179, 237, 0.15);
          border-color: rgba(99, 179, 237, 0.5);
          color: #63b3ed;
        }

        &:hover:not(.active) {
          background: rgba(255, 255, 255, 0.04);
          border-color: rgba(71, 85, 105, 0.6);
          color: #94a3b8;
        }
      }
    }

    /* SVG chart tooltip overlay */
    .chart-tooltip {
      position: absolute;
      background: rgba(15, 20, 35, 0.97);
      border: 1px solid rgba(99, 179, 237, 0.25);
      border-radius: 6px;
      padding: 6px 10px;
      font-size: 10px;
      color: #e2e8f0;
      pointer-events: none;
      white-space: nowrap;
      z-index: 20;
      box-shadow: 0 4px 12px rgba(0, 0, 0, 0.5);
      font-family: 'JetBrains Mono', monospace;
      line-height: 1.6;

      strong {
        font-size: 11px;
        display: block;
        margin-bottom: 1px;
      }

      .chart-tooltip-time {
        opacity: 0.5;
        font-size: 9px;
      }
    }

    /* Value label next to latest-value dot (shown when ≤5 series visible) */
    .chart-value-label {
      font-size: 9px;
      font-family: 'JetBrains Mono', monospace;
      opacity: 0.85;
    }

    /* Bar chart bars */
    .chart-bar {
      opacity: 0.8;
      transition: opacity 0.2s;

      &:hover { opacity: 1; }
    }

    /* ── Agent Flow Stats Pane ──────────────────────────────────────────────── */

    .flow-stats-pane {
      width: 100%;
      max-width: 1280px;
      background: rgba(22, 30, 48, 0.85);
      backdrop-filter: blur(12px);
      border-radius: 16px;
      padding: 24px 28px;
      margin-bottom: 32px;
      box-shadow:
        0 4px 32px rgba(0,0,0,0.5),
        0 0 0 1px rgba(99,179,237,0.15),
        inset 0 1px 0 rgba(255,255,255,0.03);
      border: 1px solid rgba(99,179,237,0.2);
      animation: float-up 0.8s ease-out 0.5s both;
    }

    .flow-stats-header {
      display: flex;
      align-items: center;
      font-size: 14px;
      font-weight: 700;
      color: #63b3ed;
      text-transform: uppercase;
      letter-spacing: 0.8px;
      margin-bottom: 16px;

      mat-icon { color: #63b3ed !important; }
    }

    .flow-stats-count {
      margin-left: 8px;
      font-size: 11px;
      font-weight: 600;
      background: rgba(99,179,237,0.15);
      color: #93c5fd;
      border-radius: 10px;
      padding: 1px 8px;
      letter-spacing: 0.2px;
    }

    .flow-stats-table-wrap {
      overflow-x: auto;
      margin-bottom: 16px;
    }

    .flow-stats-table {
      width: 100%;
      border-collapse: collapse;
      font-size: 12px;

      thead tr {
        border-bottom: 1px solid rgba(99,179,237,0.2);
      }

      th {
        text-align: left;
        padding: 5px 10px;
        font-size: 10px;
        font-weight: 700;
        text-transform: uppercase;
        letter-spacing: 0.6px;
        color: #475569;
        white-space: nowrap;

        &.num-col { text-align: right; }
      }

      .sort-btn {
        background: none;
        border: none;
        color: inherit;
        font: inherit;
        cursor: pointer;
        padding: 0;
        display: inline-flex;
        align-items: center;
        gap: 3px;
        text-transform: uppercase;
        letter-spacing: 0.6px;
        &:hover { color: #94a3b8; }
      }

      .sort-arrow {
        font-size: 8px;
        color: #93c5fd;
        line-height: 1;
      }

      td {
        padding: 7px 10px;
        border-bottom: 1px solid rgba(255,255,255,0.04);
        vertical-align: middle;
        color: #94a3b8;

        &.num-col { text-align: right; font-family: 'JetBrains Mono', monospace; font-size: 11px; }
      }

      tfoot td {
        border-top: 1px solid rgba(99,179,237,0.2);
        border-bottom: none;
        padding-top: 8px;
        font-weight: 700;
        color: #cbd5e1;
      }

      tbody tr:last-child td { border-bottom: none; }
    }

    .flow-stat-row {
      cursor: pointer;
    }
    .flow-stat-row:hover td {
      background: rgba(99,179,237,0.04);
    }

    .flow-stat-aggregate td {
      color: #e2e8f0;
    }

    .flow-name-cell {
      display: flex;
      align-items: center;
      gap: 7px;
      font-family: 'JetBrains Mono', monospace;
      font-size: 11px;
      color: #cbd5e1 !important;
      white-space: nowrap;
    }

    .flow-name-col {
      display: flex;
      flex-direction: column;
      gap: 1px;
    }

    .flow-last-activity {
      font-size: 9px;
      color: rgba(255,255,255,0.38);
      line-height: 1.2;
      white-space: nowrap;
    }

    .flow-last-anomaly {
      color: rgba(251,191,36,0.6);
    }

    .flow-detail-recency {
      font-size: 10px;
      color: #64748b;
    }

    .flow-detail-recency-anomaly {
      color: rgba(251,191,36,0.75);
    }

    .agg-label-cell {
      font-size: 10px;
      font-weight: 700;
      text-transform: uppercase;
      letter-spacing: 0.6px;
      color: #64748b !important;
    }

    .flow-color-dot {
      width: 8px;
      height: 8px;
      border-radius: 50%;
      flex-shrink: 0;
    }

    .flow-name-link {
      display: inline-flex;
      align-items: center;
      gap: 2px;
      background: none;
      border: none;
      padding: 0;
      cursor: pointer;
      font-family: 'JetBrains Mono', monospace;
      font-size: 11px;
      color: #93c5fd;
      white-space: nowrap;
      line-height: 1;
      transition: color 0.15s;
    }
    .flow-name-link:hover {
      color: #bfdbfe;
      text-decoration: underline;
    }
    .flow-name-arrow {
      font-size: 14px !important;
      width: 14px !important;
      height: 14px !important;
      opacity: 0.7;
    }

    .flow-type-badge {
      display: inline-block;
      padding: 1px 7px;
      border-radius: 8px;
      font-size: 9px;
      font-weight: 700;
      text-transform: uppercase;
      letter-spacing: 0.4px;
      white-space: nowrap;

      &.ftype-llm           { background: rgba(167,139,250,0.15); color: #c4b5fd; border: 1px solid rgba(167,139,250,0.25); }
      &.ftype-regex         { background: rgba(251,191,36,0.12);  color: #fbbf24; border: 1px solid rgba(251,191,36,0.25); }
      &.ftype-condition     { background: rgba(52,211,153,0.12);  color: #34d399; border: 1px solid rgba(52,211,153,0.25); }
      &.ftype-js            { background: rgba(251,146,60,0.12);  color: #fb923c; border: 1px solid rgba(251,146,60,0.25); }
      &.ftype-judging       { background: rgba(99,179,237,0.12);  color: #63b3ed; border: 1px solid rgba(99,179,237,0.25); }
      &.ftype-llm_log_js    { background: rgba(248,113,113,0.12); color: #f87171; border: 1px solid rgba(248,113,113,0.25); }
    }

    .flow-source-badge {
      display: inline-block;
      padding: 1px 7px;
      border-radius: 8px;
      font-size: 9px;
      font-weight: 600;
      text-transform: uppercase;
      letter-spacing: 0.4px;
      white-space: nowrap;

      &.fsrc-loki        { background: rgba(245,158,11,0.12); color: #fbbf24; border: 1px solid rgba(245,158,11,0.2); }
      &.fsrc-prometheus  { background: rgba(239,68,68,0.12);  color: #f87171; border: 1px solid rgba(239,68,68,0.2); }
      &.fsrc-tempo       { background: rgba(52,211,153,0.12); color: #34d399; border: 1px solid rgba(52,211,153,0.2); }
      &.fsrc-opensearch  { background: rgba(0,164,224,0.12);  color: #38bdf8; border: 1px solid rgba(0,164,224,0.2); }
      &.fsrc-llm_log     { background: rgba(99,179,237,0.12); color: #63b3ed; border: 1px solid rgba(99,179,237,0.2); }
    }

    .stat-ok     { color: #34d399 !important; }
    .stat-anomaly { color: #fbbf24 !important; }
    .stat-error  { color: #f87171 !important; }
    .stat-loki   { color: #63b3ed !important; }
    .stat-cpm    { color: #a78bfa !important; }

    /* ── Row expand indicator ──────────────────────────────────────────── */
    .flow-row-expanded td {
      background: rgba(99, 179, 237, 0.06) !important;
    }
    .flow-expand-icon {
      font-size: 14px !important;
      width: 14px !important;
      height: 14px !important;
      color: #64748b;
      margin-left: auto;
      flex-shrink: 0;
    }

    /* ── Expandable detail row ─────────────────────────────────────────── */
    .flow-detail-row > td {
      padding: 0 !important;
      border-bottom: 1px solid rgba(99,179,237,0.15);
    }

    .flow-detail-panel {
      padding: 12px 16px 14px;
      background: rgba(15, 23, 42, 0.6);
      border-left: 3px solid rgba(99,179,237,0.3);
    }

    .flow-detail-header {
      display: flex;
      align-items: center;
      gap: 8px;
      margin-bottom: 10px;
    }

    .flow-detail-title {
      font-family: 'JetBrains Mono', monospace;
      font-size: 12px;
      font-weight: 700;
      color: #cbd5e1;
    }

    .flow-detail-subtitle {
      font-size: 10px;
      color: #64748b;
      margin-left: 4px;
    }

    .flow-detail-analyze-btn {
      display: inline-flex;
      align-items: center;
      gap: 4px;
      margin-left: auto;
      background: rgba(99,179,237,0.12);
      border: 1px solid rgba(99,179,237,0.3);
      border-radius: 6px;
      color: #93c5fd;
      font-size: 11px;
      padding: 3px 10px;
      cursor: pointer;
      transition: background 0.15s;
      mat-icon { font-size: 14px !important; width: 14px !important; height: 14px !important; }
      &:hover { background: rgba(99,179,237,0.22); }
      &:disabled { opacity: 0.5; cursor: default; }
    }

    .flow-detail-loading {
      display: flex;
      align-items: center;
      gap: 8px;
      color: #64748b;
      font-size: 11px;
      padding: 6px 0;
    }

    .flow-detail-empty {
      font-size: 11px;
      color: #64748b;
      padding: 6px 0;
    }

    /* Individual execution block */
    .flow-detail-exec {
      border-left: 2px solid #334155;
      margin: 6px 0;
      padding: 6px 10px;
      border-radius: 0 4px 4px 0;
      background: rgba(30,41,59,0.5);
      &.exec-status-anomalies_found { border-left-color: #fbbf24; }
      &.exec-status-error           { border-left-color: #f87171; }
      &.exec-status-ok              { border-left-color: #34d399; }
      &.exec-status-no_logs         { border-left-color: #64748b; }
      &.exec-status-excluded        { border-left-color: #a78bfa; }
      &.exec-status-pending,
      &.exec-status-in_progress     { border-left-color: #60a5fa; }
    }

    .exec-meta-row {
      display: flex;
      align-items: center;
      gap: 8px;
      flex-wrap: wrap;
      margin-bottom: 3px;
    }

    .exec-status-badge {
      display: inline-block;
      padding: 1px 6px;
      border-radius: 6px;
      font-size: 9px;
      font-weight: 700;
      text-transform: uppercase;
      &.exec-s-ok              { background: rgba(52,211,153,0.15); color: #34d399; }
      &.exec-s-anomalies_found { background: rgba(251,191,36,0.15); color: #fbbf24; }
      &.exec-s-error           { background: rgba(248,113,113,0.15); color: #f87171; }
      &.exec-s-no_logs         { background: rgba(100,116,139,0.2); color: #94a3b8; }
      &.exec-s-excluded        { background: rgba(167,139,250,0.15); color: #a78bfa; }
      &.exec-s-pending,
      &.exec-s-in_progress     { background: rgba(96,165,250,0.15); color: #60a5fa; }
    }

    .exec-window {
      font-family: 'JetBrains Mono', monospace;
      font-size: 10px;
      color: #94a3b8;
    }

    .exec-time-ago {
      font-size: 10px;
      color: #64748b;
    }

    .exec-llm-tag {
      font-size: 9px;
      color: #a78bfa;
      background: rgba(167,139,250,0.1);
      border-radius: 4px;
      padding: 1px 5px;
    }

    .exec-llm-dur {
      font-size: 9px;
      color: #64748b;
    }

    .exec-summary {
      font-size: 11px;
      color: #94a3b8;
      margin-top: 2px;
      line-height: 1.4;
    }

    .exec-error-msg {
      font-size: 10px;
      color: #f87171;
      font-family: 'JetBrains Mono', monospace;
      margin-top: 2px;
    }

    .exec-findings {
      margin-top: 6px;
      display: flex;
      flex-direction: column;
      gap: 4px;
    }

    .exec-finding {
      display: flex;
      align-items: flex-start;
      gap: 6px;
      font-size: 11px;
      color: #cbd5e1;
    }

    .finding-sev {
      display: inline-block;
      padding: 0 5px;
      border-radius: 4px;
      font-size: 8px;
      font-weight: 800;
      text-transform: uppercase;
      flex-shrink: 0;
      margin-top: 1px;
      &.finding-sev-critical { background: rgba(239,68,68,0.25); color: #f87171; }
      &.finding-sev-high     { background: rgba(249,115,22,0.25); color: #fb923c; }
      &.finding-sev-medium   { background: rgba(245,158,11,0.25); color: #fbbf24; }
      &.finding-sev-low      { background: rgba(52,211,153,0.15); color: #34d399; }
    }

    .finding-desc {
      flex: 1;
    }

    .finding-evidence {
      display: block;
      font-size: 9px;
      font-family: 'JetBrains Mono', monospace;
      color: #64748b;
      margin-top: 2px;
      white-space: pre-wrap;
      word-break: break-all;
    }

    .anomaly-badge {
      display: inline-block;
      background: rgba(245,158,11,0.18);
      color: #fbbf24;
      border: 1px solid rgba(245,158,11,0.35);
      border-radius: 8px;
      padding: 0 6px;
      font-size: 10px;
      font-weight: 700;
    }

    .error-badge {
      display: inline-block;
      background: rgba(239,68,68,0.18);
      color: #f87171;
      border: 1px solid rgba(239,68,68,0.35);
      border-radius: 8px;
      padding: 0 6px;
      font-size: 10px;
      font-weight: 700;
    }

    .flow-chart-section {
      margin-top: 4px;
      background: rgba(8,12,24,0.6);
      border: 1px solid rgba(99,179,237,0.18);
      border-radius: 10px;
      padding: 10px 14px 8px;
    }

    .switch-error {
      margin-top: 8px;
      font-size: 12px;
      color: #fca5a5;
      display: flex;
      align-items: center;
      gap: 4px;
      background: rgba(239, 68, 68, 0.1);
      border: 1px solid rgba(239, 68, 68, 0.2);
      border-radius: 6px;
      padding: 6px 10px;
    }

    /* ── Auto-switch notification banner ────────────────────────────────────── */

    .auto-switch-banner {
      display: flex;
      align-items: flex-start;
      gap: 8px;
      margin-bottom: 12px;
      padding: 10px 14px;
      background: rgba(245, 158, 11, 0.08);
      border: 1px solid rgba(245, 158, 11, 0.35);
      border-radius: 8px;
      font-size: 12px;
      color: #fbbf24;
      line-height: 1.5;
      animation: pulse-amber-border 2.5s ease-in-out infinite;
    }

    @keyframes pulse-amber-border {
      0%, 100% { border-color: rgba(245, 158, 11, 0.35); box-shadow: none; }
      50%       { border-color: rgba(245, 158, 11, 0.65); box-shadow: 0 0 10px rgba(245, 158, 11, 0.12); }
    }

    /* ── Model row states for adaptive failover ─────────────────────────────── */

    .model-row {
      &.model-fallback {
        background: rgba(245, 158, 11, 0.06);
        border-color: rgba(245, 158, 11, 0.30);
        box-shadow: 0 0 14px rgba(245, 158, 11, 0.08);
      }

      &.model-primary-down {
        background: rgba(239, 68, 68, 0.04);
        border-color: rgba(239, 68, 68, 0.25);
        opacity: 0.85;
      }
    }

    /* ── Fallback badge ──────────────────────────────────────────────────────── */

    .fallback-badge {
      font-size: 9px;
      font-weight: 700;
      letter-spacing: 0.8px;
      background: linear-gradient(135deg, rgba(245, 158, 11, 0.22), rgba(251, 191, 36, 0.12));
      color: #fbbf24;
      border: 1px solid rgba(245, 158, 11, 0.50);
      border-radius: 4px;
      padding: 2px 7px;
      flex-shrink: 0;
      text-transform: uppercase;
      cursor: help;
      animation: pulse-amber-badge 2.5s ease-in-out infinite;
    }

    @keyframes pulse-amber-badge {
      0%, 100% { box-shadow: none; }
      50%       { box-shadow: 0 0 8px rgba(245, 158, 11, 0.35); }
    }

    /* ── Primary badge (shown when primary is down and we're on fallback) ────── */

    .primary-badge {
      font-size: 9px;
      font-weight: 700;
      letter-spacing: 0.8px;
      background: rgba(239, 68, 68, 0.12);
      color: #f87171;
      border: 1px solid rgba(239, 68, 68, 0.35);
      border-radius: 4px;
      padding: 2px 7px;
      flex-shrink: 0;
      text-transform: uppercase;
      cursor: help;
    }

    /* ── Tab Container ──────────────────────────────────────────────────────── */

    .tab-container {
      width: 100%;
      max-width: 1800px;
      margin: 0 auto;
      animation: float-up 0.8s ease-out 0.5s both;
    }

    .home-tab-group {
      width: 100%;

      /* Tab bar background */
      ::ng-deep .mat-mdc-tab-header {
        background: rgba(13, 18, 32, 0.95);
        border-radius: 12px 12px 0 0;
        border: 1px solid rgba(36, 48, 80, 0.6);
        border-bottom: none;
      }

      /* Tab label styling */
      ::ng-deep .mat-mdc-tab .mdc-tab__text-label {
        color: #4a5568;
        font-family: 'JetBrains Mono', 'Fira Code', monospace;
        font-size: 12px;
        font-weight: 600;
        letter-spacing: 0.5px;
        text-transform: uppercase;
        display: flex;
        align-items: center;
        gap: 6px;
        transition: color 0.2s;
      }

      /* Active tab label */
      ::ng-deep .mat-mdc-tab.mdc-tab--active .mdc-tab__text-label {
        color: #e8a83a;
      }

      /* Tab indicator (underline) */
      ::ng-deep .mdc-tab-indicator__content--underline {
        border-color: #e8a83a !important;
      }

      /* Tab ripple */
      ::ng-deep .mat-mdc-tab .mat-ripple-element {
        background: rgba(232, 168, 58, 0.08);
      }

      /* Tab body / content area */
      ::ng-deep .mat-mdc-tab-body-wrapper {
        background: rgba(8, 12, 24, 0.85);
        border-radius: 0 0 12px 12px;
        border: 1px solid rgba(36, 48, 80, 0.6);
        border-top: none;
      }

      ::ng-deep .mat-mdc-tab-body-content {
        overflow: hidden;
      }
    }

    .tab-icon {
      font-size: 16px;
      height: 16px;
      width: 16px;
    }

    .tab-content {
      padding: 24px;
    }

    /* Empty state shown when no data in a tab */
    .tab-empty-state {
      display: flex;
      flex-direction: column;
      align-items: center;
      justify-content: center;
      padding: 60px 24px;
      color: #4a5568;
      gap: 12px;
      text-align: center;

      mat-icon {
        font-size: 48px;
        height: 48px;
        width: 48px;
        opacity: 0.2;
      }

      p {
        margin: 0;
        font-size: 13px;
        font-family: 'JetBrains Mono', monospace;
        color: #4a5568;
      }

      span {
        font-size: 11px;
        color: #2d3748;
        font-family: 'JetBrains Mono', monospace;
      }
    }

    /* ── Monitoring Panels ──────────────────────────────────────────────────── */

    .monitoring-panels {
      display: grid;
      grid-template-columns: repeat(3, 1fr);
      gap: 20px;
      width: 100%;
    }

    .monitor-panel {
      background: rgba(8, 12, 24, 0.9);
      backdrop-filter: blur(8px);
      border-radius: 12px;
      overflow: hidden;
      display: flex;
      flex-direction: column;
      min-height: 380px;
      max-height: 480px;
      border: 1px solid rgba(36, 48, 80, 0.6);
      box-shadow: 0 4px 24px rgba(0, 0, 0, 0.4);
      transition: border-color 0.2s, box-shadow 0.2s;

      &:hover {
        border-color: rgba(58, 74, 112, 0.8);
        box-shadow: 0 4px 32px rgba(0, 0, 0, 0.5), 0 0 20px rgba(124, 58, 237, 0.06);
      }
    }

    /* Orbit Agent panel now lives in its own tab — full width, taller */
    .orbit-agent-panel-full {
      min-height: 500px;
      max-height: 700px;
    }

    .panel-header {
      display: flex;
      align-items: center;
      gap: 8px;
      padding: 10px 14px;
      background: rgba(13, 18, 32, 0.95);
      border-bottom: 1px solid rgba(36, 48, 80, 0.7);
      flex-shrink: 0;
    }

    .panel-icon {
      font-size: 16px;
      height: 16px;
      width: 16px;
    }

    /* Panel accent colors */
    .loki-icon        { color: #f5a623; filter: drop-shadow(0 0 4px rgba(245, 166, 35, 0.5)); }
    .prometheus-icon  { color: #e6522c; filter: drop-shadow(0 0 4px rgba(230, 82, 44, 0.5)); }
    .tempo-icon       { color: #a371f7; filter: drop-shadow(0 0 4px rgba(163, 113, 247, 0.5)); }
    .orbit-agent-icon { color: #34d399; filter: drop-shadow(0 0 4px rgba(52, 211, 153, 0.5)); }

    .panel-title {
      font-size: 12px;
      font-weight: 700;
      color: #8892b0;
      letter-spacing: 1px;
      flex: 1;
      font-family: 'JetBrains Mono', 'Fira Code', monospace;
      text-transform: uppercase;
    }

    .live-dot {
      width: 7px;
      height: 7px;
      border-radius: 50%;
      background: #4a5568;
      transition: background 0.3s, box-shadow 0.3s;

      &.connected {
        background: #22c55e;
        box-shadow: 0 0 6px rgba(34, 197, 94, 0.8);
        animation: pulse-green 2s ease-in-out infinite;
      }
    }

    .live-label {
      font-size: 10px;
      color: #4a5568;
      font-family: 'JetBrains Mono', monospace;
      letter-spacing: 0.3px;
    }

    /* ── Loki severity multi-select filter ──────────────────────────────────── */
    .loki-sev-filter {
      display: flex;
      align-items: center;
      gap: 3px;
      flex-wrap: wrap;
      margin-left: 4px;
    }

    .loki-sev-chip {
      display: inline-flex;
      align-items: center;
      border: 1px solid transparent;
      border-radius: 3px;
      padding: 0 5px;
      font-size: 8px;
      font-weight: 700;
      text-transform: uppercase;
      letter-spacing: 0.4px;
      cursor: pointer;
      background: transparent;
      font-family: 'JetBrains Mono', 'Fira Code', monospace;
      transition: background 0.15s, border-color 0.15s, opacity 0.15s;
      opacity: 0.3;
      line-height: 1.8;

      &.active { opacity: 1; }
      &:hover  { opacity: 0.75; }
      &.active:hover { opacity: 1; }

      &.lsev-error   { border-color: rgba(239, 68, 68, 0.5);   color: #f87171; }
      &.lsev-error.active   { background: rgba(239, 68, 68, 0.15);   border-color: #f87171; }

      &.lsev-warning { border-color: rgba(245, 158, 11, 0.5);  color: #fbbf24; }
      &.lsev-warning.active { background: rgba(245, 158, 11, 0.15);  border-color: #fbbf24; }

      &.lsev-info    { border-color: rgba(59, 130, 246, 0.5);  color: #60a5fa; }
      &.lsev-info.active    { background: rgba(59, 130, 246, 0.15);  border-color: #60a5fa; }

      &.lsev-debug   { border-color: rgba(74, 85, 104, 0.5);   color: #9ca3af; }
      &.lsev-debug.active   { background: rgba(74, 85, 104, 0.2);    border-color: #9ca3af; }

      &.lsev-trace   { border-color: rgba(192, 132, 252, 0.5); color: #c084fc; }
      &.lsev-trace.active   { background: rgba(192, 132, 252, 0.12); border-color: #c084fc; }

      &.lsev-unknown { border-color: rgba(74, 85, 104, 0.4);   color: #6b7280; }
      &.lsev-unknown.active { background: rgba(74, 85, 104, 0.15);   border-color: #6b7280; }
    }

    .panel-body {
      flex: 1;
      overflow-y: auto;
      padding: 4px 0;
      font-family: 'JetBrains Mono', 'Fira Code', 'Consolas', monospace;

      &::-webkit-scrollbar { width: 4px; }
      &::-webkit-scrollbar-track { background: rgba(4, 6, 13, 0.5); }
      &::-webkit-scrollbar-thumb { background: rgba(36, 48, 80, 0.8); border-radius: 2px; }
    }

    .entry-row {
      display: flex;
      align-items: baseline;
      gap: 8px;
      padding: 3px 12px;
      border-bottom: 1px solid rgba(13, 18, 32, 0.8);
      font-size: 11px;
      line-height: 1.5;
      transition: background 0.15s;
      flex-wrap: wrap;
      color: #8892b0;

      &:hover { background: rgba(22, 30, 48, 0.6); }
      &.level-error   { border-left: 2px solid #ef4444; color: #fca5a5; }
      &.level-warning { border-left: 2px solid #f59e0b; color: #fcd34d; }
      &.level-debug   { border-left: 2px solid #4a5568; }
    }

    .entry-time {
      color: #4a5568;
      font-size: 10px;
      white-space: nowrap;
      flex-shrink: 0;
    }

    .entry-metric {
      color: #60a5fa;
      font-weight: 600;
      flex-shrink: 0;
      font-size: 11px;
    }

    .entry-job {
      color: #a78bfa;
      font-size: 10px;
      font-weight: 500;
      background: rgba(167, 139, 250, 0.12);
      border: 1px solid rgba(167, 139, 250, 0.25);
      border-radius: 4px;
      padding: 1px 5px;
      flex-shrink: 0;
      max-width: 120px;
      overflow: hidden;
      text-overflow: ellipsis;
      white-space: nowrap;
    }

    .entry-value {
      color: #34d399;
      font-weight: 600;
      flex-shrink: 0;
    }
    .entry-value.value-down {
      color: #ef4444;
    }

    .entry-message {
      color: #8892b0;
      word-break: break-all;
      flex: 1;
      min-width: 0;
    }

    .entry-span {
      color: #c084fc;
      font-weight: 500;
      flex: 1;
    }

    .trace-id {
      color: #4a5568;
      font-size: 10px;
      cursor: help;
      flex-shrink: 0;
    }

    .entry-duration {
      color: #34d399;
      font-weight: 600;
      flex-shrink: 0;

      &.slow { color: #ef4444; }
    }

    .level-badge {
      border-radius: 3px;
      padding: 0 5px;
      font-size: 9px;
      font-weight: 700;
      text-transform: uppercase;
      flex-shrink: 0;
      letter-spacing: 0.3px;

      &.badge-error   { background: rgba(239, 68, 68, 0.15);   color: #f87171; }
      &.badge-warning { background: rgba(245, 158, 11, 0.15);  color: #fbbf24; }
      &.badge-info    { background: rgba(59, 130, 246, 0.15);  color: #60a5fa; }
      &.badge-debug   { background: rgba(74, 85, 104, 0.2);    color: #6b7280; }
      &.badge-trace   { background: rgba(192, 132, 252, 0.12); color: #c084fc; }
      &.badge-unknown { background: rgba(74, 85, 104, 0.15);   color: #6b7280; }
    }

    .empty-state {
      display: flex;
      flex-direction: column;
      align-items: center;
      justify-content: center;
      height: 160px;
      color: #4a5568;
      gap: 10px;

      mat-icon { font-size: 36px; height: 36px; width: 36px; opacity: 0.25; }
      p { margin: 0; font-size: 11px; font-family: 'JetBrains Mono', monospace; letter-spacing: 0.5px; }
    }

    /* ── Agent badge system ─────────────────────────────────────────────────── */

    .agent-badge {
      display: inline-flex;
      align-items: center;
      gap: 3px;
      border-radius: 4px;
      padding: 1px 6px;
      font-size: 9px;
      font-weight: 700;
      text-transform: uppercase;
      flex-shrink: 0;
      letter-spacing: 0.4px;
      white-space: nowrap;
      cursor: default;
      transition: opacity 0.15s;

      .badge-icon {
        font-size: 8px;
        opacity: 0.7;
        font-style: normal;
      }

      &:hover { opacity: 0.85; }
    }

    /* Loki producer/app badge – orange-amber */
    .loki-badge-app {
      background: rgba(245, 166, 35, 0.10);
      color: #f5a623;
      border: 1px solid rgba(245, 166, 35, 0.25);
      max-width: 120px;
      overflow: hidden;
      text-overflow: ellipsis;
    }

    /* Flow badge – teal/green */
    .agent-badge-flow {
      background: rgba(52, 211, 153, 0.12);
      color: #34d399;
      border: 1px solid rgba(52, 211, 153, 0.28);
    }

    /* Status badge – colour by state */
    .agent-badge-status {
      border: 1px solid transparent;

      &.status-ok      { background: rgba(34, 197, 94, 0.12);  color: #4ade80; border-color: rgba(34, 197, 94, 0.28); }
      &.status-anomaly { background: rgba(245, 158, 11, 0.14); color: #fbbf24; border-color: rgba(245, 158, 11, 0.30); }
      &.status-error   { background: rgba(239, 68, 68, 0.12);  color: #f87171; border-color: rgba(239, 68, 68, 0.28); }
      &.status-no-logs { background: rgba(74, 85, 104, 0.15);  color: #6b7280; border-color: rgba(74, 85, 104, 0.25); }
    }

    /* Source badge – amber/orange */
    .agent-badge-source {
      background: rgba(245, 166, 35, 0.10);
      color: #f5a623;
      border: 1px solid rgba(245, 166, 35, 0.25);
    }

    /* Environment badge – sky blue */
    .agent-badge-env {
      background: rgba(56, 189, 248, 0.10);
      color: #38bdf8;
      border: 1px solid rgba(56, 189, 248, 0.22);
    }

    /* Project badge – violet */
    .agent-badge-project {
      background: rgba(167, 139, 250, 0.10);
      color: #a78bfa;
      border: 1px solid rgba(167, 139, 250, 0.22);
    }

    /* Version badge – slate */
    .agent-badge-version {
      background: rgba(100, 116, 139, 0.12);
      color: #94a3b8;
      border: 1px solid rgba(100, 116, 139, 0.22);
    }

    /* Log lines badge – cyan */
    .agent-badge-loglines {
      background: rgba(34, 211, 238, 0.08);
      color: #22d3ee;
      border: 1px solid rgba(34, 211, 238, 0.18);
    }

    /* Severity badge – colour by severity */
    .agent-badge-severity {
      border: 1px solid transparent;

      &.sev-critical { background: rgba(239, 68, 68, 0.18);  color: #f87171; border-color: rgba(239, 68, 68, 0.35); }
      &.sev-high     { background: rgba(249, 115, 22, 0.14); color: #fb923c; border-color: rgba(249, 115, 22, 0.30); }
      &.sev-medium   { background: rgba(245, 158, 11, 0.12); color: #fbbf24; border-color: rgba(245, 158, 11, 0.28); }
      &.sev-low      { background: rgba(74, 222, 128, 0.10); color: #4ade80; border-color: rgba(74, 222, 128, 0.22); }
    }

    /* ── Environment Pulse section ──────────────────────────────────────────── */

    .env-pulse-section {
      width: 100%;
      max-width: 1800px;
      margin: 0 auto 32px;
      animation: float-up 0.8s ease-out 0.5s both;
    }

    .env-pulse-header {
      display: flex;
      align-items: center;
      gap: 10px;
      margin-bottom: 16px;
      flex-wrap: wrap;
    }

    .env-pulse-icon {
      font-size: 18px;
      height: 18px;
      width: 18px;
      color: #34d399;
      filter: drop-shadow(0 0 6px rgba(52, 211, 153, 0.5));
    }

    .env-pulse-title {
      font-size: 13px;
      font-weight: 700;
      color: #34d399;
      text-transform: uppercase;
      letter-spacing: 1.5px;
      font-family: 'JetBrains Mono', monospace;
    }

    .env-pulse-counters {
      display: flex;
      gap: 8px;
      flex-wrap: wrap;
      flex: 1;
    }

    .counter-chip {
      display: inline-flex;
      align-items: center;
      gap: 5px;
      font-size: 10px;
      font-weight: 700;
      text-transform: uppercase;
      letter-spacing: 0.5px;
      padding: 3px 9px;
      border-radius: 20px;
      font-family: 'JetBrains Mono', monospace;
    }

    .chip-dot {
      width: 6px;
      height: 6px;
      border-radius: 50%;
      flex-shrink: 0;
    }

    .chip-healthy  { background: rgba(34, 197, 94, 0.12);  color: #4ade80; border: 1px solid rgba(34, 197, 94, 0.3); }
    .chip-noisy    { background: rgba(245, 158, 11, 0.12); color: #fbbf24; border: 1px solid rgba(245, 158, 11, 0.3); }
    .chip-degraded { background: rgba(239, 68, 68, 0.12);  color: #f87171; border: 1px solid rgba(239, 68, 68, 0.3); }
    .chip-silent   { background: rgba(74, 85, 104, 0.15);  color: #6b7280; border: 1px solid rgba(74, 85, 104, 0.3); }

    .dot-healthy  { background: #22c55e; box-shadow: 0 0 4px rgba(34, 197, 94, 0.8); }
    .dot-noisy    { background: #f59e0b; box-shadow: 0 0 4px rgba(245, 158, 11, 0.8); }
    .dot-degraded { background: #ef4444; box-shadow: 0 0 4px rgba(239, 68, 68, 0.8); }
    .dot-silent   { background: #4a5568; }

    .env-pulse-updated {
      font-size: 10px;
      color: #4a5568;
      font-family: 'JetBrains Mono', monospace;
      margin-left: auto;
    }

    /* ── Flow cards grid ─────────────────────────────────────────────────────── */

    .card-group {
      margin-bottom: 16px;
    }

    .card-group-header {
      display: flex;
      align-items: center;
      gap: 8px;
      padding: 8px 12px;
      background: rgba(30, 30, 46, 0.95);
      border-radius: 8px;
      cursor: pointer;
      user-select: none;
      font-weight: 600;
      margin-bottom: 8px;

      &:hover {
        background: rgba(42, 42, 62, 0.95);
      }
    }

    .group-name {
      flex: 1;
    }

    .group-count {
      font-size: 0.8rem;
      background: #7c3aed;
      color: #fff;
      border-radius: 12px;
      padding: 2px 8px;
    }

    .flow-cards-grid {
      display: grid;
      grid-template-columns: repeat(auto-fill, minmax(280px, 1fr));
      gap: 14px;
    }

    .flow-card {
      background: rgba(8, 12, 24, 0.92);
      border-radius: 12px;
      border: 1px solid rgba(36, 48, 80, 0.6);
      display: flex;
      align-items: flex-start;
      gap: 14px;
      padding: 14px 16px;
      transition: border-color 0.2s, box-shadow 0.2s, transform 0.15s;
      cursor: pointer;

      &:hover {
        transform: translateY(-1px);
        box-shadow: 0 6px 28px rgba(0, 0, 0, 0.5);
      }

      &.card-alive    { border-color: rgba(34, 197, 94, 0.25);  box-shadow: 0 0 0 1px rgba(34, 197, 94, 0.08); }
      &.card-healthy  { border-color: rgba(34, 197, 94, 0.25);  box-shadow: 0 0 0 1px rgba(34, 197, 94, 0.08); }
      &.card-noisy    { border-color: rgba(245, 158, 11, 0.28); box-shadow: 0 0 0 1px rgba(245, 158, 11, 0.08); }
      &.card-troubled { border-color: rgba(239, 68, 68, 0.30);  box-shadow: 0 0 0 1px rgba(239, 68, 68, 0.10); }
      &.card-degraded { border-color: rgba(239, 68, 68, 0.30);  box-shadow: 0 0 0 1px rgba(239, 68, 68, 0.10); }
      &.card-silent   { border-color: rgba(74, 85, 104, 0.30);  opacity: 0.75; }
      &.card-unknown  { border-color: rgba(74, 85, 104, 0.25); }

      &.card-expanded {
        box-shadow: 0 8px 32px rgba(0, 0, 0, 0.6);
      }
    }

    .card-stale {
      display: flex;
      align-items: center;
      gap: 6px;
      font-size: 12px;
      color: rgba(255, 255, 255, 0.45);
      padding: 8px 10px;
      margin-bottom: 8px;
      border: 1px dashed rgba(74, 85, 104, 0.5);
      border-radius: 8px;
    }
    .stale-icon { font-size: 12px; }

    .card-chevron {
      font-size: 16px;
      width: 16px;
      height: 16px;
      color: rgba(201, 209, 217, 0.4);
      margin-left: auto;
      flex-shrink: 0;
      transition: color 0.15s;
    }
    .flow-card:hover .card-chevron,
    .flow-card.card-expanded .card-chevron {
      color: rgba(201, 209, 217, 0.8);
    }

    .card-detail {
      margin-top: 10px;
      border-top: 1px solid rgba(36, 48, 80, 0.6);
      padding-top: 10px;
      display: flex;
      flex-direction: column;
      gap: 8px;
      animation: detail-open 0.18s ease;
    }
    @keyframes detail-open {
      from { opacity: 0; transform: translateY(-4px); }
      to   { opacity: 1; transform: translateY(0); }
    }

    .detail-row {
      display: grid;
      grid-template-columns: 110px 1fr;
      grid-template-rows: auto auto;
      gap: 2px 8px;
      align-items: start;
    }
    .detail-label {
      font-size: 9px;
      font-weight: 700;
      text-transform: uppercase;
      letter-spacing: 0.5px;
      color: rgba(148, 163, 184, 0.7);
      font-family: 'JetBrains Mono', monospace;
      grid-row: 1;
      grid-column: 1;
      padding-top: 2px;
    }
    .detail-value {
      font-size: 11px;
      font-weight: 600;
      color: #c9d1d9;
      font-family: 'JetBrains Mono', monospace;
      grid-row: 1;
      grid-column: 2;
    }
    .detail-value--wrap {
      white-space: normal;
      word-break: break-word;
    }
    .detail-hint {
      font-size: 10px;
      color: rgba(148, 163, 184, 0.55);
      line-height: 1.4;
      grid-row: 2;
      grid-column: 1 / -1;
      margin-top: 1px;
    }
    .detail-row--finding {
      grid-template-rows: auto auto auto;
    }

    /* ── Vitality ring ───────────────────────────────────────────────────────── */

    .card-vitality-wrap {
      position: relative;
      flex-shrink: 0;
      width: 44px;
      height: 44px;
    }

    .vitality-ring {
      width: 44px;
      height: 44px;
      transform: rotate(-90deg);
    }

    .ring-bg {
      fill: none;
      stroke: rgba(36, 48, 80, 0.6);
      stroke-width: 4;
    }

    .ring-fill {
      fill: none;
      stroke-width: 4;
      stroke-linecap: round;
      transition: stroke-dasharray 0.6s ease;
    }

    .ring-alive    { stroke: #22c55e; filter: drop-shadow(0 0 3px rgba(34, 197, 94, 0.6)); }
    .ring-healthy  { stroke: #22c55e; filter: drop-shadow(0 0 3px rgba(34, 197, 94, 0.6)); }
    .ring-noisy    { stroke: #f59e0b; filter: drop-shadow(0 0 3px rgba(245, 158, 11, 0.6)); }
    .ring-troubled { stroke: #ef4444; filter: drop-shadow(0 0 3px rgba(239, 68, 68, 0.6)); }
    .ring-degraded { stroke: #ef4444; filter: drop-shadow(0 0 3px rgba(239, 68, 68, 0.6)); }
    .ring-silent   { stroke: #4a5568; }
    .ring-unknown  { stroke: #4a5568; }

    .vitality-score {
      position: absolute;
      inset: 0;
      display: flex;
      align-items: center;
      justify-content: center;
      font-size: 11px;
      font-weight: 700;
      font-family: 'JetBrains Mono', monospace;
      color: #c9d1d9;
    }

    /* ── Card body ───────────────────────────────────────────────────────────── */

    .card-body {
      flex: 1;
      min-width: 0;
      display: flex;
      flex-direction: column;
      gap: 6px;
    }

    .card-top {
      display: flex;
      align-items: center;
      gap: 8px;
      flex-wrap: wrap;
    }

    .card-name {
      font-size: 12px;
      font-weight: 700;
      color: #e8eaf6;
      font-family: 'JetBrains Mono', monospace;
      flex: 1;
      min-width: 0;
      overflow: hidden;
      display: -webkit-box;
      -webkit-line-clamp: 2;
      -webkit-box-orient: vertical;
      white-space: normal;
    }

    .state-badge {
      font-size: 9px;
      font-weight: 700;
      text-transform: uppercase;
      letter-spacing: 0.5px;
      padding: 2px 7px;
      border-radius: 4px;
      flex-shrink: 0;

      &.state-alive    { background: rgba(34, 197, 94, 0.12);  color: #4ade80; border: 1px solid rgba(34, 197, 94, 0.25); }
      &.state-healthy  { background: rgba(34, 197, 94, 0.12);  color: #4ade80; border: 1px solid rgba(34, 197, 94, 0.25); }
      &.state-noisy    { background: rgba(245, 158, 11, 0.12); color: #fbbf24; border: 1px solid rgba(245, 158, 11, 0.25); }
      &.state-troubled { background: rgba(239, 68, 68, 0.12);  color: #f87171; border: 1px solid rgba(239, 68, 68, 0.25); }
      &.state-degraded { background: rgba(239, 68, 68, 0.12);  color: #f87171; border: 1px solid rgba(239, 68, 68, 0.25); }
      &.state-silent   { background: rgba(74, 85, 104, 0.15);  color: #6b7280; border: 1px solid rgba(74, 85, 104, 0.25); }
      &.state-unknown  { background: rgba(74, 85, 104, 0.12);  color: #6b7280; border: 1px solid rgba(74, 85, 104, 0.20); }
    }

    /* ── Trend direction row (replaces dot sparkline for log-source cards) ───── */

    .trend-info {
      display: flex;
      align-items: center;
      gap: 8px;
      font-size: 12px;
      padding: 8px 10px;
      margin-bottom: 8px;
      background: rgba(255, 255, 255, 0.03);
      border: 1px solid rgba(255, 255, 255, 0.08);
      border-radius: 8px;
    }

    .trend-arrow { font-size: 14px; font-weight: 700; }
    .trend-word  { font-weight: 600; }
    .trend-count { color: rgba(255, 255, 255, 0.55); }

    .trend-improving { color: rgba(34, 197, 94, 0.85); }
    .trend-worsening { color: rgba(239, 68, 68, 0.85); }
    .trend-stable    { color: rgba(255, 255, 255, 0.55); }

    /* ── Trend sparkline dots (flow-execution table — kept for backward compat) */

    .trend-bar {
      display: flex;
      align-items: center;
      gap: 3px;
      height: 14px;
      cursor: help;
    }

    .trend-dot {
      width: 8px;
      height: 8px;
      border-radius: 2px;
      flex-shrink: 0;
      transition: transform 0.15s;

      &:hover { transform: scaleY(1.4); }

      &.tdot-ok      { background: rgba(34, 197, 94, 0.7); }
      &.tdot-anomaly { background: rgba(245, 158, 11, 0.8); }
      &.tdot-error   { background: rgba(239, 68, 68, 0.8); }
      &.tdot-no_logs { background: rgba(74, 85, 104, 0.5); }
      &.tdot-pending { background: rgba(96, 165, 250, 0.5); animation: pulse 1.2s ease-in-out infinite; }
    }

    /* ── Card context sub-label ──────────────────────────────────────────────── */

    .card-context {
      font-size: 9px;
      color: #4a5568;
      font-family: 'JetBrains Mono', monospace;
      text-transform: uppercase;
      letter-spacing: 0.5px;
      margin-top: -2px;
    }

    /* ── State reason hint ───────────────────────────────────────────────────── */

    .card-state-reason {
      font-size: 10px;
      color: #9ca3af;
      line-height: 1.3;
      margin-top: 2px;
      white-space: nowrap;
      overflow: hidden;
      text-overflow: ellipsis;
      max-width: 100%;
      cursor: default;
    }

    /* ── State dictionary / legend ───────────────────────────────────────────── */

    .state-dict-panel {
      margin-bottom: 10px;
    }

    .state-dict-toggle {
      font-size: 11px;
      color: #6b7280;
      cursor: pointer;
      user-select: none;
      letter-spacing: 0.04em;
      list-style: none;
    }

    .state-dict-toggle:hover {
      color: #9ca3af;
    }

    .state-dictionary {
      display: flex;
      flex-direction: column;
      gap: 6px;
      padding: 10px 0 4px 0;
    }

    .state-dict-row {
      display: flex;
      align-items: center;
      gap: 10px;
      font-size: 11px;
      color: #9ca3af;
    }

    .state-dict-row .state-badge {
      flex-shrink: 0;
      min-width: 100px;
    }

    /* ── Legend toggle button ────────────────────────────────────────────────── */

    .legend-toggle {
      display: inline-flex;
      align-items: center;
      gap: 4px;
      padding: 3px 10px;
      font-size: 11px;
      font-weight: 600;
      font-family: 'JetBrains Mono', monospace;
      letter-spacing: 0.04em;
      color: #6b7280;
      background: rgba(255, 255, 255, 0.04);
      border: 1px solid rgba(255, 255, 255, 0.08);
      border-radius: 20px;
      cursor: pointer;
      transition: color 0.15s, border-color 0.15s, background 0.15s;
      line-height: 1;

      mat-icon {
        font-size: 14px;
        height: 14px;
        width: 14px;
      }

      &:hover {
        color: #9ca3af;
        border-color: rgba(255, 255, 255, 0.15);
        background: rgba(255, 255, 255, 0.07);
      }

      &[aria-expanded="true"] {
        color: #34d399;
        border-color: rgba(52, 211, 153, 0.35);
        background: rgba(52, 211, 153, 0.06);
      }
    }

    /* ── Legend panel ─────────────────────────────────────────────────────────── */

    .legend-panel {
      background: rgba(12, 18, 32, 0.90);
      border: 1px solid rgba(255, 255, 255, 0.07);
      border-radius: 10px;
      padding: 14px 16px;
      margin-bottom: 12px;
      animation: legend-slide-in 0.15s ease;
    }

    @keyframes legend-slide-in {
      from { opacity: 0; transform: translateY(-6px); }
      to   { opacity: 1; transform: translateY(0); }
    }

    .legend-panel-grid {
      display: grid;
      grid-template-columns: repeat(auto-fill, minmax(340px, 1fr));
      gap: 8px 20px;
    }

    .legend-entry {
      display: flex;
      align-items: center;
      gap: 10px;
      font-size: 11px;
      color: #9ca3af;
      min-height: 28px;
    }

    .legend-swatch {
      display: inline-flex;
      align-items: center;
      gap: 3px;
      flex-shrink: 0;
      min-width: 80px;
      justify-content: flex-start;
    }

    .swatch-mono {
      font-family: 'JetBrains Mono', monospace;
      font-size: 11px;
      color: #6b7280;
    }

    .legend-text {
      line-height: 1.4;

      strong {
        color: #d1d5db;
      }
    }

    /* Vitality ring mini swatch */
    .swatch-vitality {
      position: relative;
      width: 28px;
      height: 28px;
    }

    .swatch-ring {
      width: 28px;
      height: 28px;
      transform: rotate(-90deg);
    }

    .swatch-ring-bg {
      fill: none;
      stroke: rgba(255, 255, 255, 0.07);
      stroke-width: 3;
    }

    .swatch-ring-fill {
      fill: none;
      stroke: #34d399;
      stroke-width: 3;
      stroke-linecap: round;
    }

    .swatch-ring-score {
      position: absolute;
      inset: 0;
      display: flex;
      align-items: center;
      justify-content: center;
      font-size: 7px;
      font-weight: 700;
      font-family: 'JetBrains Mono', monospace;
      color: #d1d5db;
    }

    /* ── Error-count badge ───────────────────────────────────────────────────── */

    .err-badge {
      display: inline-flex;
      align-items: center;
      gap: 3px;
      font-size: 10px;
      font-weight: 700;
      font-family: 'JetBrains Mono', monospace;
      padding: 2px 8px;
      border-radius: 20px;
      flex-shrink: 0;
      cursor: help;
      transition: opacity 0.15s;
      letter-spacing: 0.3px;

      &:hover { opacity: 0.85; }

      .err-icon {
        font-size: 9px;
        opacity: 0.8;
      }

      /* No errors — green pill */
      &.err-none {
        background: rgba(34, 197, 94, 0.12);
        color: #4ade80;
        border: 1px solid rgba(34, 197, 94, 0.30);
        box-shadow: 0 0 6px rgba(34, 197, 94, 0.12);
      }

      /* 1–10 errors — yellow */
      &.err-low {
        background: rgba(234, 179, 8, 0.12);
        color: #fde047;
        border: 1px solid rgba(234, 179, 8, 0.30);
      }

      /* 11–50 errors — amber/orange */
      &.err-medium {
        background: rgba(249, 115, 22, 0.14);
        color: #fb923c;
        border: 1px solid rgba(249, 115, 22, 0.32);
        box-shadow: 0 0 6px rgba(249, 115, 22, 0.10);
      }

      /* 51–200 errors — red */
      &.err-high {
        background: rgba(239, 68, 68, 0.14);
        color: #f87171;
        border: 1px solid rgba(239, 68, 68, 0.32);
        box-shadow: 0 0 8px rgba(239, 68, 68, 0.15);
        animation: err-pulse 2.5s ease-in-out infinite;
      }

      /* 201+ errors — bright red, pulsing */
      &.err-critical {
        background: rgba(220, 38, 38, 0.20);
        color: #fca5a5;
        border: 1px solid rgba(220, 38, 38, 0.45);
        box-shadow: 0 0 10px rgba(220, 38, 38, 0.25);
        animation: err-pulse 1.5s ease-in-out infinite;
      }
    }

    @keyframes err-pulse {
      0%, 100% { box-shadow: 0 0 6px rgba(239, 68, 68, 0.15); }
      50%       { box-shadow: 0 0 14px rgba(239, 68, 68, 0.40); }
    }

    /* ── Stats row ───────────────────────────────────────────────────────────── */

    .card-stats {
      display: flex;
      align-items: center;
      gap: 10px;
      flex-wrap: wrap;
    }

    .stat-item {
      font-size: 10px;
      font-weight: 600;
      color: #4a5568;
      font-family: 'JetBrains Mono', monospace;
      display: flex;
      align-items: center;
      gap: 3px;
      cursor: help;

      .stat-icon {
        font-size: 9px;
        opacity: 0.6;
      }
    }

    .sev-badge {
      padding: 1px 5px;
      border-radius: 3px;
      font-size: 9px;
      font-weight: 700;
      text-transform: uppercase;

      &.sev-critical { background: rgba(239, 68, 68, 0.15);  color: #f87171; }
      &.sev-high     { background: rgba(249, 115, 22, 0.12); color: #fb923c; }
      &.sev-medium   { background: rgba(245, 158, 11, 0.12); color: #fbbf24; }
      &.sev-low      { background: rgba(74, 222, 128, 0.10); color: #4ade80; }
    }

    /* ── Card summary ────────────────────────────────────────────────────────── */

    .card-summary {
      font-size: 10px;
      color: #6b7280;
      line-height: 1.4;
      font-family: 'JetBrains Mono', monospace;
      word-break: break-word;
    }

    .found-by-badge {
      display: inline-flex;
      align-items: center;
      margin-left: 6px;
      font-size: 9px;
      font-weight: 700;
      text-transform: uppercase;
      letter-spacing: 0.5px;
      border-radius: 10px;
      padding: 1px 6px;
      color: #818cf8;
      background: rgba(99, 102, 241, 0.12);
      border: 1px solid rgba(99, 102, 241, 0.35);
      cursor: pointer;
      white-space: nowrap;
      vertical-align: middle;
      font-family: inherit;
    }

    .found-by-badge:hover {
      background: rgba(99, 102, 241, 0.22);
    }

    /* ── Pattern classification box ─────────────────────────────────────────── */

    .classify-box {
      border-radius: 8px;
      padding: 6px 10px;
      font-size: 11px;
      margin-bottom: 6px;
      border: 1px dashed;
      display: flex;
      align-items: baseline;
      gap: 5px;
      flex-wrap: wrap;
      line-height: 1.4;
    }

    .classify-known {
      background: rgba(34, 197, 94, 0.07);
      border-color: #2f8f56;
      color: #a7f3d0;
    }

    .classify-novel {
      background: rgba(239, 68, 68, 0.07);
      border-color: #b91c1c;
      color: #fecaca;
    }

    .classify-k {
      font-weight: 600;
      white-space: nowrap;
    }

    .classify-pattern {
      font-family: ui-monospace, 'JetBrains Mono', Consolas, monospace;
      font-size: 10px;
      background: rgba(255, 255, 255, 0.06);
      padding: 1px 6px;
      border-radius: 4px;
      word-break: break-all;
    }

    .classify-n {
      color: rgba(255, 255, 255, 0.45);
      white-space: nowrap;
    }

    /* ── Card footer ─────────────────────────────────────────────────────────── */

    .card-footer {
      display: flex;
      align-items: center;
      justify-content: space-between;
      margin-top: 2px;
    }

    .card-age {
      font-size: 9px;
      color: #4a5568;
      font-family: 'JetBrains Mono', monospace;
      cursor: help;
    }

    .card-type-badge {
      font-size: 8px;
      font-weight: 700;
      text-transform: uppercase;
      letter-spacing: 0.5px;
      color: #4a5568;
      background: rgba(36, 48, 80, 0.5);
      border: 1px solid rgba(36, 48, 80, 0.7);
      border-radius: 3px;
      padding: 1px 5px;
    }

    /* ── LLM Analyze button on each card ─────────────────────────────────────── */

    .card-llm-btn {
      display: flex;
      align-items: center;
      gap: 5px;
      margin-top: 8px;
      width: 100%;
      padding: 5px 10px;
      background: rgba(124, 58, 237, 0.08);
      border: 1px solid rgba(124, 58, 237, 0.25);
      border-radius: 5px;
      color: #a78bfa;
      font-size: 11px;
      font-weight: 600;
      font-family: 'JetBrains Mono', 'Fira Code', monospace;
      letter-spacing: 0.3px;
      cursor: pointer;
      transition: background 0.15s, border-color 0.15s, color 0.15s, box-shadow 0.15s;
      text-transform: uppercase;

      mat-icon {
        font-size: 14px;
        height: 14px;
        width: 14px;
        flex-shrink: 0;
      }

      span {
        flex: 1;
        text-align: left;
      }

      .card-llm-btn-ext {
        font-size: 11px;
        height: 11px;
        width: 11px;
        opacity: 0.5;
      }

      &:hover:not(:disabled) {
        background: rgba(124, 58, 237, 0.18);
        border-color: rgba(167, 139, 250, 0.5);
        color: #c4b5fd;
        box-shadow: 0 0 8px rgba(124, 58, 237, 0.2);
      }

      &:disabled, &.card-llm-loading {
        opacity: 0.6;
        cursor: not-allowed;
        color: #6b7280;
        border-color: rgba(74, 85, 104, 0.3);
        background: rgba(74, 85, 104, 0.05);
      }
    }

    /* ── Live Logs button on each card ─────────────────────────────────────── */

    .card-llm-error {
      margin-top: 6px;
      padding: 6px 8px;
      font-size: 11px;
      line-height: 1.4;
      color: #fca5a5;
      background: rgba(239, 68, 68, 0.1);
      border: 1px solid rgba(239, 68, 68, 0.2);
      border-radius: 5px;
    }

    .card-live-logs-btn {
      display: flex;
      align-items: center;
      gap: 5px;
      margin-top: 6px;
      width: 100%;
      padding: 5px 10px;
      background: rgba(103, 232, 249, 0.06);
      border: 1px solid rgba(103, 232, 249, 0.22);
      border-radius: 5px;
      color: #67e8f9;
      font-size: 11px;
      font-weight: 600;
      font-family: 'JetBrains Mono', 'Fira Code', monospace;
      letter-spacing: 0.3px;
      cursor: pointer;
      transition: background 0.15s, border-color 0.15s, color 0.15s, box-shadow 0.15s;
      text-transform: uppercase;

      mat-icon {
        font-size: 14px;
        height: 14px;
        width: 14px;
        flex-shrink: 0;
      }

      span {
        flex: 1;
        text-align: left;
      }

      &:hover {
        background: rgba(103, 232, 249, 0.14);
        border-color: rgba(103, 232, 249, 0.5);
        color: #a5f3fc;
        box-shadow: 0 0 8px rgba(103, 232, 249, 0.18);
      }
    }

    @media (max-width: 1200px) {
      .monitoring-panels {
        grid-template-columns: repeat(2, 1fr);
      }
    }

    @media (max-width: 700px) {
      .monitoring-panels {
        grid-template-columns: 1fr;
      }
      .orbit-logo {
        font-size: 48px;
        letter-spacing: 10px;
      }
      .flow-cards-grid {
        grid-template-columns: 1fr;
      }
      .tab-content {
        padding: 12px;
      }
      .home-tab-group ::ng-deep .mat-mdc-tab .mdc-tab__text-label {
        font-size: 10px;
        letter-spacing: 0;
      }
    }

    /* ── Pulse filter bar ────────────────────────────────────────────────────── */

    .pulse-filter-bar {
      display: flex;
      align-items: center;
      gap: 8px;
      padding: 8px 16px;
      background: rgba(8, 12, 24, 0.6);
      border-bottom: 1px solid rgba(36, 48, 80, 0.5);
    }

    .pulse-filter-icon {
      color: #4a5568;
      font-size: 16px;
      line-height: 1;
      flex-shrink: 0;
      user-select: none;
    }

    .pulse-filter-input {
      flex: 1;
      background: transparent;
      border: none;
      outline: none;
      color: #c9d1d9;
      font-family: 'JetBrains Mono', 'Fira Code', monospace;
      font-size: 13px;
      caret-color: #e8a83a;

      &::placeholder {
        color: #4a5568;
      }
    }

    .pulse-filter-clear {
      background: none;
      border: none;
      color: #4a5568;
      cursor: pointer;
      font-size: 12px;
      padding: 2px 6px;
      border-radius: 4px;
      line-height: 1;
      transition: color 0.15s, background 0.15s;
      flex-shrink: 0;

      &:hover {
        color: #e8a83a;
        background: rgba(232, 168, 58, 0.1);
      }
    }

    /* ── State filter chips ──────────────────────────────────────────────────── */

    .pulse-state-filter {
      display: flex;
      align-items: center;
      gap: 5px;
      flex-shrink: 0;
      margin-left: 4px;
      padding-left: 10px;
      border-left: 1px solid rgba(36, 48, 80, 0.6);
    }

    .pulse-state-chip {
      font-size: 9px;
      font-weight: 700;
      text-transform: uppercase;
      letter-spacing: 0.5px;
      padding: 3px 8px;
      border-radius: 4px;
      border: 1px solid transparent;
      cursor: pointer;
      transition: opacity 0.15s, background 0.15s, border-color 0.15s, box-shadow 0.15s;
      font-family: 'JetBrains Mono', monospace;
      opacity: 0.4;
      background: transparent;

      &.psc-active { opacity: 1; }

      /* Per-state colours */
      &.psc-troubled {
        color: #f87171;
        border-color: rgba(239, 68, 68, 0.35);
        &.psc-active {
          background: rgba(239, 68, 68, 0.12);
          box-shadow: 0 0 6px rgba(239, 68, 68, 0.20);
        }
      }
      &.psc-noisy {
        color: #fbbf24;
        border-color: rgba(245, 158, 11, 0.35);
        &.psc-active {
          background: rgba(245, 158, 11, 0.12);
          box-shadow: 0 0 6px rgba(245, 158, 11, 0.20);
        }
      }
      &.psc-alive {
        color: #4ade80;
        border-color: rgba(34, 197, 94, 0.35);
        &.psc-active {
          background: rgba(34, 197, 94, 0.10);
          box-shadow: 0 0 6px rgba(34, 197, 94, 0.15);
        }
      }
      &.psc-silent {
        color: #6b7280;
        border-color: rgba(74, 85, 104, 0.35);
        &.psc-active {
          background: rgba(74, 85, 104, 0.15);
        }
      }
      &.psc-unknown {
        color: #6b7280;
        border-color: rgba(74, 85, 104, 0.25);
        &.psc-active {
          background: rgba(74, 85, 104, 0.10);
        }
      }

      &:hover { opacity: 0.85; }
    }

    .view-toggle{display:flex;align-items:center;gap:2px;flex-shrink:0;margin-left:4px;padding-left:10px;border-left:1px solid rgba(36,48,80,0.6)}.view-toggle-btn{display:flex;align-items:center;justify-content:center;background:none;border:1px solid transparent;border-radius:5px;color:#4a5568;cursor:pointer;padding:3px 5px;transition:color .15s,background .15s,border-color .15s;line-height:1;mat-icon{font-size:16px;width:16px;height:16px}&:hover{color:#c9d1d9;background:rgba(201,209,217,.08)}&.vtb-active{color:#e8a83a;border-color:rgba(232,168,58,.35);background:rgba(232,168,58,.08)}}.cards-table-wrap{overflow-x:auto;padding:12px 16px}.cards-table{width:100%;border-collapse:collapse;font-family:'JetBrains Mono','Fira Code',monospace;font-size:12px;color:#c9d1d9;thead{position:sticky;top:0;z-index:2;th{background:rgba(8,12,24,.92);color:#4a5568;font-size:10px;font-weight:700;text-transform:uppercase;letter-spacing:.6px;padding:7px 10px;border-bottom:1px solid rgba(36,48,80,.6);white-space:nowrap;text-align:left}}tbody tr{border-bottom:1px solid rgba(36,48,80,.3);transition:background .12s;&:hover{background:rgba(255,255,255,.03)}&.row-alive{border-left:2px solid rgba(34,197,94,.45)}&.row-noisy{border-left:2px solid rgba(245,158,11,.45)}&.row-troubled{border-left:2px solid rgba(239,68,68,.45)}&.row-silent{border-left:2px solid rgba(74,85,104,.45)}&.row-unknown{border-left:2px solid rgba(74,85,104,.25)}td{padding:7px 10px;vertical-align:middle}}.col-name{font-weight:600;max-width:180px}.col-num{text-align:right;color:#718096}.col-finding{max-width:260px;overflow:hidden;text-overflow:ellipsis;white-space:nowrap;color:#718096}.col-age,.col-flow{white-space:nowrap}.col-age{color:#4a5568}}@media(max-width:700px){.cards-table thead th:nth-child(n+4),.cards-table tbody td:nth-child(n+4){display:none}}
  `]
})
export class HomeComponent implements OnInit, OnDestroy {
  status: AppStatus | null = null;
  loading = true;
  error: string | null = null;

  /** Model currently being switched to (null = no switch in progress). */
  switchingTo: string | null = null;
  switchError: string | null = null;

  /** Model currently being set as primary (null = no operation in progress). */
  settingPrimaryTo: string | null = null;
  primaryError: string | null = null;

  lokiEntries: MonitoringEntry[] = [];
  prometheusEntries: MonitoringEntry[] = [];
  tempoEntries: MonitoringEntry[] = [];
  orbitAgentEntries: MonitoringEntry[] = [];
  opensearchEntries: MonitoringEntry[] = [];

  lokiConnected = false;
  prometheusConnected = false;
  tempoConnected = false;
  orbitAgentConnected = false;
  opensearchConnected = false;

  /** All severity levels available for the Loki filter. */
  readonly lokiAllLevels: MonitoringLevel[] = LOKI_ALL_LEVELS;

  /** Currently selected (visible) severity levels for the Loki panel. */
  lokiSelectedLevels = new Set<MonitoringLevel>(LOKI_ALL_LEVELS);

  /** Loki entries filtered by the selected severity levels. */
  get filteredLokiEntries(): MonitoringEntry[] {
    if (this.lokiSelectedLevels.size === LOKI_ALL_LEVELS.length) return this.lokiEntries;
    return this.lokiEntries.filter(e => this.lokiSelectedLevels.has(e.level));
  }

  toggleLokiLevel(level: MonitoringLevel): void {
    if (this.lokiSelectedLevels.has(level)) {
      if (this.lokiSelectedLevels.size === 1) return; // keep at least one
      this.lokiSelectedLevels.delete(level);
    } else {
      this.lokiSelectedLevels.add(level);
    }
    this.cdr.markForCheck();
  }

  /** Environment health summary – polled every 30 s. */
  envSummary: EnvironmentSummary | null = null;

  /** Case-insensitive name filter for the Environment Pulse cards. */
  nameFilter = '';

  /** Controls visibility of the card symbols legend panel. */
  legendOpen = false;

  /** Current view mode for the Environment Pulse section. */
  viewMode: 'cards' | 'table' = 'cards';

  /** All possible states shown as filter chips (in display order). */
  readonly allStates: LogSourceCard['state'][] = ['TROUBLED', 'NOISY', 'ALIVE', 'SILENT', 'UNKNOWN'];

  /** State priority for sorting (lower = shown first). */
  private readonly statePriority: Record<string, number> = {
    TROUBLED: 0,
    NOISY:    1,
    ALIVE:    2,
    SILENT:   3,
    UNKNOWN:  4,
  };

  /** Currently active state filters – all shown when the set contains all states. */
  stateFilter = new Set<LogSourceCard['state']>(this.allStates);

  /** Toggle a state in/out of the filter; keeps at least one active. */
  toggleStateFilter(state: LogSourceCard['state']): void {
    if (this.stateFilter.has(state)) {
      if (this.stateFilter.size === 1) return; // keep at least one
      this.stateFilter.delete(state);
    } else {
      this.stateFilter.add(state);
    }
    this.cdr.markForCheck();
  }

  /** Returns sources filtered by nameFilter + stateFilter, sorted by state priority. */
  get filteredSources(): LogSourceCard[] {
    if (!this.envSummary) return [];
    const q = this.nameFilter.trim().toLowerCase();
    let sources = this.envSummary.sources;
    if (q) {
      sources = sources.filter(s => s.sourceName.toLowerCase().includes(q));
    }
    if (this.stateFilter.size < this.allStates.length) {
      sources = sources.filter(s => this.stateFilter.has(s.state));
    }
    return [...sources].sort((a, b) =>
      (this.statePriority[a.state] ?? 99) - (this.statePriority[b.state] ?? 99)
    );
  }

  collapsedGroups = new Set<string>();
  expandedCards = new Set<string>();

  toggleGroup(key: string): void {
    if (this.collapsedGroups.has(key)) {
      this.collapsedGroups.delete(key);
    } else {
      this.collapsedGroups.add(key);
    }
  }

  toggleCard(sourceName: string): void {
    if (this.expandedCards.has(sourceName)) {
      this.expandedCards.delete(sourceName);
    } else {
      this.expandedCards.add(sourceName);
    }
    this.cdr.markForCheck();
  }

  get groupedSources(): { key: string; cards: LogSourceCard[] }[] {
    const map = new Map<string, LogSourceCard[]>();
    for (const c of this.filteredSources) {
      const flows = c.contributingFlows?.length ? c.contributingFlows : ['(no agent)'];
      for (const f of flows) {
        const bucket = map.get(f) ?? [];
        bucket.push(c);
        map.set(f, bucket);
      }
    }
    return [...map.entries()]
      .sort(([a], [b]) => {
        if (a === '(no agent)') return 1;
        if (b === '(no agent)') return -1;
        return a.localeCompare(b);
      })
      .map(([key, cards]) => ({ key, cards }));
  }

  private readonly subs: Subscription[] = [];

  /** Set of card sourceNames currently being fetched for LLM analysis. */
  analyzingCards = new Set<string>();
  /** Inline per-card LLM Analyze error (403 permission message), keyed by card sourceName. */
  analyzeErrors = new Map<string, string>();

  /** All exclusion rules gathered across every configured flow. */
  exclusionRows: ExclusionRow[] = [];
  exclusionsLoading = false;

  // ── Agent Flow Stats ───────────────────────────────────────────────────────

  flowStats: FlowStat[] = [];

  /** Active sort column key for the Agent Flow Stats table. */
  flowSortKey = 'totalExecutions';

  /** Sort direction: -1 = descending, 1 = ascending. */
  flowSortDir: 1 | -1 = -1;

  /** Which flow row is currently expanded in the detail panel (null = none). */
  expandedFlow: string | null = null;

  /** Last-fetched executions for the expanded flow (up to 5, most recent first). */
  flowDetailExecutions: HomeFlowExecution[] = [];

  /** True while fetching execution detail for a flow row. */
  flowDetailLoading = false;

  /** Rolling chart history for flow Loki entries/min — same capacity as LLM chart. */
  flowChartHistory: FlowChartPoint[] = [];

  /** Flows hidden from the chart via legend click-to-toggle. Always a new reference on mutation so OnPush picks up changes. */
  hiddenFlows: Set<string> = new Set();

  /** Hover state for the flow chart SVG tooltip. */
  hoverFlow: string | null = null;
  tooltipX = 0;
  tooltipY = 0;

  /** Chart display mode: line chart or bar chart. */
  flowChartMode: 'lines' | 'bars' = 'lines';

  /** Colour palette shared with the LLM chart (cycles by flow index). */
  // MODEL_COLORS reused for flows too.

  // ── LLM Request Rate Chart ──────────────────────────────────────────────────

  /** Rolling history of status poll snapshots — max 60 points (10 min @ 10-s interval). */
  readonly CHART_MAX_POINTS = 60;
  chartHistory: LlmChartPoint[] = [];

  /** Palette for individual model lines. Cycles if there are more models than colours. */
  readonly MODEL_COLORS = [
    '#63b3ed', // blue
    '#f6ad55', // amber
    '#68d391', // green
    '#fc8181', // red
    '#b794f4', // purple
    '#76e4f7', // cyan
    '#fbb6ce', // pink
    '#faf089', // yellow
  ];

  /**
   * Specific palette for flows/agents — each color distinct, alternating vivid/pastel,
   * evenly distributed by hue. Covers 18 agents; cycles if exceeded
   * (extend palette if agent count grows).
   */
  readonly FLOW_COLORS = [
    '#dd2c2c', //  0 red              (živá)
    '#dfc6b9', //  1 brick-orange     (pastel)
    '#dda22c', //  2 orange             (živá)
    '#dfdfb9', //  3 žlto-zelená          (pastel)
    '#a2dd2c', //  4 limetková            (živá)
    '#c6dfb9', //  5 mätová               (pastel)
    '#2cdd2c', //  6 zelená               (živá)
    '#b9dfc6', //  7 morská zelená        (pastel)
    '#2cdda2', //  8 tyrkysová            (živá)
    '#b9dfdf', //  9 svetlo azúrová       (pastel)
    '#2ca2dd', // 10 modrá                (živá)
    '#b9c6df', // 11 modro-fialová        (pastel)
    '#2c2cdd', // 12 tmavo modrá          (živá)
    '#c6b9df', // 13 levanduľová          (pastel)
    '#a22cdd', // 14 fialová              (živá)
    '#dfb9df', // 15 ružovo-fialová       (pastel)
    '#dd2ca2', // 16 ružová               (živá)
    '#dfb9c6', // 17 lososová             (pastel)
  ];

  /** Chart SVG viewport dimensions. */
  readonly CHART_W = 520;
  readonly CHART_H = 120;
  readonly CHART_PAD_LEFT  = 36;
  readonly CHART_PAD_RIGHT = 12;
  readonly CHART_PAD_TOP   = 10;
  readonly CHART_PAD_BOTTOM = 22;

  /** Colour assigned to the total/aggregate line. */
  readonly TOTAL_COLOR = '#e8a83a';

  constructor(
    private readonly http: HttpClient,
    private readonly monitoringService: MonitoringService,
    private readonly llmService: LlmWebSocketService,
    private readonly llmTaskService: LlmTaskService,
    private readonly agentSvc: AgentManagementService,
    readonly router: Router,
    private readonly cdr: ChangeDetectorRef,
    private readonly authFetch: AuthFetchService,
  ) {}

  ngOnInit(): void {
    this.startStatusPolling();
    this.connectSource('LOKI');
    this.connectSource('PROMETHEUS');
    this.connectSource('TEMPO');
    this.connectSource('ORBIT_AGENT');
    this.connectSource('OPENSEARCH');
    this.startEnvSummaryPolling();
    this.startExclusionsPolling();
    this.startFlowStatsPolling();
  }

  ngOnDestroy(): void {
    this.subs.forEach(s => s.unsubscribe());
    this.monitoringService.disconnectAll();
  }

  loadStatus(): void {
    this.loading = true;
    this.error = null;

    this.http.get<GenericApiResponse>('/api/status').subscribe({
      next: (response) => {
        const data = response.data ?? (response as unknown as AppStatus);
        this.status = data;
        this.loading = false;
        // Sync active model into the LLM service
        if (data.llm?.activeModel) {
          this.llmService.setActiveModelLocal(data.llm.activeModel);
        }
        this.cdr.markForCheck();
      },
      error: (err) => {
        this.error = 'Could not connect to backend. Make sure the server is running.';
        this.loading = false;
        this.cdr.markForCheck();
        console.error('Status check failed', err);
      }
    });
  }

  /**
   * Poll /api/status every 10 seconds, update status AND append a chart data point.
   * Replaces the one-shot loadStatus() call from ngOnInit.
   */
  private startStatusPolling(): void {
    this.loading = true;
    const sub = interval(10_000).pipe(
      startWith(0),
      switchMap(() => this.http.get<GenericApiResponse>('/api/status'))
    ).subscribe({
      next: (response) => {
        const data = response.data ?? (response as unknown as AppStatus);
        this.status = data;
        this.loading = false;
        if (data.llm?.activeModel) {
          this.llmService.setActiveModelLocal(data.llm.activeModel);
        }
        // ── Feed the chart ──
        this.recordChartPoint(data);
        this.cdr.markForCheck();
      },
      error: (err) => {
        this.error = 'Could not connect to backend. Make sure the server is running.';
        this.loading = false;
        this.cdr.markForCheck();
        console.error('Status check failed', err);
      }
    });
    this.subs.push(sub);
  }

  /** Append a new data point to chartHistory, capped at CHART_MAX_POINTS. */
  private recordChartPoint(data: AppStatus): void {
    if (!data.llm?.models) return;
    const byModel: Record<string, number> = {};
    for (const m of data.llm.models) {
      byModel[m.name] = m.stats?.callsPerMinute ?? 0;
    }
    const total = data.llm.aggregateStats?.callsPerMinute ?? 0;
    const point: LlmChartPoint = { ts: Date.now(), byModel, total };
    this.chartHistory = [...this.chartHistory, point].slice(-this.CHART_MAX_POINTS);
  }

  // ── Chart helper methods ───────────────────────────────────────────────────

  /**
   * Compute SVG polyline points string for a given series of Y values.
   * X is evenly spaced across the plot area; Y is scaled to [0, maxY].
   */
  chartPolyline(values: number[], maxY: number): string {
    if (values.length < 2) return '';
    const plotW = this.CHART_W - this.CHART_PAD_LEFT - this.CHART_PAD_RIGHT;
    const plotH = this.CHART_H - this.CHART_PAD_TOP  - this.CHART_PAD_BOTTOM;
    const step  = plotW / (this.CHART_MAX_POINTS - 1);
    // Pad values on the left so they always anchor to the right edge
    const padded = new Array(this.CHART_MAX_POINTS - values.length).fill(null).concat(values);
    const safeMax = maxY > 0 ? maxY : 1;
    return padded
      .map((v, i) => {
        if (v === null) return null;
        const x = this.CHART_PAD_LEFT + i * step;
        const y = this.CHART_PAD_TOP  + plotH - (v / safeMax) * plotH;
        return `${x.toFixed(1)},${y.toFixed(1)}`;
      })
      .filter(Boolean)
      .join(' ');
  }

  /** Extract the calls/min series for a specific model from chartHistory. */
  chartModelSeries(modelName: string): number[] {
    return this.chartHistory.map(p => p.byModel[modelName] ?? 0);
  }

  /** Extract the aggregate total calls/min series from chartHistory. */
  chartTotalSeries(): number[] {
    return this.chartHistory.map(p => p.total);
  }

  /**
   * Compute the Y-axis ceiling: the rounded-up maximum across all series,
   * with a minimum of 1 so the axis is always visible.
   */
  chartMaxY(): number {
    let max = 1;
    for (const p of this.chartHistory) {
      max = Math.max(max, p.total, ...Object.values(p.byModel));
    }
    // Round up to a nice number
    if (max <= 5)   return 5;
    if (max <= 10)  return 10;
    if (max <= 20)  return 20;
    if (max <= 50)  return 50;
    return Math.ceil(max / 10) * 10;
  }

  /** Return the colour for a model by its index in the current model list. */
  modelColor(modelName: string): string {
    if (!this.status?.llm?.models) return this.MODEL_COLORS[0];
    const idx = this.status.llm.models.findIndex(m => m.name === modelName);
    return this.MODEL_COLORS[idx >= 0 ? idx % this.MODEL_COLORS.length : 0];
  }

  /**
   * Format a single X-axis time label given the slot's position relative to now.
   *
   * @param dataIdx  Index into chartHistory for this slot (-1 when no data yet).
   * @param slotsFromRight  Distance in slots from the rightmost (newest) slot.
   * @param nowTs  Current timestamp in ms (passed in so the caller fixes the clock).
   */
  private chartXLabelText(dataIdx: number, slotsFromRight: number, nowTs: number): string {
    if (dataIdx < 0) {
      // Slot precedes available data — show a relative minute estimate
      const minsAgo = Math.round(slotsFromRight * 10 / 60);
      return minsAgo === 0 ? 'now' : `−${minsAgo}m`;
    }

    const ts      = this.chartHistory[dataIdx].ts;
    const diffSec = Math.round((nowTs - ts) / 1000);

    if (diffSec < 60) {
      return diffSec === 0 ? 'now' : `−${diffSec}s`;
    }
    return `−${Math.round(diffSec / 60)}m`;
  }

  /**
   * Compute X-axis time label positions.
   * Returns up to 5 evenly spaced labels showing "−Nm" (minutes ago).
   */
  chartXLabels(): Array<{ x: number; label: string }> {
    const count = this.chartHistory.length;
    if (count < 2) return [];
    const plotW = this.CHART_W - this.CHART_PAD_LEFT - this.CHART_PAD_RIGHT;
    const step  = plotW / (this.CHART_MAX_POINTS - 1);
    // We show 5 labels spread evenly
    const labelCount = 5;
    const labels: Array<{ x: number; label: string }> = [];
    const nowTs = Date.now();
    for (let i = 0; i < labelCount; i++) {
      // Map label position across the FULL virtual window (CHART_MAX_POINTS slots)
      const slotIdx = Math.round(i * (this.CHART_MAX_POINTS - 1) / (labelCount - 1));
      // How many slots from the right does this sit?
      const slotsFromRight = (this.CHART_MAX_POINTS - 1) - slotIdx;
      // Convert slots to data points from the right
      const dataIdx = count - 1 - slotsFromRight;
      labels.push({
        x: this.CHART_PAD_LEFT + slotIdx * step,
        label: this.chartXLabelText(dataIdx, slotsFromRight, nowTs),
      });
    }
    return labels;
  }

  /**
   * X-axis labels for the flow chart — uses flowChartHistory timestamps
   * and formats them as HH:mm (real wall-clock time, not relative minutes).
   * For slots that precede available data the time is estimated backwards
   * from the oldest known point using the 10-second polling interval.
   */
  flowChartXLabels(): Array<{ x: number; label: string }> {
    const count = this.flowChartHistory.length;
    if (count < 2) return [];
    const plotW   = this.CHART_W - this.CHART_PAD_LEFT - this.CHART_PAD_RIGHT;
    const step    = plotW / (this.CHART_MAX_POINTS - 1);
    const labelCount = 5;
    const labels: Array<{ x: number; label: string }> = [];
    const oldestTs = this.flowChartHistory[0].ts;
    const POLL_MS  = 10_000;

    for (let i = 0; i < labelCount; i++) {
      const slotIdx      = Math.round(i * (this.CHART_MAX_POINTS - 1) / (labelCount - 1));
      const slotsFromRight = (this.CHART_MAX_POINTS - 1) - slotIdx;
      const dataIdx      = count - 1 - slotsFromRight;

      let label: string;
      if (dataIdx < 0) {
        // Slot precedes available data — estimate by stepping backwards from oldest point
        const estimatedTs = oldestTs + dataIdx * POLL_MS; // dataIdx is negative here
        label = new Date(estimatedTs).toLocaleTimeString('sk-SK', { hour: '2-digit', minute: '2-digit' });
      } else {
        const ts = this.flowChartHistory[dataIdx].ts;
        label = new Date(ts).toLocaleTimeString('sk-SK', { hour: '2-digit', minute: '2-digit' });
      }

      labels.push({ x: this.CHART_PAD_LEFT + slotIdx * step, label });
    }
    return labels;
  }

  /** Y-axis grid line values (3 horizontal guides: 0, half, max). */
  chartYGridLines(maxY: number): Array<{ y: number; label: string }> {
    const plotH = this.CHART_H - this.CHART_PAD_TOP - this.CHART_PAD_BOTTOM;
    const half = maxY / 2;
    return [
      { y: this.CHART_PAD_TOP + plotH,       label: '0' },
      { y: this.CHART_PAD_TOP + plotH / 2,   label: half % 1 === 0 ? String(half) : half.toFixed(1) },
      { y: this.CHART_PAD_TOP,               label: String(maxY) },
    ];
  }

  /** Template shorthand: polyline points string for a named model. */
  chartPolylineForModel(modelName: string): string {
    return this.chartPolyline(this.chartModelSeries(modelName), this.chartMaxY());
  }

  /** Template shorthand: polyline points string for the aggregate total. */
  chartPolylineForTotal(): string {
    return this.chartPolyline(this.chartTotalSeries(), this.chartMaxY());
  }

  /** X pixel for the rightmost (latest) dot — always pinned to the right edge. */
  chartDotX(): number {
    const plotW = this.CHART_W - this.CHART_PAD_LEFT - this.CHART_PAD_RIGHT;
    return this.CHART_PAD_LEFT + plotW;
  }

  /** Y pixel for the latest dot of a named model. */
  chartDotY(modelName: string): number {
    const series = this.chartModelSeries(modelName);
    const lastVal = series.at(-1) ?? 0;
    const maxY = this.chartMaxY();
    const plotH = this.CHART_H - this.CHART_PAD_TOP - this.CHART_PAD_BOTTOM;
    return this.CHART_PAD_TOP + plotH - (lastVal / (maxY > 0 ? maxY : 1)) * plotH;
  }

  /**
   * Switch the active LLM model on the backend and update local state.
   */
  setActiveModel(modelName: string): void {
    if (this.switchingTo !== null) return;
    this.switchingTo = modelName;
    this.switchError = null;
    this.cdr.markForCheck();

    this.llmService.switchActiveModel(modelName).subscribe({
      next: (res) => {
        // Update local status to reflect the new active model
        if (this.status) {
          this.status = {
            ...this.status,
            llm: {
              ...this.status.llm,
              activeModel: res.activeModel
            }
          };
          this.llmService.setActiveModelLocal(res.activeModel);
        }
        this.switchingTo = null;
        this.cdr.markForCheck();
      },
      error: (err) => {
        this.switchError = err?.error?.error ?? 'Failed to switch model. Please try again.';
        this.switchingTo = null;
        this.cdr.markForCheck();
        console.error('Model switch failed', err);
      }
    });
  }

  /**
   * Set the primary LLM model on the backend.
   * If the new primary is UP it also becomes the active model immediately.
   */
  setPrimaryModel(modelName: string): void {
    if (this.settingPrimaryTo !== null || this.switchingTo !== null) return;
    this.settingPrimaryTo = modelName;
    this.primaryError = null;
    this.cdr.markForCheck();

    this.llmService.switchPrimaryModel(modelName).subscribe({
      next: (res) => {
        if (this.status) {
          this.status = {
            ...this.status,
            llm: {
              ...this.status.llm,
              activeModel: res.activeModel,
              primaryModel: res.primaryModel,
              autoSwitched: res.autoSwitched,
            }
          };
          this.llmService.setActiveModelLocal(res.activeModel);
        }
        this.settingPrimaryTo = null;
        this.cdr.markForCheck();
      },
      error: (err) => {
        this.primaryError = err?.error?.error ?? 'Failed to set primary model. Please try again.';
        this.settingPrimaryTo = null;
        this.cdr.markForCheck();
        console.error('Set primary model failed', err);
      }
    });
  }

  // ── Adaptive failover tooltip helpers ─────────────────────────────────────

  /** Tooltip for the Set Primary button. */
  setPrimaryTooltip(modelName: string): string {
    return 'Set "' + modelName + '" as the primary model for adaptive failover. If it is UP, it will also become the active model immediately.';
  }

  /** Tooltip for the ACTIVE badge — explains fallback state when auto-switched. */
  activeModelTooltip(status: AppStatus): string {
    if (status.llm.autoSwitched && status.llm.primaryModel) {
      return 'Auto-switched fallback — primary model "' + status.llm.primaryModel + '" is DOWN';
    }
    return 'Currently active model';
  }

  /** Tooltip for the FALLBACK badge — explains why and when it will revert. */
  fallbackModelTooltip(status: AppStatus): string {
    const primary = status.llm.primaryModel ?? 'primary';
    return 'Automatically activated as fallback because "' + primary + '" is DOWN. Will revert automatically when primary recovers.';
  }

  /**
   * Format a data-source health checkedAt ISO timestamp as a short relative label
   * (e.g. "just now", "30s ago", "2m ago") for display in the status card chip.
   */
  formatCheckedAt(checkedAt: string): string {
    if (!checkedAt) return '';
    const diffMs = Date.now() - new Date(checkedAt).getTime();
    const diffSec = Math.round(diffMs / 1000);
    if (diffSec < 5) return 'just now';
    if (diffSec < 60) return diffSec + 's ago';
    const diffMin = Math.round(diffSec / 60);
    if (diffMin < 60) return diffMin + 'm ago';
    return Math.round(diffMin / 60) + 'h ago';
  }

  // ── Loki badge helpers ────────────────────────────────────────────────────

  /**
   * Returns the best "producer" label for a Loki entry.
   * Priority: service_name → service → app → container → namespace → null.
   * Covers both OTel-instrumented apps (service_name) and classic k8s labels (app/container).
   */
  lokiApp(entry: MonitoringEntry): string | null {
    const labels = entry.labels;
    if (!labels) return null;
    return labels['service_name']
        || labels['service']
        || labels['app']
        || labels['container']
        || labels['namespace']
        || null;
  }

  // ── Orbit Agent badge helpers ──────────────────────────────────────────────

  /**
   * Universal field lookup: checks stream labels first, then structured body.
   * Returns the string value or null if not found / empty.
   */
  agentField(entry: MonitoringEntry, key: string): string | null {
    const fromLabel = entry.labels?.[key];
    if (fromLabel?.trim()) return fromLabel.trim();
    const fromStructured = entry.structured?.[key];
    if (fromStructured == null) return null;
    let asString: string;
    if (typeof fromStructured === 'string') {
      asString = fromStructured;
    } else {
      asString = JSON.stringify(fromStructured) ?? '';
    }
    return asString.trim() || null;
  }

  /**
   * Extract the execution status from structured metadata or stream labels.
   * Prefers structured.context.status → labels.status → null.
   */
  agentStatus(entry: MonitoringEntry): string | null {
    const ctx = this.agentContext(entry);
    if (ctx?.['status']) return ctx['status'] as string;
    if (entry.structured?.['status']) return entry.structured['status'] as string;
    if (entry.labels?.['status']) return entry.labels['status'];
    return null;
  }

  /** Extract version from structured body or stream labels. */
  agentVersion(entry: MonitoringEntry): string | null {
    const v = this.agentField(entry, 'version');
    return v && v !== 'unknown' ? v : null;
  }

  /** Extract log_lines_analyzed from structured context. */
  agentLogLines(entry: MonitoringEntry): string | null {
    const ctx = this.agentContext(entry);
    const val = ctx?.['log_lines_analyzed'] ?? entry.structured?.['log_lines_analyzed'];
    if (val === undefined || val === null) return null;
    const n = Number(val);
    return Number.isNaN(n) ? null : String(n);
  }

  /** Extract max_finding_severity from structured context or metadata. */
  agentMaxSeverity(entry: MonitoringEntry): string | null {
    const ctx = this.agentContext(entry);
    const sev = (ctx?.['max_finding_severity'] ?? entry.structured?.['max_finding_severity']) as string | undefined;
    return sev && sev !== 'none' ? sev : null;
  }

  /** Extract summary from structured context. */
  agentSummary(entry: MonitoringEntry): string | null {
    const ctx = this.agentContext(entry);
    return (ctx?.['summary'] as string) ?? null;
  }

  /** Parse the nested context{} object from the structured log body. */
  private agentContext(entry: MonitoringEntry): Record<string, unknown> | null {
    const raw = entry.structured?.['context'];
    if (!raw) return null;
    if (typeof raw === 'object' && raw !== null) return raw as Record<string, unknown>;
    // Sometimes it arrives as a JSON string
    if (typeof raw === 'string') {
      try { return JSON.parse(raw); } catch { return null; }
    }
    return null;
  }

  // ── Environment Pulse ──────────────────────────────────────────────────────

  /**
   * Poll /api/agents/environment-summary every 30 s (and immediately on init).
   * Silently ignores errors so the rest of the page still works if agents are off.
   */
  private startEnvSummaryPolling(): void {
    const sub = interval(30_000).pipe(
      startWith(0),
      switchMap(() => this.http.get<EnvironmentSummary>('/api/agents/environment-summary'))
    ).subscribe({
      next: (summary) => {
        this.envSummary = summary;
        this.cdr.markForCheck();
      },
      error: () => { /* agents may be disabled – ignore */ }
    });
    this.subs.push(sub);
  }

  /**
   * Load all configured exclusion rules from the management API.
   * Triggered both on a 60-second timer AND whenever the management service
   * signals a config change (create/update/delete/YAML import).
   */
  private startExclusionsPolling(): void {
    const sub = merge(
      interval(60_000).pipe(startWith(0)),
      this.agentSvc.configChanged$
    ).pipe(
      switchMap(() => this.agentSvc.listFlows())
    ).subscribe({
      next: (flows: AgentFlowDto[]) => {
        this.exclusionRows = flows.flatMap(flow =>
          (flow.logExclusions ?? [])
            .filter(ex => ex.pattern?.trim())
            .map(ex => ({
              flowName:    flow.name,
              flowEnabled: flow.enabled,
              match:       ex.match ?? 'contains',
              pattern:     ex.pattern,
              reason:      ex.reason ?? '',
            }))
        );
        this.cdr.markForCheck();
      },
      error: () => { /* agents may be disabled */ }
    });
    this.subs.push(sub);
  }

  // ── Flow stats polling + chart helpers ────────────────────────────────────

  /** Poll /api/agents/flow-stats every 10 s to feed the flow Loki chart. */
  private startFlowStatsPolling(): void {
    const sub = interval(10_000).pipe(
      startWith(0),
      switchMap(() => this.http.get<FlowStat[]>('/api/agents/flow-stats'))
    ).subscribe({
      next: (stats) => {
        this.flowStats = stats;
        this.recordFlowChartPoint(stats);
        this.cdr.markForCheck();
      },
      error: () => { /* agents may be disabled */ }
    });
    this.subs.push(sub);
  }

  private recordFlowChartPoint(stats: FlowStat[]): void {
    const byFlow: Record<string, number> = {};
    let total = 0;
    for (const s of stats) {
      byFlow[s.flowName] = s.lokiEntriesPerMinute;
      total += s.lokiEntriesPerMinute;
    }
    const point: FlowChartPoint = { ts: Date.now(), byFlow, total };
    this.flowChartHistory = [...this.flowChartHistory, point].slice(-this.CHART_MAX_POINTS);
  }

  /** Max Y for the flow chart — same nice-number rounding as the LLM chart. */
  flowChartMaxY(): number {
    let max = 1;
    for (const p of this.flowChartHistory) {
      max = Math.max(max, p.total, ...Object.values(p.byFlow));
    }
    if (max <= 5)  return 5;
    if (max <= 10) return 10;
    if (max <= 20) return 20;
    if (max <= 50) return 50;
    return Math.ceil(max / 10) * 10;
  }

  flowChartPolylineForFlow(flowName: string): string {
    const values = this.flowChartHistory.map(p => p.byFlow[flowName] ?? 0);
    return this.chartPolyline(values, this.flowChartMaxY());
  }

  flowChartPolylineForTotal(): string {
    return this.chartPolyline(this.flowChartHistory.map(p => p.total), this.flowChartMaxY());
  }

  flowChartDotY(flowName: string): number {
    const vals = this.flowChartHistory.map(p => p.byFlow[flowName] ?? 0);
    const last = vals.at(-1) ?? 0;
    const maxY = this.flowChartMaxY();
    const plotH = this.CHART_H - this.CHART_PAD_TOP - this.CHART_PAD_BOTTOM;
    return this.CHART_PAD_TOP + plotH - (last / (maxY > 0 ? maxY : 1)) * plotH;
  }

  flowChartTotalDotY(): number {
    const vals = this.flowChartHistory.map(p => p.total);
    const last = vals.at(-1) ?? 0;
    const maxY = this.flowChartMaxY();
    const plotH = this.CHART_H - this.CHART_PAD_TOP - this.CHART_PAD_BOTTOM;
    return this.CHART_PAD_TOP + plotH - (last / (maxY > 0 ? maxY : 1)) * plotH;
  }

  flowColor(flowName: string): string {
    // Prefer the color stored per-flow in agents.yml (stable, explicit assignment).
    const stat = this.flowStats.find(f => f.flowName === flowName);
    if (stat?.color) return stat.color;

    // Fallback: stable alphabetical assignment from FLOW_COLORS palette.
    // Covers flows that existed before the color field was introduced.
    const all = [...this.flowStats.map(f => f.flowName)].sort();
    const idx = all.indexOf(flowName);
    return this.FLOW_COLORS[idx >= 0 ? idx % this.FLOW_COLORS.length : 0];
  }

  /** Sorted view of flowStats — used by the Agent Flow Stats table. */
  get sortedFlowStats(): FlowStat[] {
    const key = this.flowSortKey;
    const dir = this.flowSortDir;
    return [...this.flowStats].sort((a, b) => {
      const av = a[key as keyof FlowStat];
      const bv = b[key as keyof FlowStat];
      if (typeof av === 'string' || typeof bv === 'string') {
        return String(av).localeCompare(String(bv)) * dir;
      }
      return ((av as number) - (bv as number)) * dir;
    });
  }

  /** Toggle sort column / direction for the Agent Flow Stats table. */
  toggleFlowSort(key: string): void {
    if (this.flowSortKey === key) {
      this.flowSortDir = this.flowSortDir === -1 ? 1 : -1;
    } else {
      this.flowSortKey = key;
      // text columns default ascending, numeric columns default descending
      this.flowSortDir = key === 'flowName' ? 1 : -1;
    }
    this.cdr.markForCheck();
  }

  /**
   * Toggle visibility of a flow series in the chart.
   * Creates a new Set reference so Angular OnPush detects the change.
   */
  toggleFlow(flowName: string): void {
    const next = new Set(this.hiddenFlows);
    next.has(flowName) ? next.delete(flowName) : next.add(flowName);
    this.hiddenFlows = next;
  }

  /** Latest lokiEntriesPerMinute value for a flow (from the last chart history point). */
  flowChartLatestValue(flowName: string): number {
    return this.flowChartHistory.at(-1)?.byFlow[flowName] ?? 0;
  }

  /** Formatted wall-clock time of the latest chart sample (HH:mm:ss). */
  flowChartLatestTime(): string {
    const ts = this.flowChartHistory.at(-1)?.ts;
    return ts
      ? new Date(ts).toLocaleTimeString('sk-SK', { hour: '2-digit', minute: '2-digit', second: '2-digit' })
      : '';
  }

  /** Track mouse position over the flow chart SVG for the tooltip overlay. */
  onChartMouseMove(event: MouseEvent): void {
    const rect = (event.currentTarget as SVGElement).getBoundingClientRect();
    this.tooltipX = event.clientX - rect.left + 14;
    this.tooltipY = event.clientY - rect.top  - 14;
  }

  /**
   * Pre-computed bar data for the bar-chart mode.
   * Returns visible flows sorted descending by anomaliesFoundCount.
   */
  flowChartBars(): Array<{ flowName: string; color: string; value: number; barX: number; barW: number; barY: number; barH: number }> {
    const visibleFlows = this.flowStats.filter(f => !this.hiddenFlows.has(f.flowName));
    if (visibleFlows.length === 0) return [];

    const maxVal = Math.max(1, ...visibleFlows.map(f => f.anomaliesFoundCount));
    const plotW  = this.CHART_W - this.CHART_PAD_LEFT - this.CHART_PAD_RIGHT;
    const plotH  = this.CHART_H - this.CHART_PAD_TOP  - this.CHART_PAD_BOTTOM;
    const barW   = Math.floor(plotW / visibleFlows.length) - 2;

    return [...visibleFlows]
      .sort((a, b) => b.anomaliesFoundCount - a.anomaliesFoundCount)
      .map((f, i) => {
        const barH = Math.max(1, (f.anomaliesFoundCount / maxVal) * plotH);
        return {
          flowName: f.flowName,
          color:    this.flowColor(f.flowName),
          value:    f.anomaliesFoundCount,
          barX:     this.CHART_PAD_LEFT + i * (barW + 2),
          barW,
          barY:     this.CHART_PAD_TOP + plotH - barH,
          barH,
        };
      });
  }

  /** Friendly label for a flow type badge. */
  flowTypeLabel(flowType: string): string {
    return flowType ?? 'LLM';
  }

  /** Aggregate totals across all flows. */
  get flowAggregates(): { totalExecutions: number; okCount: number; anomaliesFoundCount: number; errorCount: number; lokiTotal: number; lokiPerMin: number } {
    return this.flowStats.reduce((acc, f) => ({
      totalExecutions:    acc.totalExecutions    + f.totalExecutions,
      okCount:            acc.okCount            + f.okCount,
      anomaliesFoundCount: acc.anomaliesFoundCount + f.anomaliesFoundCount,
      errorCount:         acc.errorCount         + f.errorCount,
      lokiTotal:          acc.lokiTotal          + f.lokiEntriesTotal,
      lokiPerMin:         acc.lokiPerMin         + f.lokiEntriesPerMinute,
    }), { totalExecutions: 0, okCount: 0, anomaliesFoundCount: 0, errorCount: 0, lokiTotal: 0, lokiPerMin: 0 });
  }

  /**
   * Compute the SVG stroke-dasharray for the vitality ring.
   * The circle has r=18, so circumference = 2π×18 ≈ 113.1.
   */
  vitalityDash(vitality: number): string {
    const circumference = 2 * Math.PI * 18;
    const filled = (vitality / 100) * circumference;
    return `${filled.toFixed(1)} ${circumference.toFixed(1)}`;
  }

  /** Map state to a small emoji/icon prefix for the state badge. */
  stateIcon(state: string): string {
    switch (state) {
      case 'ALIVE':    return '✓';
      case 'HEALTHY':  return '✓';
      case 'NOISY':    return '⚡';
      case 'TROUBLED': return '✕';
      case 'DEGRADED': return '✕';
      case 'SILENT':   return '◌';
      default:         return '?';
    }
  }

  /**
   * Return an error-count tier string used to drive CSS colour classes.
   * Tiers: none (0) → low (1-10) → medium (11-50) → high (51-200) → critical (201+)
   */
  errorTier(errorLines: number): string {
    if (errorLines === 0)   return 'none';
    if (errorLines <= 10)   return 'low';
    if (errorLines <= 50)   return 'medium';
    if (errorLines <= 200)  return 'high';
    return 'critical';
  }

  /** Number of clean windows in a trend array (for "x/y recent windows clean"). */
  cleanWindowCount(trend: string[]): number {
    return trend.filter(w => w === 'clean').length;
  }

  /** Arrow character for a trend direction. */
  trendArrow(dir: 'improving' | 'worsening' | 'stable' | null | undefined): string {
    return dir === 'improving' ? '↑' : dir === 'worsening' ? '↓' : '→';
  }

  /** Human-readable label for a trend direction. */
  trendWord(dir: 'improving' | 'worsening' | 'stable' | null | undefined): string {
    return dir === 'improving' ? 'improving' : dir === 'worsening' ? 'worsening' : 'stable';
  }

  /** Human-readable age label from epoch millis. */
  ageLabel(millis: number): string {
    if (!millis) return 'never';
    const diffMs = Date.now() - millis;
    const diffSec = Math.floor(diffMs / 1000);
    if (diffSec < 60)  return `${diffSec}s ago`;
    const diffMin = Math.floor(diffSec / 60);
    if (diffMin < 60)  return `${diffMin}m ago`;
    const diffHr = Math.floor(diffMin / 60);
    if (diffHr < 24)   return `${diffHr}h ago`;
    return `${Math.floor(diffHr / 24)}d ago`;
  }
private connectSource(source: MonitoringSource): void {
    // Subscribe to entry stream
    const entrySub = this.monitoringService.stream(source).subscribe(entries => {
      switch (source) {
        case 'LOKI':          this.lokiEntries = entries;        break;
        case 'PROMETHEUS':    this.prometheusEntries = entries;  break;
        case 'TEMPO':         this.tempoEntries = entries;       break;
        case 'ORBIT_AGENT':   this.orbitAgentEntries = entries;  break;
        case 'OPENSEARCH':    this.opensearchEntries = entries;  break;
      }
      this.cdr.markForCheck();
    });
    this.subs.push(entrySub);

    // Subscribe to connection state (heartbeat-driven)
    const connSub = this.monitoringService.connected$(source).subscribe(connected => {
      switch (source) {
        case 'LOKI':          this.lokiConnected = connected;          break;
        case 'PROMETHEUS':    this.prometheusConnected = connected;    break;
        case 'TEMPO':         this.tempoConnected = connected;         break;
        case 'ORBIT_AGENT':   this.orbitAgentConnected = connected;    break;
        case 'OPENSEARCH':    this.opensearchConnected = connected;    break;
      }
      this.cdr.markForCheck();
    });

    this.subs.push(connSub);

    this.monitoringService.connect(source);
  }

  // ── LLM Analyze per card ──────────────────────────────────────────────────

  /**
   * Fetch recent Loki logs for the given service card and submit an LLM analysis task.
   *
   * Strategy:
   * 1. Determine the best Loki label key+value from the card's labels.
   * 2. Call GET /api/monitoring/loki/logs-for-app to fetch recent log lines.
   * 3. Build a rich prompt combining the card's health data + log samples.
   * 4. Submit to LlmTaskService (background, fire-and-forget) and navigate to /llm-requests.
   */
  analyzeCard(card: LogSourceCard): void {
    if (this.analyzingCards.has(card.sourceName)) return;

    // Determine the best label key+value to query Loki
    const labelPriority = ['service_name', 'service', 'job', 'app', 'container'];
    let labelKey: string | null = null;
    let labelValue: string | null = null;

    if (card.labels) {
      for (const key of labelPriority) {
        if (card.labels[key]) {
          labelKey = key;
          labelValue = card.labels[key];
          break;
        }
      }
      // Fallback: use the first available label
      if (!labelKey) {
        const firstEntry = Object.entries(card.labels)[0];
        if (firstEntry) {
          [labelKey, labelValue] = firstEntry;
        }
      }
    }

    // If no labels available, fall back to sourceName as service_name
    if (!labelKey || !labelValue) {
      labelKey = 'service_name';
      labelValue = card.sourceName;
    }

    this.analyzingCards.add(card.sourceName);
    this.analyzeErrors.delete(card.sourceName);
    this.cdr.markForCheck();

    const url = `/api/monitoring/loki/logs-for-app?labelKey=${encodeURIComponent(labelKey)}&labelValue=${encodeURIComponent(labelValue)}&minutes=60&maxLines=200`;

    this.http.get<{ logLines: string[]; logLineCount: number; query: string }>(url).subscribe({
      next: (result) => {
        this.analyzingCards.delete(card.sourceName);
        this.cdr.markForCheck();

        const prompt = this.buildCardAnalyzePrompt(card, labelKey!, labelValue!, result.logLines, result.query);
        const context = `Service: ${card.sourceName} · ${card.state} · vitality ${card.vitality}/100`;

        this.llmTaskService.submit(
          `LLM Analyze: ${card.sourceName}`,
          context,
          prompt,
        );
        this.router.navigate(['/llm-requests']);
      },
      error: (err) => {
        this.analyzingCards.delete(card.sourceName);
        this.cdr.markForCheck();

        // Auth failures: never fall back to a second (doomed) LLM submission.
        if (this.authFetch.isLoginRequired(err?.status)) {
          // Lazy login: silent redirect, no error flash, no navigation, no retry.
          this.authFetch.login();
          return;
        }
        if (err?.status === 403) {
          this.analyzeErrors.set(card.sourceName, LLM_PERMISSION_MESSAGE);
          this.cdr.markForCheck();
          return;
        }

        console.error('Failed to fetch Loki logs for LLM analysis', err);

        // Even if Loki fetch fails, still submit with available health data
        const prompt = this.buildCardAnalyzePrompt(card, labelKey!, labelValue!, [], '(Loki fetch failed)');
        const context = `Service: ${card.sourceName} · ${card.state} · vitality ${card.vitality}/100`;

        this.llmTaskService.submit(
          `LLM Analyze: ${card.sourceName}`,
          context,
          prompt,
        );
        this.router.navigate(['/llm-requests']);
      },
    });
  }

  /**
   * Navigate to the Live Logs viewer for a specific service card.
   * Uses the same label-key resolution logic as {@link analyzeCard}.
   */
  navigateToFlow(flowName: string): void {
    this.router.navigate(['/agents'], { queryParams: { flow: flowName } });
  }

  // ── Agent Flow Stats — expandable detail row ───────────────────────────────

  /**
   * Toggle the detail panel for a flow row.
   * Fetches the 5 most recent executions from /api/agents/executions/{flowName}.
   */
  toggleFlowDetail(flowName: string): void {
    if (this.expandedFlow === flowName) {
      this.expandedFlow = null;
      this.flowDetailExecutions = [];
      this.cdr.markForCheck();
      return;
    }
    this.expandedFlow = flowName;
    this.flowDetailExecutions = [];
    this.flowDetailLoading = true;
    this.cdr.markForCheck();

    this.http.get<HomeFlowExecution[]>(`/api/agents/executions/${encodeURIComponent(flowName)}`).subscribe({
      next: (execs) => {
        this.flowDetailExecutions = execs.slice(0, 5);
        this.flowDetailLoading = false;
        this.cdr.markForCheck();
      },
      error: () => {
        this.flowDetailExecutions = [];
        this.flowDetailLoading = false;
        this.cdr.markForCheck();
      },
    });
  }

  /**
   * Submit an LLM analysis for a flow, using its recent executions and findings as context.
   */
  analyzeFlow(flow: FlowStat): void {
    const execs = this.flowDetailExecutions.length > 0
      ? this.flowDetailExecutions
      : [];

    const findingLines = execs.flatMap(e =>
      (e.findings ?? []).map(f =>
        `  [${f.severity.toUpperCase()}] ${f.description}${f.evidence ? ' — ' + f.evidence : ''}`
      )
    );

    const execLines = execs.map(e =>
      `  ${e.executedAt} | ${e.status} | ${e.summary ?? '(no summary)'}${e.errorMessage ? ' | ERROR: ' + e.errorMessage : ''}`
    );

    const prompt = `You are an expert SRE. Analyze the following agent flow and summarize root causes.

FLOW: ${flow.flowName}
TYPE: ${flow.flowType}
SOURCE: ${flow.source}

CUMULATIVE STATS:
  Total executions: ${flow.totalExecutions}
  OK: ${flow.okCount}
  Anomalies found: ${flow.anomaliesFoundCount}
  Errors: ${flow.errorCount}
  Loki entries total: ${flow.lokiEntriesTotal}

RECENT EXECUTIONS (newest first):
${execLines.length > 0 ? execLines.join('\n') : '  (not loaded)'}

RECENT FINDINGS:
${findingLines.length > 0 ? findingLines.join('\n') : '  (none)'}

Provide a concise diagnosis: what is happening, how severe is it, what to investigate next.`;

    const context = `Flow: ${flow.flowName} · ${flow.anomaliesFoundCount} anomalies · ${flow.errorCount} errors`;

    this.llmTaskService.submit(`LLM Analyze: ${flow.flowName}`, context, prompt);
    this.router.navigate(['/llm-requests']);
  }

  /** Human-readable label for a flow execution status. */
  flowExecStatusLabel(status: string): string {
    const map: Record<string, string> = {
      OK: 'OK',
      ANOMALIES_FOUND: 'Anomaly',
      ERROR: 'Error',
      NO_LOGS: 'No logs',
      EXCLUDED: 'Excluded',
      PENDING: 'Pending',
      IN_PROGRESS: 'Running',
    };
    return map[status] ?? status;
  }

  /** Return a human-readable "X ago" string for a given epoch-millis timestamp. */
  timeAgo(ms: number): string {
    if (!ms) return '';
    const diffMs = Date.now() - ms;
    const diffS = Math.floor(diffMs / 1000);
    if (diffS < 60)  return `${diffS}s ago`;
    const diffM = Math.floor(diffS / 60);
    if (diffM < 60)  return `${diffM}m ago`;
    const diffH = Math.floor(diffM / 60);
    if (diffH < 24)  return `${diffH}h ago`;
    return `${Math.floor(diffH / 24)}d ago`;
  }

  openLiveLogs(card: LogSourceCard): void {
    const labelPriority = ['service_name', 'service', 'job', 'app', 'container'];
    let labelKey: string = 'service_name';
    let labelValue: string = card.sourceName;

    if (card.labels) {
      for (const key of labelPriority) {
        if (card.labels[key]) {
          labelKey   = key;
          labelValue = card.labels[key];
          break;
        }
      }
      // Fallback: first available label
      if (labelKey === 'service_name' && labelValue === card.sourceName) {
        const firstEntry = Object.entries(card.labels)[0];
        if (firstEntry) {
          [labelKey, labelValue] = firstEntry;
        }
      }
    }

    this.router.navigate(['/live-logs'], {
      queryParams: {
        labelKey,
        labelValue,
        sourceName: card.sourceName,
      },
    });
  }

  /**
   * Build the LLM prompt for a service card analysis.
   * Combines health summary data with recent Loki log samples.
   */
  private buildCardAnalyzePrompt(
    card: LogSourceCard,
    labelKey: string,
    labelValue: string,
    logLines: string[],
    lokiQuery: string,
  ): string {
    const now = new Date().toISOString();
    const labels = card.labels
      ? Object.entries(card.labels).map(([k, v]) => `  ${k}: ${v}`).join('\n')
      : '  (none)';

    const trend = card.trend?.join(', ') ?? '(none)';

    // Take up to 100 most recent log lines for the prompt (avoid token overflow)
    const sampleLines = logLines.slice(0, 100);
    const logSection = sampleLines.length > 0
      ? sampleLines.map((l, i) => `  [${i + 1}] ${l}`).join('\n')
      : '  (no recent log lines found in Loki)';

    return `You are an expert SRE and root cause analysis specialist.
Analyze the following service health data and recent Loki log samples, then provide a detailed diagnosis.

TIMESTAMP: ${now}
SERVICE: ${card.sourceName}
NAMESPACE / CONTEXT: ${card.sourceContext ?? 'unknown'}
STATE: ${card.state}
VITALITY: ${card.vitality}/100

HEALTH METRICS:
  Error log lines: ${card.errorLogLines}
  Total log lines: ${card.totalLogLines}
  Anomaly windows: ${card.anomalyWindowCount} / ${card.totalWindowCount}
  Max severity (recent): ${card.maxSeverityRecent ?? 'unknown'}
  Last seen: ${card.lastSeenAt ?? 'unknown'}
  Last anomaly: ${card.lastAnomalyAt ?? 'unknown'}

TREND (last ${card.trend?.length ?? 0} analysis windows, oldest → newest):
${trend}

LAST FINDING FROM AGENT:
${card.lastFinding ?? '(none)'}

LOKI LABELS:
${labels}

LOKI QUERY USED: ${lokiQuery}
LOG LINES FETCHED: ${logLines.length}

RECENT LOG SAMPLES (last 60 minutes, up to 100 lines, newest first):
${logSection}

YOUR TASK:
1. **ROOT CAUSE**: Based on the log samples and health metrics, what is the most likely root cause of the issues?
2. **IMPACT**: What is the potential impact on the system and dependent services?
3. **SUGGESTED SOLUTION**: Provide specific, actionable steps to resolve the identified issues.
4. **MONITORING**: What additional metrics or log patterns should be monitored?
5. **PREVENTION**: How can similar issues be prevented in the future?

Be concise, specific, and actionable. Reference specific log lines where relevant.`;
  }
}
