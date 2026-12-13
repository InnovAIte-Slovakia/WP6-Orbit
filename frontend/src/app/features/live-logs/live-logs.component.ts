import {
  Component,
  OnInit,
  OnDestroy,
  AfterViewChecked,
  ChangeDetectionStrategy,
  ChangeDetectorRef,
  ViewChild,
  ElementRef,
  NgZone,
} from '@angular/core';
import { CommonModule } from '@angular/common';
import { ActivatedRoute, Router } from '@angular/router';
import { MatIconModule } from '@angular/material/icon';
import { MatButtonModule } from '@angular/material/button';
import { MatTooltipModule } from '@angular/material/tooltip';
import { MatSnackBar, MatSnackBarModule } from '@angular/material/snack-bar';
import { MatDialog, MatDialogModule } from '@angular/material/dialog';
import { LlmTaskService } from '../../services/llm-task.service';
import { ConfirmClearDialogComponent, ConfirmClearData } from '../../shared/confirm-clear-dialog.component';

// ── Types ─────────────────────────────────────────────────────────────────────

type LogLevel = 'ERROR' | 'WARNING' | 'INFO' | 'DEBUG' | 'TRACE' | 'UNKNOWN';

interface LogEntry {
  epochMillis: number;
  timestamp: string;
  level: LogLevel;
  message: string;
  labels?: Record<string, string>;
}

const ALL_LEVELS: LogLevel[] = ['ERROR', 'WARNING', 'INFO', 'DEBUG', 'TRACE', 'UNKNOWN'];
const MAX_ENTRIES = 500;

// ── Component ─────────────────────────────────────────────────────────────────

@Component({
  selector: 'app-live-logs',
  standalone: true,
  changeDetection: ChangeDetectionStrategy.OnPush,
  imports: [
    CommonModule,
    MatIconModule,
    MatButtonModule,
    MatTooltipModule,
    MatSnackBarModule,
    MatDialogModule,
  ],
  template: `
<div class="live-logs-page">

  <!-- ── Header ──────────────────────────────────────────────────────────── -->
  <div class="ll-header">
    <button class="back-btn" (click)="goBack()" matTooltip="Back to Home">
      <mat-icon>arrow_back</mat-icon>
    </button>

    <mat-icon class="ll-icon">terminal</mat-icon>

    <div class="ll-title-block">
      <h1 class="ll-title">Live Logs</h1>
      <span class="ll-subtitle">
        <code class="ll-query">{{ logQuery }}</code>
      </span>
    </div>

    <div class="ll-status">
      <span class="live-dot" [class.connected]="connected"></span>
      <span class="live-label">{{ connected ? 'Live' : 'Connecting…' }}</span>
    </div>

    <div class="ll-counter">
      <span class="counter-val">{{ filteredEntries.length }}</span>
      <span class="counter-label">lines</span>
    </div>
  </div>

  <!-- ── Controls ─────────────────────────────────────────────────────────── -->
  <div class="ll-controls">

    <!-- Pause / Resume -->
    <button class="ctrl-btn" [class.ctrl-active]="paused" (click)="togglePause()"
            [matTooltip]="paused ? 'Resume live stream' : 'Pause live stream'">
      <mat-icon>{{ paused ? 'play_arrow' : 'pause' }}</mat-icon>
      <span>{{ paused ? 'Resume' : 'Pause' }}</span>
    </button>

    <!-- Auto-scroll -->
    <button class="ctrl-btn" [class.ctrl-active]="autoScroll" (click)="toggleAutoScroll()"
            matTooltip="Automatically scroll to newest log lines">
      <mat-icon>{{ autoScroll ? 'vertical_align_bottom' : 'vertical_align_center' }}</mat-icon>
      <span>Auto-scroll {{ autoScroll ? 'ON' : 'OFF' }}</span>
    </button>

    <!-- Clear -->
    <button class="ctrl-btn ctrl-clear" (click)="confirmClearLogs()" matTooltip="Clear all displayed log lines">
      <mat-icon>delete_sweep</mat-icon>
      <span>Clear</span>
    </button>

    <!-- Clear selection -->
    @if (selectedEntries.size > 0) {
      <button class="ctrl-btn ctrl-deselect" (click)="clearSelection()" matTooltip="Deselect all selected lines">
        <mat-icon>deselect</mat-icon>
        <span>Deselect ({{ selectedEntries.size }})</span>
      </button>

      <!-- LLM Analyze selected -->
      <button class="ctrl-btn ctrl-llm" (click)="analyzeSelected()" matTooltip="Send selected log lines to LLM for analysis">
        <mat-icon>psychology</mat-icon>
        <span>LLM Analyze selected</span>
      </button>
    }

    <div class="ctrl-divider"></div>

    <!-- Level filter chips -->
    <div class="level-filter" role="group" aria-label="Filter by log level">
      @for (lvl of allLevels; track lvl) {
        <button
          class="lvl-chip"
          [class]="'lc-' + lvl.toLowerCase()"
          [class.lc-active]="selectedLevels.has(lvl)"
          (click)="toggleLevel(lvl)"
          [title]="selectedLevels.has(lvl) ? 'Hide ' + lvl : 'Show ' + lvl"
          type="button"
        >{{ lvl }}</button>
      }
    </div>

    <div class="ctrl-spacer"></div>

    <!-- Paused banner -->
    @if (paused) {
      <span class="paused-badge">
        <mat-icon style="font-size:14px;height:14px;width:14px;">pause_circle</mat-icon>
        PAUSED — {{ bufferedWhilePaused }} new line{{ bufferedWhilePaused !== 1 ? 's' : '' }} buffered
      </span>
    }
  </div>

  <!-- ── Log list ──────────────────────────────────────────────────────────── -->
  <div class="ll-log-wrap" #logWrap>
    @if (filteredEntries.length === 0 && !connected) {
      <div class="ll-empty">
        <mat-icon>hourglass_empty</mat-icon>
        <p>Connecting to Loki stream…</p>
      </div>
    } @else if (filteredEntries.length === 0) {
      <div class="ll-empty">
        <mat-icon>inbox</mat-icon>
        <p>No log lines match the current filters.</p>
        <p class="ll-empty-hint">Try enabling more log levels above, or wait for new entries.</p>
      </div>
    } @else {
      @for (entry of filteredEntries; track entry.epochMillis + entry.message) {
        <div class="ll-row"
             [class]="'ll-' + entry.level.toLowerCase()"
             [class.ll-selected]="selectedEntries.has(entryKey(entry))"
             (click)="toggleEntrySelection(entry)"
             title="Click to select / deselect for LLM analysis">
          <span class="ll-sel-indicator">
            @if (selectedEntries.has(entryKey(entry))) {
              <mat-icon class="sel-check">check_circle</mat-icon>
            } @else {
              <mat-icon class="sel-empty">radio_button_unchecked</mat-icon>
            }
          </span>
          <span class="ll-ts">{{ entry.timestamp | date:'HH:mm:ss.SSS' }}</span>
          <span class="ll-lvl" [class]="'lvl-' + entry.level.toLowerCase()">{{ entry.level }}</span>
          <span class="ll-msg">{{ entry.message }}</span>
        </div>
      }
    }
  </div>

</div>
  `,
  styles: [`
    /* ── Page layout ── */
    .live-logs-page {
      display: flex;
      flex-direction: column;
      height: calc(100vh - 64px);
      background: #0d1117;
      color: #e2e8f0;
      font-family: 'JetBrains Mono', 'Fira Code', 'Cascadia Code', 'Consolas', monospace;
    }

    /* ── Header ── */
    .ll-header {
      display: flex;
      align-items: center;
      gap: 12px;
      padding: 12px 20px;
      background: rgba(22, 30, 48, 0.95);
      border-bottom: 1px solid rgba(36, 48, 80, 0.8);
      flex-shrink: 0;
      flex-wrap: wrap;
    }

    .back-btn {
      display: flex;
      align-items: center;
      justify-content: center;
      background: none;
      border: 1px solid rgba(58, 74, 112, 0.6);
      border-radius: 6px;
      color: #94a3b8;
      cursor: pointer;
      padding: 4px;
      transition: color 0.15s, border-color 0.15s, background 0.15s;
    }
    .back-btn:hover {
      color: #c084fc;
      border-color: rgba(192, 132, 252, 0.5);
      background: rgba(192, 132, 252, 0.08);
    }
    .back-btn mat-icon { font-size: 20px; height: 20px; width: 20px; }

    .ll-icon {
      font-size: 28px;
      height: 28px;
      width: 28px;
      color: #67e8f9;
      filter: drop-shadow(0 0 6px rgba(103, 232, 249, 0.4));
    }

    .ll-title-block {
      display: flex;
      flex-direction: column;
      gap: 2px;
      flex: 1;
      min-width: 0;
    }

    .ll-title {
      margin: 0;
      font-size: 18px;
      font-weight: 700;
      color: #e8eaf6;
      letter-spacing: 0.3px;
      font-family: inherit;
    }

    .ll-subtitle {
      font-size: 12px;
      color: #64748b;
    }

    .ll-query {
      font-family: inherit;
      font-size: 12px;
      color: #a5d6a7;
      background: rgba(0, 0, 0, 0.3);
      padding: 1px 6px;
      border-radius: 4px;
    }

    .ll-status {
      display: flex;
      align-items: center;
      gap: 6px;
      font-size: 12px;
      color: #64748b;
      font-family: sans-serif;
    }

    .live-dot {
      width: 8px;
      height: 8px;
      border-radius: 50%;
      background: #ef4444;
      transition: background 0.3s, box-shadow 0.3s;
    }
    .live-dot.connected {
      background: #22c55e;
      box-shadow: 0 0 8px rgba(34, 197, 94, 0.8);
      animation: pulse-dot 2s ease-in-out infinite;
    }
    @keyframes pulse-dot {
      0%, 100% { box-shadow: 0 0 6px rgba(34, 197, 94, 0.6); }
      50%       { box-shadow: 0 0 14px rgba(34, 197, 94, 1); }
    }

    .live-label { font-family: sans-serif; }

    .ll-counter {
      display: flex;
      flex-direction: column;
      align-items: center;
      background: rgba(103, 232, 249, 0.08);
      border: 1px solid rgba(103, 232, 249, 0.2);
      border-radius: 8px;
      padding: 4px 12px;
      min-width: 60px;
    }
    .counter-val {
      font-size: 18px;
      font-weight: 700;
      color: #67e8f9;
      line-height: 1;
    }
    .counter-label {
      font-size: 9px;
      color: #64748b;
      text-transform: uppercase;
      letter-spacing: 1px;
      font-family: sans-serif;
    }

    /* ── Controls ── */
    .ll-controls {
      display: flex;
      align-items: center;
      gap: 8px;
      padding: 8px 20px;
      background: rgba(16, 22, 36, 0.9);
      border-bottom: 1px solid rgba(36, 48, 80, 0.6);
      flex-shrink: 0;
      flex-wrap: wrap;
    }

    .ctrl-btn {
      display: flex;
      align-items: center;
      gap: 5px;
      background: none;
      border: 1px solid rgba(58, 74, 112, 0.5);
      border-radius: 6px;
      color: #94a3b8;
      font-size: 12px;
      font-family: sans-serif;
      padding: 4px 10px;
      cursor: pointer;
      transition: all 0.15s;
      white-space: nowrap;
    }
    .ctrl-btn mat-icon { font-size: 16px; height: 16px; width: 16px; }
    .ctrl-btn:hover {
      color: #c084fc;
      border-color: rgba(192, 132, 252, 0.5);
      background: rgba(192, 132, 252, 0.08);
    }
    .ctrl-btn.ctrl-active {
      color: #67e8f9;
      border-color: rgba(103, 232, 249, 0.5);
      background: rgba(103, 232, 249, 0.08);
    }
    .ctrl-btn.ctrl-clear:hover {
      color: #f87171;
      border-color: rgba(248, 113, 113, 0.5);
      background: rgba(248, 113, 113, 0.08);
    }
    .ctrl-btn.ctrl-deselect:hover {
      color: #94a3b8;
      border-color: rgba(148, 163, 184, 0.5);
      background: rgba(148, 163, 184, 0.08);
    }
    .ctrl-btn.ctrl-llm {
      color: #c084fc;
      border-color: rgba(192, 132, 252, 0.4);
      background: rgba(192, 132, 252, 0.08);
      font-weight: 600;
    }
    .ctrl-btn.ctrl-llm:hover {
      color: #e879f9;
      border-color: rgba(232, 121, 249, 0.6);
      background: rgba(232, 121, 249, 0.15);
      box-shadow: 0 0 10px rgba(192, 132, 252, 0.3);
    }

    .ctrl-divider {
      width: 1px;
      height: 24px;
      background: rgba(58, 74, 112, 0.5);
      flex-shrink: 0;
    }

    .ctrl-spacer { flex: 1; }

    /* ── Level filter chips ── */
    .level-filter {
      display: flex;
      gap: 4px;
      flex-wrap: wrap;
    }

    .lvl-chip {
      padding: 2px 8px;
      border-radius: 10px;
      font-size: 10px;
      font-weight: 700;
      font-family: sans-serif;
      letter-spacing: 0.5px;
      cursor: pointer;
      border: 1px solid transparent;
      opacity: 0.4;
      transition: opacity 0.15s, box-shadow 0.15s;
    }
    .lvl-chip.lc-active { opacity: 1; }

    .lc-error   { background: rgba(248,113,113,0.15); color: #f87171; border-color: rgba(248,113,113,0.3); }
    .lc-warning { background: rgba(251,191,36,0.15);  color: #fbbf24; border-color: rgba(251,191,36,0.3); }
    .lc-info    { background: rgba(96,165,250,0.15);  color: #60a5fa; border-color: rgba(96,165,250,0.3); }
    .lc-debug   { background: rgba(167,139,250,0.15); color: #a78bfa; border-color: rgba(167,139,250,0.3); }
    .lc-trace   { background: rgba(148,163,184,0.12); color: #94a3b8; border-color: rgba(148,163,184,0.25); }
    .lc-unknown { background: rgba(148,163,184,0.10); color: #64748b; border-color: rgba(148,163,184,0.2); }

    /* ── Paused badge ── */
    .paused-badge {
      display: flex;
      align-items: center;
      gap: 5px;
      font-size: 11px;
      font-family: sans-serif;
      color: #fbbf24;
      background: rgba(251, 191, 36, 0.12);
      border: 1px solid rgba(251, 191, 36, 0.3);
      border-radius: 6px;
      padding: 3px 10px;
      animation: blink-badge 1.5s ease-in-out infinite;
    }
    @keyframes blink-badge {
      0%, 100% { opacity: 1; }
      50%       { opacity: 0.6; }
    }

    /* ── Log list ── */
    .ll-log-wrap {
      flex: 1;
      overflow-y: auto;
      padding: 4px 0;
      scroll-behavior: smooth;
    }

    .ll-row {
      display: flex;
      align-items: baseline;
      gap: 10px;
      padding: 2px 20px;
      font-size: 12px;
      line-height: 1.6;
      border-left: 3px solid transparent;
      transition: background 0.1s;
      cursor: pointer;
      user-select: none;
    }
    .ll-row:hover { background: rgba(255, 255, 255, 0.05); }
    .ll-row.ll-selected {
      background: rgba(192, 132, 252, 0.12) !important;
      border-left-color: #c084fc !important;
      outline: 1px solid rgba(192, 132, 252, 0.25);
    }
    .ll-row.ll-selected:hover { background: rgba(192, 132, 252, 0.18) !important; }

    /* ── Selection indicator ── */
    .ll-sel-indicator {
      flex-shrink: 0;
      width: 18px;
      display: flex;
      align-items: center;
      justify-content: center;
    }
    .sel-check {
      font-size: 14px !important;
      height: 14px !important;
      width: 14px !important;
      color: #c084fc;
    }
    .sel-empty {
      font-size: 14px !important;
      height: 14px !important;
      width: 14px !important;
      color: #334155;
      opacity: 0;
      transition: opacity 0.1s;
    }
    .ll-row:hover .sel-empty { opacity: 0.5; }

    .ll-error   { border-left-color: #f87171; background: rgba(248,113,113,0.04); }
    .ll-warning { border-left-color: #fbbf24; background: rgba(251,191,36,0.03); }
    .ll-debug   { border-left-color: #a78bfa; }
    .ll-trace   { border-left-color: #475569; }

    .ll-ts {
      color: #475569;
      flex-shrink: 0;
      font-size: 11px;
      min-width: 100px;
    }

    .ll-lvl {
      flex-shrink: 0;
      font-size: 10px;
      font-weight: 700;
      letter-spacing: 0.5px;
      min-width: 56px;
      text-align: center;
      padding: 0 4px;
      border-radius: 3px;
    }
    .lvl-error   { color: #f87171; background: rgba(248,113,113,0.15); }
    .lvl-warning { color: #fbbf24; background: rgba(251,191,36,0.15); }
    .lvl-info    { color: #60a5fa; background: rgba(96,165,250,0.12); }
    .lvl-debug   { color: #a78bfa; background: rgba(167,139,250,0.12); }
    .lvl-trace   { color: #94a3b8; background: rgba(148,163,184,0.10); }
    .lvl-unknown { color: #64748b; background: rgba(100,116,139,0.10); }

    .ll-msg {
      color: #cbd5e1;
      word-break: break-all;
      white-space: pre-wrap;
      flex: 1;
    }
    .ll-error   .ll-msg { color: #fca5a5; }
    .ll-warning .ll-msg { color: #fde68a; }

    /* ── Empty state ── */
    .ll-empty {
      display: flex;
      flex-direction: column;
      align-items: center;
      justify-content: center;
      height: 100%;
      gap: 12px;
      color: #475569;
      font-family: sans-serif;
    }
    .ll-empty mat-icon {
      font-size: 48px;
      height: 48px;
      width: 48px;
      opacity: 0.3;
      color: #67e8f9;
    }
    .ll-empty p { margin: 0; font-size: 14px; }
    .ll-empty-hint { font-size: 12px; opacity: 0.7; }
  `],
})
export class LiveLogsComponent implements OnInit, OnDestroy, AfterViewChecked {

  @ViewChild('logWrap') logWrapRef!: ElementRef<HTMLDivElement>;

  // ── Params from route ──────────────────────────────────────────────────────
  labelKey   = '';
  labelValue = '';
  sourceName = '';

  get logQuery(): string {
    return `{${this.labelKey}="${this.labelValue}"}`;
  }

  // ── State ──────────────────────────────────────────────────────────────────
  connected = false;
  paused    = false;
  autoScroll = true;

  allLevels: LogLevel[] = ALL_LEVELS;
  selectedLevels = new Set<LogLevel>(ALL_LEVELS);

  /** Full ring-buffer of received entries (newest at end for auto-scroll). */
  private entries: LogEntry[] = [];

  /** Entries buffered while paused — flushed on resume. */
  private pauseBuffer: LogEntry[] = [];

  bufferedWhilePaused = 0;

  /** Whether we need to scroll to bottom on next AfterViewChecked. */
  private shouldScroll = false;

  private eventSource: EventSource | null = null;

  /** Keys of currently selected entries (epochMillis + message hash). */
  selectedEntries = new Set<string>();

  constructor(
    private readonly route: ActivatedRoute,
    private readonly router: Router,
    private readonly cdr: ChangeDetectorRef,
    private readonly zone: NgZone,
    private readonly llmTaskService: LlmTaskService,
    private readonly snackBar: MatSnackBar,
    private readonly dialog: MatDialog,
  ) {}

  // ── Computed ───────────────────────────────────────────────────────────────

  get filteredEntries(): LogEntry[] {
    if (this.selectedLevels.size === ALL_LEVELS.length) return this.entries;
    return this.entries.filter(e => this.selectedLevels.has(e.level));
  }

  // ── Lifecycle ──────────────────────────────────────────────────────────────

  ngOnInit(): void {
    this.route.queryParams.subscribe(params => {
      this.labelKey   = params['labelKey']   ?? 'service_name';
      this.labelValue = params['labelValue'] ?? '';
      this.sourceName = params['sourceName'] ?? this.labelValue;
      this.connect();
      this.cdr.markForCheck();
    });
  }

  ngOnDestroy(): void {
    this.disconnect();
  }

  ngAfterViewChecked(): void {
    if (this.shouldScroll && this.autoScroll && this.logWrapRef) {
      const el = this.logWrapRef.nativeElement;
      el.scrollTop = el.scrollHeight;
      this.shouldScroll = false;
    }
  }

  // ── Controls ───────────────────────────────────────────────────────────────

  goBack(): void {
    this.router.navigate(['/']);
  }

  togglePause(): void {
    this.paused = !this.paused;
    if (!this.paused) {
      // Flush buffered entries
      this.pushEntries(this.pauseBuffer);
      this.pauseBuffer = [];
      this.bufferedWhilePaused = 0;
    }
    this.cdr.markForCheck();
  }

  toggleAutoScroll(): void {
    this.autoScroll = !this.autoScroll;
    if (this.autoScroll) {
      this.shouldScroll = true;
    }
    this.cdr.markForCheck();
  }

  confirmClearLogs(): void {
    const ref = this.dialog.open(ConfirmClearDialogComponent, {
      data: { title: 'Clear displayed logs?', body: 'All currently displayed log lines will be removed from view.' } satisfies ConfirmClearData,
      width: '420px',
    });
    ref.afterClosed().subscribe((confirmed: boolean) => {
      if (confirmed) this.clearLogs();
    });
  }

  clearLogs(): void {
    this.entries = [];
    this.pauseBuffer = [];
    this.bufferedWhilePaused = 0;
    this.selectedEntries = new Set();
    this.cdr.markForCheck();
  }

  // ── Selection ──────────────────────────────────────────────────────────────

  entryKey(entry: LogEntry): string {
    return `${entry.epochMillis}::${entry.message}`;
  }

  toggleEntrySelection(entry: LogEntry): void {
    const key = this.entryKey(entry);
    if (this.selectedEntries.has(key)) {
      this.selectedEntries.delete(key);
    } else {
      this.selectedEntries.add(key);
    }
    this.selectedEntries = new Set(this.selectedEntries); // trigger CD
    this.cdr.markForCheck();
  }

  clearSelection(): void {
    this.selectedEntries = new Set();
    this.cdr.markForCheck();
  }

  // ── LLM Analyze ────────────────────────────────────────────────────────────

  analyzeSelected(): void {
    const selected = this.filteredEntries.filter(e => this.selectedEntries.has(this.entryKey(e)));
    if (selected.length === 0) return;

    // Build a compact log block for the prompt
    const logBlock = selected
      .map(e => `[${new Date(e.epochMillis).toISOString()}] [${e.level}] ${e.message}`)
      .join('\n');

    const prompt =
      `You are an expert SRE / DevOps engineer. Analyze the following ${selected.length} log lines ` +
      `from the log stream "${this.logQuery}" and provide:\n` +
      `1. A concise summary of what is happening.\n` +
      `2. Root cause hypothesis (if determinable).\n` +
      `3. Recommended remediation steps.\n` +
      `4. Severity assessment (critical / high / medium / low).\n\n` +
      `LOG LINES:\n\`\`\`\n${logBlock}\n\`\`\``;

    const title = `Live Logs – ${this.sourceName || this.labelValue} (${selected.length} lines)`;
    const context = `Log stream: ${this.logQuery}`;

    this.llmTaskService.submit(title, context, prompt);

    this.snackBar.open(
      `🤖 LLM analysis queued for ${selected.length} log line${selected.length !== 1 ? 's' : ''}. Check AI Tasks for results.`,
      'View',
      { duration: 5000 }
    ).onAction().subscribe(() => {
      this.router.navigate(['/llm-requests']);
    });

    // Clear selection after submitting
    this.clearSelection();
  }

  toggleLevel(level: LogLevel): void {
    if (this.selectedLevels.has(level)) {
      this.selectedLevels.delete(level);
    } else {
      this.selectedLevels.add(level);
    }
    this.selectedLevels = new Set(this.selectedLevels); // trigger CD
    this.cdr.markForCheck();
  }

  // ── SSE ────────────────────────────────────────────────────────────────────

  private connect(): void {
    this.disconnect();
    if (!this.labelKey || !this.labelValue) return;

    const url = `/api/monitoring/loki/live-stream`
      + `?labelKey=${encodeURIComponent(this.labelKey)}`
      + `&labelValue=${encodeURIComponent(this.labelValue)}`
      + `&maxLines=200`;

    const es = new EventSource(url);

    es.addEventListener('entry', (event: MessageEvent) => {
      this.zone.run(() => {
        try {
          const raw = JSON.parse(event.data);
          const entry: LogEntry = {
            epochMillis: raw.epochMillis ?? Date.now(),
            timestamp:   raw.timestamp  ?? new Date().toISOString(),
            level:       (raw.level as LogLevel) ?? 'UNKNOWN',
            message:     raw.message ?? '',
            labels:      raw.labels,
          };
          if (this.paused) {
            this.pauseBuffer.push(entry);
            this.bufferedWhilePaused = this.pauseBuffer.length;
          } else {
            this.pushEntries([entry]);
          }
          this.cdr.markForCheck();
        } catch (e) {
          console.warn('[LiveLogs] Failed to parse entry', e);
        }
      });
    });

    es.addEventListener('heartbeat', () => {
      this.zone.run(() => {
        if (!this.connected) {
          this.connected = true;
          this.cdr.markForCheck();
        }
      });
    });

    es.onopen = () => {
      this.zone.run(() => {
        this.connected = true;
        this.cdr.markForCheck();
      });
    };

    es.onerror = () => {
      this.zone.run(() => {
        this.connected = false;
        this.cdr.markForCheck();
      });
      es.close();
      this.eventSource = null;
      // Reconnect after 5 s
      setTimeout(() => {
        if (this.labelKey && this.labelValue) this.connect();
      }, 5000);
    };

    this.eventSource = es;
  }

  private disconnect(): void {
    if (this.eventSource) {
      this.eventSource.close();
      this.eventSource = null;
    }
  }

  // ── Ring-buffer helpers ────────────────────────────────────────────────────

  private pushEntries(incoming: LogEntry[]): void {
    if (incoming.length === 0) return;
    // Sort incoming oldest-first so they append in chronological order
    const sorted = [...incoming].sort((a, b) => a.epochMillis - b.epochMillis);
    this.entries = [...this.entries, ...sorted];
    // Cap ring-buffer
    if (this.entries.length > MAX_ENTRIES) {
      this.entries = this.entries.slice(this.entries.length - MAX_ENTRIES);
    }
    this.shouldScroll = true;
  }
}
