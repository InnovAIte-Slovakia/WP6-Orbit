import { Component, Inject, ChangeDetectionStrategy } from '@angular/core';
import { DatePipe } from '@angular/common';
import { FormsModule } from '@angular/forms';
import { MatDialogModule, MatDialogRef, MAT_DIALOG_DATA } from '@angular/material/dialog';
import { MatButtonModule } from '@angular/material/button';
import { MatIconModule } from '@angular/material/icon';
import {
  AccessToken,
  AccessTokenOptions,
  NEVER_EXPIRES_LABEL,
  PRESET_DAYS,
  RotateAccessTokenRequest,
  lifetimePayload,
} from '../../services/access-token.service';

export interface RotateTokenDialogData {
  token: AccessToken;
  options: AccessTokenOptions;
}

/** Closes with the rotate payload ({} = keep the current lifetime), or null when cancelled. */
export type RotateTokenDialogResult = RotateAccessTokenRequest | null;

type LifetimeMode = 'keep' | 'days' | 'never';

/** Rotate confirmation with an optional lifetime override. */
@Component({
  selector: 'app-rotate-token-dialog',
  standalone: true,
  changeDetection: ChangeDetectionStrategy.OnPush,
  imports: [FormsModule, DatePipe, MatDialogModule, MatButtonModule, MatIconModule],
  template: `
    <div class="rotate">
      <h2 mat-dialog-title>Rotate token</h2>
      <mat-dialog-content>
        <p>Issue a new secret for "{{ data.token.name }}"?</p>
        <p class="hint">The current secret stops working immediately. Update everything that uses it.</p>

        <div class="field-label">Lifetime</div>
        <label class="choice">
          <input type="radio" name="lifetime" value="keep" [ngModel]="mode" (ngModelChange)="mode = $event"
                 data-testid="mode-keep" />
          <span>
            <strong>Keep current lifetime</strong>
            <span class="desc">
              @if (data.token.expiresAt) { Expires on {{ data.token.expiresAt | date: 'mediumDate' }}. }
              @else { {{ neverLabel }}. }
            </span>
          </span>
        </label>
        <label class="choice">
          <input type="radio" name="lifetime" value="days" [ngModel]="mode" (ngModelChange)="mode = $event"
                 data-testid="mode-days" />
          <span>
            <strong>Set a new lifetime</strong>
            <select class="text-input" [ngModel]="days" (ngModelChange)="days = +$event"
                    [disabled]="mode !== 'days'" data-testid="days-input">
              @for (d of presets; track d) { <option [value]="d">{{ d }} days</option> }
            </select>
          </span>
        </label>
        <label class="choice" [class.disabled]="!data.options.unlimitedLifetimeAllowed">
          <input type="radio" name="lifetime" value="never" [ngModel]="mode" (ngModelChange)="mode = $event"
                 [disabled]="!data.options.unlimitedLifetimeAllowed" data-testid="mode-never" />
          <span>
            <strong>{{ neverLabel }}</strong>
            @if (!data.options.unlimitedLifetimeAllowed) {
              <span class="desc" data-testid="never-hint">
                Not available: this server does not allow tokens without an expiry date.</span>
            }
          </span>
        </label>
      </mat-dialog-content>
      <mat-dialog-actions align="end">
        <button mat-stroked-button type="button" [mat-dialog-close]="null">Cancel</button>
        <button mat-raised-button color="primary" type="button" (click)="confirm()" data-testid="confirm">
          <mat-icon>autorenew</mat-icon> Rotate
        </button>
      </mat-dialog-actions>
    </div>
  `,
  styles: [`
    .rotate { background: #0d1117; color: #e8eaf6; padding: 8px; min-width: 420px; }
    h2 { color: #e8eaf6; }
    .hint { font-size: 12px; color: #64748b; }
    .field-label { margin: 14px 0 6px; font-size: 13px; font-weight: 600; color: #cbd5e1; }
    .choice { display: flex; gap: 10px; align-items: flex-start; padding: 8px 0; cursor: pointer; font-size: 13px; }
    .choice.disabled { opacity: 0.5; cursor: not-allowed; }
    .desc { display: block; color: #64748b; font-size: 12px; margin-top: 2px; }
    .text-input { display: block; margin-top: 6px; padding: 6px 8px; background: #161b22; color: #e8eaf6;
      border: 1px solid #30363d; border-radius: 6px; font-size: 13px; }
    mat-dialog-actions { padding: 12px 0 0; gap: 8px; }
  `],
})
export class RotateTokenDialogComponent {
  readonly presets: number[];
  readonly neverLabel = NEVER_EXPIRES_LABEL;
  mode: LifetimeMode = 'keep';
  days: number;

  constructor(
    private readonly dialogRef: MatDialogRef<RotateTokenDialogComponent, RotateTokenDialogResult>,
    @Inject(MAT_DIALOG_DATA) public data: RotateTokenDialogData,
  ) {
    this.presets = PRESET_DAYS.filter(d => d <= data.options.maxLifetimeDays);
    this.days = this.presets.includes(data.options.defaultLifetimeDays)
      ? data.options.defaultLifetimeDays
      : this.presets[this.presets.length - 1];
  }

  /** The payload for the chosen mode: exactly one of expiresInDays / unlimited, or empty to keep. */
  get payload(): RotateAccessTokenRequest {
    if (this.mode === 'never' && this.data.options.unlimitedLifetimeAllowed === true) {
      return lifetimePayload({ unlimited: true });
    }
    if (this.mode === 'days') {
      return lifetimePayload({ expiresInDays: this.days });
    }
    return {};
  }

  confirm(): void {
    this.dialogRef.close(this.payload);
  }
}
