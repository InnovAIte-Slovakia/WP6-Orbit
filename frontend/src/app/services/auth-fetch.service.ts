import { Injectable } from '@angular/core';
import { KeycloakService } from 'keycloak-angular';
import { environment } from '../../environments/environment';

/** Role-agnostic copy shown when the backend answers 403 on an interactive LLM/search surface. */
export const LLM_PERMISSION_MESSAGE =
  "You are signed in, but your account doesn't have permission to run AI analysis. " +
  'Contact your administrator to request access.';

/**
 * Thrown by {@link AuthFetchService.checkStatus} after a silent Keycloak login redirect has been
 * started. Callers must swallow it without rendering any error.
 */
export class SilentLoginRedirect extends Error {
  constructor() {
    super('Redirecting to login');
    this.name = 'SilentLoginRedirect';
  }
}

/**
 * Support for raw {@code fetch()} calls (SSE POST streams) which bypass the keycloak-angular
 * bearer interceptor. Implements the lazy-login contract:
 * <ul>
 *   <li>logged in: {@code Authorization: Bearer} header attached;</li>
 *   <li>401 with Keycloak configured: one silent {@code keycloak.login()}, no retry;</li>
 *   <li>403: role-agnostic permission message;</li>
 *   <li>Keycloak not configured: headers and behaviour exactly as before.</li>
 * </ul>
 */
@Injectable({ providedIn: 'root' })
export class AuthFetchService {

  /** True when Keycloak is configured (same test as the bootstrap in app.config.ts). */
  readonly keycloakConfigured = !!environment.keycloak.url;

  constructor(private readonly keycloak: KeycloakService) {}

  /** Current JWT, or null when Keycloak is not configured, not logged in, or the lookup fails. */
  async getToken(): Promise<string | null> {
    if (!this.keycloakConfigured) return null;
    try {
      if (!this.keycloak.isLoggedIn()) return null;
      await this.keycloak.updateToken();
      return (await this.keycloak.getToken()) || null;
    } catch {
      return null;
    }
  }

  /** Returns {@code base} plus the Bearer header when a token is available. */
  async withAuth(base: Record<string, string>): Promise<Record<string, string>> {
    const token = await this.getToken();
    return token ? { ...base, Authorization: `Bearer ${token}` } : base;
  }

  /** Starts the silent Keycloak login redirect (never call without Keycloak configured). */
  login(): void {
    void this.keycloak.login({ redirectUri: window.location.href });
  }

  /** True when this status must trigger the silent login redirect (401 + Keycloak configured). */
  isLoginRequired(status: number): boolean {
    return status === 401 && this.keycloakConfigured;
  }

  /**
   * For a non-ok response status: starts the login redirect and throws {@link SilentLoginRedirect}
   * on 401, throws an Error carrying the permission message on 403. Otherwise returns so the caller
   * can apply its own generic message.
   */
  checkStatus(status: number): void {
    if (this.isLoginRequired(status)) {
      this.login();
      throw new SilentLoginRedirect();
    }
    if (status === 403) {
      throw new Error(LLM_PERMISSION_MESSAGE);
    }
  }
}
