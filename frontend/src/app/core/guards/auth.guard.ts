import { Injectable } from '@angular/core';
import { ActivatedRouteSnapshot, Router, RouterStateSnapshot, UrlTree } from '@angular/router';
import { KeycloakAuthGuard, KeycloakService } from 'keycloak-angular';

/**
 * Route guard that enforces Keycloak authentication and role-based access.
 *
 * Usage in routes:
 *   canActivate: [AuthGuard],
 *   data: { roles: ['orbitManagement'] }
 *
 * Behaviour:
 * - If the user is not authenticated, they are redirected to Keycloak login.
 *   After successful login, Keycloak redirects back to the originally requested URL.
 * - If the user is authenticated but lacks the required role, they are redirected
 *   to the application root (/). This avoids a confusing blank page.
 * - When Keycloak is not configured (local dev, empty url in environment.ts),
 *   isLoggedIn() returns false and the guard redirects to root — management routes
 *   are inaccessible locally without Keycloak, matching the backend behaviour.
 */
@Injectable({ providedIn: 'root' })
export class AuthGuard extends KeycloakAuthGuard {
  constructor(
    protected override readonly router: Router,
    protected override readonly keycloakAngular: KeycloakService,
  ) {
    super(router, keycloakAngular);
  }

  async isAccessAllowed(
    route: ActivatedRouteSnapshot,
    state: RouterStateSnapshot,
  ): Promise<boolean | UrlTree> {
    // Redirect to Keycloak login if the user is not authenticated.
    // After login, Keycloak redirects back to the originally requested URL.
    if (!this.authenticated) {
      await this.keycloakAngular.login({ redirectUri: window.location.origin + state.url });
      return false;
    }

    // Check required roles declared in route data.
    const requiredRoles: string[] = route.data['roles'] ?? [];
    if (requiredRoles.length === 0) {
      return true;
    }

    const hasRole = requiredRoles.every(role => this.roles.includes(role));
    if (!hasRole) {
      // Authenticated but missing the required role — redirect to home.
      return this.router.createUrlTree(['/']);
    }

    return true;
  }
}
