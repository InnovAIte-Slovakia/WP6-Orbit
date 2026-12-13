import { Component, OnInit, ChangeDetectionStrategy, ChangeDetectorRef } from '@angular/core';

import { HttpClient } from '@angular/common/http';
import { Router } from '@angular/router';
import { MatCardModule } from '@angular/material/card';
import { MatTableModule } from '@angular/material/table';
import { MatProgressSpinnerModule } from '@angular/material/progress-spinner';
import { MatIconModule } from '@angular/material/icon';
import { MatButtonModule } from '@angular/material/button';
import { MatTooltipModule } from '@angular/material/tooltip';
import { MatChipsModule } from '@angular/material/chips';
import { MatSnackBar, MatSnackBarModule } from '@angular/material/snack-bar';
import { MatExpansionModule } from '@angular/material/expansion';
import { MatDividerModule } from '@angular/material/divider';
import { forkJoin, of } from 'rxjs';
import { catchError } from 'rxjs/operators';

/** Label keys that are the primary "source name" identifiers in Loki. */
const PRIMARY_LABEL_KEYS = new Set([
  'service_name',
  'service',
  'job',
  'app',
  'container',
]);

/** Label keys that provide secondary context (environment, project, etc.). */
const CONTEXT_LABEL_KEYS = new Set([
  'environment',
  'env',
  'project',
  'namespace',
  'cluster',
  'instance',
]);

export interface LabelRow {
  labelKey: string;
  category: 'primary' | 'context' | 'other';
  values: string[];
  /** All pre-built sample LogQL queries (for all values). */
  allQueries: SampleQuery[];
  /** Currently displayed queries — changes when value chip(s) are clicked. */
  activeQueries: SampleQuery[];
  /** Set of currently selected values (empty = show all). */
  selectedValues: Set<string>;
}

export interface SampleQuery {
  title: string;
  query: string;
}

/** Build queries for a single selected value. */
function buildQueriesForSingle(labelKey: string, value: string): SampleQuery[] {
  return [
    {
      title: `All logs for ${labelKey}="${value}"`,
      query: `{${labelKey}="${value}"}`,
    },
    {
      title: `Errors / fatals for ${labelKey}="${value}"`,
      query: `{${labelKey}="${value}"} |~ "(?i)(error|fatal|exception|panic)"`,
    },
    {
      title: `Warnings for ${labelKey}="${value}"`,
      query: `{${labelKey}="${value}"} |~ "(?i)(warn|warning)"`,
    },
    {
      title: `Last 100 lines for ${labelKey}="${value}"`,
      query: `{${labelKey}="${value}"} | limit 100`,
    },
  ];
}

/** Build OR-condition queries for multiple selected values. */
function buildQueriesForMultiple(labelKey: string, values: string[]): SampleQuery[] {
  const sorted = [...values].sort((a, b) => a.localeCompare(b));
  const orPattern = sorted.join('|');
  return [
    {
      title: `All logs — OR condition (${sorted.length} values)`,
      query: `{${labelKey}=~"${orPattern}"}`,
    },
    {
      title: `Errors / fatals — OR condition`,
      query: `{${labelKey}=~"${orPattern}"} |~ "(?i)(error|fatal|exception|panic)"`,
    },
    {
      title: `Warnings — OR condition`,
      query: `{${labelKey}=~"${orPattern}"} |~ "(?i)(warn|warning)"`,
    },
    {
      title: `Last 100 lines — OR condition`,
      query: `{${labelKey}=~"${orPattern}"} | limit 100`,
    },
    {
      title: `Rate of log lines per minute — OR condition`,
      query: `rate({${labelKey}=~"${orPattern}"}[1m])`,
    },
    {
      title: `Count entries per value (label_values)`,
      query: `sum by (${labelKey}) (count_over_time({${labelKey}=~"${orPattern}"}[5m]))`,
    },
  ];
}

/** Build queries for all values of a label (default state). */
function buildQueriesForAll(labelKey: string, values: string[]): SampleQuery[] {
  const queries: SampleQuery[] = [];

  if (values.length === 0) {
    queries.push(
      {
        title: `All logs with any ${labelKey}`,
        query: `{${labelKey}=~".+"}`,
      },
      {
        title: `Errors / fatals (any ${labelKey})`,
        query: `{${labelKey}=~".+"} |~ "(?i)(error|fatal|exception|panic)"`,
      }
    );
    return queries;
  }

  // Per-value queries (first 5 to keep it manageable)
  values.slice(0, 5).forEach(v => {
    queries.push(
      {
        title: `All logs for ${labelKey}="${v}"`,
        query: `{${labelKey}="${v}"}`,
      },
      {
        title: `Errors for ${labelKey}="${v}"`,
        query: `{${labelKey}="${v}"} |~ "(?i)(error|fatal|exception|panic)"`,
      }
    );
  });

  // Catch-all regex query
  if (values.length > 1) {
    const joined = values.join('|');
    queries.push(
      {
        title: `All values combined`,
        query: `{${labelKey}=~"${joined}"}`,
      },
      {
        title: `Errors – all values combined`,
        query: `{${labelKey}=~"${joined}"} |~ "(?i)(error|fatal|exception|panic)"`,
      }
    );
  }

  return queries;
}

function resolveLabelCategory(key: string): LabelRow['category'] {
  if (PRIMARY_LABEL_KEYS.has(key)) return 'primary';
  if (CONTEXT_LABEL_KEYS.has(key)) return 'context';
  return 'other';
}

@Component({
  selector: 'app-loki-queries',
  standalone: true,
  changeDetection: ChangeDetectionStrategy.OnPush,
  imports: [
    MatCardModule,
    MatTableModule,
    MatProgressSpinnerModule,
    MatIconModule,
    MatButtonModule,
    MatTooltipModule,
    MatChipsModule,
    MatSnackBarModule,
    MatExpansionModule,
    MatDividerModule
],
  template: `
<div class="loki-queries-page">

  <!-- ── Header ─────────────────────────────────────────────────────────── -->
  <div class="page-header">
    <div class="header-left">
      <mat-icon class="header-icon">manage_search</mat-icon>
      <div>
        <h1 class="page-title">Loki Queries</h1>
        <p class="page-subtitle">
          Live label discovery from Loki — all known stream labels, their values,
          and ready-to-use LogQL query samples.
          <strong>Click</strong> a value to filter · <strong>Ctrl+Click</strong> to multi-select (OR condition).
        </p>
      </div>
    </div>
    <button mat-stroked-button (click)="reload()" [disabled]="loading" class="reload-btn">
      <mat-icon>refresh</mat-icon>
      Refresh
    </button>
  </div>

  <!-- ── Combined query banner ─────────────────────────────────────────── -->
  @if (combinedQuery) {
    <div class="combined-query-banner">
      <div class="combined-query-left">
        <mat-icon class="combined-icon">filter_alt</mat-icon>
        <div class="combined-query-content">
          <div class="combined-query-label">Combined LogQL Query (AND between sections · OR within section)</div>
          <code class="combined-query-code">{{ combinedQuery }}</code>
        </div>
      </div>
      <div class="combined-query-actions">
        <button mat-icon-button matTooltip="Copy query" (click)="copy(combinedQuery)" class="copy-btn">
          <mat-icon>content_copy</mat-icon>
        </button>
        <button mat-raised-button color="primary" class="create-flow-btn" (click)="createFlowFromQuery()">
          <mat-icon>smart_toy</mat-icon>
          Build agent from query
        </button>
      </div>
    </div>
  }

  <!-- ── Loading ────────────────────────────────────────────────────────── -->
  @if (loading) {
    <div class="loading-wrap">
      <mat-spinner diameter="48"></mat-spinner>
      <p>Querying Loki label API…</p>
    </div>
  }

  <!-- ── Error ──────────────────────────────────────────────────────────── -->
  @if (!loading && error) {
    <mat-card class="error-card">
      <mat-card-content>
        <mat-icon color="warn">error_outline</mat-icon>
        <span>{{ error }}</span>
      </mat-card-content>
    </mat-card>
  }

  <!-- ── Global sample queries ──────────────────────────────────────────── -->
  @if (!loading && !error) {
    <mat-card class="global-card">
      <mat-card-header>
        <mat-icon mat-card-avatar>star</mat-icon>
        <mat-card-title>Global / Cross-service Queries</mat-card-title>
        <mat-card-subtitle>Queries that span all services at once</mat-card-subtitle>
      </mat-card-header>
      <mat-card-content>
        <div class="query-grid">
          @for (q of globalQueries; track q) {
            <div class="query-item">
              <div class="query-title">{{ q.title }}</div>
              <div class="query-code-wrap">
                <code class="query-code">{{ q.query }}</code>
                <button mat-icon-button matTooltip="Copy query" (click)="copy(q.query)" class="copy-btn">
                  <mat-icon>content_copy</mat-icon>
                </button>
              </div>
            </div>
          }
        </div>
      </mat-card-content>
    </mat-card>
  }

  <!-- ── Label accordion ────────────────────────────────────────────────── -->
  @if (!loading && !error) {
    <mat-card class="table-card">
      <mat-card-header>
        <mat-icon mat-card-avatar>label</mat-icon>
        <mat-card-title>Label Values &amp; Sample Queries</mat-card-title>
        <mat-card-subtitle>
          Discovered from Loki's <code>/loki/api/v1/labels</code> and
          <code>/loki/api/v1/label/&lt;name&gt;/values</code> endpoints.
          <strong>Click</strong> a value chip to filter · <strong>Ctrl+Click</strong> to add to selection (OR).
        </mat-card-subtitle>
      </mat-card-header>
      <mat-card-content>
        <!-- Summary chips -->
        <div class="summary-chips">
          <mat-chip-set>
            <mat-chip class="chip-primary">
              <mat-icon matChipAvatar>dns</mat-icon>
              {{ primaryRows.length }} primary labels
            </mat-chip>
            <mat-chip class="chip-context">
              <mat-icon matChipAvatar>layers</mat-icon>
              {{ contextRows.length }} context labels
            </mat-chip>
            <mat-chip class="chip-other">
              <mat-icon matChipAvatar>more_horiz</mat-icon>
              {{ otherRows.length }} other labels
            </mat-chip>
          </mat-chip-set>
        </div>
        <mat-divider></mat-divider>
        <!-- Accordion per label -->
        <mat-accordion multi>
          @for (row of allRows; track row) {
            <mat-expansion-panel class="label-panel"
              [class.panel-primary]="row.category === 'primary'"
              [class.panel-context]="row.category === 'context'">
              <mat-expansion-panel-header>
                <mat-panel-title>
                  <span class="label-key">{{ row.labelKey }}</span>
                  <span class="category-badge badge-{{ row.category }}">{{ row.category }}</span>
                </mat-panel-title>
                <mat-panel-description>
                  @if (row.values.length > 0) {
                    <span>
                      {{ row.values.length }} value{{ row.values.length !== 1 ? 's' : '' }}:
                      <span class="value-preview">{{ row.values.slice(0, 4).join(', ') }}{{ row.values.length > 4 ? ', …' : '' }}</span>
                    </span>
                  }
                  @if (row.values.length === 0) {
                    <span class="no-values">no values found</span>
                  }
                </mat-panel-description>
              </mat-expansion-panel-header>
              <!-- Values chips -->
              @if (row.values.length > 0) {
                <div class="values-section">
                  <h4 class="section-label">
                    Known values
                    <span class="hint">(click to filter · Ctrl+click to multi-select)</span>
                  </h4>
                  <mat-chip-set>
                    <!-- "All" reset chip -->
                    <mat-chip
                      class="value-chip all-chip"
                      [class.chip-selected]="row.selectedValues.size === 0"
                      (click)="clearSelection(row)">
                      @if (row.selectedValues.size === 0) {
                        <mat-icon
                        style="font-size:14px;width:14px;height:14px;margin-right:4px;">check</mat-icon>
                      }
                      all
                    </mat-chip>
                    <!-- Per-value chips -->
                    @for (v of row.values; track v) {
                      <mat-chip
                        class="value-chip"
                        [class.chip-selected]="row.selectedValues.has(v)"
                        (click)="onChipClick(row, v, $event)">
                        {{ v }}
                      </mat-chip>
                    }
                  </mat-chip-set>
                  <!-- Multi-select hint when >1 selected -->
                  @if (row.selectedValues.size > 1) {
                    <div class="multi-hint">
                      <mat-icon style="font-size:14px;width:14px;height:14px;vertical-align:middle;">info_outline</mat-icon>
                      {{ row.selectedValues.size }} values selected — queries use OR condition
                      (<code>=~"{{ getOrPattern(row) }}"</code>)
                    </div>
                  }
                </div>
              }
              <!-- Sample queries — reactive to selection -->
              <div class="queries-section">
                <h4 class="section-label">
                  Sample LogQL queries
                  @if (row.selectedValues.size > 0) {
                    <span class="filter-badge">
                      <mat-icon style="font-size:13px;width:13px;height:13px;vertical-align:middle;">filter_alt</mat-icon>
                      @if (row.selectedValues.size === 1) {
                        filtered: {{ getFirstSelected(row) }}
                      }
                      @if (row.selectedValues.size > 1) {
                        {{ row.selectedValues.size }} values (OR)
                      }
                      <button mat-icon-button class="clear-filter-btn"
                        matTooltip="Clear selection"
                        (click)="clearSelection(row)">
                        <mat-icon>close</mat-icon>
                      </button>
                    </span>
                  }
                </h4>
                <div class="query-grid">
                  @for (q of row.activeQueries; track q) {
                    <div class="query-item">
                      <div class="query-title">{{ q.title }}</div>
                      <div class="query-code-wrap">
                        <code class="query-code">{{ q.query }}</code>
                        <button mat-icon-button matTooltip="Copy query" (click)="copy(q.query)" class="copy-btn">
                          <mat-icon>content_copy</mat-icon>
                        </button>
                      </div>
                    </div>
                  }
                </div>
              </div>
            </mat-expansion-panel>
          }
        </mat-accordion>
      </mat-card-content>
    </mat-card>
  }

  <!-- ── All labels compact table ───────────────────────────────────────── -->
  @if (!loading && !error && allRows.length > 0) {
    <mat-card class="raw-table-card">
      <mat-card-header>
        <mat-icon mat-card-avatar>table_chart</mat-icon>
        <mat-card-title>All Labels — Compact Table</mat-card-title>
      </mat-card-header>
      <mat-card-content>
        <div class="table-scroll">
          <table mat-table [dataSource]="allRows" class="labels-table">
            <ng-container matColumnDef="category">
              <th mat-header-cell *matHeaderCellDef>Category</th>
              <td mat-cell *matCellDef="let row">
                <span class="category-badge badge-{{ row.category }}">{{ row.category }}</span>
              </td>
            </ng-container>
            <ng-container matColumnDef="labelKey">
              <th mat-header-cell *matHeaderCellDef>Label Key</th>
              <td mat-cell *matCellDef="let row">
                <code class="label-key-code">{{ row.labelKey }}</code>
              </td>
            </ng-container>
            <ng-container matColumnDef="values">
              <th mat-header-cell *matHeaderCellDef>Known Values</th>
              <td mat-cell *matCellDef="let row">
                @if (row.values.length === 0) {
                  <span class="no-values">—</span>
                }
                @if (row.values.length > 0) {
                  <mat-chip-set>
                    @for (v of row.values.slice(0, 6); track v) {
                      <mat-chip class="value-chip-sm">{{ v }}</mat-chip>
                    }
                    @if (row.values.length > 6) {
                      <mat-chip class="value-chip-sm more-chip">+{{ row.values.length - 6 }} more</mat-chip>
                    }
                  </mat-chip-set>
                }
              </td>
            </ng-container>
            <ng-container matColumnDef="sampleQuery">
              <th mat-header-cell *matHeaderCellDef>Quick Query (all values)</th>
              <td mat-cell *matCellDef="let row">
                <div class="query-code-wrap">
                  <code class="query-code">{{ row.allQueries[0]?.query }}</code>
                  <button mat-icon-button matTooltip="Copy" (click)="copy(row.allQueries[0]?.query)" class="copy-btn">
                    <mat-icon>content_copy</mat-icon>
                  </button>
                </div>
              </td>
            </ng-container>
            <tr mat-header-row *matHeaderRowDef="tableColumns"></tr>
            <tr mat-row *matRowDef="let row; columns: tableColumns;"></tr>
          </table>
        </div>
      </mat-card-content>
    </mat-card>
  }

</div>
`,
  styles: [`
    .loki-queries-page {
      padding: 24px;
      max-width: 1400px;
      margin: 0 auto;
      display: flex;
      flex-direction: column;
      gap: 20px;
    }

    /* ── Header ─────────────────────────────────────────────────────────── */
    .page-header {
      display: flex;
      align-items: flex-start;
      justify-content: space-between;
      gap: 16px;
      flex-wrap: wrap;
    }
    .header-left {
      display: flex;
      align-items: flex-start;
      gap: 16px;
    }
    .header-icon {
      font-size: 40px;
      width: 40px;
      height: 40px;
      color: #7c4dff;
      margin-top: 4px;
    }
    .page-title {
      margin: 0 0 4px;
      font-size: 1.8rem;
      font-weight: 600;
      color: #e0e0e0;
    }
    .page-subtitle {
      margin: 0;
      color: #9e9e9e;
      font-size: 0.9rem;
      max-width: 680px;
    }
    .reload-btn {
      margin-top: 8px;
      color: #7c4dff;
      border-color: #7c4dff;
    }

    /* ── Loading ─────────────────────────────────────────────────────────── */
    .loading-wrap {
      display: flex;
      flex-direction: column;
      align-items: center;
      gap: 16px;
      padding: 48px;
      color: #9e9e9e;
    }

    /* ── Error ───────────────────────────────────────────────────────────── */
    .error-card mat-card-content {
      display: flex;
      align-items: center;
      gap: 12px;
      color: #ef5350;
    }

    /* ── Cards ───────────────────────────────────────────────────────────── */
    .global-card, .table-card, .raw-table-card {
      background: #1e1e2e;
      border: 1px solid #2d2d3d;
    }

    /* ── Summary chips ───────────────────────────────────────────────────── */
    .summary-chips { padding: 12px 0; }
    .chip-primary { background: rgba(124, 77, 255, 0.2) !important; color: #b39ddb !important; }
    .chip-context { background: rgba(0, 188, 212, 0.2) !important; color: #80deea !important; }
    .chip-other   { background: rgba(158, 158, 158, 0.15) !important; color: #bdbdbd !important; }

    /* ── Category badges ─────────────────────────────────────────────────── */
    .category-badge {
      display: inline-block;
      padding: 2px 8px;
      border-radius: 12px;
      font-size: 0.7rem;
      font-weight: 600;
      text-transform: uppercase;
      letter-spacing: 0.05em;
      margin-left: 8px;
    }
    .badge-primary { background: rgba(124, 77, 255, 0.25); color: #b39ddb; }
    .badge-context { background: rgba(0, 188, 212, 0.25); color: #80deea; }
    .badge-other   { background: rgba(158, 158, 158, 0.2); color: #bdbdbd; }

    /* ── Accordion panels ────────────────────────────────────────────────── */
    .label-panel {
      background: #252535 !important;
      border: 1px solid #2d2d3d !important;
      margin-bottom: 4px !important;
    }
    .panel-primary { border-left: 3px solid #7c4dff !important; }
    .panel-context { border-left: 3px solid #00bcd4 !important; }

    .label-key {
      font-family: 'Roboto Mono', monospace;
      font-size: 0.95rem;
      font-weight: 600;
      color: #e0e0e0;
    }
    .value-preview { color: #9e9e9e; font-size: 0.85rem; }
    .no-values { color: #616161; font-style: italic; font-size: 0.85rem; }

    /* ── Values section ──────────────────────────────────────────────────── */
    .values-section, .queries-section { margin-top: 12px; }
    .section-label {
      margin: 0 0 8px;
      font-size: 0.8rem;
      text-transform: uppercase;
      letter-spacing: 0.08em;
      color: #757575;
      font-weight: 600;
      display: flex;
      align-items: center;
      gap: 8px;
      flex-wrap: wrap;
    }
    .hint {
      font-size: 0.72rem;
      text-transform: none;
      letter-spacing: 0;
      color: #616161;
      font-weight: 400;
      font-style: italic;
    }

    /* ── Multi-select hint ───────────────────────────────────────────────── */
    .multi-hint {
      margin-top: 8px;
      font-size: 0.78rem;
      color: #80cbc4;
      background: rgba(0, 188, 212, 0.08);
      border: 1px solid rgba(0, 188, 212, 0.2);
      border-radius: 6px;
      padding: 6px 10px;
      display: flex;
      align-items: center;
      gap: 6px;
      flex-wrap: wrap;
    }
    .multi-hint code {
      font-family: 'Roboto Mono', monospace;
      font-size: 0.75rem;
      color: #a5d6a7;
      background: rgba(0,0,0,0.25);
      padding: 1px 5px;
      border-radius: 3px;
    }

    /* ── Filter badge ────────────────────────────────────────────────────── */
    .filter-badge {
      display: inline-flex;
      align-items: center;
      gap: 4px;
      background: rgba(124, 77, 255, 0.2);
      color: #ce93d8;
      border-radius: 12px;
      padding: 2px 8px 2px 6px;
      font-size: 0.75rem;
      text-transform: none;
      letter-spacing: 0;
      font-weight: 500;
    }
    .clear-filter-btn {
      width: 18px !important;
      height: 18px !important;
      line-height: 18px !important;
      padding: 0 !important;
      margin-left: 2px;
    }
    .clear-filter-btn mat-icon {
      font-size: 13px !important;
      width: 13px !important;
      height: 13px !important;
      color: #ce93d8;
    }

    /* ── Value chips ─────────────────────────────────────────────────────── */
    .value-chip {
      background: rgba(124, 77, 255, 0.12) !important;
      color: #ce93d8 !important;
      cursor: pointer !important;
      font-size: 0.8rem !important;
      transition: background 0.15s, transform 0.1s, box-shadow 0.15s;
      user-select: none;
    }
    .value-chip:hover {
      background: rgba(124, 77, 255, 0.28) !important;
      transform: translateY(-1px);
    }
    .value-chip.chip-selected {
      background: rgba(124, 77, 255, 0.55) !important;
      color: #fff !important;
      box-shadow: 0 0 0 2px #7c4dff;
    }
    .all-chip {
      background: rgba(158, 158, 158, 0.12) !important;
      color: #9e9e9e !important;
    }
    .all-chip:hover {
      background: rgba(158, 158, 158, 0.25) !important;
    }
    .all-chip.chip-selected {
      background: rgba(158, 158, 158, 0.35) !important;
      color: #e0e0e0 !important;
      box-shadow: 0 0 0 2px #9e9e9e;
    }
    .value-chip-sm {
      font-size: 0.75rem !important;
      height: 22px !important;
      background: rgba(124, 77, 255, 0.12) !important;
      color: #ce93d8 !important;
    }
    .more-chip {
      background: rgba(158, 158, 158, 0.15) !important;
      color: #9e9e9e !important;
    }

    /* ── Query items ─────────────────────────────────────────────────────── */
    .query-grid {
      display: grid;
      grid-template-columns: repeat(auto-fill, minmax(420px, 1fr));
      gap: 10px;
      margin-top: 8px;
    }
    .query-item {
      background: #1a1a2a;
      border: 1px solid #2d2d3d;
      border-radius: 6px;
      padding: 10px 12px;
    }
    .query-title {
      font-size: 0.78rem;
      color: #9e9e9e;
      margin-bottom: 6px;
      font-weight: 500;
    }
    .query-code-wrap {
      display: flex;
      align-items: center;
      gap: 4px;
    }
    .query-code {
      flex: 1;
      font-family: 'Roboto Mono', 'Courier New', monospace;
      font-size: 0.78rem;
      color: #a5d6a7;
      background: rgba(0, 0, 0, 0.3);
      padding: 4px 8px;
      border-radius: 4px;
      word-break: break-all;
      white-space: pre-wrap;
    }
    .copy-btn {
      width: 28px !important;
      height: 28px !important;
      line-height: 28px !important;
      flex-shrink: 0;
    }
    .copy-btn mat-icon {
      font-size: 16px !important;
      width: 16px !important;
      height: 16px !important;
      color: #757575;
    }
    .copy-btn:hover mat-icon { color: #7c4dff; }

    /* ── Raw table ───────────────────────────────────────────────────────── */
    .table-scroll { overflow-x: auto; }
    .labels-table { width: 100%; }
    .labels-table th { color: #9e9e9e; font-size: 0.8rem; }
    .labels-table td { vertical-align: middle; padding: 8px 16px; }
    .label-key-code {
      font-family: 'Roboto Mono', monospace;
      font-size: 0.85rem;
      color: #ce93d8;
    }

    /* ── Combined query banner ───────────────────────────────────────────── */
    .combined-query-banner {
      display: flex;
      align-items: center;
      justify-content: space-between;
      gap: 16px;
      background: linear-gradient(135deg, rgba(124, 77, 255, 0.15) 0%, rgba(0, 188, 212, 0.1) 100%);
      border: 1px solid rgba(124, 77, 255, 0.4);
      border-left: 4px solid #7c4dff;
      border-radius: 8px;
      padding: 14px 18px;
      flex-wrap: wrap;
      position: sticky;
      top: 8px;
      z-index: 10;
      backdrop-filter: blur(8px);
    }
    .combined-query-left {
      display: flex;
      align-items: flex-start;
      gap: 12px;
      flex: 1;
      min-width: 0;
    }
    .combined-icon {
      color: #7c4dff;
      font-size: 22px;
      width: 22px;
      height: 22px;
      flex-shrink: 0;
      margin-top: 2px;
    }
    .combined-query-content {
      display: flex;
      flex-direction: column;
      gap: 4px;
      min-width: 0;
    }
    .combined-query-label {
      font-size: 0.72rem;
      text-transform: uppercase;
      letter-spacing: 0.08em;
      color: #9e9e9e;
      font-weight: 600;
    }
    .combined-query-code {
      font-family: 'Roboto Mono', 'Courier New', monospace;
      font-size: 0.85rem;
      color: #a5d6a7;
      background: rgba(0, 0, 0, 0.35);
      padding: 5px 10px;
      border-radius: 5px;
      word-break: break-all;
      white-space: pre-wrap;
      display: block;
    }
    .combined-query-actions {
      display: flex;
      align-items: center;
      gap: 8px;
      flex-shrink: 0;
    }
    .create-flow-btn {
      background: #7c4dff !important;
      color: #fff !important;
      font-weight: 600;
      letter-spacing: 0.02em;
    }
    .create-flow-btn mat-icon {
      margin-right: 4px;
    }
  `],
})
export class LokiQueriesComponent implements OnInit {

  loading = true;
  error: string | null = null;

  primaryRows: LabelRow[] = [];
  contextRows: LabelRow[] = [];
  otherRows: LabelRow[] = [];
  allRows: LabelRow[] = [];

  tableColumns = ['category', 'labelKey', 'values', 'sampleQuery'];

  /** Global queries that span all services. */
  readonly globalQueries: SampleQuery[] = [
    {
      title: 'All logs from any OTel-instrumented service',
      query: '{service_name=~".+"}',
    },
    {
      title: 'Errors / fatals across all services (OTel)',
      query: '{service_name=~".+"} |~ "(?i)(error|fatal|exception|panic)"',
    },
    {
      title: 'All logs from any Ashlin/Grafana service label',
      query: '{service_name=~".+"}',
    },
    {
      title: 'Errors / fatals across all services (Ashlin)',
      query: '{service_name=~".+"} |~ "(?i)(error|fatal|exception|panic)"',
    },
    {
      title: 'Orbit agent findings only',
      query: '{service_name="orbit-agent"}',
    },
    {
      title: 'Orbit agent anomaly findings',
      query: '{service_name="orbit-agent"} |= "anomalies_found"',
    },
    {
      title: 'LiteLLM proxy logs',
      query: '{service_name="litellm"}',
    },
    {
      title: 'LiteLLM errors',
      query: '{service_name="litellm"} |~ "(?i)(error|fatal|exception)"',
    },
    {
      title: 'All logs in production environment',
      query: '{environment="prod"}',
    },
    {
      title: 'All logs in dev environment',
      query: '{environment="dev"}',
    },
    {
      title: 'All logs in staging environment',
      query: '{environment="staging"}',
    },
    {
      title: 'Logs by job label (any)',
      query: '{job=~".+"}',
    },
  ];

  constructor(
    private readonly http: HttpClient,
    private readonly snackBar: MatSnackBar,
    private readonly cdr: ChangeDetectorRef,
    private readonly router: Router,
  ) {}

  ngOnInit(): void {
    this.load();
  }

  reload(): void {
    this.loading = true;
    this.error = null;
    this.allRows = [];
    this.primaryRows = [];
    this.contextRows = [];
    this.otherRows = [];
    this.cdr.markForCheck();
    this.load();
  }

  copy(text: string): void {
    if (!text) return;
    navigator.clipboard.writeText(text).then(() => {
      this.snackBar.open('Query copied to clipboard', '', { duration: 2000 });
    });
  }

  /**
   * Handle chip click.
   * - Plain click  → select only this value (deselect all others)
   * - Ctrl+click   → toggle this value in the multi-selection set
   */
  onChipClick(row: LabelRow, value: string, event: MouseEvent): void {
    event.preventDefault();

    if (event.ctrlKey || event.metaKey) {
      // ── Multi-select (Ctrl / Cmd) ──────────────────────────────────────
      if (row.selectedValues.has(value)) {
        row.selectedValues.delete(value);
      } else {
        row.selectedValues.add(value);
      }
    } else if (row.selectedValues.size === 1 && row.selectedValues.has(value)) {
      // ── Single select: clicking already-selected value → deselect (show all)
      row.selectedValues.clear();
    } else {
      // ── Single select: set this value as the only selection
      row.selectedValues = new Set([value]);
    }

    this.rebuildActiveQueries(row);
    this.cdr.markForCheck();
  }

  /** Clear all selections for a row (show all queries). */
  clearSelection(row: LabelRow): void {
    row.selectedValues.clear();
    row.activeQueries = row.allQueries;
    this.cdr.markForCheck();
  }

  /** Returns the OR pattern string for the multi-hint display. */
  getOrPattern(row: LabelRow): string {
    return [...row.selectedValues].sort((a, b) => a.localeCompare(b)).join('|');
  }

  /** Returns the first (only) selected value for single-select filter badge. */
  getFirstSelected(row: LabelRow): string {
    return [...row.selectedValues][0] ?? '';
  }

  /**
   * Builds a combined LogQL query from all rows that have at least one selected value.
   * Logic: AND between sections (label keys), OR within each section (values).
   * Returns empty string when nothing is selected.
   */
  get combinedQuery(): string {
    const parts: string[] = [];
    for (const row of this.allRows) {
      if (row.selectedValues.size === 0) continue;
      const values = [...row.selectedValues].sort((a, b) => a.localeCompare(b));
      if (values.length === 1) {
        parts.push(`${row.labelKey}="${values[0]}"`);
      } else {
        parts.push(`${row.labelKey}=~"${values.join('|')}"`);
      }
    }
    if (parts.length === 0) return '';
    return `{${parts.join(', ')}}`;
  }

  /** Navigate to the new-flow editor with the combined query pre-filled. */
  createFlowFromQuery(): void {
    const q = this.combinedQuery;
    if (!q) return;
    this.router.navigate(['/agents/manage/new'], { queryParams: { logQuery: q } });
  }

  // ── Internals ─────────────────────────────────────────────────────────────

  private rebuildActiveQueries(row: LabelRow): void {
    const count = row.selectedValues.size;
    if (count === 0) {
      row.activeQueries = row.allQueries;
    } else if (count === 1) {
      row.activeQueries = buildQueriesForSingle(row.labelKey, [...row.selectedValues][0]);
    } else {
      row.activeQueries = buildQueriesForMultiple(row.labelKey, [...row.selectedValues]);
    }
  }

  private load(): void {
    this.http.get<string[]>('/api/monitoring/loki/labels').pipe(
      catchError(err => {
        this.error = `Failed to fetch Loki labels: ${err?.message ?? err}`;
        this.loading = false;
        this.cdr.markForCheck();
        return of([] as string[]);
      }),
    ).subscribe(labelNames => {
      if (this.error) return;

      if (labelNames.length === 0) {
        this.loading = false;
        this.error = 'Loki returned no labels. Check that Loki is reachable and has data.';
        this.cdr.markForCheck();
        return;
      }

      // Fetch values for each label in parallel
      const valueRequests = labelNames.map(name =>
        this.http.get<string[]>(`/api/monitoring/loki/labels/${encodeURIComponent(name)}/values`).pipe(
          catchError(() => of([] as string[])),
        ),
      );

      forkJoin(valueRequests).subscribe(valuesPerLabel => {
        const rows: LabelRow[] = labelNames.map((key, i) => {
          const values = valuesPerLabel[i] ?? [];
          const category: LabelRow['category'] = resolveLabelCategory(key);
          const allQueries = buildQueriesForAll(key, values);
          return {
            labelKey: key,
            category,
            values,
            allQueries,
            activeQueries: allQueries,
            selectedValues: new Set<string>(),
          };
        });

        // Sort: primary first, then context, then other; alphabetically within each group
        rows.sort((a, b) => {
          const order = { primary: 0, context: 1, other: 2 };
          const diff = order[a.category] - order[b.category];
          return diff !== 0 ? diff : a.labelKey.localeCompare(b.labelKey);
        });

        this.allRows = rows;
        this.primaryRows = rows.filter(r => r.category === 'primary');
        this.contextRows = rows.filter(r => r.category === 'context');
        this.otherRows   = rows.filter(r => r.category === 'other');
        this.loading = false;
        this.cdr.markForCheck();
      });
    });
  }
}
