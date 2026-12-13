import { Component, Inject } from '@angular/core';

import { MatDialogModule, MatDialogRef, MAT_DIALOG_DATA } from '@angular/material/dialog';
import { MatButtonModule } from '@angular/material/button';
import { MatIconModule } from '@angular/material/icon';

export interface ConfirmClearData {
  title: string;
  body: string;
}

@Component({
  selector: 'app-confirm-clear-dialog',
  standalone: true,
  imports: [MatDialogModule, MatButtonModule, MatIconModule],
  template: `
    <div class="confirm-clear-dialog">
      <div class="dialog-icon">
        <mat-icon>warning</mat-icon>
      </div>
      <h2 mat-dialog-title>{{ data.title }}</h2>
      <mat-dialog-content>
        <p>{{ data.body }}</p>
      </mat-dialog-content>
      <mat-dialog-actions align="end">
        <button mat-stroked-button [mat-dialog-close]="false">Cancel</button>
        <button mat-raised-button color="warn" [mat-dialog-close]="true">
          <mat-icon>clear_all</mat-icon>
          Clear
        </button>
      </mat-dialog-actions>
    </div>
  `,
  styles: [`
    .confirm-clear-dialog {
      padding: 8px;
      background: #0d1117;
      color: #e8eaf6;
    }

    .dialog-icon {
      display: flex;
      justify-content: center;
      margin-bottom: 8px;
    }

    .dialog-icon mat-icon {
      font-size: 48px;
      height: 48px;
      width: 48px;
      color: #f59e0b;
    }

    h2 {
      text-align: center;
      margin: 0 0 8px;
      color: #e8eaf6;
    }

    mat-dialog-content {
      color: #94a3b8;
      text-align: center;
    }

    mat-dialog-actions {
      padding: 16px 0 0;
      gap: 8px;
    }
  `],
})
export class ConfirmClearDialogComponent {
  constructor(
    public dialogRef: MatDialogRef<ConfirmClearDialogComponent>,
    @Inject(MAT_DIALOG_DATA) public data: ConfirmClearData,
  ) {}
}
