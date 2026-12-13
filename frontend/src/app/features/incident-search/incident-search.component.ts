import {
  Component,
  OnInit,
  OnDestroy,
  ChangeDetectionStrategy,
  ChangeDetectorRef,
  ViewChild,
  ElementRef,
  AfterViewChecked,
} from '@angular/core';

import { AuthFetchService, SilentLoginRedirect } from '../../services/auth-fetch.service';
import { FormsModule } from '@angular/forms';
import { HttpClient } from '@angular/common/http';
import { MatButtonModule } from '@angular/material/button';
import { MatButtonToggleModule } from '@angular/material/button-toggle';
import { MatIconModule } from '@angular/material/icon';
import { MatInputModule } from '@angular/material/input';
import { MatFormFieldModule } from '@angular/material/form-field';
import { MatProgressSpinnerModule } from '@angular/material/progress-spinner';
import { MatTooltipModule } from '@angular/material/tooltip';
import { MatChipsModule } from '@angular/material/chips';
import { MatExpansionModule } from '@angular/material/expansion';
import { MatDividerModule } from '@angular/material/divider';
import { MatSnackBar, MatSnackBarModule } from '@angular/material/snack-bar';

// ── Types ─────────────────────────────────────────────────────────────────────

type EventType = 'STATUS' | 'QUERIES' | 'LOG_LINES' | 'ANALYSIS' | 'ERROR';

interface LogLine {
  timestamp: string | null;
  level: string | null;
  message: string | null;
  source: string | null;
}

interface IncidentEvent {
  type: EventType;
  message?: string;
  queries?: string[];
  logLines?: LogLine[];
  analysis?: string;
}

// ── Component ─────────────────────────────────────────────────────────────────

@Component({
  selector: 'app-incident-search',
  standalone: true,
  changeDetection: ChangeDetectionStrategy.OnPush,
  imports: [
    FormsModule,
    MatButtonModule,
    MatButtonToggleModule,
    MatIconModule,
    MatInputModule,
    MatFormFieldModule,
    MatProgressSpinnerModule,
    MatTooltipModule,
    MatChipsModule,
    MatExpansionModule,
    MatDividerModule,
    MatSnackBarModule
],
  template: `
<div class="page-container">

  <!-- ── Header ──────────────────────────────────────────────────────────── -->
  <div class="page-header">
    <div class="header-title">
      <mat-icon class="header-icon">manage_search</mat-icon>
      <div>
        <h1>Incident Search</h1>
        <p class="header-sub">
          Paste an incident description, error message, or e-mail thread.
          The LLM will derive LogQL queries, search Loki history, and produce a structured report.
        </p>
      </div>
    </div>
  </div>

  <!-- ── Input panel ─────────────────────────────────────────────────────── -->
  <div class="input-panel">
    <mat-form-field appearance="outline" class="desc-field">
      <mat-label>Incident description / error / e-mail thread</mat-label>
      <textarea
        matInput
        [(ngModel)]="description"
        [disabled]="running"
        rows="8"
        placeholder="Paste the incident description here…&#10;&#10;Example:&#10;  prisma.errors.DataError: The column LiteLLM_EndUserTable.object_permission_id does not exist&#10;  Repeating every ~60s since 2026-05-24T11:14Z"
      ></textarea>
    </mat-form-field>

    <!-- ── Time range ── -->
    <div class="time-section">
      <!-- Quick shortcuts -->
      <div class="time-shortcuts">
        <span class="shortcuts-label">Quick range:</span>
        @for (s of shortcuts; track s.label) {
          <button mat-stroked-button
                  [class.active-shortcut]="activeShortcut === s.label"
                  [disabled]="running"
                  (click)="applyShortcut(s)"
                  class="shortcut-btn">
            {{ s.label }}
          </button>
        }
        <button mat-stroked-button
                [class.active-shortcut]="activeShortcut === 'custom'"
                [disabled]="running"
                (click)="activeShortcut = 'custom'"
                class="shortcut-btn">
          Custom…
        </button>
      </div>

      <!-- Custom date-time pickers (shown when custom is selected or shortcut cleared) -->
      @if (activeShortcut === 'custom') {
        <div class="time-pickers">
          <div class="picker-group">
            <label class="picker-label">From</label>
            <input type="datetime-local"
                   class="dt-input"
                   [(ngModel)]="fromLocal"
                   [disabled]="running"
                   (change)="onCustomDateChange()" />
          </div>
          <span class="picker-sep">→</span>
          <div class="picker-group">
            <label class="picker-label">To <span class="picker-hint">(empty = now)</span></label>
            <input type="datetime-local"
                   class="dt-input"
                   [(ngModel)]="toLocal"
                   [disabled]="running"
                   (change)="onCustomDateChange()" />
          </div>
        </div>
      }

      <!-- Resolved window display -->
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
                [disabled]="running"
                (click)="maxLines = n"
                class="shortcut-btn shortcut-btn-sm">
          {{ n }}
        </button>
      }
    </div>

    <div class="action-row">
      <button mat-raised-button color="primary"
              (click)="startSearch()"
              [disabled]="running || !description.trim()"
              class="search-btn">
        @if (running) {
          <mat-spinner diameter="18" style="display:inline-block;margin-right:8px;"></mat-spinner>
          Analysing…
        } @else {
          <mat-icon>search</mat-icon>
          Search &amp; Analyse
        }
      </button>

      @if (running) {
        <button mat-stroked-button color="warn" (click)="cancel()" class="cancel-btn">
          <mat-icon>stop</mat-icon> Cancel
        </button>
      }

      @if (!running && hasResults) {
        <button mat-stroked-button (click)="reset()" matTooltip="Clear results and start over">
          <mat-icon>refresh</mat-icon> New Search
        </button>
      }
    </div>
  </div>

  <!-- ── Results ──────────────────────────────────────────────────────────── -->
  @if (hasResults || running) {
    <div class="results-grid">

      <!-- Left column: activity log + queries + log lines -->
      <div class="left-col">

        <!-- Activity log -->
        <div class="card activity-card">
          <div class="card-header">
            <mat-icon>terminal</mat-icon>
            <span>Activity Log</span>
            @if (running) {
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

        <!-- Derived LogQL queries -->
        @if (queries.length > 0) {
          <div class="card queries-card">
            <div class="card-header">
              <mat-icon>code</mat-icon>
              <span>Derived LogQL Queries ({{ queries.length }})</span>
            </div>
            <div class="queries-list">
              @for (q of queries; track $index) {
                <div class="query-chip-row">
                  <code class="query-code">{{ q }}</code>
                  <button mat-icon-button
                          matTooltip="Copy query"
                          (click)="copyToClipboard(q)">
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
              <span>Retrieved Log Lines ({{ logLines.length }})</span>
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
              <span>Incident Analysis Report</span>
              <button mat-icon-button matTooltip="Copy report"
                      (click)="copyToClipboard(analysis)" style="margin-left:auto">
                <mat-icon style="font-size:16px;height:16px;width:16px;">content_copy</mat-icon>
              </button>
            </div>
            <div class="analysis-body" [innerHTML]="renderMarkdown(analysis)"></div>
          </div>
        } @else if (running) {
          <div class="card analysis-placeholder">
            <mat-icon style="font-size:48px;height:48px;width:48px;color:#4a5568;">psychology</mat-icon>
            <p>Waiting for LLM analysis…</p>
          </div>
        }
      </div>

    </div>
  }

  <!-- ── Empty state ──────────────────────────────────────────────────────── -->
  @if (!hasResults && !running) {
    <div class="empty-state">
      <mat-icon style="font-size:64px;height:64px;width:64px;color:#2d3748;filter:drop-shadow(0 0 16px rgba(192,132,252,0.25));">
        manage_search
      </mat-icon>
      <h2>Paste an incident description above</h2>
      <p>
        The agent will:<br>
        1. Ask the LLM to extract relevant LogQL queries from your description<br>
        2. Search Loki logs for the specified time window<br>
        3. Feed the retrieved logs back to the LLM for a structured incident report
      </p>
      <div class="example-box">
        <strong>Example input:</strong>
        <pre>{{ exampleText }}</pre>
        <button mat-stroked-button (click)="loadExample()" style="margin-top:8px">
          <mat-icon>auto_fix_high</mat-icon> Load example
        </button>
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
      color: #c084fc;
      filter: drop-shadow(0 0 8px rgba(192,132,252,0.4));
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
    .action-row { display: flex; gap: 12px; align-items: center; }
    .search-btn { display: flex; align-items: center; gap: 6px; }
    .cancel-btn { display: flex; align-items: center; gap: 6px; }

    /* ── Time shortcuts ── */
    .time-section {
      display: flex;
      flex-direction: column;
      gap: 8px;
    }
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
      background: rgba(192,132,252,0.15) !important;
      border-color: rgba(192,132,252,0.5) !important;
      color: #c084fc !important;
    }
    .shortcut-btn-sm {
      padding: 0 8px !important;
    }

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
    .picker-group {
      display: flex;
      flex-direction: column;
      gap: 4px;
    }
    .picker-label {
      font-size: 11px;
      color: #718096;
      font-weight: 500;
    }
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
      &:focus { border-color: rgba(192,132,252,0.5); }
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
      mat-icon { font-size: 18px; height: 18px; width: 18px; color: #c084fc; }
    }
    .inline-spinner { margin-left: 8px; }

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
      border: 1px solid rgba(99,102,241,0.25);
      border-radius: 8px;
      padding: 6px 10px;
    }
    .query-code {
      flex: 1;
      font-family: 'JetBrains Mono', monospace;
      font-size: 12px;
      color: #93c5fd;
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
    .log-row.level-warning .level-badge { background: rgba(251,191,36,0.12); color: #fbbf24; border: 1px solid rgba(251,191,36,0.3); }
    .log-row.level-info    .level-badge { background: rgba(74,222,128,0.1);  color: #4ade80; border: 1px solid rgba(74,222,128,0.25); }
    .log-row.level-debug   .level-badge { background: rgba(148,163,184,0.1); color: #94a3b8; border: 1px solid rgba(148,163,184,0.2); }
    .log-row.level-unknown .level-badge { background: rgba(148,163,184,0.1); color: #94a3b8; border: 1px solid rgba(148,163,184,0.2); }

    /* ── Analysis ── */
    .analysis-card { }
    .analysis-body {
      padding: 20px 24px;
      color: #cbd5e0;
      font-size: 14px;
      line-height: 1.75;

      h1, h2, h3 { color: #e2e8f0; margin: 16px 0 8px; }
      h2 { font-size: 16px; border-bottom: 1px solid rgba(36,48,80,0.8); padding-bottom: 4px; }
      h3 { font-size: 14px; color: #c084fc; }
      p  { margin: 8px 0; }
      ul, ol { margin: 8px 0; padding-left: 20px; }
      li { margin: 4px 0; }
      code {
        font-family: 'JetBrains Mono', monospace;
        font-size: 12px;
        background: rgba(36,48,80,0.6);
        padding: 1px 5px;
        border-radius: 4px;
        color: #93c5fd;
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
        border-left: 3px solid #c084fc;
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
    }
    .example-box {
      background: rgba(15,20,40,0.7);
      border: 1px solid rgba(36,48,80,0.8);
      border-radius: 10px;
      padding: 16px 20px;
      text-align: left;
      max-width: 680px;
      strong { color: #a0aec0; font-size: 12px; }
      pre {
        font-family: 'JetBrains Mono', monospace;
        font-size: 11.5px;
        color: #718096;
        margin: 8px 0 0;
        white-space: pre-wrap;
        word-break: break-all;
      }
    }
  `],
})
export class IncidentSearchComponent implements OnInit, OnDestroy, AfterViewChecked {

  @ViewChild('activityLog') private readonly activityLogRef!: ElementRef<HTMLDivElement>;

  private readonly STORAGE_KEY = 'orbit-incident-search';

  // ── form state ─────────────────────────────────────────────────────────────
  description = '';
  fromIso     = '';
  toIso       = '';
  maxLines    = 500;

  // ── time-range shortcut state ──────────────────────────────────────────────
  activeShortcut = 'last 48h';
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

  // ── pipeline state ─────────────────────────────────────────────────────────
  running        = false;
  hasResults     = false;
  statusMessages: string[] = [];
  queries:        string[] = [];
  logLines:       LogLine[] = [];
  analysis        = '';
  errorMessage    = '';

  private eventSource: EventSource | null = null;
  private shouldScrollLog = false;

  readonly exampleText =
`prisma.errors.DataError: The column
\`LiteLLM_EndUserTable.object_permission_id\`
does not exist in the current database.

Repeating every ~60s since 2026-05-24T11:14Z
Service: litellm`;

  constructor(
    private readonly http: HttpClient,
    private readonly snackBar: MatSnackBar,
    private readonly cdr: ChangeDetectorRef,
    private readonly authFetch: AuthFetchService,
  ) {
    // Default: last 48h (may be overridden by restoreState)
    this.applyShortcut(this.shortcuts.find(s => s.label === 'last 48h')!);
  }

  ngOnInit(): void {
    this.restoreState();
  }

  ngOnDestroy(): void {
    this.saveState();
    this.closeEventSource();
  }

  ngAfterViewChecked(): void {
    if (this.shouldScrollLog && this.activityLogRef) {
      const el = this.activityLogRef.nativeElement;
      el.scrollTop = el.scrollHeight;
      this.shouldScrollLog = false;
    }
  }

  // ── actions ────────────────────────────────────────────────────────────────

  startSearch(): void {
    if (!this.description.trim() || this.running) return;

    this.reset();
    this.running    = true;
    this.hasResults = true;

    // Build query string for the SSE POST via a small trick:
    // We POST the body as JSON and open an EventSource.
    // Since EventSource only supports GET, we use fetch + ReadableStream instead.
    this.runWithFetch();
  }

  cancel(): void {
    this.closeEventSource();
    this.running = false;
    this.pushStatus('⛔ Cancelled by user.');
    this.cdr.markForCheck();
  }

  reset(): void {
    this.closeEventSource();
    this.running        = false;
    this.hasResults     = false;
    this.statusMessages = [];
    this.queries        = [];
    this.logLines       = [];
    this.analysis       = '';
    this.errorMessage   = '';
    try { sessionStorage.removeItem(this.STORAGE_KEY); } catch { /* ignore */ }
  }

  loadExample(): void {
    this.description = this.exampleText;
    // Set custom range matching the example incident
    this.activeShortcut = 'custom';
    this.fromLocal = '2026-05-24T10:00';
    this.toLocal   = '2026-05-25T23:59';
    this.onCustomDateChange();
  }

  // ── time-range helpers ─────────────────────────────────────────────────────

  applyShortcut(s: { label: string; hours: number }): void {
    this.activeShortcut = s.label;
    const now  = new Date();
    const from = new Date(now.getTime() - s.hours * 3600 * 1000);
    this.fromIso = from.toISOString();
    this.toIso   = '';          // empty = "now" (backend default)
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

  private runWithFetch(): void {
    const body = JSON.stringify({
      description: this.description,
      fromIso:     this.fromIso  || null,
      toIso:       this.toIso    || null,
      maxLines:    this.maxLines,
    });

    let abortController: AbortController | null = new AbortController();

    // Store a cancel handle
    this.eventSource = {
      close: () => { abortController?.abort(); abortController = null; }
    } as unknown as EventSource;

    const signal = abortController.signal;
    this.authFetch.withAuth({ 'Content-Type': 'application/json', 'Accept': 'text/event-stream' })
    .then(headers => fetch('/api/incident-search', {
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
      const reader = response.body!.getReader();
      const decoder = new TextDecoder();
      let buffer = '';

      const pump = (): Promise<void> =>
        reader.read().then(({ done, value }) => {
          if (done) {
            this.running = false;
            this.cdr.markForCheck();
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
        this.running = false;
        this.cdr.markForCheck();
      } else if (err.name !== 'AbortError') {
        this.errorMessage = err.message ?? String(err);
        this.running = false;
        this.cdr.markForCheck();
      }
    });
  }

  private handleEvent(json: string): void {
    try {
      const event: IncidentEvent = JSON.parse(json);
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
          this.analysis = event.analysis ?? '';
          this.running  = false;
          break;
        case 'ERROR':
          this.errorMessage = event.message ?? 'Unknown error';
          this.running      = false;
          break;
      }
      this.cdr.markForCheck();
    } catch (e) {
      console.warn('Failed to parse incident event:', json, e);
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
      this.fromIso        = s.fromIso        ?? '';
      this.toIso          = s.toIso          ?? '';
      this.maxLines       = s.maxLines       ?? 500;
      this.activeShortcut = s.activeShortcut ?? 'last 48h';
      this.fromLocal      = s.fromLocal      ?? '';
      this.toLocal        = s.toLocal        ?? '';
      this.queries        = s.queries        ?? [];
      this.logLines       = s.logLines       ?? [];
      this.analysis       = s.analysis       ?? '';
      this.errorMessage   = s.errorMessage   ?? '';
      this.hasResults     = s.hasResults     ?? false;
      this.statusMessages = s.statusMessages ?? [];
    } catch { /* invalid/missing state — ignore */ }
  }

  private saveState(): void {
    // Don't persist a mid-flight search — state would be incomplete
    if (this.running) return;
    try {
      sessionStorage.setItem(this.STORAGE_KEY, JSON.stringify({
        description:    this.description,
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
        statusMessages: this.statusMessages,
      }));
    } catch { /* quota / serialization error — silently skip */ }
  }

  private closeEventSource(): void {
    if (this.eventSource) {
      this.eventSource.close();
      this.eventSource = null;
    }
  }

  // ── markdown renderer (lightweight, no dependency) ─────────────────────────

  renderMarkdown(md: string): string {
    if (!md) return '';
    let html = md
      // Escape HTML first
      .replaceAll('&', '&amp;')
      .replaceAll('<', '&lt;')
      .replaceAll('>', '&gt;')
      // Fenced code blocks
      .replace(/```(?:\w*)\n?([\s\S]*?)```/g, '<pre><code>$1</code></pre>') // NOSONAR
      // Inline code
      .replace(/`([^`]+)`/g, '<code>$1</code>')
      // Bold
      .replace(/\*\*(.+?)\*\*/g, '<strong>$1</strong>')
      // Italic
      .replace(/\*(.+?)\*/g, '<em>$1</em>')
      // H2
      .replace(/^## (.+)$/gm, '<h2>$1</h2>')
      // H3
      .replace(/^### (.+)$/gm, '<h3>$1</h3>')
      // H1
      .replace(/^# (.+)$/gm, '<h1>$1</h1>')
      // Unordered list items
      .replace(/^[-*] (.+)$/gm, '<li>$1</li>')
      // Ordered list items
      .replace(/^\d+\. (.+)$/gm, '<li>$1</li>')
      // Blockquote
      .replace(/^> (.+)$/gm, '<blockquote>$1</blockquote>')
      // Horizontal rule
      .replace(/^---$/gm, '<hr>')
      // Paragraphs (double newline)
      .replaceAll('\n\n', '</p><p>')
      // Single newlines inside paragraphs
      .replaceAll('\n', '<br>');

    // Wrap consecutive <li> in <ul>
    html = html.replace(/(<li>.*?<\/li>(\s*<br>)*)+/gs, m =>
      '<ul>' + m.replaceAll('<br>', '') + '</ul>');

    return '<p>' + html + '</p>';
  }
}
