import {
  Component,
  Inject,
  ChangeDetectionStrategy,
  ChangeDetectorRef,
  ViewEncapsulation,
} from '@angular/core';

import { MAT_DIALOG_DATA, MatDialogRef, MatDialogModule } from '@angular/material/dialog';
import { MatButtonModule } from '@angular/material/button';
import { MatIconModule } from '@angular/material/icon';
import { MatProgressSpinnerModule } from '@angular/material/progress-spinner';
import { MatChipsModule } from '@angular/material/chips';
import { MatTooltipModule } from '@angular/material/tooltip';
import { AgentManagementService, ImportPreviewResult } from '../../services/agent-management.service';

export type ImportMode = 'REWRITE' | 'DUPLICATE' | 'CLEAR_FIRST';

export interface ImportYamlDialogData {
  /** Pre-loaded preview result (from the file picker step). */
  preview: ImportPreviewResult;
}

@Component({
  selector: 'app-import-yaml-dialog',
  standalone: true,
  changeDetection: ChangeDetectionStrategy.OnPush,
  encapsulation: ViewEncapsulation.None,
  imports: [
    MatDialogModule,
    MatButtonModule,
    MatIconModule,
    MatProgressSpinnerModule,
    MatChipsModule,
    MatTooltipModule
],
  template: `
    <div class="import-dialog">
      <!-- Title -->
      <div class="dialog-header">
        <mat-icon class="header-icon">upload_file</mat-icon>
        <div>
          <h2 mat-dialog-title>Import YAML Configuration</h2>
          <p class="subtitle">Review the flows that will be imported from <strong>{{ data.preview.filename }}</strong></p>
        </div>
      </div>
    
      <mat-dialog-content>
    
        <!-- ── Import mode ── -->
        <div class="mode-section">
          <h3 class="section-title">
            <mat-icon>tune</mat-icon>
            Import mode
          </h3>
    
          <div class="mode-cards">
            <!-- REWRITE -->
            <div class="mode-card" [class.active]="importMode === 'REWRITE'" (click)="importMode = 'REWRITE'">
              <div class="mode-radio">
                <div class="radio-dot" [class.checked]="importMode === 'REWRITE'"></div>
              </div>
              <div class="mode-body">
                <div class="mode-label">
                  <mat-icon>sync</mat-icon>
                  Rewrite existing
                </div>
                <p class="mode-desc">
                  Flows with the same name are <strong>replaced</strong> by the imported version.
                  New flows are added. Flows not in the file are kept.
                </p>
              </div>
            </div>
    
            <!-- DUPLICATE -->
            <div class="mode-card" [class.active]="importMode === 'DUPLICATE'" (click)="importMode = 'DUPLICATE'">
              <div class="mode-radio">
                <div class="radio-dot" [class.checked]="importMode === 'DUPLICATE'"></div>
              </div>
              <div class="mode-body">
                <div class="mode-label">
                  <mat-icon>content_copy</mat-icon>
                  Duplicate if exists
                </div>
                <p class="mode-desc">
                  All existing flows are kept. Imported flows that clash get a unique suffix
                  (<code>-1</code>, <code>-2</code>, …). Nothing is overwritten.
                </p>
              </div>
            </div>
    
            <!-- CLEAR_FIRST -->
            <div class="mode-card mode-card--danger" [class.active]="importMode === 'CLEAR_FIRST'" (click)="importMode = 'CLEAR_FIRST'">
              <div class="mode-radio">
                <div class="radio-dot" [class.checked]="importMode === 'CLEAR_FIRST'"></div>
              </div>
              <div class="mode-body">
                <div class="mode-label">
                  <mat-icon>delete_sweep</mat-icon>
                  Clear before import
                </div>
                <p class="mode-desc">
                  <strong>All existing flows are removed</strong> first, then the imported flows
                  are applied. This is a full replacement.
                </p>
              </div>
            </div>
          </div>
        </div>
    
        <!-- Warning banner for CLEAR_FIRST -->
        @if (importMode === 'CLEAR_FIRST') {
          <div class="warning-banner">
            <mat-icon>warning_amber</mat-icon>
            <span>
              <strong>Destructive action:</strong> All {{ existingFlowCount }} existing flow(s) will be
              <strong>permanently removed</strong> and replaced with the
              <strong>{{ data.preview.flowCount }}</strong>
              {{ data.preview.flowCount === 1 ? 'flow' : 'flows' }} from the imported file.
            </span>
          </div>
        }
    
        <!-- Info banner for REWRITE -->
        @if (importMode === 'REWRITE') {
          <div class="info-banner">
            <mat-icon>info_outline</mat-icon>
            <span>
              Flows with matching names will be overwritten.
              <strong>{{ data.preview.flowCount }}</strong>
              {{ data.preview.flowCount === 1 ? 'flow' : 'flows' }} will be merged into the current configuration.
            </span>
          </div>
        }
    
        <!-- Info banner for DUPLICATE -->
        @if (importMode === 'DUPLICATE') {
          <div class="info-banner info-banner--green">
            <mat-icon>check_circle_outline</mat-icon>
            <span>
              Safe mode: no existing flows will be modified.
              Conflicting names will be renamed automatically.
            </span>
          </div>
        }
    
        <!-- Flow list -->
        <div class="flows-section">
          <h3 class="section-title">
            <mat-icon>smart_toy</mat-icon>
            Flows to be imported ({{ data.preview.flowCount }})
          </h3>
    
          <div class="flow-list">
            @for (flow of data.preview.flows; track flow) {
              <div class="flow-item" [class.disabled]="!flow.enabled">
                <div class="flow-item-header">
                  <div class="status-dot" [class.active]="flow.enabled"></div>
                  <span class="flow-name">{{ flow.name }}</span>
                  <span class="chip chip-source">{{ flow.source }}</span>
                  <span class="chip" [class.chip-enabled]="flow.enabled" [class.chip-disabled]="!flow.enabled">
                    {{ flow.enabled ? 'Enabled' : 'Disabled' }}
                  </span>
                </div>
                @if (flow.description) {
                  <p class="flow-desc">{{ flow.description }}</p>
                }
                <div class="flow-meta">
                  <span><mat-icon>schedule</mat-icon> {{ flow.windowMinutes }}m window</span>
                  <span><mat-icon>timer</mat-icon> every {{ flow.intervalSeconds }}s</span>
                  <span><mat-icon>article</mat-icon> max {{ flow.maxLines }} lines</span>
                </div>
              </div>
            }
    
            @if (data.preview.flows.length === 0) {
              <div class="empty-flows">
                <mat-icon>info_outline</mat-icon>
                <span>The file contains no flows. Applying it will clear all current flows.</span>
              </div>
            }
          </div>
        </div>
    
        <!-- YAML preview (collapsible) -->
        <div class="yaml-section">
          <button class="yaml-toggle" (click)="showYaml = !showYaml">
            <mat-icon>{{ showYaml ? 'expand_less' : 'expand_more' }}</mat-icon>
            {{ showYaml ? 'Hide' : 'Show' }} raw YAML
          </button>
          @if (showYaml) {
            <pre class="yaml-preview">{{ data.preview.yaml }}</pre>
          }
        </div>
    
        <!-- Applying state -->
        @if (applying) {
          <div class="applying-state">
            <mat-spinner diameter="24"></mat-spinner>
            <span>Applying configuration…</span>
          </div>
        }
    
        <!-- Error state -->
        @if (errorMsg) {
          <div class="error-banner">
            <mat-icon>error_outline</mat-icon>
            <span>{{ errorMsg }}</span>
          </div>
        }
      </mat-dialog-content>
    
      <mat-dialog-actions align="end">
        <button mat-stroked-button [mat-dialog-close]="false" [disabled]="applying">
          Cancel
        </button>
        <button mat-raised-button
          [color]="importMode === 'CLEAR_FIRST' ? 'warn' : 'primary'"
          (click)="applyImport()"
          [disabled]="applying">
          <mat-icon>{{ importMode === 'CLEAR_FIRST' ? 'delete_sweep' : importMode === 'DUPLICATE' ? 'content_copy' : 'sync' }}</mat-icon>
          {{ importMode === 'CLEAR_FIRST' ? 'Clear & Import' : importMode === 'DUPLICATE' ? 'Import as Copies' : 'Apply Import' }}
        </button>
      </mat-dialog-actions>
    </div>
    `,
  styles: [`
    .import-dialog {
      color: #e8eaf6;
      min-width: 560px;
      max-width: 720px;
    }

    .dialog-header {
      display: flex;
      align-items: flex-start;
      gap: 14px;
      padding: 20px 24px 0;
    }

    .header-icon {
      font-size: 36px;
      height: 36px;
      width: 36px;
      color: #c084fc;
      filter: drop-shadow(0 0 6px rgba(192,132,252,0.5));
      flex-shrink: 0;
      margin-top: 2px;
    }

    h2[mat-dialog-title] {
      margin: 0 0 4px;
      font-size: 20px;
      font-weight: 700;
      color: #e8eaf6;
    }

    .subtitle {
      margin: 0;
      font-size: 13px;
      color: #8892b0;
    }

    mat-dialog-content {
      padding: 16px 24px !important;
      max-height: 65vh;
      overflow-y: auto;
    }

    /* ── Section title ── */
    .section-title {
      display: flex;
      align-items: center;
      gap: 8px;
      margin: 0 0 12px;
      font-size: 14px;
      font-weight: 600;
      color: #a78bfa;
    }

    .section-title mat-icon {
      font-size: 18px;
      height: 18px;
      width: 18px;
    }

    /* ── Mode section ── */
    .mode-section {
      margin-bottom: 16px;
    }

    .mode-cards {
      display: flex;
      flex-direction: column;
      gap: 8px;
    }

    .mode-card {
      display: flex;
      align-items: flex-start;
      gap: 12px;
      padding: 12px 14px;
      border-radius: 8px;
      border: 1px solid rgba(58,74,112,0.5);
      background: rgba(13,18,32,0.6);
      cursor: pointer;
      transition: border-color 0.15s, background 0.15s;
    }

    .mode-card:hover {
      border-color: rgba(99,102,241,0.5);
      background: rgba(99,102,241,0.06);
    }

    .mode-card.active {
      border-color: rgba(99,102,241,0.8);
      background: rgba(99,102,241,0.12);
    }

    .mode-card--danger:hover {
      border-color: rgba(239,68,68,0.5);
      background: rgba(239,68,68,0.06);
    }

    .mode-card--danger.active {
      border-color: rgba(239,68,68,0.7);
      background: rgba(239,68,68,0.1);
    }

    .mode-radio {
      padding-top: 2px;
      flex-shrink: 0;
    }

    .radio-dot {
      width: 16px;
      height: 16px;
      border-radius: 50%;
      border: 2px solid rgba(99,102,241,0.5);
      background: transparent;
      transition: border-color 0.15s, background 0.15s;
      position: relative;
    }

    .radio-dot.checked {
      border-color: #818cf8;
      background: #818cf8;
      box-shadow: inset 0 0 0 3px rgba(13,18,32,0.9);
    }

    .mode-card--danger .radio-dot {
      border-color: rgba(239,68,68,0.5);
    }

    .mode-card--danger .radio-dot.checked {
      border-color: #f87171;
      background: #f87171;
    }

    .mode-body {
      flex: 1;
    }

    .mode-label {
      display: flex;
      align-items: center;
      gap: 6px;
      font-size: 13px;
      font-weight: 600;
      color: #e2e8f0;
      margin-bottom: 4px;
    }

    .mode-label mat-icon {
      font-size: 16px;
      height: 16px;
      width: 16px;
      color: #818cf8;
    }

    .mode-card--danger .mode-label mat-icon {
      color: #f87171;
    }

    .mode-desc {
      margin: 0;
      font-size: 12px;
      color: #64748b;
      line-height: 1.5;
    }

    .mode-desc code {
      font-family: 'JetBrains Mono', monospace;
      background: rgba(99,102,241,0.12);
      padding: 0 3px;
      border-radius: 3px;
      color: #a5b4fc;
    }

    /* ── Warning / Info banners ── */
    .warning-banner, .info-banner {
      display: flex;
      align-items: flex-start;
      gap: 10px;
      border-radius: 8px;
      padding: 12px 14px;
      font-size: 13px;
      margin-bottom: 16px;
    }

    .warning-banner {
      background: rgba(234,179,8,0.1);
      border: 1px solid rgba(234,179,8,0.3);
      color: #fde68a;
    }

    .warning-banner mat-icon {
      color: #fbbf24;
      font-size: 20px;
      height: 20px;
      width: 20px;
      flex-shrink: 0;
      margin-top: 1px;
    }

    .info-banner {
      background: rgba(99,102,241,0.08);
      border: 1px solid rgba(99,102,241,0.25);
      color: #a5b4fc;
    }

    .info-banner--green {
      background: rgba(34,197,94,0.08);
      border-color: rgba(34,197,94,0.25);
      color: #86efac;
    }

    .info-banner mat-icon {
      color: #818cf8;
      font-size: 18px;
      height: 18px;
      width: 18px;
      flex-shrink: 0;
      margin-top: 1px;
    }

    .info-banner--green mat-icon {
      color: #4ade80;
    }

    /* ── Flow list ── */
    .flows-section { margin-bottom: 8px; }

    .flow-list {
      display: flex;
      flex-direction: column;
      gap: 8px;
      margin-bottom: 16px;
    }

    .flow-item {
      background: rgba(13,18,32,0.85);
      border: 1px solid rgba(58,74,112,0.6);
      border-radius: 8px;
      padding: 12px 14px;
      display: flex;
      flex-direction: column;
      gap: 6px;
    }

    .flow-item.disabled { opacity: 0.6; }

    .flow-item-header {
      display: flex;
      align-items: center;
      gap: 8px;
      flex-wrap: wrap;
    }

    .status-dot {
      width: 8px;
      height: 8px;
      border-radius: 50%;
      background: #ef4444;
      flex-shrink: 0;
    }

    .status-dot.active {
      background: #22c55e;
      box-shadow: 0 0 6px rgba(34,197,94,0.7);
    }

    .flow-name {
      font-family: 'JetBrains Mono', monospace;
      font-size: 14px;
      font-weight: 700;
      color: #e2e8f0;
      flex: 1;
    }

    .chip {
      font-size: 10px;
      font-weight: 600;
      padding: 2px 7px;
      border-radius: 10px;
      text-transform: uppercase;
      letter-spacing: 0.5px;
    }

    .chip-source {
      background: rgba(99,102,241,0.2);
      color: #818cf8;
      border: 1px solid rgba(99,102,241,0.3);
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

    .flow-desc {
      margin: 0;
      font-size: 12px;
      color: #94a3b8;
    }

    .flow-meta {
      display: flex;
      gap: 14px;
      font-size: 11px;
      color: #64748b;
    }

    .flow-meta span {
      display: flex;
      align-items: center;
      gap: 3px;
    }

    .flow-meta mat-icon {
      font-size: 13px;
      height: 13px;
      width: 13px;
      color: #6366f1;
    }

    .empty-flows {
      display: flex;
      align-items: center;
      gap: 8px;
      padding: 16px;
      color: #8892b0;
      font-size: 13px;
      background: rgba(13,18,32,0.5);
      border-radius: 8px;
      border: 1px dashed rgba(58,74,112,0.5);
    }

    /* ── YAML preview ── */
    .yaml-section { margin-top: 4px; }

    .yaml-toggle {
      display: flex;
      align-items: center;
      gap: 4px;
      background: none;
      border: none;
      color: #6366f1;
      font-size: 12px;
      cursor: pointer;
      padding: 4px 0;
      transition: color 0.2s;
    }

    .yaml-toggle:hover { color: #a78bfa; }

    .yaml-toggle mat-icon {
      font-size: 16px;
      height: 16px;
      width: 16px;
    }

    .yaml-preview {
      margin: 8px 0 0;
      padding: 12px;
      background: rgba(0,0,0,0.4);
      border: 1px solid rgba(58,74,112,0.5);
      border-radius: 6px;
      font-family: 'JetBrains Mono', monospace;
      font-size: 11px;
      color: #94a3b8;
      white-space: pre-wrap;
      word-break: break-all;
      max-height: 200px;
      overflow-y: auto;
    }

    /* ── Applying / Error ── */
    .applying-state {
      display: flex;
      align-items: center;
      gap: 10px;
      padding: 10px 0;
      color: #a78bfa;
      font-size: 13px;
    }

    .error-banner {
      display: flex;
      align-items: flex-start;
      gap: 8px;
      background: rgba(239,68,68,0.1);
      border: 1px solid rgba(239,68,68,0.3);
      border-radius: 8px;
      padding: 10px 12px;
      font-size: 13px;
      color: #fca5a5;
      margin-top: 10px;
    }

    .error-banner mat-icon {
      color: #ef4444;
      font-size: 18px;
      height: 18px;
      width: 18px;
      flex-shrink: 0;
    }

    mat-dialog-actions {
      padding: 12px 24px 20px !important;
      gap: 10px;
    }
  `],
})
export class ImportYamlDialogComponent {
  showYaml = false;
  applying = false;
  errorMsg = '';

  /** Selected import mode. */
  importMode: ImportMode = 'REWRITE';

  /** Number of flows currently in the system (used for the CLEAR_FIRST warning). */
  existingFlowCount = 0;

  constructor(
    @Inject(MAT_DIALOG_DATA) public data: ImportYamlDialogData,
    private readonly dialogRef: MatDialogRef<ImportYamlDialogComponent>,
    private readonly svc: AgentManagementService,
    private readonly cdr: ChangeDetectorRef,
  ) {
    // Load the current flow count for the warning banner
    this.svc.listFlows().subscribe({
      next: (flows) => {
        this.existingFlowCount = flows.length;
        this.cdr.markForCheck();
      },
    });
  }

  applyImport(): void {
    this.applying = true;
    this.errorMsg = '';
    this.cdr.markForCheck();

    this.svc.applyYamlStringWithMode(this.data.preview.yaml, this.importMode).subscribe({
      next: (result) => {
        this.applying = false;
        this.cdr.markForCheck();
        this.dialogRef.close({ success: true, result });
      },
      error: (err) => {
        this.applying = false;
        this.errorMsg = err?.error?.message ?? err?.message ?? 'Failed to apply configuration';
        this.cdr.markForCheck();
      },
    });
  }
}
