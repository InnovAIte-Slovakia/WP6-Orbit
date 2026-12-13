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
import { forkJoin, of, TimeoutError } from 'rxjs';
import { catchError, timeout } from 'rxjs/operators';

/** Tag keys that are the primary "service" identifiers in Tempo. */
const PRIMARY_TAG_KEYS = new Set([
  'service.name',
  'resource.service.name',
  'service',
  'app',
  'component',
]);

/** Tag keys that provide secondary context (environment, version, etc.). */
const CONTEXT_TAG_KEYS = new Set([
  'environment',
  'deployment.environment',
  'service.version',
  'service.namespace',
  'k8s.namespace.name',
  'k8s.cluster.name',
  'host.name',
  'net.host.name',
]);

export interface TagRow {
  tagKey: string;
  category: 'primary' | 'context' | 'other';
  values: string[];
  /** All pre-built sample TraceQL queries (for all values). */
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

/** Build TraceQL queries for a single selected value. */
function buildQueriesForSingle(tagKey: string, value: string): SampleQuery[] {
  const attr = tagKey.includes('.') ? `resource.${tagKey}` : tagKey;
  return [
    {
      title: `All traces for ${tagKey}="${value}"`,
      query: `{${attr}="${value}"}`,
    },
    {
      title: `Error traces for ${tagKey}="${value}"`,
      query: `{${attr}="${value}" && status=error}`,
    },
    {
      title: `Slow traces (>1s) for ${tagKey}="${value}"`,
      query: `{${attr}="${value}" && duration>1s}`,
    },
    {
      title: `Slow traces (>500ms) for ${tagKey}="${value}"`,
      query: `{${attr}="${value}" && duration>500ms}`,
    },
    {
      title: `Unset status traces for ${tagKey}="${value}"`,
      query: `{${attr}="${value}" && status=unset}`,
    },
    {
      title: `Span-level filter for ${tagKey}="${value}"`,
      query: `{${attr}="${value}"} | select(span.${tagKey})`,
    },
  ];
}

/** Build OR-condition queries for multiple selected values. */
function buildQueriesForMultiple(tagKey: string, values: string[]): SampleQuery[] {
  const sorted = [...values].sort((a, b) => a.localeCompare(b));
  const attr = tagKey.includes('.') ? `resource.${tagKey}` : tagKey;
  const orPattern = sorted.join('|');
  return [
    {
      title: `All traces — OR condition (${sorted.length} values)`,
      query: `{${attr}=~"${orPattern}"}`,
    },
    {
      title: `Error traces — OR condition`,
      query: `{${attr}=~"${orPattern}" && status=error}`,
    },
    {
      title: `Slow traces (>1s) — OR condition`,
      query: `{${attr}=~"${orPattern}" && duration>1s}`,
    },
    {
      title: `Slow traces (>500ms) — OR condition`,
      query: `{${attr}=~"${orPattern}" && duration>500ms}`,
    },
    {
      title: `Count by ${tagKey} — OR condition`,
      query: `{${attr}=~"${orPattern}"} | by(${attr})`,
    },
  ];
}

/** Build queries for all values of a tag (default state). */
function buildQueriesForAll(tagKey: string, values: string[]): SampleQuery[] {
  const queries: SampleQuery[] = [];
  const attr = tagKey.includes('.') ? `resource.${tagKey}` : tagKey;

  if (values.length === 0) {
    queries.push(
      {
        title: `All traces with any ${tagKey}`,
        query: `{${attr}=~".+"}`,
      },
      {
        title: `Error traces (any ${tagKey})`,
        query: `{${attr}=~".+" && status=error}`,
      }
    );
    return queries;
  }

  // Per-value queries (first 4 to keep it manageable)
  values.slice(0, 4).forEach(v => {
    queries.push(
      {
        title: `All traces for ${tagKey}="${v}"`,
        query: `{${attr}="${v}"}`,
      },
      {
        title: `Error traces for ${tagKey}="${v}"`,
        query: `{${attr}="${v}" && status=error}`,
      }
    );
  });

  // Catch-all regex query
  if (values.length > 1) {
    const joined = values.join('|');
    queries.push(
      {
        title: `All values combined`,
        query: `{${attr}=~"${joined}"}`,
      },
      {
        title: `Errors – all values combined`,
        query: `{${attr}=~"${joined}" && status=error}`,
      }
    );
  }

  return queries;
}

function getTagCategory(key: string): TagRow['category'] {
  if (PRIMARY_TAG_KEYS.has(key)) return 'primary';
  if (CONTEXT_TAG_KEYS.has(key)) return 'context';
  return 'other';
}

const PAGE_SIZES = [10, 25, 50, 100];
const DEFAULT_PAGE_SIZE = 25;

@Component({
  selector: 'app-tempo-queries',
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
<div class="tempo-queries-page">

  <!-- ── Header ─────────────────────────────────────────────────────────── -->
  <div class="page-header">
    <div class="header-left">
      <mat-icon class="header-icon">timeline</mat-icon>
      <div>
        <h1 class="page-title">Tempo Queries</h1>
        <p class="page-subtitle">
          Live tag discovery from Tempo — all known resource/span tags, their values,
          and ready-to-use TraceQL query samples.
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
          <div class="combined-query-label">Combined TraceQL Query (AND between sections · OR within section)</div>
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
      <p>Querying Tempo tag API…</p>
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

  <!-- ── Global sample queries — always shown once loading is done ─────── -->
  @if (!loading) {
    <mat-card class="global-card">
      <mat-card-header>
        <mat-icon mat-card-avatar>star</mat-icon>
        <mat-card-title>Global / Cross-service TraceQL Queries</mat-card-title>
        <mat-card-subtitle>Useful TraceQL queries that span all services and trace types</mat-card-subtitle>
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

  <!-- ── Tag accordion ─────────────────────────────────────────────────── -->
  @if (!loading && !error) {
    <mat-card class="table-card">
      <mat-card-header>
        <mat-icon mat-card-avatar>label</mat-icon>
        <mat-card-title>Tag Values &amp; Sample Queries</mat-card-title>
        <mat-card-subtitle>
          Discovered from Tempo's <code>/api/search/tags</code> and
          <code>/api/search/tag/&lt;name&gt;/values</code> endpoints.
          <strong>Click</strong> a value chip to filter · <strong>Ctrl+Click</strong> to add to selection (OR).
        </mat-card-subtitle>
      </mat-card-header>
      <mat-card-content>
        <!-- Summary chips -->
        <div class="summary-chips">
          <mat-chip-set>
            <mat-chip class="chip-primary">
              <mat-icon matChipAvatar>dns</mat-icon>
              {{ primaryRows.length }} service tags
            </mat-chip>
            <mat-chip class="chip-context">
              <mat-icon matChipAvatar>layers</mat-icon>
              {{ contextRows.length }} context tags
            </mat-chip>
            <mat-chip class="chip-other">
              <mat-icon matChipAvatar>more_horiz</mat-icon>
              {{ otherRows.length }} other tags
            </mat-chip>
          </mat-chip-set>
        </div>
        <!-- Search row -->
        <div class="search-wrap">
          <mat-form-field appearance="outline" class="search-field">
            <mat-label>Filter tags…</mat-label>
            <mat-icon matPrefix>search</mat-icon>
            <input matInput [(ngModel)]="searchTerm" (ngModelChange)="onSearch()" placeholder="e.g. service.name, http.method, k8s">
            @if (searchTerm) {
              <button matSuffix mat-icon-button (click)="clearSearch()">
                <mat-icon>close</mat-icon>
              </button>
            }
          </mat-form-field>
          @if (searchTerm) {
            <span class="search-count">
              {{ filteredRows.length }} / {{ allRows.length }} tags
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
        <!-- Accordion per tag (paged) -->
        <mat-accordion multi>
          @for (row of accordionPage; track row) {
            <mat-expansion-panel class="tag-panel"
              [class.panel-primary]="row.category === 'primary'"
              [class.panel-context]="row.category === 'context'">
              <mat-expansion-panel-header>
                <mat-panel-title>
                  <span class="tag-key">{{ row.tagKey }}</span>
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
                  Sample TraceQL queries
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
        <!-- No results -->
        @if (filteredRows.length === 0 && !loading && searchTerm) {
          <div class="no-results">
            <mat-icon>search_off</mat-icon>
            <span>No tags match "<strong>{{ searchTerm }}</strong>"</span>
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
              {{ filteredRows.length }} tags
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

  <!-- ── All tags compact table ─────────────────────────────────────────── -->
  @if (!loading && !error && allRows.length > 0) {
    <mat-card class="raw-table-card">
      <mat-card-header>
        <mat-icon mat-card-avatar>table_chart</mat-icon>
        <mat-card-title>All Tags — Compact Table</mat-card-title>
        <mat-card-subtitle>{{ filteredRows.length }} tags shown · {{ allRows.length }} total</mat-card-subtitle>
      </mat-card-header>
      <mat-card-content>
        <div class="table-scroll">
          <table mat-table [dataSource]="tablePage" class="tags-table">
            <ng-container matColumnDef="category">
              <th mat-header-cell *matHeaderCellDef>Category</th>
              <td mat-cell *matCellDef="let row">
                <span class="category-badge badge-{{ row.category }}">{{ row.category }}</span>
              </td>
            </ng-container>
            <ng-container matColumnDef="tagKey">
              <th mat-header-cell *matHeaderCellDef>Tag Key</th>
              <td mat-cell *matCellDef="let row">
                <code class="tag-key-code">{{ row.tagKey }}</code>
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
    .tempo-queries-page {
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
      color: #ff6d00;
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
      color: #ff6d00;
      border-color: #ff6d00;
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
    .chip-primary { background: rgba(255, 109, 0, 0.2) !important; color: #ffcc80 !important; }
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
    .badge-primary { background: rgba(255, 109, 0, 0.25); color: #ffcc80; }
    .badge-context { background: rgba(0, 188, 212, 0.25); color: #80deea; }
    .badge-other   { background: rgba(158, 158, 158, 0.2); color: #bdbdbd; }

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

    /* ── Accordion panels ────────────────────────────────────────────────── */
    .tag-panel {
      background: #252535 !important;
      border: 1px solid #2d2d3d !important;
      margin-bottom: 4px !important;
    }
    .panel-primary { border-left: 3px solid #ff6d00 !important; }
    .panel-context { border-left: 3px solid #00bcd4 !important; }

    .tag-key {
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
      color: #ffcc80;
      background: rgba(0,0,0,0.25);
      padding: 1px 5px;
      border-radius: 3px;
    }

    /* ── Filter badge ────────────────────────────────────────────────────── */
    .filter-badge {
      display: inline-flex;
      align-items: center;
      gap: 4px;
      background: rgba(255, 109, 0, 0.2);
      color: #ffcc80;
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
      color: #ffcc80;
    }

    /* ── Value chips ─────────────────────────────────────────────────────── */
    .value-chip {
      background: rgba(255, 109, 0, 0.12) !important;
      color: #ffcc80 !important;
      cursor: pointer !important;
      font-size: 0.8rem !important;
      transition: background 0.15s, transform 0.1s, box-shadow 0.15s;
      user-select: none;
    }
    .value-chip:hover {
      background: rgba(255, 109, 0, 0.28) !important;
      transform: translateY(-1px);
    }
    .value-chip.chip-selected {
      background: rgba(255, 109, 0, 0.55) !important;
      color: #fff !important;
      box-shadow: 0 0 0 2px #ff6d00;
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
      background: rgba(255, 109, 0, 0.12) !important;
      color: #ffcc80 !important;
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
      color: #ffcc80;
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
    .copy-btn:hover mat-icon { color: #ff6d00; }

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

    /* ── Raw table ───────────────────────────────────────────────────────── */
    .table-scroll { overflow-x: auto; }
    .tags-table { width: 100%; }
    .tags-table th { color: #9e9e9e; font-size: 0.8rem; }
    .tags-table td { vertical-align: middle; padding: 8px 16px; }
    .tag-key-code {
      font-family: 'Roboto Mono', monospace;
      font-size: 0.85rem;
      color: #ffcc80;
    }

    /* ── Combined query banner ───────────────────────────────────────────── */
    .combined-query-banner {
      display: flex;
      align-items: center;
      justify-content: space-between;
      gap: 16px;
      background: linear-gradient(135deg, rgba(255, 109, 0, 0.15) 0%, rgba(255, 152, 0, 0.08) 100%);
      border: 1px solid rgba(255, 109, 0, 0.4);
      border-left: 4px solid #ff6d00;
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
      color: #ff6d00;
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
      background: #ff6d00 !important;
      color: #fff !important;
      font-weight: 600;
      letter-spacing: 0.02em;
    }
    .create-flow-btn mat-icon {
      margin-right: 4px;
    }
  `],
})
export class TempoQueriesComponent implements OnInit {

  loading = true;
  error: string | null = null;
  searchTerm = '';

  primaryRows: TagRow[] = [];
  contextRows: TagRow[] = [];
  otherRows: TagRow[] = [];
  allRows: TagRow[] = [];
  filteredRows: TagRow[] = [];

  tableColumns = ['category', 'tagKey', 'values', 'sampleQuery'];

  // ── Pagination ────────────────────────────────────────────────────────────
  readonly pageSizes = PAGE_SIZES;

  /** Accordion */
  accordionPageSize = DEFAULT_PAGE_SIZE;
  accordionPage$ = 0;
  accordionPage: TagRow[] = [];
  accordionTotalPages = 0;

  /** Table */
  readonly tablePageSize = 50;
  tablePage$ = 0;
  tablePage: TagRow[] = [];
  tableTotalPages = 0;

  /** Global queries that span all services. */
  readonly globalQueries: SampleQuery[] = [
    {
      title: 'All traces (any service)',
      query: '{}',
    },
    {
      title: 'All error traces',
      query: '{status=error}',
    },
    {
      title: 'All slow traces (>1 second)',
      query: '{duration>1s}',
    },
    {
      title: 'All slow traces (>500ms)',
      query: '{duration>500ms}',
    },
    {
      title: 'Traces from any OTel-instrumented service',
      query: '{resource.service.name=~".+"}',
    },
    {
      title: 'Error traces from any OTel service',
      query: '{resource.service.name=~".+" && status=error}',
    },
    {
      title: 'Slow OTel traces (>1s)',
      query: '{resource.service.name=~".+" && duration>1s}',
    },
    {
      title: 'Traces with HTTP 5xx errors',
      query: '{span.http.status_code>=500}',
    },
    {
      title: 'Traces with HTTP 4xx errors',
      query: '{span.http.status_code>=400 && span.http.status_code<500}',
    },
    {
      title: 'Database query traces',
      query: '{span.db.system=~".+"}',
    },
    {
      title: 'Slow database queries (>200ms)',
      query: '{span.db.system=~".+" && duration>200ms}',
    },
    {
      title: 'gRPC error traces',
      query: '{span.rpc.system="grpc" && status=error}',
    },
    {
      title: 'Orbit agent traces',
      query: '{resource.service.name="orbit-agent"}',
    },
    {
      title: 'LiteLLM proxy traces',
      query: '{resource.service.name="litellm"}',
    },
    {
      title: 'LiteLLM error traces',
      query: '{resource.service.name="litellm" && status=error}',
    },
    {
      title: 'Production environment traces',
      query: '{resource.deployment.environment="production"}',
    },
    {
      title: 'Traces by span name (select)',
      query: '{} | select(name, duration, status)',
    },
    {
      title: 'Top 20 slowest traces',
      query: '{} | sort(duration desc) | limit(20)',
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
    this.filteredRows = [];
    this.primaryRows = [];
    this.contextRows = [];
    this.otherRows = [];
    this.searchTerm = '';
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

  min(a: number, b: number): number {
    return Math.min(a, b);
  }

  /**
   * Handle chip click.
   * - Plain click  → select only this value (deselect all others)
   * - Ctrl+click   → toggle this value in the multi-selection set
   */
  onChipClick(row: TagRow, value: string, event: MouseEvent): void {
    event.preventDefault();

    if (event.ctrlKey || event.metaKey) {
      // ── Multi-select (Ctrl / Cmd) ──────────────────────────────────────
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

  /** Clear all selections for a row (show all queries). */
  clearSelection(row: TagRow): void {
    row.selectedValues.clear();
    row.activeQueries = row.allQueries;
    this.cdr.markForCheck();
  }

  /** Returns the OR pattern string for the multi-hint display. */
  getOrPattern(row: TagRow): string {
    return [...row.selectedValues].sort((a, b) => a.localeCompare(b)).join('|');
  }

  /** Returns the first (only) selected value for single-select filter badge. */
  getFirstSelected(row: TagRow): string {
    return [...row.selectedValues][0] ?? '';
  }

  /**
   * Builds a combined TraceQL query from all rows that have at least one selected value.
   * Logic: AND between sections (tag keys), OR within each section (values).
   * Returns empty string when nothing is selected.
   */
  get combinedQuery(): string {
    const parts: string[] = [];
    for (const row of this.allRows) {
      if (row.selectedValues.size === 0) continue;
      const values = [...row.selectedValues].sort((a, b) => a.localeCompare(b));
      const attr = row.tagKey.includes('.') ? `resource.${row.tagKey}` : row.tagKey;
      if (values.length === 1) {
        parts.push(`${attr}="${values[0]}"`);
      } else {
        parts.push(`${attr}=~"${values.join('|')}"`);
      }
    }
    if (parts.length === 0) return '';
    return `{${parts.join(' && ')}}`;
  }

  /** Navigate to the new-flow editor with the combined TraceQL query pre-filled. */
  createFlowFromQuery(): void {
    const q = this.combinedQuery;
    if (!q) return;
    this.router.navigate(['/agents/manage/new'], {
      queryParams: { traceqlQuery: q, source: 'TEMPO' },
    });
  }

  // ── Internals ─────────────────────────────────────────────────────────────

  private rebuildActiveQueries(row: TagRow): void {
    const count = row.selectedValues.size;
    if (count === 0) {
      row.activeQueries = row.allQueries;
    } else if (count === 1) {
      row.activeQueries = buildQueriesForSingle(row.tagKey, [...row.selectedValues][0]);
    } else {
      row.activeQueries = buildQueriesForMultiple(row.tagKey, [...row.selectedValues]);
    }
  }

  private applyFilters(): void {
    const term = this.searchTerm.trim().toLowerCase();
    this.filteredRows = this.allRows.filter(r => {
      return !term || r.tagKey.toLowerCase().includes(term) ||
             r.values.some(v => v.toLowerCase().includes(term));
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
    this.http.get<string[]>('/api/monitoring/tempo/tags').pipe(
      timeout(15_000),
      catchError(err => {
        if (err instanceof TimeoutError) {
          this.error = 'Tempo tag API timed out (15 s). Check that Tempo is reachable and configured correctly.';
        } else {
          this.error = `Failed to fetch Tempo tags: ${err?.message ?? err}`;
        }
        this.loading = false;
        this.cdr.markForCheck();
        return of([] as string[]);
      }),
    ).subscribe(tagNames => {
      if (this.error) return;

      if (tagNames.length === 0) {
        this.loading = false;
        // Show global queries even when tag discovery returns nothing
        this.error = 'Tempo returned no tags. The global queries above are still available. Check that Tempo is reachable and has trace data ingested.';
        this.cdr.markForCheck();
        return;
      }

      // Fetch values for each tag in parallel (with per-request timeout)
      const valueRequests = tagNames.map(name =>
        this.http.get<string[]>(`/api/monitoring/tempo/tags/${encodeURIComponent(name)}/values`).pipe(
          timeout(10_000),
          catchError(() => of([] as string[])),
        ),
      );

      forkJoin(valueRequests).subscribe(valuesPerTag => {
        const rows: TagRow[] = tagNames.map((key, i) => {
          const values = valuesPerTag[i] ?? [];
          const category: TagRow['category'] = getTagCategory(key);
          const allQueries = buildQueriesForAll(key, values);
          return {
            tagKey: key,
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
          return diff !== 0 ? diff : a.tagKey.localeCompare(b.tagKey);
        });

        this.allRows = rows;
        this.filteredRows = [...rows];
        this.primaryRows = rows.filter(r => r.category === 'primary');
        this.contextRows = rows.filter(r => r.category === 'context');
        this.otherRows   = rows.filter(r => r.category === 'other');

        this.rebuildPages();
        this.loading = false;
        this.cdr.markForCheck();
      });
    });
  }
}
