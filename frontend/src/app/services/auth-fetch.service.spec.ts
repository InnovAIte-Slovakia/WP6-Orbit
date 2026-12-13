import { TestBed } from '@angular/core/testing';
import { KeycloakService } from 'keycloak-angular';
import { AuthFetchService, LLM_PERMISSION_MESSAGE, SilentLoginRedirect } from './auth-fetch.service';

describe('AuthFetchService', () => {
  let keycloak: jasmine.SpyObj<KeycloakService>;
  let service: AuthFetchService;

  function setup(configured: boolean) {
    keycloak = jasmine.createSpyObj<KeycloakService>('KeycloakService',
      ['isLoggedIn', 'updateToken', 'getToken', 'login']);
    keycloak.updateToken.and.resolveTo(true);
    TestBed.configureTestingModule({ providers: [{ provide: KeycloakService, useValue: keycloak }] });
    service = TestBed.inject(AuthFetchService);
    (service as { keycloakConfigured: boolean }).keycloakConfigured = configured;
  }

  it('attaches the Bearer header when logged in', async () => {
    setup(true);
    keycloak.isLoggedIn.and.returnValue(true);
    keycloak.getToken.and.resolveTo('jwt-1');
    const headers = await service.withAuth({ Accept: 'text/event-stream' });
    expect(headers).toEqual({ Accept: 'text/event-stream', Authorization: 'Bearer jwt-1' });
  });

  it('leaves headers untouched when not logged in', async () => {
    setup(true);
    keycloak.isLoggedIn.and.returnValue(false);
    const base = { Accept: 'text/event-stream' };
    expect(await service.withAuth(base)).toEqual(base);
    expect(keycloak.getToken).not.toHaveBeenCalled();
  });

  it('treats a token lookup failure as not logged in', async () => {
    setup(true);
    keycloak.isLoggedIn.and.returnValue(true);
    keycloak.getToken.and.rejectWith(new Error('boom'));
    expect(await service.withAuth({ A: 'b' })).toEqual({ A: 'b' });
  });

  it('never touches Keycloak when it is not configured', async () => {
    setup(false);
    expect(await service.withAuth({ A: 'b' })).toEqual({ A: 'b' });
    expect(keycloak.isLoggedIn).not.toHaveBeenCalled();
  });

  it('401 with Keycloak configured starts a silent login and throws SilentLoginRedirect', () => {
    setup(true);
    expect(() => service.checkStatus(401)).toThrowMatching(e => e instanceof SilentLoginRedirect);
    expect(keycloak.login).toHaveBeenCalledOnceWith({ redirectUri: window.location.href });
  });

  it('401 without Keycloak does not login and falls through to the generic error', () => {
    setup(false);
    expect(() => service.checkStatus(401)).not.toThrow();
    expect(keycloak.login).not.toHaveBeenCalled();
  });

  it('403 throws the role-agnostic permission message without login', () => {
    setup(true);
    expect(() => service.checkStatus(403)).toThrowError(LLM_PERMISSION_MESSAGE);
    expect(keycloak.login).not.toHaveBeenCalled();
  });
});
