import {
  Component,
  OnInit,
  OnDestroy,
  ChangeDetectionStrategy,
  ChangeDetectorRef,
} from '@angular/core';

import { DomSanitizer, SafeHtml } from '@angular/platform-browser';
import DOMPurify from 'dompurify';
import { MatIconModule } from '@angular/material/icon';
import { MatButtonModule } from '@angular/material/button';
import { MatTooltipModule } from '@angular/material/tooltip';
import { MatDialog, MatDialogModule } from '@angular/material/dialog';
import { Subscription } from 'rxjs';
import { LlmTaskService, LlmTask } from '../../services/llm-task.service';
import { ConfirmClearDialogComponent, ConfirmClearData } from '../../shared/confirm-clear-dialog.component';

@Component({
  selector: 'app-llm-requests',
  standalone: true,
  changeDetection: ChangeDetectionStrategy.OnPush,
  imports: [
    MatIconModule,
    MatButtonModule,
    MatTooltipModule,
    MatDialogModule
],
  template: `
    <div class="lr-root">
    
      <!-- ── Header ──────────────────────────────────────────────────────────── -->
      <div class="lr-header">
        <div class="lr-header-left">
          <mat-icon class="lr-header-icon">psychology</mat-icon>
          <span class="lr-title">LLM Requests</span>
          <span class="lr-subtitle">Background AI analysis tasks</span>
        </div>
        <div class="lr-header-right">
          @if (pendingCount > 0) {
            <span class="lr-stat">
              <span class="lr-pending-dot"></span>
              {{ pendingCount }} running
            </span>
          }
          @if (pendingCount === 0 && tasks.length > 0) {
            <span class="lr-stat">
              <mat-icon style="font-size:14px;height:14px;width:14px;color:var(--status-up)">check_circle</mat-icon>
              All done
            </span>
          }
    
          <!-- Expand / Collapse all -->
          @if (tasks.length > 0) {
            <button class="lr-action-btn"
              (click)="expandAll()"
              matTooltip="Expand all cards"
              [disabled]="allExpanded">
              <mat-icon>unfold_more</mat-icon>
              <span>Expand all</span>
            </button>
            <button class="lr-action-btn"
              (click)="collapseAll()"
              matTooltip="Collapse all cards"
              [disabled]="allCollapsed">
              <mat-icon>unfold_less</mat-icon>
              <span>Collapse all</span>
            </button>
          }
    
          @if (hasDone) {
            <button class="lr-clear-btn"
              (click)="confirmDismissAll()"
              matTooltip="Clear all completed tasks">
              <mat-icon>clear_all</mat-icon>
              <span>Clear done</span>
            </button>
          }
        </div>
      </div>
    
      <!-- ── Empty state ─────────────────────────────────────────────────────── -->
      @if (tasks.length === 0) {
        <div class="lr-empty">
          <mat-icon>psychology_alt</mat-icon>
          <span>No LLM requests yet</span>
          <span class="lr-empty-sub">
            Use the <strong>LLM Analyze</strong> or <strong>LLM Summarize</strong> buttons
            anywhere in the app to submit analysis requests. They run in the background
            and results appear here.
          </span>
        </div>
      }
    
      <!-- ── Task list ───────────────────────────────────────────────────────── -->
      @if (tasks.length > 0) {
        <div class="lr-list">
          @for (task of tasks; track trackTask($index, task)) {
            <div
              class="lr-card"
              [class.lr-card-running]="task.status === 'running' || task.status === 'pending'"
              [class.lr-card-done]="task.status === 'done'"
              [class.lr-card-error]="task.status === 'error'"
              [class.lr-card-cancelled]="task.status === 'cancelled'"
              [class.lr-card-collapsed]="isCollapsed(task.id)">
              <!-- Card header – click to toggle expand/collapse -->
              <div class="lr-card-header"
                (click)="toggleCard(task.id)"
                [class.lr-card-header-clickable]="true">
                <div class="lr-card-status-icon">
                  @if (task.status === 'pending') {
                    <mat-icon class="lr-icon-pending">hourglass_empty</mat-icon>
                  }
                  @if (task.status === 'running') {
                    <mat-icon class="lr-icon-running spin">sync</mat-icon>
                  }
                  @if (task.status === 'done') {
                    <mat-icon class="lr-icon-done">check_circle</mat-icon>
                  }
                  @if (task.status === 'error') {
                    <mat-icon class="lr-icon-error">error</mat-icon>
                  }
                  @if (task.status === 'cancelled') {
                    <mat-icon class="lr-icon-cancelled">block</mat-icon>
                  }
                </div>
                <div class="lr-card-meta">
                  <span class="lr-card-title">{{ task.title }}</span>
                  <span class="lr-card-context">{{ task.context }}</span>
                </div>
                <div class="lr-card-actions">
                  <span class="lr-card-time">{{ formatTime(task.createdAt) }}</span>
                  <!-- Chevron toggle indicator -->
                  <span class="lr-chevron">
                    <mat-icon>{{ isCollapsed(task.id) ? 'expand_more' : 'expand_less' }}</mat-icon>
                  </span>
                  <!-- Cancel button for active tasks -->
                  @if (task.status === 'pending' || task.status === 'running') {
                    <button class="lr-dismiss-btn lr-cancel-btn"
                      (click)="$event.stopPropagation(); cancel(task.id)"
                      matTooltip="Cancel">
                      <mat-icon>stop</mat-icon>
                    </button>
                  }
                  <!-- Dismiss button for terminal tasks -->
                  @if (task.status === 'done' || task.status === 'error' || task.status === 'cancelled') {
                    <button class="lr-dismiss-btn"
                      (click)="$event.stopPropagation(); dismiss(task.id)"
                      matTooltip="Dismiss">
                      <mat-icon>close</mat-icon>
                    </button>
                  }
                </div>
              </div>
              <!-- Collapsible body -->
              @if (!isCollapsed(task.id)) {
                <div class="lr-card-body">
                  <!-- Running: status message + animated dots -->
                  @if (task.status === 'pending' || task.status === 'running') {
                    <div class="lr-card-running-body">
                      <div class="lr-dots">
                        <span></span><span></span><span></span>
                      </div>
                      <span class="lr-status-msg">{{ task.statusMsg || 'Waiting…' }}</span>
                    </div>
                  }
                  <!-- Done: result -->
                  @if (task.status === 'done' && task.result) {
                    <div class="lr-card-result">
                      <div class="lr-result-text" [innerHTML]="renderMarkdown(task.result)"></div>
                    </div>
                  }
                  <!-- Cancelled -->
                  @if (task.status === 'cancelled') {
                    <div class="lr-card-cancelled-body">
                      <mat-icon>block</mat-icon>
                      <span>Analysis cancelled</span>
                    </div>
                  }
                  <!-- Error -->
                  @if (task.status === 'error') {
                    <div class="lr-card-error-body">
                      <mat-icon>warning</mat-icon>
                      <span>{{ task.error }}</span>
                    </div>
                  }
                  <!-- Duration -->
                  @if (task.finishedAt) {
                    <div class="lr-card-footer">
                      <mat-icon style="font-size:12px;height:12px;width:12px;">timer</mat-icon>
                      <span>Completed in {{ formatDuration(task.createdAt, task.finishedAt) }}</span>
                      <span class="lr-footer-sep">·</span>
                      <span>{{ formatTime(task.finishedAt) }}</span>
                    </div>
                  }
                </div>
                }<!-- /lr-card-body -->
              </div>
            }
          </div>
        }
    
      </div>
    `,
  styles: [`
    /* ── Root ─────────────────────────────────────────────────────────────────── */
    .lr-root {
      display: flex;
      flex-direction: column;
      min-height: calc(100vh - 64px);
      background: var(--space-void);
      font-family: 'Roboto', sans-serif;
    }

    /* ── Header ───────────────────────────────────────────────────────────────── */
    .lr-header {
      display: flex;
      align-items: center;
      justify-content: space-between;
      padding: 14px 24px;
      background: var(--space-deep);
      border-bottom: 1px solid var(--space-border);
      flex-shrink: 0;
    }
    .lr-header-left { display: flex; align-items: center; gap: 12px; }
    .lr-header-icon {
      font-size: 28px; height: 28px; width: 28px;
      color: var(--nebula-purple);
    }
    .lr-title {
      font-size: 20px; font-weight: 700; color: var(--text-primary);
      letter-spacing: 1px; text-transform: uppercase;
    }
    .lr-subtitle { font-size: 12px; color: var(--text-secondary); }
    .lr-header-right { display: flex; align-items: center; gap: 10px; }
    .lr-stat {
      display: flex; align-items: center; gap: 6px;
      font-size: 13px; color: var(--text-secondary);
    }
    .lr-pending-dot {
      width: 8px; height: 8px; border-radius: 50%;
      background: var(--nebula-purple);
      box-shadow: 0 0 8px var(--nebula-purple);
      animation: blink-dot 1.2s ease-in-out infinite;
    }
    @keyframes blink-dot { 0%, 100% { opacity: 1; } 50% { opacity: 0.3; } }

    /* Shared button base */
    .lr-action-btn, .lr-clear-btn {
      display: flex; align-items: center; gap: 6px;
      background: rgba(255,255,255,0.05);
      border: 1px solid var(--space-border);
      border-radius: 6px;
      color: var(--text-secondary);
      font-size: 12px; padding: 5px 10px;
      cursor: pointer;
      transition: all 0.2s;
    }
    .lr-action-btn:hover:not(:disabled), .lr-clear-btn:hover {
      background: rgba(255,255,255,0.08);
      color: var(--text-primary);
      border-color: var(--space-border-glow);
    }
    .lr-action-btn:disabled {
      opacity: 0.35;
      cursor: not-allowed;
    }
    .lr-action-btn mat-icon, .lr-clear-btn mat-icon { font-size: 16px; height: 16px; width: 16px; }

    /* ── Empty state ──────────────────────────────────────────────────────────── */
    .lr-empty {
      flex: 1;
      display: flex; flex-direction: column; align-items: center; justify-content: center;
      gap: 12px; color: var(--text-muted); padding: 60px 40px; text-align: center;
    }
    .lr-empty mat-icon { font-size: 64px; height: 64px; width: 64px; opacity: 0.25; }
    .lr-empty > span:nth-child(2) { font-size: 18px; color: var(--text-secondary); }
    .lr-empty-sub {
      font-size: 13px; color: var(--text-muted); max-width: 480px; line-height: 1.6;
    }
    .lr-empty-sub strong { color: var(--nebula-purple); }

    /* ── Task list ────────────────────────────────────────────────────────────── */
    .lr-list {
      flex: 1;
      padding: 20px 24px;
      display: flex; flex-direction: column; gap: 10px;
      overflow-y: auto;
    }

    /* ── Card ─────────────────────────────────────────────────────────────────── */
    .lr-card {
      background: var(--space-surface);
      border: 1px solid var(--space-border);
      border-radius: 10px;
      overflow: hidden;
      transition: border-color 0.3s, box-shadow 0.3s;
    }
    .lr-card-running {
      border-color: rgba(157,92,240,0.5);
      box-shadow: 0 0 20px rgba(157,92,240,0.1);
      animation: card-pulse 2s ease-in-out infinite;
    }
    @keyframes card-pulse {
      0%, 100% { box-shadow: 0 0 20px rgba(157,92,240,0.1); }
      50% { box-shadow: 0 0 30px rgba(157,92,240,0.2); }
    }
    .lr-card-done { border-color: rgba(34,197,94,0.3); }
    .lr-card-error { border-color: rgba(239,68,68,0.4); }
    .lr-card-cancelled { border-color: rgba(148,163,184,0.3); }

    /* Collapsed card: no bottom radius on header */
    .lr-card-collapsed .lr-card-header {
      border-radius: 0;
    }

    /* Card header */
    .lr-card-header {
      display: flex; align-items: center; gap: 12px;
      padding: 12px 16px;
      background: var(--space-elevated);
      border-bottom: 1px solid var(--space-border);
      user-select: none;
    }
    .lr-card-header-clickable {
      cursor: pointer;
      transition: background 0.15s;
    }
    .lr-card-header-clickable:hover {
      background: rgba(255,255,255,0.04);
    }
    /* When collapsed, no bottom border on header (it IS the bottom) */
    .lr-card-collapsed .lr-card-header {
      border-bottom: none;
    }

    .lr-card-status-icon { flex-shrink: 0; }
    .lr-icon-pending { color: var(--text-muted); font-size: 20px; height: 20px; width: 20px; }
    .lr-icon-running { color: var(--nebula-purple); font-size: 20px; height: 20px; width: 20px; }
    .lr-icon-done { color: var(--status-up); font-size: 20px; height: 20px; width: 20px; }
    .lr-icon-error { color: var(--status-down); font-size: 20px; height: 20px; width: 20px; }
    .lr-icon-cancelled { color: var(--text-muted); font-size: 20px; height: 20px; width: 20px; }

    .lr-card-meta { flex: 1; min-width: 0; display: flex; flex-direction: column; gap: 2px; }
    .lr-card-title {
      font-size: 14px; font-weight: 700; color: var(--text-primary);
      white-space: nowrap; overflow: hidden; text-overflow: ellipsis;
    }
    .lr-card-context { font-size: 11px; color: var(--text-muted); }

    .lr-card-actions { display: flex; align-items: center; gap: 6px; flex-shrink: 0; }
    .lr-card-time { font-size: 11px; color: var(--text-muted); }

    /* Chevron */
    .lr-chevron {
      display: flex; align-items: center;
      color: var(--text-muted);
      transition: transform 0.2s;
    }
    .lr-chevron mat-icon { font-size: 18px; height: 18px; width: 18px; }

    .lr-dismiss-btn {
      background: transparent; border: none; cursor: pointer;
      color: var(--text-muted); padding: 2px; border-radius: 4px;
      display: flex; align-items: center;
      transition: color 0.2s, background 0.2s;
    }
    .lr-dismiss-btn:hover { color: var(--text-primary); background: rgba(255,255,255,0.05); }
    .lr-dismiss-btn mat-icon { font-size: 16px; height: 16px; width: 16px; }

    /* ── Card body (collapsible) ──────────────────────────────────────────────── */
    .lr-card-body {
      animation: body-expand 0.18s ease-out;
    }
    @keyframes body-expand {
      from { opacity: 0; transform: translateY(-4px); }
      to   { opacity: 1; transform: translateY(0); }
    }

    /* Running body */
    .lr-card-running-body {
      display: flex; align-items: center; gap: 12px;
      padding: 14px 16px;
      color: var(--text-secondary); font-size: 13px;
    }
    .lr-dots { display: flex; gap: 5px; }
    .lr-dots span {
      width: 8px; height: 8px; border-radius: 50%;
      background: var(--nebula-purple);
      animation: dot-bounce 1.4s ease-in-out infinite;
    }
    .lr-dots span:nth-child(2) { animation-delay: 0.2s; }
    .lr-dots span:nth-child(3) { animation-delay: 0.4s; }
    @keyframes dot-bounce {
      0%, 80%, 100% { transform: scale(0.6); opacity: 0.4; }
      40% { transform: scale(1); opacity: 1; }
    }
    .lr-status-msg { font-style: italic; color: var(--text-muted); }

    /* Result body */
    .lr-card-result {
      padding: 16px;
      max-height: 600px;
      overflow-y: auto;
    }
    .lr-card-result::-webkit-scrollbar { width: 4px; }
    .lr-card-result::-webkit-scrollbar-track { background: transparent; }
    .lr-card-result::-webkit-scrollbar-thumb { background: var(--space-border); border-radius: 2px; }

    .lr-result-text {
      font-size: 13px; color: var(--text-primary); line-height: 1.7;
      word-break: break-word;
    }
    .lr-result-text strong { color: var(--ring-amber); font-weight: 700; }
    .lr-result-text em { color: var(--nebula-cyan); font-style: normal; font-weight: 600; }

    /* Cancelled body */
    .lr-card-cancelled-body {
      display: flex; align-items: center; gap: 10px;
      padding: 14px 16px;
      color: var(--text-muted); font-size: 13px; font-style: italic;
    }
    .lr-card-cancelled-body mat-icon { font-size: 18px; height: 18px; width: 18px; flex-shrink: 0; }

    /* Error body */
    .lr-card-error-body {
      display: flex; align-items: center; gap: 10px;
      padding: 14px 16px;
      color: #ef4444; font-size: 13px;
    }
    .lr-card-error-body mat-icon { font-size: 18px; height: 18px; width: 18px; flex-shrink: 0; }

    /* Cancel button – red tint on hover to signal destructive action */
    .lr-cancel-btn:hover { color: #ef4444 !important; background: rgba(239,68,68,0.08) !important; }

    /* Footer */
    .lr-card-footer {
      display: flex; align-items: center; gap: 6px;
      padding: 8px 16px;
      background: var(--space-deep);
      border-top: 1px solid var(--space-border);
      font-size: 11px; color: var(--text-muted);
    }
    .lr-card-footer mat-icon { color: var(--text-muted); }
    .lr-footer-sep { opacity: 0.4; }

    /* ── Spin animation ───────────────────────────────────────────────────────── */
    .spin { animation: spin 1.5s linear infinite; }
    @keyframes spin { from { transform: rotate(0deg); } to { transform: rotate(360deg); } }

    /* ── Markdown styles ──────────────────────────────────────────────────────── */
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
    .llm-table {
      border-collapse: collapse; width: 100%; margin: 8px 0; font-size: 12px;
    }
    .llm-table th {
      background: rgba(124,58,237,0.2); color: var(--nebula-purple);
      font-weight: 700; text-align: left; padding: 5px 10px;
      border: 1px solid rgba(124,58,237,0.3); white-space: nowrap;
    }
    .llm-table td {
      padding: 4px 10px; border: 1px solid rgba(255,255,255,0.08);
      color: var(--text-primary); vertical-align: top;
    }
    .llm-table tr:nth-child(even) td { background: rgba(255,255,255,0.03); }
    .llm-table tr:hover td { background: rgba(124,58,237,0.08); }
  `],
})
export class LlmRequestsComponent implements OnInit, OnDestroy {

  tasks: LlmTask[] = [];
  pendingCount = 0;

  /** Set of task IDs that are currently collapsed */
  private collapsedIds = new Set<string>();

  private sub: Subscription | null = null;

  constructor(
    private readonly llmTaskService: LlmTaskService,
    private readonly sanitizer: DomSanitizer,
    private readonly cdr: ChangeDetectorRef,
    private readonly dialog: MatDialog,
  ) {}

  ngOnInit(): void {
    // Mark all completed tasks as read when user visits this screen
    this.llmTaskService.markAllRead();

    this.sub = this.llmTaskService.tasks$.subscribe(tasks => {
      this.tasks = tasks;
      this.pendingCount = tasks.filter(t => t.status === 'pending' || t.status === 'running').length;
      this.cdr.markForCheck();
    });
  }

  ngOnDestroy(): void {
    this.sub?.unsubscribe();
  }

  // ── Expand / Collapse ─────────────────────────────────────────────────────

  isCollapsed(id: string): boolean {
    return this.collapsedIds.has(id);
  }

  toggleCard(id: string): void {
    if (this.collapsedIds.has(id)) {
      this.collapsedIds.delete(id);
    } else {
      this.collapsedIds.add(id);
    }
    // Force new Set reference for change detection
    this.collapsedIds = new Set(this.collapsedIds);
    this.cdr.markForCheck();
  }

  expandAll(): void {
    this.collapsedIds = new Set();
    this.cdr.markForCheck();
  }

  collapseAll(): void {
    this.collapsedIds = new Set(this.tasks.map(t => t.id));
    this.cdr.markForCheck();
  }

  get allExpanded(): boolean {
    return this.tasks.length > 0 && this.collapsedIds.size === 0;
  }

  get allCollapsed(): boolean {
    return this.tasks.length > 0 && this.tasks.every(t => this.collapsedIds.has(t.id));
  }

  // ── Task actions ──────────────────────────────────────────────────────────

  get hasDone(): boolean {
    return this.tasks.some(t => t.status === 'done' || t.status === 'error' || t.status === 'cancelled');
  }

  cancel(id: string): void {
    this.collapsedIds.delete(id);
    this.llmTaskService.cancel(id);
  }

  dismiss(id: string): void {
    this.collapsedIds.delete(id);
    this.llmTaskService.dismiss(id);
  }

  confirmDismissAll(): void {
    const ref = this.dialog.open(ConfirmClearDialogComponent, {
      data: { title: 'Clear completed tasks?', body: 'All completed LLM tasks will be dismissed.' } satisfies ConfirmClearData,
      width: '420px',
    });
    ref.afterClosed().subscribe((confirmed: boolean) => {
      if (confirmed) this.dismissAll();
    });
  }

  dismissAll(): void {
    // Remove dismissed IDs from collapsed set
    const doneIds = new Set(
      this.tasks.filter(t => t.status === 'done' || t.status === 'error' || t.status === 'cancelled').map(t => t.id)
    );
    this.collapsedIds = new Set([...this.collapsedIds].filter(id => !doneIds.has(id)));
    this.llmTaskService.dismissAll();
  }

  trackTask(_: number, t: LlmTask): string { return t.id; }

  // ── Formatting ────────────────────────────────────────────────────────────

  formatTime(ms: number): string {
    return new Date(ms).toLocaleTimeString('en-GB', { hour: '2-digit', minute: '2-digit', second: '2-digit' });
  }

  formatDuration(start: number, end: number): string {
    const ms = end - start;
    if (ms < 1000) return `${ms}ms`;
    if (ms < 60_000) return `${(ms / 1000).toFixed(1)}s`;
    return `${Math.floor(ms / 60_000)}m ${Math.round((ms % 60_000) / 1000)}s`;
  }

  // ── Markdown rendering ────────────────────────────────────────────────────

  renderMarkdown(text: string): SafeHtml {
    const lines = text.split('\n');
    const processedLines: string[] = [];
    let i = 0;

    while (i < lines.length) {
      const line = lines[i];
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

    const html = processedLines.join('\n')
      .replace(/\*\*(.+?)\*\*/g, '<strong>$1</strong>')
      .replace(/(?<!\*)\*(?!\*)([^*\n]+)(?<!\*)\*(?!\*)/g, '<em>$1</em>')
      .replace(/`([^`]+)`/g, '<code class="llm-code">$1</code>')
      .replace(/^#### (.+)$/gm, '<div class="llm-h4">$1</div>')
      .replace(/^### (.+)$/gm, '<div class="llm-h3">$1</div>')
      .replace(/^## (.+)$/gm, '<div class="llm-h2">$1</div>')
      .replace(/^# (.+)$/gm, '<div class="llm-h1">$1</div>')
      .replace(/^\d+\. (.+)$/gm, '<div class="llm-li">• $1</div>')
      .replace(/^[-•] (.+)$/gm, '<div class="llm-li">• $1</div>')
      .replaceAll('\n', '<br>');

    const sanitized = DOMPurify.sanitize(html);
    return this.sanitizer.bypassSecurityTrustHtml(sanitized); // NOSONAR
  }

  private convertMarkdownTable(tableLines: string[]): string {
    const rows = tableLines
      .filter(l => !/^\s*\|[-:| ]+\|\s*$/.test(l))
      .map(l => l.replace(/^\s*\|/, '').replace(/\|\s*$/, '').split('|').map(c => c.trim()));

    if (rows.length === 0) return tableLines.join('\n');

    const [header, ...body] = rows;

    const renderCell = (c: string): string => `<td>${c}</td>`;
    const renderRow = (r: string[]): string => `<tr>${r.map(renderCell).join('')}</tr>`;

    const thCells = header.map(h => `<th>${h}</th>`).join('');
    const bodyRows = body.map(renderRow).join('');
    return `<table class="llm-table"><thead><tr>${thCells}</tr></thead><tbody>${bodyRows}</tbody></table>`;
  }
}
