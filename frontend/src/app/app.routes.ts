import { Routes } from '@angular/router';
import { AuthGuard } from './core/guards/auth.guard';

export const routes: Routes = [
  {
    path: '',
    loadComponent: () => import('./features/home/home.component').then(m => m.HomeComponent)
  },
  {
    path: 'chat',
    loadComponent: () => import('./features/chat/chat.component').then(m => m.ChatComponent)
  },
  {
    path: 'agents',
    loadComponent: () => import('./features/agents/agents.component').then(m => m.AgentsComponent)
  },
  {
    // Requires authentication + orbitManagement role.
    // AuthGuard redirects to Keycloak login if the user is not authenticated or
    // lacks the role. After successful login, Keycloak redirects back here.
    path: 'agents/manage',
    loadComponent: () => import('./features/agent-management/agent-list.component').then(m => m.AgentListComponent),
    canActivate: [AuthGuard],
    data: { roles: ['orbitManagement'] }
  },
  {
    path: 'agents/manage/:name',
    loadComponent: () => import('./features/agent-management/agent-edit.component').then(m => m.AgentEditComponent),
    canActivate: [AuthGuard],
    data: { roles: ['orbitManagement'] }
  },
  {
    path: 'loki-queries',
    loadComponent: () => import('./features/loki-queries/loki-queries.component').then(m => m.LokiQueriesComponent)
  },
  {
    path: 'prometheus-queries',
    loadComponent: () => import('./features/prometheus-queries/prometheus-queries.component').then(m => m.PrometheusQueriesComponent)
  },
  {
    path: 'tempo-queries',
    loadComponent: () => import('./features/tempo-queries/tempo-queries.component').then(m => m.TempoQueriesComponent)
  },
  {
    path: 'opensearch-queries',
    loadComponent: () => import('./features/opensearch-queries/opensearch-queries.component').then(m => m.OpenSearchQueriesComponent)
  },
  {
    path: 'hitparade',
    loadComponent: () => import('./features/hitparade/hitparade.component').then(m => m.HitparadeComponent)
  },
  {
    path: 'llm-requests',
    loadComponent: () => import('./features/llm-requests/llm-requests.component').then(m => m.LlmRequestsComponent)
  },
  {
    path: 'live-logs',
    loadComponent: () => import('./features/live-logs/live-logs.component').then(m => m.LiveLogsComponent)
  },
  {
    // Requires authentication + orbitManagement role.
    path: 'monitoring-settings',
    loadComponent: () => import('./features/monitoring-settings/monitoring-settings.component').then(m => m.MonitoringSettingsComponent),
    canActivate: [AuthGuard],
    data: { roles: ['orbitManagement'] }
  },
  {
    // Any authenticated user manages their OWN personal access tokens - no role required.
    // Only reachable when Keycloak is configured (otherwise the guard redirects to /).
    path: 'account/access-tokens',
    loadComponent: () => import('./features/access-tokens/access-tokens.component').then(m => m.AccessTokensComponent),
    canActivate: [AuthGuard]
  },
  {
    path: 'incident-search',
    loadComponent: () => import('./features/incident-search/incident-search.component').then(m => m.IncidentSearchComponent)
  },
  {
    path: 'orbit-output-search',
    loadComponent: () => import('./features/orbit-output-search/orbit-output-search.component').then(m => m.OrbitOutputSearchComponent)
  },
  {
    path: '**',
    redirectTo: ''
  }
];
