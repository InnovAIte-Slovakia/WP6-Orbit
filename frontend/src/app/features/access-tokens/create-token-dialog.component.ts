import { Component, Inject, ChangeDetectionStrategy } from '@angular/core';

import { FormsModule } from '@angular/forms';
import { MatDialogModule, MatDialogRef, MAT_DIALOG_DATA } from '@angular/material/dialog';
import { MatButtonModule } from '@angular/material/button';
import { MatIconModule } from '@angular/material/icon';
import { AccessTokenOptions, NEVER_EXPIRES_LABEL, PRESET_DAYS, TokenLifetime, lifetimePayload } from '../../services/access-token.service';

export interface CreateTokenDialogData {
  options: AccessTokenOptions;
}

export interface CreateTokenDialogResult extends TokenLifetime {
  name: string;
  scopes: string[];
}

interface ScopeChoice {
  value: string;
  label: string;
  description: string;
}

const ALL_SCOPES: ScopeChoice[] = [
  { value: 'manage:read', label: 'Read', description: 'Read agents, config and monitoring settings (GET only)' },
  { value: 'manage:write', label: 'Read and write', description: 'Create, change and delete agents, config and monitoring settings' },
];

/** Dialog to create a token: name, scopes and lifetime. */
@Component({
  selector: 'app-create-token-dialog',
  standalone: true,
  changeDetection: ChangeDetectionStrategy.OnPush,
  imports: [FormsModule, MatDialogModule, MatButtonModule, MatIconModule],
  template: `
    <div class="create">
      <h2 mat-dialog-title>Generate new token</h2>
      <mat-dialog-content>
        <label class="field-label" for="token-name">Name</label>
        <input id="token-name" class="text-input" type="text" maxlength="60" [(ngModel)]="name"
               placeholder="e.g. CI pipeline" autocomplete="off" />
        <div class="hint">What is this token for? 3 to 60 characters, unique among your tokens.</div>

        <label class="field-label" for="token-expiry">Expiration</label>
        <select id="token-expiry" class="text-input" [ngModel]="days" (ngModelChange)="days = +$event"
                [disabled]="unlimited" data-testid="days-input">
          @for (d of presets; track d) {
            <option [value]="d">{{ d }} days{{ d === options.defaultLifetimeDays ? ' (default)' : '' }}</option>
          }
        </select>
        <label class="scope" [class.disabled]="!options.unlimitedLifetimeAllowed" data-testid="never-option">
          <input type="checkbox" [checked]="unlimited" [disabled]="!options.unlimitedLifetimeAllowed"
                 (change)="setUnlimited($any($event.target).checked)" data-testid="never-checkbox" />
          <span>
            <strong>{{ neverLabel }}</strong>
            @if (!options.unlimitedLifetimeAllowed) {
              <span class="scope-desc" data-testid="never-hint">
                Not available: this server does not allow tokens without an expiry date.</span>
            }
          </span>
        </label>
        @if (unlimited) {
          <div class="hint" data-testid="expiry-preview">The token never expires. It works until you revoke it.</div>
        } @else {
          <div class="hint" data-testid="expiry-preview">The token expires on <strong>{{ expiryDate }}</strong>.
            Tokens never last longer than {{ options.maxLifetimeDays }} days; rotate to extend.</div>
        }

        <div class="field-label">Permissions</div>
        @if (choices.length === 0) {
          <div class="no-scopes">
            <mat-icon>info_outline</mat-icon>
            <span>Your account has no management role, so this token will carry no management permissions.</span>
          </div>
        }
        @for (c of choices; track c.value) {
          <label class="scope" [class.disabled]="!c.enabled">
            <input type="checkbox" [checked]="selected.has(c.value)" [disabled]="!c.enabled"
                   (change)="toggle(c.value, $any($event.target).checked)" />
            <span>
              <strong>{{ c.label }}</strong> <code class="scope-code">{{ c.value }}</code>
              <span class="scope-desc">{{ c.description }}</span>
              @if (!c.enabled) { <span class="scope-desc">Requires the orbitManagement role.</span> }
            </span>
          </label>
        }
        @if (error) { <div class="error">{{ error }}</div> }
      </mat-dialog-content>
      <mat-dialog-actions align="end">
        <button mat-stroked-button type="button" [mat-dialog-close]="null">Cancel</button>
        <button mat-raised-button color="primary" type="button" (click)="submit()">
          <mat-icon>vpn_key</mat-icon> Generate token
        </button>
      </mat-dialog-actions>
    </div>
  `,
  styles: [`
    .create { background: #0d1117; color: #e8eaf6; padding: 8px; min-width: 420px; }
    h2 { color: #e8eaf6; }
    .field-label { display: block; margin: 14px 0 6px; font-size: 13px; font-weight: 600; color: #cbd5e1; }
    .text-input { width: 100%; box-sizing: border-box; padding: 9px 10px; background: #161b22; color: #e8eaf6;
      border: 1px solid #30363d; border-radius: 6px; font-size: 14px; }
    .text-input:focus { outline: none; border-color: #6366f1; }
    .hint { margin-top: 4px; font-size: 12px; color: #64748b; }
    .hint strong { color: #94a3b8; }
    .scope { display: flex; gap: 10px; align-items: flex-start; padding: 8px 0; cursor: pointer; font-size: 13px; }
    .scope.disabled { opacity: 0.5; cursor: not-allowed; }
    .scope-code { margin-left: 6px; padding: 1px 6px; background: #161b22; border-radius: 4px;
      font-family: 'JetBrains Mono', monospace; font-size: 11px; color: #94a3b8; }
    .scope-desc { display: block; color: #64748b; font-size: 12px; margin-top: 2px; }
    .no-scopes { display: flex; gap: 8px; align-items: center; padding: 10px; background: #161b22;
      border-radius: 6px; color: #94a3b8; font-size: 13px; }
    .error { margin-top: 12px; padding: 8px 10px; border-radius: 6px; font-size: 13px; color: #fca5a5;
      background: rgba(239, 68, 68, 0.12); border: 1px solid rgba(239, 68, 68, 0.4); }
    mat-dialog-actions { padding: 12px 0 0; gap: 8px; }
  `],
})
export class CreateTokenDialogComponent {
  readonly options: AccessTokenOptions;
  readonly presets: number[];
  readonly choices: (ScopeChoice & { enabled: boolean })[];

  name = '';
  readonly neverLabel = NEVER_EXPIRES_LABEL;
  days: number;
  unlimited = false;
  error = '';
  readonly selected = new Set<string>();

  constructor(
    private readonly dialogRef: MatDialogRef<CreateTokenDialogComponent, CreateTokenDialogResult | null>,
    @Inject(MAT_DIALOG_DATA) data: CreateTokenDialogData,
  ) {
    this.options = data.options;
    this.presets = PRESET_DAYS.filter(d => d <= this.options.maxLifetimeDays);
    this.days = this.presets.includes(this.options.defaultLifetimeDays)
      ? this.options.defaultLifetimeDays
      : this.presets[this.presets.length - 1];
    const allowed = new Set(this.options.allowedScopes.map(s => s.value));
    // Users without the management role see no scope rows; users with it see all, enabled.
    this.choices = allowed.size === 0 ? [] : ALL_SCOPES.map(s => ({ ...s, enabled: allowed.has(s.value) }));
  }

  get expiryDate(): string {
    const d = new Date();
    d.setDate(d.getDate() + this.days);
    return d.toLocaleDateString(undefined, { year: 'numeric', month: 'long', day: 'numeric' });
  }

  setUnlimited(checked: boolean): void {
    // Guard rail: never select "unlimited" when the server does not allow it.
    this.unlimited = checked && this.options.unlimitedLifetimeAllowed === true;
  }

  toggle(value: string, checked: boolean): void {
    // "Read and write" implies "Read": keep exactly one management scope selected.
    this.selected.clear();
    if (checked) {
      this.selected.add(value);
    }
  }

  submit(): void {
    const name = this.name.trim();
    if (name.length < 3 || name.length > 60) {
      this.error = 'Name must be 3 to 60 characters.';
      return;
    }
    const unlimited = this.unlimited && this.options.unlimitedLifetimeAllowed === true;
    const lifetime = lifetimePayload(unlimited ? { unlimited: true } : { expiresInDays: this.days });
    this.dialogRef.close({ name, scopes: [...this.selected], ...lifetime });
  }
}
