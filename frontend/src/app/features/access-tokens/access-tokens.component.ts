import { Component, OnInit, ChangeDetectionStrategy, ChangeDetectorRef } from '@angular/core';
import { CommonModule } from '@angular/common';
import { HttpErrorResponse } from '@angular/common/http';
import { MatIconModule } from '@angular/material/icon';
import { MatButtonModule } from '@angular/material/button';
import { MatDialog, MatDialogModule } from '@angular/material/dialog';
import { MatProgressSpinnerModule } from '@angular/material/progress-spinner';
import { MatSnackBar, MatSnackBarModule } from '@angular/material/snack-bar';
import {
  AccessToken,
  AccessTokenOptions,
  AccessTokenService,
  IssuedAccessToken,
} from '../../services/access-token.service';
import { CreateTokenDialogComponent, CreateTokenDialogResult } from './create-token-dialog.component';
import { TokenRevealDialogComponent } from './token-reveal-dialog.component';
import { RotateTokenDialogComponent, RotateTokenDialogResult } from './rotate-token-dialog.component';
import { TokenConfirmDialogComponent } from './token-confirm-dialog.component';

/**
 * "Access tokens" screen: the logged-in user creates, rotates and deletes their own personal
 * access tokens. A token is shown once at creation/rotation and can then be used as
 * {@code Authorization: Bearer <token>} instead of a Keycloak login.
 *
 * Note: native {@code title} attributes are used instead of matTooltip on buttons, because
 * matTooltip swallows clicks in OnPush components (see the angular-mattooltip-click-fix skill).
 */
@Component({
  selector: 'app-access-tokens',
  standalone: true,
  changeDetection: ChangeDetectionStrategy.OnPush,
  imports: [
    CommonModule,
    MatIconModule,
    MatButtonModule,
    MatDialogModule,
    MatProgressSpinnerModule,
    MatSnackBarModule,
  ],
  template: `
    <div class="tokens-container">

      <div class="tokens-header">
        <div class="header-left">
          <mat-icon class="header-icon">vpn_key</mat-icon>
          <div>
            <h1>Access tokens</h1>
            <span class="subtitle">Personal tokens for scripts and AI agents, as an alternative to logging in</span>
          </div>
        </div>
        <button mat-raised-button color="primary" (click)="create()"
                [disabled]="loading || !options || atLimit || !options.available" data-testid="create-token"
                [title]="atLimit ? 'Token limit reached' : 'Generate a new token'">
          <mat-icon>add</mat-icon>
          Generate new token
        </button>
      </div>

      <div class="info-banner">
        <mat-icon>info_outline</mat-icon>
        <span>
          Send a token as <code>Authorization: Bearer &lt;token&gt;</code> to the management APIs.
          A token can do at most what you can do, it expires on its own, and it is shown only once.
          Treat tokens like passwords.
        </span>
      </div>

      @if (options && !options.available) {
        <div class="error-banner" data-testid="unavailable">
          <mat-icon>cloud_off</mat-icon>
          <span>Token storage is unavailable right now (the database cannot be reached). Your tokens are safe;
            try again in a minute.</span>
          <button mat-button (click)="load()">Retry</button>
        </div>
      }
      @if (options && options.available && !options.persistent) {
        <div class="warn-banner">
          <mat-icon>warning</mat-icon>
          <span>This server keeps tokens in memory only. They will be lost when it restarts.</span>
        </div>
      }
      @if (error) {
        <div class="error-banner" data-testid="error">
          <mat-icon>error_outline</mat-icon>
          <span>{{ error }}</span>
          <button mat-button (click)="load()">Retry</button>
        </div>
      }

      @if (loading) {
        <div class="center"><mat-spinner diameter="36"></mat-spinner></div>
      } @else if (!error && tokens.length === 0 && options?.available !== false) {
        <div class="empty" data-testid="empty">
          <mat-icon>vpn_key_off</mat-icon>
          <p>You have no access tokens yet.</p>
          <button mat-stroked-button (click)="create()" [disabled]="!options">Generate your first token</button>
        </div>
      } @else if (tokens.length > 0) {
        <div class="table-wrap">
          <table class="tokens-table">
            <thead>
              <tr>
                <th>Name</th>
                <th>Token</th>
                <th>Permissions</th>
                <th>Created</th>
                <th>Lifetime</th>
                <th>Last used</th>
                <th class="actions-col">Actions</th>
              </tr>
            </thead>
            <tbody>
              @for (t of tokens; track t.id) {
                <tr [class.expired]="t.status === 'EXPIRED'" data-testid="token-row">
                  <td class="name">{{ t.name }}</td>
                  <td><code class="prefix">{{ t.displayPrefix }}…</code></td>
                  <td>
                    @for (s of t.scopes; track s) { <span class="chip">{{ s }}</span> }
                    @if (t.scopes.length === 0) { <span class="muted">none</span> }
                  </td>
                  <td>{{ t.createdAt | date: 'mediumDate' }}</td>
                  <td>
                    @if (t.expiresAt) { {{ t.expiresAt | date: 'mediumDate' }} }
                    @else { <span data-testid="never">Never until revoked</span> }
                    <span class="badge" [ngClass]="'badge-' + t.status.toLowerCase()">{{ statusLabel(t) }}</span>
                  </td>
                  <td>{{ t.lastUsedAt ? (t.lastUsedAt | date: 'medium') : 'Never' }}</td>
                  <td class="actions-col">
                    <button mat-stroked-button (click)="rotate(t)" [disabled]="busyId === t.id"
                            title="Issue a new secret. The old one stops working immediately." data-testid="rotate">
                      <mat-icon>autorenew</mat-icon> Rotate
                    </button>
                    <button mat-stroked-button color="warn" (click)="remove(t)" [disabled]="busyId === t.id"
                            title="Delete this token. It stops working immediately." data-testid="delete">
                      <mat-icon>delete</mat-icon> Delete
                    </button>
                  </td>
                </tr>
              }
            </tbody>
          </table>
        </div>
        <div class="footer-note">{{ tokens.length }} of {{ options?.maxPerUser }} tokens used</div>
      }
    </div>
  `,
  styles: [`
    .tokens-container { max-width: 1100px; margin: 0 auto; padding: 24px; color: #e8eaf6; }
    .tokens-header { display: flex; align-items: center; justify-content: space-between; gap: 16px; margin-bottom: 16px; }
    .header-left { display: flex; align-items: center; gap: 12px; }
    .header-icon { font-size: 32px; width: 32px; height: 32px; color: #818cf8; }
    h1 { margin: 0; font-size: 22px; }
    .subtitle { color: #94a3b8; font-size: 13px; }
    .info-banner, .warn-banner, .error-banner { display: flex; align-items: center; gap: 10px; padding: 10px 14px;
      border-radius: 6px; margin-bottom: 16px; font-size: 13px; }
    .info-banner { background: rgba(99, 102, 241, 0.1); border: 1px solid rgba(99, 102, 241, 0.3); color: #c7d2fe; }
    .warn-banner { background: rgba(245, 158, 11, 0.12); border: 1px solid rgba(245, 158, 11, 0.4); color: #fbbf24; }
    .error-banner { background: rgba(239, 68, 68, 0.12); border: 1px solid rgba(239, 68, 68, 0.4); color: #fca5a5; }
    .error-banner span { flex: 1; }
    code { font-family: 'JetBrains Mono', monospace; font-size: 12px; }
    .center { display: flex; justify-content: center; padding: 48px; }
    .empty { text-align: center; padding: 48px 16px; color: #94a3b8; background: #0d1117;
      border: 1px dashed #30363d; border-radius: 8px; }
    .empty mat-icon { font-size: 40px; width: 40px; height: 40px; color: #475569; }
    .table-wrap { background: #0d1117; border: 1px solid #30363d; border-radius: 8px; overflow-x: auto; }
    .tokens-table { width: 100%; border-collapse: collapse; font-size: 13px; }
    th { text-align: left; padding: 10px 12px; color: #94a3b8; font-weight: 600; border-bottom: 1px solid #30363d; }
    td { padding: 10px 12px; border-bottom: 1px solid #161b22; vertical-align: middle; }
    tr:last-child td { border-bottom: none; }
    tr.expired td { opacity: 0.6; }
    .name { font-weight: 600; color: #e2e8f0; }
    .prefix { color: #94a3b8; }
    .chip { display: inline-block; padding: 2px 8px; margin-right: 4px; border-radius: 10px; background: #1e293b;
      color: #cbd5e1; font-family: 'JetBrains Mono', monospace; font-size: 11px; }
    .muted { color: #64748b; }
    .badge { margin-left: 6px; padding: 1px 8px; border-radius: 10px; font-size: 11px; font-weight: 600; }
    .badge-active { background: rgba(34, 197, 94, 0.15); color: #4ade80; }
    .badge-expiring { background: rgba(245, 158, 11, 0.15); color: #fbbf24; }
    .badge-expired { background: rgba(239, 68, 68, 0.15); color: #f87171; }
    .actions-col { text-align: right; white-space: nowrap; }
    .actions-col button { margin-left: 8px; }
    .footer-note { margin-top: 8px; font-size: 12px; color: #64748b; text-align: right; }
  `],
})
export class AccessTokensComponent implements OnInit {
  tokens: AccessToken[] = [];
  options: AccessTokenOptions | null = null;
  loading = true;
  error = '';
  busyId: string | null = null;

  constructor(
    private readonly service: AccessTokenService,
    private readonly dialog: MatDialog,
    private readonly snackBar: MatSnackBar,
    private readonly cdr: ChangeDetectorRef,
  ) {}

  ngOnInit(): void {
    this.load();
  }

  get atLimit(): boolean {
    return !!this.options && this.tokens.length >= this.options.maxPerUser;
  }

  statusLabel(t: AccessToken): string {
    switch (t.status) {
      case 'EXPIRED': return 'Expired';
      case 'EXPIRING': return 'Expires soon';
      default: return 'Active';
    }
  }

  load(): void {
    this.loading = true;
    this.error = '';
    this.cdr.markForCheck();
    this.service.options().subscribe({
      next: options => {
        this.options = options;
        if (!options.available) {
          // The list would answer 503 too; show the banner instead of an error.
          this.tokens = [];
          this.loading = false;
          this.cdr.markForCheck();
          return;
        }
        this.service.list().subscribe({
          next: tokens => this.finishLoad(tokens),
          error: err => this.fail(err, 'Could not load your tokens'),
        });
      },
      error: err => this.fail(err, 'Could not load your tokens'),
    });
  }

  create(): void {
    if (!this.options) {
      return;
    }
    this.dialog
      .open<CreateTokenDialogComponent, { options: AccessTokenOptions }, CreateTokenDialogResult | null>(
        CreateTokenDialogComponent, { data: { options: this.options }, width: '520px' })
      .afterClosed()
      .subscribe(result => {
        if (!result) {
          return;
        }
        this.service.create(result).subscribe({
          next: issued => this.reveal(issued, false),
          error: err => this.notify(err, 'Could not create the token'),
        });
      });
  }

  rotate(token: AccessToken): void {
    if (!this.options) {
      return;
    }
    this.dialog
      .open<RotateTokenDialogComponent, { token: AccessToken; options: AccessTokenOptions }, RotateTokenDialogResult>(
        RotateTokenDialogComponent, { data: { token, options: this.options }, width: '520px' })
      .afterClosed()
      .subscribe(lifetime => {
        if (!lifetime) {
          return;
        }
        this.busyId = token.id;
        this.cdr.markForCheck();
        this.service.rotate(token.id, lifetime).subscribe({
          next: issued => { this.busyId = null; this.reveal(issued, true); },
          error: err => { this.busyId = null; this.notify(err, 'Could not rotate the token'); },
        });
      });
  }

  remove(token: AccessToken): void {
    this.dialog
      .open<TokenConfirmDialogComponent, unknown, boolean>(TokenConfirmDialogComponent, {
        data: {
          title: 'Delete token',
          message: `Delete "${token.name}"?`,
          detail: 'Anything using this token loses access immediately. This cannot be undone.',
          confirmLabel: 'Delete',
          icon: 'delete',
          destructive: true,
        },
      })
      .afterClosed()
      .subscribe(confirmed => {
        if (!confirmed) {
          return;
        }
        this.busyId = token.id;
        this.cdr.markForCheck();
        this.service.delete(token.id).subscribe({
          next: () => {
            this.busyId = null;
            this.tokens = this.tokens.filter(t => t.id !== token.id);
            this.snackBar.open(`Token "${token.name}" deleted`, 'OK', { duration: 4000 });
            this.cdr.markForCheck();
          },
          error: err => { this.busyId = null; this.notify(err, 'Could not delete the token'); },
        });
      });
  }

  private reveal(issued: IssuedAccessToken, rotated: boolean): void {
    this.dialog
      .open(TokenRevealDialogComponent, {
        data: { name: issued.token.name, value: issued.value, rotated },
        disableClose: true,
        width: '680px',
      })
      .afterClosed()
      .subscribe(() => this.load());
  }

  private finishLoad(tokens: AccessToken[]): void {
    this.tokens = tokens;
    this.loading = false;
    this.cdr.markForCheck();
  }

  private fail(err: HttpErrorResponse, fallback: string): void {
    this.loading = false;
    this.error = this.message(err, fallback);
    this.cdr.markForCheck();
  }

  private notify(err: HttpErrorResponse, fallback: string): void {
    this.snackBar.open(this.message(err, fallback), 'Dismiss', { duration: 6000 });
    this.cdr.markForCheck();
  }

  private message(err: HttpErrorResponse, fallback: string): string {
    return err?.error?.message ? String(err.error.message) : fallback;
  }
}
