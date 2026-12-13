import { TestBed } from '@angular/core/testing';
import { AuthFetchService, LLM_PERMISSION_MESSAGE } from './auth-fetch.service';
import { LlmTaskService } from './llm-task.service';

describe('LlmTaskService auth handling', () => {
  let authFetch: jasmine.SpyObj<AuthFetchService>;
  let service: LlmTaskService;
  let fetchSpy: jasmine.Spy;

  const settle = () => new Promise(resolve => setTimeout(resolve, 0));

  beforeEach(() => {
    authFetch = jasmine.createSpyObj<AuthFetchService>('AuthFetchService',
      ['withAuth', 'isLoginRequired', 'login']);
    authFetch.withAuth.and.callFake(async h => ({ ...h, Authorization: 'Bearer t' }));
    TestBed.configureTestingModule({ providers: [{ provide: AuthFetchService, useValue: authFetch }] });
    service = TestBed.inject(LlmTaskService);
    fetchSpy = spyOn(window, 'fetch');
  });

  it('sends the Authorization header', async () => {
    authFetch.isLoginRequired.and.returnValue(false);
    fetchSpy.and.resolveTo(new Response('', { status: 500 }));
    service.submit('t', 'c', 'p');
    await settle();
    const init = fetchSpy.calls.mostRecent().args[1] as RequestInit;
    expect((init.headers as Record<string, string>)['Authorization']).toBe('Bearer t');
  });

  it('401 drops the pending task and redirects silently', async () => {
    authFetch.isLoginRequired.and.callFake(s => s === 401);
    fetchSpy.and.resolveTo(new Response('', { status: 401 }));
    service.submit('t', 'c', 'p');
    await settle();
    expect(authFetch.login).toHaveBeenCalledTimes(1);
    expect(service.tasks.length).toBe(0);
  });

  it('401 without Keycloak renders a generic error card and never logs in', async () => {
    authFetch.isLoginRequired.and.returnValue(false);
    fetchSpy.and.resolveTo(new Response('', { status: 401 }));
    service.submit('t', 'c', 'p');
    await settle();
    expect(authFetch.login).not.toHaveBeenCalled();
    expect(service.tasks[0].status).toBe('error');
    expect(service.tasks[0].error).toBe('HTTP error 401');
  });

  it('403 renders the permission message on the error card, no redirect', async () => {
    authFetch.isLoginRequired.and.callFake(s => s === 401);
    fetchSpy.and.resolveTo(new Response('', { status: 403 }));
    service.submit('t', 'c', 'p');
    await settle();
    expect(authFetch.login).not.toHaveBeenCalled();
    expect(service.tasks[0].status).toBe('error');
    expect(service.tasks[0].error).toBe(LLM_PERMISSION_MESSAGE);
  });
});
