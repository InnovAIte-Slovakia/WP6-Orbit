import {
  Component,
  OnInit,
  OnDestroy,
  ChangeDetectionStrategy,
  ChangeDetectorRef,
  NgZone,
  ViewEncapsulation,
} from '@angular/core';
import { CommonModule } from '@angular/common';
import { FormsModule } from '@angular/forms';
import { HttpClient } from '@angular/common/http';
import { ActivatedRoute, Router } from '@angular/router';
import { DomSanitizer, SafeHtml } from '@angular/platform-browser';
import DOMPurify from 'dompurify';
import { MatIconModule } from '@angular/material/icon';
import { MatButtonModule } from '@angular/material/button';
import { MatTooltipModule } from '@angular/material/tooltip';
import { MatDialog, MatDialogModule } from '@angular/material/dialog';
import { ConfirmClearDialogComponent, ConfirmClearData } from '../../shared/confirm-clear-dialog.component';
import { interval, Subscription } from 'rxjs';
import { startWith, switchMap } from 'rxjs/operators';
import { LlmTaskService } from '../../services/llm-task.service';

// ── Domain interfaces ─────────────────────────────────────────────────────────

interface FlowFinding {
  severity: 'critical' | 'high' | 'medium' | 'low';
  description: string;
  evidence?: string;
}

interface FlowExecution {
  id: string;
  flowName: string;
  flowDescription: string;
  flowType?: string;
  windowFrom: string;
  windowTo: string;
  executedAt: string;
  executedAtMillis: number;
  logLineCount: number;
  status: 'PENDING' | 'OK' | 'ANOMALIES_FOUND' | 'ERROR' | 'NO_LOGS';
  summary?: string;
  findings?: FlowFinding[];
  errorMessage?: string;
  llmDurationMs?: number;
}

interface LogSourceCard {
  sourceName: string;
  sourceContext: string | null;
  vitality: number;
  state: 'ALIVE' | 'NOISY' | 'TROUBLED' | 'SILENT' | 'UNKNOWN';
  trend: string[];
  lastSeenAt: string | null;
  lastSeenAtMillis: number;
  lastAnomalyAt: string | null;
  totalLogLines: number;
  errorLogLines: number;
  anomalyWindowCount: number;
  totalWindowCount: number;
  lastFinding: string | null;
  maxSeverityRecent: string | null;
  labels: Record<string, string> | null;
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

// ── Canvas bubble ─────────────────────────────────────────────────────────────

type Severity = 'critical' | 'high' | 'medium' | 'low' | 'info';
type BubbleDetail = FlowExecution | LogSourceCard | null;

/** Numeric rank for severity comparison (higher = more severe). */
const SEV_RANK: Record<Severity, number> = {
  info: 0, low: 1, medium: 2, high: 3, critical: 4,
};

interface HitBubble {
  /** Stable entity key — same entity always has the same key. */
  key: string;
  label: string;
  message: string;
  severity: Severity;
  /** 'agent' = from SSE flow execution; 'service' = from environment-summary */
  origin: 'agent' | 'service';
  /** Deterministic % position on canvas derived from entity identity. */
  slot: { x: number; y: number };
  /** px diameter — encodes count (log scale). */
  size: number;
  /** Incremented whenever severity escalates → triggers CSS pulse animation. */
  pulse: number;
  changedAt: number;
  /** Full source data for the detail popup */
  detail: BubbleDetail;
}

// ── Leaderboard entries ───────────────────────────────────────────────────────

/** Agent-flow leaderboard entry (accumulated from SSE stream) */
interface AgentHitEntry {
  key: string;
  label: string;
  count: number;
  lastSeen: number;
  severity: Severity;
  /** Most recent FlowExecution — used by the detail popup when opened from the leaderboard. */
  lastExecution?: FlowExecution;
}

/** Service leaderboard entry (from environment-summary, refreshed periodically) */
interface ServiceHitEntry {
  key: string;
  label: string;
  context: string | null;
  errorLogLines: number;
  anomalyWindowCount: number;
  totalWindowCount: number;
  state: string;
  severity: Severity;
  lastFinding: string | null;
  vitality: number;
  /** Full LogSourceCard — used by the detail popup when opened from the leaderboard. */
  detail?: LogSourceCard;
}

// ── Component ─────────────────────────────────────────────────────────────────

@Component({
  selector: 'app-hitparade',
  standalone: true,
  changeDetection: ChangeDetectionStrategy.OnPush,
  encapsulation: ViewEncapsulation.None,
  imports: [
    CommonModule,
    FormsModule,
    MatIconModule,
    MatButtonModule,
    MatTooltipModule,
    MatDialogModule,
  ],
  template: `
    <div class="hp-root">
    
      <!-- ── Header ──────────────────────────────────────────────────────────── -->
      <div class="hp-header">
        <div class="hp-header-left">
          <mat-icon class="hp-header-icon">whatshot</mat-icon>
          <span class="hp-title">Hit Parade</span>
          <span class="hp-subtitle">Live error &amp; anomaly tracker</span>
        </div>
        <div class="hp-header-right">
          <span class="hp-conn-badge" [class.connected]="connected">
            <span class="hp-conn-dot"></span>
            {{ connected ? 'Live' : 'Connecting…' }}
          </span>
          <span class="hp-stat">
            <mat-icon style="font-size:14px;height:14px;width:14px;vertical-align:middle;">bubble_chart</mat-icon>
            {{ totalAgentHits }} agent hits
          </span>
    
          <!-- LLM Summarize button -->
          <button class="hp-summarize-btn"
            [disabled]="bubbles.length === 0 && serviceLeaderboard.length === 0"
            (click)="summarize()"
            matTooltip="Ask LLM to find root causes and correlations across all current errors. Result appears in AI Tasks screen.">
            <mat-icon>psychology</mat-icon>
            <span>LLM Summarize</span>
            <mat-icon style="font-size:13px;height:13px;width:13px;opacity:0.6">open_in_new</mat-icon>
          </button>
    
          <button mat-stroked-button (click)="confirmClearAll()" matTooltip="Clear all hits">
            <mat-icon>clear_all</mat-icon>
            Clear
          </button>
        </div>
      </div>
    
      <!-- ── Main layout ─────────────────────────────────────────────────────── -->
      <div class="hp-body">
    
        <!-- ── Canvas ──────────────────────────────────────────────────────────── -->
        <div class="hp-canvas">
          <!-- Starfield -->
          <div class="hp-stars">
            @for (s of stars; track s) {
              <div class="hp-star"
                [style.left.%]="s.x" [style.top.%]="s.y"
                [style.width.px]="s.r" [style.height.px]="s.r"
              [style.opacity]="s.o"></div>
            }
          </div>
    
          <!-- Persistent entity bubbles — position, size and colour encode state -->
          @for (b of visibleBubbles; track trackBubble($index, b)) {
            <div
              class="hp-bubble"
              [class.sev-critical]="b.severity === 'critical'"
              [class.sev-high]="b.severity === 'high'"
              [class.sev-medium]="b.severity === 'medium'"
              [class.sev-low]="b.severity === 'low'"
              [class.sev-info]="b.severity === 'info'"
              [class.origin-service]="b.origin === 'service'"
              [class.pulse]="b.pulse > 0"
              [class.selected]="selectedBubble?.key === b.key"
              [style.left.%]="b.slot.x"
              [style.top.%]="b.slot.y"
              [style.width.px]="b.size"
              [style.height.px]="b.size"
              (click)="openBubble(b)"
              matTooltip="Click for details"
              matTooltipPosition="above">
              <div class="hp-bubble-inner"
                [class.bubble-sm]="b.size < 72"
                [class.bubble-md]="b.size >= 72 && b.size < 100"
                [class.bubble-lg]="b.size >= 100">
                @if (b.origin === 'service' && b.size >= 72) {
                  <div class="hp-bubble-origin">
                    <mat-icon style="font-size:9px;height:9px;width:9px;">dns</mat-icon>
                  </div>
                }
                <div class="hp-bubble-label">{{ b.label }}</div>
                @if (b.size >= 72) {
                  <div class="hp-bubble-sev">{{ b.severity }}</div>
                }
                @if (b.size >= 100) {
                  <div class="hp-bubble-msg">{{ b.message | slice:0:55 }}{{ b.message.length > 55 ? '…' : '' }}</div>
                }
              </div>
              <div class="hp-bubble-ring"></div>
            </div>
          }
    
          <!-- Empty state -->
          @if (visibleBubbles.length === 0 && connected) {
            <div class="hp-canvas-empty">
              <mat-icon>radar</mat-icon>
              <span>{{ bubbles.length > 0 ? 'All bubble groups hidden' : 'Monitoring for hits…' }}</span>
              <span class="hp-canvas-empty-sub">{{ bubbles.length > 0 ? 'Use the toggles on the right to show agent or service bubbles' : 'Errors and anomalies caught by agents will appear here' }}</span>
            </div>
          }
          @if (!connected) {
            <div class="hp-canvas-empty">
              <mat-icon class="spin">sync</mat-icon>
              <span>Connecting to agent stream…</span>
            </div>
          }
        </div>
    
        <!-- ── Right panel: two leaderboards ─────────────────────────────────── -->
        <div class="hp-right-panel">
    
          <!-- Tab switcher -->
          <div class="hp-tabs">
            <button class="hp-tab" [class.active]="activeTab === 'services'" (click)="activeTab = 'services'">
              <mat-icon>dns</mat-icon>
              <span>Top Services</span>
              @if (serviceLeaderboard.length) {
                <span class="hp-tab-badge">{{ serviceLeaderboard.length }}</span>
              }
            </button>
            <button class="hp-tab" [class.active]="activeTab === 'agents'" (click)="activeTab = 'agents'">
              <mat-icon>smart_toy</mat-icon>
              <span>Top Agents</span>
              @if (agentLeaderboard.length) {
                <span class="hp-tab-badge">{{ agentLeaderboard.length }}</span>
              }
            </button>
          </div>
    
          <!-- Bubble visibility toggles -->
          <div class="hp-bubble-toggles">
            <span class="hp-bubble-toggles-label">Bubbles:</span>
            <button class="hp-bubble-toggle"
              [class.active]="showServiceBubbles"
              (click)="showServiceBubbles = !showServiceBubbles"
              [matTooltip]="showServiceBubbles ? 'Hide service bubbles' : 'Show service bubbles'">
              <mat-icon>dns</mat-icon>
              <span>Services</span>
              <span class="hp-bubble-toggle-count">{{ serviceBubbleCount }}</span>
            </button>
            <button class="hp-bubble-toggle"
              [class.active]="showAgentBubbles"
              (click)="showAgentBubbles = !showAgentBubbles"
              [matTooltip]="showAgentBubbles ? 'Hide agent bubbles' : 'Show agent bubbles'">
              <mat-icon>smart_toy</mat-icon>
              <span>Agents</span>
              <span class="hp-bubble-toggle-count">{{ agentBubbleCount }}</span>
            </button>
          </div>
    
          <!-- ── Agent leaderboard ──────────────────────────────────────────── -->
          @if (activeTab === 'agents') {
            <div class="hp-lb-header">
              <mat-icon>leaderboard</mat-icon>
              <span>Top Error Producers</span>
              <span class="hp-lb-header-sub">by agent / flow</span>
            </div>
            <div class="hp-lb-filter">
              <mat-icon>search</mat-icon>
              <input type="text" [(ngModel)]="agentFilter" placeholder="Filter agents…" class="hp-lb-filter-input">
              @if (agentFilter) {
                <button class="hp-lb-filter-clear" (click)="agentFilter = ''">
                  <mat-icon>close</mat-icon>
                </button>
              }
              @if (agentLeaderboard.length > 0) {
                <button class="hp-lb-toggle-all"
                  (click)="toggleAllAgentBubbles()"
                  [matTooltip]="allAgentBubblesHidden ? 'Show all agent bubbles' : 'Hide all agent bubbles'">
                  <mat-icon>{{ allAgentBubblesHidden ? 'visibility_off' : 'bubble_chart' }}</mat-icon>
                </button>
              }
            </div>
            @if (filteredAgentLeaderboard.length === 0) {
              <div class="hp-lb-empty">
                <mat-icon>hourglass_empty</mat-icon>
                <span>{{ agentLeaderboard.length === 0 ? 'Waiting for agent hits…' : 'No agents match filter' }}</span>
              </div>
            }
            <div class="hp-lb-list">
              @for (entry of filteredAgentLeaderboard; track trackAgentEntry(i, entry); let i = $index) {
                <div
                  class="hp-lb-entry"
                  [class.sev-critical]="entry.severity === 'critical'"
                  [class.sev-high]="entry.severity === 'high'"
                  [class.sev-medium]="entry.severity === 'medium'"
                  [class.sev-low]="entry.severity === 'low'"
                  [class.sev-info]="entry.severity === 'info'"
                  [class.rank-1]="i === 0"
                  [class.rank-2]="i === 1"
                  [class.rank-3]="i === 2"
                  [class.agent-bubbles-hidden]="hiddenAgentKeys.has(entry.key)"
                  (click)="openEntry('agent', entry)">
                  <div class="hp-lb-rank">
                    @if (i === 0) {
                      <span class="medal">🥇</span>
                    }
                    @if (i === 1) {
                      <span class="medal">🥈</span>
                    }
                    @if (i === 2) {
                      <span class="medal">🥉</span>
                    }
                    @if (i > 2) {
                      <span class="rank-num">{{ i + 1 }}</span>
                    }
                  </div>
                  <div class="hp-lb-content">
                    <div class="hp-lb-name-row">
                      <span class="hp-lb-name">{{ entry.label }}</span>
                      <span class="hp-lb-count">{{ entry.count }}</span>
                    </div>
                    <div class="hp-lb-bar-wrap">
                      <div class="hp-lb-bar" [style.width.%]="agentBarWidth(entry.count)"></div>
                    </div>
                    <div class="hp-lb-meta">
                      <span class="hp-lb-sev-badge" [class]="'sev-badge-' + entry.severity">{{ entry.severity }}</span>
                      <span class="hp-lb-time">{{ timeAgo(entry.lastSeen) }}</span>
                      <button class="hp-agent-bubble-toggle"
                        [class.hidden]="hiddenAgentKeys.has(entry.key)"
                        (click)="$event.stopPropagation(); toggleAgentBubbles(entry.key)"
                        [matTooltip]="hiddenAgentKeys.has(entry.key) ? 'Show bubbles for ' + entry.label : 'Hide bubbles for ' + entry.label">
                        <mat-icon>{{ hiddenAgentKeys.has(entry.key) ? 'visibility_off' : 'bubble_chart' }}</mat-icon>
                      </button>
                    </div>
                  </div>
                </div>
              }
            </div>
            <div class="hp-lb-footer">
              <div class="hp-lb-stat">
                <span class="hp-lb-stat-val">{{ totalAgentHits }}</span>
                <span class="hp-lb-stat-lbl">Total Hits</span>
              </div>
              <div class="hp-lb-stat">
                <span class="hp-lb-stat-val">{{ agentCriticalCount }}</span>
                <span class="hp-lb-stat-lbl">Critical</span>
              </div>
              <div class="hp-lb-stat">
                <span class="hp-lb-stat-val">{{ filteredAgentLeaderboard.length }}</span>
                <span class="hp-lb-stat-lbl">Agents</span>
              </div>
            </div>
          }
    
          <!-- ── Service leaderboard ────────────────────────────────────────── -->
          @if (activeTab === 'services') {
            <div class="hp-lb-header">
              <mat-icon>bar_chart</mat-icon>
              <span>Top Offending Services</span>
              <span class="hp-lb-header-sub">by error log lines</span>
            </div>
            <div class="hp-lb-filter">
              <mat-icon>search</mat-icon>
              <input type="text" [(ngModel)]="serviceFilter" placeholder="Filter services…" class="hp-lb-filter-input">
              @if (serviceFilter) {
                <button class="hp-lb-filter-clear" (click)="serviceFilter = ''">
                  <mat-icon>close</mat-icon>
                </button>
              }
              @if (serviceLeaderboard.length > 0) {
                <button class="hp-lb-toggle-all"
                  (click)="toggleAllServiceBubbles()"
                  [matTooltip]="allServiceBubblesHidden ? 'Show all service bubbles' : 'Hide all service bubbles'">
                  <mat-icon>{{ allServiceBubblesHidden ? 'visibility_off' : 'bubble_chart' }}</mat-icon>
                </button>
              }
            </div>
            @if (filteredServiceLeaderboard.length === 0) {
              <div class="hp-lb-empty">
                <mat-icon>hourglass_empty</mat-icon>
                <span>{{ serviceLeaderboard.length === 0 ? 'Loading environment data…' : 'No services match filter' }}</span>
              </div>
            }
            <div class="hp-lb-list">
              @for (svc of filteredServiceLeaderboard; track trackServiceEntry(i, svc); let i = $index) {
                <div
                  class="hp-lb-entry svc-entry"
                  [class.sev-critical]="svc.severity === 'critical'"
                  [class.sev-high]="svc.severity === 'high'"
                  [class.sev-medium]="svc.severity === 'medium'"
                  [class.sev-low]="svc.severity === 'low'"
                  [class.sev-info]="svc.severity === 'info'"
                  [class.rank-1]="i === 0"
                  [class.rank-2]="i === 1"
                  [class.rank-3]="i === 2"
                  [class.service-bubbles-hidden]="hiddenServiceKeys.has(svc.key)"
                  (click)="openEntry('service', svc)">
                  <div class="hp-lb-rank">
                    @if (i === 0) {
                      <span class="medal">🥇</span>
                    }
                    @if (i === 1) {
                      <span class="medal">🥈</span>
                    }
                    @if (i === 2) {
                      <span class="medal">🥉</span>
                    }
                    @if (i > 2) {
                      <span class="rank-num">{{ i + 1 }}</span>
                    }
                  </div>
                  <div class="hp-lb-content">
                    <div class="hp-lb-name-row">
                      <div class="hp-lb-name-stack">
                        <span class="hp-lb-name">{{ svc.label }}</span>
                        @if (svc.context) {
                          <span class="hp-lb-context">{{ svc.context }}</span>
                        }
                      </div>
                      <span class="hp-lb-count">{{ formatCount(svc.errorLogLines) }}</span>
                    </div>
                    <div class="hp-lb-bar-wrap">
                      <div class="hp-lb-bar" [style.width.%]="serviceBarWidth(svc.errorLogLines)"></div>
                    </div>
                    <div class="hp-lb-meta">
                      <span class="hp-lb-sev-badge" [class]="'sev-badge-' + svc.severity">{{ svc.severity }}</span>
                      <span class="hp-lb-state-badge" [class]="'state-' + svc.state.toLowerCase()">{{ svc.state }}</span>
                      @if (svc.anomalyWindowCount > 0) {
                        <span class="hp-lb-anomaly"
                          [matTooltip]="svc.anomalyWindowCount + ' anomaly windows out of ' + svc.totalWindowCount">
                          <mat-icon style="font-size:10px;height:10px;width:10px;">warning</mat-icon>
                          {{ svc.anomalyWindowCount }}/{{ svc.totalWindowCount }}
                        </span>
                      }
                      <button class="hp-agent-bubble-toggle"
                        [class.hidden]="hiddenServiceKeys.has(svc.key)"
                        (click)="$event.stopPropagation(); toggleServiceBubbles(svc.key)"
                        [matTooltip]="hiddenServiceKeys.has(svc.key) ? 'Show bubbles for ' + svc.label : 'Hide bubbles for ' + svc.label">
                        <mat-icon>{{ hiddenServiceKeys.has(svc.key) ? 'visibility_off' : 'bubble_chart' }}</mat-icon>
                      </button>
                    </div>
                    @if (svc.lastFinding) {
                      <div class="hp-lb-finding">
                        {{ svc.lastFinding | slice:0:70 }}{{ svc.lastFinding!.length > 70 ? '…' : '' }}
                      </div>
                    }
                  </div>
                </div>
              }
            </div>
            <div class="hp-lb-footer">
              <div class="hp-lb-stat">
                <span class="hp-lb-stat-val">{{ totalServiceErrors | number }}</span>
                <span class="hp-lb-stat-lbl">Error Lines</span>
              </div>
              <div class="hp-lb-stat">
                <span class="hp-lb-stat-val">{{ troubledCount }}</span>
                <span class="hp-lb-stat-lbl">Troubled</span>
              </div>
              <div class="hp-lb-stat">
                <span class="hp-lb-stat-val">{{ filteredServiceLeaderboard.length }}</span>
                <span class="hp-lb-stat-lbl">Services</span>
              </div>
            </div>
          }
    
        </div><!-- /hp-right-panel -->
      </div><!-- /hp-body -->
    
      <!-- ── LLM Analysis panel (slide-up from bottom) ───────────────────────── -->
      @if (llmPanelOpen || llmResult || llmLoading || llmError) {
        <div class="hp-llm-panel" [class.open]="llmPanelOpen">
          <div class="hp-llm-panel-header">
            <div class="hp-llm-panel-title">
              <mat-icon class="hp-llm-icon" [class.spin]="llmLoading">{{ llmLoading ? 'hourglass_top' : 'psychology' }}</mat-icon>
              <span>LLM Root Cause Analysis</span>
              @if (llmStatusMsg) {
                <span class="hp-llm-status">{{ llmStatusMsg }}</span>
              }
            </div>
            <div class="hp-llm-panel-actions">
              <button class="hp-llm-close-btn" (click)="closeLlmPanel()" matTooltip="Close analysis">
                <mat-icon>close</mat-icon>
              </button>
            </div>
          </div>
          <div class="hp-llm-panel-body">
            <!-- Streaming / loading state -->
            @if (llmLoading && !llmResult) {
              <div class="hp-llm-loading">
                <div class="hp-llm-dots">
                  <span></span><span></span><span></span>
                </div>
                <span>Analyzing {{ bubbles.length }} active hits across {{ serviceLeaderboard.length }} services…</span>
              </div>
            }
            <!-- Result text (streams in) -->
            @if (llmResult) {
              <div class="hp-llm-result">
                <div class="hp-llm-result-text" [innerHTML]="llmResultHtml"></div>
              </div>
            }
            <!-- Error -->
            @if (llmError) {
              <div class="hp-llm-error">
                <mat-icon>error_outline</mat-icon>
                <span>{{ llmError }}</span>
              </div>
            }
            <!-- Context summary (what was sent) -->
            @if (llmContextSummary) {
              <div class="hp-llm-context-info">
                <mat-icon>info_outline</mat-icon>
                <span>{{ llmContextSummary }}</span>
              </div>
            }
          </div>
        </div>
      }
    
      <!-- ── Bubble detail popup ──────────────────────────────────────────────── -->
      @if (selectedBubble) {
        <div class="hp-popup-overlay" (click)="closeBubble()">
          <div class="hp-popup"
            [class.sev-critical]="selectedBubble.severity === 'critical'"
            [class.sev-high]="selectedBubble.severity === 'high'"
            [class.sev-medium]="selectedBubble.severity === 'medium'"
            [class.sev-low]="selectedBubble.severity === 'low'"
            [class.sev-info]="selectedBubble.severity === 'info'"
            (click)="$event.stopPropagation()">
            <!-- Header -->
            <div class="hp-popup-header">
              <div class="hp-popup-title-row">
                <mat-icon class="hp-popup-origin-icon">
                  {{ selectedBubble.origin === 'service' ? 'dns' : 'smart_toy' }}
                </mat-icon>
                <div class="hp-popup-title-stack">
                  <span class="hp-popup-title">{{ selectedBubble.label }}</span>
                  <span class="hp-popup-subtitle">
                    {{ selectedBubble.origin === 'service' ? 'Service / App' : 'Agent Flow' }}
                  </span>
                </div>
                <span class="hp-popup-sev-badge" [class]="'sev-badge-' + selectedBubble.severity">
                  {{ selectedBubble.severity }}
                </span>
              </div>
              <button class="hp-popup-close" (click)="closeBubble()">
                <mat-icon>close</mat-icon>
              </button>
            </div>
            <!-- ── Agent execution detail ──────────────────────────────────────── -->
            @if (selectedBubble.origin === 'agent' && asExecution(selectedBubble.detail); as exec) {
              <div class="hp-popup-body">
                <!-- Status + type -->
                <div class="hp-popup-row">
                  <span class="hp-popup-lbl">Status</span>
                  <span class="hp-popup-val">
                    <span class="hp-popup-status-chip" [class]="'chip-' + exec.status.toLowerCase()">
                      {{ exec.status }}
                    </span>
                  </span>
                </div>
                @if (exec.flowType) {
                  <div class="hp-popup-row">
                    <span class="hp-popup-lbl">Flow type</span>
                    <span class="hp-popup-val">{{ exec.flowType }}</span>
                  </div>
                }
                @if (exec.flowDescription) {
                  <div class="hp-popup-row">
                    <span class="hp-popup-lbl">Description</span>
                    <span class="hp-popup-val">{{ exec.flowDescription }}</span>
                  </div>
                }
                <!-- Time window -->
                <div class="hp-popup-row">
                  <span class="hp-popup-lbl">Window</span>
                  <span class="hp-popup-val hp-popup-mono">
                    {{ exec.windowFrom | date:'yyyy-MM-dd HH:mm:ss' }}
                    → {{ exec.windowTo | date:'HH:mm:ss' }}
                  </span>
                </div>
                <div class="hp-popup-row">
                  <span class="hp-popup-lbl">Executed at</span>
                  <span class="hp-popup-val hp-popup-mono">{{ exec.executedAt | date:'yyyy-MM-dd HH:mm:ss' }}</span>
                </div>
                <div class="hp-popup-row">
                  <span class="hp-popup-lbl">Log lines</span>
                  <span class="hp-popup-val">{{ exec.logLineCount | number }}</span>
                </div>
                @if (exec.llmDurationMs) {
                  <div class="hp-popup-row">
                    <span class="hp-popup-lbl">LLM time</span>
                    <span class="hp-popup-val">{{ exec.llmDurationMs | number }} ms</span>
                  </div>
                }
                <!-- Summary -->
                @if (exec.summary) {
                  <div class="hp-popup-section">
                    <div class="hp-popup-section-title">
                      <mat-icon>summarize</mat-icon> Summary
                    </div>
                    <div class="hp-popup-text">{{ exec.summary }}</div>
                  </div>
                }
                <!-- Findings -->
                @if (exec.findings && exec.findings.length > 0) {
                  <div class="hp-popup-section">
                    <div class="hp-popup-section-title">
                      <mat-icon>report_problem</mat-icon> Findings ({{ exec.findings.length }})
                    </div>
                    @for (f of exec.findings; track f) {
                      <div class="hp-popup-finding"
                        [class]="'finding-' + f.severity">
                        <div class="hp-popup-finding-header">
                          <span class="hp-popup-sev-badge" [class]="'sev-badge-' + f.severity">{{ f.severity }}</span>
                          <span class="hp-popup-finding-desc">{{ f.description }}</span>
                        </div>
                        @if (f.evidence) {
                          <div class="hp-popup-evidence">
                            <mat-icon style="font-size:11px;height:11px;width:11px;">code</mat-icon>
                            {{ f.evidence }}
                          </div>
                        }
                      </div>
                    }
                  </div>
                }
                <!-- Error message -->
                @if (exec.errorMessage) {
                  <div class="hp-popup-section">
                    <div class="hp-popup-section-title">
                      <mat-icon>error</mat-icon> Error
                    </div>
                    <div class="hp-popup-text hp-popup-error">{{ exec.errorMessage }}</div>
                  </div>
                }
              </div>
            }
            <!-- ── Service detail ──────────────────────────────────────────────── -->
            @if (selectedBubble.origin === 'service' && asSource(selectedBubble.detail); as src) {
              <div class="hp-popup-body">
                <!-- Context -->
                @if (src.sourceContext) {
                  <div class="hp-popup-row">
                    <span class="hp-popup-lbl">Namespace</span>
                    <span class="hp-popup-val">{{ src.sourceContext }}</span>
                  </div>
                }
                <!-- State + vitality -->
                <div class="hp-popup-row">
                  <span class="hp-popup-lbl">State</span>
                  <span class="hp-popup-val">
                    <span class="hp-lb-state-badge" [class]="'state-' + src.state.toLowerCase()">{{ src.state }}</span>
                  </span>
                </div>
                <div class="hp-popup-row">
                  <span class="hp-popup-lbl">Vitality</span>
                  <span class="hp-popup-val">
                    <div class="hp-popup-vitality-bar">
                      <div class="hp-popup-vitality-fill" [style.width.%]="src.vitality"
                        [class.vit-high]="src.vitality >= 70"
                        [class.vit-mid]="src.vitality >= 40 && src.vitality < 70"
                      [class.vit-low]="src.vitality < 40"></div>
                    </div>
                    <span class="hp-popup-vitality-num">{{ src.vitality }}/100</span>
                  </span>
                </div>
                <!-- Log stats -->
                <div class="hp-popup-row">
                  <span class="hp-popup-lbl">Error lines</span>
                  <span class="hp-popup-val hp-popup-error-count">{{ src.errorLogLines | number }}</span>
                </div>
                <div class="hp-popup-row">
                  <span class="hp-popup-lbl">Total lines</span>
                  <span class="hp-popup-val">{{ src.totalLogLines | number }}</span>
                </div>
                <div class="hp-popup-row">
                  <span class="hp-popup-lbl">Anomaly windows</span>
                  <span class="hp-popup-val">{{ src.anomalyWindowCount }} / {{ src.totalWindowCount }}</span>
                </div>
                @if (src.maxSeverityRecent) {
                  <div class="hp-popup-row">
                    <span class="hp-popup-lbl">Max severity</span>
                    <span class="hp-popup-val">
                      <span class="hp-popup-sev-badge" [class]="'sev-badge-' + src.maxSeverityRecent.toLowerCase()">
                        {{ src.maxSeverityRecent }}
                      </span>
                    </span>
                  </div>
                }
                @if (src.lastSeenAt) {
                  <div class="hp-popup-row">
                    <span class="hp-popup-lbl">Last seen</span>
                    <span class="hp-popup-val hp-popup-mono">{{ src.lastSeenAt | date:'yyyy-MM-dd HH:mm:ss' }}</span>
                  </div>
                }
                @if (src.lastAnomalyAt) {
                  <div class="hp-popup-row">
                    <span class="hp-popup-lbl">Last anomaly</span>
                    <span class="hp-popup-val hp-popup-mono">{{ src.lastAnomalyAt | date:'yyyy-MM-dd HH:mm:ss' }}</span>
                  </div>
                }
                <!-- Last finding -->
                @if (src.lastFinding) {
                  <div class="hp-popup-section">
                    <div class="hp-popup-section-title">
                      <mat-icon>report_problem</mat-icon> Last Finding
                    </div>
                    <div class="hp-popup-text">{{ src.lastFinding }}</div>
                  </div>
                }
                <!-- Trend sparkline -->
                @if (src.trend && src.trend.length > 0) {
                  <div class="hp-popup-section">
                    <div class="hp-popup-section-title">
                      <mat-icon>show_chart</mat-icon> Trend (last {{ src.trend.length }} windows)
                    </div>
                    <div class="hp-popup-trend">
                      @for (t of src.trend; track t) {
                        <span class="hp-popup-trend-dot"
                          [class]="'trend-' + t"
                        [matTooltip]="t"></span>
                      }
                    </div>
                  </div>
                }
                <!-- Labels -->
                @if (src.labels && objectKeys(src.labels).length > 0) {
                  <div class="hp-popup-section">
                    <div class="hp-popup-section-title">
                      <mat-icon>label</mat-icon> Labels
                    </div>
                    <div class="hp-popup-labels">
                      @for (k of objectKeys(src.labels); track k) {
                        <span class="hp-popup-label-chip">
                          <span class="hp-popup-label-key">{{ k }}</span>
                          <span class="hp-popup-label-val">{{ src.labels![k] }}</span>
                        </span>
                      }
                    </div>
                  </div>
                }
              </div>
            }
            <!-- Fallback if no detail stored -->
            @if (!selectedBubble.detail) {
              <div class="hp-popup-body">
                <div class="hp-popup-section">
                  <div class="hp-popup-text">{{ selectedBubble.message }}</div>
                </div>
              </div>
            }
            <!-- ── LLM Analyze footer ──────────────────────────────────────────── -->
            <div class="hp-popup-llm-footer">
              <button class="hp-popup-llm-btn" (click)="analyzeBubble(selectedBubble)"
                matTooltip="Ask LLM to analyze this issue and suggest a solution. Result will appear in AI Tasks screen.">
                <mat-icon>psychology</mat-icon>
                <span>LLM Analyze</span>
                <mat-icon style="font-size:14px;height:14px;width:14px;opacity:0.6">open_in_new</mat-icon>
              </button>
            </div>
          </div><!-- /hp-popup -->
        </div>
        }<!-- /hp-popup-overlay -->
    
      </div><!-- /hp-root -->
    `,
  styles: [`
    /* ── Root ─────────────────────────────────────────────────────────────────── */
    .hp-root {
      display: flex;
      flex-direction: column;
      height: calc(100vh - 64px);
      background: var(--space-void);
      overflow: hidden;
      font-family: 'Roboto', sans-serif;
    }

    /* ── Header ───────────────────────────────────────────────────────────────── */
    .hp-header {
      display: flex;
      align-items: center;
      justify-content: space-between;
      padding: 10px 20px;
      background: var(--space-deep);
      border-bottom: 1px solid var(--space-border);
      flex-shrink: 0;
    }
    .hp-header-left { display: flex; align-items: center; gap: 10px; }
    .hp-header-icon {
      color: #ef4444;
      font-size: 28px; height: 28px; width: 28px;
      animation: pulse-icon 2s ease-in-out infinite;
    }
    @keyframes pulse-icon {
      0%, 100% { opacity: 1; transform: scale(1); }
      50% { opacity: 0.7; transform: scale(1.15); }
    }
    .hp-title { font-size: 20px; font-weight: 700; color: var(--text-primary); letter-spacing: 1px; text-transform: uppercase; }
    .hp-subtitle { font-size: 12px; color: var(--text-secondary); margin-left: 4px; }
    .hp-header-right { display: flex; align-items: center; gap: 16px; }
    .hp-conn-badge {
      display: flex; align-items: center; gap: 6px;
      font-size: 12px; color: var(--text-secondary);
      padding: 4px 10px; border-radius: 12px;
      background: var(--space-surface); border: 1px solid var(--space-border);
    }
    .hp-conn-badge.connected { color: var(--status-up); border-color: var(--status-up); }
    .hp-conn-dot { width: 7px; height: 7px; border-radius: 50%; background: var(--text-muted); }
    .hp-conn-badge.connected .hp-conn-dot {
      background: var(--status-up);
      box-shadow: 0 0 6px var(--status-up);
      animation: blink-dot 1.5s ease-in-out infinite;
    }
    @keyframes blink-dot { 0%, 100% { opacity: 1; } 50% { opacity: 0.3; } }
    .hp-stat { font-size: 13px; color: var(--text-secondary); }

    /* ── Body ─────────────────────────────────────────────────────────────────── */
    .hp-body { display: flex; flex: 1; overflow: hidden; }

    /* ── Canvas ───────────────────────────────────────────────────────────────── */
    .hp-canvas {
      flex: 1;
      position: relative;
      overflow: hidden;
      background: radial-gradient(ellipse at 30% 40%, rgba(124,58,237,0.06) 0%, transparent 60%),
                  radial-gradient(ellipse at 70% 70%, rgba(59,130,246,0.04) 0%, transparent 50%),
                  var(--space-void);
    }
    .hp-stars { position: absolute; inset: 0; pointer-events: none; }
    .hp-star { position: absolute; border-radius: 50%; background: #fff; }

    .hp-canvas-empty {
      position: absolute; inset: 0;
      display: flex; flex-direction: column; align-items: center; justify-content: center;
      gap: 10px; color: var(--text-muted); font-size: 15px; pointer-events: none;
    }
    .hp-canvas-empty mat-icon { font-size: 48px; height: 48px; width: 48px; opacity: 0.3; }
    .hp-canvas-empty-sub { font-size: 12px; color: var(--text-muted); opacity: 0.6; }
    .spin { animation: spin 2s linear infinite; }
    @keyframes spin { from { transform: rotate(0deg); } to { transform: rotate(360deg); } }

    /* ── Bubbles ──────────────────────────────────────────────────────────────── */
    .hp-bubble {
      position: absolute;
      border-radius: 50%;
      display: flex; align-items: center; justify-content: center;
      cursor: pointer;
      transform: translate(-50%, -50%);
      /* All visual properties animate smoothly when state changes.
         Motion only happens when data changes — not on every frame. */
      transition:
        left       0.6s cubic-bezier(.4, 0, .2, 1),
        top        0.6s cubic-bezier(.4, 0, .2, 1),
        width      0.6s cubic-bezier(.4, 0, .2, 1),
        height     0.6s cubic-bezier(.4, 0, .2, 1),
        background 0.6s ease,
        box-shadow 0.6s ease;
    }
    /* Severity-escalation pulse — fires once per escalation, then class is removed */
    .hp-bubble.pulse { animation: bubble-pulse 0.85s ease-out; }
    @keyframes bubble-pulse {
      0%   { transform: translate(-50%, -50%) scale(1); }
      40%  { transform: translate(-50%, -50%) scale(1.3); }
      100% { transform: translate(-50%, -50%) scale(1); }
    }
    /* Service bubbles get a dashed border to distinguish from agent bubbles */
    .hp-bubble.origin-service { border-style: dashed !important; }

    .hp-bubble.sev-critical {
      background: radial-gradient(circle at 35% 35%, rgba(239,68,68,0.9), rgba(185,28,28,0.7));
      border: 2px solid rgba(239,68,68,0.8);
      box-shadow: 0 0 20px rgba(239,68,68,0.5), 0 0 40px rgba(239,68,68,0.2), inset 0 0 20px rgba(255,255,255,0.05);
    }
    .hp-bubble.sev-high {
      background: radial-gradient(circle at 35% 35%, rgba(249,115,22,0.9), rgba(194,65,12,0.7));
      border: 2px solid rgba(249,115,22,0.8);
      box-shadow: 0 0 16px rgba(249,115,22,0.5), 0 0 32px rgba(249,115,22,0.2), inset 0 0 16px rgba(255,255,255,0.05);
    }
    .hp-bubble.sev-medium {
      background: radial-gradient(circle at 35% 35%, rgba(234,179,8,0.9), rgba(161,98,7,0.7));
      border: 2px solid rgba(234,179,8,0.8);
      box-shadow: 0 0 14px rgba(234,179,8,0.4), 0 0 28px rgba(234,179,8,0.15), inset 0 0 14px rgba(255,255,255,0.05);
    }
    .hp-bubble.sev-low {
      background: radial-gradient(circle at 35% 35%, rgba(59,130,246,0.9), rgba(29,78,216,0.7));
      border: 2px solid rgba(59,130,246,0.7);
      box-shadow: 0 0 12px rgba(59,130,246,0.4), 0 0 24px rgba(59,130,246,0.15), inset 0 0 12px rgba(255,255,255,0.05);
    }
    .hp-bubble.sev-info {
      background: radial-gradient(circle at 35% 35%, rgba(20,184,166,0.9), rgba(15,118,110,0.7));
      border: 2px solid rgba(20,184,166,0.7);
      box-shadow: 0 0 10px rgba(20,184,166,0.4), 0 0 20px rgba(20,184,166,0.15), inset 0 0 10px rgba(255,255,255,0.05);
    }
    /* Ambient ring — calm indicator when bubble is steady */
    .hp-bubble-ring {
      position: absolute; inset: -6px; border-radius: 50%;
      border: 1px solid currentColor; opacity: 0.3;
      animation: ring-pulse 3s ease-in-out infinite;
      pointer-events: none;
    }
    @keyframes ring-pulse {
      0%, 100% { transform: scale(1); opacity: 0.3; }
      50% { transform: scale(1.06); opacity: 0.08; }
    }
    .hp-bubble-inner {
      display: flex; flex-direction: column; align-items: center; justify-content: center;
      text-align: center; padding: 6px; gap: 1px;
      width: 100%; height: 100%;
      overflow: hidden;
      box-sizing: border-box;
      /* Prevent inner content from ever pushing outside the circle */
      border-radius: 50%;
    }
    .hp-bubble-origin { color: rgba(255,255,255,0.55); margin-bottom: 1px; line-height: 1; }

    /* ── Label — adapts to bubble size ──────────────────────────────────────── */
    .hp-bubble-label {
      font-weight: 700; color: rgba(255,255,255,0.97);
      text-shadow: 0 1px 4px rgba(0,0,0,0.9), 0 0 8px rgba(0,0,0,0.6);
      line-height: 1.15;
      /* Truncate with ellipsis — never overflow */
      width: 80%; overflow: hidden; text-overflow: ellipsis; white-space: nowrap;
    }
    /* Small bubble (< 72 px): single tight line, larger relative font */
    .bubble-sm .hp-bubble-label { font-size: 10px; }
    /* Medium bubble (72–99 px) */
    .bubble-md .hp-bubble-label { font-size: 11px; white-space: normal; word-break: break-word; }
    /* Large bubble (≥ 100 px) */
    .bubble-lg .hp-bubble-label { font-size: 12px; white-space: normal; word-break: break-word; }

    .hp-bubble-msg {
      font-size: 9px; color: rgba(255,255,255,0.78);
      text-shadow: 0 1px 2px rgba(0,0,0,0.8); line-height: 1.3;
      width: 82%; overflow: hidden; text-overflow: ellipsis;
      display: -webkit-box; -webkit-line-clamp: 2; -webkit-box-orient: vertical;
    }
    .hp-bubble-sev {
      font-size: 8px; font-weight: 600; color: rgba(255,255,255,0.65);
      text-transform: uppercase; letter-spacing: 0.5px;
      text-shadow: 0 1px 2px rgba(0,0,0,0.8);
    }

    /* ── Right panel ──────────────────────────────────────────────────────────── */
    .hp-right-panel {
      width: 340px;
      flex-shrink: 0;
      background: var(--space-deep);
      border-left: 1px solid var(--space-border);
      display: flex;
      flex-direction: column;
      overflow: hidden;
    }

    /* ── Tabs ─────────────────────────────────────────────────────────────────── */
    .hp-tabs {
      display: flex;
      border-bottom: 1px solid var(--space-border);
      flex-shrink: 0;
    }
    .hp-tab {
      flex: 1;
      display: flex;
      align-items: center;
      justify-content: center;
      gap: 6px;
      padding: 10px 8px;
      background: transparent;
      border: none;
      border-bottom: 2px solid transparent;
      color: var(--text-secondary);
      font-size: 12px;
      font-weight: 500;
      cursor: pointer;
      transition: color 0.2s, border-color 0.2s, background 0.2s;
    }
    .hp-tab mat-icon { font-size: 16px; height: 16px; width: 16px; }
    .hp-tab:hover { background: rgba(255,255,255,0.03); color: var(--text-primary); }
    .hp-tab.active {
      color: var(--ring-amber);
      border-bottom-color: var(--ring-amber);
      background: rgba(200,146,42,0.05);
    }
    .hp-tab-badge {
      background: var(--ring-amber);
      color: #000;
      font-size: 10px;
      font-weight: 700;
      padding: 1px 5px;
      border-radius: 8px;
      min-width: 16px;
      text-align: center;
    }

    /* ── Bubble visibility toggles ────────────────────────────────────────────── */
    .hp-bubble-toggles {
      display: flex;
      align-items: center;
      gap: 6px;
      padding: 6px 10px;
      border-bottom: 1px solid var(--space-border);
      background: var(--space-bg);
      flex-shrink: 0;
    }
    .hp-bubble-toggles-label {
      font-size: 10px;
      color: var(--text-muted);
      text-transform: uppercase;
      letter-spacing: 0.5px;
      font-weight: 600;
      flex-shrink: 0;
    }
    .hp-bubble-toggle {
      display: flex;
      align-items: center;
      gap: 4px;
      padding: 4px 8px;
      background: var(--space-surface);
      border: 1px solid var(--space-border);
      border-radius: 6px;
      color: var(--text-muted);
      font-size: 11px;
      font-weight: 500;
      cursor: pointer;
      transition: all 0.2s ease;
      flex: 1;
      justify-content: center;
    }
    .hp-bubble-toggle mat-icon {
      font-size: 13px; height: 13px; width: 13px;
    }
    .hp-bubble-toggle:hover {
      background: rgba(255,255,255,0.05);
      color: var(--text-primary);
      border-color: rgba(255,255,255,0.15);
    }
    .hp-bubble-toggle.active {
      background: rgba(200,146,42,0.15);
      border-color: var(--ring-amber);
      color: var(--ring-amber);
    }
    .hp-bubble-toggle-count {
      font-size: 10px;
      font-weight: 700;
      background: rgba(255,255,255,0.1);
      padding: 0 4px;
      border-radius: 4px;
      min-width: 14px;
      text-align: center;
    }
    .hp-bubble-toggle.active .hp-bubble-toggle-count {
      background: rgba(200,146,42,0.3);
    }

    /* ── Leaderboard shared ───────────────────────────────────────────────────── */
    .hp-lb-header {
      display: flex; align-items: center; gap: 8px;
      padding: 12px 16px;
      font-size: 13px; font-weight: 600; color: var(--text-primary);
      border-bottom: 1px solid var(--space-border);
      background: var(--space-surface);
      flex-shrink: 0;
    }
    .hp-lb-header mat-icon { color: var(--ring-amber); font-size: 18px; height: 18px; width: 18px; }
    .hp-lb-header-sub { font-size: 10px; color: var(--text-muted); font-weight: 400; margin-left: 2px; }

    /* ── Leaderboard filter ───────────────────────────────────────────────────── */
    .hp-lb-filter {
      display: flex;
      align-items: center;
      gap: 6px;
      padding: 6px 12px;
      border-bottom: 1px solid var(--space-border);
      background: var(--space-bg);
      flex-shrink: 0;
    }
    .hp-lb-filter mat-icon {
      font-size: 16px; height: 16px; width: 16px;
      color: var(--text-muted);
      flex-shrink: 0;
    }
    .hp-lb-filter-input {
      flex: 1;
      background: transparent;
      border: none;
      outline: none;
      color: var(--text-primary);
      font-size: 12px;
      font-family: inherit;
    }
    .hp-lb-filter-input::placeholder { color: var(--text-muted); }
    .hp-lb-filter-clear {
      background: transparent;
      border: none;
      cursor: pointer;
      padding: 0;
      display: flex;
      align-items: center;
      color: var(--text-muted);
    }
    .hp-lb-filter-clear:hover { color: var(--text-primary); }
    .hp-lb-filter-clear mat-icon { font-size: 14px; height: 14px; width: 14px; }
    .hp-lb-toggle-all {
      display: inline-flex; align-items: center; justify-content: center;
      background: rgba(255,255,255,0.05);
      border: 1px solid rgba(255,255,255,0.15);
      border-radius: 4px;
      color: var(--text-muted);
      cursor: pointer;
      padding: 2px 5px;
      flex-shrink: 0;
      transition: all 0.15s ease;
    }
    .hp-lb-toggle-all mat-icon { font-size: 14px; height: 14px; width: 14px; }
    .hp-lb-toggle-all:hover {
      background: rgba(255,255,255,0.1);
      border-color: rgba(255,255,255,0.3);
      color: var(--text-primary);
    }

    .hp-lb-empty {
      display: flex; flex-direction: column; align-items: center; justify-content: center;
      gap: 8px; padding: 40px 20px; color: var(--text-muted); font-size: 13px;
    }
    .hp-lb-empty mat-icon { font-size: 32px; height: 32px; width: 32px; opacity: 0.4; }

    .hp-lb-list { flex: 1; overflow-y: auto; padding: 6px 0; }
    .hp-lb-list::-webkit-scrollbar { width: 4px; }
    .hp-lb-list::-webkit-scrollbar-track { background: transparent; }
    .hp-lb-list::-webkit-scrollbar-thumb { background: var(--space-border); border-radius: 2px; }

    .hp-lb-entry {
      display: flex; align-items: flex-start; gap: 10px;
      padding: 9px 14px;
      border-bottom: 1px solid rgba(36,48,80,0.5);
      transition: background 0.2s ease;
      animation: lb-slide-in 0.4s cubic-bezier(0.34,1.56,0.64,1) forwards;
      cursor: pointer;
    }
    @keyframes lb-slide-in {
      from { transform: translateX(30px); opacity: 0; }
      to   { transform: translateX(0); opacity: 1; }
    }
    .hp-lb-entry:hover { background: rgba(255,255,255,0.06); }
    .hp-lb-entry.rank-1 { background: rgba(239,68,68,0.06); }
    .hp-lb-entry.rank-2 { background: rgba(249,115,22,0.04); }
    .hp-lb-entry.rank-3 { background: rgba(234,179,8,0.03); }

    .hp-lb-rank {
      width: 28px; flex-shrink: 0;
      display: flex; align-items: center; justify-content: center; padding-top: 2px;
    }
    .medal { font-size: 18px; }
    .rank-num { font-size: 12px; font-weight: 600; color: var(--text-muted); width: 20px; text-align: center; }

    .hp-lb-content { flex: 1; min-width: 0; }
    .hp-lb-name-row {
      display: flex; align-items: baseline; justify-content: space-between; gap: 6px; margin-bottom: 4px;
    }
    .hp-lb-name-stack { display: flex; flex-direction: column; min-width: 0; }
    .hp-lb-name {
      font-size: 12px; font-weight: 600; color: var(--text-primary);
      white-space: nowrap; overflow: hidden; text-overflow: ellipsis;
    }
    .hp-lb-context { font-size: 10px; color: var(--text-muted); white-space: nowrap; overflow: hidden; text-overflow: ellipsis; }
    .hp-lb-count { font-size: 16px; font-weight: 700; color: var(--ring-amber); flex-shrink: 0; }
    .hp-lb-entry.sev-critical .hp-lb-count { color: #ef4444; }
    .hp-lb-entry.sev-high .hp-lb-count { color: #f97316; }
    .hp-lb-entry.sev-medium .hp-lb-count { color: #eab308; }

    .hp-lb-bar-wrap { height: 4px; background: var(--space-border); border-radius: 2px; overflow: hidden; margin-bottom: 5px; }
    .hp-lb-bar { height: 100%; border-radius: 2px; background: var(--ring-amber); transition: width 0.6s cubic-bezier(0.4,0,0.2,1); }
    .hp-lb-entry.sev-critical .hp-lb-bar { background: #ef4444; }
    .hp-lb-entry.sev-high .hp-lb-bar { background: #f97316; }
    .hp-lb-entry.sev-medium .hp-lb-bar { background: #eab308; }
    .hp-lb-entry.sev-low .hp-lb-bar { background: #3b82f6; }
    .hp-lb-entry.sev-info .hp-lb-bar { background: #14b8a6; }

    .hp-lb-meta { display: flex; align-items: center; gap: 5px; flex-wrap: wrap; }
    .hp-lb-sev-badge {
      font-size: 9px; font-weight: 600; text-transform: uppercase; letter-spacing: 0.5px;
      padding: 1px 5px; border-radius: 3px;
    }
    .sev-badge-critical { background: rgba(239,68,68,0.2); color: #ef4444; }
    .sev-badge-high { background: rgba(249,115,22,0.2); color: #f97316; }
    .sev-badge-medium { background: rgba(234,179,8,0.2); color: #eab308; }
    .sev-badge-low { background: rgba(59,130,246,0.2); color: #3b82f6; }
    .sev-badge-info { background: rgba(20,184,166,0.2); color: #14b8a6; }

    .hp-lb-state-badge {
      font-size: 9px; font-weight: 600; text-transform: uppercase; letter-spacing: 0.5px;
      padding: 1px 5px; border-radius: 3px;
    }
    .state-troubled { background: rgba(239,68,68,0.15); color: #ef4444; }
    .state-noisy { background: rgba(249,115,22,0.15); color: #f97316; }
    .state-alive { background: rgba(34,197,94,0.15); color: #22c55e; }
    .state-silent { background: rgba(107,114,128,0.15); color: #6b7280; }
    .state-unknown { background: rgba(107,114,128,0.1); color: #6b7280; }

    .hp-lb-anomaly {
      display: flex; align-items: center; gap: 2px;
      font-size: 9px; color: var(--text-muted);
    }
    .hp-lb-time { font-size: 10px; color: var(--text-muted); }

    /* ── Per-agent bubble toggle ──────────────────────────────────────────────── */
    .hp-agent-bubble-toggle {
      display: inline-flex; align-items: center; justify-content: center;
      background: transparent;
      border: 1px solid rgba(255,255,255,0.12);
      border-radius: 4px;
      color: var(--text-muted);
      cursor: pointer;
      padding: 1px 3px;
      margin-left: auto;
      transition: all 0.15s ease;
      opacity: 0.4;
      flex-shrink: 0;
    }
    .hp-agent-bubble-toggle mat-icon {
      font-size: 13px; height: 13px; width: 13px;
    }
    .hp-lb-entry:hover .hp-agent-bubble-toggle {
      opacity: 1;
    }
    .svc-entry:hover .hp-agent-bubble-toggle {
      opacity: 1;
    }
    .hp-agent-bubble-toggle:hover {
      background: rgba(255,255,255,0.08);
      border-color: rgba(255,255,255,0.15);
      color: var(--text-primary);
    }
    .hp-agent-bubble-toggle.hidden {
      opacity: 1;
      color: var(--text-muted);
      border-color: rgba(255,255,255,0.1);
      background: rgba(255,255,255,0.04);
    }
    .hp-lb-entry.agent-bubbles-hidden {
      opacity: 0.55;
    }
    .hp-lb-entry.agent-bubbles-hidden .hp-lb-bar {
      opacity: 0.4;
    }
    .hp-lb-entry.service-bubbles-hidden {
      opacity: 0.55;
    }
    .hp-lb-entry.service-bubbles-hidden .hp-lb-bar {
      opacity: 0.4;
    }

    .hp-lb-finding {
      font-size: 10px; color: var(--text-secondary); margin-top: 4px;
      line-height: 1.4; font-style: italic;
    }

    .hp-lb-footer {
      display: flex; border-top: 1px solid var(--space-border);
      background: var(--space-surface); flex-shrink: 0;
    }
    .hp-lb-stat {
      flex: 1; display: flex; flex-direction: column; align-items: center;
      padding: 10px 8px; border-right: 1px solid var(--space-border);
    }
    .hp-lb-stat:last-child { border-right: none; }
    .hp-lb-stat-val { font-size: 18px; font-weight: 700; color: var(--ring-amber); }
    .hp-lb-stat-lbl { font-size: 10px; color: var(--text-muted); text-transform: uppercase; letter-spacing: 0.5px; }

    /* ── Bubble selected ring ─────────────────────────────────────────────────── */
    .hp-bubble.selected {
      box-shadow: 0 0 0 3px rgba(255,255,255,0.8), 0 0 30px rgba(255,255,255,0.3) !important;
      z-index: 10;
    }
    .hp-bubble { cursor: pointer; }

    /* ── Popup overlay ────────────────────────────────────────────────────────── */
    .hp-popup-overlay {
      position: fixed;
      inset: 0;
      background: rgba(4,6,13,0.75);
      backdrop-filter: blur(4px);
      z-index: 1000;
      display: flex;
      align-items: center;
      justify-content: center;
      animation: overlay-in 0.2s ease-out;
    }
    @keyframes overlay-in { from { opacity: 0; } to { opacity: 1; } }

    .hp-popup {
      width: 560px;
      max-width: 95vw;
      max-height: 85vh;
      background: var(--space-surface);
      border: 1px solid var(--space-border-glow);
      border-radius: 12px;
      display: flex;
      flex-direction: column;
      overflow: hidden;
      animation: popup-in 0.25s cubic-bezier(0.34,1.56,0.64,1);
      box-shadow: 0 24px 80px rgba(0,0,0,0.6), 0 0 0 1px rgba(255,255,255,0.05);
    }
    @keyframes popup-in {
      from { transform: scale(0.85); opacity: 0; }
      to   { transform: scale(1); opacity: 1; }
    }
    .hp-popup.sev-critical { border-color: rgba(239,68,68,0.6); box-shadow: 0 24px 80px rgba(0,0,0,0.6), 0 0 30px rgba(239,68,68,0.2); }
    .hp-popup.sev-high { border-color: rgba(249,115,22,0.6); box-shadow: 0 24px 80px rgba(0,0,0,0.6), 0 0 30px rgba(249,115,22,0.2); }
    .hp-popup.sev-medium { border-color: rgba(234,179,8,0.5); box-shadow: 0 24px 80px rgba(0,0,0,0.6), 0 0 20px rgba(234,179,8,0.15); }
    .hp-popup.sev-low { border-color: rgba(59,130,246,0.5); }
    .hp-popup.sev-info { border-color: rgba(20,184,166,0.5); }

    .hp-popup-header {
      display: flex;
      align-items: flex-start;
      justify-content: space-between;
      padding: 16px 20px 14px;
      border-bottom: 1px solid var(--space-border);
      background: var(--space-elevated);
      flex-shrink: 0;
    }
    .hp-popup-title-row {
      display: flex;
      align-items: center;
      gap: 12px;
      flex: 1;
      min-width: 0;
    }
    .hp-popup-origin-icon {
      font-size: 24px; height: 24px; width: 24px;
      color: var(--ring-amber);
      flex-shrink: 0;
    }
    .hp-popup-title-stack { display: flex; flex-direction: column; min-width: 0; }
    .hp-popup-title {
      font-size: 16px; font-weight: 700; color: var(--text-primary);
      white-space: nowrap; overflow: hidden; text-overflow: ellipsis;
    }
    .hp-popup-subtitle { font-size: 11px; color: var(--text-muted); }
    .hp-popup-close {
      background: transparent; border: none; cursor: pointer;
      color: var(--text-muted); padding: 4px; border-radius: 4px;
      display: flex; align-items: center; justify-content: center;
      flex-shrink: 0;
      transition: color 0.2s, background 0.2s;
    }
    .hp-popup-close:hover { color: var(--text-primary); background: rgba(255,255,255,0.05); }
    .hp-popup-close mat-icon { font-size: 20px; height: 20px; width: 20px; }

    .hp-popup-body {
      flex: 1;
      overflow-y: auto;
      padding: 16px 20px;
      display: flex;
      flex-direction: column;
      gap: 6px;
    }
    .hp-popup-body::-webkit-scrollbar { width: 4px; }
    .hp-popup-body::-webkit-scrollbar-track { background: transparent; }
    .hp-popup-body::-webkit-scrollbar-thumb { background: var(--space-border); border-radius: 2px; }

    .hp-popup-row {
      display: flex;
      align-items: baseline;
      gap: 10px;
      padding: 4px 0;
      border-bottom: 1px solid rgba(36,48,80,0.3);
    }
    .hp-popup-lbl {
      font-size: 11px; font-weight: 600; color: var(--text-muted);
      text-transform: uppercase; letter-spacing: 0.5px;
      min-width: 110px; flex-shrink: 0;
    }
    .hp-popup-val { font-size: 13px; color: var(--text-primary); }
    .hp-popup-mono { font-family: 'Roboto Mono', monospace; font-size: 12px; }
    .hp-popup-error-count { font-size: 16px; font-weight: 700; color: #ef4444; }

    .hp-popup-status-chip {
      font-size: 10px; font-weight: 700; text-transform: uppercase; letter-spacing: 0.5px;
      padding: 2px 8px; border-radius: 4px;
    }
    .chip-anomalies_found { background: rgba(249,115,22,0.2); color: #f97316; }
    .chip-error { background: rgba(239,68,68,0.2); color: #ef4444; }
    .chip-ok { background: rgba(34,197,94,0.2); color: #22c55e; }
    .chip-pending { background: rgba(107,114,128,0.2); color: #9ca3af; }
    .chip-no_logs { background: rgba(107,114,128,0.15); color: #6b7280; }

    .hp-popup-section {
      margin-top: 10px;
      background: var(--space-elevated);
      border-radius: 8px;
      padding: 12px 14px;
      border: 1px solid var(--space-border);
    }
    .hp-popup-section-title {
      display: flex; align-items: center; gap: 6px;
      font-size: 11px; font-weight: 600; color: var(--text-secondary);
      text-transform: uppercase; letter-spacing: 0.5px;
      margin-bottom: 8px;
    }
    .hp-popup-section-title mat-icon { font-size: 14px; height: 14px; width: 14px; color: var(--ring-amber); }
    .hp-popup-text { font-size: 13px; color: var(--text-primary); line-height: 1.6; }
    .hp-popup-error { color: #ef4444; font-family: monospace; font-size: 12px; }

    .hp-popup-finding {
      padding: 8px 10px;
      border-radius: 6px;
      margin-bottom: 6px;
      border-left: 3px solid var(--space-border);
    }
    .finding-critical { border-left-color: #ef4444; background: rgba(239,68,68,0.05); }
    .finding-high { border-left-color: #f97316; background: rgba(249,115,22,0.05); }
    .finding-medium { border-left-color: #eab308; background: rgba(234,179,8,0.05); }
    .finding-low { border-left-color: #3b82f6; background: rgba(59,130,246,0.05); }
    .hp-popup-finding-header { display: flex; align-items: flex-start; gap: 8px; margin-bottom: 4px; }
    .hp-popup-finding-desc { font-size: 13px; color: var(--text-primary); line-height: 1.5; }
    .hp-popup-evidence {
      display: flex; align-items: flex-start; gap: 4px;
      font-size: 11px; color: var(--text-secondary); font-family: monospace;
      background: rgba(0,0,0,0.2); padding: 4px 6px; border-radius: 4px;
      margin-top: 4px; word-break: break-all;
    }

    .hp-popup-vitality-bar {
      display: inline-block; width: 100px; height: 6px;
      background: var(--space-border); border-radius: 3px; overflow: hidden;
      vertical-align: middle; margin-right: 6px;
    }
    .hp-popup-vitality-fill { height: 100%; border-radius: 3px; transition: width 0.4s; }
    .vit-high { background: #22c55e; }
    .vit-mid { background: #eab308; }
    .vit-low { background: #ef4444; }
    .hp-popup-vitality-num { font-size: 12px; color: var(--text-secondary); }

    .hp-popup-trend {
      display: flex; gap: 4px; flex-wrap: wrap;
    }
    .hp-popup-trend-dot {
      width: 12px; height: 12px; border-radius: 50%;
      display: inline-block;
    }
    .trend-clean { background: #22c55e; }
    .trend-noisy { background: #f97316; }
    .trend-troubled { background: #ef4444; }
    .trend-silent { background: #6b7280; }

    .hp-popup-labels { display: flex; flex-wrap: wrap; gap: 6px; }
    .hp-popup-label-chip {
      display: flex; align-items: center; gap: 0;
      border-radius: 4px; overflow: hidden;
      font-size: 11px; border: 1px solid var(--space-border);
    }
    .hp-popup-label-key {
      background: var(--space-border); color: var(--text-muted);
      padding: 2px 6px; font-weight: 600;
    }
    .hp-popup-label-val {
      background: var(--space-elevated); color: var(--text-primary);
      padding: 2px 6px;
    }

    .hp-popup-sev-badge {
      font-size: 9px; font-weight: 600; text-transform: uppercase; letter-spacing: 0.5px;
      padding: 2px 6px; border-radius: 3px; flex-shrink: 0;
    }

    /* ── Popup LLM Analyze footer ─────────────────────────────────────────────── */
    .hp-popup-llm-footer {
      display: flex;
      align-items: center;
      justify-content: flex-end;
      padding: 10px 16px;
      border-top: 1px solid var(--space-border);
      background: var(--space-deep);
      flex-shrink: 0;
    }
    .hp-popup-llm-btn {
      display: flex; align-items: center; gap: 6px;
      padding: 7px 16px;
      background: linear-gradient(135deg, rgba(124,58,237,0.25), rgba(59,130,246,0.15));
      border: 1px solid rgba(124,58,237,0.45);
      border-radius: 8px;
      color: var(--nebula-purple);
      font-size: 13px; font-weight: 600;
      cursor: pointer;
      transition: all 0.2s ease;
    }
    .hp-popup-llm-btn:hover {
      background: linear-gradient(135deg, rgba(124,58,237,0.45), rgba(59,130,246,0.25));
      border-color: rgba(124,58,237,0.8);
      box-shadow: 0 0 16px rgba(124,58,237,0.3);
      color: #c4b5fd;
    }
    .hp-popup-llm-btn mat-icon { font-size: 18px; height: 18px; width: 18px; }

    /* ── LLM Summarize button ─────────────────────────────────────────────────── */
    .hp-summarize-btn {
      display: flex; align-items: center; gap: 6px;
      padding: 6px 14px;
      background: linear-gradient(135deg, rgba(124,58,237,0.3), rgba(59,130,246,0.2));
      border: 1px solid rgba(124,58,237,0.5);
      border-radius: 8px;
      color: var(--nebula-purple);
      font-size: 13px; font-weight: 600;
      cursor: pointer;
      transition: all 0.2s ease;
    }
    .hp-summarize-btn:hover:not(:disabled) {
      background: linear-gradient(135deg, rgba(124,58,237,0.5), rgba(59,130,246,0.3));
      border-color: rgba(124,58,237,0.8);
      box-shadow: 0 0 16px rgba(124,58,237,0.3);
      color: #c4b5fd;
    }
    .hp-summarize-btn:disabled { opacity: 0.4; cursor: not-allowed; }
    .hp-summarize-btn.loading { animation: pulse-btn 1.5s ease-in-out infinite; }
    @keyframes pulse-btn {
      0%, 100% { box-shadow: 0 0 8px rgba(124,58,237,0.3); }
      50% { box-shadow: 0 0 20px rgba(124,58,237,0.6); }
    }
    .hp-summarize-btn mat-icon { font-size: 18px; height: 18px; width: 18px; }

    /* ── LLM Analysis panel ───────────────────────────────────────────────────── */
    .hp-llm-panel {
      position: absolute;
      bottom: 0; left: 0; right: 340px;
      max-height: 45%;
      background: var(--space-deep);
      border-top: 2px solid rgba(124,58,237,0.6);
      border-right: 1px solid var(--space-border);
      display: flex; flex-direction: column;
      z-index: 50;
      animation: panel-slide-up 0.3s cubic-bezier(0.34,1.56,0.64,1);
      box-shadow: 0 -8px 32px rgba(124,58,237,0.15);
    }
    @keyframes panel-slide-up {
      from { transform: translateY(100%); opacity: 0; }
      to   { transform: translateY(0); opacity: 1; }
    }
    .hp-llm-panel-header {
      display: flex; align-items: center; justify-content: space-between;
      padding: 10px 16px;
      background: var(--space-elevated);
      border-bottom: 1px solid var(--space-border);
      flex-shrink: 0;
    }
    .hp-llm-panel-title {
      display: flex; align-items: center; gap: 8px;
      font-size: 13px; font-weight: 600; color: var(--nebula-purple);
    }
    .hp-llm-icon { font-size: 18px; height: 18px; width: 18px; }
    .hp-llm-status {
      font-size: 11px; color: var(--text-muted); font-weight: 400;
      font-style: italic; margin-left: 4px;
    }
    .hp-llm-panel-actions { display: flex; gap: 4px; }
    .hp-llm-close-btn {
      background: transparent; border: none; cursor: pointer;
      color: var(--text-muted); padding: 4px; border-radius: 4px;
      display: flex; align-items: center;
      transition: color 0.2s, background 0.2s;
    }
    .hp-llm-close-btn:hover { color: var(--text-primary); background: rgba(255,255,255,0.05); }
    .hp-llm-close-btn mat-icon { font-size: 18px; height: 18px; width: 18px; }

    .hp-llm-panel-body {
      flex: 1; overflow-y: auto; padding: 14px 16px;
      display: flex; flex-direction: column; gap: 10px;
    }
    .hp-llm-panel-body::-webkit-scrollbar { width: 4px; }
    .hp-llm-panel-body::-webkit-scrollbar-track { background: transparent; }
    .hp-llm-panel-body::-webkit-scrollbar-thumb { background: var(--space-border); border-radius: 2px; }

    .hp-llm-loading {
      display: flex; align-items: center; gap: 12px;
      color: var(--text-secondary); font-size: 13px; padding: 8px 0;
    }
    .hp-llm-dots {
      display: flex; gap: 4px;
    }
    .hp-llm-dots span {
      width: 8px; height: 8px; border-radius: 50%;
      background: var(--nebula-purple);
      animation: dot-bounce 1.4s ease-in-out infinite;
    }
    .hp-llm-dots span:nth-child(2) { animation-delay: 0.2s; }
    .hp-llm-dots span:nth-child(3) { animation-delay: 0.4s; }
    @keyframes dot-bounce {
      0%, 80%, 100% { transform: scale(0.6); opacity: 0.4; }
      40% { transform: scale(1); opacity: 1; }
    }

    .hp-llm-result { flex: 1; }
    .hp-llm-result-text {
      font-size: 13px; color: var(--text-primary); line-height: 1.7;
      word-break: break-word;
    }
    /* Style markdown-like output */
    .hp-llm-result-text strong { color: var(--ring-amber); font-weight: 700; }
    .hp-llm-result-text em { color: var(--nebula-cyan); font-style: normal; font-weight: 600; }
    .llm-h1 {
      font-size: 15px; font-weight: 700; color: var(--nebula-purple);
      text-transform: uppercase; letter-spacing: 0.5px;
      margin: 12px 0 4px; padding-bottom: 3px;
      border-bottom: 1px solid rgba(124,58,237,0.4);
    }
    .llm-h2 {
      font-size: 13px; font-weight: 700; color: var(--nebula-purple);
      text-transform: uppercase; letter-spacing: 0.5px;
      margin: 10px 0 4px; padding-bottom: 3px;
      border-bottom: 1px solid rgba(124,58,237,0.3);
    }
    .llm-h3 {
      font-size: 12px; font-weight: 700; color: var(--ring-amber);
      text-transform: uppercase; letter-spacing: 0.4px;
      margin: 8px 0 3px;
    }
    .llm-h4 {
      font-size: 12px; font-weight: 600; color: var(--text-primary);
      margin: 6px 0 2px;
    }
    .llm-li {
      padding: 2px 0 2px 12px;
      color: var(--text-primary);
    }
    .llm-code {
      font-family: monospace; font-size: 11px;
      background: rgba(255,255,255,0.08); color: var(--nebula-cyan);
      padding: 1px 4px; border-radius: 3px;
    }
    /* Markdown table */
    .llm-table {
      border-collapse: collapse;
      width: 100%;
      margin: 8px 0;
      font-size: 12px;
    }
    .llm-table th {
      background: rgba(124,58,237,0.2);
      color: var(--nebula-purple);
      font-weight: 700;
      text-align: left;
      padding: 5px 10px;
      border: 1px solid rgba(124,58,237,0.3);
      white-space: nowrap;
    }
    .llm-table td {
      padding: 4px 10px;
      border: 1px solid rgba(255,255,255,0.08);
      color: var(--text-primary);
      vertical-align: top;
    }
    .llm-table tr:nth-child(even) td {
      background: rgba(255,255,255,0.03);
    }
    .llm-table tr:hover td {
      background: rgba(124,58,237,0.08);
    }

    .hp-llm-error {
      display: flex; align-items: center; gap: 8px;
      color: #ef4444; font-size: 13px;
      background: rgba(239,68,68,0.1); padding: 10px 12px; border-radius: 6px;
      border: 1px solid rgba(239,68,68,0.3);
    }
    .hp-llm-error mat-icon { font-size: 18px; height: 18px; width: 18px; flex-shrink: 0; }

    .hp-llm-context-info {
      display: flex; align-items: center; gap: 6px;
      font-size: 11px; color: var(--text-muted);
      border-top: 1px solid var(--space-border); padding-top: 8px; margin-top: 4px;
    }
    .hp-llm-context-info mat-icon { font-size: 14px; height: 14px; width: 14px; }
  `],
})
export class HitparadeComponent implements OnInit, OnDestroy {

  // ── State ──────────────────────────────────────────────────────────────────

  connected = false;
  activeTab: 'agents' | 'services' = 'services';

  bubbles: HitBubble[] = [];
  stars: { x: number; y: number; r: number; o: number }[] = [];

  /** Currently selected bubble for the detail popup */
  selectedBubble: HitBubble | null = null;

  // Bubble visibility toggles
  showAgentBubbles = true;
  showServiceBubbles = true;

  /** Set of agent keys whose bubbles are hidden individually */
  hiddenAgentKeys = new Set<string>();

  /** Set of service keys whose bubbles are hidden individually */
  hiddenServiceKeys = new Set<string>();

  private isServiceBubbleVisible(b: HitBubble, serviceQ: string): boolean {
    if (!this.showServiceBubbles) return false;
    if (this.hiddenServiceKeys.has(b.label)) return false;
    if (serviceQ && !b.label.toLowerCase().includes(serviceQ)) return false;
    return true;
  }

  private isAgentBubbleVisible(b: HitBubble, agentQ: string): boolean {
    if (!this.showAgentBubbles) return false;
    const bubbleKey = b.label.toLowerCase().replace(/\s+/g, '-');
    if (this.hiddenAgentKeys.has(bubbleKey)) return false;
    if (agentQ && !b.label.toLowerCase().includes(agentQ) && !bubbleKey.includes(agentQ)) return false;
    return true;
  }

  /** Bubbles filtered by visibility toggles (used in the canvas template) */
  get visibleBubbles(): HitBubble[] {
    const agentQ = this.agentFilter.trim().toLowerCase();
    const serviceQ = this.serviceFilter.trim().toLowerCase();

    return this.bubbles.filter(b => {
      if (b.origin === 'service') return this.isServiceBubbleVisible(b, serviceQ);
      if (b.origin === 'agent') return this.isAgentBubbleVisible(b, agentQ);
      return true;
    });
  }

  get agentBubbleCount(): number {
    return this.bubbles.filter(b => b.origin === 'agent').length;
  }

  get serviceBubbleCount(): number {
    return this.bubbles.filter(b => b.origin === 'service').length;
  }

  toggleAgentBubbles(key: string): void {
    if (this.hiddenAgentKeys.has(key)) {
      this.hiddenAgentKeys.delete(key);
    } else {
      this.hiddenAgentKeys.add(key);
    }
    // Force new Set reference so Angular detects the change
    this.hiddenAgentKeys = new Set(this.hiddenAgentKeys);
    this.cdr.markForCheck();
  }

  get allAgentBubblesHidden(): boolean {
    return this.agentLeaderboard.length > 0 &&
      this.agentLeaderboard.every(e => this.hiddenAgentKeys.has(e.key));
  }

  toggleAllAgentBubbles(): void {
    if (this.allAgentBubblesHidden) {
      // Show all: clear hidden set
      this.hiddenAgentKeys = new Set();
    } else {
      // Hide all: add every agent key
      this.hiddenAgentKeys = new Set(this.agentLeaderboard.map(e => e.key));
    }
    this.cdr.markForCheck();
  }

  toggleServiceBubbles(key: string): void {
    if (this.hiddenServiceKeys.has(key)) {
      this.hiddenServiceKeys.delete(key);
    } else {
      this.hiddenServiceKeys.add(key);
    }
    this.hiddenServiceKeys = new Set(this.hiddenServiceKeys);
    this.cdr.markForCheck();
  }

  get allServiceBubblesHidden(): boolean {
    return this.serviceLeaderboard.length > 0 &&
      this.serviceLeaderboard.every(e => this.hiddenServiceKeys.has(e.key));
  }

  toggleAllServiceBubbles(): void {
    if (this.allServiceBubblesHidden) {
      this.hiddenServiceKeys = new Set();
    } else {
      this.hiddenServiceKeys = new Set(this.serviceLeaderboard.map(e => e.key));
    }
    this.cdr.markForCheck();
  }

  // Agent leaderboard (from SSE)
  agentLeaderboard: AgentHitEntry[] = [];
  totalAgentHits = 0;
  agentCriticalCount = 0;

  // Service leaderboard (from environment-summary REST poll)
  serviceLeaderboard: ServiceHitEntry[] = [];
  totalServiceErrors = 0;
  troubledCount = 0;

  // Filter state
  agentFilter = '';
  serviceFilter = '';

  get filteredAgentLeaderboard(): AgentHitEntry[] {
    const q = this.agentFilter.trim().toLowerCase();
    if (!q) return this.agentLeaderboard;
    return this.agentLeaderboard.filter(e =>
      e.label.toLowerCase().includes(q) || e.key.toLowerCase().includes(q)
    );
  }

  get filteredServiceLeaderboard(): ServiceHitEntry[] {
    const q = this.serviceFilter.trim().toLowerCase();
    if (!q) return this.serviceLeaderboard;
    return this.serviceLeaderboard.filter(s =>
      s.label.toLowerCase().includes(q) ||
      (s.context ?? '').toLowerCase().includes(q)
    );
  }

  // LLM Summarize state
  llmLoading = false;
  llmPanelOpen = false;
  llmResult = '';
  llmResultHtml: SafeHtml = '';
  llmError = '';
  llmStatusMsg = '';
  llmContextSummary = '';

  // ── Internals ──────────────────────────────────────────────────────────────

  private eventSource: EventSource | null = null;
  private readonly agentHitCounts = new Map<string, AgentHitEntry>();
  private envPollSub: Subscription | null = null;

  /** Persistent store: one bubble per entity, keyed by stable entity key. */
  private readonly bubblesByKey = new Map<string, HitBubble>();
  /** Registered service keys (for deterministic slot computation). */
  private readonly serviceEntityKeys = new Set<string>();
  /** Registered agent keys (for deterministic slot computation). */
  private readonly agentEntityKeys = new Set<string>();

  constructor(
    private readonly cdr: ChangeDetectorRef,
    private readonly zone: NgZone,
    private readonly http: HttpClient,
    private readonly sanitizer: DomSanitizer,
    private readonly llmTaskService: LlmTaskService,
    private readonly router: Router,
    private readonly route: ActivatedRoute,
    private readonly dialog: MatDialog,
  ) {}

  ngOnInit(): void {
    this.generateStars();
    this.connectSSE();
    this.startEnvPoll();
    this.route.queryParamMap.subscribe(params => {
      const flow = params.get('flow');
      if (flow) {
        this.agentFilter = flow;
        this.activeTab = 'agents';
        this.cdr.markForCheck();
      }
    });
  }

  ngOnDestroy(): void {
    this.eventSource?.close();
    this.envPollSub?.unsubscribe();
  }

  // ── SSE (agent executions) ─────────────────────────────────────────────────

  private connectSSE(): void {
    const es = new EventSource('/api/agents/executions/stream');
    this.eventSource = es;

    es.addEventListener('execution', (ev: MessageEvent) => {
      this.zone.run(() => {
        try {
          const exec: FlowExecution = JSON.parse(ev.data);
          this.connected = true;
          this.processExecution(exec);
          this.cdr.markForCheck();
        } catch (e) {
          console.warn('[Hitparade] parse error', e);
        }
      });
    });

    es.addEventListener('heartbeat', () => {
      this.zone.run(() => { this.connected = true; this.cdr.markForCheck(); });
    });

    es.onerror = () => {
      this.zone.run(() => { this.connected = false; this.cdr.markForCheck(); });
      es.close();
      this.eventSource = null;
      setTimeout(() => this.connectSSE(), 5000);
    };
  }

  private processExecution(exec: FlowExecution): void {
    if (exec.status !== 'ANOMALIES_FOUND' && exec.status !== 'ERROR') return;

    const severity = this.deriveSeverityFromExec(exec);
    const label = this.deriveLabel(exec);
    const message = this.deriveMessage(exec);
    const key = label.toLowerCase().replace(/\s+/g, '-');

    // Update leaderboard first so the count is current when passed to upsertBubble
    this.updateAgentLeaderboard(key, label, severity, exec);
    const entry = this.agentHitCounts.get(key);
    const count = entry?.count ?? 1;

    this.upsertBubble(key, label, message, severity, 'agent', count, exec);
  }

  // ── Environment summary poll (services) ────────────────────────────────────

  private startEnvPoll(): void {
    this.envPollSub = interval(30_000).pipe(
      startWith(0),
      switchMap(() => this.http.get<EnvironmentSummary>('/api/agents/environment-summary')),
    ).subscribe({
      next: (summary) => {
        this.zone.run(() => {
          this.processEnvironmentSummary(summary);
          this.cdr.markForCheck();
        });
      },
      error: (err) => console.warn('[Hitparade] env-summary poll error', err),
    });
  }

  private processEnvironmentSummary(summary: EnvironmentSummary): void {
    if (!summary?.sources) return;

    // Build service leaderboard: sort by errorLogLines desc, only include sources with errors
    const withErrors = summary.sources
      .filter(s => s.errorLogLines > 0 || s.anomalyWindowCount > 0 || s.state === 'TROUBLED' || s.state === 'NOISY')
      .sort((a, b) => b.errorLogLines - a.errorLogLines || b.anomalyWindowCount - a.anomalyWindowCount);

    this.serviceLeaderboard = withErrors.slice(0, 25).map(s => ({
      key: s.sourceName,
      label: s.sourceName,
      context: s.sourceContext,
      errorLogLines: s.errorLogLines,
      anomalyWindowCount: s.anomalyWindowCount,
      totalWindowCount: s.totalWindowCount,
      state: s.state,
      severity: this.deriveSeverityFromSource(s),
      lastFinding: s.lastFinding,
      vitality: s.vitality,
      detail: s,
    }));

    this.totalServiceErrors = summary.sources.reduce((sum, s) => sum + s.errorLogLines, 0);
    this.troubledCount = summary.troubledCount;

    // Upsert a persistent bubble for every known source.
    // Healthy services become small calm dots; troubled ones grow and change colour.
    for (const src of summary.sources) {
      const key = `svc-${src.sourceName}`;
      const sev = this.deriveSeverityFromSource(src);
      const msg = src.lastFinding ?? `${src.errorLogLines} error lines · ${src.state}`;
      const count = Math.max(1, src.errorLogLines);
      this.upsertBubble(key, src.sourceName, msg, sev, 'service', count, src);
    }
  }

  // ── Severity helpers ───────────────────────────────────────────────────────

  private deriveSeverityFromExec(exec: FlowExecution): Severity {
    if (!exec.findings || exec.findings.length === 0) {
      return exec.status === 'ERROR' ? 'high' : 'medium';
    }
    const order: FlowFinding['severity'][] = ['critical', 'high', 'medium', 'low'];
    for (const s of order) {
      if (exec.findings.some(f => f.severity === s)) return s;
    }
    return 'medium';
  }

  private deriveSeverityFromSource(src: LogSourceCard): Severity {
    const sev = src.maxSeverityRecent?.toLowerCase();
    if (sev === 'critical') return 'critical';
    if (sev === 'high') return 'high';
    if (sev === 'medium') return 'medium';
    if (sev === 'low') return 'low';
    if (src.state === 'TROUBLED') return 'high';
    if (src.state === 'NOISY') return 'medium';
    return 'info';
  }

  private deriveLabel(exec: FlowExecution): string {
    return exec.flowName
      .replace(/-?(errors?|anomal|check|monitor|flow|agent)$/i, '')
      .replaceAll('-', ' ')
      .trim() || exec.flowName;
  }

  private deriveMessage(exec: FlowExecution): string {
    if (exec.summary) return exec.summary;
    if (exec.findings && exec.findings.length > 0) return exec.findings[0].description;
    if (exec.errorMessage) return exec.errorMessage;
    return `${exec.status} in ${exec.flowName}`;
  }

  // ── Bubble management ──────────────────────────────────────────────────────

  /**
   * Returns a stable % {x, y} canvas position for the given entity key.
   * Services are placed in the left band, agents in the right band.
   * Within each group keys are sorted alphabetically so positions stay stable
   * as new entities appear — only minimal ripple-shift, animated by CSS transition.
   */
  private slotFor(key: string, origin: 'agent' | 'service'): { x: number; y: number } {
    const keys = [...(origin === 'service' ? this.serviceEntityKeys : this.agentEntityKeys)].sort();
    const idx = Math.max(0, keys.indexOf(key));
    const cols = 5;
    // Services occupy left band (cols 0–4), agents right band (cols 6–10)
    const groupOffsetCols = origin === 'service' ? 0 : 6;
    return {
      x: 10 + (groupOffsetCols + (idx % cols)) * 17,
      y: 12 + Math.floor(idx / cols) * 16,
    };
  }

  /**
   * Returns bubble diameter in px.
   * count = errorLogLines (services) or cumulative hit count (agents).
   * Log scale: min 56 px (label readable at 10 px font), max 160 px at 10 000+ events.
   */
  private sizeFor(count: number): number {
    return Math.round(56 + Math.log10(count + 1) * 26);
  }

  /**
   * Upsert: creates or updates a single persistent bubble for the entity.
   * When severity escalates the pulse counter is incremented, which triggers
   * the CSS pulse animation via [class.pulse] binding.
   */
  private upsertBubble(
    key: string,
    label: string,
    message: string,
    severity: Severity,
    origin: 'agent' | 'service',
    count: number,
    detail: FlowExecution | LogSourceCard | null,
  ): void {
    // Register the key before computing slot so slotFor() sees it
    (origin === 'service' ? this.serviceEntityKeys : this.agentEntityKeys).add(key);

    const slot = this.slotFor(key, origin);
    const size = this.sizeFor(count);
    const existing = this.bubblesByKey.get(key);
    const sevUp = !existing || SEV_RANK[severity] > SEV_RANK[existing.severity];

    const updated: HitBubble = {
      key, label, message, severity, origin, slot, size, detail,
      pulse: (existing?.pulse ?? 0) + (sevUp ? 1 : 0),
      changedAt: Date.now(),
    };

    this.bubblesByKey.set(key, updated);
    this.bubbles = [...this.bubblesByKey.values()];
    this.cdr.markForCheck();

    // Clear the pulse flag after the animation completes so it can fire again
    // on the next escalation. Must re-enter Angular zone.
    if (sevUp) {
      setTimeout(() => {
        this.zone.run(() => {
          const b = this.bubblesByKey.get(key);
          if (b) {
            this.bubblesByKey.set(key, { ...b, pulse: 0 });
            this.bubbles = [...this.bubblesByKey.values()];
            this.cdr.markForCheck();
          }
        });
      }, 900);
    }
  }

  // ── Agent leaderboard ──────────────────────────────────────────────────────

  private updateAgentLeaderboard(key: string, label: string, severity: Severity, exec?: FlowExecution): void {
    const existing = this.agentHitCounts.get(key);
    if (existing) {
      existing.count++;
      existing.lastSeen = Date.now();
      existing.lastExecution = exec;
      const sevRank = ['info', 'low', 'medium', 'high', 'critical'];
      if (sevRank.indexOf(severity) > sevRank.indexOf(existing.severity)) {
        existing.severity = severity;
      }
    } else {
      this.agentHitCounts.set(key, { key, label, count: 1, lastSeen: Date.now(), severity, lastExecution: exec });
    }

    const sorted = Array.from(this.agentHitCounts.values())
      .sort((a, b) => b.count - a.count || b.lastSeen - a.lastSeen)
      .slice(0, 20);
    this.agentLeaderboard = sorted;

    this.totalAgentHits = Array.from(this.agentHitCounts.values()).reduce((s, e) => s + e.count, 0);
    this.agentCriticalCount = Array.from(this.agentHitCounts.values())
      .filter(e => e.severity === 'critical').reduce((s, e) => s + e.count, 0);
  }

  // ── Helpers ────────────────────────────────────────────────────────────────

  private generateStars(): void {
    this.stars = Array.from({ length: 80 }, () => ({
      x: Math.random() * 100,  // NOSONAR typescript:S2245 – decorative starfield, no security concern
      y: Math.random() * 100,  // NOSONAR typescript:S2245 – decorative starfield, no security concern
      r: 0.5 + Math.random() * 1.5, // NOSONAR typescript:S2245 – decorative starfield, no security concern
      o: 0.1 + Math.random() * 0.5, // NOSONAR typescript:S2245 – decorative starfield, no security concern
    }));
  }

  agentBarWidth(count: number): number {
    const max = this.agentLeaderboard[0]?.count ?? 1;
    return Math.round((count / max) * 100);
  }

  serviceBarWidth(errorLines: number): number {
    const max = this.serviceLeaderboard[0]?.errorLogLines ?? 1;
    return Math.round((errorLines / max) * 100);
  }

  formatCount(n: number): string {
    if (n >= 1_000_000) return (n / 1_000_000).toFixed(1) + 'M';
    if (n >= 1_000) return (n / 1_000).toFixed(1) + 'k';
    return String(n);
  }

  timeAgo(ms: number): string {
    const diff = Date.now() - ms;
    if (diff < 60_000) return `${Math.round(diff / 1000)}s ago`;
    if (diff < 3_600_000) return `${Math.round(diff / 60_000)}m ago`;
    return `${Math.round(diff / 3_600_000)}h ago`;
  }

  confirmClearAll(): void {
    const ref = this.dialog.open(ConfirmClearDialogComponent, {
      data: { title: 'Clear all hits?', body: 'All current hits and leaderboard data will be removed. This cannot be undone.' } satisfies ConfirmClearData,
      width: '420px',
    });
    ref.afterClosed().subscribe((confirmed: boolean) => {
      if (confirmed) this.clearAll();
    });
  }

  clearAll(): void {
    this.bubbles = [];
    this.bubblesByKey.clear();
    this.serviceEntityKeys.clear();
    this.agentEntityKeys.clear();
    this.agentHitCounts.clear();
    this.agentLeaderboard = [];
    this.totalAgentHits = 0;
    this.agentCriticalCount = 0;
    this.hiddenAgentKeys = new Set();
    this.hiddenServiceKeys = new Set();
    this.cdr.markForCheck();
  }

  trackBubble(_: number, b: HitBubble): string { return b.key; }
  trackAgentEntry(_: number, e: AgentHitEntry): string { return e.key; }
  trackServiceEntry(_: number, e: ServiceHitEntry): string { return e.key; }

  // ── LLM Summarize ──────────────────────────────────────────────────────────

  summarize(): void {
    const prompt = this.buildSummarizePrompt();
    if (!prompt) return;

    const contextSummary = this.llmContextSummary;
    this.llmTaskService.submit(
      'Hit Parade – Global Summary',
      `${contextSummary || 'All visible hits & services'}`,
      prompt,
    );
    this.router.navigate(['/llm-requests']);
  }

  /** Analyze a specific bubble (service or agent) via LLM. */
  analyzeBubble(bubble: HitBubble): void {
    const prompt = this.buildBubbleAnalyzePrompt(bubble);
    if (!prompt) return;

    const context = bubble.origin === 'service'
      ? `Service: ${bubble.label} · ${bubble.severity}`
      : `Agent: ${bubble.label} · ${bubble.severity}`;

    this.llmTaskService.submit(
      `Analyze: ${bubble.label}`,
      context,
      prompt,
    );
    this.closeBubble();
    this.router.navigate(['/llm-requests']);
  }

  private buildBubbleAnalyzePrompt(bubble: HitBubble): string {
    const now = new Date().toISOString();

    if (bubble.origin === 'agent' && bubble.detail && 'flowName' in bubble.detail) {
      const exec = bubble.detail as FlowExecution;
      const findings = exec.findings?.map(f =>
        `  - [${f.severity.toUpperCase()}] ${f.description}${f.evidence ? '\n    Evidence: ' + f.evidence : ''}`
      ).join('\n') ?? '  (none)';

      return `You are an expert SRE and root cause analysis specialist.
Analyze the following agent flow execution anomaly and provide a detailed diagnosis.

TIMESTAMP: ${now}
FLOW NAME: ${exec.flowName}
FLOW TYPE: ${exec.flowType ?? 'unknown'}
STATUS: ${exec.status}
SEVERITY: ${bubble.severity}
WINDOW: ${exec.windowFrom} → ${exec.windowTo}
LOG LINES: ${exec.logLineCount}
LLM DURATION: ${exec.llmDurationMs ?? 'N/A'} ms

SUMMARY:
${exec.summary ?? '(none)'}

FINDINGS:
${findings}

ERROR MESSAGE:
${exec.errorMessage ?? '(none)'}

YOUR TASK:
1. **ROOT CAUSE**: What is the most likely root cause of this anomaly?
2. **IMPACT**: What is the potential impact on the system?
3. **SUGGESTED SOLUTION**: Provide specific, actionable steps to resolve this issue.
4. **PREVENTION**: How can this be prevented in the future?

Be concise, specific, and actionable.`;
    }

    if (bubble.origin === 'service' && bubble.detail && 'sourceName' in bubble.detail) {
      const src = bubble.detail as LogSourceCard;
      const labels = src.labels
        ? Object.entries(src.labels).map(([k, v]) => `  ${k}: ${v}`).join('\n')
        : '  (none)';

      return `You are an expert SRE and root cause analysis specialist.
Analyze the following service health data and provide a detailed diagnosis.

TIMESTAMP: ${now}
SERVICE: ${src.sourceName}
NAMESPACE: ${src.sourceContext ?? 'unknown'}
STATE: ${src.state}
SEVERITY: ${bubble.severity}
VITALITY: ${src.vitality}/100

METRICS:
  Error log lines: ${src.errorLogLines}
  Total log lines: ${src.totalLogLines}
  Anomaly windows: ${src.anomalyWindowCount} / ${src.totalWindowCount}
  Max severity (recent): ${src.maxSeverityRecent ?? 'unknown'}
  Last seen: ${src.lastSeenAt ?? 'unknown'}
  Last anomaly: ${src.lastAnomalyAt ?? 'unknown'}

LAST FINDING:
${src.lastFinding ?? '(none)'}

TREND (last ${src.trend?.length ?? 0} windows):
${src.trend?.join(', ') ?? '(none)'}

LABELS:
${labels}

YOUR TASK:
1. **ROOT CAUSE**: What is the most likely root cause of this service's issues?
2. **IMPACT**: What is the potential impact on dependent services?
3. **SUGGESTED SOLUTION**: Provide specific, actionable steps to resolve this issue.
4. **MONITORING**: What additional metrics or logs should be checked?

Be concise, specific, and actionable.`;
    }

    // Fallback for bubbles without detail
    return `You are an expert SRE. Analyze this error hit:
Service/Agent: ${bubble.label}
Severity: ${bubble.severity}
Message: ${bubble.message}
Origin: ${bubble.origin}

Provide root cause hypothesis and suggested solution.`;
  }

  closeLlmPanel(): void {
    this.llmPanelOpen = false;
    this.llmResult = '';
    this.llmResultHtml = '';
    this.llmError = '';
    this.llmStatusMsg = '';
    this.llmContextSummary = '';
    this.cdr.markForCheck();
  }

  private buildAgentPromptLines(visibleAgents: AgentHitEntry[]): string[] {
    const lines: string[] = [];
    for (const a of visibleAgents.slice(0, 15)) {
      lines.push(
        `  - Agent: "${a.label}" | Hits: ${a.count} | Severity: ${a.severity} | Last: ${this.timeAgo(a.lastSeen)}`
      );
    }
    return lines;
  }

  private buildServicePromptLines(visibleServices: ServiceHitEntry[]): string[] {
    const lines: string[] = [];
    for (const s of visibleServices.slice(0, 20)) {
      const finding = s.lastFinding ? ` | Finding: "${s.lastFinding.substring(0, 120)}"` : '';
      lines.push(
        `  - Service: "${s.label}"${s.context ? ' (' + s.context + ')' : ''} | ErrorLines: ${s.errorLogLines} | State: ${s.state} | Severity: ${s.severity} | AnomalyWindows: ${s.anomalyWindowCount}/${s.totalWindowCount}${finding}`
      );
    }
    return lines;
  }

  private buildBubblePromptLines(recentBubbles: HitBubble[]): string[] {
    const lines: string[] = [];
    for (const b of recentBubbles) {
      const age = Math.round((Date.now() - b.changedAt) / 1000);
      lines.push(
        `  - [${b.origin.toUpperCase()}] "${b.label}" | ${b.severity} | ${age}s ago | "${b.message.substring(0, 150)}"`
      );
    }
    return lines;
  }

  private buildFindingPromptLines(recentBubbles: HitBubble[]): string[] {
    const lines: string[] = [];
    const agentBubbles = recentBubbles
      .filter(b => b.origin === 'agent' && b.detail && 'flowName' in b.detail)
      .slice(0, 10);

    for (const b of agentBubbles) {
      const exec = b.detail as FlowExecution;
      if (exec.findings) {
        for (const f of exec.findings.slice(0, 3)) {
          lines.push(`  - Flow "${exec.flowName}" | ${f.severity}: ${f.description.substring(0, 200)}`);
        }
      }
      if (exec.summary) {
        lines.push(`  - Flow "${exec.flowName}" summary: ${exec.summary.substring(0, 200)}`);
      }
    }
    return lines;
  }

  private buildSummarizePrompt(): string {
    const now = new Date().toISOString();

    const visibleAgents = this.agentLeaderboard.filter(a =>
      this.showAgentBubbles && !this.hiddenAgentKeys.has(a.key)
    );
    const visibleServices = this.serviceLeaderboard.filter(s =>
      this.showServiceBubbles && !this.hiddenServiceKeys.has(s.key)
    );
    const recentBubbles = [...this.visibleBubbles]
      .sort((a, b) => b.changedAt - a.changedAt)
      .slice(0, 20);

    const agentLines = this.buildAgentPromptLines(visibleAgents);
    const svcLines = this.buildServicePromptLines(visibleServices);
    const bubbleLines = this.buildBubblePromptLines(recentBubbles);
    const findingLines = this.buildFindingPromptLines(recentBubbles);

    const criticalSvcs = visibleServices.filter(s => s.severity === 'critical').length;
    this.llmContextSummary = `Sent: ${visibleAgents.slice(0, 15).length} agents, ${visibleServices.slice(0, 20).length} services, ${recentBubbles.length} visible hits, ${findingLines.length} findings`;

    return `You are an expert SRE and root cause analysis specialist.
Analyze the following real-time error data from a Kubernetes/microservices environment.

TIMESTAMP: ${now}

## ENVIRONMENT OVERVIEW
- Total error log lines: ${this.totalServiceErrors.toLocaleString()}
- Critical severity services (visible): ${criticalSvcs}
- Troubled services: ${this.troubledCount}
- Active visible error bubbles: ${this.visibleBubbles.length}
- Agent hit count: ${this.totalAgentHits}

## TOP ERROR-PRODUCING AGENTS (by hit count)
${agentLines.length > 0 ? agentLines.join('\n') : '  (none)'}

## TOP OFFENDING SERVICES (by error log lines)
${svcLines.length > 0 ? svcLines.join('\n') : '  (none)'}

## ACTIVE ERROR HITS (most recent first)
${bubbleLines.length > 0 ? bubbleLines.join('\n') : '  (none)'}

## DETAILED FINDINGS FROM AGENT ANALYSIS
${findingLines.length > 0 ? findingLines.join('\n') : '  (none)'}

## YOUR TASK
Analyze this data and provide:

1. **ROOT CAUSE HYPOTHESIS**: What is the most likely root cause? Is there a single "sinner" service causing cascading failures?

2. **CORRELATIONS**: Find relationships between errors. Are multiple services failing because of a shared dependency (database, message broker, LLM service, auth service, network)?

3. **IMPACT CHAIN**: Which service likely failed first, and how did it propagate?

4. **TOP SUSPECTS**: List the top 3 most likely root-cause services/components with reasoning.

5. **RECOMMENDED ACTIONS**: What should the on-call engineer check first?

Be concise, specific, and actionable. Focus on finding root causes and correlations.`;
  }

  private formatLlmResponse(text: string): SafeHtml {
    // ── Step 1: process block-level elements (tables) line by line ──────────
    const lines = text.split('\n');
    const processedLines: string[] = [];
    let i = 0;

    while (i < lines.length) {
      const line = lines[i];

      // Detect start of a markdown table block (line starts with |)
      if (/^\s*\|/.test(line)) {
        const tableLines: string[] = [];
        while (i < lines.length && /^\s*\|/.test(lines[i])) {
          tableLines.push(lines[i]);
          i++;
        }
        processedLines.push(this.convertMarkdownTable(tableLines));
        continue;
      }

      processedLines.push(line);
      i++;
    }

    // ── Step 2: apply inline formatting ─────────────────────────────────────
    const html = processedLines.join('\n')
      .replace(/\*\*(.+?)\*\*/g, '<strong>$1</strong>')
      .replace(/(?<!\*)\*(?!\*)(.+?)(?<!\*)\*(?!\*)/g, '<em>$1</em>')
      .replace(/`([^`]+)`/g, '<code class="llm-code">$1</code>')
      .replace(/^#### (.+)$/gm, '<div class="llm-h4">$1</div>')
      .replace(/^### (.+)$/gm, '<div class="llm-h3">$1</div>')
      .replace(/^## (.+)$/gm, '<div class="llm-h2">$1</div>')
      .replace(/^# (.+)$/gm, '<div class="llm-h1">$1</div>')
      .replace(/^\d+\. (.+)$/gm, '<div class="llm-li">• $1</div>')
      .replace(/^[-•] (.+)$/gm, '<div class="llm-li">• $1</div>')
      .replaceAll('\n\n', '<br><br>')
      .replaceAll('\n', '<br>');

    const sanitized = DOMPurify.sanitize(html);
    return this.sanitizer.bypassSecurityTrustHtml(sanitized); // NOSONAR
  }

  /** Convert an array of markdown table lines into an HTML table string. */
  private convertMarkdownTable(lines: string[]): string {
    if (lines.length === 0) return '';

    // Parse a table row: split by | and trim cells
    const parseRow = (line: string): string[] =>
      line.replace(/^\s*\|/, '').replace(/\|\s*$/, '').split('|').map(c => c.trim());

    // Detect separator row (e.g. |---|---|)
    const isSeparator = (line: string): boolean => /^\s*\|[\s\-|:]+\|\s*$/.test(line);

    let html = '<table class="llm-table"><thead>';
    let inHead = true;

    for (const line of lines) {
      if (isSeparator(line)) {
        // Close thead, open tbody
        html += '</thead><tbody>';
        inHead = false;
        continue;
      }

      const cells = parseRow(line);
      const tag = inHead ? 'th' : 'td';
      html += '<tr>' + cells.map(c => `<${tag}>${c}</${tag}>`).join('') + '</tr>';
    }

    if (inHead) {
      // No separator found – treat everything as body
      html += '</thead><tbody>';
    }

    html += '</tbody></table>';
    return html;
  }

  // ── Popup ──────────────────────────────────────────────────────────────────

  openBubble(b: HitBubble): void {
    this.selectedBubble = b;
    this.cdr.markForCheck();
  }

  /** Opens the same detail popup from a leaderboard row as from a canvas bubble. */
  openEntry(origin: 'agent' | 'service', entry: AgentHitEntry | ServiceHitEntry): void {
    if (origin === 'agent') {
      const e = entry as AgentHitEntry;
      this.selectedBubble = {
        key: `lb-${e.key}`,
        label: e.label,
        message: e.lastExecution?.summary ?? `${e.count} hits`,
        severity: e.severity,
        origin: 'agent',
        slot: { x: 0, y: 0 },
        size: 0,
        pulse: 0,
        changedAt: e.lastSeen,
        detail: e.lastExecution ?? null,
      };
    } else {
      const s = entry as ServiceHitEntry;
      this.selectedBubble = {
        key: `lb-${s.key}`,
        label: s.label,
        message: s.lastFinding ?? `${s.errorLogLines} error lines · ${s.state}`,
        severity: s.severity,
        origin: 'service',
        slot: { x: 0, y: 0 },
        size: 0,
        pulse: 0,
        changedAt: Date.now(),
        detail: s.detail ?? null,
      };
    }
    this.cdr.markForCheck();
  }

  closeBubble(): void {
    this.selectedBubble = null;
    this.cdr.markForCheck();
  }

  /**
   * Type-narrowing helper for the template: returns the detail as FlowExecution
   * if it has a `flowName` property (agent bubble), otherwise null.
   */
  asExecution(detail: FlowExecution | LogSourceCard | null): FlowExecution | null {
    if (!detail) return null;
    return 'flowName' in detail ? (detail as FlowExecution) : null;
  }

  /**
   * Type-narrowing helper for the template: returns the detail as LogSourceCard
   * if it has a `sourceName` property (service bubble), otherwise null.
   */
  asSource(detail: FlowExecution | LogSourceCard | null): LogSourceCard | null {
    if (!detail) return null;
    return 'sourceName' in detail ? (detail as LogSourceCard) : null;
  }

  /** Expose Object.keys to the template. */
  objectKeys(obj: Record<string, string> | null | undefined): string[] {
    return obj ? Object.keys(obj) : [];
  }
}
