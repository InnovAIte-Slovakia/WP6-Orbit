import { Component, OnInit, ChangeDetectionStrategy, ChangeDetectorRef } from '@angular/core';

import { FormsModule } from '@angular/forms';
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
import { MatFormFieldModule } from '@angular/material/form-field';
import { MatInputModule } from '@angular/material/input';
import { MatSelectModule } from '@angular/material/select';
import { of } from 'rxjs';
import { catchError } from 'rxjs/operators';

/** Metric type inferred from the metric name suffix. */
export type MetricType = 'counter' | 'gauge' | 'histogram' | 'summary' | 'unknown';

export interface MetricRow {
  name: string;
  type: MetricType;
  queries: SampleQuery[];
}

export interface SampleQuery {
  title: string;
  query: string;
}

const PAGE_SIZES = [10, 25, 50, 100];
const DEFAULT_PAGE_SIZE = 25;
const ALL_TYPES: MetricType[] = ['counter', 'gauge', 'histogram', 'summary', 'unknown'];

/** Infer metric type from name suffix (Prometheus naming conventions). */
function inferType(name: string): MetricType {
  if (name.endsWith('_total') || (name.endsWith('_count') && !name.endsWith('_bucket'))) return 'counter';
  if (name.endsWith('_bucket')) return 'histogram';
  if (name.endsWith('_sum') && !name.endsWith('_created')) return 'histogram';
  if (name.endsWith('_created')) return 'counter';
  if (
    name.endsWith('_info') || name.endsWith('_ratio') || name.endsWith('_bytes') ||
    name.endsWith('_seconds') || name.endsWith('_celsius') || name.endsWith('_percent') ||
    name === 'up'
  ) return 'gauge';
  return 'unknown';
}

/** Build sample PromQL queries for a metric based on its inferred type. */
function buildQueries(name: string, type: MetricType): SampleQuery[] {
  switch (type) {
    case 'counter':
      return [
        { title: 'Instant value (raw counter)', query: name },
        { title: 'Rate per second (5 min window)', query: `rate(${name}[5m])` },
        { title: 'Rate per second (1 min window)', query: `rate(${name}[1m])` },
        { title: 'Increase over last hour', query: `increase(${name}[1h])` },
        { title: 'Sum rate by job', query: `sum by (job) (rate(${name}[5m]))` },
        { title: 'Sum rate by instance', query: `sum by (instance) (rate(${name}[5m]))` },
      ];
    case 'gauge':
      return [
        { title: 'Current value', query: name },
        { title: 'Average by job', query: `avg by (job) (${name})` },
        { title: 'Max by instance', query: `max by (instance) (${name})` },
        { title: 'Min by instance', query: `min by (instance) (${name})` },
        { title: 'Max over time (1h)', query: `max_over_time(${name}[1h])` },
        { title: 'Avg over time (5 min)', query: `avg_over_time(${name}[5m])` },
      ];
    case 'histogram': {
      const base = name.replace(/_bucket$/, '').replace(/_sum$/, '').replace(/_count$/, '');
      return [
        { title: 'p50 latency', query: `histogram_quantile(0.50, rate(${base}_bucket[5m]))` },
        { title: 'p90 latency', query: `histogram_quantile(0.90, rate(${base}_bucket[5m]))` },
        { title: 'p99 latency', query: `histogram_quantile(0.99, rate(${base}_bucket[5m]))` },
        { title: 'Average (sum/count)', query: `rate(${base}_sum[5m]) / rate(${base}_count[5m])` },
        { title: 'Request rate (count)', query: `rate(${base}_count[5m])` },
        { title: 'p99 by job', query: `histogram_quantile(0.99, sum by (job, le) (rate(${base}_bucket[5m])))` },
      ];
    }
    case 'summary':
      return [
        { title: 'Current value', query: name },
        { title: 'Rate (if counter-like)', query: `rate(${name}[5m])` },
        { title: 'Sum by job', query: `sum by (job) (${name})` },
      ];
    default:
      return [
        { title: 'Instant value', query: name },
        { title: 'Rate over 5 min', query: `rate(${name}[5m])` },
        { title: 'Sum by job', query: `sum by (job) (${name})` },
        { title: 'Max by instance', query: `max by (instance) (${name})` },
      ];
  }
}

@Component({
  selector: 'app-prometheus-queries',
  standalone: true,
  changeDetection: ChangeDetectionStrategy.OnPush,
  imports: [
    FormsModule,
    MatCardModule,
    MatTableModule,
    MatProgressSpinnerModule,
    MatIconModule,
    MatButtonModule,
    MatTooltipModule,
    MatChipsModule,
    MatSnackBarModule,
    MatExpansionModule,
    MatDividerModule,
    MatFormFieldModule,
    MatInputModule,
    MatSelectModule
],
  template: `
<div class="prom-queries-page">

  <!-- ── Header ─────────────────────────────────────────────────────────── -->
  <div class="page-header">
    <div class="header-left">
      <mat-icon class="header-icon">query_stats</mat-icon>
      <div>
        <h1 class="page-title">Prometheus Queries</h1>
        <p class="page-subtitle">
          Live metric discovery from Prometheus — all known metric names with
          ready-to-use PromQL query samples per metric type (counter / gauge / histogram).
          <strong>Click</strong> a metric name or query to select · <strong>Ctrl+Click</strong> to multi-select.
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
          <div class="combined-query-label">
            Selected PromQL Query
            @if (selectedQueries.size > 1) {
              <span>&nbsp;·&nbsp;{{ selectedQueries.size }} queries selected — first will be used</span>
            }
          </div>
          <code class="combined-query-code">{{ combinedQuery }}</code>
        </div>
      </div>
      <div class="combined-query-actions">
        <button mat-icon-button matTooltip="Clear selection" (click)="clearSelection()" class="copy-btn">
          <mat-icon>close</mat-icon>
        </button>
        <button mat-icon-button matTooltip="Copy query" (click)="copy(combinedQuery)" class="copy-btn">
          <mat-icon>content_copy</mat-icon>
        </button>
        <button mat-raised-button color="primary" class="create-flow-btn" (click)="createFlowFromQuery()">
          <mat-icon>add_circle</mat-icon>
          Create new agent
        </button>
      </div>
    </div>
  }

  <!-- ── Loading ────────────────────────────────────────────────────────── -->
  @if (loading) {
    <div class="loading-wrap">
      <mat-spinner diameter="48"></mat-spinner>
      <p>Querying Prometheus metric names…</p>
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
        <mat-card-title>Global / Cross-metric Queries</mat-card-title>
        <mat-card-subtitle>Useful PromQL queries that span all metrics</mat-card-subtitle>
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

  <!-- ── Metric accordion ───────────────────────────────────────────────── -->
  @if (!loading && !error) {
    <mat-card class="table-card">
      <mat-card-header>
        <mat-icon mat-card-avatar>show_chart</mat-icon>
        <mat-card-title>Metric Names &amp; Sample Queries</mat-card-title>
        <mat-card-subtitle>
          Discovered from Prometheus's <code>/api/v1/label/__name__/values</code> endpoint.
          Queries are generated based on the inferred metric type (counter / gauge / histogram).
          <strong>Click</strong> a metric name to select · <strong>Ctrl+Click</strong> to multi-select (OR condition).
        </mat-card-subtitle>
      </mat-card-header>
      <mat-card-content>
        <!-- Summary chips — clickable type filters -->
        <div class="summary-chips">
          <mat-chip-set>
            <mat-chip class="chip-total" [class.chip-active]="selectedTypes.size === 0"
              (click)="clearTypeFilter()" matTooltip="Show all types">
              <mat-icon matChipAvatar>functions</mat-icon>
              {{ allRows.length }} total metrics
            </mat-chip>
            <mat-chip class="chip-counter" [class.chip-active]="selectedTypes.has('counter')"
              (click)="toggleType('counter')" matTooltip="Filter: counters only">
              <mat-icon matChipAvatar>trending_up</mat-icon>
              {{ counterRows.length }} counters
            </mat-chip>
            <mat-chip class="chip-gauge" [class.chip-active]="selectedTypes.has('gauge')"
              (click)="toggleType('gauge')" matTooltip="Filter: gauges only">
              <mat-icon matChipAvatar>speed</mat-icon>
              {{ gaugeRows.length }} gauges
            </mat-chip>
            <mat-chip class="chip-histogram" [class.chip-active]="selectedTypes.has('histogram')"
              (click)="toggleType('histogram')" matTooltip="Filter: histograms only">
              <mat-icon matChipAvatar>bar_chart</mat-icon>
              {{ histogramRows.length }} histograms
            </mat-chip>
            <mat-chip class="chip-unknown" [class.chip-active]="selectedTypes.has('unknown')"
              (click)="toggleType('unknown')" matTooltip="Filter: unknown type only">
              <mat-icon matChipAvatar>help_outline</mat-icon>
              {{ unknownRows.length }} unknown
            </mat-chip>
          </mat-chip-set>
          @if (selectedTypes.size > 0) {
            <span class="type-filter-hint">
              <mat-icon style="font-size:13px;width:13px;height:13px;vertical-align:middle;">filter_alt</mat-icon>
              Filtered by type ·
              <button class="clear-type-btn" (click)="clearTypeFilter()">clear</button>
            </span>
          }
        </div>
        <!-- Search + page-size row -->
        <div class="search-wrap">
          <mat-form-field appearance="outline" class="search-field">
            <mat-label>Filter metrics…</mat-label>
            <mat-icon matPrefix>search</mat-icon>
            <input matInput [(ngModel)]="searchTerm" (ngModelChange)="onSearch()" placeholder="e.g. litellm, http_requests, node_cpu">
            @if (searchTerm) {
              <button matSuffix mat-icon-button (click)="clearSearch()">
                <mat-icon>close</mat-icon>
              </button>
            }
          </mat-form-field>
          @if (searchTerm) {
            <span class="search-count">
              {{ filteredRows.length }} / {{ allRows.length }} metrics
            </span>
          }
          <div class="spacer"></div>
          <mat-form-field appearance="outline" class="page-size-field">
            <mat-label>Per page</mat-label>
            <mat-select [(ngModel)]="accordionPageSize" (ngModelChange)="onPageSizeChange()">
              @for (s of pageSizes; track s) {
                <mat-option [value]="s">{{ s }}</mat-option>
              }
            </mat-select>
          </mat-form-field>
        </div>
        <mat-divider></mat-divider>
        <!-- Accordion per metric (paged) -->
        <mat-accordion multi>
          @for (row of accordionPage; track row) {
            <mat-expansion-panel class="metric-panel"
              [class.panel-counter]="row.type === 'counter'"
              [class.panel-gauge]="row.type === 'gauge'"
              [class.panel-histogram]="row.type === 'histogram'"
              [class.panel-selected]="selectedMetrics.has(row.name)">
              <mat-expansion-panel-header>
                <mat-panel-title>
                  <span class="metric-name selectable-metric"
                    [class.metric-selected]="selectedMetrics.has(row.name)"
                    (click)="onMetricClick(row, $event)"
                  matTooltip="Click to select · Ctrl+Click to multi-select">{{ row.name }}</span>
                  @if (selectedMetrics.has(row.name)) {
                    <mat-icon
                      class="selected-check-icon"
                    style="font-size:16px;width:16px;height:16px;color:#e65100;margin-left:6px;vertical-align:middle;">check_circle</mat-icon>
                  }
                  <span class="type-badge badge-{{ row.type }}">{{ row.type }}</span>
                </mat-panel-title>
                <mat-panel-description>
                  {{ row.queries.length }} sample PromQL queries
                </mat-panel-description>
              </mat-expansion-panel-header>
              <!-- Sample queries -->
              <div class="queries-section">
                <div class="query-grid">
                  @for (q of row.queries; track q) {
                    <div class="query-item"
                      [class.query-item-selected]="selectedQueries.has(q.query)"
                      (click)="onQueryClick(q.query, $event)"
                      matTooltip="Click to select · Ctrl+Click to multi-select">
                      <div class="query-title">
                        {{ q.title }}
                        @if (selectedQueries.has(q.query)) {
                          <mat-icon
                          style="font-size:13px;width:13px;height:13px;vertical-align:middle;color:#e65100;margin-left:4px;">check_circle</mat-icon>
                        }
                      </div>
                      <div class="query-code-wrap">
                        <code class="query-code">{{ q.query }}</code>
                        <button mat-icon-button matTooltip="Copy query" (click)="copy(q.query); $event.stopPropagation()" class="copy-btn">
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
        <!-- No results -->
        @if (filteredRows.length === 0 && !loading && searchTerm) {
          <div class="no-results">
            <mat-icon>search_off</mat-icon>
            <span>No metrics match "<strong>{{ searchTerm }}</strong>"</span>
          </div>
        }
        <!-- Accordion pagination controls -->
        @if (accordionTotalPages > 1) {
          <div class="pagination-bar">
            <button mat-icon-button [disabled]="accordionPage$ === 0" (click)="accordionGoTo(0)" matTooltip="First page">
              <mat-icon>first_page</mat-icon>
            </button>
            <button mat-icon-button [disabled]="accordionPage$ === 0" (click)="accordionGoTo(accordionPage$ - 1)" matTooltip="Previous page">
              <mat-icon>chevron_left</mat-icon>
            </button>
            <span class="page-info">
              Page {{ accordionPage$ + 1 }} / {{ accordionTotalPages }}
              &nbsp;·&nbsp;
              {{ filteredRows.length }} metrics
            </span>
            <button mat-icon-button [disabled]="accordionPage$ >= accordionTotalPages - 1" (click)="accordionGoTo(accordionPage$ + 1)" matTooltip="Next page">
              <mat-icon>chevron_right</mat-icon>
            </button>
            <button mat-icon-button [disabled]="accordionPage$ >= accordionTotalPages - 1" (click)="accordionGoTo(accordionTotalPages - 1)" matTooltip="Last page">
              <mat-icon>last_page</mat-icon>
            </button>
          </div>
        }
      </mat-card-content>
    </mat-card>
  }

  <!-- ── All metrics compact table ─────────────────────────────────────── -->
  @if (!loading && !error && allRows.length > 0) {
    <mat-card class="raw-table-card">
      <mat-card-header>
        <mat-icon mat-card-avatar>table_chart</mat-icon>
        <mat-card-title>All Metrics — Compact Table</mat-card-title>
        <mat-card-subtitle>{{ filteredRows.length }} metrics shown · {{ allRows.length }} total</mat-card-subtitle>
      </mat-card-header>
      <mat-card-content>
        <div class="table-scroll">
          <table mat-table [dataSource]="tablePage" class="metrics-table">
            <ng-container matColumnDef="type">
              <th mat-header-cell *matHeaderCellDef>Type</th>
              <td mat-cell *matCellDef="let row">
                <span class="type-badge badge-{{ row.type }}">{{ row.type }}</span>
              </td>
            </ng-container>
            <ng-container matColumnDef="name">
              <th mat-header-cell *matHeaderCellDef>Metric Name</th>
              <td mat-cell *matCellDef="let row">
                <code class="metric-name-code">{{ row.name }}</code>
              </td>
            </ng-container>
            <ng-container matColumnDef="sampleQuery">
              <th mat-header-cell *matHeaderCellDef>Quick Query</th>
              <td mat-cell *matCellDef="let row">
                <div class="query-code-wrap">
                  <code class="query-code">{{ row.queries[0]?.query }}</code>
                  <button mat-icon-button matTooltip="Copy" (click)="copy(row.queries[0]?.query)" class="copy-btn">
                    <mat-icon>content_copy</mat-icon>
                  </button>
                </div>
              </td>
            </ng-container>
            <tr mat-header-row *matHeaderRowDef="tableColumns"></tr>
            <tr mat-row *matRowDef="let row; columns: tableColumns;"></tr>
          </table>
        </div>
        <!-- Table pagination controls -->
        @if (tableTotalPages > 1) {
          <div class="pagination-bar">
            <button mat-icon-button [disabled]="tablePage$ === 0" (click)="tableGoTo(0)" matTooltip="First page">
              <mat-icon>first_page</mat-icon>
            </button>
            <button mat-icon-button [disabled]="tablePage$ === 0" (click)="tableGoTo(tablePage$ - 1)" matTooltip="Previous page">
              <mat-icon>chevron_left</mat-icon>
            </button>
            <span class="page-info">
              Page {{ tablePage$ + 1 }} / {{ tableTotalPages }}
              &nbsp;·&nbsp;
              rows {{ tablePage$ * tablePageSize + 1 }}–{{ min(filteredRows.length, (tablePage$ + 1) * tablePageSize) }}
              of {{ filteredRows.length }}
            </span>
            <button mat-icon-button [disabled]="tablePage$ >= tableTotalPages - 1" (click)="tableGoTo(tablePage$ + 1)" matTooltip="Next page">
              <mat-icon>chevron_right</mat-icon>
            </button>
            <button mat-icon-button [disabled]="tablePage$ >= tableTotalPages - 1" (click)="tableGoTo(tableTotalPages - 1)" matTooltip="Last page">
              <mat-icon>last_page</mat-icon>
            </button>
          </div>
        }
      </mat-card-content>
    </mat-card>
  }

</div>
`,
  styles: [`
    .prom-queries-page {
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
      color: #e65100;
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
      color: #e65100;
      border-color: #e65100;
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
    .summary-chips {
      padding: 12px 0 4px;
      display: flex;
      align-items: center;
      gap: 12px;
      flex-wrap: wrap;
    }
    .chip-total    { background: rgba(255,255,255,0.08) !important;    color: #e0e0e0 !important; cursor: pointer !important; }
    .chip-counter  { background: rgba(230, 81, 0, 0.2) !important;    color: #ffcc80 !important; cursor: pointer !important; }
    .chip-gauge    { background: rgba(0, 188, 212, 0.2) !important;   color: #80deea !important; cursor: pointer !important; }
    .chip-histogram{ background: rgba(103, 58, 183, 0.2) !important;  color: #ce93d8 !important; cursor: pointer !important; }
    .chip-unknown  { background: rgba(158, 158, 158, 0.15) !important; color: #bdbdbd !important; cursor: pointer !important; }

    /* Active (selected) state — brighter background + ring */
    .chip-total.chip-active    { background: rgba(255,255,255,0.22) !important; box-shadow: 0 0 0 2px #9e9e9e; }
    .chip-counter.chip-active  { background: rgba(230, 81, 0, 0.55) !important; color: #fff !important; box-shadow: 0 0 0 2px #e65100; }
    .chip-gauge.chip-active    { background: rgba(0, 188, 212, 0.55) !important; color: #fff !important; box-shadow: 0 0 0 2px #00bcd4; }
    .chip-histogram.chip-active{ background: rgba(103, 58, 183, 0.55) !important; color: #fff !important; box-shadow: 0 0 0 2px #7c4dff; }
    .chip-unknown.chip-active  { background: rgba(158, 158, 158, 0.45) !important; color: #fff !important; box-shadow: 0 0 0 2px #9e9e9e; }

    .type-filter-hint {
      font-size: 0.78rem;
      color: #9e9e9e;
      display: flex;
      align-items: center;
      gap: 4px;
    }
    .clear-type-btn {
      background: none;
      border: none;
      color: #e65100;
      cursor: pointer;
      font-size: 0.78rem;
      padding: 0;
      text-decoration: underline;
    }
    .clear-type-btn:hover { color: #ff8a50; }

    /* ── Search row ──────────────────────────────────────────────────────── */
    .search-wrap {
      display: flex;
      align-items: center;
      gap: 12px;
      padding: 8px 0 4px;
      flex-wrap: wrap;
    }
    .search-field {
      flex: 1;
      min-width: 220px;
      max-width: 480px;
    }
    .page-size-field {
      width: 110px;
    }
    .search-count {
      font-size: 0.85rem;
      color: #9e9e9e;
      white-space: nowrap;
    }
    .spacer { flex: 1; }

    /* ── Pagination bar ──────────────────────────────────────────────────── */
    .pagination-bar {
      display: flex;
      align-items: center;
      justify-content: center;
      gap: 4px;
      padding: 12px 0 4px;
      border-top: 1px solid #2d2d3d;
      margin-top: 12px;
    }
    .page-info {
      font-size: 0.85rem;
      color: #9e9e9e;
      padding: 0 12px;
      white-space: nowrap;
    }

    /* ── Type badges ─────────────────────────────────────────────────────── */
    .type-badge {
      display: inline-block;
      padding: 2px 8px;
      border-radius: 12px;
      font-size: 0.7rem;
      font-weight: 600;
      text-transform: uppercase;
      letter-spacing: 0.05em;
      margin-left: 8px;
    }
    .badge-counter   { background: rgba(230, 81, 0, 0.25);   color: #ffcc80; }
    .badge-gauge     { background: rgba(0, 188, 212, 0.25);   color: #80deea; }
    .badge-histogram { background: rgba(103, 58, 183, 0.25);  color: #ce93d8; }
    .badge-summary   { background: rgba(76, 175, 80, 0.25);   color: #a5d6a7; }
    .badge-unknown   { background: rgba(158, 158, 158, 0.2);  color: #bdbdbd; }

    /* ── Combined query banner ───────────────────────────────────────────── */
    .combined-query-banner {
      display: flex;
      align-items: center;
      justify-content: space-between;
      gap: 16px;
      background: linear-gradient(135deg, rgba(230, 81, 0, 0.15) 0%, rgba(255, 152, 0, 0.08) 100%);
      border: 1px solid rgba(230, 81, 0, 0.4);
      border-left: 4px solid #e65100;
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
      color: #e65100;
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
      color: #ffcc80;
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
      background: #e65100 !important;
      color: #fff !important;
      font-weight: 600;
      letter-spacing: 0.02em;
    }
    .create-flow-btn mat-icon {
      margin-right: 4px;
    }

    /* ── Accordion panels ────────────────────────────────────────────────── */
    .metric-panel {
      background: #252535 !important;
      border: 1px solid #2d2d3d !important;
      margin-bottom: 4px !important;
    }
    .panel-counter   { border-left: 3px solid #e65100 !important; }
    .panel-gauge     { border-left: 3px solid #00bcd4 !important; }
    .panel-histogram { border-left: 3px solid #7c4dff !important; }
    .panel-selected  { box-shadow: 0 0 0 2px rgba(230, 81, 0, 0.5) !important; }

    .metric-name {
      font-family: 'Roboto Mono', monospace;
      font-size: 0.9rem;
      font-weight: 600;
      color: #e0e0e0;
    }
    .selectable-metric {
      cursor: pointer;
      border-radius: 4px;
      padding: 2px 6px;
      transition: background 0.15s, color 0.15s;
      user-select: none;
    }
    .selectable-metric:hover {
      background: rgba(230, 81, 0, 0.18);
      color: #ffcc80;
    }
    .selectable-metric.metric-selected {
      background: rgba(230, 81, 0, 0.35);
      color: #fff;
      box-shadow: 0 0 0 2px #e65100;
    }
    .selected-check-icon {
      flex-shrink: 0;
    }

    /* ── Selectable query items ──────────────────────────────────────────── */
    .query-item {
      cursor: pointer;
      transition: border-color 0.15s, box-shadow 0.15s;
    }
    .query-item:hover {
      border-color: rgba(230, 81, 0, 0.4) !important;
    }
    .query-item-selected {
      border-color: #e65100 !important;
      box-shadow: 0 0 0 2px rgba(230, 81, 0, 0.35) !important;
      background: rgba(230, 81, 0, 0.08) !important;
    }

    /* ── No results ──────────────────────────────────────────────────────── */
    .no-results {
      display: flex;
      align-items: center;
      gap: 10px;
      padding: 32px;
      color: #616161;
      font-size: 0.95rem;
      justify-content: center;
    }

    /* ── Queries section ─────────────────────────────────────────────────── */
    .queries-section { margin-top: 8px; }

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
    .copy-btn:hover mat-icon { color: #e65100; }

    /* ── Raw table ───────────────────────────────────────────────────────── */
    .table-scroll { overflow-x: auto; }
    .metrics-table { width: 100%; }
    .metrics-table th { color: #9e9e9e; font-size: 0.8rem; }
    .metrics-table td { vertical-align: middle; padding: 8px 16px; }
    .metric-name-code {
      font-family: 'Roboto Mono', monospace;
      font-size: 0.82rem;
      color: #ffcc80;
    }
  `],
})
export class PrometheusQueriesComponent implements OnInit {

  loading = true;
  error: string | null = null;
  searchTerm = '';
  /** Set of active type filters. Empty = show all. */
  selectedTypes = new Set<MetricType>();
  /** Set of selected metric names — used for accordion header highlight. */
  selectedMetrics = new Set<string>();
  /** Set of selected PromQL query strings — drives the banner and agent pre-fill. */
  selectedQueries = new Set<string>();

  allRows: MetricRow[] = [];
  filteredRows: MetricRow[] = [];

  counterRows: MetricRow[] = [];
  gaugeRows: MetricRow[] = [];
  histogramRows: MetricRow[] = [];
  unknownRows: MetricRow[] = [];

  tableColumns = ['type', 'name', 'sampleQuery'];

  // ── Pagination ────────────────────────────────────────────────────────────
  readonly pageSizes = PAGE_SIZES;

  /** Accordion */
  accordionPageSize = DEFAULT_PAGE_SIZE;
  accordionPage$ = 0;
  accordionPage: MetricRow[] = [];
  accordionTotalPages = 0;

  /** Table */
  readonly tablePageSize = 50;
  tablePage$ = 0;
  tablePage: MetricRow[] = [];
  tableTotalPages = 0;

  /** Global queries that span all metrics. */
  readonly globalQueries: SampleQuery[] = [
    { title: 'All targets up/down status', query: 'up' },
    { title: 'Targets currently DOWN', query: 'up == 0' },
    { title: 'Count of all time series', query: 'count({__name__=~".+"})' },
    { title: 'Count time series by metric name', query: 'count by (__name__) ({__name__=~".+"})' },
    { title: 'CPU usage % (node_exporter)', query: '100 - (avg by (instance) (rate(node_cpu_seconds_total{mode="idle"}[5m])) * 100)' },
    { title: 'Memory usage % (node_exporter)', query: '100 * (1 - (node_memory_MemAvailable_bytes / node_memory_MemTotal_bytes))' },
    { title: 'HTTP request rate (any job)', query: 'sum by (job) (rate(http_requests_total[5m]))' },
    { title: 'HTTP 5xx error rate', query: 'sum by (job) (rate(http_requests_total{status=~"5.."}[5m]))' },
    { title: 'JVM heap used (Java services)', query: 'sum by (job) (jvm_memory_used_bytes{area="heap"})' },
    { title: 'Disk usage % (node_exporter)', query: '100 - (node_filesystem_avail_bytes{mountpoint="/"} / node_filesystem_size_bytes{mountpoint="/"} * 100)' },
    { title: 'Network receive rate (bytes/s)', query: 'sum by (instance) (rate(node_network_receive_bytes_total[5m]))' },
    { title: 'LiteLLM total request rate', query: 'rate(litellm_proxy_total_requests_metric_total[5m])' },
    { title: 'LiteLLM failed request rate', query: 'rate(litellm_proxy_failed_requests_metric_total[5m])' },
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
    this.filteredRows = [];
    this.counterRows = [];
    this.gaugeRows = [];
    this.histogramRows = [];
    this.unknownRows = [];
    this.searchTerm = '';
    this.selectedTypes.clear();
    this.selectedMetrics.clear();
    this.selectedQueries.clear();
    this.accordionPage$ = 0;
    this.tablePage$ = 0;
    this.cdr.markForCheck();
    this.load();
  }

  copy(text: string): void {
    if (!text) return;
    navigator.clipboard.writeText(text).then(() => {
      this.snackBar.open('Query copied to clipboard', '', { duration: 2000 });
    });
  }

  onSearch(): void {
    this.accordionPage$ = 0;
    this.tablePage$ = 0;
    this.applyFilters();
    this.cdr.markForCheck();
  }

  clearSearch(): void {
    this.searchTerm = '';
    this.accordionPage$ = 0;
    this.tablePage$ = 0;
    this.applyFilters();
    this.cdr.markForCheck();
  }

  /** Toggle a type chip — clicking the same type again deselects it. */
  toggleType(type: MetricType): void {
    if (this.selectedTypes.has(type)) {
      this.selectedTypes.delete(type);
    } else {
      this.selectedTypes.add(type);
    }
    this.accordionPage$ = 0;
    this.tablePage$ = 0;
    this.applyFilters();
    this.cdr.markForCheck();
  }

  /** Clear all type filters (show all types). */
  clearTypeFilter(): void {
    this.selectedTypes.clear();
    this.accordionPage$ = 0;
    this.tablePage$ = 0;
    this.applyFilters();
    this.cdr.markForCheck();
  }

  onPageSizeChange(): void {
    this.accordionPage$ = 0;
    this.rebuildPages();
    this.cdr.markForCheck();
  }

  accordionGoTo(page: number): void {
    this.accordionPage$ = page;
    this.accordionPage = this.filteredRows.slice(
      page * this.accordionPageSize,
      (page + 1) * this.accordionPageSize,
    );
    this.cdr.markForCheck();
  }

  tableGoTo(page: number): void {
    this.tablePage$ = page;
    this.tablePage = this.filteredRows.slice(
      page * this.tablePageSize,
      (page + 1) * this.tablePageSize,
    );
    this.cdr.markForCheck();
  }

  /** Exposed to template for row range display. */
  min(a: number, b: number): number {
    return Math.min(a, b);
  }

  /**
   * Handle click on a metric name span in the accordion header.
   * Selects the metric's first (most representative) query string.
   * - Plain click  → select only this metric's first query
   * - Ctrl+click   → toggle this metric's first query in the multi-selection set
   */
  onMetricClick(row: MetricRow, event: MouseEvent): void {
    event.stopPropagation(); // prevent accordion from toggling
    event.preventDefault();

    const firstQuery = row.queries[0]?.query ?? row.name;

    if (event.ctrlKey || event.metaKey) {
      if (this.selectedMetrics.has(row.name)) {
        this.selectedMetrics.delete(row.name);
        this.selectedQueries.delete(firstQuery);
      } else {
        this.selectedMetrics.add(row.name);
        this.selectedQueries.add(firstQuery);
      }
    } else if (this.selectedMetrics.size === 1 && this.selectedMetrics.has(row.name)) {
      this.selectedMetrics.clear();
      this.selectedQueries.clear();
    } else {
      this.selectedMetrics = new Set([row.name]);
      this.selectedQueries = new Set([firstQuery]);
    }
    this.cdr.markForCheck();
  }

  /**
   * Handle click on a query item inside an expanded accordion panel.
   * - Plain click  → select only this query (deselect all others)
   * - Ctrl+click   → toggle this query in the multi-selection set
   */
  onQueryClick(queryStr: string, event: MouseEvent): void {
    event.stopPropagation();

    if (event.ctrlKey || event.metaKey) {
      if (this.selectedQueries.has(queryStr)) {
        this.selectedQueries.delete(queryStr);
      } else {
        this.selectedQueries.add(queryStr);
      }
    } else if (this.selectedQueries.size === 1 && this.selectedQueries.has(queryStr)) {
      this.selectedQueries.clear();
      this.selectedMetrics.clear();
    } else {
      this.selectedQueries = new Set([queryStr]);
      this.selectedMetrics.clear(); // query-level selection overrides metric-level highlight
    }
    this.cdr.markForCheck();
  }

  /** Clear all selections (metric names + query strings). */
  clearSelection(): void {
    this.selectedMetrics.clear();
    this.selectedQueries.clear();
    this.cdr.markForCheck();
  }

  /**
   * The primary query shown in the banner.
   * When multiple queries are selected, shows the first one (arbitrary PromQL can't be OR'd).
   */
  get combinedQuery(): string {
    if (this.selectedQueries.size === 0) return '';
    return [...this.selectedQueries][0];
  }

  /**
   * Extract the bare Prometheus metric name from a PromQL expression.
   * e.g. "rate(http_requests_total[5m])" → "http_requests_total"
   *      "http_requests_total"            → "http_requests_total"
   *      "{__name__=~\"foo.*\"}"          → "" (can't extract single name)
   */
  extractBareName(query: string): string {
    if (!query) return '';
    // Already a plain metric name (no parens, brackets, braces, spaces)
    if (/^[a-zA-Z_:][a-zA-Z0-9_:]*$/.test(query.trim())) return query.trim();
    // Try to extract the first bare metric name inside a function call
    // e.g. rate(metric_name[5m]), increase(metric_name[1h]), sum by (job) (rate(metric_name[5m]))
    const match = /\b([a-zA-Z_:][a-zA-Z0-9_:]*)\s*[[{(]/.exec(query);
    if (match) return match[1];
    return '';
  }

  /** Navigate to the new-agent editor with the selected PromQL query pre-filled. */
  createFlowFromQuery(): void {
    const q = this.combinedQuery;
    if (!q) return;
    const metricName = this.extractBareName(q);
    const params: Record<string, string> = { promqlQuery: q, source: 'PROMETHEUS' };
    if (metricName) params['metricName'] = metricName;
    this.router.navigate(['/agents/manage/new'], { queryParams: params });
  }

  // ── Internals ─────────────────────────────────────────────────────────────

  /** Apply both text search and type filter to produce filteredRows, then rebuild pages. */
  private applyFilters(): void {
    const term = this.searchTerm.trim().toLowerCase();
    this.filteredRows = this.allRows.filter(r => {
      const matchesText = !term || r.name.toLowerCase().includes(term);
      const matchesType = this.selectedTypes.size === 0 || this.selectedTypes.has(r.type);
      return matchesText && matchesType;
    });
    this.rebuildPages();
  }

  private rebuildPages(): void {
    this.accordionTotalPages = Math.ceil(this.filteredRows.length / this.accordionPageSize);
    this.tableTotalPages = Math.ceil(this.filteredRows.length / this.tablePageSize);
    this.accordionPage = this.filteredRows.slice(
      this.accordionPage$ * this.accordionPageSize,
      (this.accordionPage$ + 1) * this.accordionPageSize,
    );
    this.tablePage = this.filteredRows.slice(
      this.tablePage$ * this.tablePageSize,
      (this.tablePage$ + 1) * this.tablePageSize,
    );
  }

  private load(): void {
    this.http.get<string[]>('/api/monitoring/prometheus/labels/__name__/values').pipe(
      catchError(err => {
        this.error = `Failed to fetch Prometheus metric names: ${err?.message ?? err}`;
        this.loading = false;
        this.cdr.markForCheck();
        return of([] as string[]);
      }),
    ).subscribe(metricNames => {
      if (this.error) return;

      if (metricNames.length === 0) {
        this.loading = false;
        this.error = 'Prometheus returned no metric names. Check that Prometheus is reachable and has data.';
        this.cdr.markForCheck();
        return;
      }

      const rows: MetricRow[] = metricNames.map(name => {
        const type = inferType(name);
        return { name, type, queries: buildQueries(name, type) };
      });

      // Sort: counters first, then gauges, histograms, unknown; alphabetically within each group
      rows.sort((a, b) => {
        const order: Record<MetricType, number> = { counter: 0, gauge: 1, histogram: 2, summary: 3, unknown: 4 };
        const diff = order[a.type] - order[b.type];
        return diff !== 0 ? diff : a.name.localeCompare(b.name);
      });

      this.allRows = rows;
      this.filteredRows = [...rows];
      this.counterRows   = rows.filter(r => r.type === 'counter');
      this.gaugeRows     = rows.filter(r => r.type === 'gauge');
      this.histogramRows = rows.filter(r => r.type === 'histogram');
      this.unknownRows   = rows.filter(r => r.type === 'unknown' || r.type === 'summary');

      this.rebuildPages();
      this.loading = false;
      this.cdr.markForCheck();
    });
  }
}
