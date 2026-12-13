import { Component, Inject, ChangeDetectionStrategy, ChangeDetectorRef } from '@angular/core';

import { MatDialogModule, MatDialogRef, MAT_DIALOG_DATA } from '@angular/material/dialog';
import { MatButtonModule } from '@angular/material/button';
import { MatIconModule } from '@angular/material/icon';

export interface TokenRevealData {
  name: string;
  value: string;
  rotated: boolean;
}

/**
 * Shows a freshly issued token exactly once. It cannot be dismissed by clicking outside or
 * pressing Escape, so the user cannot lose the value by accident.
 */
@Component({
  selector: 'app-token-reveal-dialog',
  standalone: true,
  changeDetection: ChangeDetectionStrategy.OnPush,
  imports: [MatDialogModule, MatButtonModule, MatIconModule],
  template: `
    <div class="reveal">
      <h2 mat-dialog-title>
        <mat-icon class="ok">check_circle</mat-icon>
        {{ data.rotated ? 'Token rotated' : 'Token created' }}
      </h2>
      <mat-dialog-content>
        <div class="warning">
          <mat-icon>warning</mat-icon>
          <span>Copy <strong>{{ data.name }}</strong> now. For your security it will <strong>not be shown again</strong>.
            @if (data.rotated) { The previous value no longer works. }
          </span>
        </div>

        <div class="token-box">
          <code class="token" data-testid="token-value">{{ data.value }}</code>
          <button mat-flat-button color="primary" type="button" class="copy-btn" (click)="copy(data.value, 'token')"
                  title="Copy token to clipboard">
            <mat-icon>{{ copied === 'token' ? 'check' : 'content_copy' }}</mat-icon>
            {{ copied === 'token' ? 'Copied' : 'Copy' }}
          </button>
        </div>

        <div class="usage-label">Usage example</div>
        <div class="token-box">
          <code class="usage">{{ curl }}</code>
          <button mat-stroked-button type="button" class="copy-btn" (click)="copy(curl, 'curl')"
                  title="Copy the curl command">
            <mat-icon>{{ copied === 'curl' ? 'check' : 'content_copy' }}</mat-icon>
          </button>
        </div>
      </mat-dialog-content>
      <mat-dialog-actions align="end">
        <button mat-raised-button color="primary" type="button" [mat-dialog-close]="true">I have copied the token</button>
      </mat-dialog-actions>
    </div>
  `,
  styles: [`
    .reveal { background: #0d1117; color: #e8eaf6; padding: 8px; max-width: 640px; }
    h2 { display: flex; align-items: center; gap: 8px; color: #e8eaf6; }
    .ok { color: #22c55e; }
    .warning { display: flex; gap: 10px; align-items: flex-start; padding: 10px 12px; margin-bottom: 16px;
      background: rgba(245, 158, 11, 0.12); border: 1px solid rgba(245, 158, 11, 0.4); border-radius: 6px;
      color: #fbbf24; font-size: 13px; }
    .warning mat-icon { flex-shrink: 0; }
    .token-box { display: flex; gap: 8px; align-items: stretch; margin-bottom: 14px; }
    code { flex: 1; min-width: 0; padding: 10px 12px; background: #161b22; border: 1px solid #30363d;
      border-radius: 6px; font-family: 'JetBrains Mono', monospace; font-size: 12px; color: #e2e8f0;
      word-break: break-all; user-select: all; }
    .usage { color: #94a3b8; white-space: pre-wrap; }
    .usage-label { font-size: 12px; color: #64748b; margin-bottom: 6px; }
    .copy-btn { flex-shrink: 0; }
    mat-dialog-actions { padding: 12px 0 0; }
  `],
})
export class TokenRevealDialogComponent {
  copied: 'token' | 'curl' | null = null;

  constructor(
    public dialogRef: MatDialogRef<TokenRevealDialogComponent>,
    @Inject(MAT_DIALOG_DATA) public data: TokenRevealData,
    private readonly cdr: ChangeDetectorRef,
  ) {
    // Force an explicit choice: no backdrop click and no Escape.
    dialogRef.disableClose = true;
  }

  get curl(): string {
    return `curl -H "Authorization: Bearer ${this.data.value}" ${window.location.origin}/api/agents/manage/flows`;
  }

  async copy(text: string, what: 'token' | 'curl'): Promise<void> {
    try {
      await navigator.clipboard.writeText(text);
      this.copied = what;
    } catch {
      this.copied = null; // Clipboard API unavailable (insecure context): the text is selectable.
    }
    this.cdr.markForCheck();
  }
}
