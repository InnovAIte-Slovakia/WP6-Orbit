import {
  Component,
  OnInit,
  ChangeDetectionStrategy,
  ChangeDetectorRef,
  ViewChild,
  ElementRef,
  ViewEncapsulation,
} from '@angular/core';
import { CommonModule } from '@angular/common';
import { FormsModule } from '@angular/forms';
import { HttpClient, HttpHeaders } from '@angular/common/http';
import { SafeHtml } from '@angular/platform-browser';
import { YamlHighlightService } from '../../services/yaml-highlight.service';
import { Router, RouterLink } from '@angular/router';
import { MatIconModule } from '@angular/material/icon';
import { MatButtonModule } from '@angular/material/button';
import { MatTooltipModule } from '@angular/material/tooltip';
import { MatProgressSpinnerModule } from '@angular/material/progress-spinner';
import { MatSnackBar, MatSnackBarModule } from '@angular/material/snack-bar';
import { MatDialog, MatDialogModule } from '@angular/material/dialog';
import { MatSlideToggleModule } from '@angular/material/slide-toggle';
import { MatChipsModule } from '@angular/material/chips';
import { AgentManagementService, AgentFlowDto, FlowGroupDto } from '../../services/agent-management.service';
import { DeleteConfirmDialogComponent } from './delete-confirm-dialog.component';
import { ImportYamlDialogComponent } from './import-yaml-dialog.component';

@Component({
  selector: 'app-agent-list',
  standalone: true,
  changeDetection: ChangeDetectionStrategy.OnPush,
  encapsulation: ViewEncapsulation.None,
  imports: [
    CommonModule,
    FormsModule,
    RouterLink,
    MatIconModule,
    MatButtonModule,
    MatTooltipModule,
    MatProgressSpinnerModule,
    MatSnackBarModule,
    MatDialogModule,
    MatSlideToggleModule,
    MatChipsModule,
  ],
  template: `
    <!-- Hidden file input for YAML import -->
    <input #yamlFileInput type="file" accept=".yml,.yaml" style="display:none"
      (change)="onFileSelected($event)" />
    
    <div class="mgmt-container">
      <!-- Header -->
      <div class="mgmt-header">
        <div class="header-left">
          <a routerLink="/agents" class="back-link" matTooltip="Back to executions">
            <mat-icon>arrow_back</mat-icon>
          </a>
          <mat-icon class="header-icon">manage_accounts</mat-icon>
          <div>
            <h1>Manage Agent Flows</h1>
            <span class="subtitle">Create, edit and remove agent/flow configurations</span>
          </div>
        </div>
        <div class="header-actions">
          <!-- Selection toolbar (shown when at least one card is selected) -->
          @if (selectedNames.size > 0) {
            <div class="selection-toolbar">
              <span class="selection-count">
                <mat-icon>check_box</mat-icon>
                {{ selectedNames.size }} selected
              </span>
              <button mat-stroked-button (click)="exportSelected()" [disabled]="exporting"
                matTooltip="Download YAML for selected flows">
                @if (exporting) {
                  <mat-spinner diameter="16" class="btn-spinner"></mat-spinner>
                }
                @if (!exporting) {
                  <mat-icon>download</mat-icon>
                }
                Export Selected
              </button>
              <button mat-icon-button (click)="clearSelection()" matTooltip="Clear selection">
                <mat-icon>close</mat-icon>
              </button>
            </div>
          }
    
          <!-- Normal toolbar -->
          <button mat-stroked-button (click)="exportYaml()" [disabled]="exporting"
            matTooltip="Download all flows as agents.yml">
            @if (exporting) {
              <mat-spinner diameter="16" class="btn-spinner"></mat-spinner>
            }
            @if (!exporting) {
              <mat-icon>download</mat-icon>
            }
            Export All
          </button>
          <button mat-stroked-button (click)="triggerImport()" [disabled]="importing"
            matTooltip="Import agents.yml from your local disk">
            @if (importing) {
              <mat-spinner diameter="16" class="btn-spinner"></mat-spinner>
            }
            @if (!importing) {
              <mat-icon>upload_file</mat-icon>
            }
            Import YAML
          </button>
          <button mat-stroked-button (click)="toggleYamlEditor()"
            [color]="showYamlEditor ? 'accent' : ''"
            matTooltip="Edit the full agents.yml configuration directly">
            <mat-icon>code</mat-icon>
            Manage as YAML
          </button>
          <button mat-stroked-button (click)="toggleGroupsPanel()"
            [color]="showGroupsPanel ? 'accent' : ''"
            matTooltip="Manage flow groups (create, edit, delete)">
            <mat-icon>workspaces</mat-icon>
            Groups
          </button>
          <button mat-raised-button color="primary" (click)="createNew()">
            <mat-icon>add</mat-icon>
            New Flow
          </button>
        </div>
      </div>
    
      <!-- ── Group Filter Bar ───────────────────────────────────────────────── -->
      @if (groups.length > 0 || hasUngroupedFlows()) {
        <div class="group-filter-bar">
          <mat-icon class="group-filter-icon">workspaces</mat-icon>
          <span class="group-filter-label">Filter by group:</span>
          <div class="group-chips">
            @for (g of groups; track g) {
              <button class="group-chip"
                [class.active]="isGroupFilterActive(g.name)"
                [style.--chip-color]="g.color || '#6366f1'"
                (click)="toggleGroupFilter(g.name)"
                [matTooltip]="g.description || g.name">
                <span class="group-chip-dot" [style.background]="g.color || '#6366f1'"></span>
                {{ g.name }}
                <span class="group-chip-count">({{ flowCountForGroup(g.name) }})</span>
              </button>
            }
            @if (hasUngroupedFlows()) {
              <button class="group-chip group-chip-unassigned"
                [class.active]="isGroupFilterActive(null)"
                (click)="toggleGroupFilter(null)"
                matTooltip="Flows without a group">
                <mat-icon class="group-chip-icon">remove_circle_outline</mat-icon>
                No Group
                <span class="group-chip-count">({{ flowCountForGroup(null) }})</span>
              </button>
            }
          </div>
          @if (selectedGroupFilters.size > 0) {
            <button mat-icon-button
              (click)="clearGroupFilters()" matTooltip="Clear group filter"
              class="clear-group-filter-btn">
              <mat-icon>close</mat-icon>
            </button>
          }
          @if (selectedGroupFilters.size > 0) {
            <span class="group-filter-result">
              Showing {{ filteredFlows.length }} of {{ flows.length }} flows
            </span>
          }
        </div>
      }
    
      <!-- ── Manage Groups Panel ────────────────────────────────────────────── -->
      @if (showGroupsPanel) {
        <div class="groups-panel">
          <div class="groups-panel-header">
            <div class="groups-panel-title">
              <mat-icon>workspaces</mat-icon>
              <span>Manage Flow Groups</span>
            </div>
            <div class="groups-panel-actions">
              @if (!newGroupMode) {
                <button mat-stroked-button (click)="startNewGroup()">
                  <mat-icon>add</mat-icon>
                  New Group
                </button>
              }
              <button mat-icon-button (click)="toggleGroupsPanel()" matTooltip="Close panel">
                <mat-icon>close</mat-icon>
              </button>
            </div>
          </div>
          <!-- New group form -->
          @if (newGroupMode) {
            <div class="group-form">
              <div class="group-form-title">New Group</div>
              <div class="group-form-fields">
                <input class="group-input" [(ngModel)]="newGroupName" placeholder="Group name (e.g. GNOTHEIA)" autocomplete="off">
                <input class="group-input" [(ngModel)]="newGroupDescription" placeholder="Description (optional)" autocomplete="off">
                <div class="color-row">
                  <label class="color-label">Color</label>
                  <input type="color" [(ngModel)]="newGroupColor" class="color-input-small">
                  <div class="color-presets-row">
                    @for (c of groupColorPresets; track c) {
                      <button type="button" class="preset-dot"
                        [style.background]="c" (click)="newGroupColor = c"
                      [class.active]="newGroupColor === c"></button>
                    }
                  </div>
                </div>
              </div>
              @if (createGroupError) {
                <div class="group-form-error">
                  <mat-icon>error</mat-icon>{{ createGroupError }}
                </div>
              }
              <div class="group-form-btns">
                <button mat-stroked-button (click)="cancelNewGroup()"><mat-icon>close</mat-icon> Cancel</button>
                <button mat-raised-button color="primary" [disabled]="creatingGroup || !newGroupName?.trim()" (click)="saveNewGroup()">
                  @if (creatingGroup) {
                    <mat-spinner diameter="14" style="display:inline-block;margin-right:4px;"></mat-spinner>
                  }
                  @if (!creatingGroup) {
                    <mat-icon>check</mat-icon>
                    } Create
                  </button>
                </div>
              </div>
            }
            <!-- Group list -->
            @if (groups.length === 0 && !newGroupMode) {
              <div class="groups-list">
                <div class="groups-empty">
                  <mat-icon>workspaces</mat-icon>
                  <span>No groups yet. Create your first group above.</span>
                </div>
              </div>
            }
            @if (groups.length > 0) {
              <div class="groups-list">
                @for (g of groups; track g) {
                  <div class="group-item">
                    <!-- View mode -->
                    @if (editingGroup !== g) {
                      <div class="group-item-info">
                        <span class="group-item-dot" [style.background]="g.color || '#6366f1'"></span>
                        <span class="group-item-name">{{ g.name }}</span>
                        @if (g.description) {
                          <span class="group-item-desc">— {{ g.description }}</span>
                        }
                        <span class="group-item-count">{{ flowCountForGroup(g.name) }} flow(s)</span>
                      </div>
                      <div class="group-item-actions">
                        @if (deletingGroup !== g.name) {
                          <button mat-icon-button (click)="startEditGroup(g)" matTooltip="Edit group">
                            <mat-icon>edit</mat-icon>
                          </button>
                          <button mat-icon-button color="warn" (click)="confirmDeleteGroup(g)" matTooltip="Delete group">
                            <mat-icon>delete</mat-icon>
                          </button>
                        }
                        @if (deletingGroup === g.name) {
                          <span class="delete-confirm-text">Delete "{{ g.name }}"?</span>
                          <button mat-stroked-button color="warn" (click)="deleteGroup(g)">Yes, delete</button>
                          <button mat-stroked-button (click)="cancelDeleteGroup()">Cancel</button>
                        }
                      </div>
                    }
                    <!-- Edit mode -->
                    @if (editingGroup === g) {
                      <div class="group-edit-form">
                        <div class="group-form-fields">
                          <input class="group-input" [(ngModel)]="editGroupName" placeholder="Group name" autocomplete="off">
                          <input class="group-input" [(ngModel)]="editGroupDescription" placeholder="Description (optional)" autocomplete="off">
                          <div class="color-row">
                            <label class="color-label">Color</label>
                            <input type="color" [(ngModel)]="editGroupColor" class="color-input-small">
                            <div class="color-presets-row">
                              @for (c of groupColorPresets; track c) {
                                <button type="button" class="preset-dot"
                                  [style.background]="c" (click)="editGroupColor = c"
                                [class.active]="editGroupColor === c"></button>
                              }
                            </div>
                          </div>
                        </div>
                        @if (saveGroupError) {
                          <div class="group-form-error">
                            <mat-icon>error</mat-icon>{{ saveGroupError }}
                          </div>
                        }
                        <div class="group-form-btns">
                          <button mat-stroked-button (click)="cancelEditGroup()"><mat-icon>close</mat-icon> Cancel</button>
                          <button mat-raised-button color="primary" [disabled]="savingGroup" (click)="saveEditGroup()">
                            @if (savingGroup) {
                              <mat-spinner diameter="14" style="display:inline-block;margin-right:4px;"></mat-spinner>
                            }
                            @if (!savingGroup) {
                              <mat-icon>save</mat-icon>
                              } Save
                            </button>
                          </div>
                        </div>
                      }
                    </div>
                  }
                </div>
              }
            </div>
          }
    
          <!-- Selection hint bar -->
          @if (flows.length > 0 && selectedNames.size === 0) {
            <div class="selection-hint">
              <mat-icon>info_outline</mat-icon>
              <span>Click a card to select it for export. Hold <kbd>Ctrl</kbd> or just click multiple cards.</span>
              <button mat-button (click)="selectAll()">Select all</button>
            </div>
          }
          @if (selectedNames.size > 0) {
            <div class="selection-hint selection-hint--active">
              <mat-icon>check_circle_outline</mat-icon>
              <span>{{ selectedNames.size }} of {{ flows.length }} flows selected.</span>
              <button mat-button (click)="selectAll()">Select all</button>
              <button mat-button (click)="clearSelection()">Deselect all</button>
            </div>
          }
    
          <!-- ── YAML Editor Panel ──────────────────────────────────────────── -->
          @if (showYamlEditor) {
            <div class="config-editor-panel">
              <div class="editor-header">
                <div class="editor-title">
                  <mat-icon>code</mat-icon>
                  <span>agents.yml</span>
                  @if (configFilePath) {
                    <span class="config-file-path">{{ configFilePath }}</span>
                  }
                </div>
                <div class="editor-actions">
                  <button mat-stroked-button (click)="downloadConfig()"
                    matTooltip="Download agents.yml to save to git">
                    <mat-icon>download</mat-icon>
                    Download
                  </button>
                  <button mat-stroked-button (click)="cancelYamlEdit()"
                    matTooltip="Discard changes and close editor">
                    <mat-icon>cancel</mat-icon>
                    Cancel
                  </button>
                  <button mat-raised-button color="primary"
                    (click)="applyConfig()"
                    [disabled]="applyingYaml"
                    matTooltip="Apply configuration and reload flows">
                    @if (applyingYaml) {
                      <mat-spinner diameter="16" style="display:inline-block;margin-right:6px;"></mat-spinner>
                    }
                    @if (!applyingYaml) {
                      <mat-icon>check</mat-icon>
                    }
                    Apply
                  </button>
                </div>
              </div>
              <div class="editor-hint">
                Edit the YAML below to add, modify, or disable agent flows.
                Click <strong>Apply</strong> to reload flows immediately.
                Click <strong>Download</strong> to save the file for git.
              </div>
              <!-- Syntax-highlighted YAML editor: overlay pattern -->
              <div class="yaml-editor-wrap">
                <!-- Highlighted layer (read-only, pointer-events:none) -->
                <pre class="yaml-highlight" aria-hidden="true"
                [innerHTML]="highlightedYaml"></pre>
                <!-- Editable textarea (transparent, on top) -->
                <textarea
                  class="yaml-textarea"
                  [(ngModel)]="editedYaml"
                  (ngModelChange)="onYamlChange()"
                  (scroll)="syncScroll($event)"
                  spellcheck="false"
                  autocomplete="off"
                  autocorrect="off"
                  autocapitalize="off"
                  rows="30"
                  placeholder="Loading configuration…"
                ></textarea>
              </div>
              @if (applyError) {
                <div class="apply-error">
                  <mat-icon>error</mat-icon>
                  {{ applyError }}
                </div>
              }
            </div>
          }
    
          <!-- Loading -->
          @if (loading) {
            <div class="loading-state">
              <mat-spinner diameter="40"></mat-spinner>
              <span>Loading flows…</span>
            </div>
          }
    
          <!-- Error -->
          @if (error && !loading) {
            <div class="error-state">
              <mat-icon>error_outline</mat-icon>
              <span>{{ error }}</span>
              <button mat-stroked-button (click)="loadFlows()">Retry</button>
            </div>
          }
    
          <!-- Empty state -->
          @if (!loading && !error && flows.length === 0) {
            <div class="empty-state">
              <mat-icon>smart_toy</mat-icon>
              <h3>No agent flows configured</h3>
              <p>Create your first agent flow to start analyzing logs with LLM.</p>
              <button mat-raised-button color="primary" (click)="createNew()">
                <mat-icon>add</mat-icon>
                Create First Flow
              </button>
            </div>
          }
    
          <!-- Flow cards grid -->
          @if (!loading && !error && flows.length > 0) {
            <div class="flows-grid">
              @for (flow of filteredFlows; track flow) {
                <div class="flow-card"
                  [class.disabled]="!flow.enabled"
                  [class.selected]="selectedNames.has(flow.name)"
                  (click)="toggleSelect(flow)">
                  <!-- Selection checkbox overlay -->
                  <div class="card-select-indicator" [class.visible]="selectedNames.has(flow.name)">
                    <mat-icon>check_circle</mat-icon>
                  </div>
                  <!-- Group badge (top-right of card, behind selection indicator) -->
                  @if (flow.group) {
                    <div class="card-group-badge"
                      [style.background]="getGroupColor(flow.group) + '22'"
                      [style.border-color]="getGroupColor(flow.group) + '55'"
                      [style.color]="getGroupColor(flow.group)"
                      [matTooltip]="'Group: ' + flow.group">
                      <span class="group-badge-dot" [style.background]="getGroupColor(flow.group)"></span>
                      {{ flow.group }}
                    </div>
                  }
                  <!-- Card header -->
                  <div class="card-header">
                    <div class="card-title-row">
                      <div class="flow-status-dot" [class.active]="flow.enabled" [matTooltip]="flow.enabled ? 'Enabled' : 'Disabled'"></div>
                      <h3 class="flow-name">{{ flow.name }}</h3>
                    </div>
                    <div class="card-chips">
                      <span class="chip chip-source">{{ flow.source }}</span>
                      <span class="chip"
                        [class.chip-flow-llm]="(flow.flowType ?? 'LLM') === 'LLM'"
                        [class.chip-flow-regex]="flow.flowType === 'REGEX'"
                        [class.chip-flow-condition]="flow.flowType === 'CONDITION'"
                        [class.chip-flow-js]="flow.flowType === 'JS'"
                        [class.chip-flow-llm-log-js]="flow.flowType === 'LLM_LOG_JS'"
                        [matTooltip]="getFlowTypeTooltip(flow.flowType)">
                        <mat-icon class="chip-icon">{{ getFlowTypeIcon(flow.flowType) }}</mat-icon>
                        {{ flow.flowType ?? 'LLM' }}
                      </span>
                      @if (flow.llmModel) {
                        <span class="chip chip-model"
                          [matTooltip]="'Flow-specific LLM model: ' + flow.llmModel + '. Falls back to global active model if DOWN.'">
                          <mat-icon class="chip-icon">smart_toy</mat-icon>
                          {{ flow.llmModel }}
                        </span>
                      }
                      <span class="chip" [class.chip-enabled]="flow.enabled" [class.chip-disabled]="!flow.enabled">
                        {{ flow.enabled ? 'Enabled' : 'Disabled' }}
                      </span>
                    </div>
                  </div>
                  <!-- Description -->
                  @if (flow.description) {
                    <p class="flow-description">{{ flow.description }}</p>
                  }
                  @if (!flow.description) {
                    <p class="flow-description muted">No description</p>
                  }
                  <!-- Stats row -->
                  <div class="flow-stats">
                    @if (flow.source !== 'PROMETHEUS' || flow.logQuery || flow.promqlQuery || flow.tempoQuery || flow.opensearchQuery) {
                      <div class="stat">
                        <mat-icon>query_stats</mat-icon>
                        <span class="stat-label">Query</span>
                        @if (flow.source === 'TEMPO') {
                          <code class="stat-value query-value" [matTooltip]="flow.tempoQuery || ''">{{ (flow.tempoQuery || '') | slice:0:40 }}{{ (flow.tempoQuery || '').length > 40 ? '…' : '' }}</code>
                        }
                        @if (flow.source === 'PROMETHEUS') {
                          <code class="stat-value query-value" [matTooltip]="flow.promqlQuery || ''">{{ (flow.promqlQuery || '') | slice:0:40 }}{{ (flow.promqlQuery || '').length > 40 ? '…' : '' }}</code>
                        }
                        @if (flow.source === 'OPENSEARCH') {
                          <code class="stat-value query-value" [attr.title]="(flow.opensearchIndex ? flow.opensearchIndex + ' · ' : '') + (flow.opensearchQuery || '')">{{ flow.opensearchIndex ? flow.opensearchIndex + ' · ' : '' }}{{ (flow.opensearchQuery || '') | slice:0:40 }}{{ (flow.opensearchQuery || '').length > 40 ? '…' : '' }}</code>
                        }
                        @if (flow.source !== 'TEMPO' && flow.source !== 'PROMETHEUS' && flow.source !== 'OPENSEARCH') {
                          <code class="stat-value query-value" [matTooltip]="flow.logQuery || ''">{{ (flow.logQuery || '') | slice:0:40 }}{{ (flow.logQuery || '').length > 40 ? '…' : '' }}</code>
                        }
                      </div>
                    }
                    <div class="stat">
                      <mat-icon>schedule</mat-icon>
                      <span class="stat-label">Window</span>
                      <span class="stat-value">{{ flow.windowMinutes }}m</span>
                    </div>
                    <div class="stat">
                      <mat-icon>timer</mat-icon>
                      <span class="stat-label">Interval</span>
                      <span class="stat-value">{{ flow.intervalSeconds }}s</span>
                    </div>
                    <div class="stat">
                      <mat-icon>article</mat-icon>
                      <span class="stat-label">Max lines</span>
                      <span class="stat-value">{{ flow.maxLines }}</span>
                    </div>
                  </div>
                  <!-- Actions – stop click propagation so card-click doesn't fire -->
                  <div class="card-actions" (click)="$event.stopPropagation()">
                    <button mat-stroked-button (click)="copyFlow(flow)" matTooltip="Create a copy of this flow">
                      <mat-icon>content_copy</mat-icon>
                      Copy
                    </button>
                    <button mat-stroked-button (click)="editFlow(flow)" matTooltip="Edit this flow">
                      <mat-icon>edit</mat-icon>
                      Edit
                    </button>
                    <button mat-stroked-button color="warn" (click)="deleteFlow(flow)" matTooltip="Delete this flow">
                      <mat-icon>delete</mat-icon>
                      Delete
                    </button>
                  </div>
                </div>
              }
            </div>
          }
        </div>
    `,
  styles: [`
    .mgmt-container {
      padding: 24px;
      max-width: 1200px;
      margin: 0 auto;
      min-height: calc(100vh - 64px);
      color: #e8eaf6;
    }

    /* ── Header ── */
    .mgmt-header {
      display: flex;
      align-items: center;
      justify-content: space-between;
      margin-bottom: 12px;
      flex-wrap: wrap;
      gap: 16px;
    }

    .header-left {
      display: flex;
      align-items: center;
      gap: 16px;
    }

    .back-link {
      display: flex;
      align-items: center;
      justify-content: center;
      width: 36px;
      height: 36px;
      border-radius: 50%;
      background: rgba(167,139,250,0.12);
      color: #a78bfa;
      text-decoration: none;
      transition: background 0.2s;
    }
    .back-link:hover { background: rgba(167,139,250,0.24); }

    .header-icon {
      font-size: 32px;
      height: 32px;
      width: 32px;
      color: #c084fc;
      filter: drop-shadow(0 0 6px rgba(192,132,252,0.5));
    }

    .mgmt-header h1 {
      margin: 0;
      font-size: 24px;
      font-weight: 700;
      color: #e8eaf6;
    }

    .subtitle {
      font-size: 13px;
      color: #8892b0;
    }

    /* ── Selection toolbar ── */
    .selection-toolbar {
      display: flex;
      align-items: center;
      gap: 8px;
      background: rgba(99,102,241,0.15);
      border: 1px solid rgba(99,102,241,0.4);
      border-radius: 8px;
      padding: 4px 10px 4px 12px;
    }

    .selection-count {
      display: flex;
      align-items: center;
      gap: 6px;
      font-size: 13px;
      font-weight: 600;
      color: #a5b4fc;
      white-space: nowrap;
    }

    .selection-count mat-icon {
      font-size: 18px;
      height: 18px;
      width: 18px;
      color: #818cf8;
    }

    /* ── Selection hint bar ── */
    .selection-hint {
      display: flex;
      align-items: center;
      gap: 8px;
      padding: 8px 14px;
      margin-bottom: 16px;
      border-radius: 8px;
      font-size: 12px;
      color: #64748b;
      background: rgba(13,18,32,0.5);
      border: 1px dashed rgba(58,74,112,0.4);
    }

    .selection-hint--active {
      color: #a5b4fc;
      background: rgba(99,102,241,0.08);
      border-color: rgba(99,102,241,0.3);
    }

    .selection-hint mat-icon {
      font-size: 16px;
      height: 16px;
      width: 16px;
      flex-shrink: 0;
    }

    .selection-hint kbd {
      background: rgba(255,255,255,0.08);
      border: 1px solid rgba(255,255,255,0.15);
      border-radius: 3px;
      padding: 1px 5px;
      font-family: 'JetBrains Mono', monospace;
      font-size: 11px;
    }

    .selection-hint button {
      margin-left: auto;
      font-size: 12px;
      color: #818cf8;
    }

    .selection-hint button + button {
      margin-left: 0;
    }

    /* ── Loading / Error / Empty ── */
    .loading-state, .error-state, .empty-state {
      display: flex;
      flex-direction: column;
      align-items: center;
      justify-content: center;
      gap: 16px;
      padding: 80px 24px;
      text-align: center;
      color: #8892b0;
    }

    .error-state mat-icon { font-size: 48px; height: 48px; width: 48px; color: #ef4444; }
    .empty-state mat-icon { font-size: 64px; height: 64px; width: 64px; color: #4a5568; }
    .empty-state h3 { margin: 0; font-size: 20px; color: #e8eaf6; }
    .empty-state p { margin: 0; }

    /* ── Grid ── */
    .flows-grid {
      display: grid;
      grid-template-columns: repeat(auto-fill, minmax(360px, 1fr));
      gap: 20px;
    }

    /* ── Card ── */
    .flow-card {
      position: relative;
      background: rgba(13, 18, 32, 0.85);
      border: 1px solid rgba(58, 74, 112, 0.6);
      border-radius: 12px;
      padding: 20px;
      display: flex;
      flex-direction: column;
      gap: 14px;
      transition: border-color 0.2s, box-shadow 0.2s, background 0.2s;
      cursor: pointer;
      user-select: none;
    }

    .flow-card:hover {
      border-color: rgba(167,139,250,0.5);
      box-shadow: 0 4px 20px rgba(167,139,250,0.1);
    }

    .flow-card.selected {
      border-color: rgba(99,102,241,0.8);
      background: rgba(99,102,241,0.08);
      box-shadow: 0 0 0 2px rgba(99,102,241,0.3), 0 4px 20px rgba(99,102,241,0.15);
    }

    .flow-card.disabled {
      opacity: 0.6;
    }

    /* ── Selection indicator ── */
    .card-select-indicator {
      position: absolute;
      top: 12px;
      right: 12px;
      width: 24px;
      height: 24px;
      border-radius: 50%;
      background: rgba(99,102,241,0.9);
      display: flex;
      align-items: center;
      justify-content: center;
      opacity: 0;
      transform: scale(0.6);
      transition: opacity 0.15s, transform 0.15s;
      pointer-events: none;
    }

    .card-select-indicator.visible {
      opacity: 1;
      transform: scale(1);
    }

    .card-select-indicator mat-icon {
      font-size: 16px;
      height: 16px;
      width: 16px;
      color: #fff;
    }

    .card-header {
      display: flex;
      flex-direction: column;
      gap: 8px;
    }

    .card-title-row {
      display: flex;
      align-items: center;
      gap: 10px;
      padding-right: 28px; /* room for the selection indicator */
    }

    .flow-status-dot {
      width: 10px;
      height: 10px;
      border-radius: 50%;
      background: #ef4444;
      flex-shrink: 0;
      transition: background 0.3s, box-shadow 0.3s;
    }

    .flow-status-dot.active {
      background: #22c55e;
      box-shadow: 0 0 8px rgba(34,197,94,0.7);
    }

    .flow-name {
      margin: 0;
      font-size: 16px;
      font-weight: 700;
      color: #e2e8f0;
      font-family: 'JetBrains Mono', monospace;
    }

    .card-chips {
      display: flex;
      gap: 6px;
      flex-wrap: wrap;
    }

    .chip {
      font-size: 11px;
      font-weight: 600;
      padding: 2px 8px;
      border-radius: 12px;
      text-transform: uppercase;
      letter-spacing: 0.5px;
    }

    .chip-source {
      background: rgba(99,102,241,0.2);
      color: #818cf8;
      border: 1px solid rgba(99,102,241,0.3);
    }

    .chip-flow-llm {
      background: rgba(192,132,252,0.15);
      color: #c084fc;
      border: 1px solid rgba(192,132,252,0.3);
      display: flex;
      align-items: center;
      gap: 3px;
    }

    .chip-flow-regex {
      background: rgba(251,191,36,0.12);
      color: #fbbf24;
      border: 1px solid rgba(251,191,36,0.3);
      display: flex;
      align-items: center;
      gap: 3px;
    }

    .chip-flow-condition {
      background: rgba(52,211,153,0.12);
      color: #34d399;
      border: 1px solid rgba(52,211,153,0.3);
      display: flex;
      align-items: center;
      gap: 3px;
    }

    .chip-flow-js {
      background: rgba(232,168,58,0.12);
      color: #e8a83a;
      border: 1px solid rgba(232,168,58,0.3);
      display: flex;
      align-items: center;
      gap: 3px;
    }

    .chip-flow-llm-log-js {
      background: rgba(139,92,246,0.12);
      color: #a78bfa;
      border: 1px solid rgba(139,92,246,0.3);
      display: flex;
      align-items: center;
      gap: 3px;
    }

    .chip-model {
      background: rgba(34,211,238,0.12);
      color: #22d3ee;
      border: 1px solid rgba(34,211,238,0.3);
      display: flex;
      align-items: center;
      gap: 3px;
      max-width: 160px;
      overflow: hidden;
      text-overflow: ellipsis;
      white-space: nowrap;
    }

    .chip-icon {
      font-size: 11px !important;
      height: 11px !important;
      width: 11px !important;
    }

    .chip-enabled {
      background: rgba(34,197,94,0.15);
      color: #4ade80;
      border: 1px solid rgba(34,197,94,0.3);
    }

    .chip-disabled {
      background: rgba(239,68,68,0.12);
      color: #f87171;
      border: 1px solid rgba(239,68,68,0.25);
    }

    .flow-description {
      margin: 0;
      font-size: 13px;
      color: #94a3b8;
      line-height: 1.5;
    }

    .flow-description.muted { color: #4a5568; font-style: italic; }

    /* ── Stats ── */
    .flow-stats {
      display: grid;
      grid-template-columns: 1fr 1fr;
      gap: 8px;
    }

    .stat {
      display: flex;
      align-items: center;
      gap: 6px;
      font-size: 12px;
      color: #8892b0;
    }

    .stat mat-icon {
      font-size: 14px;
      height: 14px;
      width: 14px;
      color: #6366f1;
    }

    .stat-label { color: #64748b; }

    .stat-value {
      color: #cbd5e1;
      font-weight: 500;
    }

    .query-value {
      font-family: 'JetBrains Mono', monospace;
      font-size: 11px;
      background: rgba(99,102,241,0.1);
      padding: 1px 4px;
      border-radius: 3px;
      color: #a5b4fc;
      overflow: hidden;
      text-overflow: ellipsis;
      white-space: nowrap;
      max-width: 160px;
    }

    /* ── Card actions ── */
    .card-actions {
      display: flex;
      gap: 8px;
      margin-top: auto;
      padding-top: 4px;
      border-top: 1px solid rgba(58,74,112,0.4);
    }

    .card-actions button {
      flex: 1;
      font-size: 12px;
    }

    /* ── Import button spinner ── */
    .btn-spinner {
      display: inline-block;
      margin-right: 4px;
    }

    .header-actions {
      display: flex;
      gap: 10px;
      align-items: center;
      flex-wrap: wrap;
    }

    /* ── Group Filter Bar ── */
    .group-filter-bar {
      display: flex;
      align-items: center;
      gap: 10px;
      padding: 10px 14px;
      margin-bottom: 12px;
      border-radius: 10px;
      background: rgba(13,18,32,0.7);
      border: 1px solid rgba(58,74,112,0.5);
      flex-wrap: wrap;
    }

    .group-filter-icon {
      font-size: 18px;
      height: 18px;
      width: 18px;
      color: #6366f1;
      flex-shrink: 0;
    }

    .group-filter-label {
      font-size: 12px;
      color: #64748b;
      white-space: nowrap;
      flex-shrink: 0;
    }

    .group-chips {
      display: flex;
      gap: 6px;
      flex-wrap: wrap;
      flex: 1;
    }

    .group-chip {
      display: flex;
      align-items: center;
      gap: 5px;
      padding: 3px 10px 3px 8px;
      border-radius: 20px;
      border: 1px solid rgba(99,102,241,0.3);
      background: rgba(99,102,241,0.08);
      color: #94a3b8;
      font-size: 12px;
      font-weight: 500;
      cursor: pointer;
      transition: background 0.15s, border-color 0.15s, color 0.15s;
      white-space: nowrap;
    }

    .group-chip:hover {
      border-color: var(--chip-color, #6366f1);
      color: var(--chip-color, #a5b4fc);
      background: rgba(99,102,241,0.14);
    }

    .group-chip.active {
      border-color: var(--chip-color, #6366f1);
      color: var(--chip-color, #a5b4fc);
      background: rgba(99,102,241,0.2);
      font-weight: 600;
    }

    .group-chip-dot {
      width: 8px;
      height: 8px;
      border-radius: 50%;
      flex-shrink: 0;
    }

    .group-chip-icon {
      font-size: 13px;
      height: 13px;
      width: 13px;
    }

    .group-chip-count {
      color: #64748b;
      font-size: 11px;
    }

    .group-chip-unassigned {
      border-style: dashed;
    }

    .clear-group-filter-btn {
      flex-shrink: 0;
    }

    .group-filter-result {
      font-size: 11px;
      color: #a5b4fc;
      flex-shrink: 0;
    }

    /* ── Manage Groups Panel ── */
    .groups-panel {
      background: rgba(13,18,32,0.9);
      border: 1px solid rgba(167,139,250,0.35);
      border-radius: 12px;
      padding: 16px;
      margin-bottom: 20px;
    }

    .groups-panel-header {
      display: flex;
      align-items: center;
      justify-content: space-between;
      margin-bottom: 14px;
      flex-wrap: wrap;
      gap: 8px;
    }

    .groups-panel-title {
      display: flex;
      align-items: center;
      gap: 8px;
      font-size: 14px;
      font-weight: 600;
      color: #a78bfa;
    }

    .groups-panel-title mat-icon {
      font-size: 18px;
      height: 18px;
      width: 18px;
    }

    .groups-panel-actions {
      display: flex;
      align-items: center;
      gap: 8px;
    }

    .groups-empty {
      display: flex;
      align-items: center;
      gap: 10px;
      padding: 20px;
      color: #4a5568;
      font-size: 13px;
      justify-content: center;
    }

    .groups-list {
      display: flex;
      flex-direction: column;
      gap: 8px;
    }

    .group-item {
      background: rgba(22,30,52,0.7);
      border: 1px solid rgba(58,74,112,0.5);
      border-radius: 8px;
      padding: 10px 14px;
      display: flex;
      align-items: center;
      justify-content: space-between;
      gap: 12px;
      flex-wrap: wrap;
    }

    .group-item-info {
      display: flex;
      align-items: center;
      gap: 8px;
      flex: 1;
      min-width: 0;
    }

    .group-item-dot {
      width: 12px;
      height: 12px;
      border-radius: 50%;
      flex-shrink: 0;
    }

    .group-item-name {
      font-size: 14px;
      font-weight: 600;
      color: #e2e8f0;
      white-space: nowrap;
    }

    .group-item-desc {
      font-size: 12px;
      color: #64748b;
      overflow: hidden;
      text-overflow: ellipsis;
      white-space: nowrap;
    }

    .group-item-count {
      font-size: 11px;
      color: #4a5568;
      background: rgba(99,102,241,0.08);
      padding: 1px 6px;
      border-radius: 10px;
      white-space: nowrap;
    }

    .group-item-actions {
      display: flex;
      align-items: center;
      gap: 4px;
      flex-shrink: 0;
    }

    .delete-confirm-text {
      font-size: 12px;
      color: #fca5a5;
    }

    .group-edit-form {
      width: 100%;
    }

    /* ── Group form (shared for new + edit) ── */
    .group-form {
      background: rgba(13,18,32,0.5);
      border: 1px solid rgba(167,139,250,0.2);
      border-radius: 10px;
      padding: 14px;
      margin-bottom: 12px;
    }

    .group-form-title {
      font-size: 13px;
      font-weight: 600;
      color: #a78bfa;
      margin-bottom: 10px;
    }

    .group-form-fields {
      display: flex;
      flex-direction: column;
      gap: 8px;
    }

    .group-input {
      width: 100%;
      background: rgba(13,18,32,0.8);
      border: 1px solid rgba(58,74,112,0.6);
      border-radius: 6px;
      color: #e2e8f0;
      padding: 8px 12px;
      font-size: 13px;
      outline: none;
      box-sizing: border-box;
      transition: border-color 0.2s;
    }

    .group-input:focus {
      border-color: #a78bfa;
    }

    .group-input::placeholder {
      color: #4a5568;
    }

    .color-row {
      display: flex;
      align-items: center;
      gap: 8px;
      flex-wrap: wrap;
    }

    .color-label {
      font-size: 12px;
      color: #64748b;
      white-space: nowrap;
    }

    .color-input-small {
      width: 32px;
      height: 32px;
      border: 1px solid rgba(99,102,241,0.4);
      border-radius: 6px;
      background: none;
      cursor: pointer;
      padding: 2px;
    }

    .color-presets-row {
      display: flex;
      gap: 6px;
    }

    .preset-dot {
      width: 20px;
      height: 20px;
      border-radius: 50%;
      border: 2px solid transparent;
      cursor: pointer;
      padding: 0;
      transition: border-color 0.15s, transform 0.15s;
    }

    .preset-dot:hover { transform: scale(1.2); }
    .preset-dot.active { border-color: #fff; }

    .group-form-error {
      display: flex;
      align-items: center;
      gap: 6px;
      margin-top: 8px;
      padding: 6px 10px;
      background: rgba(239,83,80,0.1);
      border: 1px solid rgba(239,83,80,0.3);
      border-radius: 6px;
      color: #fca5a5;
      font-size: 12px;
    }

    .group-form-btns {
      display: flex;
      gap: 8px;
      justify-content: flex-end;
      margin-top: 10px;
    }

    /* ── Card group badge ── */
    .card-group-badge {
      position: absolute;
      top: 12px;
      right: 44px; /* leave room for selection indicator */
      display: flex;
      align-items: center;
      gap: 4px;
      padding: 2px 7px;
      border-radius: 10px;
      border: 1px solid;
      font-size: 10px;
      font-weight: 600;
      text-transform: uppercase;
      letter-spacing: 0.4px;
      pointer-events: none;
    }

    .group-badge-dot {
      width: 6px;
      height: 6px;
      border-radius: 50%;
      flex-shrink: 0;
    }

    /* ── YAML Config Editor ── */
    .config-editor-panel {
      background: rgba(13, 18, 32, 0.9);
      backdrop-filter: blur(8px);
      border: 1px solid rgba(58, 74, 112, 0.6);
      border-radius: 12px;
      padding: 16px;
      margin-bottom: 20px;
    }

    .editor-header {
      display: flex;
      align-items: center;
      justify-content: space-between;
      margin-bottom: 10px;
      flex-wrap: wrap;
      gap: 8px;
    }

    .editor-title {
      display: flex;
      align-items: center;
      gap: 8px;
      font-weight: 600;
      font-size: 14px;
      color: #e2e8f0;
    }

    .editor-title mat-icon { color: #a78bfa; }

    .config-file-path {
      font-size: 11px;
      color: #64748b;
      font-family: monospace;
      margin-left: 4px;
    }

    .editor-actions { display: flex; align-items: center; gap: 8px; }

    .editor-hint {
      font-size: 12px;
      color: #94a3b8;
      margin-bottom: 10px;
      padding: 8px 12px;
      background: rgba(167,139,250,0.08);
      border-radius: 6px;
      border-left: 3px solid #a78bfa;
    }

    /* ── Syntax-highlighted YAML editor (overlay pattern) ── */
    .yaml-editor-wrap {
      position: relative;
      border: 1px solid #30363d;
      border-radius: 6px;
      overflow: hidden;
      background: #0d1117;
      font-family: 'JetBrains Mono', 'Fira Code', 'Cascadia Code', 'Consolas', monospace;
      font-size: 13px;
      line-height: 1.6;
    }

    .yaml-editor-wrap:focus-within {
      border-color: #a78bfa;
      box-shadow: 0 0 0 2px rgba(167,139,250,0.2);
    }

    /* Highlighted pre layer – sits behind the textarea */
    .yaml-highlight {
      position: absolute;
      top: 0;
      left: 0;
      right: 0;
      bottom: 0;
      margin: 0;
      padding: 12px;
      overflow: auto;
      white-space: pre;
      word-wrap: normal;
      pointer-events: none;
      font-family: inherit;
      font-size: inherit;
      line-height: inherit;
      color: transparent;
      background: transparent;
      border: none;
      tab-size: 2;
    }

    /* Transparent textarea on top */
    .yaml-textarea {
      position: relative;
      display: block;
      width: 100%;
      min-height: 480px;
      box-sizing: border-box;
      padding: 12px;
      margin: 0;
      background: transparent;
      color: transparent;
      caret-color: #e6edf3;
      border: none;
      outline: none;
      resize: vertical;
      font-family: inherit;
      font-size: inherit;
      line-height: inherit;
      tab-size: 2;
      white-space: pre;
      overflow: auto;
      spellcheck: false;
    }

    /* ── YAML token colors (GitHub Dark theme inspired) ── */
    .yk-comment         { color: #8b949e; font-style: italic; }
    .yk-key             { color: #79c0ff; }
    .yk-colon           { color: #e6edf3; }
    .yk-string          { color: #a5d6ff; }
    .yk-value           { color: #e6edf3; }
    .yk-bool            { color: #ff7b72; font-weight: 600; }
    .yk-null            { color: #ff7b72; font-style: italic; }
    .yk-number          { color: #f2cc60; }
    .yk-marker          { color: #d2a8ff; font-weight: 700; }
    .yk-scalar          { color: #a5d6ff; }
    .yk-scalar-indicator { color: #d2a8ff; font-weight: 700; }
    .yk-anchor          { color: #ffa657; }

    .apply-error {
      display: flex;
      align-items: center;
      gap: 8px;
      margin-top: 10px;
      padding: 10px 14px;
      background: rgba(239,83,80,0.12);
      border: 1px solid rgba(239,83,80,0.4);
      border-radius: 6px;
      color: #fca5a5;
      font-size: 13px;
    }
  `],
})
export class AgentListComponent implements OnInit {
  @ViewChild('yamlFileInput') yamlFileInput!: ElementRef<HTMLInputElement>;

  flows: AgentFlowDto[] = [];
  loading = false;
  importing = false;
  exporting = false;
  error = '';

  /** Set of flow names currently selected for export. */
  selectedNames = new Set<string>();

  // ── Group filter state ─────────────────────────────────────────────────────
  groups: FlowGroupDto[] = [];
  /** Set of group names currently selected for filtering. null = "No Group" */
  selectedGroupFilters = new Set<string | null>();

  get filteredFlows(): AgentFlowDto[] {
    if (this.selectedGroupFilters.size === 0) return this.flows;
    return this.flows.filter(f => {
      const g = f.group ?? null;
      return this.selectedGroupFilters.has(g);
    });
  }

  toggleGroupFilter(groupName: string | null): void {
    const next = new Set(this.selectedGroupFilters);
    if (next.has(groupName)) {
      next.delete(groupName);
    } else {
      next.add(groupName);
    }
    this.selectedGroupFilters = next;
    this.cdr.markForCheck();
  }

  clearGroupFilters(): void {
    this.selectedGroupFilters = new Set();
    this.cdr.markForCheck();
  }

  isGroupFilterActive(groupName: string | null): boolean {
    return this.selectedGroupFilters.has(groupName);
  }

  getGroupColor(groupName: string | null | undefined): string {
    if (!groupName) return '#64748b';
    const g = this.groups.find(x => x.name === groupName);
    return g?.color || '#6366f1';
  }

  hasUngroupedFlows(): boolean {
    return this.flows.some(f => !f.group);
  }

  // ── Manage Groups panel state ──────────────────────────────────────────────
  showGroupsPanel = false;
  editingGroup: FlowGroupDto | null = null;
  editGroupName = '';
  editGroupDescription = '';
  editGroupColor = '#a78bfa';
  editGroupOriginalName = '';
  savingGroup = false;
  saveGroupError = '';
  deletingGroup = '';

  newGroupMode = false;
  newGroupName = '';
  newGroupDescription = '';
  newGroupColor = '#a78bfa';
  creatingGroup = false;
  createGroupError = '';

  readonly groupColorPresets = ['#a78bfa','#22d3ee','#34d399','#fbbf24','#f87171','#818cf8','#fb7185','#4ade80'];

  // ── YAML editor state ──────────────────────────────────────────────────────
  showYamlEditor = false;
  editedYaml = '';
  originalYaml = '';
  applyingYaml = false;
  applyError = '';
  configFilePath = '';
  highlightedYaml: SafeHtml = '';

  constructor(
    private readonly svc: AgentManagementService,
    private readonly router: Router,
    private readonly snackBar: MatSnackBar,
    private readonly dialog: MatDialog,
    private readonly cdr: ChangeDetectorRef,
    private readonly http: HttpClient,
    private readonly yamlHighlight: YamlHighlightService,
  ) {}

  ngOnInit(): void {
    this.loadFlows();
    this.loadGroups();
    this.loadConfig();
  }

  loadGroups(): void {
    this.svc.listGroups().subscribe({
      next: (groups) => {
        this.groups = groups ?? [];
        this.cdr.markForCheck();
      },
      error: () => {
        this.groups = [];
        this.cdr.markForCheck();
      },
    });
  }

  // ── Manage Groups panel ────────────────────────────────────────────────────

  toggleGroupsPanel(): void {
    this.showGroupsPanel = !this.showGroupsPanel;
    this.editingGroup = null;
    this.newGroupMode = false;
    this.saveGroupError = '';
    this.createGroupError = '';
    this.cdr.markForCheck();
  }

  startNewGroup(): void {
    this.newGroupMode = true;
    this.newGroupName = '';
    this.newGroupDescription = '';
    this.newGroupColor = '#a78bfa';
    this.createGroupError = '';
    this.editingGroup = null;
    this.cdr.markForCheck();
  }

  cancelNewGroup(): void {
    this.newGroupMode = false;
    this.createGroupError = '';
    this.cdr.markForCheck();
  }

  saveNewGroup(): void {
    if (!this.newGroupName?.trim()) {
      this.createGroupError = 'Group name is required';
      return;
    }
    this.creatingGroup = true;
    this.createGroupError = '';
    const dto: FlowGroupDto = {
      name: this.newGroupName.trim(),
      description: this.newGroupDescription?.trim() || undefined,
      color: this.newGroupColor?.trim() || undefined,
    };
    this.svc.createGroup(dto).subscribe({
      next: (created) => {
        this.groups = [...this.groups, created];
        this.newGroupMode = false;
        this.creatingGroup = false;
        this.snackBar.open(`Group "${created.name}" created`, 'OK', { duration: 2500 });
        this.cdr.markForCheck();
      },
      error: (err) => {
        this.createGroupError = err?.error?.message ?? err?.message ?? 'Failed to create group';
        this.creatingGroup = false;
        this.cdr.markForCheck();
      },
    });
  }

  startEditGroup(g: FlowGroupDto): void {
    this.editingGroup = g;
    this.editGroupOriginalName = g.name;
    this.editGroupName = g.name;
    this.editGroupDescription = g.description ?? '';
    this.editGroupColor = g.color ?? '#a78bfa';
    this.saveGroupError = '';
    this.newGroupMode = false;
    this.cdr.markForCheck();
  }

  cancelEditGroup(): void {
    this.editingGroup = null;
    this.saveGroupError = '';
    this.cdr.markForCheck();
  }

  saveEditGroup(): void {
    if (!this.editGroupName?.trim()) {
      this.saveGroupError = 'Group name is required';
      return;
    }
    this.savingGroup = true;
    this.saveGroupError = '';
    const dto: FlowGroupDto = {
      name: this.editGroupName.trim(),
      description: this.editGroupDescription?.trim() || undefined,
      color: this.editGroupColor?.trim() || undefined,
    };
    this.svc.updateGroup(this.editGroupOriginalName, dto).subscribe({
      next: (updated) => {
        this.groups = this.groups.map(g => g.name === this.editGroupOriginalName ? updated : g);
        // Update flows that were in the renamed group
        if (this.editGroupOriginalName !== updated.name) {
          this.flows = this.flows.map(f => f.group === this.editGroupOriginalName
            ? { ...f, group: updated.name } : f);
        }
        this.editingGroup = null;
        this.savingGroup = false;
        this.snackBar.open(`Group "${updated.name}" updated`, 'OK', { duration: 2500 });
        this.cdr.markForCheck();
      },
      error: (err) => {
        this.saveGroupError = err?.error?.message ?? err?.message ?? 'Failed to update group';
        this.savingGroup = false;
        this.cdr.markForCheck();
      },
    });
  }

  confirmDeleteGroup(g: FlowGroupDto): void {
    this.deletingGroup = g.name;
    this.cdr.markForCheck();
  }

  cancelDeleteGroup(): void {
    this.deletingGroup = '';
    this.cdr.markForCheck();
  }

  deleteGroup(g: FlowGroupDto): void {
    this.svc.deleteGroup(g.name).subscribe({
      next: () => {
        this.groups = this.groups.filter(x => x.name !== g.name);
        // Ungroup flows locally
        this.flows = this.flows.map(f => f.group === g.name ? { ...f, group: null } : f);
        // Remove from active filters (new Set for OnPush detection)
        const next = new Set(this.selectedGroupFilters);
        next.delete(g.name);
        this.selectedGroupFilters = next;
        this.deletingGroup = '';
        this.snackBar.open(`Group "${g.name}" deleted`, 'OK', { duration: 2500 });
        this.cdr.markForCheck();
      },
      error: (err) => {
        this.snackBar.open(err?.error?.message ?? err?.message ?? 'Delete failed', 'Close', { duration: 5000 });
        this.deletingGroup = '';
        this.cdr.markForCheck();
      },
    });
  }

  flowCountForGroup(groupName: string | null): number {
    if (groupName === null) return this.flows.filter(f => !f.group).length;
    return this.flows.filter(f => f.group === groupName).length;
  }

  loadFlows(): void {
    this.loading = true;
    this.error = '';
    this.svc.listFlows().subscribe({
      next: (flows) => {
        this.flows = flows;
        // Remove stale selections
        this.selectedNames = new Set([...this.selectedNames].filter(n => flows.some(f => f.name === n)));
        this.loading = false;
        this.cdr.markForCheck();
      },
      error: (err) => {
        this.error = err?.error?.message ?? err?.message ?? 'Failed to load flows';
        this.loading = false;
        this.cdr.markForCheck();
      },
    });
  }

  createNew(): void {
    this.router.navigate(['/agents/manage/new']);
  }

  editFlow(flow: AgentFlowDto): void {
    this.router.navigate(['/agents/manage', flow.name]);
  }

  copyFlow(flow: AgentFlowDto): void {
    this.router.navigate(['/agents/manage/new'], { queryParams: { copyFrom: flow.name } });
  }

  deleteFlow(flow: AgentFlowDto): void {
    const dialogRef = this.dialog.open(DeleteConfirmDialogComponent, {
      data: { name: flow.name },
      width: '420px',
    });

    dialogRef.afterClosed().subscribe((confirmed: boolean) => {
      if (!confirmed) return;
      this.svc.deleteFlow(flow.name).subscribe({
        next: () => {
          this.snackBar.open(`Flow "${flow.name}" deleted`, 'OK', { duration: 3000 });
          this.loadFlows();
        },
        error: (err) => {
          this.snackBar.open(err?.error?.message ?? err?.message ?? 'Delete failed', 'Close', { duration: 5000 });
        },
      });
    });
  }

  // ── Selection ───────────────────────────────────────────────────────────────

  toggleSelect(flow: AgentFlowDto): void {
    if (this.selectedNames.has(flow.name)) {
      this.selectedNames.delete(flow.name);
    } else {
      this.selectedNames.add(flow.name);
    }
    this.cdr.markForCheck();
  }

  selectAll(): void {
    this.selectedNames = new Set(this.flows.map(f => f.name));
    this.cdr.markForCheck();
  }

  clearSelection(): void {
    this.selectedNames.clear();
    this.cdr.markForCheck();
  }

  getFlowTypeTooltip(flowType?: string): string {
    const tooltips: Record<string, string> = {
      'REGEX':      'Regex pattern matching – no LLM call',
      'CONDITION':  'Metric threshold conditions – no LLM call',
      'JS':         'Deterministic JavaScript analysis – no LLM call',
      'LLM_LOG_JS': 'LLM log JS evaluation – SQL filter + JavaScript script',
      'JUDGING':    'Judgment analysis using verifier and judgment models on LLM log database',
    };
    return tooltips[flowType ?? ''] ?? 'AI-powered LLM analysis';
  }

  getFlowTypeIcon(flowType?: string): string {
    const icons: Record<string, string> = {
      'REGEX':      'manage_search',
      'CONDITION':  'rule',
      'JS':         'code',
      'LLM_LOG_JS': 'data_object',
    };
    return icons[flowType ?? ''] ?? 'psychology';
  }

  // ── YAML Import ────────────────────────────────────────────────────────────

  /** Open the OS file picker for .yml/.yaml files. */
  triggerImport(): void {
    // Reset the input so the same file can be re-selected after a cancel
    this.yamlFileInput.nativeElement.value = '';
    this.yamlFileInput.nativeElement.click();
  }

  /** Called when the user selects a file in the OS picker. */
  onFileSelected(event: Event): void {
    const input = event.target as HTMLInputElement;
    const file = input.files?.[0];
    if (!file) return;

    this.importing = true;
    this.cdr.markForCheck();

    this.svc.previewYamlFile(file).subscribe({
      next: (preview) => {
        this.importing = false;
        this.cdr.markForCheck();

        // Open the confirmation dialog with the preview data
        const dialogRef = this.dialog.open(ImportYamlDialogComponent, {
          data: { preview },
          width: '680px',
          maxWidth: '95vw',
          panelClass: 'dark-dialog',
        });

        dialogRef.afterClosed().subscribe((result) => {
          if (result?.success) {
            this.snackBar.open(
              `✓ Imported ${result.result?.flowCount ?? '?'} flow(s) from "${preview.filename}"`,
              'OK',
              { duration: 5000 },
            );
            this.loadFlows();
          }
        });
      },
      error: (err) => {
        this.importing = false;
        this.cdr.markForCheck();
        const msg = err?.error?.message ?? err?.message ?? 'Failed to parse YAML file';
        this.snackBar.open(`Import failed: ${msg}`, 'Close', { duration: 7000 });
      },
    });
  }

  // ── YAML Export ────────────────────────────────────────────────────────────

  /** Export only the selected flows. */
  exportSelected(): void {
    if (this.selectedNames.size === 0) return;
    this.exporting = true;
    this.cdr.markForCheck();

    this.svc.exportSelectedFlows([...this.selectedNames]).subscribe({
      next: (yaml) => {
        this.exporting = false;
        this.cdr.markForCheck();
        this.downloadYaml(yaml, `agents-selected-${this.selectedNames.size}.yml`);
        this.snackBar.open(`${this.selectedNames.size} flow(s) exported`, 'OK', { duration: 3000 });
      },
      error: (err) => {
        this.exporting = false;
        this.cdr.markForCheck();
        const msg = err?.error?.message ?? err?.message ?? 'Export failed';
        this.snackBar.open(`Export failed: ${msg}`, 'Close', { duration: 5000 });
      },
    });
  }

  /** Fetch the current agents.yml from the backend and trigger a browser download. */
  exportYaml(): void {
    this.exporting = true;
    this.cdr.markForCheck();

    this.svc.exportYaml().subscribe({
      next: (yaml) => {
        this.exporting = false;
        this.cdr.markForCheck();
        this.downloadYaml(yaml, 'agents.yml');
        this.snackBar.open('agents.yml downloaded', 'OK', { duration: 3000 });
      },
      error: (err) => {
        this.exporting = false;
        this.cdr.markForCheck();
        const msg = err?.error?.message ?? err?.message ?? 'Export failed';
        this.snackBar.open(`Export failed: ${msg}`, 'Close', { duration: 5000 });
      },
    });
  }

  private downloadYaml(yaml: string, filename: string): void {
    const blob = new Blob([yaml], { type: 'text/yaml;charset=utf-8' });
    const url = URL.createObjectURL(blob);
    const a = document.createElement('a');
    a.href = url;
    a.download = filename;
    a.click();
    URL.revokeObjectURL(url);
  }

  // ── YAML editor ────────────────────────────────────────────────────────────

  toggleYamlEditor(): void {
    this.showYamlEditor = !this.showYamlEditor;
    if (this.showYamlEditor && !this.editedYaml) {
      this.loadConfig();
    }
    this.cdr.markForCheck();
  }

  loadConfig(): void {
    this.http.get('/api/agents/config', { responseType: 'text' }).subscribe({
      next: (yaml) => {
        this.editedYaml = yaml;
        this.originalYaml = yaml;
        this.highlightedYaml = this.highlightYaml(yaml);
        this.cdr.markForCheck();
      },
      error: (err) => {
        console.warn('Failed to load agent config:', err);
        this.editedYaml = '# Failed to load configuration';
        this.highlightedYaml = this.highlightYaml(this.editedYaml);
        this.cdr.markForCheck();
      }
    });
  }

  onYamlChange(): void {
    this.highlightedYaml = this.highlightYaml(this.editedYaml);
    this.cdr.markForCheck();
  }

  syncScroll(event: Event): void {
    const textarea = event.target as HTMLTextAreaElement;
    const pre = textarea.previousElementSibling as HTMLPreElement;
    if (pre) {
      pre.scrollTop = textarea.scrollTop;
      pre.scrollLeft = textarea.scrollLeft;
    }
  }

  cancelYamlEdit(): void {
    this.editedYaml = this.originalYaml;
    this.highlightedYaml = this.highlightYaml(this.originalYaml);
    this.applyError = '';
    this.showYamlEditor = false;
    this.cdr.markForCheck();
  }

  applyConfig(): void {
    this.applyingYaml = true;
    this.applyError = '';
    this.cdr.markForCheck();

    const headers = new HttpHeaders({ 'Content-Type': 'text/plain' });
    this.http.put<any>('/api/agents/config', this.editedYaml, { headers }).subscribe({
      next: (result) => {
        this.applyingYaml = false;
        if (result.success) {
          this.originalYaml = this.editedYaml;
          this.configFilePath = result.configFile || this.configFilePath;
          this.snackBar.open(
            `✓ ${result.message} (${result.flowCount} flows)`,
            'Close',
            { duration: 4000, panelClass: 'snack-success' }
          );
          this.showYamlEditor = false;
          this.loadFlows();
        } else {
          this.applyError = result.message;
        }
        this.cdr.markForCheck();
      },
      error: (err) => {
        this.applyingYaml = false;
        this.applyError = err.error?.message || 'Failed to apply configuration';
        this.cdr.markForCheck();
      }
    });
  }

  downloadConfig(): void {
    const blob = new Blob([this.editedYaml], { type: 'text/yaml;charset=utf-8' });
    const url = URL.createObjectURL(blob);
    const a = document.createElement('a');
    a.href = url;
    a.download = 'agents.yml';
    a.click();
    URL.revokeObjectURL(url);
  }

  /**
   * Delegate to the shared YamlHighlightService.
   */
  private highlightYaml(yaml: string): SafeHtml {
    return this.yamlHighlight.highlight(yaml);
  }
}
