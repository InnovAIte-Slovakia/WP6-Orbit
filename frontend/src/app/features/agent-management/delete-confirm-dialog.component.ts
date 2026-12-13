import { Component, Inject } from '@angular/core';

import { MatDialogModule, MatDialogRef, MAT_DIALOG_DATA } from '@angular/material/dialog';
import { MatButtonModule } from '@angular/material/button';
import { MatIconModule } from '@angular/material/icon';

export interface DeleteConfirmData {
  name: string;
}

@Component({
  selector: 'app-delete-confirm-dialog',
  standalone: true,
  imports: [MatDialogModule, MatButtonModule, MatIconModule],
  template: `
    <div class="delete-dialog">
      <div class="dialog-icon">
        <mat-icon>warning</mat-icon>
      </div>
      <h2 mat-dialog-title>Delete Flow</h2>
      <mat-dialog-content>
        <p>Are you sure you want to delete the flow <strong>"{{ data.name }}"</strong>?</p>
        <p class="warning-text">This action cannot be undone. The flow configuration will be permanently removed.</p>
      </mat-dialog-content>
      <mat-dialog-actions align="end">
        <button mat-stroked-button [mat-dialog-close]="false">Cancel</button>
        <button mat-raised-button color="warn" [mat-dialog-close]="true">
          <mat-icon>delete</mat-icon>
          Delete
        </button>
      </mat-dialog-actions>
    </div>
  `,
  styles: [`
    .delete-dialog {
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

    mat-dialog-content strong {
      color: #e2e8f0;
      font-family: 'JetBrains Mono', monospace;
    }

    .warning-text {
      font-size: 12px;
      color: #64748b;
      margin-top: 8px;
    }

    mat-dialog-actions {
      padding: 16px 0 0;
      gap: 8px;
    }
  `],
})
export class DeleteConfirmDialogComponent {
  constructor(
    public dialogRef: MatDialogRef<DeleteConfirmDialogComponent>,
    @Inject(MAT_DIALOG_DATA) public data: DeleteConfirmData,
  ) {}
}
