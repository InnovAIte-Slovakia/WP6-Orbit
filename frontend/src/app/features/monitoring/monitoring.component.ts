import {
  Component,
  OnInit,
  OnDestroy,
  ChangeDetectionStrategy,
  ChangeDetectorRef,
} from '@angular/core';
import { CommonModule } from '@angular/common';
import { MatTabsModule } from '@angular/material/tabs';
import { MatIconModule } from '@angular/material/icon';
import { MatButtonModule } from '@angular/material/button';
import { MatChipsModule } from '@angular/material/chips';
import { MatTooltipModule } from '@angular/material/tooltip';
import { MatBadgeModule } from '@angular/material/badge';
import { MatDialog, MatDialogModule } from '@angular/material/dialog';
import { Subscription } from 'rxjs';
import { ConfirmClearDialogComponent, ConfirmClearData } from '../../shared/confirm-clear-dialog.component';
import {
  MonitoringService,
  MonitoringEntry,
  MonitoringLevel,
  MonitoringSource,
} from '../../services/monitoring.service';

const ALL_LEVELS: MonitoringLevel[] = ['ERROR', 'WARNING', 'INFO', 'DEBUG', 'TRACE', 'UNKNOWN'];

@Component({
  selector: 'app-monitoring',
  standalone: true,
  changeDetection: ChangeDetectionStrategy.OnPush,
  imports: [
    CommonModule,
    MatTabsModule,
    MatIconModule,
    MatButtonModule,
    MatChipsModule,
    MatTooltipModule,
    MatBadgeModule,
    MatDialogModule,
  ],
  template: `
    <div class="monitoring-container">
      <div class="monitoring-header">
        <div class="header-title">
          <mat-icon>monitor_heart</mat-icon>
          <h1>Real-Time Monitoring</h1>
        </div>
        <div class="header-actions">
          <button mat-stroked-button (click)="confirmClearAll()" matTooltip="Clear all buffers">
            <mat-icon>clear_all</mat-icon>
            Clear
          </button>
        </div>
      </div>

      <mat-tab-group animationDuration="200ms" class="monitoring-tabs">

        <!-- ── Prometheus Tab ─────────────────────────────────────────────── -->
        <mat-tab>
          <ng-template mat-tab-label>
            <mat-icon class="tab-icon prometheus-icon">show_chart</mat-icon>
            <span>Prometheus</span>
            <span class="entry-count" *ngIf="prometheusEntries.length > 0">
              {{ prometheusEntries.length }}
            </span>
          </ng-template>

          <div class="tab-content">
            <div class="source-status">
              <span class="status-dot" [class.connected]="prometheusConnected"></span>
              <span class="status-label">{{ prometheusConnected ? 'Live' : 'Connecting…' }}</span>
              <button mat-icon-button (click)="clear('PROMETHEUS')" matTooltip="Clear Prometheus entries">
                <mat-icon>delete_sweep</mat-icon>
              </button>
            </div>

            <div class="entries-list" *ngIf="prometheusEntries.length > 0; else emptyPrometheus">
              <div
                *ngFor="let entry of prometheusEntries; trackBy: trackByEpoch"
                class="entry-row prometheus-entry"
                [class.level-error]="entry.level === 'ERROR'"
                [class.level-warning]="entry.level === 'WARNING'"
              >
                <span class="entry-time">{{ entry.timestamp | date:'HH:mm:ss' }}</span>
                <span class="entry-metric">{{ entry.metricName }}</span>
                <span class="entry-value">{{ entry.value | number:'1.0-4' }}</span>
                <span class="entry-labels" *ngIf="entry.labels">
                  <span *ngFor="let kv of entry.labels | keyvalue" class="label-chip">
                    {{ kv.key }}={{ kv.value }}
                  </span>
                </span>
              </div>
            </div>
            <ng-template #emptyPrometheus>
              <div class="empty-state">
                <mat-icon>show_chart</mat-icon>
                <p>Waiting for Prometheus metrics…</p>
              </div>
            </ng-template>
          </div>
        </mat-tab>

        <!-- ── Loki Tab ───────────────────────────────────────────────────── -->
        <mat-tab>
          <ng-template mat-tab-label>
            <mat-icon class="tab-icon loki-icon">article</mat-icon>
            <span>Loki</span>
            <span class="entry-count" *ngIf="lokiEntries.length > 0">
              {{ filteredLokiEntries.length }}<ng-container *ngIf="filteredLokiEntries.length !== lokiEntries.length">/{{ lokiEntries.length }}</ng-container>
            </span>
          </ng-template>

          <div class="tab-content">
            <div class="source-status">
              <span class="status-dot" [class.connected]="lokiConnected"></span>
              <span class="status-label">{{ lokiConnected ? 'Live' : 'Connecting…' }}</span>

              <!-- ── Severity multi-select filter ── -->
              <div class="severity-filter" role="group" aria-label="Filter by log severity">
                <button
                  *ngFor="let lvl of allLevels"
                  class="severity-chip"
                  [class]="'sev-' + lvl.toLowerCase()"
                  [class.active]="isLevelSelected(lvl)"
                  (click)="toggleLevel(lvl)"
                  [matTooltip]="isLevelSelected(lvl) ? 'Hide ' + lvl : 'Show ' + lvl"
                  type="button"
                >
                  {{ lvl }}
                </button>
                <button
                  class="severity-chip sev-all"
                  [class.active]="allLevelsSelected"
                  (click)="selectAllLevels()"
                  matTooltip="Show all levels"
                  type="button"
                >ALL</button>
              </div>

              <button mat-icon-button (click)="clear('LOKI')" matTooltip="Clear Loki entries">
                <mat-icon>delete_sweep</mat-icon>
              </button>
            </div>

            <div class="entries-list" *ngIf="filteredLokiEntries.length > 0; else emptyLoki">
              <div
                *ngFor="let entry of filteredLokiEntries; trackBy: trackByEpoch"
                class="entry-row loki-entry"
                [class.level-error]="entry.level === 'ERROR'"
                [class.level-warning]="entry.level === 'WARNING'"
                [class.level-debug]="entry.level === 'DEBUG'"
              >
                <span class="entry-time">{{ entry.timestamp | date:'HH:mm:ss.SSS' }}</span>
                <span class="level-badge" [class]="'badge-' + (entry.level | lowercase)">
                  {{ entry.level }}
                </span>
                <span class="service-badge" *ngIf="getServiceName(entry) as svc" [matTooltip]="svc">
                  {{ svc | slice:0:20 }}
                </span>
                <span class="entry-message">{{ entry.message | slice:0:300 }}</span>
                <span class="entry-labels" *ngIf="entry.labels">
                  <span *ngFor="let kv of entry.labels | keyvalue" class="label-chip">
                    {{ kv.key }}={{ kv.value }}
                  </span>
                </span>
              </div>
            </div>
            <ng-template #emptyLoki>
              <div class="empty-state">
                <mat-icon>article</mat-icon>
                <p *ngIf="lokiEntries.length === 0">Waiting for Loki log entries…</p>
                <p *ngIf="lokiEntries.length > 0">No entries match the selected severity filters.</p>
              </div>
            </ng-template>
          </div>
        </mat-tab>

        <!-- ── Tempo Tab ──────────────────────────────────────────────────── -->
        <mat-tab>
          <ng-template mat-tab-label>
            <mat-icon class="tab-icon tempo-icon">timeline</mat-icon>
            <span>Tempo</span>
            <span class="entry-count" *ngIf="tempoEntries.length > 0">
              {{ tempoEntries.length }}
            </span>
          </ng-template>

          <div class="tab-content">
            <div class="source-status">
              <span class="status-dot" [class.connected]="tempoConnected"></span>
              <span class="status-label">{{ tempoConnected ? 'Live' : 'Connecting…' }}</span>
              <button mat-icon-button (click)="clear('TEMPO')" matTooltip="Clear Tempo entries">
                <mat-icon>delete_sweep</mat-icon>
              </button>
            </div>

            <div class="entries-list" *ngIf="tempoEntries.length > 0; else emptyTempo">
              <div
                *ngFor="let entry of tempoEntries; trackBy: trackByEpoch"
                class="entry-row tempo-entry"
              >
                <span class="entry-time">{{ entry.timestamp | date:'HH:mm:ss' }}</span>
                <span class="trace-id" [matTooltip]="entry.traceId ?? ''">
                  {{ (entry.traceId ?? '') | slice:0:8 }}…
                </span>
                <span class="entry-span">{{ entry.rootSpanName }}</span>
                <span class="entry-duration" [class.slow]="(entry.durationMs ?? 0) > 1000">
                  {{ entry.durationMs }}ms
                </span>
                <span class="entry-labels" *ngIf="entry.labels">
                  <span *ngFor="let kv of entry.labels | keyvalue" class="label-chip">
                    {{ kv.key }}={{ kv.value }}
                  </span>
                </span>
              </div>
            </div>
            <ng-template #emptyTempo>
              <div class="empty-state">
                <mat-icon>timeline</mat-icon>
                <p>Waiting for Tempo traces…</p>
              </div>
            </ng-template>
          </div>
        </mat-tab>

      </mat-tab-group>
    </div>
  `,
  styles: [`
    .monitoring-container {
      display: flex;
      flex-direction: column;
      height: calc(100vh - 64px);
      background: transparent;
      color: #8892b0;
      font-family: 'JetBrains Mono', 'Fira Code', 'Consolas', monospace;
    }

    .monitoring-header {
      display: flex;
      align-items: center;
      justify-content: space-between;
      padding: 12px 20px;
      background: rgba(13, 18, 32, 0.95);
      border-bottom: 1px solid rgba(36, 48, 80, 0.7);
      backdrop-filter: blur(8px);

      .header-title {
        display: flex;
        align-items: center;
        gap: 10px;

        mat-icon {
          color: #60a5fa;
          font-size: 24px;
          filter: drop-shadow(0 0 6px rgba(96, 165, 250, 0.5));
        }
        h1 {
          margin: 0;
          font-size: 18px;
          font-weight: 700;
          color: #e8eaf6;
          font-family: inherit;
          letter-spacing: 0.5px;
        }
      }
    }

    .monitoring-tabs {
      flex: 1;
      overflow: hidden;

      ::ng-deep .mat-mdc-tab-body-wrapper {
        flex: 1;
        overflow: hidden;
      }

      ::ng-deep .mat-mdc-tab-body-content {
        height: 100%;
        overflow: hidden;
      }

      ::ng-deep .mat-mdc-tab-header {
        background: rgba(8, 12, 24, 0.95);
        border-bottom: 1px solid rgba(36, 48, 80, 0.6);
      }

      ::ng-deep .mat-mdc-tab-label-container {
        background: transparent;
      }

      ::ng-deep .mdc-tab__text-label {
        color: #4a5568;
      }

      ::ng-deep .mdc-tab--active .mdc-tab__text-label {
        color: #e8a83a;
      }

      ::ng-deep .mdc-tab-indicator__content--underline {
        border-color: #e8a83a;
      }
    }

    .tab-icon {
      margin-right: 6px;
      font-size: 18px;
      height: 18px;
      width: 18px;
    }

    .prometheus-icon { color: #e6522c; filter: drop-shadow(0 0 3px rgba(230, 82, 44, 0.5)); }
    .loki-icon       { color: #f5a623; filter: drop-shadow(0 0 3px rgba(245, 166, 35, 0.5)); }
    .tempo-icon      { color: #a371f7; filter: drop-shadow(0 0 3px rgba(163, 113, 247, 0.5)); }

    .entry-count {
      margin-left: 8px;
      background: rgba(36, 48, 80, 0.6);
      color: #8892b0;
      border-radius: 10px;
      padding: 1px 7px;
      font-size: 11px;
      font-weight: 600;
    }

    .tab-content {
      display: flex;
      flex-direction: column;
      height: 100%;
      overflow: hidden;
    }

    .source-status {
      display: flex;
      align-items: center;
      gap: 8px;
      padding: 6px 16px;
      background: rgba(13, 18, 32, 0.8);
      border-bottom: 1px solid rgba(36, 48, 80, 0.5);
      font-size: 12px;
      flex-wrap: wrap;

      .status-dot {
        width: 8px;
        height: 8px;
        border-radius: 50%;
        background: #4a5568;
        transition: background 0.3s, box-shadow 0.3s;
        flex-shrink: 0;

        &.connected {
          background: #22c55e;
          box-shadow: 0 0 8px rgba(34, 197, 94, 0.8);
        }
      }

      .status-label { color: #4a5568; font-size: 12px; flex-shrink: 0; }
    }

    /* ── Severity filter chips ─────────────────────────────────────────── */
    .severity-filter {
      display: flex;
      align-items: center;
      gap: 4px;
      flex-wrap: wrap;
      margin-left: 4px;
    }

    .severity-chip {
      display: inline-flex;
      align-items: center;
      border: 1px solid transparent;
      border-radius: 3px;
      padding: 1px 7px;
      font-size: 9px;
      font-weight: 700;
      text-transform: uppercase;
      letter-spacing: 0.4px;
      cursor: pointer;
      background: transparent;
      font-family: inherit;
      transition: background 0.15s, border-color 0.15s, opacity 0.15s;
      opacity: 0.35;
      line-height: 1.6;

      &.active { opacity: 1; }

      /* Per-level colours (inactive = dimmed, active = vivid) */
      &.sev-error   { border-color: rgba(239, 68, 68, 0.5);   color: #f87171; }
      &.sev-error.active   { background: rgba(239, 68, 68, 0.15);   border-color: #f87171; }

      &.sev-warning { border-color: rgba(245, 158, 11, 0.5);  color: #fbbf24; }
      &.sev-warning.active { background: rgba(245, 158, 11, 0.15);  border-color: #fbbf24; }

      &.sev-info    { border-color: rgba(59, 130, 246, 0.5);  color: #60a5fa; }
      &.sev-info.active    { background: rgba(59, 130, 246, 0.15);  border-color: #60a5fa; }

      &.sev-debug   { border-color: rgba(74, 85, 104, 0.5);   color: #9ca3af; }
      &.sev-debug.active   { background: rgba(74, 85, 104, 0.2);    border-color: #9ca3af; }

      &.sev-trace   { border-color: rgba(192, 132, 252, 0.5); color: #c084fc; }
      &.sev-trace.active   { background: rgba(192, 132, 252, 0.12); border-color: #c084fc; }

      &.sev-unknown { border-color: rgba(74, 85, 104, 0.4);   color: #6b7280; }
      &.sev-unknown.active { background: rgba(74, 85, 104, 0.15);   border-color: #6b7280; }

      &.sev-all     { border-color: rgba(136, 146, 176, 0.4); color: #8892b0; }
      &.sev-all.active     { background: rgba(136, 146, 176, 0.12); border-color: #8892b0; }

      &:hover { opacity: 0.85; }
      &.active:hover { opacity: 1; }
    }

    .entries-list {
      flex: 1;
      overflow-y: auto;
      padding: 4px 0;

      &::-webkit-scrollbar { width: 4px; }
      &::-webkit-scrollbar-track { background: rgba(4, 6, 13, 0.5); }
      &::-webkit-scrollbar-thumb { background: rgba(36, 48, 80, 0.8); border-radius: 2px; }
    }

    .entry-row {
      display: flex;
      align-items: baseline;
      gap: 10px;
      padding: 4px 16px;
      border-bottom: 1px solid rgba(13, 18, 32, 0.8);
      font-size: 12px;
      line-height: 1.5;
      transition: background 0.15s;
      flex-wrap: wrap;
      color: #8892b0;

      &:hover { background: rgba(22, 30, 48, 0.5); }

      &.level-error   { border-left: 2px solid #ef4444; color: #fca5a5; }
      &.level-warning { border-left: 2px solid #f59e0b; color: #fcd34d; }
      &.level-debug   { border-left: 2px solid #4a5568; }
    }

    .entry-time {
      color: #4a5568;
      font-size: 11px;
      white-space: nowrap;
      flex-shrink: 0;
    }

    .entry-metric {
      color: #60a5fa;
      font-weight: 600;
      flex-shrink: 0;
    }

    .entry-value {
      color: #34d399;
      font-weight: 600;
      flex-shrink: 0;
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
      font-family: monospace;
      cursor: help;
      flex-shrink: 0;
    }

    .entry-duration {
      color: #34d399;
      font-weight: 600;
      flex-shrink: 0;

      &.slow { color: #ef4444; }
    }

    .entry-labels {
      display: flex;
      flex-wrap: wrap;
      gap: 4px;
    }

    .label-chip {
      background: rgba(36, 48, 80, 0.5);
      color: #8892b0;
      border-radius: 4px;
      padding: 1px 6px;
      font-size: 10px;
      white-space: nowrap;
      border: 1px solid rgba(58, 74, 112, 0.3);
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

    .service-badge {
      background: rgba(99, 102, 241, 0.15);
      color: #a5b4fc;
      border: 1px solid rgba(99, 102, 241, 0.3);
      border-radius: 3px;
      padding: 0 6px;
      font-size: 10px;
      font-weight: 600;
      white-space: nowrap;
      flex-shrink: 0;
      max-width: 140px;
      overflow: hidden;
      text-overflow: ellipsis;
      cursor: default;
    }

    .empty-state {
      display: flex;
      flex-direction: column;
      align-items: center;
      justify-content: center;
      height: 200px;
      color: #4a5568;
      gap: 12px;

      mat-icon { font-size: 48px; height: 48px; width: 48px; opacity: 0.25; }
      p { margin: 0; font-size: 13px; letter-spacing: 0.5px; }
    }
  `]
})
export class MonitoringComponent implements OnInit, OnDestroy {

  prometheusEntries: MonitoringEntry[] = [];
  lokiEntries: MonitoringEntry[] = [];
  tempoEntries: MonitoringEntry[] = [];

  prometheusConnected = false;
  lokiConnected = false;
  tempoConnected = false;

  /** All possible severity levels shown in the filter bar. */
  readonly allLevels: MonitoringLevel[] = ALL_LEVELS;

  /** Currently selected (visible) severity levels. Starts with all selected. */
  selectedLevels = new Set<MonitoringLevel>(ALL_LEVELS);

  private readonly subs: Subscription[] = [];

  constructor(
    private readonly monitoringService: MonitoringService,
    private readonly cdr: ChangeDetectorRef,
    private readonly dialog: MatDialog,
  ) {}

  ngOnInit(): void {
    this.connectSource('PROMETHEUS');
    this.connectSource('LOKI');
    this.connectSource('TEMPO');
  }

  ngOnDestroy(): void {
    this.subs.forEach(s => s.unsubscribe());
    this.monitoringService.disconnectAll();
  }

  // ── Severity filter ────────────────────────────────────────────────────────

  get filteredLokiEntries(): MonitoringEntry[] {
    if (this.selectedLevels.size === ALL_LEVELS.length) return this.lokiEntries;
    return this.lokiEntries.filter(e => this.selectedLevels.has(e.level));
  }

  get allLevelsSelected(): boolean {
    return this.selectedLevels.size === ALL_LEVELS.length;
  }

  isLevelSelected(level: MonitoringLevel): boolean {
    return this.selectedLevels.has(level);
  }

  toggleLevel(level: MonitoringLevel): void {
    if (this.selectedLevels.has(level)) {
      // Don't allow deselecting the last active level
      if (this.selectedLevels.size === 1) return;
      this.selectedLevels.delete(level);
    } else {
      this.selectedLevels.add(level);
    }
    this.cdr.markForCheck();
  }

  selectAllLevels(): void {
    this.selectedLevels = new Set<MonitoringLevel>(ALL_LEVELS);
    this.cdr.markForCheck();
  }

  // ── General ───────────────────────────────────────────────────────────────

  clear(source: MonitoringSource): void {
    this.monitoringService.clear(source);
  }

  confirmClearAll(): void {
    const ref = this.dialog.open(ConfirmClearDialogComponent, {
      data: { title: 'Clear all buffers?', body: 'Buffers for Prometheus, Loki and Tempo will be cleared. This cannot be undone.' } satisfies ConfirmClearData,
      width: '420px',
    });
    ref.afterClosed().subscribe((confirmed: boolean) => {
      if (confirmed) this.clearAll();
    });
  }

  clearAll(): void {
    this.monitoringService.clear('PROMETHEUS');
    this.monitoringService.clear('LOKI');
    this.monitoringService.clear('TEMPO');
  }

  trackByEpoch(_: number, entry: MonitoringEntry): number {
    return entry.epochMillis;
  }

  /**
   * Extract the service/app name from a log entry's labels.
   * Priority: service_name (OTel) → service (Ashlin) → app → container → null
   */
  getServiceName(entry: MonitoringEntry): string | null {
    const labels = entry.labels;
    if (!labels) return null;
    return labels['service_name'] || labels['service'] || labels['app'] || labels['container'] || null;
  }

  private connectSource(source: MonitoringSource): void {
    const sub = this.monitoringService.stream(source).subscribe(entries => {
      switch (source) {
        case 'PROMETHEUS':
          this.prometheusEntries = entries;
          this.prometheusConnected = true;
          break;
        case 'LOKI':
          this.lokiEntries = entries;
          this.lokiConnected = true;
          break;
        case 'TEMPO':
          this.tempoEntries = entries;
          this.tempoConnected = true;
          break;
      }
      this.cdr.markForCheck();
    });
    this.subs.push(sub);
    this.monitoringService.connect(source);
  }
}
