import { APP_INITIALIZER, ApplicationConfig, importProvidersFrom } from '@angular/core';
import { provideRouter } from '@angular/router';
import { provideAnimations } from '@angular/platform-browser/animations';
import { provideHttpClient, withInterceptorsFromDi } from '@angular/common/http';
import { KeycloakAngularModule, KeycloakService } from 'keycloak-angular';

import { routes } from './app.routes';
import { environment } from '../environments/environment';

/**
 * Initialises Keycloak before the Angular application bootstraps.
 *
 * When environment.keycloak.url is empty (local dev), this is a no-op and the
 * app starts without any authentication. Only deployed builds (environment.prod.ts)
 * have a real URL and will connect to Keycloak.
 *
 * Authentication is deferred until the user navigates to a protected route.
 * AuthGuard then calls keycloakAngular.login(), which does a full-page redirect
 * to Keycloak. If the user already has an active Keycloak session, Keycloak
 * redirects them straight back without showing a login form (SSO still works).
 *
 * checkLoginIframe: false — disables the hidden cross-origin iframe that
 * keycloak-js would otherwise create at startup to probe for an existing session.
 * That iframe is blocked by the platform-level Content-Security-Policy
 * (default-src 'self') on the shared Istio gateway, which caused the entire
 * Angular app to fail to bootstrap in Kubernetes.
 */
function initKeycloak(keycloak: KeycloakService): () => Promise<boolean> {
  const kc = environment.keycloak;
  if (!kc.url) {
    // Local dev — skip Keycloak entirely
    return () => Promise.resolve(true);
  }
  return () =>
    keycloak.init({
      config: {
        url: kc.url,
        realm: kc.realm,
        clientId: kc.clientId,
      },
      initOptions: {
        // Disable the hidden cross-origin iframe check.
        // Login is triggered only when AuthGuard intercepts a protected route.
        checkLoginIframe: false,
        pkceMethod: 'S256',
      },
      // Attaches the Keycloak Bearer token to outgoing HTTP requests automatically.
      // Requests to URLs listed in bearerExcludedUrls are sent without a token.
      enableBearerInterceptor: true,
      bearerExcludedUrls: [
        // Public endpoints — no token needed or wanted
        '/api/status',
        '/api/monitoring/prometheus/stream',
        '/api/monitoring/loki/stream',
        '/api/monitoring/tempo/stream',
        '/api/monitoring/opensearch/stream',
        '/api/monitoring/orbit-agent/stream',
        '/api/monitoring/loki/live-stream',
        '/api/monitoring/loki/labels',
        '/api/monitoring/prometheus/labels',
        '/api/monitoring/tempo/tags',
        '/api/monitoring/opensearch/indices',
        '/api/monitoring/opensearch/fields',
        '/api/monitoring/status',
      ],
    });
}

export const appConfig: ApplicationConfig = {
  providers: [
    provideRouter(routes),
    provideAnimations(),
    // withInterceptorsFromDi() enables class-based interceptors (e.g. Keycloak bearer interceptor)
    provideHttpClient(withInterceptorsFromDi()),
    importProvidersFrom(KeycloakAngularModule),
    {
      provide: APP_INITIALIZER,
      useFactory: initKeycloak,
      deps: [KeycloakService],
      multi: true,
    },
  ],
};
