import { Injectable } from '@angular/core';
import { HttpClient } from '@angular/common/http';
import { Observable } from 'rxjs';

export type AccessTokenStatus = 'ACTIVE' | 'EXPIRING' | 'EXPIRED';

/** Token metadata. The secret value is never part of it. */
export interface AccessToken {
  id: string;
  name: string;
  displayPrefix: string;
  scopes: string[];
  createdAt: string;
  /** Null = valid until revoked. */
  expiresAt: string | null;
  lastUsedAt: string | null;
  rotatedAt: string | null;
  status: AccessTokenStatus;
}

/** Response of create/rotate: metadata plus the one-time plaintext token. */
export interface IssuedAccessToken {
  token: AccessToken;
  value: string;
}

export interface ScopeOption {
  value: string;
  description: string;
}

export interface AccessTokenOptions {
  maxLifetimeDays: number;
  defaultLifetimeDays: number;
  maxPerUser: number;
  /** True when the backend allows never-expiring tokens (valid until revoked). */
  unlimitedLifetimeAllowed: boolean;
  /** False when the backend keeps tokens in memory only (not running in Kubernetes). */
  persistent: boolean;
  /** False while the backend database is down or not yet migrated: the API answers 503. */
  available: boolean;
  allowedScopes: ScopeOption[];
}

/** Day presets offered for token lifetimes (capped by the server maximum). */
export const PRESET_DAYS = [7, 30, 60, 90, 180, 365];

export const NEVER_EXPIRES_LABEL = 'Never until revoked';

/** Lifetime of a token. {@code expiresInDays} and {@code unlimited} are mutually exclusive. */
export interface TokenLifetime {
  expiresInDays?: number;
  unlimited?: boolean;
}

export interface CreateAccessTokenRequest extends TokenLifetime {
  name: string;
  scopes: string[];
}

/** An empty body keeps the stored expiry (a dated token keeps its date, a never token stays never). */
export type RotateAccessTokenRequest = TokenLifetime;

/**
 * Builds a lifetime payload with at most one of {@code expiresInDays} / {@code unlimited}.
 * {@code unlimited: true} wins; otherwise a positive day count; otherwise empty.
 */
export function lifetimePayload(lifetime: TokenLifetime = {}): TokenLifetime {
  if (lifetime.unlimited === true) {
    return { unlimited: true };
  }
  return lifetime.expiresInDays ? { expiresInDays: lifetime.expiresInDays } : {};
}

/**
 * Self-service management of the logged-in user's personal access tokens
 * via the backend {@code /api/access-tokens} endpoints.
 */
@Injectable({ providedIn: 'root' })
export class AccessTokenService {

  private readonly baseUrl = '/api/access-tokens';

  constructor(private readonly http: HttpClient) {}

  list(): Observable<AccessToken[]> {
    return this.http.get<AccessToken[]>(this.baseUrl);
  }

  options(): Observable<AccessTokenOptions> {
    return this.http.get<AccessTokenOptions>(`${this.baseUrl}/options`);
  }

  create(request: CreateAccessTokenRequest): Observable<IssuedAccessToken> {
    const { name, scopes } = request;
    return this.http.post<IssuedAccessToken>(this.baseUrl, { name, scopes, ...lifetimePayload(request) });
  }

  /**
   * Issue a new secret for the same token; the old secret stops working immediately.
   * Without a lifetime the backend keeps the stored expiry.
   */
  rotate(id: string, lifetime?: RotateAccessTokenRequest): Observable<IssuedAccessToken> {
    return this.http.post<IssuedAccessToken>(`${this.baseUrl}/${encodeURIComponent(id)}/rotate`,
      lifetimePayload(lifetime));
  }

  delete(id: string): Observable<void> {
    return this.http.delete<void>(`${this.baseUrl}/${encodeURIComponent(id)}`);
  }
}
