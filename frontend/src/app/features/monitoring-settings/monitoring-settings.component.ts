import {
  Component,
  OnInit,
  ChangeDetectionStrategy,
  ChangeDetectorRef,
} from '@angular/core';

import { FormsModule } from '@angular/forms';
import { RouterLink } from '@angular/router';
import { MatIconModule } from '@angular/material/icon';
import { MatButtonModule } from '@angular/material/button';
import { MatTooltipModule } from '@angular/material/tooltip';
import { MatProgressSpinnerModule } from '@angular/material/progress-spinner';
import { MatSnackBar, MatSnackBarModule } from '@angular/material/snack-bar';
import {
  MonitoringConfigService,
  MonitoringIntervalConfig,
} from '../../services/monitoring-config.service';


interface IntervalField {
  label: string;
  description: string;
  icon: string;
  iconColor: string;
  source: 'prometheus' | 'loki' | 'tempo';
  key: keyof MonitoringIntervalConfig['prometheus'] | keyof MonitoringIntervalConfig['loki'] | keyof MonitoringIntervalConfig['tempo'];
  value: number;
  min: number;
  max: number;
  step: number;
}

@Component({
  selector: 'app-monitoring-settings',
  standalone: true,
  changeDetection: ChangeDetectionStrategy.OnPush,
  imports: [
    FormsModule,
    RouterLink,
    MatIconModule,
    MatButtonModule,
    MatTooltipModule,
    MatProgressSpinnerModule,
    MatSnackBarModule
],
  template: `
    <div class="settings-container">
    
      <!-- ── Header ──────────────────────────────────────────────────────── -->
      <div class="settings-header">
        <div class="header-left">
          <a routerLink="/agents/manage" class="back-link" matTooltip="Back to Manage">
            <mat-icon>arrow_back</mat-icon>
          </a>
          <mat-icon class="header-icon">timer</mat-icon>
          <div>
            <h1>Monitoring Poll Intervals</h1>
            <span class="subtitle">Configure how often each data source is queried</span>
          </div>
        </div>
        <div class="header-actions">
          <button mat-stroked-button (click)="load()" [disabled]="loading" matTooltip="Reload current values from backend">
            @if (loading) {
              <mat-spinner diameter="16" class="btn-spinner"></mat-spinner>
            }
            @if (!loading) {
              <mat-icon>refresh</mat-icon>
            }
            Reload
          </button>
          <button mat-raised-button color="primary" (click)="save()" [disabled]="saving || loading">
            @if (saving) {
              <mat-spinner diameter="16" class="btn-spinner"></mat-spinner>
            }
            @if (!saving) {
              <mat-icon>save</mat-icon>
            }
            Save Changes
          </button>
        </div>
      </div>
    
      <!-- ── Info banner ─────────────────────────────────────────────────── -->
      <div class="info-banner">
        <mat-icon>info_outline</mat-icon>
        <span>
          Changes take effect for <strong>new SSE connections</strong> (page reload or reconnect).
          Existing live streams keep their current interval until reconnected.
          Settings are <strong>in-memory only</strong> – restart resets to
          <code>application.yml</code> defaults.
        </span>
      </div>
    
      <!-- ── Error state ─────────────────────────────────────────────────── -->
      @if (error) {
        <div class="error-banner">
          <mat-icon>error_outline</mat-icon>
          <span>{{ error }}</span>
          <button mat-icon-button (click)="load()" matTooltip="Retry">
            <mat-icon>refresh</mat-icon>
          </button>
        </div>
      }
    
      <!-- ── Cards ──────────────────────────────────────────────────────── -->
      @if (!loading || fields.length > 0) {
        <div class="cards-grid">
          <!-- Prometheus -->
          <div class="source-card prometheus-card">
            <div class="card-header">
              <mat-icon class="source-icon prometheus-icon">show_chart</mat-icon>
              <div>
                <h2>Prometheus</h2>
                <span class="card-subtitle">Instant PromQL query – metrics change slowly</span>
              </div>
            </div>
            <div class="fields">
              <div class="field-row">
                <div class="field-info">
                  <span class="field-label">Poll Interval</span>
                  <span class="field-desc">How often to query <code>/api/v1/query</code></span>
                </div>
                <div class="field-control">
                  <input
                    type="number"
                    class="interval-input"
                    [(ngModel)]="prometheusInterval"
                    [min]="5" [max]="3600" [step]="5"
                    (change)="clampField('prometheus', 'pollIntervalSeconds')"
                    />
                  <span class="unit">s</span>
                  <span class="human-readable">{{ humanize(prometheusInterval) }}</span>
                </div>
              </div>
            </div>
          </div>
          <!-- Loki -->
          <div class="source-card loki-card">
            <div class="card-header">
              <mat-icon class="source-icon loki-icon">article</mat-icon>
              <div>
                <h2>Loki</h2>
                <span class="card-subtitle">LogQL query_range – three independent streams</span>
              </div>
            </div>
            <div class="fields">
              <div class="field-row">
                <div class="field-info">
                  <span class="field-label">Default Stream</span>
                  <span class="field-desc">
                    <code>/loki/stream</code> – all OTel-instrumented services
                    <br/>Lookback window = <strong>2 × interval</strong>
                  </span>
                </div>
                <div class="field-control">
                  <input
                    type="number"
                    class="interval-input"
                    [(ngModel)]="lokiInterval"
                    [min]="5" [max]="3600" [step]="5"
                    (change)="clampLoki('pollIntervalSeconds')"
                    />
                  <span class="unit">s</span>
                  <span class="human-readable">{{ humanize(lokiInterval) }}</span>
                </div>
              </div>
              <div class="field-row">
                <div class="field-info">
                  <span class="field-label">Orbit Agent Stream</span>
                  <span class="field-desc">
                    <code>/orbit-agent/stream</code> – Orbit's own agent reports
                    <br/>1st poll looks back 1 h; subsequent = <strong>2 × interval</strong>
                  </span>
                </div>
                <div class="field-control">
                  <input
                    type="number"
                    class="interval-input"
                    [(ngModel)]="lokiOrbitAgentInterval"
                    [min]="5" [max]="3600" [step]="5"
                    (change)="clampLoki('orbitAgentPollIntervalSeconds')"
                    />
                  <span class="unit">s</span>
                  <span class="human-readable">{{ humanize(lokiOrbitAgentInterval) }}</span>
                </div>
              </div>
              <div class="field-row">
                <div class="field-info">
                  <span class="field-label">Live-Stream (per service)</span>
                  <span class="field-desc">
                    <code>/loki/live-stream</code> – per-service live log viewer
                    <br/>1st poll looks back 5 min; subsequent = exact window since last poll
                  </span>
                </div>
                <div class="field-control">
                  <input
                    type="number"
                    class="interval-input"
                    [(ngModel)]="lokiLiveStreamInterval"
                    [min]="5" [max]="3600" [step]="5"
                    (change)="clampLoki('liveStreamPollIntervalSeconds')"
                    />
                  <span class="unit">s</span>
                  <span class="human-readable">{{ humanize(lokiLiveStreamInterval) }}</span>
                </div>
              </div>
            </div>
          </div>
          <!-- Tempo -->
          <div class="source-card tempo-card">
            <div class="card-header">
              <mat-icon class="source-icon tempo-icon">timeline</mat-icon>
              <div>
                <h2>Tempo</h2>
                <span class="card-subtitle">Trace search via Grafana datasource API</span>
              </div>
            </div>
            <div class="fields">
              <div class="field-row">
                <div class="field-info">
                  <span class="field-label">Poll Interval</span>
                  <span class="field-desc">How often to query Tempo for recent traces</span>
                </div>
                <div class="field-control">
                  <input
                    type="number"
                    class="interval-input"
                    [(ngModel)]="tempoInterval"
                    [min]="5" [max]="3600" [step]="5"
                    (change)="clampField('tempo', 'pollIntervalSeconds')"
                    />
                  <span class="unit">s</span>
                  <span class="human-readable">{{ humanize(tempoInterval) }}</span>
                </div>
              </div>
            </div>
          </div>
        </div>
      }
    
      <!-- ── Loading skeleton ────────────────────────────────────────────── -->
      @if (loading && fields.length === 0) {
        <div class="loading-state">
          <mat-spinner diameter="40"></mat-spinner>
          <span>Loading configuration…</span>
        </div>
      }
    
    </div>
    `,
  styles: [`
    :host {
      display: block;
      font-family: 'JetBrains Mono', 'Fira Code', 'Consolas', monospace;
    }

    .settings-container {
      max-width: 900px;
      margin: 0 auto;
      padding: 24px 20px 48px;
      color: #8892b0;
    }

    /* ── Header ─────────────────────────────────────────────────────────── */
    .settings-header {
      display: flex;
      align-items: center;
      justify-content: space-between;
      margin-bottom: 20px;
      flex-wrap: wrap;
      gap: 12px;
    }

    .header-left {
      display: flex;
      align-items: center;
      gap: 12px;
    }

    .back-link {
      display: flex;
      align-items: center;
      color: #4a5568;
      text-decoration: none;
      transition: color 0.2s;
      &:hover { color: #8892b0; }
    }

    .header-icon {
      color: #60a5fa;
      font-size: 28px;
      height: 28px;
      width: 28px;
      filter: drop-shadow(0 0 6px rgba(96, 165, 250, 0.4));
    }

    h1 {
      margin: 0 0 2px;
      font-size: 20px;
      font-weight: 700;
      color: #e8eaf6;
      letter-spacing: 0.3px;
    }

    .subtitle {
      font-size: 12px;
      color: #4a5568;
    }

    .header-actions {
      display: flex;
      gap: 10px;
      align-items: center;
    }

    .btn-spinner {
      display: inline-block;
      margin-right: 6px;
    }

    /* ── Banners ─────────────────────────────────────────────────────────── */
    .info-banner, .error-banner {
      display: flex;
      align-items: flex-start;
      gap: 10px;
      padding: 12px 16px;
      border-radius: 6px;
      font-size: 12px;
      line-height: 1.6;
      margin-bottom: 24px;

      mat-icon { flex-shrink: 0; font-size: 18px; height: 18px; width: 18px; margin-top: 1px; }
      code {
        background: rgba(36, 48, 80, 0.6);
        border-radius: 3px;
        padding: 0 4px;
        font-size: 11px;
        color: #60a5fa;
      }
      strong { color: #e8eaf6; }
    }

    .info-banner {
      background: rgba(59, 130, 246, 0.08);
      border: 1px solid rgba(59, 130, 246, 0.2);
      color: #8892b0;
      mat-icon { color: #60a5fa; }
    }

    .error-banner {
      background: rgba(239, 68, 68, 0.08);
      border: 1px solid rgba(239, 68, 68, 0.25);
      color: #fca5a5;
      mat-icon { color: #ef4444; }
    }

    /* ── Cards grid ──────────────────────────────────────────────────────── */
    .cards-grid {
      display: flex;
      flex-direction: column;
      gap: 20px;
    }

    .source-card {
      background: rgba(13, 18, 32, 0.9);
      border: 1px solid rgba(36, 48, 80, 0.7);
      border-radius: 10px;
      overflow: hidden;
      backdrop-filter: blur(8px);
    }

    .card-header {
      display: flex;
      align-items: center;
      gap: 14px;
      padding: 16px 20px;
      border-bottom: 1px solid rgba(36, 48, 80, 0.5);

      h2 {
        margin: 0 0 2px;
        font-size: 15px;
        font-weight: 700;
        color: #e8eaf6;
      }
    }

    .card-subtitle {
      font-size: 11px;
      color: #4a5568;
    }

    .source-icon {
      font-size: 26px;
      height: 26px;
      width: 26px;
      flex-shrink: 0;
    }

    .prometheus-icon { color: #e6522c; filter: drop-shadow(0 0 4px rgba(230, 82, 44, 0.4)); }
    .loki-icon       { color: #f5a623; filter: drop-shadow(0 0 4px rgba(245, 166, 35, 0.4)); }
    .tempo-icon      { color: #a371f7; filter: drop-shadow(0 0 4px rgba(163, 113, 247, 0.4)); }

    .prometheus-card { border-left: 3px solid rgba(230, 82, 44, 0.5); }
    .loki-card       { border-left: 3px solid rgba(245, 166, 35, 0.5); }
    .tempo-card      { border-left: 3px solid rgba(163, 113, 247, 0.5); }

    /* ── Fields ──────────────────────────────────────────────────────────── */
    .fields {
      padding: 4px 0;
    }

    .field-row {
      display: flex;
      align-items: center;
      justify-content: space-between;
      padding: 14px 20px;
      border-bottom: 1px solid rgba(13, 18, 32, 0.8);
      gap: 16px;
      flex-wrap: wrap;

      &:last-child { border-bottom: none; }
      &:hover { background: rgba(22, 30, 48, 0.4); }
    }

    .field-info {
      flex: 1;
      min-width: 200px;
    }

    .field-label {
      display: block;
      font-size: 13px;
      font-weight: 600;
      color: #c8d0e0;
      margin-bottom: 4px;
    }

    .field-desc {
      font-size: 11px;
      color: #4a5568;
      line-height: 1.5;

      code {
        background: rgba(36, 48, 80, 0.6);
        border-radius: 3px;
        padding: 0 4px;
        font-size: 10px;
        color: #60a5fa;
      }
      strong { color: #8892b0; }
    }

    .field-control {
      display: flex;
      align-items: center;
      gap: 8px;
      flex-shrink: 0;
    }

    .interval-input {
      width: 80px;
      background: rgba(4, 6, 13, 0.8);
      border: 1px solid rgba(36, 48, 80, 0.8);
      border-radius: 6px;
      color: #e8eaf6;
      font-family: inherit;
      font-size: 15px;
      font-weight: 700;
      padding: 6px 10px;
      text-align: right;
      transition: border-color 0.2s, box-shadow 0.2s;
      outline: none;

      &:focus {
        border-color: #60a5fa;
        box-shadow: 0 0 0 2px rgba(96, 165, 250, 0.15);
      }

      /* Remove browser spin buttons */
      &::-webkit-inner-spin-button,
      &::-webkit-outer-spin-button { opacity: 0.4; }
    }

    .unit {
      font-size: 12px;
      color: #4a5568;
      font-weight: 600;
    }

    .human-readable {
      font-size: 11px;
      color: #4a5568;
      min-width: 60px;
      text-align: left;
    }

    /* ── Loading ─────────────────────────────────────────────────────────── */
    .loading-state {
      display: flex;
      flex-direction: column;
      align-items: center;
      justify-content: center;
      gap: 16px;
      padding: 60px 0;
      color: #4a5568;
      font-size: 13px;
    }
  `],
})
export class MonitoringSettingsComponent implements OnInit {

  loading = false;
  saving  = false;
  error: string | null = null;

  // Flat bound values for ngModel
  prometheusInterval      = 120;
  lokiInterval            = 15;
  lokiOrbitAgentInterval  = 15;
  lokiLiveStreamInterval  = 15;
  tempoInterval           = 120;

  /** Dummy array so the template can check fields.length for skeleton state. */
  fields: unknown[] = [];

  constructor(
    private readonly configService: MonitoringConfigService,
    private readonly snackBar: MatSnackBar,
    private readonly cdr: ChangeDetectorRef,
  ) {}

  ngOnInit(): void {
    this.load();
  }

  load(): void {
    this.loading = true;
    this.error = null;
    this.cdr.markForCheck();

    this.configService.getConfig().subscribe({
      next: (cfg) => {
        this.applyConfig(cfg);
        this.fields = [1]; // mark as loaded
        this.loading = false;
        this.cdr.markForCheck();
      },
      error: (err) => {
        this.error = `Failed to load configuration: ${err?.message ?? err}`;
        this.loading = false;
        this.cdr.markForCheck();
      },
    });
  }

  save(): void {
    this.saving = true;
    this.error = null;
    this.cdr.markForCheck();

    const payload: MonitoringIntervalConfig = {
      prometheus: { pollIntervalSeconds: this.prometheusInterval },
      loki: {
        pollIntervalSeconds:            this.lokiInterval,
        orbitAgentPollIntervalSeconds:  this.lokiOrbitAgentInterval,
        liveStreamPollIntervalSeconds:  this.lokiLiveStreamInterval,
      },
      tempo: { pollIntervalSeconds: this.tempoInterval },
    };

    this.configService.updateConfig(payload).subscribe({
      next: (cfg) => {
        this.applyConfig(cfg);
        this.saving = false;
        this.snackBar.open('Poll intervals saved. Reconnect SSE streams to apply.', 'OK', { duration: 4000 });
        this.cdr.markForCheck();
      },
      error: (err) => {
        this.error = `Failed to save configuration: ${err?.message ?? err}`;
        this.saving = false;
        this.cdr.markForCheck();
      },
    });
  }

  clampField(source: 'prometheus' | 'tempo', _key: string): void {
    if (source === 'prometheus') {
      this.prometheusInterval = this.clamp(this.prometheusInterval);
    } else {
      this.tempoInterval = this.clamp(this.tempoInterval);
    }
    this.cdr.markForCheck();
  }

  clampLoki(key: 'pollIntervalSeconds' | 'orbitAgentPollIntervalSeconds' | 'liveStreamPollIntervalSeconds'): void {
    if (key === 'pollIntervalSeconds')           this.lokiInterval           = this.clamp(this.lokiInterval);
    if (key === 'orbitAgentPollIntervalSeconds') this.lokiOrbitAgentInterval = this.clamp(this.lokiOrbitAgentInterval);
    if (key === 'liveStreamPollIntervalSeconds') this.lokiLiveStreamInterval = this.clamp(this.lokiLiveStreamInterval);
    this.cdr.markForCheck();
  }

  /** Convert seconds to a human-readable string, e.g. "2 min", "30 s". */
  humanize(seconds: number): string {
    if (!seconds || seconds < 1) return '';
    if (seconds < 60)  return `${seconds} s`;
    if (seconds < 3600) {
      const m = Math.floor(seconds / 60);
      const s = seconds % 60;
      return s === 0 ? `${m} min` : `${m}m ${s}s`;
    }
    const h = Math.floor(seconds / 3600);
    const m = Math.floor((seconds % 3600) / 60);
    return m === 0 ? `${h} h` : `${h}h ${m}m`;
  }

  private applyConfig(cfg: MonitoringIntervalConfig): void {
    this.prometheusInterval     = cfg.prometheus.pollIntervalSeconds;
    this.lokiInterval           = cfg.loki.pollIntervalSeconds;
    this.lokiOrbitAgentInterval = cfg.loki.orbitAgentPollIntervalSeconds;
    this.lokiLiveStreamInterval = cfg.loki.liveStreamPollIntervalSeconds;
    this.tempoInterval          = cfg.tempo.pollIntervalSeconds;
  }

  private clamp(v: number): number {
    return Math.min(Math.max(Math.round(v), 5), 3600);
  }
}

