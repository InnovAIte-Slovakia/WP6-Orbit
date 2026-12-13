import { Component, Inject } from '@angular/core';
import { MatDialogModule, MAT_DIALOG_DATA } from '@angular/material/dialog';
import { MatButtonModule } from '@angular/material/button';
import { MatIconModule } from '@angular/material/icon';

export interface TokenConfirmData {
  title: string;
  message: string;
  detail: string;
  confirmLabel: string;
  icon: string;
  destructive: boolean;
}

/** Confirmation for rotate and delete. Closes with true when confirmed. */
@Component({
  selector: 'app-token-confirm-dialog',
  standalone: true,
  imports: [MatDialogModule, MatButtonModule, MatIconModule],
  template: `
    <div class="confirm">
      <div class="dialog-icon" [class.danger]="data.destructive"><mat-icon>warning</mat-icon></div>
      <h2 mat-dialog-title>{{ data.title }}</h2>
      <mat-dialog-content>
        <p>{{ data.message }}</p>
        <p class="detail">{{ data.detail }}</p>
      </mat-dialog-content>
      <mat-dialog-actions align="end">
        <button mat-stroked-button [mat-dialog-close]="false">Cancel</button>
        <button mat-raised-button [color]="data.destructive ? 'warn' : 'primary'" [mat-dialog-close]="true"
                data-testid="confirm">
          <mat-icon>{{ data.icon }}</mat-icon>
          {{ data.confirmLabel }}
        </button>
      </mat-dialog-actions>
    </div>
  `,
  styles: [`
    .confirm { padding: 8px; background: #0d1117; color: #e8eaf6; }
    .dialog-icon { display: flex; justify-content: center; margin-bottom: 8px; }
    .dialog-icon mat-icon { font-size: 48px; height: 48px; width: 48px; color: #f59e0b; }
    .dialog-icon.danger mat-icon { color: #ef4444; }
    h2 { text-align: center; margin: 0 0 8px; color: #e8eaf6; }
    mat-dialog-content { color: #cbd5e1; text-align: center; }
    .detail { font-size: 12px; color: #64748b; margin-top: 8px; }
    mat-dialog-actions { padding: 16px 0 0; gap: 8px; }
  `],
})
export class TokenConfirmDialogComponent {
  constructor(@Inject(MAT_DIALOG_DATA) public data: TokenConfirmData) {}
}
