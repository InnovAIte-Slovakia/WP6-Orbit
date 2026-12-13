import { Component, OnInit, OnDestroy, ChangeDetectionStrategy, ChangeDetectorRef } from '@angular/core';
import { RouterOutlet, RouterLink, RouterLinkActive } from '@angular/router';

import { MatToolbarModule } from '@angular/material/toolbar';
import { MatIconModule } from '@angular/material/icon';
import { MatTooltipModule } from '@angular/material/tooltip';
import { MatBadgeModule } from '@angular/material/badge';
import { MatMenuModule } from '@angular/material/menu';
import { MatButtonModule } from '@angular/material/button';
import { MatDividerModule } from '@angular/material/divider';
import { Subscription, combineLatest } from 'rxjs';
import { KeycloakService, KeycloakEventTypeLegacy } from 'keycloak-angular';
import { LlmTaskService } from './services/llm-task.service';
import { environment } from '../environments/environment';

@Component({
  selector: 'app-root',
  standalone: true,
  // Default change detection so any state change automatically updates the view.
  // OnPush was the original setting but caused the auth indicator to miss updates
  // because markForCheck() was called before the initial render cycle completed.
  changeDetection: ChangeDetectionStrategy.Default,
  imports: [
    RouterOutlet,
    RouterLink,
    RouterLinkActive,
    MatToolbarModule,
    MatIconModule,
    MatTooltipModule,
    MatBadgeModule,
    MatMenuModule,
    MatButtonModule,
    MatDividerModule
],
  templateUrl: './app.component.html',
  styleUrls: ['./app.component.scss'],
})
export class AppComponent implements OnInit, OnDestroy {
  readonly title = 'ORBIT';
  readonly version = '1.0.0';

  llmPendingCount = 0;
  llmUnreadCount = 0;

  /** True when Keycloak is configured (non-empty URL in environment) */
  readonly keycloakEnabled = !!environment.keycloak.url;

  /** Reflects the Keycloak adapter's authenticated flag — updated in constructor
   *  (after APP_INITIALIZER completes) and on every subsequent Keycloak event. */
  isLoggedIn = false;
  authUsername = '';

  private subs: Subscription[] = [];

  constructor(
    private readonly llmTaskService: LlmTaskService,
    private readonly keycloak: KeycloakService,
    private readonly cdr: ChangeDetectorRef,
  ) {
    // APP_INITIALIZER has already run and resolved by the time the constructor
    // executes, so the Keycloak instance is fully initialised here.
    // Reading state in the constructor ensures the very first render is correct.
    this.syncAuthState();
  }

  ngOnInit(): void {
    this.subs.push(
      combineLatest([
        this.llmTaskService.pendingCount$,
        this.llmTaskService.unreadCount$,
      ]).subscribe(([pending, unread]) => {
        this.llmPendingCount = pending;
        this.llmUnreadCount = unread;
      })
    );

    if (!this.keycloakEnabled) {
      return;
    }

    // Keep the toolbar in sync for later auth events (login, logout, token refresh).
    this.subs.push(
      this.keycloak.keycloakEvents$.subscribe(event => {
        switch (event.type) {
          case KeycloakEventTypeLegacy.OnReady:
          case KeycloakEventTypeLegacy.OnAuthSuccess:
          case KeycloakEventTypeLegacy.OnAuthRefreshSuccess:
          case KeycloakEventTypeLegacy.OnAuthLogout:
          case KeycloakEventTypeLegacy.OnAuthError:
          case KeycloakEventTypeLegacy.OnAuthRefreshError:
            this.syncAuthState();
            break;
        }
      })
    );
  }

  ngOnDestroy(): void {
    this.subs.forEach(s => s.unsubscribe());
  }

  private syncAuthState(): void {
    if (!this.keycloakEnabled) {
      return;
    }
    const instance = this.keycloak.getKeycloakInstance();
    this.isLoggedIn = instance?.authenticated ?? false;
    this.authUsername = this.isLoggedIn
      ? (instance?.tokenParsed?.['preferred_username'] ?? this.keycloak.getUsername())
      : '';
  }

  login(): void {
    this.keycloak.login({ redirectUri: window.location.href });
  }

  logout(): void {
    this.keycloak.logout(window.location.origin);
  }
}
