import { Component, OnInit, ChangeDetectionStrategy, ChangeDetectorRef, DestroyRef } from '@angular/core';
import { takeUntilDestroyed } from '@angular/core/rxjs-interop';
import { HttpClient, HttpParams } from '@angular/common/http';
import { Router } from '@angular/router';
import { MatCardModule } from '@angular/material/card';
import { MatTableModule } from '@angular/material/table';
import { MatProgressSpinnerModule } from '@angular/material/progress-spinner';
import { MatIconModule } from '@angular/material/icon';
import { MatButtonModule } from '@angular/material/button';
import { MatChipsModule } from '@angular/material/chips';
import { MatSnackBar, MatSnackBarModule } from '@angular/material/snack-bar';
import { MatExpansionModule } from '@angular/material/expansion';
import { MatDividerModule } from '@angular/material/divider';
import { MatFormFieldModule } from '@angular/material/form-field';
import { MatSelectModule } from '@angular/material/select';
import { MatInputModule } from '@angular/material/input';
import { Subject, of } from 'rxjs';
import { catchError, switchMap } from 'rxjs/operators';

/** Default index pattern used for field discovery. */
const DEFAULT_INDEX = 'logs-*-infra';

/** Fields that identify the log source — shown first. */
const PRIMARY_FIELD_KEYS = new Set([
  'hostname',
  'host.name',
  'appname',
  'severity',
  'data_stream.dataset',
  'device_vendor',
  'device_type',
  'facility',
  'service.name',
  'log.level',
]);

/** Fields for which no value lookup is performed (timestamps / free text). */
const NO_LOOKUP_FIELDS = new Set(['@timestamp', 'message']);

export interface FieldRow {
  field: string;
  category: 'primary' | 'other';
  /** False for @timestamp / message (no top-values lookup). */
  lookupEnabled: boolean;
  values: string[];
  valuesLoaded: boolean;
  valuesLoading: boolean;
  valuesError: string | null;
  /** All pre-built sample queries (for all values). */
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

const j = (o: unknown): string => JSON.stringify(o);

/** Build the query clause for a set of selected values (term / terms). */
function clauseFor(field: string, values: string[]): object {
  return values.length === 1
    ? { term: { [field]: values[0] } }
    : { terms: { [field]: values } };
}

function buildQueriesForSingle(field: string, value: string): SampleQuery[] {
  return [
    { title: `All documents where ${field} = "${value}"`, query: j({ term: { [field]: value } }) },
    {
      title: `Errors for ${field} = "${value}"`,
      query: j({
        bool: {
          must: [
            { term: { [field]: value } },
            { query_string: { query: 'message:*error* OR message:*fail* OR message:*exception*' } },
          ],
        },
      }),
    },
    {
      title: `Last 15 minutes for ${field} = "${value}"`,
      query: j({
        bool: {
          must: [
            { term: { [field]: value } },
            { range: { '@timestamp': { gte: 'now-15m' } } },
          ],
        },
      }),
    },
  ];
}

function buildQueriesForMultiple(field: string, values: string[]): SampleQuery[] {
  const sorted = [...values].sort((a, b) => a.localeCompare(b));
  return [
    { title: `All documents — terms condition (${sorted.length} values)`, query: j(clauseFor(field, sorted)) },
    {
      title: 'Errors — terms condition',
      query: j({
        bool: {
          must: [
            clauseFor(field, sorted),
            { query_string: { query: 'message:*error* OR message:*fail* OR message:*exception*' } },
          ],
        },
      }),
    },
    {
      title: 'Last 15 minutes — terms condition',
      query: j({
        bool: {
          must: [
            clauseFor(field, sorted),
            { range: { '@timestamp': { gte: 'now-15m' } } },
          ],
        },
      }),
    },
  ];
}

function buildQueriesForAll(field: string, values: string[], lookupEnabled: boolean): SampleQuery[] {
  if (!lookupEnabled) {
    if (field === '@timestamp') {
      return [
        { title: 'Last 15 minutes', query: j({ range: { '@timestamp': { gte: 'now-15m' } } }) },
        { title: 'Last hour', query: j({ range: { '@timestamp': { gte: 'now-1h' } } }) },
        { title: 'Last 24 hours', query: j({ range: { '@timestamp': { gte: 'now-24h' } } }) },
      ];
    }
    return [
      { title: `${field} contains "error"`, query: j({ match: { [field]: 'error' } }) },
      { title: `${field} contains "fail" or "exception"`, query: j({ match: { [field]: 'fail exception' } }) },
      {
        title: `${field} wildcard error/fail`,
        query: j({ query_string: { query: `${field}:*error* OR ${field}:*fail*` } }),
      },
    ];
  }

  const queries: SampleQuery[] = [
    { title: `Documents that have a ${field}`, query: j({ exists: { field } }) },
  ];
  values.slice(0, 5).forEach(v => {
    queries.push({ title: `All documents where ${field} = "${v}"`, query: j({ term: { [field]: v } }) });
  });
  if (values.length > 1) {
    queries.push({
      title: `All values combined (${values.length})`,
      query: j({ terms: { [field]: values } }),
    });
  }
  return queries;
}

function resolveCategory(field: string): FieldRow['category'] {
  return PRIMARY_FIELD_KEYS.has(field) ? 'primary' : 'other';
}

function toRow(field: string): FieldRow {
  const lookupEnabled = !NO_LOOKUP_FIELDS.has(field);
  const allQueries = buildQueriesForAll(field, [], lookupEnabled);
  return {
    field,
    category: resolveCategory(field),
    lookupEnabled,
    values: [],
    valuesLoaded: false,
    valuesLoading: false,
    valuesError: null,
    allQueries,
    activeQueries: allQueries,
    selectedValues: new Set<string>(),
  };
}

/**
 * Prefers the backend's `{error, message}` body (e.g. "OpenSearch rejected the configured
 * credentials (HTTP 401)") over Angular's generic "Http failure response ..." text.
 */
function apiErrorMessage(err: unknown): string {
  const e = err as { error?: { message?: string } | string; status?: number; message?: string } | null;
  const body = e?.error;
  if (body && typeof body === 'object' && body.message) return body.message;
  if (typeof body === 'string' && body.trim() && !body.trim().startsWith('<')) return body.trim();
  if (e?.status === 0) return 'Orbit backend is not reachable';
  return e?.message ?? String(err);
}

@Component({
  selector: 'app-opensearch-queries',
  standalone: true,
  changeDetection: ChangeDetectionStrategy.OnPush,
  imports: [
    MatCardModule,
    MatTableModule,
    MatProgressSpinnerModule,
    MatIconModule,
    MatButtonModule,
    MatChipsModule,
    MatSnackBarModule,
    MatExpansionModule,
    MatDividerModule,
    MatFormFieldModule,
    MatSelectModule,
    MatInputModule,
  ],
  template: `
<div class="opensearch-queries-page">

  <!-- ── Header ─────────────────────────────────────────────────────────── -->
  <div class="page-header">
    <div class="header-left">
      <mat-icon class="header-icon">search</mat-icon>
      <div>
        <h1 class="page-title">OpenSearch Queries</h1>
        <p class="page-subtitle">
          Live field discovery from OpenSearch — index fields, their top values,
          and ready-to-use Query DSL samples.
          <strong>Click</strong> a value to filter · <strong>Ctrl+Click</strong> to multi-select (terms condition).
          Values are loaded when a field is expanded.
        </p>
      </div>
    </div>
    <button mat-stroked-button (click)="reload()" [disabled]="loading" class="reload-btn">
      <mat-icon>refresh</mat-icon>
      Refresh
    </button>
  </div>

  <!-- ── Index selector ─────────────────────────────────────────────────── -->
  <mat-card class="index-card">
    <mat-card-header>
      <mat-icon mat-card-avatar>dataset</mat-icon>
      <mat-card-title>Index / Pattern</mat-card-title>
      <mat-card-subtitle>Fields and values are discovered from the selected index pattern</mat-card-subtitle>
    </mat-card-header>
    <mat-card-content>
      <div class="index-bar">
        <mat-form-field appearance="outline" class="index-field" subscriptSizing="dynamic">
          <mat-label>Index</mat-label>
          <mat-select [value]="selectedIndex" (selectionChange)="selectIndex($event.value)">
            @for (opt of indexOptions; track opt) {
              <mat-option [value]="opt">{{ opt }}</mat-option>
            }
          </mat-select>
        </mat-form-field>
        <mat-form-field appearance="outline" class="custom-index-field" subscriptSizing="dynamic">
          <mat-label>Custom pattern</mat-label>
          <input matInput #customIndex placeholder="e.g. logs-*-infra"
                 (keydown.enter)="applyCustomIndex(customIndex.value); customIndex.value = ''">
        </mat-form-field>
        <button mat-stroked-button class="reload-btn" type="button"
                title="Use the custom index pattern"
                (click)="applyCustomIndex(customIndex.value); customIndex.value = ''">
          <mat-icon>check</mat-icon>
          Apply
        </button>
        @if (indicesError) {
          <span class="index-warn">{{ indicesError }}</span>
        } @else {
          <span class="index-hint">{{ discoveredIndices.length }} index(es) discovered</span>
        }
      </div>
    </mat-card-content>
  </mat-card>

  <!-- ── Combined query banner ─────────────────────────────────────────── -->
  @if (combinedQuery) {
    <div class="combined-query-banner">
      <div class="combined-query-left">
        <mat-icon class="combined-icon">filter_alt</mat-icon>
        <div class="combined-query-content">
          <div class="combined-query-label">Combined Query DSL (bool must: AND between fields · terms within field)</div>
          <code class="combined-query-code">{{ combinedQuery }}</code>
        </div>
      </div>
      <div class="combined-query-actions">
        <button mat-icon-button title="Copy query" (click)="copy(combinedQuery)" class="copy-btn">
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
      <p>Querying OpenSearch field mappings…</p>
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
        <mat-card-title>Global Queries</mat-card-title>
        <mat-card-subtitle>Query DSL clauses that are not tied to a single field value</mat-card-subtitle>
      </mat-card-header>
      <mat-card-content>
        <div class="query-grid">
          @for (q of globalQueries; track q.title) {
            <div class="query-item">
              <div class="query-title">{{ q.title }}</div>
              <div class="query-code-wrap">
                <code class="query-code">{{ q.query }}</code>
                <button mat-icon-button title="Copy query" (click)="copy(q.query)" class="copy-btn">
                  <mat-icon>content_copy</mat-icon>
                </button>
              </div>
            </div>
          }
        </div>
      </mat-card-content>
    </mat-card>
  }

  <!-- ── Field accordion ────────────────────────────────────────────────── -->
  @if (!loading && !error) {
    <mat-card class="table-card">
      <mat-card-header>
        <mat-icon mat-card-avatar>label</mat-icon>
        <mat-card-title>Field Values &amp; Sample Queries</mat-card-title>
        <mat-card-subtitle>
          Discovered from <code>/api/monitoring/opensearch/fields</code>; top values are loaded on demand.
          <strong>Click</strong> a value chip to filter · <strong>Ctrl+Click</strong> to add to selection.
        </mat-card-subtitle>
      </mat-card-header>
      <mat-card-content>
        <div class="summary-chips">
          <mat-chip-set>
            <mat-chip class="chip-primary">
              <mat-icon matChipAvatar>dns</mat-icon>
              {{ primaryRows.length }} primary fields
            </mat-chip>
            <mat-chip class="chip-other">
              <mat-icon matChipAvatar>more_horiz</mat-icon>
              {{ otherRows.length }} other fields
            </mat-chip>
          </mat-chip-set>
        </div>
        <mat-divider></mat-divider>
        @if (allRows.length === 0) {
          <p class="no-values">No fields found for index "{{ selectedIndex }}".</p>
        }
        <mat-accordion multi>
          @for (row of allRows; track row.field) {
            <mat-expansion-panel class="label-panel"
              [class.panel-primary]="row.category === 'primary'"
              (opened)="onPanelOpened(row)">
              <mat-expansion-panel-header>
                <mat-panel-title>
                  <span class="label-key">{{ row.field }}</span>
                  <span class="category-badge badge-{{ row.category }}">{{ row.category }}</span>
                </mat-panel-title>
                <mat-panel-description>
                  @if (!row.lookupEnabled) {
                    <span class="no-values">free text / timestamp — no value lookup</span>
                  } @else if (row.valuesLoading) {
                    <span class="no-values">loading values…</span>
                  } @else if (row.valuesLoaded && row.values.length > 0) {
                    <span>
                      {{ row.values.length }} value{{ row.values.length !== 1 ? 's' : '' }}:
                      <span class="value-preview">{{ row.values.slice(0, 4).join(', ') }}{{ row.values.length > 4 ? ', …' : '' }}</span>
                    </span>
                  } @else if (row.valuesLoaded) {
                    <span class="no-values">no values found</span>
                  } @else {
                    <span class="no-values">expand to load values</span>
                  }
                </mat-panel-description>
              </mat-expansion-panel-header>

              @if (row.valuesLoading) {
                <div class="values-loading">
                  <mat-spinner diameter="20"></mat-spinner>
                  <span>Loading top values…</span>
                </div>
              }
              @if (row.valuesError) {
                <div class="values-error">
                  <mat-icon>error_outline</mat-icon>
                  <span>{{ row.valuesError }}</span>
                  <button mat-button type="button" (click)="loadValues(row, true)">Retry</button>
                </div>
              }

              @if (row.values.length > 0) {
                <div class="values-section">
                  <h4 class="section-label">
                    Known values
                    <span class="hint">(click to filter · Ctrl+click to multi-select)</span>
                  </h4>
                  <mat-chip-set>
                    <mat-chip
                      class="value-chip all-chip"
                      title="Clear selection"
                      [class.chip-selected]="row.selectedValues.size === 0"
                      (click)="clearSelection(row)">
                      @if (row.selectedValues.size === 0) {
                        <mat-icon
                        style="font-size:14px;width:14px;height:14px;margin-right:4px;">check</mat-icon>
                      }
                      all
                    </mat-chip>
                    @for (v of row.values; track v) {
                      <mat-chip
                        class="value-chip"
                        [class.chip-selected]="row.selectedValues.has(v)"
                        (click)="onChipClick(row, v, $event)">
                        {{ v }}
                      </mat-chip>
                    }
                  </mat-chip-set>
                  @if (row.selectedValues.size > 1) {
                    <div class="multi-hint">
                      <mat-icon style="font-size:14px;width:14px;height:14px;vertical-align:middle;">info_outline</mat-icon>
                      {{ row.selectedValues.size }} values selected — queries use a terms condition
                      (<code>{{ getTermsPreview(row) }}</code>)
                    </div>
                  }
                </div>
              }

              <div class="queries-section">
                <h4 class="section-label">
                  Sample Query DSL
                  @if (row.selectedValues.size > 0) {
                    <span class="filter-badge">
                      <mat-icon style="font-size:13px;width:13px;height:13px;vertical-align:middle;">filter_alt</mat-icon>
                      @if (row.selectedValues.size === 1) {
                        filtered: {{ getFirstSelected(row) }}
                      }
                      @if (row.selectedValues.size > 1) {
                        {{ row.selectedValues.size }} values (terms)
                      }
                      <button mat-icon-button class="clear-filter-btn"
                        title="Clear selection"
                        (click)="clearSelection(row)">
                        <mat-icon>close</mat-icon>
                      </button>
                    </span>
                  }
                </h4>
                <div class="query-grid">
                  @for (q of row.activeQueries; track q.title) {
                    <div class="query-item">
                      <div class="query-title">{{ q.title }}</div>
                      <div class="query-code-wrap">
                        <code class="query-code">{{ q.query }}</code>
                        <button mat-icon-button title="Copy query" (click)="copy(q.query)" class="copy-btn">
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

  <!-- ── All fields compact table ───────────────────────────────────────── -->
  @if (!loading && !error && allRows.length > 0) {
    <mat-card class="raw-table-card">
      <mat-card-header>
        <mat-icon mat-card-avatar>table_chart</mat-icon>
        <mat-card-title>All Fields — Compact Table</mat-card-title>
        <mat-card-subtitle>Values appear here once a field has been expanded above</mat-card-subtitle>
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
            <ng-container matColumnDef="field">
              <th mat-header-cell *matHeaderCellDef>Field</th>
              <td mat-cell *matCellDef="let row">
                <code class="label-key-code">{{ row.field }}</code>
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
              <th mat-header-cell *matHeaderCellDef>Quick Query</th>
              <td mat-cell *matCellDef="let row">
                <div class="query-code-wrap">
                  <code class="query-code">{{ row.allQueries[0]?.query }}</code>
                  <button mat-icon-button title="Copy" (click)="copy(row.allQueries[0]?.query)" class="copy-btn">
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
    .opensearch-queries-page {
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

    /* ── Index selector ──────────────────────────────────────────────────── */
    .index-card {
      background: #1e1e2e;
      border: 1px solid #2d2d3d;
    }
    .index-bar {
      display: flex;
      align-items: center;
      gap: 16px;
      flex-wrap: wrap;
      padding-top: 12px;
    }
    .index-field { min-width: 320px; }
    .custom-index-field { min-width: 260px; }
    .index-hint { color: #757575; font-size: 0.78rem; }
    .index-warn { color: #ffb74d; font-size: 0.78rem; }
    .values-loading {
      display: flex;
      align-items: center;
      gap: 10px;
      color: #9e9e9e;
      font-size: 0.85rem;
      margin-top: 12px;
    }
    .values-error {
      display: flex;
      align-items: center;
      gap: 8px;
      color: #ef9a9a;
      font-size: 0.85rem;
      margin-top: 12px;
    }
  `],
})
export class OpenSearchQueriesComponent implements OnInit {

  loading = true;
  error: string | null = null;

  selectedIndex = DEFAULT_INDEX;
  discoveredIndices: string[] = [];
  indicesError: string | null = null;
  /** Options shown in the index selector: default pattern, custom picks, discovered indices. */
  indexOptions: string[] = [DEFAULT_INDEX];

  primaryRows: FieldRow[] = [];
  otherRows: FieldRow[] = [];
  allRows: FieldRow[] = [];

  tableColumns = ['category', 'field', 'values', 'sampleQuery'];

  /** Global queries not tied to a single field value. */
  readonly globalQueries: SampleQuery[] = [
    { title: 'Match all documents', query: j({ match_all: {} }) },
    { title: 'Messages containing "error"', query: j({ match: { message: 'error' } }) },
    {
      title: 'Errors or failures (wildcard)',
      query: j({ query_string: { query: 'message:*error* OR message:*fail*' } }),
    },
    { title: 'Last 15 minutes', query: j({ range: { '@timestamp': { gte: 'now-15m' } } }) },
    {
      title: 'Errors in the last 15 minutes, excluding "debug"',
      query: j({
        bool: {
          must: [
            { match: { message: 'error' } },
            { range: { '@timestamp': { gte: 'now-15m' } } },
          ],
          must_not: [{ match: { message: 'debug' } }],
        },
      }),
    },
  ];

  private readonly fieldsRequest$ = new Subject<string>();

  constructor(
    private readonly http: HttpClient,
    private readonly snackBar: MatSnackBar,
    private readonly cdr: ChangeDetectorRef,
    private readonly router: Router,
    destroyRef: DestroyRef,
  ) {
    // switchMap drops stale responses when the index changes quickly.
    this.fieldsRequest$.pipe(
      switchMap(index =>
        this.http.get<string[]>('/api/monitoring/opensearch/fields', { params: this.indexParams(index) }).pipe(
          catchError(err => {
            this.error = `Failed to fetch OpenSearch fields for "${index}": ${apiErrorMessage(err)}`;
            return of(null);
          }),
        ),
      ),
      takeUntilDestroyed(destroyRef),
    ).subscribe(fields => {
      if (fields !== null) {
        const names = (fields ?? []).filter(f => !!f);
        if (names.length === 0) {
          this.error = `OpenSearch returned no fields for "${this.selectedIndex}". Check the index pattern and that data exists.`;
          this.setRows([]);
        } else {
          this.error = null;
          this.setRows(names.map(toRow));
        }
      } else {
        this.setRows([]);
      }
      this.loading = false;
      this.cdr.markForCheck();
    });
  }

  ngOnInit(): void {
    this.loadIndices();
    this.loadFields();
  }

  reload(): void {
    this.loadIndices();
    this.loadFields();
  }

  /** Index chosen from the selector. */
  selectIndex(index: string): void {
    const value = (index ?? '').trim();
    if (!value || value === this.selectedIndex) return;
    this.selectedIndex = value;
    this.loadFields();
  }

  /** Custom (editable) index pattern. */
  applyCustomIndex(raw: string): void {
    const value = (raw ?? '').trim();
    if (!value) return;
    if (!this.indexOptions.includes(value)) {
      this.indexOptions = [...this.indexOptions, value];
    }
    if (value === this.selectedIndex) {
      this.cdr.markForCheck();
      return;
    }
    this.selectedIndex = value;
    this.loadFields();
  }

  copy(text: string): void {
    if (!text) return;
    navigator.clipboard.writeText(text).then(() => {
      this.snackBar.open('Query copied to clipboard', '', { duration: 2000 });
    });
  }

  /** Lazy-load values the first time a panel is opened. */
  onPanelOpened(row: FieldRow): void {
    if (!row.lookupEnabled || row.valuesLoaded || row.valuesLoading) return;
    this.loadValues(row);
  }

  loadValues(row: FieldRow, force = false): void {
    if (!row.lookupEnabled || row.valuesLoading || (row.valuesLoaded && !force)) return;
    row.valuesLoading = true;
    row.valuesError = null;
    this.cdr.markForCheck();

    this.http.get<string[]>(
      `/api/monitoring/opensearch/fields/${encodeURIComponent(row.field)}/values`,
      { params: this.indexParams(this.selectedIndex) },
    ).pipe(
      catchError(err => {
        row.valuesError = `Failed to load values: ${apiErrorMessage(err)}`;
        return of(null);
      }),
    ).subscribe(values => {
      // Ignore if the index changed meanwhile and rows were rebuilt.
      if (!this.allRows.includes(row)) return;
      row.valuesLoading = false;
      if (values !== null) {
        row.values = values ?? [];
        row.valuesLoaded = true;
        row.allQueries = buildQueriesForAll(row.field, row.values, row.lookupEnabled);
        // Drop selections that no longer exist
        row.selectedValues = new Set([...row.selectedValues].filter(v => row.values.includes(v)));
        this.rebuildActiveQueries(row);
      }
      this.cdr.markForCheck();
    });
  }

  /**
   * Handle chip click.
   * - Plain click  → select only this value (deselect all others)
   * - Ctrl+click   → toggle this value in the multi-selection set
   */
  onChipClick(row: FieldRow, value: string, event: MouseEvent): void {
    event.preventDefault();

    if (event.ctrlKey || event.metaKey) {
      if (row.selectedValues.has(value)) {
        row.selectedValues.delete(value);
      } else {
        row.selectedValues.add(value);
      }
    } else if (row.selectedValues.size === 1 && row.selectedValues.has(value)) {
      row.selectedValues.clear();
    } else {
      row.selectedValues = new Set([value]);
    }

    this.rebuildActiveQueries(row);
    this.cdr.markForCheck();
  }

  clearSelection(row: FieldRow): void {
    row.selectedValues.clear();
    row.activeQueries = row.allQueries;
    this.cdr.markForCheck();
  }

  /** Preview of the terms clause for the multi-hint display. */
  getTermsPreview(row: FieldRow): string {
    const sorted = [...row.selectedValues].sort((a, b) => a.localeCompare(b));
    return j({ terms: { [row.field]: sorted } });
  }

  getFirstSelected(row: FieldRow): string {
    return [...row.selectedValues][0] ?? '';
  }

  /**
   * Combined Query DSL clause from all fields that have at least one selected value.
   * AND between fields (bool.must), terms/OR within a field. Empty when nothing selected.
   */
  get combinedQuery(): string {
    const clauses: object[] = [];
    for (const row of this.allRows) {
      if (row.selectedValues.size === 0) continue;
      const values = [...row.selectedValues].sort((a, b) => a.localeCompare(b));
      clauses.push(clauseFor(row.field, values));
    }
    if (clauses.length === 0) return '';
    if (clauses.length === 1) return j(clauses[0]);
    return j({ bool: { must: clauses } });
  }

  /** Navigate to the new-agent editor with the combined query pre-filled. */
  createFlowFromQuery(): void {
    const q = this.combinedQuery;
    if (!q) return;
    this.router.navigate(['/agents/manage/new'], {
      queryParams: {
        opensearchQuery: q,
        opensearchIndex: this.selectedIndex,
        source: 'OPENSEARCH',
      },
    });
  }

  // ── Internals ─────────────────────────────────────────────────────────────

  private indexParams(index: string): HttpParams {
    const trimmed = (index ?? '').trim();
    return trimmed ? new HttpParams().set('index', trimmed) : new HttpParams();
  }

  private rebuildActiveQueries(row: FieldRow): void {
    const count = row.selectedValues.size;
    if (count === 0) {
      row.activeQueries = row.allQueries;
    } else if (count === 1) {
      row.activeQueries = buildQueriesForSingle(row.field, [...row.selectedValues][0]);
    } else {
      row.activeQueries = buildQueriesForMultiple(row.field, [...row.selectedValues]);
    }
  }

  private setRows(rows: FieldRow[]): void {
    // primary first, then other; alphabetical within each group
    rows.sort((a, b) => {
      const order = { primary: 0, other: 1 };
      const diff = order[a.category] - order[b.category];
      return diff !== 0 ? diff : a.field.localeCompare(b.field);
    });
    this.allRows = rows;
    this.primaryRows = rows.filter(r => r.category === 'primary');
    this.otherRows = rows.filter(r => r.category === 'other');
  }

  private loadFields(): void {
    this.loading = true;
    this.error = null;
    this.setRows([]);
    this.cdr.markForCheck();
    this.fieldsRequest$.next(this.selectedIndex);
  }

  private loadIndices(): void {
    this.indicesError = null;
    this.http.get<string[]>('/api/monitoring/opensearch/indices').pipe(
      catchError(err => {
        this.indicesError = `Could not list indices: ${apiErrorMessage(err)}`;
        return of([] as string[]);
      }),
    ).subscribe(indices => {
      this.discoveredIndices = [...new Set((indices ?? []).filter(i => !!i))].sort((a, b) => a.localeCompare(b));
      const options = [DEFAULT_INDEX];
      if (!options.includes(this.selectedIndex)) options.push(this.selectedIndex);
      for (const i of this.discoveredIndices) {
        if (!options.includes(i)) options.push(i);
      }
      // Keep custom patterns the user added earlier
      for (const o of this.indexOptions) {
        if (!options.includes(o)) options.push(o);
      }
      this.indexOptions = options;
      this.cdr.markForCheck();
    });
  }
}
