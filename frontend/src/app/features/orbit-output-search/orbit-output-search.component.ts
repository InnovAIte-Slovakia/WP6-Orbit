import {
  Component,
  OnDestroy,
  OnInit,
  ChangeDetectionStrategy,
  ChangeDetectorRef,
  ViewChild,
  ElementRef,
  AfterViewChecked,
} from '@angular/core';

import { AuthFetchService, SilentLoginRedirect } from '../../services/auth-fetch.service';
import { FormsModule } from '@angular/forms';
import { MatButtonModule } from '@angular/material/button';
import { MatIconModule } from '@angular/material/icon';
import { MatInputModule } from '@angular/material/input';
import { MatFormFieldModule } from '@angular/material/form-field';
import { MatProgressSpinnerModule } from '@angular/material/progress-spinner';
import { MatTooltipModule } from '@angular/material/tooltip';
import { MatSelectModule } from '@angular/material/select';
import { MatSnackBar, MatSnackBarModule } from '@angular/material/snack-bar';
import { AgentManagementService, AgentFlowDto } from '../../services/agent-management.service';

// ── Types ─────────────────────────────────────────────────────────────────────

type EventType = 'STATUS' | 'QUERIES' | 'LOG_LINES' | 'ANALYSIS' | 'ERROR';

interface LogLine {
  timestamp: string | null;
  level: string | null;
  message: string | null;
  source: string | null;
}

interface OrbitEvent {
  type: EventType;
  message?: string;
  queries?: string[];
  logLines?: LogLine[];
  analysis?: string;
}

// ── Component ─────────────────────────────────────────────────────────────────

@Component({
  selector: 'app-orbit-output-search',
  standalone: true,
  changeDetection: ChangeDetectionStrategy.OnPush,
  imports: [
    FormsModule,
    MatButtonModule,
    MatIconModule,
    MatInputModule,
    MatFormFieldModule,
    MatProgressSpinnerModule,
    MatTooltipModule,
    MatSelectModule,
    MatSnackBarModule
],
  template: `
<div class="page-container">

  <!-- ── Header ──────────────────────────────────────────────────────────── -->
  <div class="page-header">
    <div class="header-title">
      <mat-icon class="header-icon">satellite_alt</mat-icon>
      <div>
        <h1>Orbit Output Search</h1>
        <p class="header-sub">
          Search logs produced by the Orbit Agent itself (anomaly findings, flow executions).
          Filter by flow, level, or status – then optionally run LLM analysis on the results.
        </p>
      </div>
    </div>
  </div>

  <!-- ── Input panel ─────────────────────────────────────────────────────── -->
  <div class="input-panel">

    <!-- Optional context / question (only relevant for LLM analyze) -->
    <mat-form-field appearance="outline" class="desc-field">
      <mat-label>Optional: question or context for the LLM analysis</mat-label>
      <textarea
        matInput
        [(ngModel)]="description"
        [disabled]="searching || analyzing"
        rows="3"
        placeholder="e.g. Why is the prometheus-litellm-failed-requests flow firing so often? Are there any critical findings in the last 6 hours?"
      ></textarea>
    </mat-form-field>

    <!-- ── Filters row ── -->
    <div class="filters-row">
      <!-- Flow name dropdown -->
      <mat-form-field appearance="outline" class="filter-field">
        <mat-label>Flow name (optional)</mat-label>
        <mat-select [(ngModel)]="flowName" [disabled]="searching || analyzing">
          <mat-option value="">All flows</mat-option>
          @for (flow of availableFlows; track flow.name) {
            <mat-option [value]="flow.name">
              <span class="flow-option-row">
                <span class="flow-option-name">{{ flow.name }}</span>
                <span class="flow-status-badge" [class.flow-enabled]="flow.enabled" [class.flow-disabled]="!flow.enabled">
                  {{ flow.enabled ? 'enabled' : 'disabled' }}
                </span>
              </span>
              @if (flow.description) {
                <span class="flow-option-desc"> – {{ flow.description }}</span>
              }
            </mat-option>
          }
        </mat-select>
      </mat-form-field>

      <!-- Level -->
      <mat-form-field appearance="outline" class="filter-field filter-field-sm">
        <mat-label>Level</mat-label>
        <mat-select [(ngModel)]="level" [disabled]="searching || analyzing">
          <mat-option value="">All levels</mat-option>
          <mat-option value="warn">warn (anomalies)</mat-option>
          <mat-option value="error">error</mat-option>
          <mat-option value="info">info (ok)</mat-option>
        </mat-select>
      </mat-form-field>

      <!-- Status -->
      <mat-form-field appearance="outline" class="filter-field filter-field-sm">
        <mat-label>Status</mat-label>
        <mat-select [(ngModel)]="status" [disabled]="searching || analyzing">
          <mat-option value="">All statuses</mat-option>
          <mat-option value="anomalies_found">anomalies_found</mat-option>
          <mat-option value="ok">ok</mat-option>
          <mat-option value="error">error</mat-option>
          <mat-option value="no_logs">no_logs</mat-option>
        </mat-select>
      </mat-form-field>
    </div>

    <!-- ── Time range ── -->
    <div class="time-section">
      <div class="time-shortcuts">
        <span class="shortcuts-label">Quick range:</span>
        @for (s of shortcuts; track s.label) {
          <button mat-stroked-button
                  [class.active-shortcut]="activeShortcut === s.label"
                  [disabled]="searching || analyzing"
                  (click)="applyShortcut(s)"
                  class="shortcut-btn">
            {{ s.label }}
          </button>
        }
        <button mat-stroked-button
                [class.active-shortcut]="activeShortcut === 'custom'"
                [disabled]="searching || analyzing"
                (click)="activeShortcut = 'custom'"
                class="shortcut-btn">
          Custom…
        </button>
      </div>

      @if (activeShortcut === 'custom') {
        <div class="time-pickers">
          <div class="picker-group">
            <label class="picker-label">From</label>
            <input type="datetime-local" class="dt-input"
                   [(ngModel)]="fromLocal" [disabled]="searching || analyzing"
                   (change)="onCustomDateChange()" />
          </div>
          <span class="picker-sep">→</span>
          <div class="picker-group">
            <label class="picker-label">To <span class="picker-hint">(empty = now)</span></label>
            <input type="datetime-local" class="dt-input"
                   [(ngModel)]="toLocal" [disabled]="searching || analyzing"
                   (change)="onCustomDateChange()" />
          </div>
        </div>
      }

      @if (fromIso || toIso) {
        <div class="resolved-window">
          <mat-icon style="font-size:14px;height:14px;width:14px;vertical-align:middle;">schedule</mat-icon>
          {{ fromIso || '(48h ago)' }} → {{ toIso || 'now' }}
        </div>
      }
    </div>

    <!-- Max lines -->
    <div class="lines-row">
      <span class="shortcuts-label">Max log lines:</span>
      @for (n of [100, 250, 500, 1000, 2000]; track n) {
        <button mat-stroked-button
                [class.active-shortcut]="maxLines === n"
                [disabled]="searching || analyzing"
                (click)="maxLines = n"
                class="shortcut-btn shortcut-btn-sm">
          {{ n }}
        </button>
      }
    </div>

    <!-- ── Action row ── -->
    <div class="action-row">

      <!-- Search button -->
      <button mat-raised-button color="primary"
              (click)="startSearch()"
              [disabled]="searching || analyzing"
              class="search-btn">
        @if (searching) {
          <mat-spinner diameter="18" style="display:inline-block;margin-right:8px;"></mat-spinner>
          Searching…
        } @else {
          <mat-icon>search</mat-icon>
          Search
        }
      </button>

      <!-- LLM Analyze button – shown only after search results are available -->
      @if (searchDone && logLines.length > 0 && !analyzing) {
        <button mat-raised-button
                (click)="startAnalyze()"
                [disabled]="searching"
                class="analyze-btn"
                matTooltip="Send the retrieved log lines to the LLM for a structured analysis report">
          <mat-icon>psychology</mat-icon>
          LLM Analyze
        </button>
      }

      <!-- Analyzing spinner button -->
      @if (analyzing) {
        <button mat-raised-button class="analyze-btn analyzing-btn" disabled>
          <mat-spinner diameter="18" style="display:inline-block;margin-right:8px;"></mat-spinner>
          Analysing…
        </button>
      }

      <!-- Cancel button -->
      @if (searching || analyzing) {
        <button mat-stroked-button color="warn" (click)="cancel()" class="cancel-btn">
          <mat-icon>stop</mat-icon> Cancel
        </button>
      }

      <!-- New Search button -->
      @if (!searching && !analyzing && hasResults) {
        <button mat-stroked-button (click)="reset()" matTooltip="Clear results and start over">
          <mat-icon>refresh</mat-icon> New Search
        </button>
      }
    </div>
  </div>

  <!-- ── Results ──────────────────────────────────────────────────────────── -->
  @if (hasResults || searching || analyzing) {
    <div class="results-grid">

      <!-- Left column: activity log + query + log lines -->
      <div class="left-col">

        <!-- Activity log -->
        <div class="card activity-card">
          <div class="card-header">
            <mat-icon>terminal</mat-icon>
            <span>Activity Log</span>
            @if (searching || analyzing) {
              <mat-spinner diameter="14" class="inline-spinner"></mat-spinner>
            }
          </div>
          <div class="activity-log" #activityLog>
            @for (msg of statusMessages; track $index) {
              <div class="activity-line">{{ msg }}</div>
            }
            @if (errorMessage) {
              <div class="activity-line error-line">❌ {{ errorMessage }}</div>
            }
          </div>
        </div>

        <!-- LogQL query used -->
        @if (queries.length > 0) {
          <div class="card queries-card">
            <div class="card-header">
              <mat-icon>code</mat-icon>
              <span>LogQL Query</span>
            </div>
            <div class="queries-list">
              @for (q of queries; track $index) {
                <div class="query-chip-row">
                  <code class="query-code">{{ q }}</code>
                  <button mat-icon-button matTooltip="Copy query" (click)="copyToClipboard(q)">
                    <mat-icon style="font-size:16px;height:16px;width:16px;">content_copy</mat-icon>
                  </button>
                </div>
              }
            </div>
          </div>
        }

        <!-- Retrieved log lines -->
        @if (logLines.length > 0) {
          <div class="card logs-card">
            <div class="card-header">
              <mat-icon>list_alt</mat-icon>
              <span>Orbit Agent Log Entries ({{ logLines.length }})</span>
              <!-- LLM Analyze button also available in the log card header for convenience -->
              @if (searchDone && !analyzing && !analysis) {
                <button mat-stroked-button
                        (click)="startAnalyze()"
                        class="analyze-inline-btn"
                        matTooltip="Run LLM analysis on these log lines">
                  <mat-icon>psychology</mat-icon>
                  LLM Analyze
                </button>
              }
            </div>
            <div class="log-table-wrap">
              <table class="log-table">
                <thead>
                  <tr>
                    <th>Timestamp</th>
                    <th>Level</th>
                    <th>Message</th>
                  </tr>
                </thead>
                <tbody>
                  @for (line of logLines; track $index) {
                    <tr [class]="'log-row level-' + (line.level?.toLowerCase() ?? 'unknown')">
                      <td class="ts-cell">{{ line.timestamp }}</td>
                      <td class="level-cell">
                        <span class="level-badge">{{ line.level ?? '?' }}</span>
                      </td>
                      <td class="msg-cell">{{ line.message }}</td>
                    </tr>
                  }
                </tbody>
              </table>
            </div>
          </div>
        }
      </div>

      <!-- Right column: analysis report -->
      <div class="right-col">
        @if (analysis) {
          <div class="card analysis-card">
            <div class="card-header">
              <mat-icon>psychology</mat-icon>
              <span>Orbit Output Analysis Report</span>
              <button mat-icon-button matTooltip="Copy report"
                      (click)="copyToClipboard(analysis)" style="margin-left:auto">
                <mat-icon style="font-size:16px;height:16px;width:16px;">content_copy</mat-icon>
              </button>
            </div>
            <div class="analysis-body" [innerHTML]="renderMarkdown(analysis)"></div>
          </div>
        } @else if (analyzing) {
          <div class="card analysis-placeholder">
            <mat-spinner diameter="32"></mat-spinner>
            <p>LLM is analysing the log entries…</p>
          </div>
        } @else if (searchDone && logLines.length > 0) {
          <!-- Prompt user to run LLM analyze -->
          <div class="card analysis-placeholder analyze-prompt">
            <mat-icon style="font-size:48px;height:48px;width:48px;color:#34d399;">psychology</mat-icon>
            <p>Search complete – <strong>{{ logLines.length }}</strong> log entries found.</p>
            <p class="analyze-hint">Click <strong>LLM Analyze</strong> to generate an AI analysis report.</p>
            <button mat-raised-button (click)="startAnalyze()" class="analyze-btn">
              <mat-icon>psychology</mat-icon>
              LLM Analyze
            </button>
          </div>
        } @else if (searching) {
          <div class="card analysis-placeholder">
            <mat-icon style="font-size:48px;height:48px;width:48px;color:#4a5568;">search</mat-icon>
            <p>Searching Loki…</p>
          </div>
        }
      </div>

    </div>
  }

  <!-- ── Empty state ──────────────────────────────────────────────────────── -->
  @if (!hasResults && !searching && !analyzing) {
    <div class="empty-state">
      <mat-icon style="font-size:64px;height:64px;width:64px;color:#2d3748;filter:drop-shadow(0 0 16px rgba(52,211,153,0.25));">
        satellite_alt
      </mat-icon>
      <h2>Search Orbit Agent outputs</h2>
      <p>
        Orbit Agent pushes its own findings to Loki as structured JSON logs.<br>
        Use the filters above to narrow by flow, level, or status.<br>
        After search, optionally run <strong>LLM Analyze</strong> for an AI-generated report.
      </p>
      <div class="example-box">
        <strong>Example use cases:</strong>
        <ul>
          <li>Find all <code>anomalies_found</code> entries in the last 6 hours</li>
          <li>Check why a specific flow keeps firing (filter by flow name)</li>
          <li>Get a summary of all <code>warn</code>-level orbit outputs today</li>
          <li>Ask the LLM: "Are there any critical findings I should act on?"</li>
        </ul>
      </div>
    </div>
  }

</div>
  `,
  styles: [`
    .page-container {
      padding: 24px;
      max-width: 1600px;
      margin: 0 auto;
      display: flex;
      flex-direction: column;
      gap: 20px;
    }

    /* ── Header ── */
    .page-header { display: flex; align-items: flex-start; }
    .header-title { display: flex; align-items: flex-start; gap: 16px; }
    .header-icon {
      font-size: 36px; height: 36px; width: 36px; margin-top: 4px;
      color: #34d399;
      filter: drop-shadow(0 0 8px rgba(52,211,153,0.4));
    }
    h1 { margin: 0; font-size: 22px; font-weight: 600; color: #e2e8f0; }
    .header-sub { margin: 4px 0 0; font-size: 13px; color: #718096; max-width: 700px; }

    /* ── Input panel ── */
    .input-panel {
      background: rgba(15,20,40,0.7);
      border: 1px solid rgba(36,48,80,0.8);
      border-radius: 12px;
      padding: 20px;
      display: flex;
      flex-direction: column;
      gap: 12px;
    }
    .desc-field { width: 100%; }

    /* ── Filters row ── */
    .filters-row {
      display: flex;
      gap: 12px;
      flex-wrap: wrap;
      align-items: flex-start;
    }
    .filter-field { flex: 1; min-width: 220px; }
    .filter-field-sm { flex: 0 0 180px; min-width: 160px; }
    .flow-option-row {
      display: flex;
      align-items: center;
      gap: 8px;
    }
    .flow-option-name {
      font-size: 13px;
    }
    .flow-status-badge {
      font-size: 10px;
      font-weight: 700;
      letter-spacing: 0.4px;
      padding: 1px 6px;
      border-radius: 4px;
      text-transform: uppercase;
      flex-shrink: 0;
    }
    .flow-enabled {
      background: rgba(52,211,153,0.12);
      color: #34d399;
      border: 1px solid rgba(52,211,153,0.3);
    }
    .flow-disabled {
      background: rgba(148,163,184,0.1);
      color: #718096;
      border: 1px solid rgba(148,163,184,0.2);
    }
    .flow-option-desc {
      font-size: 11px;
      color: #718096;
      margin-left: 2px;
    }

    /* ── Action row ── */
    .action-row { display: flex; gap: 12px; align-items: center; flex-wrap: wrap; }
    .search-btn  { display: flex; align-items: center; gap: 6px; }
    .cancel-btn  { display: flex; align-items: center; gap: 6px; }

    .analyze-btn {
      display: flex;
      align-items: center;
      gap: 6px;
      background: linear-gradient(135deg, rgba(52,211,153,0.15), rgba(99,102,241,0.15)) !important;
      border: 1px solid rgba(52,211,153,0.4) !important;
      color: #34d399 !important;
    }
    .analyze-btn:hover:not([disabled]) {
      background: linear-gradient(135deg, rgba(52,211,153,0.25), rgba(99,102,241,0.25)) !important;
      border-color: rgba(52,211,153,0.7) !important;
    }
    .analyzing-btn {
      opacity: 0.7;
    }

    /* ── Time shortcuts ── */
    .time-section { display: flex; flex-direction: column; gap: 8px; }
    .time-shortcuts, .lines-row {
      display: flex;
      align-items: center;
      gap: 6px;
      flex-wrap: wrap;
    }
    .shortcuts-label {
      font-size: 12px;
      color: #718096;
      white-space: nowrap;
      margin-right: 2px;
    }
    .shortcut-btn {
      font-size: 12px !important;
      padding: 0 10px !important;
      height: 30px !important;
      line-height: 30px !important;
      min-width: unset !important;
      border-color: rgba(36,48,80,0.8) !important;
      color: #a0aec0 !important;
      border-radius: 6px !important;
      transition: all 0.15s ease;
    }
    .shortcut-btn.active-shortcut {
      background: rgba(52,211,153,0.12) !important;
      border-color: rgba(52,211,153,0.45) !important;
      color: #34d399 !important;
    }
    .shortcut-btn-sm { padding: 0 8px !important; }

    /* ── Custom datetime pickers ── */
    .time-pickers {
      display: flex;
      align-items: center;
      gap: 10px;
      flex-wrap: wrap;
      padding: 10px 12px;
      background: rgba(36,48,80,0.3);
      border: 1px solid rgba(36,48,80,0.7);
      border-radius: 8px;
    }
    .picker-group { display: flex; flex-direction: column; gap: 4px; }
    .picker-label { font-size: 11px; color: #718096; font-weight: 500; }
    .picker-hint { font-size: 10px; color: #4a5568; }
    .dt-input {
      background: rgba(15,20,40,0.8);
      border: 1px solid rgba(36,48,80,0.9);
      border-radius: 6px;
      color: #cbd5e0;
      font-size: 13px;
      padding: 5px 10px;
      outline: none;
      font-family: 'JetBrains Mono', monospace;
      color-scheme: dark;
      &:focus { border-color: rgba(52,211,153,0.5); }
      &:disabled { opacity: 0.5; cursor: not-allowed; }
    }
    .picker-sep { color: #4a5568; font-size: 18px; margin-top: 16px; }

    /* ── Resolved window ── */
    .resolved-window {
      font-size: 11.5px;
      color: #4a5568;
      font-family: 'JetBrains Mono', monospace;
      display: flex;
      align-items: center;
      gap: 4px;
    }

    /* ── Results grid ── */
    .results-grid {
      display: grid;
      grid-template-columns: 1fr 1fr;
      gap: 20px;
      align-items: start;
    }
    @media (max-width: 1100px) {
      .results-grid { grid-template-columns: 1fr; }
    }
    .left-col, .right-col { display: flex; flex-direction: column; gap: 16px; }

    /* ── Cards ── */
    .card {
      background: rgba(15,20,40,0.7);
      border: 1px solid rgba(36,48,80,0.8);
      border-radius: 12px;
      overflow: hidden;
    }
    .card-header {
      display: flex;
      align-items: center;
      gap: 8px;
      padding: 10px 16px;
      background: rgba(36,48,80,0.5);
      border-bottom: 1px solid rgba(36,48,80,0.8);
      font-size: 13px;
      font-weight: 600;
      color: #a0aec0;
      mat-icon { font-size: 18px; height: 18px; width: 18px; color: #34d399; }
    }
    .inline-spinner { margin-left: 8px; }

    /* ── Analyze inline button in card header ── */
    .analyze-inline-btn {
      margin-left: auto;
      font-size: 11px !important;
      padding: 0 10px !important;
      height: 28px !important;
      line-height: 28px !important;
      min-width: unset !important;
      border-color: rgba(52,211,153,0.4) !important;
      color: #34d399 !important;
      display: flex;
      align-items: center;
      gap: 4px;
      mat-icon { font-size: 14px !important; height: 14px !important; width: 14px !important; }
    }

    /* ── Activity log ── */
    .activity-log {
      padding: 12px 16px;
      max-height: 260px;
      overflow-y: auto;
      font-family: 'JetBrains Mono', 'Fira Code', monospace;
      font-size: 11.5px;
      line-height: 1.7;
      color: #a0aec0;
    }
    .activity-line { white-space: pre-wrap; word-break: break-all; }
    .error-line { color: #fc8181; }

    /* ── Queries ── */
    .queries-list { padding: 12px 16px; display: flex; flex-direction: column; gap: 8px; }
    .query-chip-row {
      display: flex;
      align-items: center;
      gap: 8px;
      background: rgba(36,48,80,0.4);
      border: 1px solid rgba(52,211,153,0.2);
      border-radius: 8px;
      padding: 6px 10px;
    }
    .query-code {
      flex: 1;
      font-family: 'JetBrains Mono', monospace;
      font-size: 12px;
      color: #6ee7b7;
      word-break: break-all;
    }

    /* ── Log table ── */
    .log-table-wrap { overflow-x: auto; max-height: 400px; overflow-y: auto; }
    .log-table {
      width: 100%;
      border-collapse: collapse;
      font-size: 11.5px;
      font-family: 'JetBrains Mono', monospace;
    }
    .log-table th {
      position: sticky; top: 0;
      background: rgba(20,28,55,0.95);
      padding: 6px 10px;
      text-align: left;
      color: #718096;
      font-weight: 600;
      border-bottom: 1px solid rgba(36,48,80,0.8);
    }
    .log-table td { padding: 4px 10px; border-bottom: 1px solid rgba(36,48,80,0.3); vertical-align: top; }
    .ts-cell { white-space: nowrap; color: #718096; min-width: 180px; }
    .level-cell { white-space: nowrap; }
    .msg-cell { color: #cbd5e0; word-break: break-all; }

    .level-badge {
      display: inline-block;
      padding: 1px 6px;
      border-radius: 4px;
      font-size: 10px;
      font-weight: 700;
      letter-spacing: 0.5px;
    }
    .log-row.level-error   .level-badge { background: rgba(252,129,129,0.15); color: #fc8181; border: 1px solid rgba(252,129,129,0.3); }
    .log-row.level-warn    .level-badge { background: rgba(251,191,36,0.12);  color: #fbbf24; border: 1px solid rgba(251,191,36,0.3); }
    .log-row.level-warning .level-badge { background: rgba(251,191,36,0.12);  color: #fbbf24; border: 1px solid rgba(251,191,36,0.3); }
    .log-row.level-info    .level-badge { background: rgba(52,211,153,0.1);   color: #34d399; border: 1px solid rgba(52,211,153,0.25); }
    .log-row.level-debug   .level-badge { background: rgba(148,163,184,0.1);  color: #94a3b8; border: 1px solid rgba(148,163,184,0.2); }
    .log-row.level-unknown .level-badge { background: rgba(148,163,184,0.1);  color: #94a3b8; border: 1px solid rgba(148,163,184,0.2); }

    /* ── Analysis ── */
    .analysis-body {
      padding: 20px 24px;
      color: #cbd5e0;
      font-size: 14px;
      line-height: 1.75;

      h1, h2, h3 { color: #e2e8f0; margin: 16px 0 8px; }
      h2 { font-size: 16px; border-bottom: 1px solid rgba(36,48,80,0.8); padding-bottom: 4px; }
      h3 { font-size: 14px; color: #34d399; }
      p  { margin: 8px 0; }
      ul, ol { margin: 8px 0; padding-left: 20px; }
      li { margin: 4px 0; }
      code {
        font-family: 'JetBrains Mono', monospace;
        font-size: 12px;
        background: rgba(36,48,80,0.6);
        padding: 1px 5px;
        border-radius: 4px;
        color: #6ee7b7;
      }
      pre {
        background: rgba(15,20,40,0.8);
        border: 1px solid rgba(36,48,80,0.8);
        border-radius: 8px;
        padding: 12px 16px;
        overflow-x: auto;
        font-family: 'JetBrains Mono', monospace;
        font-size: 12px;
        color: #a0aec0;
      }
      strong { color: #e2e8f0; }
      blockquote {
        border-left: 3px solid #34d399;
        margin: 8px 0;
        padding: 4px 12px;
        color: #a0aec0;
        font-style: italic;
      }
    }
    .analysis-placeholder {
      display: flex;
      flex-direction: column;
      align-items: center;
      justify-content: center;
      padding: 60px 24px;
      gap: 16px;
      color: #4a5568;
      p { font-size: 14px; margin: 0; }
    }
    .analyze-prompt {
      border-color: rgba(52,211,153,0.2) !important;
      background: rgba(15,20,40,0.85) !important;
      p { color: #a0aec0; }
      strong { color: #e2e8f0; }
    }
    .analyze-hint {
      font-size: 13px !important;
      color: #718096 !important;
    }

    /* ── Empty state ── */
    .empty-state {
      display: flex;
      flex-direction: column;
      align-items: center;
      justify-content: center;
      padding: 60px 24px;
      gap: 16px;
      text-align: center;
      color: #4a5568;
      h2 { font-size: 18px; color: #718096; margin: 0; }
      p  { font-size: 13px; color: #4a5568; line-height: 1.8; margin: 0; }
      strong { color: #a0aec0; }
    }
    .example-box {
      background: rgba(15,20,40,0.7);
      border: 1px solid rgba(36,48,80,0.8);
      border-radius: 10px;
      padding: 16px 20px;
      text-align: left;
      max-width: 600px;
      strong { color: #a0aec0; font-size: 12px; }
      ul { margin: 10px 0 0; padding-left: 18px; }
      li { font-size: 12px; color: #718096; margin: 6px 0; line-height: 1.5; }
      code {
        font-family: 'JetBrains Mono', monospace;
        font-size: 11px;
        background: rgba(36,48,80,0.6);
        padding: 1px 4px;
        border-radius: 3px;
        color: #6ee7b7;
      }
    }
  `],
})
export class OrbitOutputSearchComponent implements OnInit, OnDestroy, AfterViewChecked {

  @ViewChild('activityLog') private readonly activityLogRef!: ElementRef<HTMLDivElement>;

  private readonly STORAGE_KEY = 'orbit-orbit-output-search';

  // ── form state ─────────────────────────────────────────────────────────────
  description = '';
  flowName    = '';
  level       = '';
  status      = '';
  fromIso     = '';
  toIso       = '';
  maxLines    = 500;

  // ── time-range shortcut state ──────────────────────────────────────────────
  activeShortcut = 'last 6h';
  fromLocal = '';
  toLocal   = '';

  readonly shortcuts: { label: string; hours: number }[] = [
    { label: 'last 1h',  hours: 1   },
    { label: 'last 3h',  hours: 3   },
    { label: 'last 6h',  hours: 6   },
    { label: 'last 12h', hours: 12  },
    { label: 'last 24h', hours: 24  },
    { label: 'last 48h', hours: 48  },
    { label: 'last 7d',  hours: 168 },
  ];

  // ── available flows (for dropdown) ────────────────────────────────────────
  availableFlows: AgentFlowDto[] = [];

  // ── pipeline state ─────────────────────────────────────────────────────────
  /** True while the Loki search SSE stream is running. */
  searching      = false;
  /** True while the LLM analyze SSE stream is running. */
  analyzing      = false;
  /** True once a search has completed (enables the LLM Analyze button). */
  searchDone     = false;
  hasResults     = false;
  statusMessages: string[] = [];
  queries:        string[] = [];
  logLines:       LogLine[] = [];
  analysis        = '';
  errorMessage    = '';

  /** Filter summary sent to the analyze endpoint so the LLM has context. */
  private filterSummarySnapshot = '';

  private abortController: AbortController | null = null;
  private shouldScrollLog = false;

  constructor(
    private readonly snackBar: MatSnackBar,
    private readonly cdr: ChangeDetectorRef,
    private readonly agentManagementService: AgentManagementService,
    private readonly authFetch: AuthFetchService,
  ) {
    // Default shortcut (may be overridden by restoreState)
    this.applyShortcut(this.shortcuts.find(s => s.label === 'last 6h')!);
  }

  ngOnInit(): void {
    this.agentManagementService.listFlows().subscribe({
      next: flows => {
        flows.sort((a, b) => a.name.localeCompare(b.name));
        this.availableFlows = flows;
        this.cdr.markForCheck();
      },
      error: err => {
        console.warn('Could not load agent flows for dropdown:', err);
      },
    });
    this.restoreState();
  }

  ngOnDestroy(): void {
    this.saveState();
    this.abortController?.abort();
  }

  ngAfterViewChecked(): void {
    if (this.shouldScrollLog && this.activityLogRef) {
      const el = this.activityLogRef.nativeElement;
      el.scrollTop = el.scrollHeight;
      this.shouldScrollLog = false;
    }
  }

  // ── actions ────────────────────────────────────────────────────────────────

  /** Run the Loki search only (no LLM). */
  startSearch(): void {
    if (this.searching || this.analyzing) return;

    this.resetResults();
    this.searching  = true;
    this.hasResults = true;
    this.searchDone = false;

    // Snapshot filter summary for later use by the analyze step
    this.filterSummarySnapshot = this.buildFilterSummary();

    this.runWithFetch('/api/orbit-output-search', JSON.stringify({
      description: this.description || null,
      flowName:    this.flowName    || null,
      level:       this.level       || null,
      status:      this.status      || null,
      fromIso:     this.fromIso     || null,
      toIso:       this.toIso       || null,
      maxLines:    this.maxLines,
      searchOnly:  true,
    }), () => {
      this.searching  = false;
      this.searchDone = true;
      this.cdr.markForCheck();
    });
  }

  /** Run the LLM analysis on the already-fetched log lines. */
  startAnalyze(): void {
    if (this.searching || this.analyzing) return;

    // Clear previous analysis + analysis-related status messages
    this.analysis     = '';
    this.errorMessage = '';
    this.analyzing    = true;

    // Build plain-text log lines for the analyze endpoint
    const plainLines = this.logLines.map(l =>
      `[${l.timestamp ?? ''}] [${l.level ?? '?'}] ${l.message ?? ''}`
    );

    this.runWithFetch('/api/orbit-output-search/analyze', JSON.stringify({
      description:   this.description   || null,
      logLines:      plainLines,
      filterSummary: this.filterSummarySnapshot,
      fromIso:       this.fromIso       || null,
      toIso:         this.toIso         || null,
    }), () => {
      this.analyzing = false;
      this.cdr.markForCheck();
    });
  }

  cancel(): void {
    this.abortController?.abort();
    this.abortController = null;
    this.searching  = false;
    this.analyzing  = false;
    this.pushStatus('⛔ Cancelled by user.');
    this.cdr.markForCheck();
  }

  reset(): void {
    this.abortController?.abort();
    this.abortController       = null;
    this.searching             = false;
    this.analyzing             = false;
    this.searchDone            = false;
    this.hasResults            = false;
    this.statusMessages        = [];
    this.queries               = [];
    this.logLines              = [];
    this.analysis              = '';
    this.errorMessage          = '';
    this.filterSummarySnapshot = '';
    try { sessionStorage.removeItem(this.STORAGE_KEY); } catch { /* ignore */ }
  }

  // ── time-range helpers ─────────────────────────────────────────────────────

  applyShortcut(s: { label: string; hours: number }): void {
    this.activeShortcut = s.label;
    const now  = new Date();
    const from = new Date(now.getTime() - s.hours * 3600 * 1000);
    this.fromIso = from.toISOString();
    this.toIso   = '';
    this.fromLocal = '';
    this.toLocal   = '';
  }

  onCustomDateChange(): void {
    this.fromIso = this.fromLocal ? new Date(this.fromLocal).toISOString() : '';
    this.toIso   = this.toLocal   ? new Date(this.toLocal).toISOString()   : '';
  }

  copyToClipboard(text: string): void {
    navigator.clipboard.writeText(text).then(() => {
      this.snackBar.open('Copied to clipboard', '', { duration: 1500 });
    });
  }

  // ── SSE via fetch ──────────────────────────────────────────────────────────

  private runWithFetch(url: string, body: string, onDone: () => void): void {
    this.abortController = new AbortController();
    const signal = this.abortController.signal;

    this.authFetch.withAuth({ 'Content-Type': 'application/json', 'Accept': 'text/event-stream' })
    .then(headers => fetch(url, {
      method:  'POST',
      headers,
      body,
      signal,
    }))
    .then(response => {
      if (!response.ok) {
        this.authFetch.checkStatus(response.status);
        throw new Error(`HTTP ${response.status} ${response.statusText}`);
      }
      const reader  = response.body!.getReader();
      const decoder = new TextDecoder();
      let buffer    = '';

      const pump = (): Promise<void> =>
        reader.read().then(({ done, value }) => {
          if (done) {
            onDone();
            return;
          }
          buffer += decoder.decode(value, { stream: true });
          const lines = buffer.split('\n');
          buffer = lines.pop() ?? '';

          for (const line of lines) {
            if (line.startsWith('data:')) {
              const json = line.slice(5).trim();
              if (json) this.handleEvent(json);
            }
          }
          return pump();
        });

      return pump();
    })
    .catch(err => {
      if (err instanceof SilentLoginRedirect) {
        onDone();
        this.cdr.markForCheck();
      } else if (err.name !== 'AbortError') {
        this.errorMessage = err.message ?? String(err);
        onDone();
        this.cdr.markForCheck();
      }
    });
  }

  private handleEvent(json: string): void {
    try {
      const event: OrbitEvent = JSON.parse(json);
      switch (event.type) {
        case 'STATUS':
          this.pushStatus(event.message ?? '');
          break;
        case 'QUERIES':
          this.queries = event.queries ?? [];
          break;
        case 'LOG_LINES':
          this.logLines = event.logLines ?? [];
          break;
        case 'ANALYSIS':
          this.analysis  = event.analysis ?? '';
          this.analyzing = false;
          break;
        case 'ERROR':
          this.errorMessage = event.message ?? 'Unknown error';
          this.searching    = false;
          this.analyzing    = false;
          break;
      }
      this.cdr.markForCheck();
    } catch (e) {
      console.warn('Failed to parse orbit output event:', json, e);
    }
  }

  private pushStatus(msg: string): void {
    this.statusMessages.push(msg);
    this.shouldScrollLog = true;
  }

  // ── session-storage persistence ────────────────────────────────────────────

  private restoreState(): void {
    try {
      const raw = sessionStorage.getItem(this.STORAGE_KEY);
      if (!raw) return;
      const s = JSON.parse(raw);
      this.description    = s.description    ?? '';
      this.flowName       = s.flowName       ?? '';
      this.level          = s.level          ?? '';
      this.status         = s.status         ?? '';
      this.fromIso        = s.fromIso        ?? '';
      this.toIso          = s.toIso          ?? '';
      this.maxLines       = s.maxLines       ?? 500;
      this.activeShortcut = s.activeShortcut ?? 'last 6h';
      this.fromLocal      = s.fromLocal      ?? '';
      this.toLocal        = s.toLocal        ?? '';
      this.queries        = s.queries        ?? [];
      this.logLines       = s.logLines       ?? [];
      this.analysis       = s.analysis       ?? '';
      this.errorMessage   = s.errorMessage   ?? '';
      this.hasResults     = s.hasResults     ?? false;
      this.searchDone     = s.searchDone     ?? false;
      this.statusMessages = s.statusMessages ?? [];
    } catch { /* invalid/missing state — ignore */ }
  }

  private saveState(): void {
    // Don't persist a mid-flight search — state would be incomplete
    if (this.searching || this.analyzing) return;
    try {
      sessionStorage.setItem(this.STORAGE_KEY, JSON.stringify({
        description:    this.description,
        flowName:       this.flowName,
        level:          this.level,
        status:         this.status,
        fromIso:        this.fromIso,
        toIso:          this.toIso,
        maxLines:       this.maxLines,
        activeShortcut: this.activeShortcut,
        fromLocal:      this.fromLocal,
        toLocal:        this.toLocal,
        queries:        this.queries,
        // Cap log lines to avoid QuotaExceededError on very large result sets
        logLines:       this.logLines.slice(0, 200),
        analysis:       this.analysis,
        errorMessage:   this.errorMessage,
        hasResults:     this.hasResults,
        searchDone:     this.searchDone,
        statusMessages: this.statusMessages,
      }));
    } catch { /* quota / serialization error — silently skip */ }
  }

  /** Clear only results, not form fields. */
  private resetResults(): void {
    this.abortController?.abort();
    this.abortController  = null;
    this.statusMessages   = [];
    this.queries          = [];
    this.logLines         = [];
    this.analysis         = '';
    this.errorMessage     = '';
    this.hasResults       = false;
    this.searchDone       = false;
  }

  /** Build a human-readable filter summary for the analyze endpoint. */
  private buildFilterSummary(): string {
    const parts: string[] = ['service_name = orbit-agent'];
    if (this.flowName?.trim()) parts.push('flow = ' + this.flowName.trim());
    if (this.level?.trim())    parts.push('level = ' + this.level.trim());
    if (this.status?.trim())   parts.push('status = ' + this.status.trim());
    return parts.join(', ');
  }

  // ── markdown renderer ──────────────────────────────────────────────────────

  renderMarkdown(md: string): string {
    if (!md) return '';
    let html = md
      .replaceAll('&', '&amp;')
      .replaceAll('<', '&lt;')
      .replaceAll('>', '&gt;')
      .replace(/```\w*\n?([\s\S]*?)```/g, '<pre><code>$1</code></pre>') // NOSONAR
      .replace(/`([^`]+)`/g, '<code>$1</code>')
      .replace(/\*\*(.+?)\*\*/g, '<strong>$1</strong>')
      .replace(/\*(.+?)\*/g, '<em>$1</em>')
      .replace(/^## (.+)$/gm, '<h2>$1</h2>')
      .replace(/^### (.+)$/gm, '<h3>$1</h3>')
      .replace(/^# (.+)$/gm, '<h1>$1</h1>')
      .replace(/^[-*] (.+)$/gm, '<li>$1</li>')
      .replace(/^\d+\. (.+)$/gm, '<li>$1</li>')
      .replace(/^> (.+)$/gm, '<blockquote>$1</blockquote>')
      .replace(/^---$/gm, '<hr>')
      .replaceAll('\n\n', '</p><p>')
      .replaceAll('\n', '<br>');

    html = html.replace(/(<li>.*?<\/li>(\s*<br>)*)+/gs, m =>
      '<ul>' + m.replaceAll('<br>', '') + '</ul>');

    return '<p>' + html + '</p>';
  }
}
